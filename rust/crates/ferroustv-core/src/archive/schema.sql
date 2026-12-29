-- FerrousTV SQLCipher + FTS5 Archive Schema
-- Android TV eMMC-optimized layout modeled on zapfast.
-- Page size is fixed at 4096 bytes (set by encryption.rs BEFORE schema creation).
-- Large BLOBs (raw protobuf payloads, thumbnails) live in sibling table `message_raw`
-- so hot timeline pages in `messages` remain compact and cache-friendly.

-- ---------------------------------------------------------------------------
-- Chats (denormalized conversation list for single-query D-pad rail rendering)
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS chats (
    id                      TEXT PRIMARY KEY,
    kind                    TEXT NOT NULL DEFAULT 'direct',
    title                   TEXT NOT NULL DEFAULT '',
    last_text               TEXT NOT NULL DEFAULT '',
    last_sender             TEXT,
    last_from_me            INTEGER NOT NULL DEFAULT 0,
    last_status             TEXT,
    last_timestamp          INTEGER NOT NULL DEFAULT 0,
    unread                  INTEGER NOT NULL DEFAULT 0,
    marked_unread           INTEGER NOT NULL DEFAULT 0,
    archived                INTEGER NOT NULL DEFAULT 0,
    pinned                  INTEGER NOT NULL DEFAULT 0,
    pinned_at               INTEGER,
    pin_updated_at          INTEGER,
    muted_until             INTEGER,
    mute_updated_at         INTEGER,
    favorite                INTEGER NOT NULL DEFAULT 0,
    locked                  INTEGER NOT NULL DEFAULT 0,
    lock_updated_at         INTEGER,
    archive_updated_at      INTEGER,
    left                    INTEGER NOT NULL DEFAULT 0,
    read_only               INTEGER NOT NULL DEFAULT 0,
    group_subject_known     INTEGER NOT NULL DEFAULT 0,
    pending_read            INTEGER NOT NULL DEFAULT 0,
    pending_unread          INTEGER NOT NULL DEFAULT 0,
    read_through            INTEGER NOT NULL DEFAULT 0,
    unread_mention          INTEGER NOT NULL DEFAULT 0,
    avatar_hash             TEXT,
    ephemeral_expiration    INTEGER,
    voice_speed             REAL NOT NULL DEFAULT 1.0,
    history_start           INTEGER
);

CREATE INDEX IF NOT EXISTS chats_by_sort
    ON chats (archived, pinned DESC, pinned_at DESC, last_timestamp DESC);

-- ---------------------------------------------------------------------------
-- Messages (hot timeline rows — NO raw or thumbnail BLOBs in this table)
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS messages (
    chat            TEXT NOT NULL,
    id              TEXT NOT NULL,
    kind            TEXT NOT NULL DEFAULT 'text',
    has_media       INTEGER NOT NULL DEFAULT 0,
    has_link        INTEGER NOT NULL DEFAULT 0,
    history_order   INTEGER NOT NULL DEFAULT 9223372036854775807,
    timestamp       INTEGER NOT NULL DEFAULT 0,
    sender          TEXT,
    sender_name     TEXT,
    from_me         INTEGER NOT NULL DEFAULT 0,
    content_json    TEXT NOT NULL DEFAULT '{}',
    local_path      TEXT,
    status          TEXT NOT NULL DEFAULT 'pending',
    quoted_json     TEXT,
    reactions_json  TEXT NOT NULL DEFAULT '[]',
    mentions_json   TEXT NOT NULL DEFAULT '[]',
    edited          INTEGER NOT NULL DEFAULT 0,
    forwarded       INTEGER NOT NULL DEFAULT 0,
    delivered_at    INTEGER,
    read_at         INTEGER,
    PRIMARY KEY (chat, id)
);

-- Keyset pagination index for chat timelines (newest-first / oldest-first scans).
CREATE INDEX IF NOT EXISTS messages_by_chat_order
    ON messages (chat, timestamp, history_order);

-- Partial index for fast server ACK lookups on pending/sent outbound messages.
CREATE INDEX IF NOT EXISTS messages_pending_sent_by_id
    ON messages (id)
    WHERE status IN ('pending', 'sent');

-- Partial index for incoming messages (unread / mention / notification queries).
CREATE INDEX IF NOT EXISTS messages_incoming_partial
    ON messages (chat, timestamp)
    WHERE from_me = 0;

-- Partial index for incoming messages that mention someone.
CREATE INDEX IF NOT EXISTS messages_mentioning
    ON messages (chat, timestamp)
    WHERE mentions_json <> '[]' AND from_me = 0;

