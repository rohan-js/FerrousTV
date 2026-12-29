//! Participating group listing and paced group-metadata refresh.
//!
//! - Calls `client.groups().list_participating()` on `E::Connected` to immediately
//!   populate real group titles and mark `group_subject_known = 1`.
//! - Paces `fetch_metadata(&jid)` calls at 2 per tick with 30s -> 600s backoff,
//!   up to 7 attempts, halting immediately on `item-not-found`, `forbidden`, or
//!   `not-authorized`.
//! - Harvests `(lid, phone_number)` pairs from group participants to enrich the
//!   local `lids` table and reconcile LID chats.
//! - Overwrites stale numeric fallback titles (`15551234567-153...`, `120363...`)
//!   whenever a real subject arrives; never falls back to raw `@g.us` digits.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::{Duration, Instant};

use rusqlite::{params, OptionalExtension};
use tokio::sync::mpsc;
use whatsapp_rust::features::{GroupMetadata, GroupOverview};
use whatsapp_rust::prelude::{Client, Jid};
use whatsapp_rust::wacore_binary::jid::JidExt;

use crate::archive::{reconcile_lid, Archive};
use crate::backend::worker::WorkerInternal;

/// Maximum `fetch_metadata` calls launched per watchdog tick.
pub const GROUPS_PER_TICK: usize = 2;

/// Initial retry delay after a transient group metadata failure.
pub const GROUP_RETRY_INITIAL: Duration = Duration::from_secs(30);

/// Maximum retry delay (10 minutes).
pub const GROUP_RETRY_MAX: Duration = Duration::from_secs(600);

/// Maximum retry attempts before abandoning automatic refresh for a group.
pub const GROUP_MAX_ATTEMPTS: u32 = 7;

#[derive(Debug, Clone)]
struct GroupFetchEntry {
    attempts: u32,
    next_try_at: Instant,
}

/// Coordinates participating group sync and paced metadata fetches.
#[derive(Debug, Default)]
pub struct GroupSyncState {
    pending: BTreeMap<String, GroupFetchEntry>,
    in_flight: BTreeSet<String>,
    listed_this_connection: bool,
}

impl GroupSyncState {
    pub fn new() -> Self {
        Self::default()
    }

    /// Resets per-connection listing flag so `E::Connected` refreshes participating groups.
    pub fn on_connected(&mut self) {
        self.listed_this_connection = false;
    }

    /// Clears all state on logout.
    pub fn clear(&mut self) {
        self.pending.clear();
        self.in_flight.clear();
        self.listed_this_connection = false;
    }

    /// Schedules a group JID for metadata refresh (e.g. missing subject or `GroupUpdate`).
    pub fn enqueue(&mut self, chat_id: &str, force: bool, now: Instant) {
        if !chat_id.ends_with("@g.us") {
            return;
        }
        if force {
            self.pending.insert(
                chat_id.to_owned(),
                GroupFetchEntry {
                    attempts: 0,
                    next_try_at: now,
                },
            );
            return;
        }
        if self.in_flight.contains(chat_id) || self.pending.contains_key(chat_id) {
            return;
        }
        self.pending.insert(
            chat_id.to_owned(),
            GroupFetchEntry {
                attempts: 0,
                next_try_at: now,
            },
        );
    }

