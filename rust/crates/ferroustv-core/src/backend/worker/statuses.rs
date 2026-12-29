//! Dedicated WhatsApp status (`status@broadcast`) pipeline.
//!
//! Fixes:
//! - Canonicalizes `@lid` -> `@s.whatsapp.net` BEFORE any contact lookup.
//! - Uses a deterministic name chain (`You` -> `contacts.display_name/verified_name`
//!   -> `info.push_name` -> `contacts.push_name` -> `remainder.pushnames` ->
//!   formatted `+phone` via `phonenumber` for `@s.whatsapp.net` only -> `"Unknown"`).
//! - NEVER emits raw unresolved `msg.sender_name` or raw `@lid` digits.
//! - Stores `background_argb`, supports `REVOKE` removal barriers, `ReadSelf`/`PlayedSelf`,
//!   and prunes entries older than [`STATUS_LIFE_SECS`] (24h).
//! - Downloads status media strictly on explicit user request (`DownloadStatusMedia`).

use std::collections::HashMap;

use rusqlite::{params, OptionalExtension};

use crate::archive::Archive;
use crate::model::{Content, StatusUpdate};

/// Canonical JID for WhatsApp status updates.
pub const STATUS_BROADCAST_JID: &str = "status@broadcast";

/// Status lifetime in seconds (24 hours).
pub const STATUS_LIFE_SECS: i64 = 86_400;

/// Formats a `@s.whatsapp.net` JID into an international phone string (e.g. `"+91 90481 75724"`).
/// Returns `None` for `@lid`, groups, or invalid numbers.
pub fn format_e164_display(jid: &str) -> Option<String> {
    if !jid.ends_with("@s.whatsapp.net") {
        return None;
    }
    let user = jid.split('@').next()?.split(':').next()?;
    if user.is_empty() || !user.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let with_plus = format!("+{user}");
    if let Ok(parsed) = phonenumber::parse(None, &with_plus) {
        if phonenumber::is_valid(&parsed) {
            return Some(
                parsed
                    .format()
                    .mode(phonenumber::Mode::International)
                    .to_string(),
            );
        }
    }
    Some(with_plus)
}

/// Resolves an `@lid` JID to its canonical `@s.whatsapp.net` JID using the in-memory
/// cache and persisted `lids` table.
pub fn canonical_sender_jid(
    archive: &Archive,
    lid_pn_cache: &HashMap<String, String>,
    sender: &str,
) -> String {
    if !sender.ends_with("@lid") {
        return sender.to_owned();
    }
    if let Ok(Some(pn)) = archive.get_lid(sender) {
        if pn.ends_with("@s.whatsapp.net") {
            return pn;
        }
    }
    if let Some(cached) = lid_pn_cache.get(sender) {
        let digits: String = cached.chars().filter(|c| c.is_ascii_digit()).collect();
        if !digits.is_empty() {
            return format!("{digits}@s.whatsapp.net");
        }
    }
    sender.to_owned()
}

