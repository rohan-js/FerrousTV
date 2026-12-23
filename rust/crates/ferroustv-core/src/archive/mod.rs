//! Encrypted 4 KiB SQLCipher + FTS5 archive layer for FerrousTV.

pub mod batch;
pub mod encryption;
pub mod fts;
pub mod outbox;
pub mod reconcile;

use std::path::Path;

use anyhow::{Context, Result};
use rusqlite::{Connection, OptionalExtension, params};

pub use batch::Batch;
pub use encryption::{
    CACHE_PAGES_LOW_RAM, CACHE_PAGES_STANDARD, checkpoint_passive, is_plaintext_sqlite,
    key_literal, open_encrypted, shrink_memory,
};
pub use fts::{FtsHit, delete_fts, optimize_fts, sanitize_fts_query, search_fts, upsert_fts};
pub use outbox::{BACKOFF_BASE_SECS, BACKOFF_CAP_SECS, OutboxEntry, backoff_delay_secs};
pub use reconcile::{ReconcileReport, reconcile_lid};

/// Embedded SQLCipher + FTS5 schema initialized on every open.
pub const SCHEMA_SQL: &str = include_str!("schema.sql");

/// Default `history_order` sentinel for live (non-backfilled) messages.
pub const LIVE_HISTORY_ORDER: i64 = i64::MAX;

/// Stored chat row mapped cleanly to/from `chats`.
#[derive(Debug, Clone, PartialEq)]
pub struct ArchivedChat {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub last_text: String,
    pub last_sender: Option<String>,
    pub last_from_me: bool,
    pub last_status: Option<String>,
    pub last_timestamp: i64,
    pub unread: i64,
    pub marked_unread: bool,
    pub archived: bool,
    pub pinned: bool,
    pub pinned_at: Option<i64>,
    pub muted_until: Option<i64>,
    pub favorite: bool,
    pub locked: bool,
    pub left: bool,
    pub read_only: bool,
    pub ephemeral_expiration: Option<i64>,
    pub voice_speed: f64,
    pub history_start: Option<i64>,
}

impl Default for ArchivedChat {
    fn default() -> Self {
        Self {
            id: String::new(),
            kind: "direct".to_string(),
            title: String::new(),
            last_text: String::new(),
            last_sender: None,
            last_from_me: false,
            last_status: None,
            last_timestamp: 0,
            unread: 0,
            marked_unread: false,
            archived: false,
            pinned: false,
            pinned_at: None,
            muted_until: None,
            favorite: false,
            locked: false,
            left: false,
            read_only: false,
            ephemeral_expiration: None,
            voice_speed: 1.0,
            history_start: None,
        }
    }
}

/// Stored message row mapped cleanly to/from `messages` (no BLOBs).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArchivedMessage {
    pub chat: String,
    pub id: String,
    pub kind: String,
    pub has_media: bool,
    pub has_link: bool,
    pub history_order: i64,
    pub timestamp: i64,
    pub sender: Option<String>,
    pub sender_name: Option<String>,
    pub from_me: bool,
    pub content_json: String,
    pub status: String,
    pub quoted_json: Option<String>,
    pub reactions_json: String,
    pub mentions_json: String,
    pub edited: bool,
    pub forwarded: bool,
    pub delivered_at: Option<i64>,
    pub read_at: Option<i64>,
}

impl Default for ArchivedMessage {
    fn default() -> Self {
        Self {
            chat: String::new(),
            id: String::new(),
            kind: "text".to_string(),
            has_media: false,
            has_link: false,
            history_order: LIVE_HISTORY_ORDER,
            timestamp: 0,
            sender: None,
            sender_name: None,
            from_me: false,
            content_json: "{}".to_string(),
            status: "pending".to_string(),
            quoted_json: None,
            reactions_json: "[]".to_string(),
            mentions_json: "[]".to_string(),
            edited: false,
            forwarded: false,
            delivered_at: None,
            read_at: None,
        }
    }
}

/// Keyset pagination cursor for `(timestamp, history_order, rowid)`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MessageCursor {
    pub timestamp: i64,
    pub history_order: i64,
    pub rowid: i64,
}

/// A draft message row from `drafts`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Draft {
    pub chat: String,
    pub text: String,
    pub quoted_json: Option<String>,
    pub updated_at: i64,
}

/// Main handle to the encrypted FerrousTV SQLCipher archive.
pub struct Archive {
    conn: Connection,
}

impl Archive {
    /// Open (or create) the encrypted 4 KiB SQLCipher archive and ensure the
    /// schema is initialized. Fails closed on wrong key or plaintext DB.
    pub fn open(path: &Path, key: &[u8; 32], low_ram: bool) -> Result<Self> {
        let conn = open_encrypted(path, key, low_ram)?;
        conn.execute_batch(SCHEMA_SQL)
            .context("failed to initialize archive schema")?;
        Ok(Self { conn })
    }

    /// Borrow the underlying `rusqlite::Connection`.
    pub fn conn(&self) -> &Connection {
        &self.conn
    }