    /// Enqueues any archived group whose subject is unknown or looks like raw `@g.us` digits.
    pub fn enqueue_unknown_from_archive(&mut self, archive: &Archive, now: Instant) {
        let Ok(mut stmt) = archive.conn().prepare_cached(
            "SELECT id, title, group_subject_known FROM chats WHERE id LIKE '%@g.us';",
        ) else {
            return;
        };
        let Ok(rows) = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)? != 0,
            ))
        }) else {
            return;
        };
        for row in rows.flatten() {
            let (id, title, known) = row;
            if !known || is_numeric_group_fallback(&title, &id) {
                self.enqueue(&id, false, now);
            }
        }
    }

    /// Launches `client.groups().list_participating()` once per connection.
    pub fn maybe_list_participating(
        &mut self,
        client: Option<Arc<Client>>,
        internal_tx: &mpsc::UnboundedSender<WorkerInternal>,
    ) {
        if self.listed_this_connection {
            return;
        }
        let Some(client) = client else {
            return;
        };
        self.listed_this_connection = true;
        let tx = internal_tx.clone();
        tokio::spawn(async move {
            let result = client
                .groups()
                .list_participating()
                .await
                .map_err(|err| err.to_string());
            let _ = tx.send(WorkerInternal::GroupsListed { result });
        });
    }

    /// Launches up to [`GROUPS_PER_TICK`] due `fetch_metadata` calls.
    pub fn pump(
        &mut self,
        client: Option<Arc<Client>>,
        now: Instant,
        internal_tx: &mpsc::UnboundedSender<WorkerInternal>,
    ) {
        if self.in_flight.len() >= GROUPS_PER_TICK {
            return;
        }
        let Some(client) = client else {
            return;
        };
        let budget = GROUPS_PER_TICK.saturating_sub(self.in_flight.len());
        let mut due = Vec::with_capacity(budget);
        for (jid, entry) in &self.pending {
            if due.len() >= budget {
                break;
            }
            if !self.in_flight.contains(jid) && now >= entry.next_try_at {
                due.push(jid.clone());
            }
        }
        for chat_id in due {
            let Ok(jid) = chat_id.parse::<Jid>() else {
                self.pending.remove(&chat_id);
                continue;
            };
            self.in_flight.insert(chat_id.clone());
            let client_clone = client.clone();
            let tx = internal_tx.clone();
            tokio::spawn(async move {
                let result = client_clone
                    .groups()
                    .fetch_metadata(&jid)
                    .await
                    .map_err(|err| err.to_string());
                let _ = tx.send(WorkerInternal::GroupMetadataFetched { chat_id, result });
            });
        }
    }

    /// Handles completion of a single `fetch_metadata` call.
    pub fn on_metadata_result(&mut self, chat_id: &str, err: Option<&str>, now: Instant) {
        self.in_flight.remove(chat_id);
        match err {
            None => {
                self.pending.remove(chat_id);
            }
            Some(reason) if is_terminal_group_error(reason) => {
                log::info!("stopping group metadata retries for {chat_id}: {reason}");
                self.pending.remove(chat_id);
            }
            Some(reason) => {
                let attempts = self
                    .pending
                    .get(chat_id)
                    .map_or(1, |e| e.attempts.saturating_add(1));
                if attempts >= GROUP_MAX_ATTEMPTS {
                    log::debug!(
                        "exhausted {GROUP_MAX_ATTEMPTS} group metadata tries for {chat_id}: {reason}"
                    );
                    self.pending.remove(chat_id);
                    return;
                }
                let delay = backoff_for_attempt(attempts);
                log::debug!(
                    "group metadata retry {attempts}/{GROUP_MAX_ATTEMPTS} for {chat_id} in {delay:?}: {reason}"
                );
                self.pending.insert(
                    chat_id.to_owned(),
                    GroupFetchEntry {
                        attempts,
                        next_try_at: now + delay,
                    },
                );
            }
        }
    }
}

/// Exponential backoff starting at 30s and capping at 600s.
pub fn backoff_for_attempt(attempt: u32) -> Duration {
    let shift = attempt.saturating_sub(1).min(8);
    let secs = GROUP_RETRY_INITIAL
        .as_secs()
        .saturating_mul(1u64 << shift)
        .min(GROUP_RETRY_MAX.as_secs());
    Duration::from_secs(secs)
}

/// Returns `true` for permanent server rejections where retrying is pointless.
pub fn is_terminal_group_error(err: &str) -> bool {
    let lower = err.to_ascii_lowercase();
    lower.contains("item-not-found")
        || lower.contains("forbidden")
        || lower.contains("not-authorized")
        || lower.contains("404")
        || lower.contains("403")
        || lower.contains("401")
}

/// Detects raw numeric `@g.us` fallback titles such as `"15551234567-153..."` or `"120363..."`.
pub fn is_numeric_group_fallback(title: &str, chat_id: &str) -> bool {
    let trimmed = title.trim();
    if trimmed.is_empty() || trimmed == chat_id || trimmed.eq_ignore_ascii_case("group") {
        return true;
    }
    let user_part = chat_id.split('@').next().unwrap_or(chat_id);
    if trimmed == user_part {
        return true;
    }
    // Classic group JIDs are `<digits>-<digits>` or `120363<digits>`.
    trimmed.len() >= 10 && trimmed.bytes().all(|b| b.is_ascii_digit() || b == b'-')
}

/// Returns a safe non-numeric fallback label for a group chat when its subject is unknown.
#[inline]
pub fn display_group_title(subject: Option<&str>) -> String {
    subject
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| "Group".to_owned())
}

