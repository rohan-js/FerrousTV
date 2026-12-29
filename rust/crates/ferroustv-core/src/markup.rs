//! Linear-time WhatsApp message text formatter producing UTF-16 span offsets.
//!
//! URLs, inline monospace, and triple-backtick code blocks are treated as
//! literal regions so delimiters like `https://example.com/~~test~~` are never
//! misinterpreted as inline formatting.

use serde::{Deserialize, Serialize};

/// Semantic span kinds emitted by the WhatsApp text formatter.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SpanKind {
    Bold,
    Italic,
    Strike,
    Mono,
    CodeBlock,
    Quote,
    Bullet,
    Url,
    Mention,
    Phone,
    Email,
}

/// Half-open formatted span measured in UTF-16 code units (matches Android/JVM strings).
#[derive(Copy, Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Span {
    pub start_utf16: usize,
    pub end_utf16: usize,
    pub kind: SpanKind,
}

/// Result of parsing a message body.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ParsedMarkup {
    pub spans: Vec<Span>,
    /// `true` when the message contains only 1–3 emoji and whitespace (render enlarged).
    pub is_emoji_only: bool,
    pub emoji_count: usize,
}

/// Converts UTF-8 byte offsets into UTF-16 code unit offsets in O(n) time.
struct Utf16Map {
    /// Entry `i` holds the UTF-16 offset for UTF-8 byte index `i` (populated at char boundaries).
    offsets: Vec<usize>,
}

impl Utf16Map {
    fn new(text: &str) -> Self {
        let mut offsets = vec![0usize; text.len() + 1];
        let mut utf16 = 0usize;
        for (byte_idx, ch) in text.char_indices() {
            offsets[byte_idx] = utf16;
            utf16 += ch.len_utf16();
        }
        offsets[text.len()] = utf16;
        Self { offsets }
    }

    #[inline]
    fn get(&self, byte_idx: usize) -> usize {
        self.offsets[byte_idx]
    }
}

/// Parses WhatsApp formatting, block prefixes, links, mentions, phones, emails,
/// and emoji-only sizing metadata in linear time.
pub fn parse(text: &str) -> ParsedMarkup {
    let (is_emoji_only, emoji_count) = analyze_emoji_only(text);
    let mut spans = Vec::new();
    let map = Utf16Map::new(text);

    // 1. Scan the full text for fenced code blocks first so nothing inside them is formatted.
    let bytes = text.as_bytes();
    let mut pos = 0usize;
    while pos < bytes.len() {
        if let Some(rel) = find_triple_backtick(&bytes[pos..]) {
            let open = pos + rel;
            let content_start = open + 3;
            if let Some(end_rel) = find_triple_backtick(&bytes[content_start..]) {
                let close = content_start + end_rel;
                if content_start < close {
                    spans.push(Span {
                        start_utf16: map.get(content_start),
                        end_utf16: map.get(close),
                        kind: SpanKind::CodeBlock,
                    });
                }
                parse_outside_code(text, pos, open, &map, &mut spans);
                pos = close + 3;
                continue;
            }
        }
        parse_outside_code(text, pos, bytes.len(), &map, &mut spans);
        break;
    }

    spans.sort_by_key(|s| (s.start_utf16, s.end_utf16));
    ParsedMarkup {
        spans,
        is_emoji_only,
        emoji_count,
    }
}

