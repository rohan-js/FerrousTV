//! RAII savepoint wrapper supporting nested batches on a single `Connection`.

use rusqlite::Connection;

/// An RAII SQLite savepoint batch.
///
/// On creation, opens `SAVEPOINT batch_<depth>`. Calling [`Batch::commit`]
/// executes `RELEASE SAVEPOINT batch_<depth>`. Dropping without committing
/// rolls back to the savepoint and releases it so no dangling savepoint remains.
pub struct Batch<'a> {
    conn: &'a Connection,
    name: String,
    committed: bool,
}

impl<'a> Batch<'a> {
    /// Start a new savepoint batch. Nested calls use distinct savepoint names
    /// so inner rollbacks never clobber outer work.
    pub fn begin(conn: &'a Connection) -> rusqlite::Result<Self> {
        let name = next_savepoint_name();
        conn.execute_batch(&format!("SAVEPOINT {name};"))?;
        Ok(Self {
            conn,
            name,
            committed: false,
        })
    }

    /// Borrow the underlying connection.
    pub fn conn(&self) -> &Connection {
        self.conn
    }

    /// Commit (release) the savepoint.
    pub fn commit(mut self) -> rusqlite::Result<()> {
        self.conn
            .execute_batch(&format!("RELEASE SAVEPOINT {};", self.name))?;
        self.committed = true;
        Ok(())
    }

    /// Explicitly roll back and release the savepoint, returning any error.
    pub fn rollback(mut self) -> rusqlite::Result<()> {
        self.conn.execute_batch(&format!(
            "ROLLBACK TO SAVEPOINT {}; RELEASE SAVEPOINT {};",
            self.name, self.name
        ))?;
        self.committed = true;
        Ok(())
    }
}

impl Drop for Batch<'_> {
    fn drop(&mut self) {
        if !self.committed {
            if let Err(err) = self.conn.execute_batch(&format!(
                "ROLLBACK TO SAVEPOINT {}; RELEASE SAVEPOINT {};",
                self.name, self.name
            )) {
                log::error!("failed to rollback savepoint {}: {err}", self.name);
            }
        }
    }
}

fn next_savepoint_name() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let id = COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("batch_{id}")
}
