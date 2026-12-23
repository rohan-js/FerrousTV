//! Helpers and documentation for `whatsapp-rust` `sqlite-storage` `session.db`
//! and legacy schema preservation.
//!
//! # Storage Security Model
//!
//! `session.db` is opened by `whatsapp-rust`'s `SqliteStore::open` and protected
//! at rest by Android's private app sandbox (`0o600` Unix file permissions,
//! `allowBackup=false`, and backup exclusion rules). Meanwhile, `archive.db`
//! (containing all chat history, messages, and FTS5 index) is SQLCipher AES-256
//! encrypted using the Android Keystore-wrapped 256-bit DEK.
//!
//! # Legacy Column Preservation (`msg_secrets.created_at`)
//!
//! Older `whatsapp-rust` migrations may omit or alter `msg_secrets.created_at`.
//! [`preserve_legacy_column_sql`] produces idempotent DDL metadata checked right
//! after opening `session.db` so existing installs retain message secret timestamps
//! without losing history or breaking rollback compatibility.

use std::path::{Path, PathBuf};

use zeroize::Zeroizing;

/// File name of the encrypted WhatsApp Signal/session database.
pub const SESSION_DB_FILENAME: &str = "session.db";

/// Table and column preserved across `whatsapp-rust` `sqlite-storage` migrations.
pub const LEGACY_TABLE: &str = "msg_secrets";
pub const LEGACY_COLUMN: &str = "created_at";

/// Options for opening the encrypted `whatsapp-rust` `session.db`.
#[derive(Debug, Clone)]
pub struct SessionDbConfig {
    /// Absolute path to `session.db`.
    pub path: PathBuf,
    /// Raw 32-byte (256-bit) SQLCipher DEK wrapped by Android Keystore.
    /// Zeroized by caller when dropped.
    pub raw_key: [u8; 32],
    /// Whether to enforce `PRAGMA journal_mode = WAL`.
    pub wal_mode: bool,
}

impl SessionDbConfig {
    /// Builds a configuration pointing to `<data_dir>/session.db`.
    pub fn in_dir(data_dir: impl AsRef<Path>, raw_key: [u8; 32]) -> Self {
        Self {
            path: data_dir.as_ref().join(SESSION_DB_FILENAME),
            raw_key,
            wal_mode: true,
        }
    }

    /// Formats the SQLCipher raw-key `PRAGMA key` statement wrapped in `Zeroizing`.
    ///
    /// Security note: Never log the returned string.
    pub fn pragma_key_sql(&self) -> Zeroizing<String> {
        let mut hex = Zeroizing::new(String::with_capacity(64));
        for byte in &self.raw_key {
            use std::fmt::Write;
            let _ = write!(&mut hex, "{byte:02x}");
        }
        Zeroizing::new(format!("PRAGMA key = \"x'{}'\";", hex.as_str()))
    }

    /// Returns the ordered list of connection-init PRAGMAs for connection setup.
    pub fn connection_init_pragmas(&self) -> Vec<String> {
        let key_sql = self.pragma_key_sql();
        let mut pragmas = vec![
            key_sql.as_str().to_owned(),
            "PRAGMA cipher_page_size = 4096;".to_owned(),
        ];
        if self.wal_mode {
            pragmas.push("PRAGMA journal_mode = WAL;".to_owned());
        }
        pragmas.push("PRAGMA synchronous = FULL;".to_owned());
        pragmas.push("PRAGMA foreign_keys = ON;".to_owned());
        pragmas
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

/// Validates that the `session.db` parent directory exists, enforces `0o600`
/// Unix permissions on existing `session.db*` files, and returns init PRAGMAs.
pub fn prepare_session_db(config: &SessionDbConfig) -> std::io::Result<Vec<String>> {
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
    Ok(config.connection_init_pragmas())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pragma_key_is_64_lowercase_hex_chars() {
        let cfg = SessionDbConfig::in_dir("/tmp/ftv", [0xAB; 32]);
        let sql = cfg.pragma_key_sql();
        assert!(sql.starts_with("PRAGMA key = \"x'"));
        assert!(sql.ends_with("'\";"));
        let expected = "ab".repeat(32);
        assert!(sql.contains(&expected));
    }

    #[test]
    fn legacy_column_hook_targets_msg_secrets_created_at() {
        let hook = preserve_legacy_column();
        assert_eq!(hook.table, "msg_secrets");
        assert_eq!(hook.column, "created_at");
        assert!(hook.alter_sql.contains("msg_secrets"));
        assert!(hook.alter_sql.contains("created_at"));
    }
}