    /// Begin a savepoint-backed [`Batch`].
    pub fn begin_batch(&self) -> rusqlite::Result<Batch<'_>> {
        Batch::begin(&self.conn)
    }

    /// Commit (end) a savepoint-backed [`Batch`].
    pub fn end_batch(&self, batch: Batch<'_>) -> rusqlite::Result<()> {
        batch.commit()
    }

    /// Insert or update a row in `chats`.
    pub fn upsert_chat(&self, chat: &ArchivedChat) -> rusqlite::Result<()> {
        self.conn.execute(
            "INSERT INTO chats (
                 id, kind, title, last_text, last_sender, last_from_me, last_status,
                 last_timestamp, unread, marked_unread, archived, pinned, pinned_at,
                 muted_until, favorite, locked, left, read_only, ephemeral_expiration,
                 voice_speed, history_start
             ) VALUES (
                 ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                 ?8, ?9, ?10, ?11, ?12, ?13,
                 ?14, ?15, ?16, ?17, ?18, ?19,
                 ?20, ?21
             )
             ON CONFLICT(id) DO UPDATE SET
                 kind                 = excluded.kind,
                 title                = excluded.title,
                 last_text            = excluded.last_text,
                 last_sender          = excluded.last_sender,
                 last_from_me         = excluded.last_from_me,
                 last_status          = excluded.last_status,
                 last_timestamp       = excluded.last_timestamp,
                 unread               = excluded.unread,
                 marked_unread        = excluded.marked_unread,
                 archived             = excluded.archived,
                 pinned               = excluded.pinned,
                 pinned_at            = excluded.pinned_at,
                 muted_until          = excluded.muted_until,
                 favorite             = excluded.favorite,
                 locked               = excluded.locked,
                 left                 = excluded.left,
                 read_only            = excluded.read_only,
                 ephemeral_expiration = excluded.ephemeral_expiration,
                 voice_speed          = excluded.voice_speed,
                 history_start        = excluded.history_start;",
            params![
                chat.id,
                chat.kind,
                chat.title,
                chat.last_text,
                chat.last_sender,
                chat.last_from_me as i64,
                chat.last_status,
                chat.last_timestamp,
                chat.unread,
                chat.marked_unread as i64,
                chat.archived as i64,
                chat.pinned as i64,
                chat.pinned_at,
                chat.muted_until,
                chat.favorite as i64,
                chat.locked as i64,
                chat.left as i64,
                chat.read_only as i64,
                chat.ephemeral_expiration,
                chat.voice_speed,
                chat.history_start,
            ],
        )?;
        Ok(())
    }

    /// List chats ordered by pinned status and recency.
    pub fn list_chats(
        &self,
        include_archived: bool,
        limit: usize,
    ) -> rusqlite::Result<Vec<ArchivedChat>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT id, kind, title, last_text, last_sender, last_from_me, last_status,
                    last_timestamp, unread, marked_unread, archived, pinned, pinned_at,
                    muted_until, favorite, locked, left, read_only, ephemeral_expiration,
                    voice_speed, history_start
             FROM chats
             WHERE (?1 = 1 OR archived = 0)
             ORDER BY archived ASC, pinned DESC, pinned_at DESC, last_timestamp DESC
             LIMIT ?2;",
        )?;
        let rows = stmt.query_map(
            params![include_archived as i64, limit.min(i64::MAX as usize) as i64],
            row_to_chat,
        )?;
        let mut chats = Vec::new();
        for row in rows {
            chats.push(row?);
        }
        Ok(chats)
    }

    /// List chats filtered by `archived` and optional `favorites_only`,
    /// excluding `status@broadcast` and empty `unsupported` placeholders.
    ///
    /// Returns `(chats, has_more)` where `has_more` is computed accurately by
    /// fetching `limit + 1` rows in SQL.
    pub fn list_chats_filtered(
        &self,
        archived: bool,
        favorites_only: bool,
        offset: usize,
        limit: usize,
    ) -> rusqlite::Result<(Vec<ArchivedChat>, bool)> {
        let fetch_limit = limit.saturating_add(1).min(i64::MAX as usize) as i64;
        let offset_i64 = offset.min(i64::MAX as usize) as i64;
        let mut stmt = self.conn.prepare_cached(
            "SELECT id, kind, title, last_text, last_sender, last_from_me, last_status,
                    last_timestamp, unread, marked_unread, archived, pinned, pinned_at,
                    muted_until, favorite, locked, left, read_only, ephemeral_expiration,
                    voice_speed, history_start
             FROM chats
             WHERE archived = ?1
               AND (?2 = 0 OR favorite = 1)
               AND id <> 'status@broadcast'
               AND NOT (last_text = '' AND COALESCE(last_status, '') = 'unsupported')
             ORDER BY pinned DESC, pinned_at DESC, last_timestamp DESC
             LIMIT ?3 OFFSET ?4;",
        )?;
        let rows = stmt.query_map(
            params![archived as i64, favorites_only as i64, fetch_limit, offset_i64],
            row_to_chat,
        )?;
        let mut chats = Vec::new();
        for row in rows {
            chats.push(row?);
        }
        let has_more = chats.len() > limit;
        chats.truncate(limit);
        Ok((chats, has_more))
    }

    /// Upsert a message row along with optional sibling `message_raw` BLOBs and
    /// optional FTS5 body text inside a single savepoint batch.
    pub fn upsert_message(
        &self,
        msg: &ArchivedMessage,
        raw: Option<&[u8]>,
        thumbnail: Option<&[u8]>,
        fts_body: Option<&str>,
    ) -> rusqlite::Result<()> {
        let batch = self.begin_batch()?;
        let c = batch.conn();

        c.execute(
            "INSERT INTO messages (
                 chat, id, kind, has_media, has_link, history_order, timestamp,
                 sender, sender_name, from_me, content_json, status, quoted_json,
                 reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
             ) VALUES (
                 ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                 ?8, ?9, ?10, ?11, ?12, ?13,
                 ?14, ?15, ?16, ?17, ?18, ?19
             )
             ON CONFLICT(chat, id) DO UPDATE SET
                 kind           = excluded.kind,
                 has_media      = excluded.has_media,
                 has_link       = excluded.has_link,
                 history_order  = MIN(messages.history_order, excluded.history_order),
                 timestamp      = excluded.timestamp,
                 sender         = excluded.sender,
                 sender_name    = COALESCE(NULLIF(excluded.sender_name, ''), messages.sender_name),
                 from_me        = excluded.from_me,
                 content_json   = CASE
                     WHEN messages.edited = 1 AND excluded.edited = 0
                     THEN messages.content_json
                     WHEN json_extract(messages.content_json, '$.local_path') IS NOT NULL
                      AND json_extract(excluded.content_json, '$.local_path') IS NULL
                     THEN messages.content_json
                     ELSE excluded.content_json
                 END,
                 status         = CASE
                     WHEN excluded.status = 'failed'
                      AND messages.status IN ('pending', 'failed', '')
                     THEN 'failed'
                     WHEN (CASE excluded.status
                               WHEN 'played' THEN 5
                               WHEN 'read' THEN 4
                               WHEN 'delivered' THEN 3
                               WHEN 'sent' THEN 2
                               WHEN 'pending' THEN 1
                               ELSE 0
                           END)
                          >=
                          (CASE messages.status
                               WHEN 'played' THEN 5
                               WHEN 'read' THEN 4
                               WHEN 'delivered' THEN 3
                               WHEN 'sent' THEN 2
                               WHEN 'pending' THEN 1
                               ELSE 0
                           END)
                     THEN excluded.status
                     ELSE messages.status
                 END,
                 quoted_json    = CASE
                     WHEN messages.edited = 1 AND excluded.edited = 0
                     THEN messages.quoted_json
                     ELSE COALESCE(excluded.quoted_json, messages.quoted_json)
                 END,
                 reactions_json = CASE
                     WHEN excluded.reactions_json = '[]' AND messages.reactions_json <> '[]'
                     THEN messages.reactions_json
                     ELSE excluded.reactions_json
                 END,
                 mentions_json  = CASE
                     WHEN messages.edited = 1 AND excluded.edited = 0
                     THEN messages.mentions_json
                     ELSE excluded.mentions_json
                 END,
                 edited         = MAX(messages.edited, excluded.edited),
                 forwarded      = excluded.forwarded,
                 delivered_at   = COALESCE(excluded.delivered_at, messages.delivered_at),
                 read_at        = COALESCE(excluded.read_at, messages.read_at);",
            params![
                msg.chat,
                msg.id,
                msg.kind,
                msg.has_media as i64,
                msg.has_link as i64,
                msg.history_order,
                msg.timestamp,
                msg.sender,
                msg.sender_name,
                msg.from_me as i64,
                msg.content_json,
                msg.status,
                msg.quoted_json,
                msg.reactions_json,
                msg.mentions_json,
                msg.edited as i64,
                msg.forwarded as i64,
                msg.delivered_at,
                msg.read_at,
            ],
        )?;

        if raw.is_some() || thumbnail.is_some() {
            c.execute(
                "INSERT INTO message_raw (chat, id, raw, thumbnail)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(chat, id) DO UPDATE SET
                     raw       = COALESCE(excluded.raw, message_raw.raw),
                     thumbnail = COALESCE(excluded.thumbnail, message_raw.thumbnail);",
                params![msg.chat, msg.id, raw, thumbnail],
            )?;
        }

        if let Some(body) = fts_body {
            upsert_fts(c, &msg.chat, &msg.id, body)?;
        }

        batch.commit()
    }

    /// List messages for `chat` in descending timeline order using keyset
    /// pagination on `(timestamp, history_order, rowid)`.
    ///
    /// Returns `(messages, next_cursor)` where `next_cursor` can be passed as
    /// `before` to fetch the next older page.
    pub fn list_messages(
        &self,
        chat: &str,
        before: Option<MessageCursor>,
        limit: usize,
    ) -> rusqlite::Result<(Vec<ArchivedMessage>, Option<MessageCursor>)> {
        if limit == 0 {
            return Ok((Vec::new(), None));
        }
        let fetch_limit = limit.saturating_add(1).min(i64::MAX as usize) as i64;
        let mut results: Vec<(MessageCursor, ArchivedMessage)> = Vec::new();

        match before {
            Some(cur) => {
                let mut stmt = self.conn.prepare_cached(
                    "SELECT rowid, chat, id, kind, has_media, has_link, history_order, timestamp,
                            sender, sender_name, from_me, content_json, status, quoted_json,
                            reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
                     FROM messages
                     WHERE chat = ?1
                       AND (timestamp, history_order, rowid) < (?2, ?3, ?4)
                     ORDER BY timestamp DESC, history_order DESC, rowid DESC
                     LIMIT ?5;",
                )?;
                let rows = stmt.query_map(
                    params![chat, cur.timestamp, cur.history_order, cur.rowid, fetch_limit],
                    row_to_message_with_cursor,
                )?;
                for row in rows {
                    results.push(row?);
                }
            }
            None => {
                let mut stmt = self.conn.prepare_cached(
                    "SELECT rowid, chat, id, kind, has_media, has_link, history_order, timestamp,
                            sender, sender_name, from_me, content_json, status, quoted_json,
                            reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
                     FROM messages
                     WHERE chat = ?1
                     ORDER BY timestamp DESC, history_order DESC, rowid DESC
                     LIMIT ?2;",
                )?;
                let rows = stmt.query_map(params![chat, fetch_limit], row_to_message_with_cursor)?;
                for row in rows {
                    results.push(row?);
                }
            }
        }

        let has_more = results.len() > limit;
        results.truncate(limit);
        let next_cursor = if has_more {
            results.last().map(|(c, _)| *c)
        } else {
            None
        };
        let messages = results.into_iter().map(|(_, m)| m).collect();
        Ok((messages, next_cursor))
    }

    /// Record a pending message removal and remove the message from hot tables
    /// and FTS5 inside a batch.
    pub fn queue_message_removal(
        &self,
        account: &str,
        chat: &str,
        id: &str,
        queued_at: i64,
        reason: Option<&str>,
    ) -> rusqlite::Result<()> {
        let batch = self.begin_batch()?;
        let c = batch.conn();
        c.execute(
            "INSERT INTO pending_message_removals (account, chat, id, queued_at, reason)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(account, chat, id) DO UPDATE SET
                 queued_at = excluded.queued_at,
                 reason    = COALESCE(excluded.reason, pending_message_removals.reason);",
            params![account, chat, id, queued_at, reason],
        )?;
        c.execute(
            "DELETE FROM messages WHERE chat = ?1 AND id = ?2;",
            params![chat, id],
        )?;
        batch.commit()
    }

    /// Promote a pending removal to a permanent durable deletion barrier bound
    /// to `account`.
    pub fn confirm_message_removal(
        &self,
        account: &str,
        chat: &str,
        id: &str,
        removed_at: i64,
    ) -> rusqlite::Result<()> {
        let batch = self.begin_batch()?;
        let c = batch.conn();
        c.execute(
            "INSERT OR IGNORE INTO message_removals (account, chat, id, removed_at)
             VALUES (?1, ?2, ?3, ?4);",
            params![account, chat, id, removed_at],
        )?;
        c.execute(
            "DELETE FROM pending_message_removals WHERE account = ?1 AND chat = ?2 AND id = ?3;",
            params![account, chat, id],
        )?;
        c.execute(
            "DELETE FROM messages WHERE chat = ?1 AND id = ?2;",
            params![chat, id],
        )?;
        batch.commit()
    }

    /// Check whether `(account, chat, id)` is blocked by a pending or confirmed
    /// deletion barrier.
    ///
    /// **Fails closed**: if the database query returns an error, this logs the
    /// error and returns `true` so a deleted message is never resurrected.
    pub fn is_message_removed(&self, account: &str, chat: &str, id: &str) -> bool {
        let result: rusqlite::Result<bool> = (|| {
            let confirmed: Option<i64> = self
                .conn
                .query_row(
                    "SELECT 1 FROM message_removals
                     WHERE account = ?1 AND chat = ?2 AND id = ?3 LIMIT 1;",
                    params![account, chat, id],
                    |row| row.get(0),
                )
                .optional()?;
            if confirmed.is_some() {
                return Ok(true);
            }
            let pending: Option<i64> = self
                .conn
                .query_row(
                    "SELECT 1 FROM pending_message_removals
                     WHERE account = ?1 AND chat = ?2 AND id = ?3 LIMIT 1;",
                    params![account, chat, id],
                    |row| row.get(0),
                )
                .optional()?;
            Ok(pending.is_some())
        })();

        match result {
            Ok(removed) => removed,
            Err(err) => {
                log::error!("is_message_removed failed closed: {err}");
                true
            }
        }
    }

    /// Store or update a `lid -> pn` mapping.
    pub fn put_lid(&self, lid: &str, pn: &str) -> rusqlite::Result<()> {
        self.conn.execute(
            "INSERT INTO lids (lid, pn) VALUES (?1, ?2)
             ON CONFLICT(lid) DO UPDATE SET pn = excluded.pn;",
            params![lid, pn],
        )?;
        Ok(())
    }

    /// Look up the stored `pn` for a `lid`, if one was learned earlier.
    pub fn get_lid(&self, lid: &str) -> rusqlite::Result<Option<String>> {
        self.conn
            .query_row(
                "SELECT pn FROM lids WHERE lid = ?1;",
                params![lid],
                |row| row.get(0),
            )
            .optional()
    }

    /// Read a key from `meta`.
    pub fn get_meta(&self, key: &str) -> rusqlite::Result<Option<String>> {
        self.conn
            .query_row(
                "SELECT value FROM meta WHERE key = ?1;",
                params![key],
                |row| row.get(0),
            )
            .optional()
    }

    /// Upsert a key/value pair into `meta`.
    pub fn set_meta(&self, key: &str, value: &str) -> rusqlite::Result<()> {
        self.conn.execute(
            "INSERT INTO meta (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value;",
            params![key, value],
        )?;
        Ok(())
    }

    /// Deletes all archived account content (chats, messages, media metadata, sync state)
    /// while preserving the `meta` table (device settings, app-lock hash).
    ///
    /// Used on logout / account removal so a re-paired account never inherits the
    /// previous account's chats. Runs in one transaction.
    pub fn clear_content(&self) -> rusqlite::Result<()> {
        let tx = self.conn.unchecked_transaction()?;
        // Order matters: child tables first, then chats/messages.
        for table in [
            "message_raw",
            "motion_clips",
            "group_receipts",
            "edit_ids",
            "polls",
            "poll_votes",
            "stars",
            "message_pins",
            "favorites",
            "favorite_changes",
            "local_chat_labels",
            "local_labels",
            "drafts",
            "stickers",
            "statuses",
            "community_subgroups",
            "communities",
            "outbound_outbox",
            "chat_removals",
            "message_removals",
            "pending_message_removals",
            "contacts",
            "lids",
            "bsuid_map",
            "messages",
            "chats",
        ] {
            tx.execute(&format!("DELETE FROM {table};"), [])?;
        }
        tx.commit()
    }

    /// Save or clear a chat draft. Empty `text` (with no quote) deletes the draft.
    pub fn save_draft(
        &self,
        chat: &str,
        text: &str,
        quoted_json: Option<&str>,
        updated_at: i64,
    ) -> rusqlite::Result<()> {
        if text.is_empty() && quoted_json.is_none() {
            self.conn
                .execute("DELETE FROM drafts WHERE chat = ?1;", params![chat])?;
        } else {
            self.conn.execute(
                "INSERT INTO drafts (chat, text, quoted_json, updated_at)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(chat) DO UPDATE SET
                     text        = excluded.text,
                     quoted_json = excluded.quoted_json,
                     updated_at  = excluded.updated_at;",
                params![chat, text, quoted_json, updated_at],
            )?;
        }
        Ok(())
    }

    /// Load all saved drafts.
    pub fn load_drafts(&self) -> rusqlite::Result<Vec<Draft>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT chat, text, quoted_json, updated_at FROM drafts ORDER BY updated_at DESC;",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(Draft {
                chat: row.get(0)?,
                text: row.get(1)?,
                quoted_json: row.get(2)?,
                updated_at: row.get(3)?,
            })
        })?;
        let mut drafts = Vec::new();
        for row in rows {
            drafts.push(row?);
        }
        Ok(drafts)
    }

    /// Insert or update a contact's display/push name metadata.
    pub fn upsert_contact(
        &self,
        jid: &str,
        push_name: Option<&str>,
        full_name: Option<&str>,
        first_name: Option<&str>,
    ) -> Result<()> {
        let display_name = full_name
            .filter(|s| !s.is_empty())
            .or_else(|| first_name.filter(|s| !s.is_empty()));
        let push_name = push_name.filter(|s| !s.is_empty());
        let updated_at = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);
        self.conn
            .execute(
                "INSERT INTO contacts (id, display_name, push_name, updated_at)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(id) DO UPDATE SET
                     display_name = COALESCE(NULLIF(excluded.display_name, ''), contacts.display_name),
                     push_name    = COALESCE(NULLIF(excluded.push_name, ''), contacts.push_name),
                     updated_at   = excluded.updated_at;",
                params![jid, display_name, push_name, updated_at],
            )
            .context("failed to upsert contact")?;
        Ok(())
    }

    /// Look up the best available human-readable name for a contact JID.
    pub fn contact_name(&self, jid: &str) -> Result<Option<String>> {
        self.conn
            .query_row(
                "SELECT COALESCE(NULLIF(display_name, ''), NULLIF(verified_name, ''), NULLIF(push_name, ''))
                 FROM contacts
                 WHERE id = ?1;",
                params![jid],
                |row| row.get(0),
            )
            .optional()
            .context("failed to query contact name")
    }

    /// List subscribed/archived newsletter channels (`@newsletter` JIDs).
    pub fn list_channels(&self, limit: usize) -> Result<Vec<ArchivedChat>> {
        let mut stmt = self
            .conn
            .prepare_cached(
                "SELECT id, kind, title, last_text, last_sender, last_from_me, last_status,
                        last_timestamp, unread, marked_unread, archived, pinned, pinned_at,
                        muted_until, favorite, locked, left, read_only, ephemeral_expiration,
                        voice_speed, history_start
                 FROM chats
                 WHERE id LIKE '%@newsletter'
                 ORDER BY pinned DESC, pinned_at DESC, last_timestamp DESC
                 LIMIT ?1;",
            )
            .context("failed to prepare list_channels")?;
        let rows = stmt
            .query_map(params![limit.min(i64::MAX as usize) as i64], row_to_chat)
            .context("failed to query channels")?;
        let mut channels = Vec::new();
        for row in rows {
            channels.push(row.context("failed to decode channel row")?);
        }
        Ok(channels)
    }

    /// List call log entries (`kind = 'call'`) ordered newest-first.
    pub fn list_calls(&self, limit: usize) -> Result<Vec<ArchivedMessage>> {
        let mut stmt = self
            .conn
            .prepare_cached(
                "SELECT rowid, chat, id, kind, has_media, has_link, history_order, timestamp,
                        sender, sender_name, from_me, content_json, status, quoted_json,
                        reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
                 FROM messages
                 WHERE kind = 'call'
                 ORDER BY timestamp DESC, rowid DESC
                 LIMIT ?1;",
            )
            .context("failed to prepare list_calls")?;
        let rows = stmt
            .query_map(
                params![limit.min(i64::MAX as usize) as i64],
                row_to_message_with_cursor,
            )
            .context("failed to query calls")?;
        let mut calls = Vec::new();
        for row in rows {
            let (_, msg) = row.context("failed to decode call row")?;
            calls.push(msg);
        }
        Ok(calls)
    }

    /// Look up the keyset pagination cursor for a specific message ID within a chat.
    pub fn message_cursor_for_id(
        &self,
        chat_id: &str,
        msg_id: &str,
    ) -> Result<Option<MessageCursor>> {
        self.conn
            .query_row(
                "SELECT timestamp, history_order, rowid
                 FROM messages
                 WHERE chat = ?1 AND id = ?2
                 LIMIT 1;",
                params![chat_id, msg_id],
                |row| {
                    Ok(MessageCursor {
                        timestamp: row.get(0)?,
                        history_order: row.get(1)?,
                        rowid: row.get(2)?,
                    })
                },
            )
            .optional()
            .context("failed to query message cursor")
    }

    /// Release unused memory and run a passive WAL checkpoint.
    pub fn shrink_and_checkpoint(&self) -> Result<(i64, i64, i64)> {
        let stats = checkpoint_passive(&self.conn)?;
        shrink_memory(&self.conn)?;
        Ok(stats)
    }
}