/// Resolves the display name for a status author following the strict ZapFast chain:
/// `You` -> saved contact (`display_name` / `verified_name`) -> `info.push_name` ->
/// `contacts.push_name` -> formatted `+phone` (for `@s.whatsapp.net` only) -> `"Unknown"`.
pub fn resolve_status_sender_name(
    archive: &Archive,
    canonical_sender: &str,
    from_me: bool,
    info_push_name: Option<&str>,
    remainder_push_names: Option<&HashMap<String, String>>,
) -> String {
    if from_me {
        return "You".to_owned();
    }
    let saved_and_push: Option<(Option<String>, Option<String>, Option<String>)> = archive
        .conn()
        .query_row(
            "SELECT NULLIF(TRIM(display_name), ''),
                    NULLIF(TRIM(verified_name), ''),
                    NULLIF(TRIM(push_name), '')
             FROM contacts WHERE id = ?1 LIMIT 1;",
            params![canonical_sender],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()
        .ok()
        .flatten();

    if let Some((display, verified, _)) = &saved_and_push {
        if let Some(name) = display.as_deref().or(verified.as_deref()) {
            return name.to_owned();
        }
    }
    if let Some(push) = info_push_name.map(str::trim).filter(|s| !s.is_empty()) {
        return push.to_owned();
    }
    if let Some((_, _, Some(db_push))) = saved_and_push {
        return db_push;
    }
    if let Some(map) = remainder_push_names {
        if let Some(push) = map
            .get(canonical_sender)
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
        {
            return push.to_owned();
        }
    }
    if let Some(formatted) = format_e164_display(canonical_sender) {
        return formatted;
    }
    "Unknown".to_owned()
}

/// Inserts or updates a status update row in the `statuses` table.
#[allow(clippy::too_many_arguments)]
pub fn upsert_status_row(
    archive: &Archive,
    id: &str,
    sender: &str,
    sender_name: &str,
    timestamp: i64,
    from_me: bool,
    content_json: &str,
    background_argb: u32,
    viewed: bool,
    raw: Option<&[u8]>,
) -> rusqlite::Result<()> {
    archive.conn().execute(
        "INSERT INTO statuses (
             id, sender, sender_name, timestamp, from_me,
             content_json, background_argb, viewed, raw
         )
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
         ON CONFLICT(id) DO UPDATE SET
             sender          = excluded.sender,
             sender_name     = CASE
                 WHEN excluded.sender_name <> '' AND excluded.sender_name <> 'Unknown'
                     THEN excluded.sender_name
                 ELSE statuses.sender_name
             END,
             timestamp       = excluded.timestamp,
             from_me         = excluded.from_me,
             content_json    = excluded.content_json,
             background_argb = CASE
                 WHEN excluded.background_argb <> 0 THEN excluded.background_argb
                 ELSE statuses.background_argb
             END,
             viewed          = MAX(statuses.viewed, excluded.viewed),
             raw             = COALESCE(excluded.raw, statuses.raw);",
        params![
            id,
            sender,
            sender_name,
            timestamp,
            from_me as i64,
            content_json,
            i64::from(background_argb),
            viewed as i64,
            raw,
        ],
    )?;
    Ok(())
}

/// Removes a revoked status row from the `statuses` table.
pub fn remove_status_row(archive: &Archive, id: &str) -> rusqlite::Result<bool> {
    let deleted = archive
        .conn()
        .execute("DELETE FROM statuses WHERE id = ?1;", params![id])?;
    Ok(deleted > 0)
}

/// Marks one or more status IDs as viewed.
pub fn mark_statuses_viewed_rows(archive: &Archive, ids: &[String]) -> rusqlite::Result<usize> {
    let mut updated = 0usize;
    for id in ids {
        updated += archive
            .conn()
            .execute("UPDATE statuses SET viewed = 1 WHERE id = ?1;", params![id])?;
    }
    Ok(updated)
}

/// Updates `local_path` after an explicit manual status media download.
pub fn set_status_local_path_row(
    archive: &Archive,
    id: &str,
    local_path: &str,
) -> rusqlite::Result<bool> {
    let updated = archive.conn().execute(
        "UPDATE statuses SET local_path = ?2, download_failed = 0 WHERE id = ?1;",
        params![id, local_path],
    )?;
    Ok(updated > 0)
}

/// Prunes status updates older than [`STATUS_LIFE_SECS`] (24h).
pub fn prune_expired_statuses(archive: &Archive, now_unix: i64) -> rusqlite::Result<usize> {
    let cutoff = now_unix.saturating_sub(STATUS_LIFE_SECS);
    archive
        .conn()
        .execute("DELETE FROM statuses WHERE timestamp < ?1;", params![cutoff])
}

