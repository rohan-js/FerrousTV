//! Security and spoofing guards ported from `zapfast` for links, file names,
//! Unicode controls, invite codes, call links, and attachment previews.

use serde::{Deserialize, Serialize};

/// Maximum image size allowed for inline preview decoding (25 MiB).
pub const MAX_PREVIEW_IMAGE_BYTES: u64 = 25 * 1024 * 1024;

/// Parsed WhatsApp call link kind.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CallLinkKind {
    Voice,
    Video,
}

/// Parsed WhatsApp call link.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct CallLink {
    pub kind: CallLinkKind,
    pub code: String,
}

/// Returns `true` when `text` contains bidi overrides/isolates or invisible
/// zero-width disguising characters. Legitimate ZWJ (`U+200D`) and ZWNJ (`U+200C`)
/// used by emoji sequences and Indic/Persian scripts are intentionally allowed.
pub fn has_disguising_chars(text: &str) -> bool {
    text.chars().any(is_disguising_char)
}

#[inline]
fn is_disguising_char(ch: char) -> bool {
    matches!(
        ch,
        '\u{00AD}' // soft hyphen
            | '\u{034F}' // combining grapheme joiner
            | '\u{061C}' // Arabic letter mark
            | '\u{180E}' // Mongolian vowel separator
            | '\u{200B}' // zero-width space
            | '\u{200E}'..='\u{200F}' // LRM, RLM
            | '\u{2028}'..='\u{2029}' // line/paragraph separator
            | '\u{202A}'..='\u{202E}' // bidi embedding/override
            | '\u{2060}'..='\u{2065}' // word joiner / invisible operators
            | '\u{2066}'..='\u{2069}' // bidi isolates
            | '\u{FEFF}' // BOM / zero-width no-break space
    )
}

/// Maximum sanitized file name length in bytes.
const MAX_FILE_NAME_BYTES: usize = 255;

/// Returns `true` when `stem` (case-insensitive) matches a Windows reserved device name.
fn is_windows_reserved_name(name: &str) -> bool {
    let stem = name.split('.').next().unwrap_or(name);
    let upper = stem.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

/// Truncates a string to at most `max_bytes` on a UTF-8 character boundary.
fn truncate_utf8(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Sanitizes an untrusted attachment file name into a safe single path segment.
pub fn plain_file_name(raw: &str) -> String {
    let base = raw.rsplit(['/', '\\']).next().unwrap_or(raw);
    let cleaned: String = base
        .chars()
        .filter(|&c| !c.is_control() && !is_disguising_char(c))
        .filter(|&c| !matches!(c, ':' | '*' | '?' | '"' | '<' | '>' | '|'))
        .collect();
    let trimmed = cleaned.trim().trim_matches('.').trim();
    if trimmed.is_empty() {
        return "file".to_owned();
    }
    let bounded = if trimmed.len() > MAX_FILE_NAME_BYTES {
        if let Some((stem, ext)) = trimmed.rsplit_once('.') {
            if !stem.is_empty() && !ext.is_empty() && ext.len() + 1 < MAX_FILE_NAME_BYTES {
                let keep_stem = truncate_utf8(stem, MAX_FILE_NAME_BYTES - ext.len() - 1);
                format!("{keep_stem}.{ext}")
            } else {
                truncate_utf8(trimmed, MAX_FILE_NAME_BYTES).to_owned()
            }
        } else {
            truncate_utf8(trimmed, MAX_FILE_NAME_BYTES).to_owned()
        }
    } else {
        trimmed.to_owned()
    };
    if is_windows_reserved_name(&bounded) {
        format!("_{bounded}")
    } else {
        bounded
    }
}

/// Validates a URL before handing it off to an external handler.
/// Allows only `http://`, `https://`, `mailto:`, and `tel:`.
pub fn external_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || has_disguising_chars(trimmed)
        || trimmed.chars().any(char::is_control)
    {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return preview_url(trimmed);
    }
    if lower.starts_with("mailto:") {
        let rest = &trimmed[7..];
        let addr = rest.split('?').next().unwrap_or("");
        let Some((local, domain)) = addr.split_once('@') else {
            return None;
        };
        if local.is_empty()
            || domain.is_empty()
            || !domain.contains('.')
            || domain.contains('@')
            || rest.chars().any(char::is_whitespace)
        {
            return None;
        }
        return Some(trimmed.to_owned());
    }
    if lower.starts_with("tel:") {
        let rest = &trimmed[4..];
        if !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit() || matches!(b, b'+' | b'-')) {
            return Some(trimmed.to_owned());
        }
        return None;
    }
    None
}

