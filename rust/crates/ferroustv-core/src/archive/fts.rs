//! FTS5 full-text search helpers for `messages_fts`.
//!
//! `messages_fts` is configured with `tokenize='unicode61 remove_diacritics 2'`
//! and `prefix='2 3'`, so accent-insensitive and prefix queries work natively.

use rusqlite::{Connection, OptionalExtension, params};

/// A single full-text search hit pointing back to a row in `messages`.
#[derive(Debug, Clone, PartialEq)]
pub struct FtsHit {
    pub chat: String,
    pub msg_id: String,
    pub snippet: String,
    pub rank: f64,
}

/// Maximum characters inspected from a raw FTS5 search query.
const MAX_FTS_QUERY_CHARS: usize = 256;

/// Maximum number of search tokens emitted into an FTS5 MATCH expression.
const MAX_FTS_QUERY_TOKENS: usize = 16;

/// Sanitize arbitrary user input into a safe FTS5 MATCH query.
///
/// Caps input length and token count, splits into alphanumeric/Unicode tokens,
/// wraps each token in double quotes (escaping internal quotes), and appends `*`
/// to tokens of length >= 2 so the `prefix='2 3'` index serves live type-ahead queries.
pub fn sanitize_fts_query(raw: &str) -> String {
    let capped: String = raw.chars().take(MAX_FTS_QUERY_CHARS).collect();
    let mut terms = Vec::new();
    for token in capped.split(|c: char| !c.is_alphanumeric() && c != '\'') {
        if terms.len() >= MAX_FTS_QUERY_TOKENS {
            break;
        }
        let trimmed = token.trim_matches('\'');
        if trimmed.is_empty() {
            continue;
        }
        let escaped = trimmed.replace('"', "\"\"");
        if trimmed.chars().count() >= 2 {
            terms.push(format!("\"{escaped}\"*"));
        } else {
            terms.push(format!("\"{escaped}\""));
        }
    }
    terms.join(" ")
}

/// Insert or replace the FTS5 index entry for `(chat, id)` inside a savepoint.
///
/// An empty or whitespace-only `body` removes any existing FTS row.
pub fn upsert_fts(conn: &Connection, chat: &str, id: &str, body: &str) -> rusqlite::Result<()> {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let sp = format!("fts_upsert_{}", COUNTER.fetch_add(1, Ordering::Relaxed));

    conn.execute_batch(&format!("SAVEPOINT {sp};"))?;
    let res = (|| {
        delete_fts(conn, chat, id)?;
        let trimmed = body.trim();
        if trimmed.is_empty() {
            return Ok(());
        }
        conn.execute(
            "INSERT INTO messages_fts (chat, msg_id, body) VALUES (?1, ?2, ?3);",
            params![chat, id, trimmed],
        )?;
        Ok(())
    })();

    match res {
        Ok(()) => {
            conn.execute_batch(&format!("RELEASE SAVEPOINT {sp};"))?;
            Ok(())
        }
        Err(err) => {
            let _ = conn.execute_batch(&format!(
                "ROLLBACK TO SAVEPOINT {sp}; RELEASE SAVEPOINT {sp};"
            ));
            Err(err)
        }
    }
}

/// Delete the FTS5 index entry for `(chat, id)`.
pub fn delete_fts(conn: &Connection, chat: &str, id: &str) -> rusqlite::Result<()> {
    conn.execute(
        "DELETE FROM messages_fts WHERE chat = ?1 AND msg_id = ?2;",
        params![chat, id],
    )?;
    Ok(())
}

/// Search `messages_fts`, optionally scoped to a single `chat_filter`.
/// Returns up to `limit` hits ordered by BM25 relevance (best first).
pub fn search_fts(
    conn: &Connection,
    query: &str,
    chat_filter: Option<&str>,
    limit: usize,
) -> rusqlite::Result<Vec<FtsHit>> {
    let sanitized = sanitize_fts_query(query);
    if sanitized.is_empty() || limit == 0 {
        return Ok(Vec::new());
    }
    let limit_i64 = limit.min(i64::MAX as usize) as i64;

    let mut hits = Vec::new();
    match chat_filter {
        Some(chat) => {
            let mut stmt = conn.prepare_cached(
                "SELECT chat, msg_id,
                        snippet(messages_fts, 2, '[', ']', '…', 12) AS snip,
                        bm25(messages_fts) AS rank
                 FROM messages_fts
                 WHERE messages_fts MATCH ?1 AND chat = ?2
                 ORDER BY rank ASC
                 LIMIT ?3;",
            )?;
            let rows = stmt.query_map(params![sanitized, chat, limit_i64], |row| {
                Ok(FtsHit {
                    chat: row.get(0)?,
                    msg_id: row.get(1)?,
                    snippet: row.get(2)?,
                    rank: row.get(3)?,
                })
            })?;
            for row in rows {
                hits.push(row?);
            }
        }
        None => {
            let mut stmt = conn.prepare_cached(
                "SELECT chat, msg_id,
                        snippet(messages_fts, 2, '[', ']', '…', 12) AS snip,
                        bm25(messages_fts) AS rank
                 FROM messages_fts
                 WHERE messages_fts MATCH ?1
                 ORDER BY rank ASC
                 LIMIT ?2;",
            )?;
            let rows = stmt.query_map(params![sanitized, limit_i64], |row| {
                Ok(FtsHit {
                    chat: row.get(0)?,
                    msg_id: row.get(1)?,
                    snippet: row.get(2)?,
                    rank: row.get(3)?,
                })
            })?;
            for row in rows {
                hits.push(row?);
            }
        }
    }
    Ok(hits)
}

/// Look up whether a message currently has an FTS row (useful for diagnostics/tests).
#[allow(dead_code)]
pub fn has_fts_entry(conn: &Connection, chat: &str, id: &str) -> rusqlite::Result<bool> {
    let found: Option<i64> = conn
        .query_row(
            "SELECT 1 FROM messages_fts WHERE chat = ?1 AND msg_id = ?2 LIMIT 1;",
            params![chat, id],
            |row| row.get(0),
        )
        .optional()?;
    Ok(found.is_some())
}

/// Run FTS5 index segment optimization (call periodically when idle on TV).
pub fn optimize_fts(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute("INSERT INTO messages_fts (messages_fts) VALUES ('optimize');", [])?;
    Ok(())
}
