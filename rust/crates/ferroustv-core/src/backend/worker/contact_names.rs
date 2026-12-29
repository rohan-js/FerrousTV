//! One-time recovery of saved contact names via `CriticalUnblockLow` snapshot
//! resync so an already-linked TV session fills missing names without re-pairing.

use std::sync::Arc;

use tokio::sync::mpsc;
use whatsapp_rust::prelude::Client;
use whatsapp_rust::{AppStateResyncMode, WAPatchName};

use crate::archive::Archive;
use crate::backend::worker::WorkerInternal;

/// Archive `meta` marker indicating the contact snapshot replay completed.
pub const FIRST_NAMES_RECOVERED: &str = "contact_first_names_recovered_v2";

/// Tracks the one-time contact snapshot recovery lifecycle.
#[derive(Debug, Default)]
pub struct ContactNameRecovery {
    recovered: bool,
    in_flight: bool,
}

impl ContactNameRecovery {
    pub fn new() -> Self {
        Self::default()
    }

    /// Loads completion state from the encrypted archive metadata table.
    pub fn load_from_archive(&mut self, archive: &Archive) {
        self.recovered = archive
            .get_meta(FIRST_NAMES_RECOVERED)
            .ok()
            .flatten()
            .as_deref()
            == Some("complete");
    }

    /// Spawns the one-time `CriticalUnblockLow` snapshot resync if not yet done.
    pub fn maybe_start(
        &mut self,
        client: Option<Arc<Client>>,
        connected: bool,
        internal_tx: &mpsc::UnboundedSender<WorkerInternal>,
    ) {
        if self.recovered || self.in_flight || !connected {
            return;
        }
        let Some(client) = client else {
            return;
        };
        self.in_flight = true;
        log::info!("recovering saved contact names from phone via CriticalUnblockLow snapshot");
        let tx = internal_tx.clone();
        tokio::spawn(async move {
            let complete = match client
                .resync_app_state(
                    [WAPatchName::CriticalUnblockLow],
                    AppStateResyncMode::Snapshot,
                )
                .await
            {
                Ok(report) => report.synced.contains(&WAPatchName::CriticalUnblockLow),
                Err(err) => {
                    log::warn!("could not recover contact names: {err}");
                    false
                }
            };
            let _ = tx.send(WorkerInternal::FirstNamesRecovered { complete });
        });
    }

    /// Records the completion result; retries on next connection if incomplete.
    pub fn on_finished(&mut self, complete: bool, archive: Option<&Archive>) {
        self.in_flight = false;
        if !complete {
            log::warn!("contact name snapshot incomplete; will retry on next connection");
            return;
        }
        self.recovered = true;
        if let Some(archive) = archive {
            if let Err(err) = archive.set_meta(FIRST_NAMES_RECOVERED, "complete") {
                log::warn!("failed to persist {FIRST_NAMES_RECOVERED}: {err}");
            }
        }
    }

    pub fn reset(&mut self) {
        self.recovered = false;
        self.in_flight = false;
    }
}