fn find_triple_backtick(slice: &[u8]) -> Option<usize> {
    let mut i = 0;
    while i + 2 < slice.len() {
        if slice[i] == b'`' && slice[i + 1] == b'`' && slice[i + 2] == b'`' {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn parse_outside_code(
    text: &str,
    range_start: usize,
    range_end: usize,
    map: &Utf16Map,
    spans: &mut Vec<Span>,
) {
    let segment = &text[range_start..range_end];
    let mut line_offset = 0usize;
    for raw_line in segment.split('\n') {
        let abs_start = range_start + line_offset;
        let abs_end = abs_start + raw_line.len();
        let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        let content_end = abs_start + line.len();
        if !line.is_empty() {
            parse_line(text, abs_start, content_end, map, spans);
        }
        line_offset = (abs_end - range_start) + 1;
    }
}

fn parse_line(
    text: &str,
    line_start: usize,
    line_end: usize,
    map: &Utf16Map,
    spans: &mut Vec<Span>,
) {
    let line = &text[line_start..line_end];
    let mut cursor = line_start;

    // Block-level line prefixes: quote (`> `) and bullet (`- ` or `* `).
    if line.starts_with("> ") {
        spans.push(Span {
            start_utf16: map.get(line_start + 2),
            end_utf16: map.get(line_end),
            kind: SpanKind::Quote,
        });
        cursor = line_start + 2;
    } else if line.starts_with("- ") || line.starts_with("* ") {
        spans.push(Span {
            start_utf16: map.get(line_start + 2),
            end_utf16: map.get(line_end),
            kind: SpanKind::Bullet,
        });
        cursor = line_start + 2;
    }

    let bytes = text.as_bytes();
    while cursor < line_end {
        let b = bytes[cursor];

        // Inline monospace (`...`) — literal interior. Skip unmatched triple-backtick fences
        // rather than misinterpreting the first pair of backticks as an empty inline span.
        if b == b'`' {
            if cursor + 2 < line_end && bytes[cursor + 1] == b'`' && bytes[cursor + 2] == b'`' {
                cursor += 3;
                continue;
            }
            if let Some(end) = find_byte(bytes, cursor + 1, line_end, b'`') {
                if end > cursor + 1 {
                    spans.push(Span {
                        start_utf16: map.get(cursor + 1),
                        end_utf16: map.get(end),
                        kind: SpanKind::Mono,
                    });
                    cursor = end + 1;
                    continue;
                }
            }
        }

        // URL (`http://` or `https://`, case-insensitive) — literal interior so delimiters stay intact.
        if b == b'h' || b == b'H' {
            if let Some(url_end) = match_url_end(text, cursor, line_end) {
                spans.push(Span {
                    start_utf16: map.get(cursor),
                    end_utf16: map.get(url_end),
                    kind: SpanKind::Url,
                });
                cursor = url_end;
                continue;
            }
        }

        // Email address starting at a word boundary.
        if is_boundary_before(bytes, line_start, cursor) && is_email_start_char(b) {
            if let Some(email_end) = match_email_end(bytes, cursor, line_end) {
                spans.push(Span {
                    start_utf16: map.get(cursor),
                    end_utf16: map.get(email_end),
                    kind: SpanKind::Email,
                });
                cursor = email_end;
                continue;
            }
        }

        // Mention (`@digits` or `@username`).
        if b == b'@' && is_boundary_before(bytes, line_start, cursor) {
            if let Some(mention_end) = match_mention_end(bytes, cursor, line_end) {
                spans.push(Span {
                    start_utf16: map.get(cursor),
                    end_utf16: map.get(mention_end),
                    kind: SpanKind::Mention,
                });
                cursor = mention_end;
                continue;
            }
        }

        // Phone number (`+1 555-123-4567` or plain 7+ digit sequences).
        if is_boundary_before(bytes, line_start, cursor) && (b == b'+' || b.is_ascii_digit()) {
            if let Some(phone_end) = match_phone_end(bytes, cursor, line_end) {
                spans.push(Span {
                    start_utf16: map.get(cursor),
                    end_utf16: map.get(phone_end),
                    kind: SpanKind::Phone,
                });
                cursor = phone_end;
                continue;
            }
        }

        // Inline WhatsApp delimiters: *bold*, _italic_, ~strike~.
        let inline_kind = match b {
            b'*' => Some(SpanKind::Bold),
            b'_' => Some(SpanKind::Italic),
            b'~' => Some(SpanKind::Strike),
            _ => None,
        };
        if let Some(kind) = inline_kind {
            if is_delim_open_ok(bytes, line_start, cursor, line_end) {
                // Support both `~strike~` and `~~strike~~` cleanly.
                let delim_len = if b == b'~'
                    && cursor + 1 < line_end
                    && bytes[cursor + 1] == b'~'
                {
                    2
                } else {
                    1
                };
                if let Some(close) =
                    find_closing_delim(bytes, cursor + delim_len, line_end, b, delim_len)
                {
                    spans.push(Span {
                        start_utf16: map.get(cursor + delim_len),
                        end_utf16: map.get(close),
                        kind,
                    });
                    cursor = close + delim_len;
                    continue;
                }
            }
        }

        let ch_len = text[cursor..].chars().next().map_or(1, char::len_utf8);
        cursor += ch_len;
    }
}

fn find_byte(bytes: &[u8], start: usize, end: usize, target: u8) -> Option<usize> {
    bytes[start..end]
        .iter()
        .position(|&c| c == target)
        .map(|rel| start + rel)
}

fn is_boundary_before(bytes: &[u8], line_start: usize, pos: usize) -> bool {
    if pos <= line_start {
        return true;
    }
    let prev = bytes[pos - 1];
    !(prev.is_ascii_alphanumeric() || prev == b'_')
}

fn is_delim_open_ok(bytes: &[u8], line_start: usize, pos: usize, line_end: usize) -> bool {
    if !is_boundary_before(bytes, line_start, pos) {
        return false;
    }
    pos + 1 < line_end && !bytes[pos + 1].is_ascii_whitespace()
}

fn find_closing_delim(
    bytes: &[u8],
    content_start: usize,
    line_end: usize,
    delim: u8,
    delim_len: usize,
) -> Option<usize> {
    let mut i = content_start;
    while i + delim_len <= line_end {
        if bytes[i] == delim {
            let matches_len = if delim_len == 2 {
                bytes[i + 1] == delim
            } else {
                true
            };
            if matches_len && i > content_start && !bytes[i - 1].is_ascii_whitespace() {
                let after = i + delim_len;
                let boundary_after = after >= line_end
                    || !(bytes[after].is_ascii_alphanumeric() || bytes[after] == b'_');
                if boundary_after {
                    return Some(i);
                }
            }
        }
        i += 1;
    }
    None
}

fn match_url_end(text: &str, start: usize, line_end: usize) -> Option<usize> {
    let slice = &text[start..line_end];
    let prefix_len = if slice.len() >= 8 && slice[..8].eq_ignore_ascii_case("https://") {
        8
    } else if slice.len() >= 7 && slice[..7].eq_ignore_ascii_case("http://") {
        7
    } else {
        return None;
    };
    let mut end = start;
    for ch in slice.chars() {
        if ch.is_whitespace() || matches!(ch, '<' | '>' | '"' | '\'') {
            break;
        }
        end += ch.len_utf8();
    }
    // Trim common trailing sentence punctuation.
    while end > start {
        let last = text[start..end].chars().next_back()?;
        if matches!(last, '.' | ',' | ';' | ':' | '!' | '?' | ')' | ']') {
            end -= last.len_utf8();
        } else {
            break;
        }
    }
    if end > start + prefix_len {
        Some(end)
    } else {
        None
    }
}

fn is_email_start_char(b: u8) -> bool {
    b.is_ascii_alphanumeric()
}

fn is_email_local_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b'+' | b'%')
}

fn match_email_end(bytes: &[u8], start: usize, line_end: usize) -> Option<usize> {
    let mut i = start;
    while i < line_end && is_email_local_char(bytes[i]) {
        i += 1;
    }
    if i == start || i >= line_end || bytes[i] != b'@' {
        return None;
    }
    let at = i;
    i += 1;
    let domain_start = i;
    let mut has_dot = false;
    while i < line_end && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'.' || bytes[i] == b'-')
    {
        if bytes[i] == b'.' {
            has_dot = true;
        }
        i += 1;
    }
    // Trim trailing dot/dash.
    while i > domain_start && (bytes[i - 1] == b'.' || bytes[i - 1] == b'-') {
        i -= 1;
    }
    if !has_dot || i <= at + 3 {
        return None;
    }
    let last_dot = bytes[domain_start..i].iter().rposition(|&c| c == b'.')?;
    let tld_len = (i - domain_start) - last_dot - 1;
    if tld_len >= 2 { Some(i) } else { None }
}

