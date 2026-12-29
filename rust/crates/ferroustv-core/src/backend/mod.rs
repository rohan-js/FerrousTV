//! Dedicated async backend handle hosting a 2-worker Tokio runtime for FerrousTV.
//!
//! Android TV devices commonly run on quad-core ARM SoCs with 1.5–2 GB RAM.
//! Hosting a dedicated OS thread with a `worker_threads(2)` multi-thread runtime keeps
//! the JNI / Kotlin UI thread completely non-blocking while avoiding excessive thread
//! stacks and context-switching overhead.

pub mod device_store;
pub mod favorite_chats;
pub mod link_watch;
pub mod read_sync;
pub mod transport;
pub mod worker;

use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use tokio::runtime::Builder as RuntimeBuilder;
use tokio::sync::{mpsc, oneshot};

use crate::wire::{Command, Event};

/// Default capacity of the bounded command channel from JNI to the backend.
pub const COMMAND_CHANNEL_CAPACITY: usize = 256;

/// Default capacity of the bounded event channel from the backend to JNI/UI.
pub const EVENT_CHANNEL_CAPACITY: usize = 512;

/// Default deadline for graceful backend shutdown on `onDestroy` / process teardown.
pub const DEFAULT_SHUTDOWN_DEADLINE: Duration = Duration::from_secs(5);

/// Lock-free atomic gate allowing the JNI thread to cancel an active media upload
/// immediately without waiting behind queued commands.
#[derive(Debug, Clone)]
pub struct UploadGate {
    state: Arc<AtomicU8>,
}

impl UploadGate {
    /// Upload idle / allowed to proceed.
    pub const IDLE: u8 = 0;
    /// Upload cancellation requested by the UI or OS.
    pub const CANCELLED: u8 = 1;

    /// Creates a new gate initialized to [`Self::IDLE`].
    pub fn new() -> Self {
        Self {
            state: Arc::new(AtomicU8::new(Self::IDLE)),
        }
    }

    /// Signals cancellation directly from any thread (including JNI) using release semantics.
    #[inline]
    pub fn cancel(&self) {
        self.state.store(Self::CANCELLED, Ordering::Release);
    }

    /// Resets the gate back to [`Self::IDLE`] before starting a new upload.
    #[inline]
    pub fn reset(&self) {
        self.state.store(Self::IDLE, Ordering::Release);
    }

    /// Returns `true` if cancellation has been requested.
    #[inline]
    pub fn is_cancelled(&self) -> bool {
        self.state.load(Ordering::Acquire) == Self::CANCELLED
    }

    /// Exposes the underlying atomic flag for direct inspection or sharing.
    #[inline]
    pub fn raw(&self) -> &Arc<AtomicU8> {
        &self.state
    }
}

impl Default for UploadGate {
    fn default() -> Self {
        Self::new()
    }
}

/// Callback invoked by the backend whenever one or more [`Event`]s are pushed
/// to the outgoing queue, waking the host UI / JNI bridge without busy polling.
pub trait Waker: Send + Sync + 'static {
    /// Called after events have been enqueued into the backend event buffer.
    fn wake(&self);
}

impl<F> Waker for F
where
    F: Fn() + Send + Sync + 'static,
{
    fn wake(&self) {
        self();
    }
}

/// Configuration for spawning a [`Backend`].
pub struct BackendConfig {
    /// Optional app data directory where encrypted `session.db` and `archive.db` live.
    pub data_dir: String,
    /// Android hardware model string (e.g. `"BRAVIA 4K VH2"` or `"SHIELD Android TV"`).
    pub device_model: String,
    /// Whether the device is classified as low-RAM (≤ 2 GB RAM).
    pub low_ram: bool,
    /// Whether experimental group calling is enabled (defaults to `false`).
    pub experimental_group_calls: bool,
}

impl Default for BackendConfig {
    fn default() -> Self {
        Self {
            data_dir: String::new(),
            device_model: "Android TV".to_owned(),
            low_ram: true,
            experimental_group_calls: false,
        }
    }
}