-- Partial index for call log entries.
CREATE INDEX IF NOT EXISTS messages_calls
    ON messages (timestamp DESC)
    WHERE kind = 'call';

-- Partial index for sticker messages.
CREATE INDEX IF NOT EXISTS messages_stickers
    ON messages (chat, timestamp DESC)
    WHERE kind = 'sticker';

-- ---------------------------------------------------------------------------
-- Sibling table for cold/large BLOB payloads (keeps `messages` pages dense)
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS message_raw (
    chat        TEXT NOT NULL,
    id          TEXT NOT NULL,
    raw         BLOB,
    thumbnail   BLOB,
    PRIMARY KEY (chat, id)
);

-- ---------------------------------------------------------------------------
-- FTS5 full-text search index (accent-insensitive + 2/3-char prefix index)
-- ---------------------------------------------------------------------------
CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(
    chat UNINDEXED,
    msg_id UNINDEXED,
    body,
    tokenize = 'unicode61 remove_diacritics 2',
    prefix = '2 3'
);

-- Indexed mapping from (chat, msg_id) -> messages_fts.rowid so deletes are O(log N)
-- instead of scanning UNINDEXED FTS5 columns.
CREATE TABLE IF NOT EXISTS messages_fts_map (
    chat        TEXT NOT NULL,
    msg_id      TEXT NOT NULL,
    fts_rowid   INTEGER NOT NULL,
    PRIMARY KEY (chat, msg_id)
);

-- ---------------------------------------------------------------------------
-- Motion clips (live photo / short video sidecar metadata + bytes)
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS motion_clips (
    chat        TEXT NOT NULL,
    id          TEXT NOT NULL,
    mime        TEXT,
    duration_ms INTEGER,
    data        BLOB,
    PRIMARY KEY (chat, id)
);