fn match_mention_end(bytes: &[u8], start: usize, line_end: usize) -> Option<usize> {
    let mut i = start + 1;
    while i < line_end && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_' || bytes[i] == b'.')
    {
        i += 1;
    }
    while i > start + 1 && bytes[i - 1] == b'.' {
        i -= 1;
    }
    if i > start + 1 { Some(i) } else { None }
}

fn match_phone_end(bytes: &[u8], start: usize, line_end: usize) -> Option<usize> {
    let mut i = start;
    let mut digits = 0usize;
    let has_plus = bytes[i] == b'+';
    if has_plus {
        i += 1;
    }
    let mut last_digit_end = i;
    while i < line_end {
        let c = bytes[i];
        if c.is_ascii_digit() {
            digits += 1;
            i += 1;
            last_digit_end = i;
        } else if matches!(c, b' ' | b'-' | b'(' | b')') && digits > 0 {
            i += 1;
        } else {
            break;
        }
    }
    let min_digits = if has_plus { 7 } else { 8 };
    if digits >= min_digits && digits <= 15 {
        Some(last_digit_end)
    } else {
        None
    }
}

/// Counts emoji clusters and returns `(is_emoji_only, emoji_count)`.
/// Only messages with 1..=3 emoji and no other visible text qualify for enlargement.
fn analyze_emoji_only(text: &str) -> (bool, usize) {
    let mut count = 0usize;
    let mut chars = text.chars().peekable();
    while let Some(ch) = chars.next() {
        if ch.is_whitespace() {
            continue;
        }
        if is_emoji_base(ch) {
            count += 1;
            // Consume variation selectors, skin-tone modifiers, and ZWJ emoji chains.
            while let Some(&next) = chars.peek() {
                if is_emoji_modifier(next) {
                    chars.next();
                } else if next == '\u{200D}' {
                    chars.next();
                    if let Some(&joined) = chars.peek() {
                        if is_emoji_base(joined) {
                            chars.next();
                        }
                    }
                } else {
                    break;
                }
            }
        } else {
            return (false, 0);
        }
    }
    (matches!(count, 1..=3), count)
}

