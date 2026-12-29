//! SQLCipher connection opener and Android TV eMMC tuning pragmas.
//!
//! Security contract: **fail-closed**. After applying `PRAGMA key` and
//! `PRAGMA cipher_page_size = 4096`, we immediately query `sqlite_master`.
//! If the key is wrong or the file is an unencrypted SQLite database, opening
//! returns an error and never falls back to plaintext.

use std::fs::File;
use std::io::Read;
use std::path::Path;

use anyhow::{Context, Result, bail};
use rusqlite::{Connection, OpenFlags};
use zeroize::Zeroizing;

/// SQLite plaintext database header magic (first 16 bytes).
const SQLITE_MAGIC: &[u8; 16] = b"SQLite format 3\0";

/// Android TV eMMC-optimized cache size for low-RAM devices (<= 2 GiB):
/// 1024 pages * 4 KiB = 4 MiB.
pub const CACHE_PAGES_LOW_RAM: i64 = 1024;

/// Cache size for devices with >= 3 GiB RAM:
/// 4096 pages * 4 KiB = 16 MiB.
pub const CACHE_PAGES_STANDARD: i64 = 4096;

/// Format a 32-byte raw key as a SQLCipher hex literal wrapped in `Zeroizing`.
///
/// Output format: `x'<64 lowercase hex chars>'`.
pub fn key_literal(key: &[u8; 32]) -> Zeroizing<String> {
    let mut s = Zeroizing::new(String::with_capacity(67));
    s.push_str("x'");
    for byte in key {
        const HEX: &[u8; 16] = b"0123456789abcdef";
        s.push(HEX[(byte >> 4) as usize] as char);
        s.push(HEX[(byte & 0x0f) as usize] as char);
    }
    s.push('\'');
    s
}

/// Inspect the first 16 bytes of a file to determine whether it is a plaintext
/// SQLite 3 database. Returns `Ok(false)` if the file does not exist or is
/// shorter than 16 bytes.
pub fn is_plaintext_sqlite(path: &Path) -> Result<bool> {
    if !path.exists() {
        return Ok(false);
    }
    let mut file = File::open(path)
        .with_context(|| format!("failed to open database header at {}", path.display()))?;
    let mut header = [0u8; 16];
    let mut read_total = 0usize;
    while read_total < header.len() {
        match file.read(&mut header[read_total..]) {
            Ok(0) => return Ok(false),
            Ok(n) => read_total += n,
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(err.into()),
        }
    }
    Ok(&header == SQLITE_MAGIC)
}

/// Open (or create) an encrypted 4 KiB SQLCipher database with Android TV
/// eMMC pragmas and fail-closed verification.
pub fn open_encrypted(path: &Path, key: &[u8; 32], low_ram: bool) -> Result<Connection> {
    if let Some(parent) = path.parent()
        && !parent.as_os_str().is_empty()
    {
        let created = !parent.exists();
        std::fs::create_dir_all(parent)
            .with_context(|| format!("failed to create archive directory {}", parent.display()))?;
        #[cfg(unix)]
        if created {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(parent, std::fs::Permissions::from_mode(0o700));
        }
    }

    if is_plaintext_sqlite(path)? {
        bail!(
            "refusing to open plaintext SQLite database at {} (SQLCipher required)",
            path.display()
        );
    }

    let flags = OpenFlags::SQLITE_OPEN_READ_WRITE
        | OpenFlags::SQLITE_OPEN_CREATE
        | OpenFlags::SQLITE_OPEN_NO_MUTEX;

    let conn = Connection::open_with_flags(path, flags)
        .with_context(|| format!("failed to open SQLCipher database at {}", path.display()))?;

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }

    apply_encrypted_pragmas(&conn, key, low_ram)?;
    Ok(conn)
}

/// Apply key, cipher page size, and Android TV eMMC pragmas, then verify the
/// database is readable with the supplied key (fail-closed).
pub fn apply_encrypted_pragmas(conn: &Connection, key: &[u8; 32], low_ram: bool) -> Result<()> {
    let key_lit = key_literal(key);
    let key_pragma = Zeroizing::new(format!("PRAGMA key = \"{}\";", key_lit.as_str()));
    conn.execute_batch(key_pragma.as_str())
        .context("failed to apply SQLCipher key")?;
    drop(key_pragma);
    drop(key_lit);

    let cache_pages = if low_ram {
        CACHE_PAGES_LOW_RAM
    } else {
        CACHE_PAGES_STANDARD
    };

    // Cipher page size MUST be set before any schema read/write on a new DB.
    // `cipher_memory_security` is set to OFF to avoid mlock pressure on
    // low-RAM Android TV devices (e.g. 991 MB MiTV4I).
    conn.execute_batch(
        "PRAGMA cipher_page_size = 4096;
         PRAGMA cipher_memory_security = OFF;",
    )
    .context("failed to apply SQLCipher cipher pragmas")?;

    // Fail-closed key verification: forces SQLCipher to decrypt page 1 before
    // switching journal mode or mutating database headers.
    let _master_count: i64 = conn
        .query_row("SELECT count(*) FROM sqlite_master;", [], |row| row.get(0))
        .context("SQLCipher verification failed (wrong key or corrupt/plaintext database)")?;

    conn.execute_batch(&format!(
        "PRAGMA journal_mode = WAL;
         PRAGMA synchronous = NORMAL;
         PRAGMA mmap_size = 0;
         PRAGMA cache_size = {cache_pages};
         PRAGMA wal_autocheckpoint = 1000;
         PRAGMA temp_store = MEMORY;
         PRAGMA busy_timeout = 5000;"
    ))
    .context("failed to apply SQLCipher/eMMC pragmas")?;

    Ok(())
}

/// Release unused SQLite heap allocations (call on TV background/idle).
pub fn shrink_memory(conn: &Connection) -> Result<()> {
    conn.execute_batch("PRAGMA shrink_memory;")
        .context("PRAGMA shrink_memory failed")
}

/// Run a non-blocking passive WAL checkpoint.
pub fn checkpoint_passive(conn: &Connection) -> Result<(i64, i64, i64)> {
    conn.query_row("PRAGMA wal_checkpoint(PASSIVE);", [], |row| {
        Ok((row.get(0)?, row.get(1)?, row.get(2)?))
    })
    .context("PRAGMA wal_checkpoint(PASSIVE) failed")
}