/// Returns `true` when `v4` is loopback, RFC1918 private, link-local,
/// unspecified, CGNAT (`100.64.0.0/10`), multicast (`224.0.0.0/4`), or
/// reserved/broadcast (`240.0.0.0/4`).
fn is_private_or_local_v4(v4: std::net::Ipv4Addr) -> bool {
    let [a, b, _, _] = v4.octets();
    v4.is_loopback()
        || v4.is_private()
        || v4.is_link_local()
        || v4.is_unspecified()
        || v4.is_multicast()
        || v4.is_broadcast()
        || a == 0
        || a == 127
        || a == 10
        || (a == 100 && (64..=127).contains(&b))
        || (a == 192 && b == 168)
        || (a == 172 && (16..=31).contains(&b))
        || (a == 169 && b == 254)
        || a >= 224
}

/// Returns `true` when `host` is a non-canonical decimal, octal, hex, or
/// shorthand IPv4 literal (e.g. `2130706433`, `0x7f000001`, `0177.0.0.1`, `127.1`).
fn is_non_canonical_ipv4(host: &str) -> bool {
    let parts: Vec<&str> = host.split('.').collect();
    if parts.is_empty() || parts.len() > 4 {
        return false;
    }
    parts.iter().all(|part| {
        if part.is_empty() {
            return false;
        }
        if let Some(hex) = part
            .strip_prefix("0x")
            .or_else(|| part.strip_prefix("0X"))
        {
            !hex.is_empty() && hex.bytes().all(|b| b.is_ascii_hexdigit())
        } else {
            part.bytes().all(|b| b.is_ascii_digit())
        }
    })
}

/// Returns `true` when `host` (already lowercased, without brackets/port) is a
/// loopback, link-local, RFC1918 private, CGNAT, multicast, broadcast, ULA,
/// unspecified, or non-canonical numeric IPv4 host/IP.
fn is_private_or_local_host(host: &str) -> bool {
    let host = host.strip_suffix('.').unwrap_or(host);
    if host.is_empty()
        || host == "localhost"
        || host.ends_with(".localhost")
        || host == "0.0.0.0"
        || host == "::"
        || host == "::1"
    {
        return true;
    }
    if host.starts_with("fc")
        || host.starts_with("fd")
        || host.starts_with("fe80:")
    {
        // Only treat hex IPv6-looking prefixes with colons as ULA/link-local IPv6.
        if host.contains(':') {
            return true;
        }
    }
    if let Ok(ip) = host.parse::<std::net::IpAddr>() {
        return match ip {
            std::net::IpAddr::V4(v4) => is_private_or_local_v4(v4),
            std::net::IpAddr::V6(v6) => {
                let segs = v6.segments();
                let is_nat64 = (segs[0] == 0x0064 && segs[1] == 0xff9b)
                    || (segs[0] == 0x0064 && segs[1] == 0xff9b && segs[2] == 1);
                v6.is_loopback()
                    || v6.is_unspecified()
                    || v6.is_multicast()
                    || ((segs[0] & 0xfe00) == 0xfc00)
                    || ((segs[0] & 0xffc0) == 0xfe80)
                    || is_nat64
                    || v6.to_ipv4().is_some_and(is_private_or_local_v4)
            }
        };
    }
    // Block non-canonical decimal/hex/octal/shorthand IPv4 literals (e.g.
    // `2130706433`, `0x7f000001`, `0177.0.0.1`, `127.1`).
    if is_non_canonical_ipv4(host) {
        return true;
    }
    // Check raw dotted-quad prefixes (e.g. `127.0.0.1` already handled above).
    host.starts_with("127.")
        || host.starts_with("10.")
        || host.starts_with("192.168.")
        || host.starts_with("169.254.")
}