/// Loads all non-expired status updates with **live resolved sender names**.
pub fn list_active_statuses(
    archive: &Archive,
    lid_pn_cache: &HashMap<String, String>,
    now_unix: i64,
) -> Vec<StatusUpdate> {
    let cutoff = now_unix.saturating_sub(STATUS_LIFE_SECS);
    let Ok(mut stmt) = archive.conn().prepare_cached(
        "SELECT id, sender, sender_name, timestamp, from_me,
                content_json, background_argb, viewed, local_path,
                (raw IS NOT NULL AND length(raw) > 0)
         FROM statuses
         WHERE timestamp >= ?1
         ORDER BY timestamp DESC;",
    ) else {
        return Vec::new();
    };
    let Ok(rows) = stmt.query_map(params![cutoff], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, Option<String>>(2)?,
            row.get::<_, i64>(3)?,
            row.get::<_, i64>(4)? != 0,
            row.get::<_, String>(5)?,
            row.get::<_, i64>(6)?,
            row.get::<_, i64>(7)? != 0,
            row.get::<_, Option<String>>(8)?,
            row.get::<_, i64>(9)? != 0,
        ))
    }) else {
        return Vec::new();
    };

    let mut out = Vec::new();
    for row in rows.flatten() {
        let (
            id,
            raw_sender,
            stored_name,
            timestamp,
            from_me,
            content_json,
            bg_argb,
            viewed,
            local_path,
            has_raw,
        ) = row;
        let canonical = canonical_sender_jid(archive, lid_pn_cache, &raw_sender);
        let fallback_push = stored_name
            .as_deref()
            .filter(|n| {
                let t = n.trim();
                !t.is_empty()
                    && !t.eq_ignore_ascii_case("unknown")
                    && !t.ends_with("@lid")
                    && !t.ends_with("@s.whatsapp.net")
                    && !(t.len() >= 10 && t.bytes().all(|b| b.is_ascii_digit()))
            });
        let sender_name =
            resolve_status_sender_name(archive, &canonical, from_me, fallback_push, None);

        let content: Content =
            serde_json::from_str(&content_json).unwrap_or(Content::Unsupported {
                hint: String::new(),
            });
        let (kind, caption, mime) = match &content {
            Content::Text { text } => ("text".to_owned(), text.clone(), String::new()),
            Content::Image { caption, mime, .. } => (
                "image".to_owned(),
                caption.clone().unwrap_or_default(),
                mime.clone(),
            ),
            Content::Video { caption, mime, .. } => (
                "video".to_owned(),
                caption.clone().unwrap_or_default(),
                mime.clone(),
            ),
            Content::Audio { mime, .. } => ("audio".to_owned(), String::new(), mime.clone()),
            _ => ("other".to_owned(), content.preview_text(), String::new()),
        };

        let has_thumbnail = has_raw && (kind == "image" || kind == "video");
        out.push(StatusUpdate {
            id,
            sender: canonical,
            sender_name,
            timestamp,
            from_me,
            kind,
            caption,
            background_argb: bg_argb.max(0) as u32,
            viewed,
            has_thumbnail,
            local_path,
            mime,
        });
    }
    out
}

/// Fetches the raw protobuf bytes of a status for explicit manual media download.
pub fn get_status_raw(archive: &Archive, id: &str) -> Option<(String, Vec<u8>)> {
    archive
        .conn()
        .query_row(
            "SELECT sender, raw FROM statuses WHERE id = ?1 AND raw IS NOT NULL LIMIT 1;",
            params![id],
            |row| Ok((row.get::<_, String>(0)?, row.get::<_, Vec<u8>>(1)?)),
        )
        .optional()
        .ok()
        .flatten()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_e164_for_pn_only_never_lid() {
        let formatted = format_e164_display("15551234567@s.whatsapp.net").unwrap();
        assert!(formatted.starts_with("+1"));
        assert!(format_e164_display("12345678901234@lid").is_none());
        assert!(format_e164_display("120363000000@g.us").is_none());
    }
}
