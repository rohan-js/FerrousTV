//! Helpers and documentation for `whatsapp-rust` `sqlite-storage` `session.db`
//! and legacy schema preservation.
//!
//! # Storage Security Model
//!
//! `session.db` is an **OS-sandboxed plain SQLite** database owned by
//! `whatsapp-rust`'s `SqliteStore::open` — it is **not** SQLCipher-encrypted.
//! It is protected at rest by Android's private app sandbox (`0o600` Unix file
//! permissions, `allowBackup=false`, and backup exclusion rules). Meanwhile,
//! `archive.db` (containing all chat history, messages, and the FTS5 index) is
//! SQLCipher AES-256 encrypted using the Android Keystore-wrapped 256-bit DEK.
//!
//! # Legacy Column Preservation (`msg_secrets.created_at`)
//!
//! Older `whatsapp-rust` migrations may omit or alter `msg_secrets.created_at`.
//! [`preserve_legacy_column`] and [`ensure_legacy_column`] apply an idempotent
//! `ALTER TABLE` check so existing installs retain message secret timestamps
//! without losing history or breaking rollback compatibility.

use std::path::{Path, PathBuf};

/// File name of the OS-sandboxed WhatsApp Signal/session database.
pub const SESSION_DB_FILENAME: &str = "session.db";

/// Table and column preserved across `whatsapp-rust` `sqlite-storage` migrations.
pub const LEGACY_TABLE: &str = "msg_secrets";
pub const LEGACY_COLUMN: &str = "created_at";

/// Options for preparing the OS-sandboxed `whatsapp-rust` `session.db` directory.
#[derive(Debug, Clone)]
pub struct SessionDbConfig {
    /// Absolute path to `session.db`.
    pub path: PathBuf,
    /// Whether `whatsapp-rust` is expected to use WAL mode.
    pub wal_mode: bool,
}

impl SessionDbConfig {
    /// Builds a configuration pointing to `<data_dir>/session.db`.
    ///
    /// Note: `_unused_key` is retained solely for call-site compatibility;
    /// `session.db` is owned by `whatsapp-rust` as OS-sandboxed SQLite and is
    /// not SQLCipher-encrypted.
    pub fn in_dir(data_dir: impl AsRef<Path>, _unused_key: [u8; 32]) -> Self {
        Self {
            path: data_dir.as_ref().join(SESSION_DB_FILENAME),
            wal_mode: true,
        }
    }
}

/// Returns the `ALTER TABLE` SQL statement to preserve `msg_secrets.created_at`
/// when missing from a migrated `session.db`.
pub fn preserve_legacy_column_sql() -> &'static str {
    "ALTER TABLE msg_secrets ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0;"
}

/// Descriptor for the legacy column preservation hook passed to schema initialization.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LegacyColumnHook {
    pub table: &'static str,
    pub column: &'static str,
    pub alter_sql: &'static str,
}

/// Returns the canonical `msg_secrets.created_at` preservation hook.
pub const fn preserve_legacy_column() -> LegacyColumnHook {
    LegacyColumnHook {
        table: LEGACY_TABLE,
        column: LEGACY_COLUMN,
        alter_sql: "ALTER TABLE msg_secrets ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0;",
    }
}

/// Checks `conn` for the legacy column described by [`preserve_legacy_column`]
/// and runs its `ALTER TABLE` if the table exists and the column is missing.
/// Returns `Ok(true)` if the column was added, `Ok(false)` otherwise.
pub fn ensure_legacy_column(conn: &rusqlite::Connection) -> rusqlite::Result<bool> {
    let hook = preserve_legacy_column();
    let table_exists: bool = conn
        .query_row(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?1 LIMIT 1;",
            [hook.table],
            |_| Ok(()),
        )
        .is_ok();
    if !table_exists {
        return Ok(false);
    }
    let mut stmt = conn.prepare(&format!("PRAGMA table_info(\"{}\");", hook.table))?;
    let mut has_col = false;
    let rows = stmt.query_map([], |row| row.get::<_, String>(1))?;
    for row in rows {
        if row? == hook.column {
            has_col = true;
            break;
        }
    }
    drop(stmt);
    if has_col {
        return Ok(false);
    }
    conn.execute_batch(hook.alter_sql)?;
    Ok(true)
}

/// Validates that the `session.db` parent directory exists and enforces `0o600`
/// Unix permissions on existing `session.db*` files.
pub fn prepare_session_db(config: &SessionDbConfig) -> std::io::Result<()> {
    if let Some(parent) = config.path.parent() {
        if !parent.as_os_str().is_empty() && !parent.exists() {
            std::fs::create_dir_all(parent)?;
        }
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        for suffix in ["", "-wal", "-shm"] {
            let mut candidate = config.path.as_os_str().to_owned();
            candidate.push(suffix);
            let path = Path::new(&candidate);
            if path.exists() {
                let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_column_hook_targets_msg_secrets_created_at() {
        let hook = preserve_legacy_column();
        assert_eq!(hook.table, "msg_secrets");
        assert_eq!(hook.column, "created_at");
        assert!(hook.alter_sql.contains("msg_secrets"));
        assert!(hook.alter_sql.contains("created_at"));
    }

    #[test]
    fn ensure_legacy_column_adds_missing_column_idempotently() {
        let conn = rusqlite::Connection::open_in_memory().unwrap();
        assert!(!ensure_legacy_column(&conn).unwrap());
        conn.execute_batch("CREATE TABLE msg_secrets (id TEXT PRIMARY KEY);")
            .unwrap();
        assert!(ensure_legacy_column(&conn).unwrap());
        assert!(!ensure_legacy_column(&conn).unwrap());
    }

    #[test]
    fn prepare_session_db_creates_parent_dir() {
        let dir = tempfile::tempdir().unwrap();
        let nested = dir.path().join("acct_1");
        let cfg = SessionDbConfig::in_dir(&nested, [0u8; 32]);
        prepare_session_db(&cfg).unwrap();
        assert!(nested.exists());
    }
}
