//! Durable outbound message retry queue backed by `outbound_outbox`.
//!
//! Uses capped exponential backoff from `2s` up to `300s` (5 minutes).

use rusqlite::{Connection, OptionalExtension, params};

use super::batch::Batch;

/// Base retry delay in seconds.
pub const BACKOFF_BASE_SECS: i64 = 2;

/// Maximum retry delay in seconds (5 minutes).
pub const BACKOFF_CAP_SECS: i64 = 300;

/// An entry in the durable outbound retry queue.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OutboxEntry {
    pub id: String,
    pub chat: String,
    pub payload_json: String,
    pub attempts: u32,
    pub next_retry_at: i64,
    pub created_at: i64,
    pub last_error: Option<String>,
}

/// Compute the capped exponential backoff delay in seconds for the given
/// 1-based attempt number: `min(2 * 2^(attempt - 1), 300)`.
pub fn backoff_delay_secs(attempt: u32) -> i64 {
    if attempt == 0 {
        return BACKOFF_BASE_SECS;
    }
    let shift = (attempt - 1).min(16);
    BACKOFF_BASE_SECS
        .saturating_mul(1_i64 << shift)
        .min(BACKOFF_CAP_SECS)
}

/// Enqueue an outbound payload for durable delivery.
pub fn enqueue(
    conn: &Connection,
    id: &str,
    chat: &str,
    payload_json: &str,
    now_unix: i64,
) -> rusqlite::Result<()> {
    conn.execute(
        "INSERT INTO outbound_outbox (id, chat, payload_json, attempts, next_retry_at, created_at, last_error)
         VALUES (?1, ?2, ?3, 0, ?4, ?4, NULL)
         ON CONFLICT(id) DO UPDATE SET
             chat = excluded.chat,
             payload_json = excluded.payload_json;",
        params![id, chat, payload_json, now_unix],
    )?;
    Ok(())
}

/// Fetch outbound entries whose `next_retry_at <= now_unix`.
pub fn due_entries(
    conn: &Connection,
    now_unix: i64,
    limit: usize,
) -> rusqlite::Result<Vec<OutboxEntry>> {
    if limit == 0 {
        return Ok(Vec::new());
    }
    let mut stmt = conn.prepare_cached(
        "SELECT id, chat, payload_json, attempts, next_retry_at, created_at, last_error
         FROM outbound_outbox
         WHERE next_retry_at <= ?1
         ORDER BY next_retry_at ASC, created_at ASC
         LIMIT ?2;",
    )?;
    let rows = stmt.query_map(params![now_unix, limit.min(i64::MAX as usize) as i64], |row| {
        Ok(OutboxEntry {
            id: row.get(0)?,
            chat: row.get(1)?,
            payload_json: row.get(2)?,
            attempts: row.get::<_, i64>(3)?.max(0) as u32,
            next_retry_at: row.get(4)?,
            created_at: row.get(5)?,
            last_error: row.get(6)?,
        })
    })?;
    let mut entries = Vec::new();
    for row in rows {
        entries.push(row?);
    }
    Ok(entries)
}

/// Atomically claim due outbound entries inside a [`Batch`], bumping
/// `next_retry_at` to `now + lease_secs` so concurrent workers never double-send.
pub fn claim_due(
    conn: &Connection,
    now: i64,
    lease_secs: i64,
    limit: usize,
) -> rusqlite::Result<Vec<OutboxEntry>> {
    if limit == 0 {
        return Ok(Vec::new());
    }
    let lease_until = now.saturating_add(lease_secs.max(1));
    let batch = Batch::begin(conn)?;
    let c = batch.conn();
    let entries = due_entries(c, now, limit)?;
    for entry in &entries {
        c.execute(
            "UPDATE outbound_outbox SET next_retry_at = ?2 WHERE id = ?1;",
            params![entry.id, lease_until],
        )?;
    }
    batch.commit()?;
    Ok(entries
        .into_iter()
        .map(|mut e| {
            e.next_retry_at = lease_until;
            e
        })
        .collect())
}

/// Delete an outbox entry scoped to `(chat, msg_id)` (e.g., to quarantine invalid JIDs).
pub fn delete_entry(conn: &Connection, chat: &str, msg_id: &str) -> rusqlite::Result<bool> {
    let deleted = conn.execute(
        "DELETE FROM outbound_outbox WHERE chat = ?1 AND id = ?2;",
        params![chat, msg_id],
    )?;
    Ok(deleted > 0)
}

/// Increment `attempts`, record `error`, and schedule the next retry using
/// capped exponential backoff (`2s..300s`). Returns the scheduled `next_retry_at`.
pub fn mark_attempt_failed(
    conn: &Connection,
    id: &str,
    now_unix: i64,
    error: &str,
) -> rusqlite::Result<Option<i64>> {
    let batch = Batch::begin(conn)?;
    let c = batch.conn();
    let current_attempts: Option<u32> = c
        .query_row(
            "SELECT attempts FROM outbound_outbox WHERE id = ?1;",
            params![id],
            |row| Ok(row.get::<_, i64>(0)?.max(0) as u32),
        )
        .optional()?;
    let Some(prev) = current_attempts else {
        batch.commit()?;
        return Ok(None);
    };
    let next_attempt = prev.saturating_add(1);
    let delay = backoff_delay_secs(next_attempt);
    let next_retry_at = now_unix.saturating_add(delay);

    c.execute(
        "UPDATE outbound_outbox
         SET attempts = ?2,
             next_retry_at = ?3,
             last_error = ?4
         WHERE id = ?1;",
        params![id, next_attempt as i64, next_retry_at, error],
    )?;
    batch.commit()?;
    Ok(Some(next_retry_at))
}

/// Remove a successfully sent entry from `outbound_outbox`.
pub fn mark_sent_and_remove(conn: &Connection, id: &str) -> rusqlite::Result<bool> {
    let deleted = conn.execute("DELETE FROM outbound_outbox WHERE id = ?1;", params![id])?;
    Ok(deleted > 0)
}