/// Extracts the bare lowercased host from an HTTP(S) authority string.
fn extract_host(authority: &str) -> &str {
    if let Some(after_open) = authority.strip_prefix('[') {
        after_open.split(']').next().unwrap_or("")
    } else {
        authority.split(':').next().unwrap_or("")
    }
}

/// Validates an `http://` or `https://` URL safe for link previews.
/// Rejects embedded credentials (`user:pass@host`), backslashes, whitespace,
/// control chars, and loopback/link-local/private/unspecified hosts.
pub fn preview_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || has_disguising_chars(trimmed)
        || trimmed.contains('\\')
        || trimmed.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let rest = if lower.starts_with("https://") {
        &trimmed[8..]
    } else if lower.starts_with("http://") {
        &trimmed[7..]
    } else {
        return None;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') {
        return None;
    }
    let host = extract_host(authority).to_ascii_lowercase();
    if is_private_or_local_host(&host) {
        return None;
    }
    Some(trimmed.to_owned())
}

/// Returns `true` when `raw` is a safe `https://` WhatsApp media CDN URL
/// (e.g. `mmg.whatsapp.net` or `*.whatsapp.net` channel avatars) passing all
/// SSRF and URL validation checks in [`preview_url`].
pub fn is_safe_media_host(raw: &str) -> bool {
    let Some(validated) = preview_url(raw) else {
        return false;
    };
    let lower = validated.to_ascii_lowercase();
    let Some(rest) = lower.strip_prefix("https://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = extract_host(authority).strip_suffix('.').unwrap_or_else(|| extract_host(authority));
    host == "mmg.whatsapp.net" || host.ends_with(".whatsapp.net")
}

/// Extracts a valid WhatsApp group invite code (10–40 ASCII alphanumeric chars)
/// from `https://chat.whatsapp.com/<code>` or `whatsapp://chat?code=<code>`.
pub fn group_invite_code(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if has_disguising_chars(trimmed) || trimmed.chars().any(char::is_control) {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let candidate = if let Some(rest) = lower
        .strip_prefix("https://chat.whatsapp.com/")
        .or_else(|| lower.strip_prefix("http://chat.whatsapp.com/"))
    {
        let start = trimmed.len() - rest.len();
        trimmed[start..]
            .split(['/', '?', '#'])
            .next()
            .unwrap_or("")
    } else if lower.starts_with("whatsapp://chat?") {
        let query = trimmed["whatsapp://chat?".len()..]
            .split('#')
            .next()
            .unwrap_or("");
        query
            .split('&')
            .find_map(|pair| pair.strip_prefix("code="))?
    } else {
        return None;
    };

    if (10..=40).contains(&candidate.len())
        && candidate
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        Some(candidate.to_owned())
    } else {
        None
    }
}

/// Parses a WhatsApp call link on `call.whatsapp.com/{voice,audio,video}/<8..=64>`.
pub fn call_link(raw: &str) -> Option<CallLink> {
    let trimmed = raw.trim();
    if has_disguising_chars(trimmed) || trimmed.chars().any(char::is_control) {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let rest_lower = lower
        .strip_prefix("https://call.whatsapp.com/")
        .or_else(|| lower.strip_prefix("http://call.whatsapp.com/"))?;
    let start = trimmed.len() - rest_lower.len();
    let rest = &trimmed[start..];

    let (kind_str, code_raw) = rest.split_once('/')?;
    let kind = match kind_str.to_ascii_lowercase().as_str() {
        "voice" | "audio" => CallLinkKind::Voice,
        "video" => CallLinkKind::Video,
        _ => return None,
    };
    let code = code_raw.split(['/', '?', '#']).next().unwrap_or("");
    if (8..=64).contains(&code.len())
        && code
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        Some(CallLink {
            kind,
            code: code.to_owned(),
        })
    } else {
        None
    }
}

/// Returns `true` when an image attachment is a safe raster format within size limits.
pub fn can_preview_image(mime: &str, size_bytes: u64) -> bool {
    if size_bytes == 0 || size_bytes > MAX_PREVIEW_IMAGE_BYTES {
        return false;
    }
    matches!(
        mime.trim().to_ascii_lowercase().as_str(),
        "image/jpeg" | "image/jpg" | "image/png" | "image/webp" | "image/gif" | "image/avif"
    )
}

/// Allowlist gate for opening received attachments externally.
pub fn can_open_attachment(file_name: &str, mime: &str) -> bool {
    let safe_name = plain_file_name(file_name).to_ascii_lowercase();
    let Some((base, ext)) = safe_name.rsplit_once('.') else {
        return false;
    };
    if base.is_empty() || ext.is_empty() {
        return false;
    }
    // Explicit blocklist for active/executable formats.
    if matches!(
        ext,
        "exe"
            | "msi"
            | "apk"
            | "bat"
            | "cmd"
            | "ps1"
            | "sh"
            | "js"
            | "mjs"
            | "jar"
            | "html"
            | "htm"
            | "svg"
            | "vbs"
            | "scr"
            | "dll"
            | "so"
    ) {
        return false;
    }

    let safe_ext = matches!(
        ext,
        "jpg"
            | "jpeg"
            | "png"
            | "webp"
            | "gif"
            | "avif"
            | "mp4"
            | "mkv"
            | "webm"
            | "mov"
            | "mp3"
            | "ogg"
            | "opus"
            | "m4a"
            | "wav"
            | "pdf"
            | "txt"
            | "csv"
            | "doc"
            | "docx"
            | "xls"
            | "xlsx"
            | "ppt"
            | "pptx"
    );

    let mime_lower = mime.trim().to_ascii_lowercase();
    let safe_mime = matches!(
        mime_lower.as_str(),
        "image/jpeg"
            | "image/jpg"
            | "image/png"
            | "image/webp"
            | "image/gif"
            | "image/avif"
            | "video/mp4"
            | "video/x-matroska"
            | "video/webm"
            | "video/quicktime"
            | "audio/ogg"
            | "audio/opus"
            | "audio/mpeg"
            | "audio/mp4"
            | "audio/wav"
            | "application/pdf"
            | "text/plain"
            | "text/csv"
            | "application/msword"
            | "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            | "application/vnd.ms-excel"
            | "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            | "application/vnd.ms-powerpoint"
            | "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    );

    safe_ext && safe_mime
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flags_bidi_and_zwsp_while_allowing_zwj_and_zwnj() {
        assert!(has_disguising_chars("photo\u{202E}gpj.exe"));
        assert!(has_disguising_chars("hello\u{200B}world"));
        assert!(has_disguising_chars("a\u{2066}b"));
        assert!(!has_disguising_chars("👨\u{200D}👩\u{200D}👧")); // ZWJ family emoji
        assert!(!has_disguising_chars("می\u{200C}روم")); // ZWNJ
    }

    #[test]
    fn sanitizes_file_names() {
        assert_eq!(plain_file_name("../../evil/report.pdf"), "report.pdf");
        assert_eq!(plain_file_name("a\\b\\pic\u{202E}.png"), "pic.png");
        assert_eq!(plain_file_name("..."), "file");
        assert_eq!(plain_file_name("CON.txt"), "_CON.txt");
        assert_eq!(plain_file_name("nul"), "_nul");
        assert_eq!(plain_file_name("COM9.pdf"), "_COM9.pdf");
        let long = format!("{}.pdf", "a".repeat(300));
        let sanitized_long = plain_file_name(&long);
        assert!(sanitized_long.len() <= MAX_FILE_NAME_BYTES);
        assert!(sanitized_long.ends_with(".pdf"));
    }

    #[test]
    fn validates_urls_and_invites() {
        assert!(external_url("https://example.com").is_some());
        assert!(external_url("mailto:user@example.com").is_some());
        assert!(external_url("mailto:user@localhost").is_none());
        assert!(external_url("mailto:@example.com").is_none());
        assert!(external_url("tel:+15551234567").is_some());
        assert!(external_url("javascript:alert(1)").is_none());
        assert!(preview_url("https://user:pass@example.com").is_none());
        assert!(preview_url("https://example.com\\@evil.com").is_none());
        assert!(preview_url("http://localhost/admin").is_none());
        assert!(preview_url("http://127.0.0.1:8080/").is_none());
        assert!(preview_url("http://10.0.0.1/").is_none());
        assert!(preview_url("http://192.168.1.1/").is_none());
        assert!(preview_url("http://172.16.0.1/").is_none());
        assert!(preview_url("http://169.254.169.254/latest/meta-data/").is_none());
        assert!(preview_url("http://0.0.0.0/").is_none());
        assert!(preview_url("http://[::1]/").is_none());
        assert!(preview_url("http://[fc00::1]/").is_none());
        assert!(preview_url("http://[fd00::1]/").is_none());
        assert!(preview_url("http://[fe80::1]/").is_none());
        assert!(preview_url("http://100.64.0.1/").is_none());
        assert!(preview_url("http://100.127.255.254/").is_none());
        assert!(preview_url("http://100.63.0.1/").is_some());
        assert!(preview_url("http://224.0.0.1/").is_none());
        assert!(preview_url("http://240.0.0.1/").is_none());
        assert!(preview_url("http://255.255.255.255/").is_none());
        assert!(preview_url("http://2130706433/").is_none());
        assert!(preview_url("http://0x7f000001/").is_none());
        assert!(preview_url("http://0177.0.0.1/").is_none());
        assert!(preview_url("http://127.1/").is_none());
        assert!(preview_url("http://0x7f.0.0.1/").is_none());
        assert!(preview_url("http://8.8.8.8/").is_some());
        assert!(preview_url("https://[::ffff:100.64.0.1]/").is_none());
        assert!(preview_url("https://[::ffff:224.0.0.1]/").is_none());
        assert!(preview_url("http://0.1.2.3/").is_none());
        assert!(preview_url("http://[::127.0.0.1]/").is_none());
        assert!(preview_url("http://[::169.254.169.254]/").is_none());
        assert!(preview_url("http://[64:ff9b::127.0.0.1]/").is_none());

        assert_eq!(
            group_invite_code("https://chat.whatsapp.com/AbCdEf123456"),
            Some("AbCdEf123456".to_owned())
        );
        assert_eq!(
            group_invite_code("whatsapp://chat?code=InviteCode99"),
            Some("InviteCode99".to_owned())
        );
        assert!(group_invite_code("whatsapp://send?code=InviteCode99").is_none());
        assert!(group_invite_code("https://chat.whatsapp.com/short").is_none());

        assert_eq!(
            call_link("https://call.whatsapp.com/video/AbCd12345678"),
            Some(CallLink {
                kind: CallLinkKind::Video,
                code: "AbCd12345678".to_owned(),
            })
        );
        assert_eq!(
            call_link("https://call.whatsapp.com/audio/VoiceCode1234"),
            Some(CallLink {
                kind: CallLinkKind::Voice,
                code: "VoiceCode1234".to_owned(),
            })
        );
    }

    #[test]
    fn checks_image_and_attachment_allowlists() {
        assert!(can_preview_image("image/jpeg", 1024));
        assert!(!can_preview_image("image/svg+xml", 1024));
        assert!(!can_preview_image("image/png", MAX_PREVIEW_IMAGE_BYTES + 1));

        assert!(can_open_attachment("report.pdf", "application/pdf"));
        assert!(can_open_attachment("movie.mkv", "video/x-matroska"));
        assert!(!can_open_attachment("pdf", "application/pdf"));
        assert!(!can_open_attachment(".pdf", "application/pdf"));
        assert!(!can_open_attachment("payload.apk", "application/pdf"));
        assert!(!can_open_attachment("vector.svg", "image/svg+xml"));

        assert!(is_safe_media_host("https://mmg.whatsapp.net/v/t61.24694-24/avatar.jpg"));
        assert!(is_safe_media_host("https://pps.whatsapp.net/v/avatar.jpg"));
        assert!(!is_safe_media_host("http://mmg.whatsapp.net/v/avatar.jpg"));
        assert!(!is_safe_media_host("https://mmg.whatsapp.net.evil.com/a.jpg"));
        assert!(!is_safe_media_host("https://evil-mmg.whatsapp.net.example/a.jpg"));
        assert!(!is_safe_media_host("https://user:pass@mmg.whatsapp.net/a.jpg"));
        assert!(!is_safe_media_host("https://127.0.0.1/avatar.jpg"));
    }
}