fn is_emoji_modifier(ch: char) -> bool {
    matches!(ch, '\u{FE0E}' | '\u{FE0F}' | '\u{20E3}' | '\u{1F3FB}'..='\u{1F3FF}')
}

fn is_emoji_base(ch: char) -> bool {
    matches!(
        ch,
        '\u{231A}'..='\u{231B}'
            | '\u{23E9}'..='\u{23F3}'
            | '\u{23F8}'..='\u{23FA}'
            | '\u{2600}'..='\u{27BF}'
            | '\u{2934}'..='\u{2935}'
            | '\u{2B05}'..='\u{2B07}'
            | '\u{2B1B}'..='\u{2B1C}'
            | '\u{2B50}'
            | '\u{2B55}'
            | '\u{3030}'
            | '\u{303D}'
            | '\u{3297}'
            | '\u{3299}'
            | '\u{1F000}'..='\u{1FAFF}'
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn slice_utf16(text: &str, span: &Span) -> String {
        let units: Vec<u16> = text.encode_utf16().collect();
        String::from_utf16(&units[span.start_utf16..span.end_utf16]).unwrap()
    }

    #[test]
    fn parses_inline_and_block_formatting() {
        let text = "*bold* _italic_ ~strike~ `mono`\n> quote line\n- bullet item";
        let parsed = parse(text);
        assert!(!parsed.is_emoji_only);

        let pairs: Vec<(SpanKind, String)> = parsed
            .spans
            .iter()
            .map(|s| (s.kind, slice_utf16(text, s)))
            .collect();

        assert!(pairs.contains(&(SpanKind::Bold, "bold".to_owned())));
        assert!(pairs.contains(&(SpanKind::Italic, "italic".to_owned())));
        assert!(pairs.contains(&(SpanKind::Strike, "strike".to_owned())));
        assert!(pairs.contains(&(SpanKind::Mono, "mono".to_owned())));
        assert!(pairs.contains(&(SpanKind::Quote, "quote line".to_owned())));
        assert!(pairs.contains(&(SpanKind::Bullet, "bullet item".to_owned())));
    }

    #[test]
    fn keeps_url_interiors_literal() {
        let text = "Check https://example.com/~~test~~ and *ok*";
        let parsed = parse(text);

        let url_spans: Vec<_> = parsed
            .spans
            .iter()
            .filter(|s| s.kind == SpanKind::Url)
            .collect();
        assert_eq!(url_spans.len(), 1);
        assert_eq!(slice_utf16(text, url_spans[0]), "https://example.com/~~test~~");

        assert!(!parsed.spans.iter().any(|s| s.kind == SpanKind::Strike));
        assert!(parsed.spans.iter().any(|s| s.kind == SpanKind::Bold));

        let upper = "Visit HTTPS://EXAMPLE.COM/path and HTTP://example.org/x.";
        let upper_parsed = parse(upper);
        let upper_urls: Vec<String> = upper_parsed
            .spans
            .iter()
            .filter(|s| s.kind == SpanKind::Url)
            .map(|s| slice_utf16(upper, s))
            .collect();
        assert_eq!(
            upper_urls,
            vec!["HTTPS://EXAMPLE.COM/path", "HTTP://example.org/x"]
        );
    }

    #[test]
    fn parses_code_blocks_as_literal() {
        let text = "```*not bold* ~nope~```";
        let parsed = parse(text);
        assert_eq!(parsed.spans.len(), 1);
        assert_eq!(parsed.spans[0].kind, SpanKind::CodeBlock);
        assert_eq!(slice_utf16(text, &parsed.spans[0]), "*not bold* ~nope~");

        // Unmatched triple-backtick should not produce an empty Mono span.
        let unmatched = parse("```oops `ok`");
        assert!(
            unmatched
                .spans
                .iter()
                .all(|s| s.kind != SpanKind::Mono || slice_utf16("```oops `ok`", s) == "ok")
        );
    }

    #[test]
    fn parses_mentions_emails_and_phones_with_utf16_offsets() {
        let text = "👋 Hey @15551234567 mail a@b.co or +1 555-234-5678";
        let parsed = parse(text);
        let has = |kind: SpanKind, expected: &str| {
            parsed
                .spans
                .iter()
                .any(|s| s.kind == kind && slice_utf16(text, s) == expected)
        };
        assert!(has(SpanKind::Mention, "@15551234567"));
        assert!(has(SpanKind::Email, "a@b.co"));
        assert!(has(SpanKind::Phone, "+1 555-234-5678"));
    }

    #[test]
    fn detects_emoji_only_messages() {
        assert!(parse("👍").is_emoji_only);
        assert_eq!(parse("👍 🔥 ❤️").emoji_count, 3);
        assert!(parse("👍 🔥 ❤️").is_emoji_only);
        assert!(!parse("👍 🔥 ❤️ 🎉").is_emoji_only);
        assert!(!parse("👍 ok").is_emoji_only);
        assert!(!parse("   ").is_emoji_only);
    }
}
