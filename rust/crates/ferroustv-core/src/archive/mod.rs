//! Encrypted 4 KiB SQLCipher + FTS5 archive layer for FerrousTV.

pub mod batch;
pub mod encryption;
pub mod fts;
pub mod outbox;
pub mod reconcile;

use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result};
use rusqlite::{Connection, OptionalExtension, params};

use crate::model::{CallLogEntry, CallStatus, Content, StatusUpdate};

pub use batch::Batch;
pub use encryption::{
    CACHE_PAGES_LOW_RAM, CACHE_PAGES_STANDARD, checkpoint_passive, is_plaintext_sqlite,
    key_literal, open_encrypted, shrink_memory,
};
pub use fts::{FtsHit, delete_fts, optimize_fts, sanitize_fts_query, search_fts, upsert_fts};
pub use outbox::{BACKOFF_BASE_SECS, BACKOFF_CAP_SECS, OutboxEntry, backoff_delay_secs};
pub use reconcile::{ReconcileReport, reconcile_lid, reconcile_lid_for_account};

/// Embedded SQLCipher + FTS5 schema initialized on every open.
pub const SCHEMA_SQL: &str = include_str!("schema.sql");

/// Default `history_order` sentinel for live (non-backfilled) messages.
pub const LIVE_HISTORY_ORDER: i64 = i64::MAX;

/// Declarative backwards-compatible column additions applied on every open
/// using `PRAGMA table_info(<table>)` + `ALTER TABLE ... ADD COLUMN`.
const MIGRATIONS: &[(&str, &str, &str)] = &[
    ("messages", "local_path", "TEXT"),
    ("chats", "pin_updated_at", "INTEGER"),
    ("chats", "mute_updated_at", "INTEGER"),
    ("chats", "lock_updated_at", "INTEGER"),
    ("chats", "archive_updated_at", "INTEGER"),
    ("chats", "group_subject_known", "INTEGER NOT NULL DEFAULT 0"),
    ("chats", "pending_read", "INTEGER NOT NULL DEFAULT 0"),
    ("chats", "pending_unread", "INTEGER NOT NULL DEFAULT 0"),
    ("chats", "read_through", "INTEGER NOT NULL DEFAULT 0"),
    ("chats", "unread_mention", "INTEGER NOT NULL DEFAULT 0"),
    ("chats", "avatar_hash", "TEXT"),
    ("statuses", "sender_name", "TEXT"),
    ("statuses", "from_me", "INTEGER NOT NULL DEFAULT 0"),
    ("statuses", "background_argb", "INTEGER NOT NULL DEFAULT 0"),
    ("statuses", "local_path", "TEXT"),
    ("statuses", "download_failed", "INTEGER NOT NULL DEFAULT 0"),
    ("statuses", "raw", "BLOB"),
];

const POST_MIGRATION_SQL: &str = "
CREATE INDEX IF NOT EXISTS statuses_by_sender_time
    ON statuses (sender, timestamp);
CREATE INDEX IF NOT EXISTS messages_pending_sent_by_id
    ON messages (id)
    WHERE status IN ('pending', 'sent');
DROP TRIGGER IF EXISTS trg_messages_after_delete;
CREATE TRIGGER trg_messages_after_delete
AFTER DELETE ON messages
BEGIN
    DELETE FROM message_raw      WHERE chat = OLD.chat AND id = OLD.id;
    DELETE FROM motion_clips     WHERE chat = OLD.chat AND id = OLD.id;
    DELETE FROM group_receipts   WHERE chat = OLD.chat AND id = OLD.id;
    DELETE FROM group_recipients WHERE chat = OLD.chat AND msg_id = OLD.id;
    DELETE FROM edit_ids         WHERE chat = OLD.chat AND message_id = OLD.id;
    DELETE FROM polls            WHERE chat = OLD.chat AND id = OLD.id;
    DELETE FROM poll_votes       WHERE chat = OLD.chat AND poll_id = OLD.id;
    DELETE FROM stars            WHERE chat = OLD.chat AND id = OLD.id;
    DELETE FROM message_pins     WHERE chat = OLD.chat AND id = OLD.id;
    DELETE FROM messages_fts     WHERE rowid IN (
        SELECT fts_rowid FROM messages_fts_map WHERE chat = OLD.chat AND msg_id = OLD.id
    );
    DELETE FROM messages_fts_map WHERE chat = OLD.chat AND msg_id = OLD.id;
END;
";

const CHAT_SELECT_COLS: &str = "\
    id, kind, title, last_text, last_sender, last_from_me, last_status, \
    last_timestamp, unread, marked_unread, archived, pinned, pinned_at, \
    muted_until, favorite, locked, left, read_only, ephemeral_expiration, \
    voice_speed, history_start, unread_mention, group_subject_known, avatar_hash";

