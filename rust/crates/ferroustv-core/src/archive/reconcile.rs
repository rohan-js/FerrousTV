//! Atomic LID-to-PN chat reconciliation.
//!
//! When WhatsApp resolves a Linked ID (`@lid`) to a canonical phone-number JID
//! (`@s.whatsapp.net`), all archived records stored under `lid_jid` must be
//! folded into `pn_jid` atomically without resurrecting any message covered by
//! a durable deletion barrier in `message_removals`.

use rusqlite::{Connection, OptionalExtension, params};

use super::batch::Batch;

/// Summary of rows touched during a LID reconciliation.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ReconcileReport {
    pub messages_moved: usize,
    pub messages_blocked_by_removal: usize,
    pub chat_merged: bool,
}

/// Atomically merge all rows keyed by `lid_jid` into `pn_jid` inside a [`Batch`].
///
/// Tables reconciled:
/// `lids`, `chats`, `messages`, `message_raw`, `motion_clips`, `messages_fts`,
/// `group_receipts`, `edit_ids`, `polls`, `poll_votes`, `stars`, `message_pins`,
/// `favorites`, `drafts`, `local_chat_labels`, `message_removals`,
/// `pending_message_removals`, `outbound_outbox`, `bsuid_map`, `community_subgroups`.
pub fn reconcile_lid(
    conn: &Connection,
    lid_jid: &str,
    pn_jid: &str,
) -> rusqlite::Result<ReconcileReport> {
    if lid_jid == pn_jid || lid_jid.is_empty() || pn_jid.is_empty() {
        return Ok(ReconcileReport::default());
    }

    let batch = Batch::begin(conn)?;
    let c = batch.conn();

    // Record the mapping.
    c.execute(
        "INSERT INTO lids (lid, pn) VALUES (?1, ?2)
         ON CONFLICT(lid) DO UPDATE SET pn = excluded.pn;",
        params![lid_jid, pn_jid],
    )?;

    // 1. Reconcile durable deletion barriers FIRST so removed messages under
    //    either chat JID cannot be resurrected when messages are moved.
    c.execute(
        "INSERT OR IGNORE INTO message_removals (account, chat, id, removed_at)
         SELECT account, ?2, id, removed_at FROM message_removals WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute(
        "DELETE FROM message_removals WHERE chat = ?1;",
        params![lid_jid],
    )?;

    c.execute(
        "INSERT OR IGNORE INTO pending_message_removals (account, chat, id, queued_at, reason)
         SELECT account, ?2, id, queued_at, reason FROM pending_message_removals WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute(
        "DELETE FROM pending_message_removals WHERE chat = ?1;",
        params![lid_jid],
    )?;

    // Count messages on the LID side that are blocked by a removal barrier.
    let blocked: i64 = c.query_row(
        "SELECT count(*) FROM messages m
         WHERE m.chat = ?1
           AND (
               EXISTS (
                   SELECT 1 FROM message_removals r
                   WHERE r.chat = ?2 AND r.id = m.id
               )
               OR EXISTS (
                   SELECT 1 FROM pending_message_removals pr
                   WHERE pr.chat = ?2 AND pr.id = m.id
               )
           );",
        params![lid_jid, pn_jid],
        |row| row.get(0),
    )?;

    // Drop any LID messages already covered by a removal barrier on `pn_jid`.
    // Note: DELETE FROM messages triggers cascade cleanup on sibling tables.
    c.execute(
        "DELETE FROM messages
         WHERE chat = ?1
           AND (
               EXISTS (
                   SELECT 1 FROM message_removals r
                   WHERE r.chat = ?2 AND r.id = messages.id
               )
               OR EXISTS (
                   SELECT 1 FROM pending_message_removals pr
                   WHERE pr.chat = ?2 AND pr.id = messages.id
               )
           );",
        params![lid_jid, pn_jid],
    )?;

    // Remove FTS rows for LID chat messages that were dropped or are about to move.
    // Re-insert moved FTS rows under `pn_jid` below so `messages_fts` stays in sync.
    c.execute(
        "UPDATE messages_fts SET chat = ?2
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM messages m WHERE m.chat = ?2 AND m.id = messages_fts.msg_id
           )
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = messages_fts.msg_id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = messages_fts.msg_id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM messages_fts WHERE chat = ?1;", params![lid_jid])?;

    // 2. Move sibling tables BEFORE deleting `messages` under `lid_jid` (so the
    //    AFTER DELETE trigger doesn't wipe rows we just migrated!).
    c.execute(
        "INSERT OR IGNORE INTO message_raw (chat, id, raw, thumbnail)
         SELECT ?2, id, raw, thumbnail FROM message_raw
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = message_raw.id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = message_raw.id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM message_raw WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO motion_clips (chat, id, mime, duration_ms, data)
         SELECT ?2, id, mime, duration_ms, data FROM motion_clips
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = motion_clips.id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = motion_clips.id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM motion_clips WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO group_receipts (chat, id, recipient, delivered_at, read_at, played_at)
         SELECT ?2, id, recipient, delivered_at, read_at, played_at FROM group_receipts
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = group_receipts.id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = group_receipts.id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM group_receipts WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO edit_ids (chat, edit_id, message_id, edited_at)
         SELECT ?2, edit_id, message_id, edited_at FROM edit_ids
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = edit_ids.message_id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = edit_ids.message_id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM edit_ids WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO polls (chat, id, question, options_json, selectable_count, created_at)
         SELECT ?2, id, question, options_json, selectable_count, created_at FROM polls
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = polls.id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = polls.id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM polls WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO poll_votes (chat, poll_id, voter, selected_json, voted_at)
         SELECT ?2, poll_id, voter, selected_json, voted_at FROM poll_votes
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = poll_votes.poll_id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = poll_votes.poll_id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM poll_votes WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO stars (chat, id, starred_at)
         SELECT ?2, id, starred_at FROM stars
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = stars.id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = stars.id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM stars WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO message_pins (chat, id, pinned_at, expires_at, pinned_by)
         SELECT ?2, id, pinned_at, expires_at, pinned_by FROM message_pins
         WHERE chat = ?1
           AND NOT EXISTS (
               SELECT 1 FROM message_removals r WHERE r.chat = ?2 AND r.id = message_pins.id
           )
           AND NOT EXISTS (
               SELECT 1 FROM pending_message_removals pr WHERE pr.chat = ?2 AND pr.id = message_pins.id
           );",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM message_pins WHERE chat = ?1;", params![lid_jid])?;

    // 3. Move messages (INSERT OR IGNORE into `pn_jid`, then delete remaining `lid_jid`).
    let moved = c.execute(
        "INSERT OR IGNORE INTO messages (
             chat, id, kind, has_media, has_link, history_order, timestamp,
             sender, sender_name, from_me, content_json, status, quoted_json,
             reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
         )
         SELECT
             ?2, id, kind, has_media, has_link, history_order, timestamp,
             sender, sender_name, from_me, content_json, status, quoted_json,
             reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
         FROM messages
         WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;

    // Important: only delete the `lid_jid` rows from `messages` directly. Because
    // sibling rows were already rewritten to `pn_jid`, the AFTER DELETE trigger
    // scoped to `OLD.chat` (`lid_jid`) will NOT touch the migrated `pn_jid` rows.
    c.execute("DELETE FROM messages WHERE chat = ?1;", params![lid_jid])?;

    // 4. Favorites, drafts, local_chat_labels, outbox, bsuid_map, community_subgroups.
    c.execute(
        "INSERT OR IGNORE INTO favorites (chat, position, updated_at)
         SELECT ?2, position, updated_at FROM favorites WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM favorites WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO drafts (chat, text, quoted_json, updated_at)
         SELECT ?2, text, quoted_json, updated_at FROM drafts WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM drafts WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "INSERT OR IGNORE INTO local_chat_labels (chat, label_id)
         SELECT ?2, label_id FROM local_chat_labels WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM local_chat_labels WHERE chat = ?1;", params![lid_jid])?;

    c.execute(
        "UPDATE outbound_outbox SET chat = ?2 WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute(
        "UPDATE bsuid_map SET chat = ?2 WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute(
        "INSERT OR IGNORE INTO community_subgroups (community_id, chat, is_announcement)
         SELECT community_id, ?2, is_announcement FROM community_subgroups WHERE chat = ?1;",
        params![lid_jid, pn_jid],
    )?;
    c.execute("DELETE FROM community_subgroups WHERE chat = ?1;", params![lid_jid])?;

    // 5. Merge `chats` row (keep newer preview/timestamp, MAX unread, OR flags).
    let chat_merged = merge_chat_rows(c, lid_jid, pn_jid)?;

    batch.commit()?;

    Ok(ReconcileReport {
        messages_moved: moved,
        messages_blocked_by_removal: blocked.max(0) as usize,
        chat_merged,
    })
}

fn merge_chat_rows(conn: &Connection, lid_jid: &str, pn_jid: &str) -> rusqlite::Result<bool> {
    let lid_exists: Option<i64> = conn
        .query_row(
            "SELECT last_timestamp FROM chats WHERE id = ?1;",
            params![lid_jid],
            |row| row.get(0),
        )
        .optional()?;
    let Some(lid_ts) = lid_exists else {
        return Ok(false);
    };

    let pn_exists: Option<i64> = conn
        .query_row(
            "SELECT last_timestamp FROM chats WHERE id = ?1;",
            params![pn_jid],
            |row| row.get(0),
        )
        .optional()?;

    match pn_exists {
        None => {
            conn.execute(
                "UPDATE chats SET id = ?2 WHERE id = ?1;",
                params![lid_jid, pn_jid],
            )?;
        }
        Some(pn_ts) => {
            if lid_ts > pn_ts {
                conn.execute(
                    "UPDATE chats SET
                        last_text      = (SELECT last_text      FROM chats WHERE id = ?1),
                        last_sender    = (SELECT last_sender    FROM chats WHERE id = ?1),
                        last_from_me   = (SELECT last_from_me   FROM chats WHERE id = ?1),
                        last_status    = (SELECT last_status    FROM chats WHERE id = ?1),
                        last_timestamp = (SELECT last_timestamp FROM chats WHERE id = ?1)
                     WHERE id = ?2;",
                    params![lid_jid, pn_jid],
                )?;
            }
            conn.execute(
                "UPDATE chats SET
                    title                = CASE
                        WHEN title = ''
                          OR title = id
                          OR (title NOT GLOB '*[A-Za-z]*' AND (SELECT title FROM chats WHERE id = ?1) GLOB '*[A-Za-z]*')
                        THEN COALESCE(NULLIF((SELECT title FROM chats WHERE id = ?1), ''), title)
                        ELSE title
                    END,
                    unread               = MAX(unread, (SELECT unread FROM chats WHERE id = ?1)),
                    marked_unread        = MAX(marked_unread, (SELECT marked_unread FROM chats WHERE id = ?1)),
                    archived             = MAX(archived, (SELECT archived FROM chats WHERE id = ?1)),
                    pinned               = MAX(pinned, (SELECT pinned FROM chats WHERE id = ?1)),
                    pinned_at            = COALESCE(pinned_at, (SELECT pinned_at FROM chats WHERE id = ?1)),
                    muted_until          = CASE
                        WHEN muted_until IS NULL THEN (SELECT muted_until FROM chats WHERE id = ?1)
                        WHEN (SELECT muted_until FROM chats WHERE id = ?1) IS NULL THEN muted_until
                        ELSE MAX(muted_until, (SELECT muted_until FROM chats WHERE id = ?1))
                    END,
                    favorite             = MAX(favorite, (SELECT favorite FROM chats WHERE id = ?1)),
                    locked               = MAX(locked, (SELECT locked FROM chats WHERE id = ?1)),
                    left                 = MAX(left, (SELECT left FROM chats WHERE id = ?1)),
                    read_only            = MAX(read_only, (SELECT read_only FROM chats WHERE id = ?1)),
                    ephemeral_expiration = COALESCE(ephemeral_expiration, (SELECT ephemeral_expiration FROM chats WHERE id = ?1)),
                    voice_speed          = CASE
                        WHEN voice_speed = 1.0 THEN (SELECT voice_speed FROM chats WHERE id = ?1)
                        ELSE voice_speed
                    END,
                    history_start        = CASE
                        WHEN history_start IS NULL THEN (SELECT history_start FROM chats WHERE id = ?1)
                        WHEN (SELECT history_start FROM chats WHERE id = ?1) IS NULL THEN history_start
                        ELSE MIN(history_start, (SELECT history_start FROM chats WHERE id = ?1))
                    END
                 WHERE id = ?2;",
                params![lid_jid, pn_jid],
            )?;
            conn.execute("DELETE FROM chats WHERE id = ?1;", params![lid_jid])?;
        }
    }

    Ok(true)
}