/// Applies `list_participating()` overviews to the archive, overwriting any stale numeric titles.
/// Returns the chat IDs whose rows were inserted or updated.
pub fn apply_group_overviews(archive: &Archive, overviews: &[GroupOverview]) -> Vec<String> {
    let mut updated = Vec::new();
    let conn = archive.conn();
    for ov in overviews {
        let chat_id = ov.id.to_non_ad_string();
        if !chat_id.ends_with("@g.us") {
            continue;
        }
        let subject = ov
            .subject
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let Some(real_subject) = subject else {
            continue;
        };
        let existing: Option<(String, i64)> = conn
            .query_row(
                "SELECT title, group_subject_known FROM chats WHERE id = ?1 LIMIT 1;",
                params![&chat_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .ok()
            .flatten();
        match existing {
            Some((old_title, known))
                if known != 0
                    && old_title == real_subject
                    && !is_numeric_group_fallback(&old_title, &chat_id) => {}
            Some(_) => {
                if conn
                    .execute(
                        "UPDATE chats SET kind = 'group', title = ?2, group_subject_known = 1
                         WHERE id = ?1;",
                        params![&chat_id, real_subject],
                    )
                    .is_ok()
                {
                    updated.push(chat_id);
                }
            }
            None => {
                if conn
                    .execute(
                        "INSERT INTO chats (id, kind, title, group_subject_known, last_timestamp)
                         VALUES (?1, 'group', ?2, 1, 0)
                         ON CONFLICT(id) DO UPDATE SET
                             kind = 'group',
                             title = excluded.title,
                             group_subject_known = 1;",
                        params![&chat_id, real_subject],
                    )
                    .is_ok()
                {
                    updated.push(chat_id);
                }
            }
        }
    }
    updated
}

/// Applies full `GroupMetadata` to the archive and harvests `(lid, phone_number)` participant pairs.
/// Returns `(updated_chat, harvested_lid_pairs)`.
pub fn apply_group_metadata(
    archive: &Archive,
    meta: &GroupMetadata,
) -> (bool, Vec<(String, String)>) {
    let chat_id = meta.id.to_non_ad_string();
    let mut updated = false;
    let subject = meta
        .subject
        .as_deref()
        .map(str::trim)
        .unwrap_or("");
    if !subject.is_empty() {
        let res = archive.conn().execute(
            "INSERT INTO chats (id, kind, title, group_subject_known, last_timestamp)
             VALUES (?1, 'group', ?2, 1, 0)
             ON CONFLICT(id) DO UPDATE SET
                 kind = 'group',
                 title = excluded.title,
                 group_subject_known = 1;",
            params![&chat_id, subject],
        );
        updated = res.is_ok();
    }

    let mut pairs = Vec::new();
    for participant in &meta.participants {
        if let (Some(lid), Some(pn)) = (participant.lid.as_ref(), participant.phone_number.as_ref())
        {
            let lid_str = lid.to_non_ad_string();
            let pn_str = pn.to_non_ad_string();
            if lid_str.ends_with("@lid") && pn_str.ends_with("@s.whatsapp.net") {
                if let Err(err) = archive.put_lid(&lid_str, &pn_str) {
                    log::debug!("group participant put_lid failed: {err}");
                }
                if let Err(err) = reconcile_lid(archive.conn(), &lid_str, &pn_str) {
                    log::debug!("group participant reconcile_lid failed: {err}");
                }
                pairs.push((lid_str, pn_str));
            }
        }
    }
    (updated, pairs)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_numeric_group_fallback_titles() {
        assert!(is_numeric_group_fallback("", "120363012345@g.us"));
        assert!(is_numeric_group_fallback("120363012345", "120363012345@g.us"));
        assert!(is_numeric_group_fallback("15551234567-1531234567", "15551234567-1531234567@g.us"));
        assert!(is_numeric_group_fallback("Group", "120363012345@g.us"));
        assert!(!is_numeric_group_fallback("Family Chat", "120363012345@g.us"));
        assert!(!is_numeric_group_fallback("2026 Trip", "120363012345@g.us"));
    }

    #[test]
    fn terminal_errors_and_backoff_behave() {
        assert!(is_terminal_group_error("item-not-found"));
        assert!(is_terminal_group_error("server returned forbidden (403)"));
        assert!(is_terminal_group_error("not-authorized"));
        assert!(!is_terminal_group_error("timeout"));
        assert_eq!(backoff_for_attempt(1), Duration::from_secs(30));
        assert_eq!(backoff_for_attempt(2), Duration::from_secs(60));
        assert_eq!(backoff_for_attempt(10), GROUP_RETRY_MAX);
    }
}