const MESSAGE_SELECT_COLS: &str = "\
    m.rowid, m.chat, m.id, m.kind, m.has_media, m.has_link, m.history_order, m.timestamp, \
    m.sender, m.sender_name, m.from_me, m.content_json, m.local_path, m.status, m.quoted_json, \
    m.reactions_json, m.mentions_json, m.edited, m.forwarded, m.delivered_at, m.read_at, \
    EXISTS(SELECT 1 FROM stars s WHERE s.chat = m.chat AND s.id = m.id) AS starred, \
    EXISTS(SELECT 1 FROM message_pins p WHERE p.chat = m.chat AND p.id = m.id) AS pinned, \
    EXISTS(SELECT 1 FROM message_raw r WHERE r.chat = m.chat AND r.id = m.id AND r.thumbnail IS NOT NULL) AS has_thumbnail";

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
    pub unread_mention: bool,
    pub group_subject_known: bool,
    pub avatar_hash: Option<String>,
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
            unread_mention: false,
            group_subject_known: false,
            avatar_hash: None,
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
    pub local_path: Option<String>,
    pub status: String,
    pub quoted_json: Option<String>,
    pub reactions_json: String,
    pub mentions_json: String,
    pub edited: bool,
    pub forwarded: bool,
    pub delivered_at: Option<i64>,
    pub read_at: Option<i64>,
    pub starred: bool,
    pub pinned: bool,
    pub has_thumbnail: bool,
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
            local_path: None,
            status: "pending".to_string(),
            quoted_json: None,
            reactions_json: "[]".to_string(),
            mentions_json: "[]".to_string(),
            edited: false,
            forwarded: false,
            delivered_at: None,
            read_at: None,
            starred: false,
            pinned: false,
            has_thumbnail: false,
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
    /// Open (or create) the encrypted 4 KiB SQLCipher archive, initialize the
    /// schema, and run backwards-compatible column/index/FTS migrations.
    /// Fails closed on wrong key or plaintext DB.
    pub fn open(path: &Path, key: &[u8; 32], low_ram: bool) -> Result<Self> {
        let conn = open_encrypted(path, key, low_ram)?;
        conn.execute_batch(SCHEMA_SQL)
            .context("failed to initialize archive schema")?;
        run_migrations(&conn).context("failed to run archive schema migrations")?;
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

    /// Insert or update a row in `chats`, protecting timestamp-ordered flags
    /// (`archived`, `pinned`, `muted_until`, `locked`) from stale snapshots and
    /// never overwriting a non-empty real name with an empty or numeric fallback.
    pub fn upsert_chat(&self, chat: &ArchivedChat) -> rusqlite::Result<()> {
        self.conn.execute(
            "INSERT INTO chats (
                 id, kind, title, last_text, last_sender, last_from_me, last_status,
                 last_timestamp, unread, marked_unread, archived, pinned, pinned_at,
                 muted_until, favorite, locked, left, read_only, ephemeral_expiration,
                 voice_speed, history_start, unread_mention, group_subject_known, avatar_hash
             ) VALUES (
                 ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                 ?8, ?9, ?10, ?11, ?12, ?13,
                 ?14, ?15, ?16, ?17, ?18, ?19,
                 ?20, ?21, ?22, ?23, ?24
             )
             ON CONFLICT(id) DO UPDATE SET
                 kind                 = excluded.kind,
                 title                = CASE
                     WHEN excluded.title = '' OR excluded.title = excluded.id THEN chats.title
                     WHEN chats.title <> ''
                      AND chats.title <> chats.id
                      AND chats.title GLOB '*[A-Za-z]*'
                      AND NOT (excluded.title GLOB '*[A-Za-z]*')
                     THEN chats.title
                     ELSE excluded.title
                 END,
                 group_subject_known  = MAX(chats.group_subject_known, excluded.group_subject_known),
                 last_text            = excluded.last_text,
                 last_sender          = excluded.last_sender,
                 last_from_me         = excluded.last_from_me,
                 last_status          = excluded.last_status,
                 last_timestamp       = excluded.last_timestamp,
                 unread               = excluded.unread,
                 marked_unread        = excluded.marked_unread,
                 unread_mention       = excluded.unread_mention,
                 archived             = CASE WHEN chats.archive_updated_at IS NULL THEN excluded.archived ELSE chats.archived END,
                 pinned               = CASE WHEN chats.pin_updated_at IS NULL THEN excluded.pinned ELSE chats.pinned END,
                 pinned_at            = CASE WHEN chats.pin_updated_at IS NULL THEN excluded.pinned_at ELSE chats.pinned_at END,
                 muted_until          = CASE WHEN chats.mute_updated_at IS NULL THEN excluded.muted_until ELSE chats.muted_until END,
                 favorite             = excluded.favorite,
                 locked               = CASE WHEN chats.lock_updated_at IS NULL THEN excluded.locked ELSE chats.locked END,
                 left                 = excluded.left,
                 read_only            = excluded.read_only,
                 avatar_hash          = COALESCE(NULLIF(excluded.avatar_hash, ''), chats.avatar_hash),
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
                chat.unread_mention as i64,
                chat.group_subject_known as i64,
                chat.avatar_hash,
            ],
        )?;
        Ok(())
    }

    /// Update a group's subject name and read-only announcement state.
    pub fn set_group_info(
        &self,
        chat_id: &str,
        name: Option<&str>,
        read_only: bool,
    ) -> Result<()> {
        let clean_name = name.map(str::trim).filter(|s| !s.is_empty());
        self.conn
            .execute(
                "UPDATE chats
                 SET title = COALESCE(?2, title),
                     group_subject_known = CASE WHEN ?2 IS NOT NULL THEN 1 ELSE group_subject_known END,
                     read_only = ?3
                 WHERE id = ?1;",
                params![chat_id, clean_name, read_only as i64],
            )
            .context("failed to update group info")?;
        Ok(())
    }

    /// Apply a pin/unpin state in timestamp order so stale history chunks never overwrite it.
    pub fn set_chat_pinned_at(&self, chat_id: &str, pinned: bool, updated_at: i64) -> Result<()> {
        self.conn
            .execute(
                "UPDATE chats
                 SET pinned = ?2,
                     pinned_at = CASE WHEN ?2 = 1 THEN ?3 ELSE NULL END,
                     pin_updated_at = ?3
                 WHERE id = ?1
                   AND (pin_updated_at IS NULL OR pin_updated_at <= ?3);",
                params![chat_id, pinned as i64, updated_at],
            )
            .context("failed to update chat pin state")?;
        Ok(())
    }

    /// Apply a mute/unmute state in timestamp order.
    pub fn set_chat_muted_at(
        &self,
        chat_id: &str,
        muted_until: Option<i64>,
        updated_at: i64,
    ) -> Result<()> {
        self.conn
            .execute(
                "UPDATE chats
                 SET muted_until = ?2,
                     mute_updated_at = ?3
                 WHERE id = ?1
                   AND (mute_updated_at IS NULL OR mute_updated_at <= ?3);",
                params![chat_id, muted_until, updated_at],
            )
            .context("failed to update chat mute state")?;
        Ok(())
    }

    /// Apply a lock/unlock state in timestamp order.
    pub fn set_chat_locked_at(&self, chat_id: &str, locked: bool, updated_at: i64) -> Result<()> {
        self.conn
            .execute(
                "UPDATE chats
                 SET locked = ?2,
                     lock_updated_at = ?3
                 WHERE id = ?1
                   AND (lock_updated_at IS NULL OR lock_updated_at <= ?3);",
                params![chat_id, locked as i64, updated_at],
            )
            .context("failed to update chat lock state")?;
        Ok(())
    }

    /// Apply an archive/unarchive state in timestamp order.
    pub fn set_chat_archived_at(
        &self,
        chat_id: &str,
        archived: bool,
        updated_at: i64,
    ) -> Result<()> {
        self.conn
            .execute(
                "UPDATE chats
                 SET archived = ?2,
                     archive_updated_at = ?3
                 WHERE id = ?1
                   AND (archive_updated_at IS NULL OR archive_updated_at <= ?3);",
                params![chat_id, archived as i64, updated_at],
            )
            .context("failed to update chat archive state")?;
        Ok(())
    }

    /// Update the cached avatar hash for a chat.
    pub fn set_chat_avatar_hash(&self, chat_id: &str, avatar_hash: Option<&str>) -> Result<()> {
        self.conn
            .execute(
                "UPDATE chats SET avatar_hash = ?2 WHERE id = ?1;",
                params![chat_id, avatar_hash],
            )
            .context("failed to update chat avatar hash")?;
        Ok(())
    }

    /// List chats ordered by pinned status and recency.
    pub fn list_chats(
        &self,
        include_archived: bool,
        limit: usize,
    ) -> rusqlite::Result<Vec<ArchivedChat>> {
        let sql = format!(
            "SELECT {CHAT_SELECT_COLS}
             FROM chats
             WHERE (?1 = 1 OR archived = 0)
             ORDER BY archived ASC, pinned DESC, pinned_at DESC, last_timestamp DESC
             LIMIT ?2;"
        );
        let mut stmt = self.conn.prepare_cached(&sql)?;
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
        let sql = format!(
            "SELECT {CHAT_SELECT_COLS}
             FROM chats
             WHERE archived = ?1
               AND (?2 = 0 OR favorite = 1)
               AND id <> 'status@broadcast'
               AND NOT (last_text = '' AND COALESCE(last_status, '') = 'unsupported')
             ORDER BY pinned DESC, pinned_at DESC, last_timestamp DESC
             LIMIT ?3 OFFSET ?4;"
        );
        let mut stmt = self.conn.prepare_cached(&sql)?;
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
    ///
    /// Preserves the dedicated `local_path` column without relying on JSON1.
    pub fn upsert_message(
        &self,
        msg: &ArchivedMessage,
        raw: Option<&[u8]>,
        thumbnail: Option<&[u8]>,
        fts_body: Option<&str>,
    ) -> rusqlite::Result<()> {
        let batch = self.begin_batch()?;
        let c = batch.conn();

        let effective_local_path = msg
            .local_path
            .as_deref()
            .filter(|s| !s.is_empty());

        c.execute(
            "INSERT INTO messages (
                 chat, id, kind, has_media, has_link, history_order, timestamp,
                 sender, sender_name, from_me, content_json, local_path, status, quoted_json,
                 reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
             ) VALUES (
                 ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                 ?8, ?9, ?10, ?11, ?12, ?13, ?14,
                 ?15, ?16, ?17, ?18, ?19, ?20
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
                     ELSE excluded.content_json
                 END,
                 local_path     = COALESCE(NULLIF(excluded.local_path, ''), messages.local_path),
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
                effective_local_path,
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

    /// Persist a downloaded media file path into the dedicated `messages.local_path` column.
    pub fn set_local_path(&self, chat_id: &str, msg_id: &str, path: &str) -> Result<()> {
        self.conn
            .execute(
                "UPDATE messages SET local_path = ?3 WHERE chat = ?1 AND id = ?2;",
                params![chat_id, msg_id, path],
            )
            .context("failed to update message local_path")?;
        Ok(())
    }

    /// Fetch a single message by `(chat_id, msg_id)` including `starred`, `pinned`,
    /// `has_thumbnail`, and `local_path`.
    pub fn get_message(&self, chat_id: &str, msg_id: &str) -> Result<Option<ArchivedMessage>> {
        let sql = format!(
            "SELECT {MESSAGE_SELECT_COLS}
             FROM messages m
             WHERE m.chat = ?1 AND m.id = ?2
             LIMIT 1;"
        );
        self.conn
            .query_row(&sql, params![chat_id, msg_id], row_to_message_with_cursor)
            .optional()
            .map(|opt| opt.map(|(_, msg)| msg))
            .context("failed to fetch message")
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
                let sql = format!(
                    "SELECT {MESSAGE_SELECT_COLS}
                     FROM messages m
                     WHERE m.chat = ?1
                       AND (m.timestamp, m.history_order, m.rowid) < (?2, ?3, ?4)
                     ORDER BY m.timestamp DESC, m.history_order DESC, m.rowid DESC
                     LIMIT ?5;"
                );
                let mut stmt = self.conn.prepare_cached(&sql)?;
                let rows = stmt.query_map(
                    params![chat, cur.timestamp, cur.history_order, cur.rowid, fetch_limit],
                    row_to_message_with_cursor,
                )?;
                for row in rows {
                    results.push(row?);
                }
            }
            None => {
                let sql = format!(
                    "SELECT {MESSAGE_SELECT_COLS}
                     FROM messages m
                     WHERE m.chat = ?1
                     ORDER BY m.timestamp DESC, m.history_order DESC, m.rowid DESC
                     LIMIT ?2;"
                );
                let mut stmt = self.conn.prepare_cached(&sql)?;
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

    /// List starred messages ordered by most recently starred.
    pub fn list_starred(&self, limit: usize) -> Result<Vec<ArchivedMessage>> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let sql = format!(
            "SELECT {MESSAGE_SELECT_COLS}
             FROM stars st
             JOIN messages m ON m.chat = st.chat AND m.id = st.id
             ORDER BY st.starred_at DESC
             LIMIT ?1;"
        );
        let mut stmt = self
            .conn
            .prepare_cached(&sql)
            .context("failed to prepare list_starred")?;
        let rows = stmt
            .query_map(
                params![limit.min(i64::MAX as usize) as i64],
                row_to_message_with_cursor,
            )
            .context("failed to query starred messages")?;
        let mut out = Vec::new();
        for row in rows {
            let (_, msg) = row.context("failed to decode starred message")?;
            out.push(msg);
        }
        Ok(out)
    }

    /// Star or unstar a message in `stars`.
    pub fn set_message_starred(&self, chat_id: &str, msg_id: &str, starred: bool) -> Result<()> {
        if starred {
            self.conn
                .execute(
                    "INSERT INTO stars (chat, id, starred_at)
                     VALUES (?1, ?2, ?3)
                     ON CONFLICT(chat, id) DO UPDATE SET starred_at = excluded.starred_at;",
                    params![chat_id, msg_id, now_unix_secs()],
                )
                .context("failed to star message")?;
        } else {
            self.conn
                .execute(
                    "DELETE FROM stars WHERE chat = ?1 AND id = ?2;",
                    params![chat_id, msg_id],
                )
                .context("failed to unstar message")?;
        }
        Ok(())
    }

    /// Pin or unpin a message in `message_pins`.
    pub fn set_message_pinned(
        &self,
        chat_id: &str,
        msg_id: &str,
        pinned: bool,
        expires_at: Option<i64>,
    ) -> Result<()> {
        if pinned {
            self.conn
                .execute(
                    "INSERT INTO message_pins (chat, id, pinned_at, expires_at)
                     VALUES (?1, ?2, ?3, ?4)
                     ON CONFLICT(chat, id) DO UPDATE SET
                         pinned_at  = excluded.pinned_at,
                         expires_at = excluded.expires_at;",
                    params![chat_id, msg_id, now_unix_secs(), expires_at],
                )
                .context("failed to pin message")?;
        } else {
            self.conn
                .execute(
                    "DELETE FROM message_pins WHERE chat = ?1 AND id = ?2;",
                    params![chat_id, msg_id],
                )
                .context("failed to unpin message")?;
        }
        Ok(())
    }

    /// Fetch the stored thumbnail BLOB for `(chat_id, msg_id)` from `message_raw`.
    pub fn get_thumbnail(&self, chat_id: &str, msg_id: &str) -> Result<Option<Vec<u8>>> {
        self.conn
            .query_row(
                "SELECT thumbnail FROM message_raw WHERE chat = ?1 AND id = ?2;",
                params![chat_id, msg_id],
                |row| row.get(0),
            )
            .optional()
            .map(Option::flatten)
            .context("failed to query message thumbnail")
    }

    /// Fetch the stored raw protobuf BLOB for `(chat_id, msg_id)` from `message_raw`.
    pub fn get_message_raw(&self, chat_id: &str, msg_id: &str) -> Result<Option<Vec<u8>>> {
        self.conn
            .query_row(
                "SELECT raw FROM message_raw WHERE chat = ?1 AND id = ?2;",
                params![chat_id, msg_id],
                |row| row.get(0),
            )
            .optional()
            .map(Option::flatten)
            .context("failed to query message raw bytes")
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

    /// Upsert a WhatsApp status update (`status@broadcast`).
    pub fn upsert_status(
        &self,
        status: &StatusUpdate,
        content_json: &str,
        raw: Option<&[u8]>,
        download_failed: bool,
    ) -> Result<()> {
        let sender_name = if status.sender_name.is_empty() {
            None
        } else {
            Some(status.sender_name.as_str())
        };
        let local_path = status.local_path.as_deref().filter(|s| !s.is_empty());
        self.conn
            .execute(
                "INSERT INTO statuses (
                     id, sender, sender_name, timestamp, from_me, content_json,
                     background_argb, viewed, local_path, download_failed, raw
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
                 ON CONFLICT(id) DO UPDATE SET
                     sender          = excluded.sender,
                     sender_name     = COALESCE(NULLIF(excluded.sender_name, ''), statuses.sender_name),
                     timestamp       = excluded.timestamp,
                     from_me         = excluded.from_me,
                     content_json    = excluded.content_json,
                     background_argb = excluded.background_argb,
                     viewed          = MAX(statuses.viewed, excluded.viewed),
                     local_path      = COALESCE(NULLIF(excluded.local_path, ''), statuses.local_path),
                     download_failed = excluded.download_failed,
                     raw             = COALESCE(excluded.raw, statuses.raw);",
                params![
                    status.id,
                    status.sender,
                    sender_name,
                    status.timestamp,
                    status.from_me as i64,
                    content_json,
                    status.background_argb as i64,
                    status.viewed as i64,
                    local_path,
                    download_failed as i64,
                    raw,
                ],
            )
            .context("failed to upsert status")?;
        Ok(())
    }

    /// List statuses with `timestamp >= since_ts`, newest first.
    pub fn list_statuses(&self, since_ts: i64) -> Result<Vec<StatusUpdate>> {
        let mut stmt = self
            .conn
            .prepare_cached(
                "SELECT id, sender, sender_name, timestamp, from_me, content_json,
                        background_argb, viewed, local_path, raw IS NOT NULL
                 FROM statuses
                 WHERE timestamp >= ?1
                 ORDER BY timestamp DESC;",
            )
            .context("failed to prepare list_statuses")?;
        let rows = stmt
            .query_map(params![since_ts], |row| {
                let id: String = row.get(0)?;
                let sender: String = row.get(1)?;
                let sender_name: String = row.get::<_, Option<String>>(2)?.unwrap_or_default();
                let timestamp: i64 = row.get(3)?;
                let from_me: bool = row.get::<_, i64>(4)? != 0;
                let content_json: String = row.get(5)?;
                let background_argb: u32 = row.get::<_, i64>(6)?.max(0) as u32;
                let viewed: bool = row.get::<_, i64>(7)? != 0;
                let local_path: Option<String> = row.get(8)?;
                let has_thumbnail: bool = row.get::<_, i64>(9)? != 0;
                let (kind, caption, mime) = extract_status_summary(&content_json);
                Ok(StatusUpdate {
                    id,
                    sender,
                    sender_name,
                    timestamp,
                    from_me,
                    kind,
                    caption,
                    background_argb,
                    viewed,
                    has_thumbnail,
                    local_path,
                    mime,
                })
            })
            .context("failed to query statuses")?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.context("failed to decode status row")?);
        }
        Ok(out)
    }

    /// Delete statuses older than `before_ts` and return the count removed.
    pub fn prune_statuses(&self, before_ts: i64) -> Result<usize> {
        self.conn
            .execute("DELETE FROM statuses WHERE timestamp < ?1;", params![before_ts])
            .context("failed to prune statuses")
    }

    /// Mark the specified status IDs from `sender` as viewed.
    pub fn mark_statuses_viewed(&self, sender: &str, ids: &[String]) -> Result<usize> {
        if ids.is_empty() {
            return Ok(0);
        }
        let batch = self.begin_batch().context("failed to begin batch")?;
        let c = batch.conn();
        let mut updated = 0usize;
        for id in ids {
            updated += c
                .execute(
                    "UPDATE statuses SET viewed = 1 WHERE sender = ?1 AND id = ?2;",
                    params![sender, id],
                )
                .context("failed to mark status viewed")?;
        }
        batch.commit().context("failed to commit viewed statuses")?;
        Ok(updated)
    }

    /// Remove a status update and record a durable deletion barrier for `account`.
    pub fn remove_status(&self, account: &str, id: &str) -> Result<()> {
        let batch = self.begin_batch().context("failed to begin batch")?;
        let c = batch.conn();
        c.execute(
            "INSERT OR IGNORE INTO message_removals (account, chat, id, removed_at)
             VALUES (?1, 'status@broadcast', ?2, ?3);",
            params![account, id, now_unix_secs()],
        )
        .context("failed to record status removal barrier")?;
        c.execute("DELETE FROM statuses WHERE id = ?1;", params![id])
            .context("failed to delete status")?;
        batch.commit().context("failed to commit status removal")
    }

    /// Persist a downloaded media path on a status row.
    pub fn set_status_local_path(&self, id: &str, path: &str) -> Result<()> {
        self.conn
            .execute(
                "UPDATE statuses SET local_path = ?2, download_failed = 0 WHERE id = ?1;",
                params![id, path],
            )
            .context("failed to set status local_path")?;
        Ok(())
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

    /// Deletes all archived account content (chats, messages, media metadata, FTS index,
    /// sync state) while preserving the `meta` table (device settings, app-lock hash).
    ///
    /// Used on logout / account removal so a re-paired account never inherits the
    /// previous account's chats. Runs in one transaction.
    pub fn clear_content(&self) -> rusqlite::Result<()> {
        let tx = self.conn.unchecked_transaction()?;
        for table in [
            "messages_fts",
            "messages_fts_map",
            "message_raw",
            "motion_clips",
            "group_receipts",
            "group_recipients",
            "cleared_calls",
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
        let has_seq: bool = tx
            .query_row(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sqlite_sequence' LIMIT 1;",
                [],
                |_| Ok(()),
            )
            .is_ok();
        if has_seq {
            tx.execute("DELETE FROM sqlite_sequence WHERE name = 'favorite_changes';", [])?;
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
        let updated_at = now_unix_secs();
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
    /// Prefers `display_name`, then `verified_name`, then `push_name`; never returns empty.
    pub fn contact_name(&self, jid: &str) -> Result<Option<String>> {
        let name: Option<Option<String>> = self
            .conn
            .query_row(
                "SELECT COALESCE(NULLIF(display_name, ''), NULLIF(verified_name, ''), NULLIF(push_name, ''))
                 FROM contacts
                 WHERE id = ?1;",
                params![jid],
                |row| row.get(0),
            )
            .optional()
            .context("failed to query contact name")?;
        Ok(name.flatten().filter(|s| !s.trim().is_empty()))
    }

    /// List subscribed/archived newsletter channels (`@newsletter` JIDs).
    pub fn list_channels(&self, limit: usize) -> Result<Vec<ArchivedChat>> {
        let sql = format!(
            "SELECT {CHAT_SELECT_COLS}
             FROM chats
             WHERE id LIKE '%@newsletter'
             ORDER BY pinned DESC, pinned_at DESC, last_timestamp DESC
             LIMIT ?1;"
        );
        let mut stmt = self
            .conn
            .prepare_cached(&sql)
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

    /// Remove newsletter channel rows that are not in `active_jids` and have no
    /// archived messages. Returns the number of dropped rows.
    pub fn drop_unfollowed_empty_channels(&self, active_jids: &[String]) -> Result<usize> {
        let all_ids: Vec<String> = {
            let mut stmt = self
                .conn
                .prepare_cached(
                    "SELECT c.id FROM chats c
                     WHERE c.id LIKE '%@newsletter'
                       AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.chat = c.id);",
                )
                .context("failed to prepare drop_unfollowed_empty_channels")?;
            let rows = stmt
                .query_map([], |row| row.get(0))
                .context("failed to query empty channels")?;
            let mut ids = Vec::new();
            for row in rows {
                ids.push(row.context("failed to decode empty channel id")?);
            }
            ids
        };

        let mut removed = 0usize;
        let batch = self.begin_batch().context("failed to begin batch")?;
        let c = batch.conn();
        for id in all_ids {
            if !active_jids.iter().any(|active| active == &id) {
                removed += c
                    .execute("DELETE FROM chats WHERE id = ?1;", params![id])
                    .context("failed to delete unfollowed empty channel")?;
            }
        }
        batch.commit().context("failed to commit dropped channels")?;
        Ok(removed)
    }

    /// List call log entries (`kind = 'call'`) ordered newest-first.
    pub fn list_calls(&self, limit: usize) -> Result<Vec<ArchivedMessage>> {
        let sql = format!(
            "SELECT {MESSAGE_SELECT_COLS}
             FROM messages m
             WHERE m.kind = 'call'
             ORDER BY m.timestamp DESC, m.rowid DESC
             LIMIT ?1;"
        );
        let mut stmt = self
            .conn
            .prepare_cached(&sql)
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

    /// List structured call history entries for the Calls panel, excluding rows
    /// present in `cleared_calls`.
    pub fn list_call_history(&self, missed_only: bool, limit: usize) -> Result<Vec<CallLogEntry>> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let mut stmt = self
            .conn
            .prepare_cached(
                "SELECT m.id, m.chat, COALESCE(NULLIF(m.sender, ''), m.chat),
                        m.sender_name, m.timestamp, m.from_me, m.content_json
                 FROM messages m
                 WHERE m.kind = 'call'
                   AND NOT EXISTS (SELECT 1 FROM cleared_calls cc WHERE cc.id = m.id)
                 ORDER BY m.timestamp DESC, m.rowid DESC
                 LIMIT ?1;",
            )
            .context("failed to prepare list_call_history")?;
        // Fetch extra rows when filtering missed_only so we still fill up to `limit`.
        let fetch_limit = if missed_only {
            limit.saturating_mul(4).max(limit)
        } else {
            limit
        };
        let rows = stmt
            .query_map(params![fetch_limit.min(i64::MAX as usize) as i64], |row| {
                let id: String = row.get(0)?;
                let _chat: String = row.get(1)?;
                let peer_jid: String = row.get(2)?;
                let raw_name: Option<String> = row.get(3)?;
                let timestamp: i64 = row.get(4)?;
                let from_me: bool = row.get::<_, i64>(5)? != 0;
                let content_json: String = row.get(6)?;
                Ok((id, peer_jid, raw_name, timestamp, from_me, content_json))
            })
            .context("failed to query call history")?;

        let mut out = Vec::new();
        for row in rows {
            let (id, peer_jid, raw_name, timestamp, from_me, content_json) =
                row.context("failed to decode call history row")?;
            let (video, status, duration_secs) = match serde_json::from_str::<Content>(&content_json)
            {
                Ok(Content::Call {
                    video,
                    status,
                    duration_secs,
                }) => (video, status, duration_secs),
                _ => (false, CallStatus::Ended, 0),
            };
            if missed_only && !matches!(status, CallStatus::Missed | CallStatus::Declined) {
                continue;
            }
            let peer_name = raw_name
                .filter(|s| !s.trim().is_empty())
                .or_else(|| self.contact_name(&peer_jid).ok().flatten())
                .unwrap_or_else(|| peer_jid.clone());
            out.push(CallLogEntry {
                id,
                peer_jid,
                peer_name,
                timestamp,
                video,
                incoming: !from_me,
                status,
                duration_secs,
            });
            if out.len() >= limit {
                break;
            }
        }
        Ok(out)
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

fn now_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn run_migrations(conn: &Connection) -> rusqlite::Result<()> {
    for &(table, col, col_def) in MIGRATIONS {
        if !table_has_column(conn, table, col)? {
            conn.execute_batch(&format!(
                "ALTER TABLE \"{table}\" ADD COLUMN \"{col}\" {col_def};"
            ))?;
        }
    }
    conn.execute_batch(POST_MIGRATION_SQL)?;
    backfill_fts_map_if_needed(conn)?;
    Ok(())
}

fn table_has_column(conn: &Connection, table: &str, column: &str) -> rusqlite::Result<bool> {
    let mut stmt = conn.prepare(&format!("PRAGMA table_info(\"{table}\");"))?;
    let rows = stmt.query_map([], |row| row.get::<_, String>(1))?;
    for row in rows {
        if row? == column {
            return Ok(true);
        }
    }
    Ok(false)
}

fn backfill_fts_map_if_needed(conn: &Connection) -> rusqlite::Result<()> {
    let map_empty: bool = conn
        .query_row("SELECT NOT EXISTS(SELECT 1 FROM messages_fts_map LIMIT 1);", [], |row| {
            row.get(0)
        })?;
    if !map_empty {
        return Ok(());
    }
    let fts_has_rows: bool = conn
        .query_row("SELECT EXISTS(SELECT 1 FROM messages_fts LIMIT 1);", [], |row| {
            row.get(0)
        })?;
    if fts_has_rows {
        conn.execute(
            "INSERT OR REPLACE INTO messages_fts_map (chat, msg_id, fts_rowid)
             SELECT chat, msg_id, rowid FROM messages_fts;",
            [],
        )?;
    }
    Ok(())
}

fn extract_status_summary(content_json: &str) -> (String, String, String) {
    match serde_json::from_str::<Content>(content_json) {
        Ok(Content::Text { text }) => ("text".to_owned(), text, String::new()),
        Ok(Content::Image { caption, mime, .. }) => {
            ("image".to_owned(), caption.unwrap_or_default(), mime)
        }
        Ok(Content::Video { caption, mime, .. }) => {
            ("video".to_owned(), caption.unwrap_or_default(), mime)
        }
        Ok(Content::Audio { mime, .. }) => ("audio".to_owned(), String::new(), mime),
        Ok(other) => ("other".to_owned(), other.preview_text(), String::new()),
        Err(_) => ("text".to_owned(), String::new(), String::new()),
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
        unread_mention: row.get::<_, i64>(21)? != 0,
        group_subject_known: row.get::<_, i64>(22)? != 0,
        avatar_hash: row.get(23)?,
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
        local_path: row.get(12)?,
        status: row.get(13)?,
        quoted_json: row.get(14)?,
        reactions_json: row.get(15)?,
        mentions_json: row.get(16)?,
        edited: row.get::<_, i64>(17)? != 0,
        forwarded: row.get::<_, i64>(18)? != 0,
        delivered_at: row.get(19)?,
        read_at: row.get(20)?,
        starred: row.get::<_, i64>(21)? != 0,
        pinned: row.get::<_, i64>(22)? != 0,
        has_thumbnail: row.get::<_, i64>(23)? != 0,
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

        {
            let archive = Archive::open(&db_path, &test_key(1), true).unwrap();
            archive.set_meta("owner", "tv-box").unwrap();
        }
        assert!(!is_plaintext_sqlite(&db_path).unwrap());

        let wrong = Archive::open(&db_path, &test_key(2), true);
        assert!(wrong.is_err(), "wrong key must fail closed");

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
            drop(inner);
        }

        archive.end_batch(outer).unwrap();

        assert_eq!(archive.get_meta("outer").unwrap().as_deref(), Some("kept"));
        assert_eq!(archive.get_meta("inner").unwrap(), None);
    }

    #[test]
    fn fts5_accent_insensitive_prefix_and_rowid_delete() {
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

        // Confirm messages_fts_map row exists.
        let map_count: i64 = archive
            .conn()
            .query_row(
                "SELECT count(*) FROM messages_fts_map WHERE chat = ?1 AND msg_id = ?2;",
                params!["c1@s.whatsapp.net", "m1"],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(map_count, 1);

        let hits = search_fts(archive.conn(), "cafe resume", None, 10).unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].msg_id, "m1");

        let prefix_hits = search_fts(archive.conn(), "sch", Some("c1@s.whatsapp.net"), 10).unwrap();
        assert_eq!(prefix_hits.len(), 1);

        let other = search_fts(archive.conn(), "cafe", Some("other@s.whatsapp.net"), 10).unwrap();
        assert!(other.is_empty());

        // Delete removes both FTS row and map row via rowid trigger.
        archive
            .conn()
            .execute(
                "DELETE FROM messages WHERE chat = ?1 AND id = ?2;",
                params!["c1@s.whatsapp.net", "m1"],
            )
            .unwrap();
        assert!(search_fts(archive.conn(), "cafe", None, 10).unwrap().is_empty());
        let map_after: i64 = archive
            .conn()
            .query_row("SELECT count(*) FROM messages_fts_map;", [], |r| r.get(0))
            .unwrap();
        assert_eq!(map_after, 0);

        optimize_fts(archive.conn()).unwrap();
    }

    #[test]
    fn migrations_upgrade_legacy_encrypted_schema() {
        let dir = tempdir().unwrap();
        let db_path = dir.path().join("legacy.db");

        // Create a minimal legacy encrypted DB missing newer columns & messages_fts_map.
        {
            let conn = open_encrypted(&db_path, &test_key(10), true).unwrap();
            conn.execute_batch(
                "CREATE TABLE chats (
                    id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL DEFAULT 'direct',
                    title TEXT NOT NULL DEFAULT '',
                    last_text TEXT NOT NULL DEFAULT '',
                    last_sender TEXT,
                    last_from_me INTEGER NOT NULL DEFAULT 0,
                    last_status TEXT,
                    last_timestamp INTEGER NOT NULL DEFAULT 0,
                    unread INTEGER NOT NULL DEFAULT 0,
                    marked_unread INTEGER NOT NULL DEFAULT 0,
                    archived INTEGER NOT NULL DEFAULT 0,
                    pinned INTEGER NOT NULL DEFAULT 0,
                    pinned_at INTEGER,
                    muted_until INTEGER,
                    favorite INTEGER NOT NULL DEFAULT 0,
                    locked INTEGER NOT NULL DEFAULT 0,
                    left INTEGER NOT NULL DEFAULT 0,
                    read_only INTEGER NOT NULL DEFAULT 0,
                    ephemeral_expiration INTEGER,
                    voice_speed REAL NOT NULL DEFAULT 1.0,
                    history_start INTEGER
                );
                CREATE TABLE messages (
                    chat TEXT NOT NULL,
                    id TEXT NOT NULL,
                    kind TEXT NOT NULL DEFAULT 'text',
                    has_media INTEGER NOT NULL DEFAULT 0,
                    has_link INTEGER NOT NULL DEFAULT 0,
                    history_order INTEGER NOT NULL DEFAULT 9223372036854775807,
                    timestamp INTEGER NOT NULL DEFAULT 0,
                    sender TEXT,
                    sender_name TEXT,
                    from_me INTEGER NOT NULL DEFAULT 0,
                    content_json TEXT NOT NULL DEFAULT '{}',
                    status TEXT NOT NULL DEFAULT 'pending',
                    quoted_json TEXT,
                    reactions_json TEXT NOT NULL DEFAULT '[]',
                    mentions_json TEXT NOT NULL DEFAULT '[]',
                    edited INTEGER NOT NULL DEFAULT 0,
                    forwarded INTEGER NOT NULL DEFAULT 0,
                    delivered_at INTEGER,
                    read_at INTEGER,
                    PRIMARY KEY (chat, id)
                );
                CREATE VIRTUAL TABLE messages_fts USING fts5(chat UNINDEXED, msg_id UNINDEXED, body);
                CREATE TABLE statuses (
                    id TEXT PRIMARY KEY,
                    sender TEXT NOT NULL,
                    kind TEXT NOT NULL DEFAULT 'text',
                    content_json TEXT NOT NULL DEFAULT '{}',
                    timestamp INTEGER NOT NULL DEFAULT 0,
                    expires_at INTEGER NOT NULL DEFAULT 0,
                    viewed INTEGER NOT NULL DEFAULT 0
                );
                INSERT INTO chats (id, title) VALUES ('alice@s.whatsapp.net', 'Alice');
                INSERT INTO messages_fts (chat, msg_id, body) VALUES ('alice@s.whatsapp.net', 'legacy1', 'hello world');",
            )
            .unwrap();
        }

        // Opening through Archive::open must migrate columns, indexes, triggers, and backfill FTS map.
        let archive = Archive::open(&db_path, &test_key(10), true).unwrap();
        assert!(table_has_column(archive.conn(), "messages", "local_path").unwrap());
        assert!(table_has_column(archive.conn(), "chats", "pin_updated_at").unwrap());
        assert!(table_has_column(archive.conn(), "chats", "unread_mention").unwrap());
        assert!(table_has_column(archive.conn(), "statuses", "background_argb").unwrap());
        assert!(table_has_column(archive.conn(), "statuses", "raw").unwrap());

        let mapped: i64 = archive
            .conn()
            .query_row("SELECT count(*) FROM messages_fts_map;", [], |r| r.get(0))
            .unwrap();
        assert_eq!(mapped, 1);
    }

    #[test]
    fn upsert_chat_guards_timestamped_flags_and_real_names() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("chat_guards.db"), &test_key(11), true).unwrap();

        let id = "15551234567@s.whatsapp.net";
        archive
            .upsert_chat(&ArchivedChat {
                id: id.to_string(),
                title: "Alice Smith".to_string(),
                last_timestamp: 100,
                ..Default::default()
            })
            .unwrap();

        // App-state pin/mute/lock/archive recorded at t=200.
        archive.set_chat_pinned_at(id, true, 200).unwrap();
        archive.set_chat_muted_at(id, Some(9999), 200).unwrap();
        archive.set_chat_locked_at(id, true, 200).unwrap();
        archive.set_chat_archived_at(id, true, 200).unwrap();

        // Older snapshot tries to overwrite name with phone digits and clear flags.
        archive
            .upsert_chat(&ArchivedChat {
                id: id.to_string(),
                title: "15551234567".to_string(),
                pinned: false,
                muted_until: None,
                locked: false,
                archived: false,
                last_timestamp: 150,
                ..Default::default()
            })
            .unwrap();

        // Stale pin update at t=100 must be ignored.
        archive.set_chat_pinned_at(id, false, 100).unwrap();

        let chats = archive.list_chats(true, 10).unwrap();
        assert_eq!(chats.len(), 1);
        assert_eq!(chats[0].title, "Alice Smith");
        assert!(chats[0].pinned);
        assert_eq!(chats[0].muted_until, Some(9999));
        assert!(chats[0].locked);
        assert!(chats[0].archived);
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
                ephemeral_expiration: Some(604_800_000_000), // ms -> should normalize to seconds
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

        archive
            .upsert_message(
                &ArchivedMessage {
                    chat: lid.to_string(),
                    id: "keep1".to_string(),
                    timestamp: 200,
                    local_path: Some("/data/media/keep1.jpg".to_string()),
                    ..Default::default()
                },
                Some(b"rawbytes"),
                Some(b"thumb"),
                Some("migrated message"),
            )
            .unwrap();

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
        assert_eq!(msgs[0].local_path.as_deref(), Some("/data/media/keep1.jpg"));
        assert!(msgs[0].has_thumbnail);

        let raw_len = archive.get_message_raw(pn, "keep1").unwrap().unwrap().len();
        assert_eq!(raw_len, 8);
        assert_eq!(
            archive.get_thumbnail(pn, "keep1").unwrap().as_deref(),
            Some(b"thumb".as_slice())
        );

        let chats = archive.list_chats(true, 10).unwrap();
        assert_eq!(chats.len(), 1);
        assert_eq!(chats[0].id, pn);
        assert_eq!(chats[0].last_text, "hello from lid");
        assert_eq!(chats[0].unread, 2);
        assert_eq!(chats[0].ephemeral_expiration, Some(604_800_000));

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

        archive
            .conn()
            .execute_batch("DROP TABLE message_removals;")
            .unwrap();
        assert!(archive.is_message_removed("acct", "c1", "m2"));
    }

    #[test]
    fn outbox_claim_lease_and_delete_entry() {
        assert_eq!(backoff_delay_secs(0), 2);
        assert_eq!(backoff_delay_secs(1), 2);
        assert_eq!(backoff_delay_secs(2), 4);
        assert_eq!(backoff_delay_secs(3), 8);
        assert_eq!(backoff_delay_secs(10), 300);

        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("outbox.db"), &test_key(7), true).unwrap();

        outbox::enqueue(archive.conn(), "o1", "c1", "{\"text\":\"hi\"}", 1000).unwrap();
        let claimed = outbox::claim_due(archive.conn(), 1000, 30, 10).unwrap();
        assert_eq!(claimed.len(), 1);
        assert_eq!(claimed[0].next_retry_at, 1030);
        assert!(outbox::due_entries(archive.conn(), 1029, 10).unwrap().is_empty());
        assert_eq!(outbox::due_entries(archive.conn(), 1030, 10).unwrap().len(), 1);

        let next = outbox::mark_attempt_failed(archive.conn(), "o1", 1030, "timeout")
            .unwrap()
            .unwrap();
        assert_eq!(next, 1032);
        assert!(outbox::delete_entry(archive.conn(), "c1", "o1").unwrap());
        assert!(outbox::due_entries(archive.conn(), 9999, 10).unwrap().is_empty());
    }

    #[test]
    fn upsert_message_preserves_local_path_with_real_content() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("upsert.db"), &test_key(9), true).unwrap();

        let audio_with_path = Content::Audio {
            mime: "audio/ogg; codecs=opus".to_string(),
            size: 12_345,
            duration_secs: 7,
            voice_note: true,
            waveform: vec![10, 50, 90],
            local_path: Some("/data/media/m1.ogg".to_string()),
            played: false,
        };
        let audio_without_path = Content::Audio {
            mime: "audio/ogg; codecs=opus".to_string(),
            size: 12_345,
            duration_secs: 7,
            voice_note: true,
            waveform: vec![10, 50, 90],
            local_path: None,
            played: false,
        };

        let original = ArchivedMessage {
            chat: "c1@s.whatsapp.net".to_string(),
            id: "m1".to_string(),
            kind: "audio".to_string(),
            has_media: true,
            timestamp: 100,
            content_json: serde_json::to_string(&audio_with_path).unwrap(),
            local_path: Some("/data/media/m1.ogg".to_string()),
            status: "played".to_string(),
            quoted_json: Some(r#"{"id":"q1"}"#.to_string()),
            reactions_json: r#"[{"emoji":"👍","sender":"a"}]"#.to_string(),
            edited: true,
            ..Default::default()
        };
        archive
            .upsert_message(&original, None, None, Some("voice note transcript"))
            .unwrap();

        let stale = ArchivedMessage {
            chat: "c1@s.whatsapp.net".to_string(),
            id: "m1".to_string(),
            kind: "audio".to_string(),
            has_media: true,
            timestamp: 100,
            content_json: serde_json::to_string(&audio_without_path).unwrap(),
            local_path: None,
            status: "delivered".to_string(),
            quoted_json: None,
            reactions_json: "[]".to_string(),
            edited: false,
            ..Default::default()
        };
        archive.upsert_message(&stale, None, None, None).unwrap();

        let stored = archive
            .get_message("c1@s.whatsapp.net", "m1")
            .unwrap()
            .unwrap();
        assert_eq!(stored.status, "played");
        assert_eq!(stored.local_path.as_deref(), Some("/data/media/m1.ogg"));
        assert_eq!(stored.content_json, original.content_json);
        assert_eq!(stored.quoted_json, original.quoted_json);
        assert_eq!(stored.reactions_json, original.reactions_json);
        assert!(stored.edited);
    }

    #[test]
    fn statuses_crud_viewed_and_expiry() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("statuses.db"), &test_key(12), true).unwrap();

        let old_text = serde_json::to_string(&Content::Text {
            text: "expired story".to_string(),
        })
        .unwrap();
        let fresh_img = serde_json::to_string(&Content::Image {
            caption: Some("sunset".to_string()),
            mime: "image/jpeg".to_string(),
            size: 1024,
            width: 800,
            height: 600,
            local_path: None,
            view_once: false,
        })
        .unwrap();

        archive
            .upsert_status(
                &StatusUpdate {
                    id: "st_old".to_string(),
                    sender: "alice@s.whatsapp.net".to_string(),
                    sender_name: "Alice".to_string(),
                    timestamp: 100,
                    from_me: false,
                    kind: "text".to_string(),
                    caption: "expired story".to_string(),
                    background_argb: 0xFF112233,
                    viewed: false,
                    has_thumbnail: false,
                    local_path: None,
                    mime: String::new(),
                },
                &old_text,
                None,
                false,
            )
            .unwrap();
        archive
            .upsert_status(
                &StatusUpdate {
                    id: "st_new".to_string(),
                    sender: "bob@s.whatsapp.net".to_string(),
                    sender_name: "Bob".to_string(),
                    timestamp: 500,
                    from_me: false,
                    kind: "image".to_string(),
                    caption: "sunset".to_string(),
                    background_argb: 0,
                    viewed: false,
                    has_thumbnail: true,
                    local_path: None,
                    mime: "image/jpeg".to_string(),
                },
                &fresh_img,
                Some(b"raw_proto"),
                false,
            )
            .unwrap();

        archive.set_status_local_path("st_new", "/data/status/new.jpg").unwrap();
        assert_eq!(
            archive
                .mark_statuses_viewed("bob@s.whatsapp.net", &["st_new".to_string()])
                .unwrap(),
            1
        );

        let list = archive.list_statuses(200).unwrap();
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].id, "st_new");
        assert!(list[0].viewed);
        assert_eq!(list[0].local_path.as_deref(), Some("/data/status/new.jpg"));
        assert!(list[0].has_thumbnail);

        assert_eq!(archive.prune_statuses(200).unwrap(), 1);
        archive.remove_status("me", "st_new").unwrap();
        assert!(archive.list_statuses(0).unwrap().is_empty());
        assert!(archive.is_message_removed("me", "status@broadcast", "st_new"));
    }

    #[test]
    fn stars_pins_thumbnails_and_call_history() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("meta_views.db"), &test_key(13), true).unwrap();

        let call_missed = serde_json::to_string(&Content::Call {
            video: true,
            status: CallStatus::Missed,
            duration_secs: 0,
        })
        .unwrap();
        let call_ended = serde_json::to_string(&Content::Call {
            video: false,
            status: CallStatus::Ended,
            duration_secs: 45,
        })
        .unwrap();

        archive
            .upsert_message(
                &ArchivedMessage {
                    chat: "alice@s.whatsapp.net".to_string(),
                    id: "c_missed".to_string(),
                    kind: "call".to_string(),
                    timestamp: 200,
                    sender: Some("alice@s.whatsapp.net".to_string()),
                    sender_name: Some("Alice".to_string()),
                    from_me: false,
                    content_json: call_missed,
                    ..Default::default()
                },
                None,
                Some(b"thumb_bytes"),
                None,
            )
            .unwrap();
        archive
            .upsert_message(
                &ArchivedMessage {
                    chat: "bob@s.whatsapp.net".to_string(),
                    id: "c_ended".to_string(),
                    kind: "call".to_string(),
                    timestamp: 100,
                    sender: Some("bob@s.whatsapp.net".to_string()),
                    sender_name: Some("Bob".to_string()),
                    from_me: true,
                    content_json: call_ended,
                    ..Default::default()
                },
                None,
                None,
                None,
            )
            .unwrap();

        archive
            .set_message_starred("alice@s.whatsapp.net", "c_missed", true)
            .unwrap();
        archive
            .set_message_pinned("alice@s.whatsapp.net", "c_missed", true, Some(9999))
            .unwrap();

        let starred = archive.list_starred(10).unwrap();
        assert_eq!(starred.len(), 1);
        assert!(starred[0].starred);
        assert!(starred[0].pinned);
        assert!(starred[0].has_thumbnail);

        assert_eq!(
            archive
                .get_thumbnail("alice@s.whatsapp.net", "c_missed")
                .unwrap()
                .as_deref(),
            Some(b"thumb_bytes".as_slice())
        );

        let all_calls = archive.list_call_history(false, 10).unwrap();
        assert_eq!(all_calls.len(), 2);
        let missed = archive.list_call_history(true, 10).unwrap();
        assert_eq!(missed.len(), 1);
        assert_eq!(missed[0].id, "c_missed");
        assert!(missed[0].video);
        assert!(missed[0].incoming);
    }

    #[test]
    fn list_chats_filtered_finds_archived_and_favorite_chats_in_sql() {
        let dir = tempdir().unwrap();
        let archive = Archive::open(&dir.path().join("filter.db"), &test_key(8), true).unwrap();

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
}