fn row_to_chat(row: &rusqlite::Row<'_>) -> rusqlite::Result<ArchivedChat> {
    Ok(ArchivedChat {
        id: row.get(0)?,
        kind: row.get(1)?,
        title: row.get(2)?,
        last_text: row.get(3)?,
        last_sender: row.get(4)?,
        last_from_me: row.get::<_, i64>(5)? != 0,
        last_status: row.get(6)?,
        last_timestamp: row.get(7)?,
        unread: row.get(8)?,
        marked_unread: row.get::<_, i64>(9)? != 0,
        archived: row.get::<_, i64>(10)? != 0,
        pinned: row.get::<_, i64>(11)? != 0,
        pinned_at: row.get(12)?,
        muted_until: row.get(13)?,
        favorite: row.get::<_, i64>(14)? != 0,
        locked: row.get::<_, i64>(15)? != 0,
        left: row.get::<_, i64>(16)? != 0,
        read_only: row.get::<_, i64>(17)? != 0,
        ephemeral_expiration: row.get(18)?,
        voice_speed: row.get(19)?,
        history_start: row.get(20)?,
    })
}

fn row_to_message_with_cursor(
    row: &rusqlite::Row<'_>,
) -> rusqlite::Result<(MessageCursor, ArchivedMessage)> {
    let rowid: i64 = row.get(0)?;
    let msg = ArchivedMessage {
        chat: row.get(1)?,
        id: row.get(2)?,
        kind: row.get(3)?,
        has_media: row.get::<_, i64>(4)? != 0,
        has_link: row.get::<_, i64>(5)? != 0,
        history_order: row.get(6)?,
        timestamp: row.get(7)?,
        sender: row.get(8)?,
        sender_name: row.get(9)?,
        from_me: row.get::<_, i64>(10)? != 0,
        content_json: row.get(11)?,
        status: row.get(12)?,
        quoted_json: row.get(13)?,
        reactions_json: row.get(14)?,
        mentions_json: row.get(15)?,
        edited: row.get::<_, i64>(16)? != 0,
        forwarded: row.get::<_, i64>(17)? != 0,
        delivered_at: row.get(18)?,
        read_at: row.get(19)?,
    };
    let cursor = MessageCursor {
        timestamp: msg.timestamp,
        history_order: msg.history_order,
        rowid,
    };
    Ok((cursor, msg))
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn test_key(seed: u8) -> [u8; 32] {
        [seed; 32]
    }

    #[test]
    fn encryption_fails_closed_on_wrong_key_and_plaintext() {
        let dir = tempdir().unwrap();
        let db_path = dir.path().join("archive.db");

        // Create encrypted DB with key 1.
        {
            let archive = Archive::open(&db_path, &test_key(1), true).unwrap();
            archive.set_meta("owner", "tv-box").unwrap();
        }
        assert!(!is_plaintext_sqlite(&db_path).unwrap());

        // Opening with key 2 must fail closed.
        let wrong = Archive::open(&db_path, &test_key(2), true);
        assert!(wrong.is_err(), "wrong key must fail closed");

        // Opening a plaintext SQLite file must fail closed.
        let plain_path = dir.path().join("plain.db");
        {
            let conn = Connection::open(&plain_path).unwrap();
            conn.execute_batch("CREATE TABLE t (x INT);").unwrap();
        }
        assert!(is_plaintext_sqlite(&plain_path).unwrap());
        let refused = Archive::open(&plain_path, &test_key(1), true);
        assert!(refused.is_err(), "plaintext SQLite must be refused");
    }

    #[test]
    fn key_literal_formats_64_hex_chars() {
        let lit = key_literal(&test_key(0xab));
        assert_eq!(lit.len(), 67);
        assert!(lit.starts_with("x'"));
        assert!(lit.ends_with('\''));
        assert!(lit.contains("ababab"));
    }

    #[test]
    fn nested_batch_rollback_is_scoped() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("batch.db"), &test_key(3), true).unwrap();

        let outer = archive.begin_batch().unwrap();
        archive.set_meta("outer", "kept").unwrap();

        {
            let inner = archive.begin_batch().unwrap();
            archive.set_meta("inner", "dropped").unwrap();
            drop(inner); // rolls back only inner savepoint
        }

        archive.end_batch(outer).unwrap();

        assert_eq!(archive.get_meta("outer").unwrap().as_deref(), Some("kept"));
        assert_eq!(archive.get_meta("inner").unwrap(), None);
    }

    #[test]
    fn fts5_accent_insensitive_and_prefix_search() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("fts.db"), &test_key(4), false).unwrap();

        let msg = ArchivedMessage {
            chat: "c1@s.whatsapp.net".to_string(),
            id: "m1".to_string(),
            timestamp: 100,
            ..Default::default()
        };
        archive
            .upsert_message(&msg, None, None, Some("Café résumé scheduled for tomorrow"))
            .unwrap();

        // Accent-insensitive search.
        let hits = search_fts(archive.conn(), "cafe resume", None, 10).unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].msg_id, "m1");

        // 2/3-char prefix search.
        let prefix_hits = search_fts(archive.conn(), "sch", Some("c1@s.whatsapp.net"), 10).unwrap();
        assert_eq!(prefix_hits.len(), 1);

        // Chat filter excludes non-matching chats.
        let other = search_fts(archive.conn(), "cafe", Some("other@s.whatsapp.net"), 10).unwrap();
        assert!(other.is_empty());

        optimize_fts(archive.conn()).unwrap();
    }

    #[test]
    fn lid_reconcile_merges_and_respects_deletion_barrier() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("lid.db"), &test_key(5), true).unwrap();

        let lid = "12345@lid";
        let pn = "15551234567@s.whatsapp.net";
        let acct = "me@s.whatsapp.net";

        archive
            .upsert_chat(&ArchivedChat {
                id: lid.to_string(),
                title: "Alice LID".to_string(),
                last_text: "hello from lid".to_string(),
                last_timestamp: 200,
                unread: 2,
                ..Default::default()
            })
            .unwrap();
        archive
            .upsert_chat(&ArchivedChat {
                id: pn.to_string(),
                title: "Alice PN".to_string(),
                last_text: "older".to_string(),
                last_timestamp: 100,
                unread: 1,
                ..Default::default()
            })
            .unwrap();

        // Message that should migrate along with its raw BLOB + FTS entry.
        archive
            .upsert_message(
                &ArchivedMessage {
                    chat: lid.to_string(),
                    id: "keep1".to_string(),
                    timestamp: 200,
                    ..Default::default()
                },
                Some(b"rawbytes"),
                Some(b"thumb"),
                Some("migrated message"),
            )
            .unwrap();

        // Message that is already blocked by a deletion barrier on `pn`.
        archive
            .upsert_message(
                &ArchivedMessage {
                    chat: lid.to_string(),
                    id: "deleted1".to_string(),
                    timestamp: 150,
                    ..Default::default()
                },
                Some(b"should_drop"),
                None,
                Some("ghost message"),
            )
            .unwrap();
        archive
            .confirm_message_removal(acct, pn, "deleted1", 190)
            .unwrap();

        let report = reconcile_lid(archive.conn(), lid, pn).unwrap();
        assert!(report.chat_merged);
        assert_eq!(report.messages_moved, 1);
        assert_eq!(report.messages_blocked_by_removal, 1);

        let (msgs, _) = archive.list_messages(pn, None, 10).unwrap();
        assert_eq!(msgs.len(), 1);
        assert_eq!(msgs[0].id, "keep1");

        // Raw blob survived migration (trigger on lid delete didn't wipe pn row).
        let raw_len: i64 = archive
            .conn()
            .query_row(
                "SELECT length(raw) FROM message_raw WHERE chat = ?1 AND id = 'keep1';",
                params![pn],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(raw_len, 8);

        // Merged chat keeps newer preview and max unread count (avoids double-counting).
        let chats = archive.list_chats(true, 10).unwrap();
        assert_eq!(chats.len(), 1);
        assert_eq!(chats[0].id, pn);
        assert_eq!(chats[0].last_text, "hello from lid");
        assert_eq!(chats[0].unread, 2);

        // FTS migrated and ghost removed.
        assert_eq!(search_fts(archive.conn(), "migrated", Some(pn), 5).unwrap().len(), 1);
        assert!(search_fts(archive.conn(), "ghost", None, 5).unwrap().is_empty());
    }

    #[test]
    fn deletion_barrier_tracks_pending_and_confirmed_and_fails_closed() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("del.db"), &test_key(6), true).unwrap();

        archive
            .queue_message_removal("acct", "c1", "m1", 10, Some("revoke"))
            .unwrap();
        assert!(archive.is_message_removed("acct", "c1", "m1"));
        assert!(!archive.is_message_removed("acct", "c1", "m2"));

        archive.confirm_message_removal("acct", "c1", "m1", 20).unwrap();
        assert!(archive.is_message_removed("acct", "c1", "m1"));

        // Dropping the table simulates a DB error -> must fail closed (return true).
        archive
            .conn()
            .execute_batch("DROP TABLE message_removals;")
            .unwrap();
        assert!(archive.is_message_removed("acct", "c1", "m2"));
    }

    #[test]
    fn outbox_exponential_backoff_is_capped() {
        assert_eq!(backoff_delay_secs(0), 2);
        assert_eq!(backoff_delay_secs(1), 2);
        assert_eq!(backoff_delay_secs(2), 4);
        assert_eq!(backoff_delay_secs(3), 8);
        assert_eq!(backoff_delay_secs(10), 300);

        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("outbox.db"), &test_key(7), true).unwrap();

        outbox::enqueue(archive.conn(), "o1", "c1", "{\"text\":\"hi\"}", 1000).unwrap();
        assert_eq!(outbox::due_entries(archive.conn(), 1000, 10).unwrap().len(), 1);

        let next = outbox::mark_attempt_failed(archive.conn(), "o1", 1000, "timeout")
            .unwrap()
            .unwrap();
        assert_eq!(next, 1002);
        assert!(outbox::due_entries(archive.conn(), 1001, 10).unwrap().is_empty());
        assert_eq!(outbox::due_entries(archive.conn(), 1002, 10).unwrap().len(), 1);

        assert!(outbox::mark_sent_and_remove(archive.conn(), "o1").unwrap());
        assert!(outbox::due_entries(archive.conn(), 9999, 10).unwrap().is_empty());
    }

    #[test]
    fn list_chats_filtered_finds_archived_and_favorite_chats_in_sql() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("filter.db"), &test_key(8), true).unwrap();

        // Populate many newer unarchived, non-favorite chats so a naive LIMIT
        // before filtering would miss archived/favorite chats.
        for i in 0..30 {
            archive
                .upsert_chat(&ArchivedChat {
                    id: format!("c{i}@s.whatsapp.net"),
                    title: format!("Chat {i}"),
                    last_text: "hello".to_string(),
                    last_timestamp: 1000 + i,
                    ..Default::default()
                })
                .unwrap();
        }
        // Excluded entries.
        archive
            .upsert_chat(&ArchivedChat {
                id: "status@broadcast".to_string(),
                title: "Status".to_string(),
                last_text: "story".to_string(),
                last_timestamp: 9999,
                favorite: true,
                ..Default::default()
            })
            .unwrap();
        archive
            .upsert_chat(&ArchivedChat {
                id: "ghost@s.whatsapp.net".to_string(),
                title: "Ghost".to_string(),
                last_text: String::new(),
                last_status: Some("unsupported".to_string()),
                last_timestamp: 9998,
                favorite: true,
                ..Default::default()
            })
            .unwrap();
        // Empty chat with NULL last_status must remain visible.
        archive
            .upsert_chat(&ArchivedChat {
                id: "newfav@s.whatsapp.net".to_string(),
                title: "New Favorite".to_string(),
                last_text: String::new(),
                last_status: None,
                last_timestamp: 50,
                favorite: true,
                ..Default::default()
            })
            .unwrap();
        // Older favorite and older archived chats.
        archive
            .upsert_chat(&ArchivedChat {
                id: "fav@s.whatsapp.net".to_string(),
                title: "Old Favorite".to_string(),
                last_text: "hi fav".to_string(),
                last_timestamp: 100,
                favorite: true,
                ..Default::default()
            })
            .unwrap();
        archive
            .upsert_chat(&ArchivedChat {
                id: "arch1@s.whatsapp.net".to_string(),
                title: "Archived 1".to_string(),
                last_text: "old".to_string(),
                last_timestamp: 20,
                archived: true,
                ..Default::default()
            })
            .unwrap();
        archive
            .upsert_chat(&ArchivedChat {
                id: "arch2@s.whatsapp.net".to_string(),
                title: "Archived 2".to_string(),
                last_text: "older".to_string(),
                last_timestamp: 10,
                archived: true,
                favorite: true,
                ..Default::default()
            })
            .unwrap();

        let (favs, has_more) = archive.list_chats_filtered(false, true, 0, 1).unwrap();
        assert_eq!(favs.len(), 1);
        assert_eq!(favs[0].id, "fav@s.whatsapp.net");
        assert!(has_more);

        let (favs_page2, has_more_p2) = archive.list_chats_filtered(false, true, 1, 5).unwrap();
        assert_eq!(favs_page2.len(), 1);
        assert_eq!(favs_page2[0].id, "newfav@s.whatsapp.net");
        assert!(!has_more_p2);

        let (archived_chats, arch_more) = archive.list_chats_filtered(true, false, 0, 10).unwrap();
        assert_eq!(archived_chats.len(), 2);
        assert_eq!(archived_chats[0].id, "arch1@s.whatsapp.net");
        assert_eq!(archived_chats[1].id, "arch2@s.whatsapp.net");
        assert!(!arch_more);

        let (arch_favs, arch_favs_more) = archive.list_chats_filtered(true, true, 0, 10).unwrap();
        assert_eq!(arch_favs.len(), 1);
        assert_eq!(arch_favs[0].id, "arch2@s.whatsapp.net");
        assert!(!arch_favs_more);
    }

    #[test]
    fn upsert_message_preserves_status_local_path_reactions_quote_and_edited() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("upsert.db"), &test_key(9), true).unwrap();

        let original = ArchivedMessage {
            chat: "c1@s.whatsapp.net".to_string(),
            id: "m1".to_string(),
            kind: "audio".to_string(),
            has_media: true,
            timestamp: 100,
            content_json: r#"{"kind":"audio","local_path":"/data/media/m1.ogg"}"#.to_string(),
            status: "played".to_string(),
            quoted_json: Some(r#"{"id":"q1"}"#.to_string()),
            reactions_json: r#"[{"emoji":"👍","sender":"a"}]"#.to_string(),
            edited: true,
            ..Default::default()
        };
        archive
            .upsert_message(&original, None, None, Some("voice note transcript"))
            .unwrap();

        // Stale sync update tries to downgrade status, wipe local_path,
        // clear reactions/quote, and unset edited.
        let stale = ArchivedMessage {
            chat: "c1@s.whatsapp.net".to_string(),
            id: "m1".to_string(),
            kind: "audio".to_string(),
            has_media: true,
            timestamp: 100,
            content_json: r#"{"kind":"audio","local_path":null}"#.to_string(),
            status: "delivered".to_string(),
            quoted_json: None,
            reactions_json: "[]".to_string(),
            edited: false,
            ..Default::default()
        };
        archive.upsert_message(&stale, None, None, None).unwrap();

        let (msgs, _) = archive.list_messages("c1@s.whatsapp.net", None, 10).unwrap();
        assert_eq!(msgs.len(), 1);
        let stored = &msgs[0];
        assert_eq!(stored.status, "played");
        assert_eq!(stored.content_json, original.content_json);
        assert_eq!(stored.quoted_json, original.quoted_json);
        assert_eq!(stored.reactions_json, original.reactions_json);
        assert!(stored.edited);

        // Deleting from `messages` directly also cleans up `messages_fts` via trigger.
        archive
            .conn()
            .execute(
                "DELETE FROM messages WHERE chat = ?1 AND id = ?2;",
                params!["c1@s.whatsapp.net", "m1"],
            )
            .unwrap();
        assert!(
            search_fts(archive.conn(), "transcript", None, 5)
                .unwrap()
                .is_empty()
        );
    }
}