-- ---------------------------------------------------------------------------
-- Contacts & Identity mappings (LID <-> PN, BSUID -> chat)
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS contacts (
    id              TEXT PRIMARY KEY,
    display_name    TEXT,
    push_name       TEXT,
    verified_name   TEXT,
    phone           TEXT,
    avatar_hash     TEXT,
    updated_at      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS lids (
    lid     TEXT PRIMARY KEY,
    pn      TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS lids_by_pn
    ON lids (pn);

CREATE TABLE IF NOT EXISTS bsuid_map (
    bsuid   TEXT PRIMARY KEY,
    chat    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS bsuid_map_by_chat
    ON bsuid_map (chat);

-- ---------------------------------------------------------------------------
-- Deletion records & durable removal barriers
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS chat_removals (
    chat        TEXT PRIMARY KEY,
    account     TEXT NOT NULL DEFAULT '',
    removed_at  INTEGER NOT NULL,
    muted_until INTEGER
);

-- Durable deletion barrier bound to `account` so history sync cannot resurrect
-- deleted messages.
CREATE TABLE IF NOT EXISTS message_removals (
    account     TEXT NOT NULL,
    chat        TEXT NOT NULL,
    id          TEXT NOT NULL,
    removed_at  INTEGER NOT NULL,
    PRIMARY KEY (account, chat, id)
);

CREATE TABLE IF NOT EXISTS pending_message_removals (
    account     TEXT NOT NULL,
    chat        TEXT NOT NULL,
    id          TEXT NOT NULL,
    queued_at   INTEGER NOT NULL,
    reason      TEXT,
    PRIMARY KEY (account, chat, id)
);

-- ---------------------------------------------------------------------------
-- Durable outbound retry queue
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS outbound_outbox (
    id              TEXT PRIMARY KEY,
    chat            TEXT NOT NULL,
    payload_json    TEXT NOT NULL,
    attempts        INTEGER NOT NULL DEFAULT 0,
    next_retry_at   INTEGER NOT NULL DEFAULT 0,
    created_at      INTEGER NOT NULL DEFAULT 0,
    last_error      TEXT
);

CREATE INDEX IF NOT EXISTS outbox_due
    ON outbound_outbox (next_retry_at, created_at);

-- ---------------------------------------------------------------------------
-- Group receipts, group recipients, edit IDs, polls, stars, pins, cleared calls
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS group_receipts (
    chat            TEXT NOT NULL,
    id              TEXT NOT NULL,
    recipient       TEXT NOT NULL,
    delivered_at    INTEGER,
    read_at         INTEGER,
    played_at       INTEGER,
    PRIMARY KEY (chat, id, recipient)
);

CREATE INDEX IF NOT EXISTS group_receipts_by_recipient
    ON group_receipts (recipient, chat);

CREATE TABLE IF NOT EXISTS group_recipients (
    chat        TEXT NOT NULL,
    msg_id      TEXT NOT NULL,
    recipient   TEXT NOT NULL,
    PRIMARY KEY (chat, msg_id, recipient)
);

CREATE TABLE IF NOT EXISTS cleared_calls (
    id          TEXT PRIMARY KEY,
    cleared_at  INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS edit_ids (
    chat        TEXT NOT NULL,
    edit_id     TEXT NOT NULL,
    message_id  TEXT NOT NULL,
    edited_at   INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (chat, edit_id)
);

CREATE INDEX IF NOT EXISTS edit_ids_by_message
    ON edit_ids (chat, message_id);

CREATE TABLE IF NOT EXISTS polls (
    chat                TEXT NOT NULL,
    id                  TEXT NOT NULL,
    question            TEXT NOT NULL,
    options_json        TEXT NOT NULL DEFAULT '[]',
    selectable_count    INTEGER NOT NULL DEFAULT 1,
    created_at          INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (chat, id)
);

CREATE TABLE IF NOT EXISTS poll_votes (
    chat            TEXT NOT NULL,
    poll_id         TEXT NOT NULL,
    voter           TEXT NOT NULL,
    selected_json   TEXT NOT NULL DEFAULT '[]',
    voted_at        INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (chat, poll_id, voter)
);

CREATE TABLE IF NOT EXISTS stars (
    chat        TEXT NOT NULL,
    id          TEXT NOT NULL,
    starred_at  INTEGER NOT NULL,
    PRIMARY KEY (chat, id)
);

CREATE INDEX IF NOT EXISTS stars_by_time
    ON stars (starred_at DESC);

CREATE TABLE IF NOT EXISTS message_pins (
    chat        TEXT NOT NULL,
    id          TEXT NOT NULL,
    pinned_at   INTEGER NOT NULL,
    expires_at  INTEGER,
    pinned_by   TEXT,
    PRIMARY KEY (chat, id)
);

CREATE INDEX IF NOT EXISTS message_pins_by_chat
    ON message_pins (chat, pinned_at DESC);

-- ---------------------------------------------------------------------------
-- Favorites & labels
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS favorites (
    chat        TEXT PRIMARY KEY,
    position    INTEGER NOT NULL DEFAULT 0,
    updated_at  INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS favorite_changes (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    chat        TEXT NOT NULL,
    action      TEXT NOT NULL,
    created_at  INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS local_labels (
    id          TEXT PRIMARY KEY,
    name        TEXT NOT NULL,
    color       TEXT
);

CREATE TABLE IF NOT EXISTS local_chat_labels (
    chat        TEXT NOT NULL,
    label_id    TEXT NOT NULL,
    PRIMARY KEY (chat, label_id)
);

-- ---------------------------------------------------------------------------
-- Drafts, stickers, statuses, communities, metadata
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS drafts (
    chat            TEXT PRIMARY KEY,
    text            TEXT NOT NULL DEFAULT '',
    quoted_json     TEXT,
    updated_at      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS stickers (
    id          TEXT PRIMARY KEY,
    pack_id     TEXT,
    mime        TEXT,
    hash        TEXT,
    width       INTEGER,
    height      INTEGER,
    animated    INTEGER NOT NULL DEFAULT 0,
    added_at    INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS statuses (
    id              TEXT PRIMARY KEY,
    sender          TEXT NOT NULL,
    sender_name     TEXT,
    timestamp       INTEGER NOT NULL,
    from_me         INTEGER NOT NULL DEFAULT 0,
    content_json    TEXT NOT NULL,
    background_argb INTEGER NOT NULL DEFAULT 0,
    viewed          INTEGER NOT NULL DEFAULT 0,
    local_path      TEXT,
    download_failed INTEGER NOT NULL DEFAULT 0,
    raw             BLOB
);

CREATE TABLE IF NOT EXISTS communities (
    id              TEXT PRIMARY KEY,
    name            TEXT NOT NULL DEFAULT '',
    description     TEXT,
    updated_at      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS community_subgroups (
    community_id    TEXT NOT NULL,
    chat            TEXT NOT NULL,
    is_announcement INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (community_id, chat)
);

CREATE TABLE IF NOT EXISTS meta (
    key     TEXT PRIMARY KEY,
    value   TEXT NOT NULL
);

-- ---------------------------------------------------------------------------
-- Cascade cleanup trigger on `messages` deletion (uses indexed messages_fts_map)
-- ---------------------------------------------------------------------------
CREATE TRIGGER IF NOT EXISTS trg_messages_after_delete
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