/// Handle to the running FerrousTV backend worker thread.
pub struct Backend {
    cmd_tx: mpsc::Sender<Command>,
    event_rx: std::sync::Mutex<mpsc::Receiver<Event>>,
    cancel_upload: UploadGate,
    shutdown_tx: Option<oneshot::Sender<()>>,
    thread: Option<JoinHandle<()>>,
}

impl Backend {
    /// Spawns a dedicated thread hosting a 2-worker Tokio multi-thread runtime and
    /// starts the account worker event loop.
    pub fn spawn(
        config: BackendConfig,
        waker: Arc<dyn Waker>,
    ) -> std::io::Result<Self> {
        let (cmd_tx, cmd_rx) = mpsc::channel::<Command>(COMMAND_CHANNEL_CAPACITY);
        let (event_tx, event_rx) = mpsc::channel::<Event>(EVENT_CHANNEL_CAPACITY);
        let (shutdown_tx, shutdown_rx) = oneshot::channel::<()>();
        let cancel_upload = UploadGate::new();
        let worker_upload_gate = cancel_upload.clone();

        let thread = thread::Builder::new()
            .name("ferroustv-backend".to_owned())
            .spawn(move || {
                let runtime = match RuntimeBuilder::new_multi_thread()
                    .worker_threads(2)
                    .thread_name("ferroustv-rt")
                    .enable_all()
                    .build()
                {
                    Ok(rt) => rt,
                    Err(err) => {
                        log::error!("failed to build tokio runtime: {err}");
                        return;
                    }
                };

                runtime.block_on(async move {
                    let mut account_worker = worker::AccountWorker::new(
                        config,
                        event_tx,
                        waker,
                        worker_upload_gate,
                    );
                    account_worker.emit(Event::Ready {
                        schema_hash: crate::wire::SCHEMA_HASH,
                        active_account: crate::model::AccountId::first(),
                    });
                    account_worker.run(cmd_rx, shutdown_rx).await;
                });
            })?;

        Ok(Self {
            cmd_tx,
            event_rx: std::sync::Mutex::new(event_rx),
            cancel_upload,
            shutdown_tx: Some(shutdown_tx),
            thread: Some(thread),
        })
    }

    /// Non-blocking enqueue of a [`Command`] from JNI or host callers.
    ///
    /// Returns `Err` if the bounded channel is full or the backend has stopped.
    pub fn try_send(&self, cmd: Command) -> Result<(), mpsc::error::TrySendError<Command>> {
        self.cmd_tx.try_send(cmd)
    }

    /// Async enqueue of a [`Command`].
    pub async fn send(&self, cmd: Command) -> Result<(), mpsc::error::SendError<Command>> {
        self.cmd_tx.send(cmd).await
    }

    /// Clones the command sender for callers that need concurrent submission.
    pub fn command_sender(&self) -> mpsc::Sender<Command> {
        self.cmd_tx.clone()
    }

    /// Returns a clone of the lock-free [`UploadGate`].
    pub fn cancel_upload_gate(&self) -> UploadGate {
        self.cancel_upload.clone()
    }

    /// Directly flips the upload cancellation atomic gate without touching the command queue.
    #[inline]
    pub fn cancel_upload(&self) {
        self.cancel_upload.cancel();
    }

    /// Drains all currently queued [`Event`]s without blocking.
    pub fn drain_events(&self) -> Vec<Event> {
        let mut out = Vec::new();
        if let Ok(mut rx) = self.event_rx.lock() {
            while let Ok(ev) = rx.try_recv() {
                out.push(ev);
            }
        }
        out
    }

    /// Requests graceful shutdown and joins the backend thread up to `deadline`.
    ///
    /// Returns `true` if the backend thread exited cleanly before the deadline expired.
    pub fn shutdown(mut self, deadline: Duration) -> bool {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }

        let Some(handle) = self.thread.take() else {
            return true;
        };

        let start = Instant::now();
        while !handle.is_finished() {
            if start.elapsed() >= deadline {
                log::warn!(
                    "backend shutdown exceeded deadline ({deadline:?}); detaching thread"
                );
                return false;
            }
            thread::sleep(Duration::from_millis(10));
        }

        handle.join().is_ok()
    }
}

impl Drop for Backend {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}
