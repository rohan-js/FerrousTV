//! One-time recovery of starred messages and favorites snapshot via `RegularHigh`
//! app-state resync.

use std::sync::Arc;

use tokio::sync::mpsc;
use whatsapp_rust::prelude::Client;
use whatsapp_rust::{AppStateResyncMode, WAPatchName};

use crate::archive::Archive;
use crate::backend::worker::WorkerInternal;

/// Archive `meta` marker indicating the star/favorite snapshot replay completed.
pub const STARS_RECOVERED: &str = "stars_recovered_v1";

/// Tracks the one-time `RegularHigh` snapshot recovery lifecycle.
#[derive(Debug, Default)]
pub struct StarRecovery {
    recovered: bool,
    in_flight: bool,
}

impl StarRecovery {
    pub fn new() -> Self {
        Self::default()
    }

    /// Loads completion state from the encrypted archive metadata table.
    pub fn load_from_archive(&mut self, archive: &Archive) {
        self.recovered = archive
            .get_meta(STARS_RECOVERED)
            .ok()
            .flatten()
            .as_deref()
            == Some("complete");
    }

    /// Spawns the one-time `RegularHigh` snapshot resync if not yet done.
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
        log::info!("recovering starred messages & favorites via RegularHigh snapshot");
        let tx = internal_tx.clone();
        tokio::spawn(async move {
            let complete = match client
                .resync_app_state([WAPatchName::RegularHigh], AppStateResyncMode::Snapshot)
                .await
            {
                Ok(report) => report.synced.contains(&WAPatchName::RegularHigh),
                Err(err) => {
                    log::warn!("could not recover starred messages: {err}");
                    false
                }
            };
            let _ = tx.send(WorkerInternal::StarsRecovered { complete });
        });
    }

    /// Records the completion result. Returns `true` when the UI should refresh its starred list.
    pub fn on_finished(&mut self, complete: bool, archive: Option<&Archive>) -> bool {
        self.in_flight = false;
        if !complete {
            log::warn!("star snapshot incomplete; will retry on next connection");
            return false;
        }
        self.recovered = true;
        if let Some(archive) = archive {
            if let Err(err) = archive.set_meta(STARS_RECOVERED, "complete") {
                log::warn!("failed to persist {STARS_RECOVERED}: {err}");
            }
        }
        true
    }

    pub fn reset(&mut self) {
        self.recovered = false;
        self.in_flight = false;
    }
}
