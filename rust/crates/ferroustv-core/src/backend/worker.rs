//! Per-account async worker driving FerrousTV's WhatsApp session, encrypted archive,
//! durable outbox, link watchdog, and Android TV lifecycle transitions.
//!
//! Architecture mirrors `zapfast`:
//! - `Archive` remains `None` until the Android Keystore DEK arrives via command.
//! - While `events_hidden` is `true` (e.g. locked behind app PIN or waiting for DEK),
//!   inbound events are buffered inside `early_events` (capped at [`MAX_WAITING`]
//!   entries and [`EARLY_EVENT_TTL`] = 1 hour) and **flushed on unlock** instead of
//!   being dropped or leaked to the UI.
//! - Durable local writes (outbox enqueue, delete barrier) always commit to SQLite
//!   before network dispatch or UI confirmation.

pub mod avatars;
pub mod channels;
pub mod contact_names;
pub mod early_events;
pub mod groups;
pub mod star_recovery;
pub mod statuses;

use std::collections::{BTreeSet, HashMap, VecDeque};
use std::io::{self, Seek, SeekFrom, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use ring::digest::{digest, SHA256};
use rusqlite::{params, OptionalExtension};
use tokio::sync::{mpsc, oneshot, Semaphore};
use whatsapp_rust::features::{
    GroupMetadata, GroupOverview, MediaRetryResult, MediaReuploadRequest, NewsletterMessage,
    NewsletterMetadata, PresencePolicy,
};
use whatsapp_rust::pair::NATIVE_CAMERA_DEEP_LINK_PREFIX;
use whatsapp_rust::pair_code::PairCodeOptions;
use whatsapp_rust::prelude::{
    Bot, BotHandle, Client, Jid, MessageExt, MessageField, SendOptions, wa,
};
use whatsapp_rust::store::SqliteStore;
use whatsapp_rust::types::events as wa_events;
use whatsapp_rust::types::presence::{ChatActivity, ReceiptType};
use whatsapp_rust::wacore::download::{DownloadWriter, Downloadable, MediaType};
use whatsapp_rust::wacore::history_sync::{HistorySyncStream, MAX_DECOMPRESSED};
use whatsapp_rust::wacore::iq::abprops;
use whatsapp_rust::wacore::stanza::groups::GroupNotificationAction;
use whatsapp_rust::wacore::store::DevicePropsOverride as WaDevicePropsOverride;
use whatsapp_rust::wacore_binary::jid::JidExt;
use whatsapp_rust::waproto::protobuf::Message as _;
use whatsapp_rust::{EditOptions, MediaReuploadError, MessageId, MessageRef, SendRequest};
use zeroize::Zeroizing;

use crate::app_lock::{hash_app_pin, verify_pin, LockLimiter};
use crate::archive::{
    checkpoint_passive, outbox, reconcile_lid, search_fts, Archive, ArchivedChat, ArchivedMessage,
    MessageCursor, LIVE_HISTORY_ORDER,
};
use crate::backend::device_store::{prepare_session_db, SessionDbConfig, SESSION_DB_FILENAME};
use crate::backend::favorite_chats::FavoriteSync;
use crate::backend::link_watch::{self, LinkWatch, Verdict};
use crate::backend::read_sync::ReadSync;
use crate::backend::transport::HappyEyeballsTransportFactory;
use crate::backend::{BackendConfig, UploadGate, Waker};
use crate::model::{
    AccountId, AccountSummary, CallLogEntry, CallStatus, Chat, ChatKind, Content, Delivery,
    LinkStatus as ModelLinkStatus, MentionRef, Message, ProfileSummary, Quoted, Reaction,
    SearchHit, Settings, ThemeMode, DEFAULT_QUICK_REPLIES,
};
use crate::wire::{Command, Event};

/// Maximum number of inbound events buffered before the archive is ready or unlocked.
pub const MAX_WAITING: usize = 512;

/// Maximum age of a buffered early event before eviction (1 hour).
pub const EARLY_EVENT_TTL: Duration = Duration::from_secs(60 * 60);

/// Archive `meta` table key storing the PBKDF2-HMAC-SHA256 app lock PIN hash.
const META_APP_LOCK_HASH: &str = "app_lock_hash";
/// Archive `meta` table key storing persisted `LockLimiter` failure count.
const META_LOCK_FAILURES: &str = "app_lock_failures";
/// Archive `meta` table key storing persisted `LockLimiter` cooldown expiry (Unix seconds).
const META_LOCK_UNTIL: &str = "app_lock_locked_until";
/// Archive `meta` table key storing persisted experimental group call setting.
const META_EXPERIMENTAL_GROUP_CALLS: &str = "experimental_group_calls";
/// Archive `meta` table key storing persisted background sync setting.
const META_BACKGROUND_SYNC: &str = "background_sync_enabled";
/// Archive `meta` table key storing persisted notification preview setting.
const META_HIDE_PREVIEW: &str = "notification_hide_preview";
/// Archive `meta` table key storing persisted UI language code.
const META_LANGUAGE_CODE: &str = "language_code";
/// Archive `meta` table key storing persisted quick replies JSON.
const META_QUICK_REPLIES: &str = "quick_replies";
/// Archive `meta` table key storing persisted theme mode (`"dark"` / `"light"`).
const META_THEME_MODE: &str = "theme_mode";
/// Maximum automatic pairing relink attempts before returning to Unlinked + toast.
const MAX_PAIRING_RETRIES: u32 = 3;
/// Per-MIME download caps protecting low-RAM TV storage.
const MAX_IMAGE_BYTES: u64 = 25 * 1024 * 1024;
const MAX_VIDEO_DOC_BYTES: u64 = 50 * 1024 * 1024;
const MAX_STICKER_BYTES: u64 = 5 * 1024 * 1024;

#[inline]
fn download_limit_for_mime(mime: &str) -> u64 {
    let lower = mime.to_ascii_lowercase();
    if lower.starts_with("image/webp") || lower.contains("sticker") {
        MAX_STICKER_BYTES
    } else if lower.starts_with("image/") {
        MAX_IMAGE_BYTES
    } else {
        MAX_VIDEO_DOC_BYTES
    }
}

/// Returns the enforced presence policy for FerrousTV (`Manual`: never auto-announce `available`).
#[inline]
pub fn default_presence_policy() -> PresencePolicy {
    PresencePolicy::Manual
}

/// Applies FerrousTV's manual presence policy to a `whatsapp_rust` [`Bot`] builder so a TV
/// sitting in the foreground or standby never auto-announces `available` and suppresses phone
/// notifications.
pub fn host_owned_presence<B, T, H, R>(
    builder: whatsapp_rust::bot::BotBuilder<B, T, H, R>,
) -> whatsapp_rust::bot::BotBuilder<B, T, H, R> {
    builder.with_presence_policy(default_presence_policy())
}

/// Lightweight [`wa_events::EventHandler`] forwarding `Arc<wa_events::Event>` into the worker loop.
struct WaEventBridge {
    tx: mpsc::UnboundedSender<Arc<wa_events::Event>>,
}

impl wa_events::EventHandler for WaEventBridge {
    fn handle_event(&self, event: Arc<wa_events::Event>) {
        let _ = self.tx.send(event);
    }
}

/// Maximum media download size (50 MB safety cap for low-RAM Android TV devices).
const MAX_MEDIA_BYTES: u64 = 50 * 1024 * 1024;
/// Maximum visible `@lid` chat entries resolved per `LoadChats` call.
const MAX_LID_RESOLVES_PER_PAGE: usize = 40;
/// Broadcast JID used by WhatsApp for Status updates.
const STATUS_BROADCAST_JID: &str = "status@broadcast";
/// Status messages expire after 24 hours (86,400 seconds).
const STATUS_TTL_SECS: i64 = 86_400;

/// Size-capped writer used with `Client::download_to_writer` to protect TV storage/RAM.
struct LimitedWriter<W> {
    inner: W,
    written: u64,
    max_bytes: u64,
}

impl<W> LimitedWriter<W> {
    fn new(inner: W, max_bytes: u64) -> Self {
        Self {
            inner,
            written: 0,
            max_bytes,
        }
    }

    fn into_inner(self) -> W {
        self.inner
    }
}

/// Drop guard resetting a single-flight [`AtomicBool`] when an async task finishes or unwinds.
struct AtomicBoolReset(Arc<AtomicBool>);

impl Drop for AtomicBoolReset {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

/// Drop guard removing a finished media download's `message_id` from `cancelled_downloads`.
struct DownloadCancelCleanup {
    set: Arc<Mutex<BTreeSet<String>>>,
    message_id: String,
}

impl Drop for DownloadCancelCleanup {
    fn drop(&mut self) {
        if let Ok(mut cancelled) = self.set.lock() {
            cancelled.remove(&self.message_id);
        }
    }
}

/// Wrapper overriding `direct_path` on a [`Downloadable`] after a media re-upload response.
struct ReuploadedDownloadable {
    inner: Box<dyn Downloadable>,
    direct_path: String,
}

impl Downloadable for ReuploadedDownloadable {
    fn direct_path(&self) -> Option<&str> {
        Some(self.direct_path.as_str())
    }

    fn media_key(&self) -> Option<&[u8]> {
        self.inner.media_key()
    }

    fn file_enc_sha256(&self) -> Option<&[u8]> {
        self.inner.file_enc_sha256()
    }

    fn file_sha256(&self) -> Option<&[u8]> {
        self.inner.file_sha256()
    }

    fn file_length(&self) -> Option<u64> {
        self.inner.file_length()
    }

    fn app_info(&self) -> MediaType {
        self.inner.app_info()
    }

    fn static_url(&self) -> Option<&str> {
        None
    }

    fn requires_encrypted_hash(&self) -> bool {
        false
    }

    fn is_encrypted(&self) -> bool {
        self.inner.is_encrypted()
    }
}

impl<W: Write> Write for LimitedWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let next = self.written.saturating_add(buf.len() as u64);
        if next > self.max_bytes {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "media exceeds 50 MB limit",
            ));
        }
        let n = self.inner.write(buf)?;
        self.written = self.written.saturating_add(n as u64);
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

impl<W: Seek> Seek for LimitedWriter<W> {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        let new_pos = self.inner.seek(pos)?;
        if new_pos > self.max_bytes {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "media seek exceeds 50 MB limit",
            ));
        }
        self.written = new_pos;
        Ok(new_pos)
    }
}

impl<W: DownloadWriter> DownloadWriter for LimitedWriter<W> {
    fn truncate(&mut self, len: u64) -> io::Result<()> {
        if len > self.max_bytes {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "media truncate exceeds 50 MB limit",
            ));
        }
        self.inner.truncate(len)?;
        self.written = self.written.min(len);
        Ok(())
    }
}

/// Lightweight message extracted from a `HistorySync` chunk off the worker loop.
struct ParsedHistoryMessage {
    id: String,
    sender: String,
    sender_name: String,
    from_me: bool,
    timestamp: i64,
    history_order: i64,
    kind: &'static str,
    has_media: bool,
    has_link: bool,
    content: Content,
    content_json: String,
    preview: String,
    status: &'static str,
    quoted_json: Option<String>,
    edited: bool,
    forwarded: bool,
    fts_body: Option<String>,
    raw_bytes: Option<Vec<u8>>,
    thumbnail_bytes: Option<Vec<u8>>,
}

/// Lightweight conversation extracted from a `HistorySync` chunk off the worker loop.
struct ParsedHistoryChat {
    id: String,
    name: String,
    kind: &'static str,
    unread: u32,
    pinned: Option<bool>,
    pinned_at: Option<i64>,
    archived: Option<bool>,
    /// `None` = field absent in history (do not overwrite); `Some(None)` = explicitly unmuted; `Some(Some(ts))` = muted until `ts`.
    muted_until: Option<Option<i64>>,
    lid_jid: Option<String>,
    pn_jid: Option<String>,
    last_ts: i64,
    messages: Vec<ParsedHistoryMessage>,
}

/// Full parsed payload from a single `HistorySync` chunk including trailing remainder metadata.
struct ParsedHistoryChunk {
    chats: Vec<ParsedHistoryChat>,
    push_names: Vec<(String, String)>,
    lid_mappings: Vec<(String, String)>,
}

/// Internal results returned by spawned transport / blocking tasks to [`AccountWorker::run`].
pub(crate) enum WorkerInternal {
    SendResult {
        chat_id: String,
        message_id: String,
        error: Option<String>,
    },
    PairCodeResult {
        result: Result<String, String>,
    },
    HistoryParsed {
        sync_type: u32,
        progress: u8,
        chunk: Result<ParsedHistoryChunk, String>,
    },
    MediaDownloaded {
        chat_id: String,
        message_id: String,
        local_path: Option<String>,
        mime: String,
        error: Option<String>,
    },
    StatusMediaDownloaded {
        message_id: String,
        local_path: Option<String>,
        mime: String,
        error: Option<String>,
    },
    GroupsListed {
        result: Result<Vec<GroupOverview>, String>,
    },
    GroupMetadataFetched {
        chat_id: String,
        result: Result<GroupMetadata, String>,
    },
    ChannelsListed {
        generation: u64,
        result: Result<Vec<NewsletterMetadata>, String>,
    },
    ChannelMessagesLoaded {
        jid: String,
        requested: u32,
        result: Result<Vec<NewsletterMessage>, String>,
    },
    FirstNamesRecovered {
        complete: bool,
    },
    StarsRecovered {
        complete: bool,
    },
    AvatarFetched {
        lookup_id: u64,
        jid: String,
        full: bool,
        path: Option<String>,
        rate_limited: bool,
    },
    ThumbnailLoaded {
        chat_id: String,
        message_id: String,
        jpeg_bytes: Vec<u8>,
    },
    ReadSyncFinished {
        generation: u64,
        error: Option<String>,
    },
    FavoriteSyncFinished {
        revision: u64,
        error: Option<String>,
    },
    EditResult {
        chat_id: String,
        message_id: String,
        previous_content_json: String,
        previous_edited: bool,
        edit_id: Option<String>,
        error: Option<String>,
    },
    RetryPairing,
}

/// Returns `true` only for history sync types that should populate chat history (`[0, 2, 3]`).
#[inline]
pub fn loads_chat_history(sync_type: u32) -> bool {
    matches!(sync_type, 0 | 2 | 3)
}

/// Device properties override sent during WhatsApp companion pairing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DevicePropsOverride {
    /// Display name shown in the phone's "Linked Devices" screen: `"FerrousTV (<model>)"`.
    pub os_name: String,
    /// Platform identifier reported to WhatsApp Web/companion protocol.
    pub platform_type: &'static str,
    /// Requests full history only when paired fresh.
    pub require_full_sync: bool,
}

impl DevicePropsOverride {
    /// Builds a [`DevicePropsOverride`] from an Android hardware model string.
    pub fn from_android_model(model: &str) -> Self {
        let trimmed = model.trim();
        let display_model = if trimmed.is_empty() {
            "Android TV"
        } else {
            trimmed
        };
        Self {
            os_name: format!("FerrousTV ({display_model})"),
            platform_type: "DESKTOP",
            require_full_sync: false,
        }
    }
}

/// Current internal connection lifecycle state of the WhatsApp link.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LinkStatus {
    /// Idle / parked (e.g. before pairing or during TV standby).
    Disconnected,
    /// Actively opening a Noise/WebSocket session.
    Connecting,
    /// Authenticated session is live.
    Connected,
    /// Waiting for QR scan or phone-number pairing code confirmation.
    Pairing,
    /// Cleanly parked for HDMI-CEC standby / Doze.
    Standby,
    /// Explicitly logged out / revoked; do not auto-reconnect until re-paired.
    LoggedOut,
    /// Terminal or action-required failure (e.g. temporary ban or outdated client).
    Failed(String),
}

/// Inbound protocol event held while `events_hidden` is `true` or before `Archive` opens.
#[derive(Debug, Clone)]
pub struct BufferedEvent {
    /// Timestamp when the event arrived.
    pub received_at: Instant,
    /// Encoded `postcard` [`Event`] payload awaiting unlock flush.
    pub payload: Vec<u8>,
}

/// Per-account async worker owning all session state on the backend runtime.
pub struct AccountWorker {
    config: BackendConfig,
    /// Active validated account identifier.
    account_id: AccountId,
    /// Encrypted local SQLite archive (absent until Android Keystore DEK arrives).
    pub archive: Option<Archive>,
    /// Prepared `session.db` path for `whatsapp-rust` `SqliteStore::open(...)`.
    session_db_path: Option<PathBuf>,
    /// Zeroized copy of the 32-byte account DEK retained only while unlocked.
    db_key: Option<Zeroizing<[u8; 32]>>,
    /// Current WhatsApp transport status.
    pub link_status: LinkStatus,
    /// Last QR payload (if any) awaiting companion scan.
    current_qr: Option<String>,
    /// Last 8-character pairing code (if any) awaiting phone entry.
    current_pair_code: Option<String>,
    /// Phone number currently being paired (never logged at Info level).
    pairing_phone: Option<String>,
    /// Stored PBKDF2-HMAC-SHA256 hash for the optional app lock PIN.
    app_lock_hash: Option<String>,
    /// Exponential backoff limiter for PIN verification attempts.
    lock_limiter: LockLimiter,
    /// Optional persisted cooldown expiry (Unix seconds) restored across restarts.
    persisted_lock_until: Option<i64>,
    /// Whether demo mode is enabled for the UI host.
    demo_mode: bool,
    /// Monotonic counter ensuring unique local `client_msg_id` values.
    msg_seq: u64,
    /// Isolation flag preventing inbound events from surfacing while locked/uninitialized.
    pub events_hidden: bool,
    /// Watchdog detecting half-open TV Wi-Fi/Ethernet sockets and sleep gaps.
    pub link_watch: LinkWatch,
    /// Single-flight read/unread sync queue with exponential backoff.
    pub read_sync: ReadSync,
    /// Ordered favorite chat list sync queue with `overtaken` flag.
    pub favorite_sync: FavoriteSync,
    /// Chats with an in-flight older-history fetch request.
    pub pending_older: BTreeSet<String>,
    /// Bounded ring buffer of events held while `events_hidden` or archive is missing.
    pub early_events: VecDeque<BufferedEvent>,
    /// Outgoing event channel to the JNI bridge.
    event_tx: mpsc::Sender<Event>,
    /// Waker callback invoked after pushing events.
    waker: Arc<dyn Waker>,
    /// Lock-free upload cancellation flag shared with JNI.
    cancel_upload: UploadGate,
    /// Prepared device props override for pairing.
    device_props: DevicePropsOverride,
    /// Active `whatsapp-rust` bot handle while the transport is running.
    bot_handle: Option<BotHandle>,
    /// Active `whatsapp-rust` client handle while the transport is running.
    wa_client: Option<Arc<Client>>,
    /// Sender passed into [`WaEventBridge`] for inbound `whatsapp-rust` events.
    wa_event_tx: mpsc::UnboundedSender<Arc<wa_events::Event>>,
    /// Receiver drained by [`AccountWorker::run`].
    wa_event_rx: mpsc::UnboundedReceiver<Arc<wa_events::Event>>,
    /// Sender used by spawned async tasks to report results back to [`AccountWorker::run`].
    internal_tx: mpsc::UnboundedSender<WorkerInternal>,
    /// Receiver drained by [`AccountWorker::run`].
    internal_rx: mpsc::UnboundedReceiver<WorkerInternal>,
    /// Whether the underlying `whatsapp-rust` `Bot` socket is currently considered alive.
    socket_alive: bool,
    /// In-memory cache mapping `@lid` JIDs to resolved `+<phone_number>` display strings.
    lid_pn_cache: HashMap<String, String>,
    /// Consecutive automatic pairing retry attempts (capped at [`MAX_PAIRING_RETRIES`]).
    pairing_retry_attempts: u32,
    /// Single-flight guard for spawned `reconnect_immediately()` calls.
    reconnect_in_flight: Arc<AtomicBool>,
    /// Single-flight guard preventing overlapping `pair_with_code()` requests.
    pairing_code_in_flight: bool,
    /// Per-message cancellation set for active media downloads.
    cancelled_downloads: Arc<Mutex<BTreeSet<String>>>,
    /// Cumulative conversation count processed across `HistorySync` chunks.
    history_chats_done: u32,
    /// Semaphore serializing `HistorySync` decompression/parsing to keep peak RSS flat on low-RAM TVs.
    history_parse_sem: Arc<Semaphore>,
    /// Last observed `client.stats().frames_received` counter for `LinkWatch` silence checks.
    last_frames_received: Option<u64>,
    /// Whether the one-time on-demand status-history pull has been requested this process.
    status_history_requested: bool,
    /// Participating group listing & paced metadata refresh coordinator.
    group_sync: groups::GroupSyncState,
    /// Subscribed newsletter channel state & generation counter.
    channel_state: channels::ChannelState,
    /// Stale-while-revalidate avatar fetcher & bounded LRU disk cache.
    avatar_manager: avatars::AvatarManager,
    /// One-time `CriticalUnblockLow` snapshot recovery for saved contact names.
    contact_names: contact_names::ContactNameRecovery,
    /// One-time `RegularHigh` snapshot recovery for stars & favorites.
    star_recovery: star_recovery::StarRecovery,
    /// Early read/play receipts & reactions arriving before their message.
    early_receipts: early_events::EarlyEvents,
    /// Live media download `AbortHandle`s keyed by `message_id`.
    active_downloads: HashMap<String, tokio::task::AbortHandle>,
    /// Own linked profile display name.
    own_name: Option<String>,
    /// Own linked phone number (formatted international).
    own_phone: Option<String>,
    /// Own linked `@s.whatsapp.net` JID string.
    own_pn: Option<String>,
    /// Own linked `@lid` JID string.
    own_lid: Option<String>,
    /// Own cached avatar path.
    own_avatar_path: Option<String>,
    /// Persisted UI settings mirrored in memory.
    notification_hide_preview: bool,
    language_code: String,
    background_sync_enabled: bool,
    quick_replies: Vec<String>,
    theme_mode: ThemeMode,
}

impl AccountWorker {
    /// Creates a new [`AccountWorker`] waiting for Keystore DEK unlock and commands.
    pub fn new(
        config: BackendConfig,
        event_tx: mpsc::Sender<Event>,
        waker: Arc<dyn Waker>,
        cancel_upload: UploadGate,
    ) -> Self {
        let device_props = DevicePropsOverride::from_android_model(&config.device_model);
        let (wa_event_tx, wa_event_rx) = mpsc::unbounded_channel();
        let (internal_tx, internal_rx) = mpsc::unbounded_channel();
        Self {
            config,
            account_id: AccountId::first(),
            archive: None,
            session_db_path: None,
            db_key: None,
            link_status: LinkStatus::Disconnected,
            current_qr: None,
            current_pair_code: None,
            pairing_phone: None,
            app_lock_hash: None,
            lock_limiter: LockLimiter::new(),
            persisted_lock_until: None,
            demo_mode: false,
            msg_seq: 0,
            events_hidden: true,
            link_watch: LinkWatch::new(Instant::now()),
            read_sync: ReadSync::new(),
            favorite_sync: FavoriteSync::new(),
            pending_older: BTreeSet::new(),
            early_events: VecDeque::with_capacity(64),
            event_tx,
            waker,
            cancel_upload,
            device_props,
            bot_handle: None,
            wa_client: None,
            wa_event_tx,
            wa_event_rx,
            internal_tx,
            internal_rx,
            socket_alive: false,
            lid_pn_cache: HashMap::new(),
            pairing_retry_attempts: 0,
            reconnect_in_flight: Arc::new(AtomicBool::new(false)),
            pairing_code_in_flight: false,
            cancelled_downloads: Arc::new(Mutex::new(BTreeSet::new())),
            history_chats_done: 0,
            history_parse_sem: Arc::new(Semaphore::new(1)),
            last_frames_received: None,
            status_history_requested: false,
            group_sync: groups::GroupSyncState::new(),
            channel_state: channels::ChannelState::new(),
            avatar_manager: avatars::AvatarManager::new(),
            contact_names: contact_names::ContactNameRecovery::new(),
            star_recovery: star_recovery::StarRecovery::new(),
            early_receipts: early_events::EarlyEvents::new(),
            active_downloads: HashMap::new(),
            own_name: None,
            own_phone: None,
            own_pn: None,
            own_lid: None,
            own_avatar_path: None,
            notification_hide_preview: true,
            language_code: "en".to_owned(),
            background_sync_enabled: false,
            quick_replies: DEFAULT_QUICK_REPLIES.iter().map(|s| (*s).to_owned()).collect(),
            theme_mode: ThemeMode::Dark,
        }
    }

    /// Runs the main worker event loop until `shutdown_rx` fires or `cmd_rx` closes.
    pub async fn run(
        &mut self,
        mut cmd_rx: mpsc::Receiver<Command>,
        mut shutdown_rx: oneshot::Receiver<()>,
    ) {
        let mut watch_tick = tokio::time::interval(link_watch::CHECK_INTERVAL);
        watch_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

        loop {
            tokio::select! {
                _ = &mut shutdown_rx => {
                    log::info!("account worker received shutdown signal; parking cleanly");
                    self.handle_enter_standby().await;
                    break;
                }
                maybe_cmd = cmd_rx.recv() => {
                    let Some(cmd) = maybe_cmd else {
                        log::info!("command channel closed; exiting account worker");
                        break;
                    };
                    self.handle_command(cmd).await;
                }
                maybe_wa = self.wa_event_rx.recv() => {
                    if let Some(event) = maybe_wa {
                        self.handle_wa_event(event).await;
                    }
                }
                maybe_internal = self.internal_rx.recv() => {
                    if let Some(internal) = maybe_internal {
                        self.handle_internal(internal).await;
                    }
                }
                _ = watch_tick.tick() => {
                    self.on_link_watch_tick(Instant::now()).await;
                }
            }
        }
    }

    /// Pushes an event to the outgoing queue and wakes the Kotlin/JNI bridge.
    pub fn emit(&self, event: Event) {
        match self.event_tx.try_send(event) {
            Ok(()) => self.waker.wake(),
            Err(mpsc::error::TrySendError::Full(_)) => {
                log::warn!("event channel full; dropping event to preserve UI responsiveness");
            }
            Err(mpsc::error::TrySendError::Closed(_)) => {
                log::debug!("event channel closed");
            }
        }
    }

    /// Emits `event` immediately if unlocked, or buffers it in `early_events` while hidden.
    pub fn emit_or_buffer(&mut self, event: Event, now: Instant) {
        if self.events_hidden {
            if let Ok(encoded) = postcard::to_allocvec(&event) {
                self.buffer_early_event(encoded, now);
            }
        } else {
            self.emit(event);
        }
    }

    /// Buffers an inbound protocol event while `events_hidden` is `true` or archive is closed.
    pub fn buffer_early_event(&mut self, payload: Vec<u8>, now: Instant) {
        self.evict_expired_early_events(now);
        while self.early_events.len() >= MAX_WAITING {
            self.early_events.pop_front();
        }
        self.early_events.push_back(BufferedEvent {
            received_at: now,
            payload,
        });
    }

    /// Removes any buffered early events older than [`EARLY_EVENT_TTL`].
    pub fn evict_expired_early_events(&mut self, now: Instant) {
        while let Some(front) = self.early_events.front() {
            if now.saturating_duration_since(front.received_at) > EARLY_EVENT_TTL {
                self.early_events.pop_front();
            } else {
                break;
            }
        }
    }

    /// Evicts expired buffered events and emits every remaining valid [`Event`] in FIFO order.
    fn flush_early_events(&mut self, now: Instant) -> usize {
        self.evict_expired_early_events(now);
        let mut flushed = 0usize;
        while let Some(buffered) = self.early_events.pop_front() {
            match postcard::from_bytes::<Event>(&buffered.payload) {
                Ok(event) => {
                    self.emit(event);
                    flushed += 1;
                }
                Err(err) => {
                    log::debug!("skipping non-event buffered payload during unlock flush: {err}");
                }
            }
        }
        flushed
    }

    /// Maps the internal [`LinkStatus`] to the wire [`ModelLinkStatus`].
    fn model_link_status(&self) -> ModelLinkStatus {
        match self.link_status {
            LinkStatus::Disconnected => ModelLinkStatus::Disconnected {
                reason: "disconnected".to_owned(),
            },
            LinkStatus::Standby => ModelLinkStatus::Disconnected {
                reason: "standby".to_owned(),
            },
            LinkStatus::Connecting => ModelLinkStatus::Connecting,
            LinkStatus::Connected => ModelLinkStatus::Connected,
            LinkStatus::Pairing => ModelLinkStatus::Unlinked {
                qr: self.current_qr.clone(),
                pair_code: self.current_pair_code.clone(),
                pairing_phone: self.pairing_phone.clone(),
            },
            LinkStatus::LoggedOut => ModelLinkStatus::LoggedOut,
            LinkStatus::Failed(ref reason) => ModelLinkStatus::Failed(reason.clone()),
        }
    }

    /// Periodic link watchdog evaluation.
    async fn on_link_watch_tick(&mut self, now: Instant) {
        self.evict_expired_early_events(now);
        self.early_receipts.prune(now);
        self.drain_outbox_due().await;
        self.pump_read_and_favorite_sync(now);
        if self.link_status == LinkStatus::Connected && !self.demo_mode {
            let client = self.wa_client.clone();
            self.group_sync.pump(client.clone(), now, &self.internal_tx);
            let self_jids = self.own_jids();
            self.avatar_manager
                .pump(client, &self_jids, now, &self.internal_tx);
        }

        if self.link_status != LinkStatus::Connected {
            return;
        }

        let (connected, frames) = if let Some(client) = self.wa_client.as_ref() {
            (client.is_socket_connected(), Some(client.stats().frames_received))
        } else {
            (self.socket_alive, None)
        };
        if let Some(current_frames) = frames {
            if self.last_frames_received != Some(current_frames) {
                self.last_frames_received = Some(current_frames);
                self.link_watch.note_activity(now);
            }
        }
        // Do NOT re-arm the silence timer merely because the socket reports connected:
        // a half-open link stays "connected" while no frames arrive. Activity is only
        // recorded when `frames_received` advances (above) or a real event arrives.
        if connected {
            self.socket_alive = true;
        } else if self.wa_client.is_some() {
            self.socket_alive = false;
        }

        let verdict = self.link_watch.check(now, connected);
        match verdict {
            Verdict::Ok => {}
            Verdict::SocketLost | Verdict::Slept | Verdict::Silent => {
                log::warn!("link watchdog verdict={verdict:?}; triggering fast reconnect");
                self.handle_force_reconnect().await;
            }
        }
    }

    /// Drains due entries from the durable `outbound_outbox` and re-dispatches them.
    ///
    /// Called from the periodic tick. Entries are only retried when connected and not in
    /// demo mode; each attempt either removes the row (success) or bumps its backoff
    /// (failure) through the existing `SendResult` path.
    async fn drain_outbox_due(&mut self) {
        if self.demo_mode || self.link_status != LinkStatus::Connected {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let now_unix = now_unix_secs();
        let due = match self.archive.as_ref() {
            Some(archive) => match outbox::claim_due(archive.conn(), now_unix, 30, 16) {
                Ok(entries) => entries,
                Err(err) => {
                    log::warn!("outbox claim_due failed: {err}");
                    return;
                }
            },
            None => return,
        };
        for entry in due {
            let payload: serde_json::Value = match serde_json::from_str(&entry.payload_json) {
                Ok(v) => v,
                Err(err) => {
                    log::warn!("outbox entry {} has invalid payload: {err}", entry.id);
                    if let Some(archive) = self.archive.as_ref() {
                        let _ = outbox::mark_attempt_failed(
                            archive.conn(),
                            &entry.id,
                            now_unix,
                            "invalid payload",
                        );
                    }
                    continue;
                }
            };
            let text = payload
                .get("text")
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_owned();
            let quoted_id = payload
                .get("quoted_id")
                .and_then(|v| v.as_str())
                .map(str::to_owned);
            let mentions: Vec<String> = payload
                .get("mentions")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|v| v.as_str().map(str::to_owned))
                        .collect()
                })
                .unwrap_or_default();
            if text.is_empty() {
                if let Some(archive) = self.archive.as_ref() {
                    let _ = outbox::mark_attempt_failed(
                        archive.conn(),
                        &entry.id,
                        now_unix,
                        "empty payload",
                    );
                }
                continue;
            }
            let Some(jid) = parse_jid(&entry.chat) else {
                log::warn!("outbox entry {} has invalid chat id; deleting", entry.id);
                if let Some(archive) = self.archive.as_ref() {
                    let _ = outbox::delete_entry(archive.conn(), &entry.chat, &entry.id);
                }
                continue;
            };
            let msg = build_outgoing_text_message(&text, quoted_id.as_deref(), &mentions);
            let internal_tx = self.internal_tx.clone();
            let chat_clone = entry.chat.clone();
            let id_clone = entry.id.clone();
            let client_clone = client.clone();
            tokio::spawn(async move {
                let result: Result<(), String> = async {
                    let wa_msg_id = MessageId::new(&id_clone).map_err(|err| err.to_string())?;
                    let options = SendOptions::default().with_message_id(wa_msg_id);
                    client_clone
                        .send(SendRequest::new(&jid, msg).with_options(options))
                        .await
                        .map_err(|err| err.to_string())?;
                    Ok(())
                }
                .await;
                let _ = internal_tx.send(WorkerInternal::SendResult {
                    chat_id: chat_clone,
                    message_id: id_clone,
                    error: result.err(),
                });
            });
        }
    }

    /// Starts the live `whatsapp-rust` [`Bot`] over `self.session_db_path` with
    /// [`PresencePolicy::Manual`] enforced via [`host_owned_presence`].
    pub async fn start_bot(&mut self) {
        if self.demo_mode {
            log::debug!("skipping start_bot while demo mode is active");
            return;
        }
        let Some(session_path) = self.session_db_path.clone() else {
            log::debug!("start_bot skipped: session_db_path is not prepared yet");
            return;
        };

        self.stop_bot().await;

        let path_str = session_path.to_string_lossy().into_owned();
        let store = match SqliteStore::open(&path_str).await {
            Ok(store) => store,
            Err(err) => {
                let reason = format!("could not open WhatsApp device store: {err}");
                log::error!("{reason}");
                self.emit(Event::ErrorToast {
                    message: reason.clone(),
                });
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Failed(reason),
                });
                return;
            }
        };

        let wa_tx = self.wa_event_tx.clone();
        let builder = host_owned_presence(Bot::builder().with_backend(store))
            .with_watched_ab_props([
                abprops::web::AURA_PINNED_CHATS_BENEFIT_ACTIVE,
                abprops::web::ENABLE_WEB_CALLING,
                abprops::web::ENABLE_WEB_GROUP_CALLING,
            ])
            .with_transport_factory(HappyEyeballsTransportFactory::new())
            .with_device_props(
                WaDevicePropsOverride::new()
                    .with_os(self.device_props.os_name.clone())
                    .with_version(app_version())
                    .with_platform_type(wa::device_props::PlatformType::DESKTOP),
            )
            .with_event_handler(WaEventBridge { tx: wa_tx });

        match builder.build().await {
            Ok(bot) => {
                let handle = bot.spawn();
                self.wa_client = Some(handle.client());
                self.bot_handle = Some(handle);
                self.socket_alive = false;
                self.link_status = LinkStatus::Connecting;
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Connecting,
                });
            }
            Err(err) => {
                let reason = format!("could not start WhatsApp transport: {err}");
                log::error!("{reason}");
                self.emit(Event::ErrorToast {
                    message: reason.clone(),
                });
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Failed(reason),
                });
            }
        }
    }

    /// Cleanly shuts down any running `whatsapp-rust` [`BotHandle`] and clears `wa_client`.
    async fn stop_bot(&mut self) {
        self.socket_alive = false;
        self.wa_client = None;
        if let Some(handle) = self.bot_handle.take() {
            if tokio::time::timeout(Duration::from_secs(5), handle.shutdown())
                .await
                .is_err()
            {
                log::warn!("whatsapp-rust bot handle did not shut down within 5s");
            }
        }
    }

    /// Restarts the `whatsapp-rust` [`Bot`] cleanly over the same `SqliteStore`.
    async fn relink_bot(&mut self) {
        self.stop_bot().await;
        if !self.demo_mode && !self.events_hidden && self.session_db_path.is_some() {
            self.start_bot().await;
        }
    }

    /// Dispatches a decoded control-plane [`Command`] from JNI.
    pub async fn handle_command(&mut self, cmd: Command) {
        match cmd {
            Command::UnlockAccount { account_id, db_key } => {
                self.handle_unlock_account(account_id, db_key).await;
            }
            Command::RemoveAccount { account_id } => {
                self.handle_remove_account(account_id).await;
            }
            Command::StartQrPairing => self.handle_start_qr_pairing().await,
            Command::PairWithPhone { phone_number } => {
                self.handle_pair_with_phone(phone_number).await;
            }
            Command::SendText {
                chat_id,
                text,
                quoted_id,
                mentions,
            } => {
                self.msg_seq = self.msg_seq.wrapping_add(1);
                let client_msg_id = format!("ftv-{}-{}", now_unix_millis(), self.msg_seq);
                self.handle_send_text_full(chat_id, client_msg_id, text, quoted_id, mentions)
                    .await;
            }
            Command::React {
                chat_id,
                message_id,
                emoji,
            } => {
                self.handle_react(chat_id, message_id, emoji).await;
            }
            Command::EditText {
                chat_id,
                message_id,
                new_text,
            } => {
                self.handle_edit_text(chat_id, message_id, new_text).await;
            }
            Command::Revoke {
                chat_id,
                message_id,
            } => {
                self.handle_revoke(chat_id, message_id).await;
            }
            Command::DeleteLocal {
                chat_id,
                message_id,
            } => {
                self.handle_delete_local(chat_id, message_id).await;
            }
            Command::DownloadMedia {
                chat_id,
                message_id,
                manual,
            } => {
                self.handle_download_media(chat_id, message_id, manual)
                    .await;
            }
            Command::CancelMedia { message_id } => {
                self.handle_cancel_media(message_id).await;
            }
            Command::LoadChats {
                archived,
                favorites_only,
                offset,
                limit,
            } => {
                self.handle_load_chats(archived, favorites_only, offset, limit)
                    .await;
            }
            Command::LoadMessages {
                chat_id,
                before_timestamp,
                before_id,
                limit,
            } => {
                self.handle_load_messages(chat_id, before_timestamp, before_id, limit)
                    .await;
            }
            Command::LoadChannels => {
                self.handle_load_channels().await;
            }
            Command::LoadChannelMessages {
                jid,
                count,
                before_server_id,
            } => {
                self.handle_load_channel_messages(jid, count, before_server_id)
                    .await;
            }
            Command::ChannelMute { jid, muted } => {
                self.handle_channel_mute(jid, muted).await;
            }
            Command::ChannelLeave { jid } => {
                self.handle_channel_leave(jid).await;
            }
            Command::LoadStatuses => {
                self.handle_load_statuses().await;
            }
            Command::MarkStatusViewed {
                sender,
                message_ids,
            } => {
                self.handle_mark_status_viewed(sender, message_ids).await;
            }
            Command::DownloadStatusMedia { message_id } => {
                self.handle_download_status_media(message_id).await;
            }
            Command::LoadStarred { limit } => {
                self.handle_load_starred(limit).await;
            }
            Command::LoadCallHistory { missed_only, limit } => {
                self.handle_load_call_history(missed_only, limit).await;
            }
            Command::FetchThumbnail {
                chat_id,
                message_id,
            } => {
                self.handle_fetch_thumbnail(chat_id, message_id).await;
            }
            Command::FetchAvatar { jid, full } => {
                self.handle_fetch_avatar(jid, full).await;
            }
            Command::SetMessageStarred {
                chat_id,
                message_id,
                starred,
            } => {
                self.handle_set_message_starred(chat_id, message_id, starred)
                    .await;
            }
            Command::SetMessagePinned {
                chat_id,
                message_id,
                pinned,
                duration_secs,
            } => {
                self.handle_set_message_pinned(chat_id, message_id, pinned, duration_secs)
                    .await;
            }
            Command::DeleteForMe {
                chat_id,
                message_id,
            } => {
                self.handle_delete_for_me(chat_id, message_id).await;
            }
            Command::ForwardMessage {
                src_chat,
                message_id,
                dest_chat,
            } => {
                self.handle_forward_message(src_chat, message_id, dest_chat)
                    .await;
            }
            Command::SendComposing { chat_id, composing } => {
                self.handle_send_composing(chat_id, composing).await;
            }
            Command::FetchOlder {
                chat_id,
                anchor_id,
                count,
            } => {
                self.handle_fetch_older(chat_id, anchor_id, count).await;
            }
            Command::SearchFts {
                query,
                chat_id,
                limit,
            } => {
                self.handle_search_fts_scoped(query, chat_id, limit).await;
            }
            Command::MarkRead { chat_id, up_to_id } => {
                self.handle_mark_read(chat_id, up_to_id).await;
            }
            Command::MarkUnread { chat_id } => {
                self.handle_mark_unread(chat_id).await;
            }
            Command::SetArchived { chat_id, archived } => {
                self.handle_set_chat_flag(chat_id, "archived", archived as i64)
                    .await;
            }
            Command::SetPinned { chat_id, pinned } => {
                self.handle_set_pinned(chat_id, pinned).await;
            }
            Command::SetFavorite { chat_id, favorite } => {
                self.handle_set_chat_flag(chat_id, "favorite", favorite as i64)
                    .await;
            }
            Command::SetMuted {
                chat_id,
                muted_until,
            } => {
                self.handle_set_muted(chat_id, muted_until).await;
            }
            Command::SetLocked { chat_id, locked } => {
                self.handle_set_chat_flag(chat_id, "locked", locked as i64)
                    .await;
            }
            Command::SaveDraft { chat_id, draft } => {
                self.handle_save_draft(chat_id, draft).await;
            }
            Command::UnlockAppPin { pin } => self.handle_unlock_app_pin(pin).await,
            Command::SetAppPin {
                current_pin,
                new_pin,
            } => {
                self.handle_set_app_pin_with_current(current_pin, new_pin)
                    .await;
            }
            Command::SetDemoMode { enabled } => self.handle_set_demo_mode(enabled).await,
            Command::EnterStandby => self.handle_enter_standby().await,
            Command::ForceReconnect => self.handle_force_reconnect().await,
            Command::NetworkChanged { online, .. } => self.handle_network_changed(online).await,
            Command::TrimMemory { .. } => self.handle_trim_memory().await,
            Command::UpdateSettings { settings } => {
                self.handle_update_settings(settings).await;
            }
            Command::Shutdown => {
                log::info!("handling Shutdown command: stopping bot and checkpointing WAL");
                self.handle_enter_standby().await;
            }
            other => {
                log::warn!(
                    "unimplemented command opcode={} in AccountWorker",
                    other.opcode()
                );
                self.emit(Event::ErrorToast {
                    message: format!(
                        "This action is not available yet (command {})",
                        other.opcode()
                    ),
                });
            }
        }
    }

    /// Validates the 32-byte Keystore DEK, opens `<data_dir>/accounts/<id>/archive.db`,
    /// prepares the `session.db` path for `whatsapp-rust`, and emits initial status.
    pub async fn handle_unlock_account(&mut self, account_id: AccountId, db_key: Vec<u8>) {
        let raw_key = Zeroizing::new(db_key);
        if raw_key.len() != 32 {
            let reason = format!(
                "invalid database key length: expected 32 bytes, got {}",
                raw_key.len()
            );
            self.emit(Event::ErrorToast {
                message: reason.clone(),
            });
            self.emit(Event::LinkStatus {
                status: ModelLinkStatus::Failed(reason),
            });
            return;
        }
        if self.config.data_dir.trim().is_empty() {
            let reason = "data_dir is not configured".to_owned();
            self.emit(Event::ErrorToast {
                message: reason.clone(),
            });
            self.emit(Event::LinkStatus {
                status: ModelLinkStatus::Failed(reason),
            });
            return;
        }

        let mut key = Zeroizing::new([0u8; 32]);
        key.copy_from_slice(&raw_key);

        let account_dir = PathBuf::from(&self.config.data_dir)
            .join("accounts")
            .join(account_id.as_str());
        if let Err(err) = std::fs::create_dir_all(&account_dir) {
            let reason = format!("failed to create account directory: {err}");
            self.emit(Event::ErrorToast {
                message: reason.clone(),
            });
            self.emit(Event::LinkStatus {
                status: ModelLinkStatus::Failed(reason),
            });
            return;
        }

        let archive_path = account_dir.join("archive.db");
        let archive = match Archive::open(&archive_path, &key, self.config.low_ram) {
            Ok(a) => a,
            Err(err) => {
                let reason = format!("failed to open encrypted archive: {err}");
                self.emit(Event::ErrorToast {
                    message: reason.clone(),
                });
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Failed(reason),
                });
                return;
            }
        };

        let session_cfg = SessionDbConfig::in_dir(&account_dir, *key);
        if let Err(err) = prepare_session_db(&session_cfg) {
            log::warn!("failed to prepare session.db directory: {err}");
        }

        let stored_pin_hash = archive
            .get_meta(META_APP_LOCK_HASH)
            .ok()
            .flatten()
            .filter(|s| !s.is_empty());

        let persisted_failures = archive
            .get_meta(META_LOCK_FAILURES)
            .ok()
            .flatten()
            .and_then(|s| s.parse::<u32>().ok())
            .unwrap_or(0);
        let persisted_until = archive
            .get_meta(META_LOCK_UNTIL)
            .ok()
            .flatten()
            .and_then(|s| s.parse::<i64>().ok())
            .filter(|ts| *ts > 0);

        self.lock_limiter = LockLimiter::new();
        let now = Instant::now();
        for _ in 0..persisted_failures.min(32) {
            self.lock_limiter.record_failure(now);
        }
        self.persisted_lock_until = persisted_until;

        if let Some(saved_group_calls) = archive
            .get_meta(META_EXPERIMENTAL_GROUP_CALLS)
            .ok()
            .flatten()
            .and_then(|s| s.parse::<bool>().ok())
        {
            self.config.experimental_group_calls = saved_group_calls;
        }
        if let Some(v) = archive
            .get_meta(META_BACKGROUND_SYNC)
            .ok()
            .flatten()
            .and_then(|s| s.parse::<bool>().ok())
        {
            self.background_sync_enabled = v;
        }
        if let Some(v) = archive
            .get_meta(META_HIDE_PREVIEW)
            .ok()
            .flatten()
            .and_then(|s| s.parse::<bool>().ok())
        {
            self.notification_hide_preview = v;
        }
        if let Some(lang) = archive
            .get_meta(META_LANGUAGE_CODE)
            .ok()
            .flatten()
            .filter(|s| !s.trim().is_empty())
        {
            self.language_code = lang;
        }
        if let Some(qr_json) = archive.get_meta(META_QUICK_REPLIES).ok().flatten() {
            if let Ok(list) = serde_json::from_str::<Vec<String>>(&qr_json) {
                if !list.is_empty() {
                    self.quick_replies = list;
                }
            }
        }
        if let Some(theme) = archive.get_meta(META_THEME_MODE).ok().flatten() {
            self.theme_mode = if theme.eq_ignore_ascii_case("light") {
                ThemeMode::Light
            } else {
                ThemeMode::Dark
            };
        }

        self.own_pn = archive.get_meta("me_pn").ok().flatten();
        self.own_lid = archive.get_meta("me_lid").ok().flatten();
        self.own_name = archive.get_meta("me_name").ok().flatten();
        if let Some(ref pn) = self.own_pn {
            self.own_phone = statuses::format_e164_display(pn);
        }
        self.contact_names.load_from_archive(&archive);
        self.star_recovery.load_from_archive(&archive);
        self.avatar_manager.set_cache_dir(account_dir.join("avatars"));
        self.group_sync.enqueue_unknown_from_archive(&archive, now);

        self.stop_bot().await;
        self.lid_pn_cache.clear();
        self.group_sync.clear();
        self.channel_state.clear();
        self.avatar_manager.clear();
        self.early_receipts.clear();
        for (_, handle) in self.active_downloads.drain() {
            handle.abort();
        }
        self.current_qr = None;
        self.current_pair_code = None;
        self.pairing_phone = None;
        self.pending_older.clear();
        self.read_sync = ReadSync::new();
        self.favorite_sync = FavoriteSync::new();
        if let Ok(mut cancelled) = self.cancelled_downloads.lock() {
            cancelled.clear();
        }
        self.pairing_retry_attempts = 0;
        self.pairing_code_in_flight = false;
        self.history_chats_done = 0;

        let session_path = account_dir.join(SESSION_DB_FILENAME);
        let has_existing_session = session_path.exists();
        self.account_id = account_id;
        self.session_db_path = Some(session_path);
        self.db_key = Some(key);
        self.archive = Some(archive);
        self.last_frames_received = None;
        self.link_status = if has_existing_session {
            LinkStatus::Disconnected
        } else {
            LinkStatus::Pairing
        };

        if let Some(hash) = stored_pin_hash {
            self.app_lock_hash = Some(hash);
            self.events_hidden = true;
            let retry_after_secs = self.remaining_lock_backoff_secs(now);
            self.emit(Event::AppLockState {
                enabled: true,
                locked: true,
                retry_after_secs,
            });
            self.emit(Event::LinkStatus {
                status: self.model_link_status(),
            });
        } else {
            self.app_lock_hash = None;
            self.events_hidden = false;
            let flushed = self.flush_early_events(now);
            log::info!("account unlocked without app PIN; flushed {flushed} buffered early events");
            self.emit(Event::AppLockState {
                enabled: false,
                locked: false,
                retry_after_secs: 0,
            });
            if !self.demo_mode {
                self.start_bot().await;
            } else {
                self.emit(Event::LinkStatus {
                    status: self.model_link_status(),
                });
            }
        }
    }

    /// Logs out (if active), stops the transport, and emits [`ModelLinkStatus::LoggedOut`].
    pub async fn handle_remove_account(&mut self, account_id: AccountId) {
        if account_id != self.account_id {
            log::debug!(
                "ignoring RemoveAccount for non-active account {}",
                account_id.as_str()
            );
            return;
        }
        if let Some(client) = self.wa_client.clone() {
            if tokio::time::timeout(Duration::from_secs(15), client.logout())
                .await
                .is_err()
            {
                log::warn!("logout timed out while removing account");
            }
        }
        self.stop_bot().await;
        self.clear_session_db_files();
        self.clear_media_cache_dir();
        if let Some(archive) = self.archive.as_ref() {
            if let Err(err) = archive.clear_content() {
                log::warn!("failed to clear archive on account removal: {err}");
            }
        }
        self.current_qr = None;
        self.current_pair_code = None;
        self.pairing_phone = None;
        self.pairing_retry_attempts = 0;
        self.pairing_code_in_flight = false;
        self.history_chats_done = 0;
        self.link_status = LinkStatus::LoggedOut;
        self.emit(Event::LinkStatus {
            status: ModelLinkStatus::LoggedOut,
        });
    }

    /// Removes the revoked/logged-out `whatsapp-rust` session store files (`session.db`, `-wal`, `-shm`, `-journal`)
    /// so the next pairing starts a fresh Noise `XX` handshake instead of looping on 401.
    fn clear_session_db_files(&mut self) {
        self.lid_pn_cache.clear();
        if let Some(session_path) = self.session_db_path.as_ref() {
            let base = session_path.to_string_lossy();
            for candidate in [
                base.to_string(),
                format!("{base}-wal"),
                format!("{base}-shm"),
                format!("{base}-journal"),
            ] {
                if let Err(err) = std::fs::remove_file(&candidate) {
                    if err.kind() != std::io::ErrorKind::NotFound {
                        log::warn!("failed to remove stale session file: {err}");
                    }
                }
            }
        }
    }

    /// Cleanly parks the WhatsApp socket and runs a passive SQLite WAL checkpoint.
    pub async fn handle_enter_standby(&mut self) {
        log::info!("entering standby: parking socket and checkpointing WAL");
        self.stop_bot().await;
        self.link_status = LinkStatus::Standby;

        if let Some(archive) = self.archive.as_ref() {
            let _ = checkpoint_passive(archive.conn());
        }

        self.emit(Event::LinkStatus {
            status: ModelLinkStatus::Disconnected {
                reason: "standby".to_owned(),
            },
        });
    }

    /// Forces teardown of a stale/half-open socket and reconnects immediately.
    pub async fn handle_force_reconnect(&mut self) {
        if matches!(
            self.link_status,
            LinkStatus::Standby | LinkStatus::Pairing | LinkStatus::LoggedOut
        ) {
            log::debug!(
                "skipping force_reconnect in state {:?}",
                self.link_status
            );
            return;
        }
        log::info!("forcing reconnect for device '{}'", self.device_props.os_name);
        self.socket_alive = false;
        self.link_status = LinkStatus::Connecting;
        self.link_watch.reset(Instant::now());
        self.read_sync.reset_backoff();
        self.favorite_sync.reset_backoff();

        if let Some(client) = self.wa_client.clone() {
            self.emit(Event::LinkStatus {
                status: ModelLinkStatus::Connecting,
            });
            if self
                .reconnect_in_flight
                .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
                .is_ok()
            {
                let reset_guard = AtomicBoolReset(Arc::clone(&self.reconnect_in_flight));
                tokio::spawn(async move {
                    let _guard = reset_guard;
                    client.reconnect_immediately().await;
                });
            } else {
                log::debug!("reconnect_immediately already in flight; skipping duplicate");
            }
        } else if !self.demo_mode && !self.events_hidden && self.session_db_path.is_some() {
            self.start_bot().await;
        } else {
            self.emit(Event::LinkStatus {
                status: ModelLinkStatus::Connecting,
            });
        }
    }

    /// Reacts to Android `ConnectivityManager.NetworkCallback` availability changes.
    pub async fn handle_network_changed(&mut self, available: bool) {
        log::info!("network changed: available={available}");
        if available {
            if self.link_status == LinkStatus::Connected && self.socket_alive {
                log::debug!("skipping reconnect on network available: already connected");
                return;
            }
            if matches!(
                self.link_status,
                LinkStatus::Standby | LinkStatus::Pairing | LinkStatus::LoggedOut | LinkStatus::Failed(_)
            ) {
                log::debug!(
                    "skipping reconnect on network available in state {:?}",
                    self.link_status
                );
                return;
            }
            self.handle_force_reconnect().await;
        } else {
            self.socket_alive = false;
            if self.link_status == LinkStatus::Connected {
                self.link_status = LinkStatus::Disconnected;
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Disconnected {
                        reason: "network offline".to_owned(),
                    },
                });
            }
        }
    }

    /// Responds to Android `onTrimMemory`: shrinks SQLite caches and checkpoints WAL.
    pub async fn handle_trim_memory(&mut self) {
        log::info!("trimming memory: shrink_memory + WAL passive checkpoint");
        if let Some(archive) = self.archive.as_ref() {
            let _ = archive.shrink_and_checkpoint();
        }
    }

    /// Starts or cleanly relinks the `whatsapp-rust` session for QR pairing.
    pub async fn handle_start_qr_pairing(&mut self) {
        if self.link_status == LinkStatus::Pairing && self.bot_handle.is_some() {
            log::debug!("QR pairing already active; re-emitting current pairing state");
            if let Some(qr) = self.current_qr.clone() {
                self.emit(Event::QrCode {
                    payload: qr,
                    expires_in_sec: 20,
                });
            }
            if let Some(code) = self.current_pair_code.clone() {
                self.emit(Event::PairCode { code });
            }
            self.emit(Event::LinkStatus {
                status: self.model_link_status(),
            });
            return;
        }
        log::info!(
            "starting QR pairing with device props '{}'",
            self.device_props.os_name
        );
        self.link_status = LinkStatus::Pairing;
        self.current_qr = None;
        if !self.pairing_code_in_flight {
            self.current_pair_code = None;
            self.pairing_phone = None;
        }
        self.pairing_retry_attempts = 0;
        if !self.demo_mode && !self.events_hidden && self.session_db_path.is_some() {
            self.relink_bot().await;
        }
        self.emit(Event::LinkStatus {
            status: self.model_link_status(),
        });
    }

    /// Initiates phone-number link pairing using `"FerrousTV (<model>)"`.
    pub async fn handle_pair_with_phone(&mut self, phone_e164: String) {
        if self.events_hidden {
            self.emit(Event::ErrorToast {
                message: "Unlock the app before pairing a device".to_owned(),
            });
            return;
        }
        if self.pairing_code_in_flight {
            log::debug!("ignoring duplicate PairWithPhone while pairing code request is in flight");
            return;
        }
        let trimmed = phone_e164.trim();
        let has_plus = trimmed.starts_with('+');
        let digits: String = trimmed.chars().filter(|c| c.is_ascii_digit()).collect();
        if digits.len() < 7 {
            self.emit(Event::ErrorToast {
                message: "Enter a valid phone number with country code (at least 7 digits)"
                    .to_owned(),
            });
            return;
        }
        let normalized = if has_plus {
            format!("+{digits}")
        } else {
            digits
        };

        let Some(client) = self.wa_client.clone() else {
            self.emit(Event::ErrorToast {
                message: "WhatsApp transport is not ready yet; try again shortly".to_owned(),
            });
            return;
        };

        // Security note: never log raw phone numbers.
        log::info!(
            "starting phone pairing with device props '{}'",
            self.device_props.os_name
        );
        self.link_status = LinkStatus::Pairing;
        self.pairing_phone = Some(normalized.clone());
        self.current_pair_code = None;

        self.emit(Event::LinkStatus {
            status: self.model_link_status(),
        });

        self.pairing_code_in_flight = true;
        let internal_tx = self.internal_tx.clone();
        tokio::spawn(async move {
            let result = client
                .pair_with_code(PairCodeOptions {
                    phone_number: normalized,
                    ..Default::default()
                })
                .await
                .map_err(|err| err.to_string());
            let _ = internal_tx.send(WorkerInternal::PairCodeResult { result });
        });
    }

    /// Persists an outbound text message to the durable outbox and archive, then emits
    /// an optimistic [`Event::MessageUpsert`].
    pub async fn handle_send_text(
        &mut self,
        chat_jid: String,
        client_msg_id: String,
        text: String,
    ) {
        self.handle_send_text_full(chat_jid, client_msg_id, text, None, Vec::new())
            .await;
    }

    /// Full text send path supporting quoted replies and `@mentions`.
    pub async fn handle_send_text_full(
        &mut self,
        chat_jid: String,
        client_msg_id: String,
        text: String,
        quoted_id: Option<String>,
        mentions: Vec<String>,
    ) {
        if self.cancel_upload.is_cancelled() {
            self.cancel_upload.reset();
        }

        let Some(archive) = self.archive.as_ref() else {
            log::warn!("send_text rejected: archive not unlocked");
            self.emit(Event::ErrorToast {
                message: "Cannot send message: account archive is locked".to_owned(),
            });
            return;
        };

        let now_unix = now_unix_secs();
        let content = Content::Text { text: text.clone() };
        let content_json = serde_json::to_string(&content).unwrap_or_else(|_| "{}".to_owned());
        let quoted = quoted_id.as_ref().map(|id| Quoted {
            id: id.clone(),
            sender: String::new(),
            sender_name: String::new(),
            preview: String::new(),
        });
        let quoted_json = quoted
            .as_ref()
            .and_then(|q| serde_json::to_string(q).ok());
        let mention_refs: Vec<MentionRef> = mentions
            .iter()
            .map(|jid| MentionRef {
                jid: jid.clone(),
                display_name: jid.clone(),
            })
            .collect();
        let mentions_json =
            serde_json::to_string(&mention_refs).unwrap_or_else(|_| "[]".to_owned());

        // Durable outbox first: commit locally before attempting socket dispatch.
        let payload_json = serde_json::json!({
            "kind": "text",
            "text": text,
            "quoted_id": quoted_id,
            "mentions": mentions,
        })
        .to_string();
        if let Err(err) =
            outbox::enqueue(archive.conn(), &client_msg_id, &chat_jid, &payload_json, now_unix)
        {
            log::error!("failed to enqueue outbox message: {err}");
            self.emit(Event::ErrorToast {
                message: format!("Failed to queue message: {err}"),
            });
            return;
        }

        let archived_msg = ArchivedMessage {
            chat: chat_jid.clone(),
            id: client_msg_id.clone(),
            kind: "text".to_owned(),
            has_media: false,
            has_link: text.contains("http://") || text.contains("https://"),
            history_order: LIVE_HISTORY_ORDER,
            timestamp: now_unix,
            sender: None,
            sender_name: Some("You".to_owned()),
            from_me: true,
            content_json,
            status: "pending".to_owned(),
            quoted_json,
            reactions_json: "[]".to_owned(),
            mentions_json,
            edited: false,
            forwarded: false,
            delivered_at: None,
            read_at: None,
            ..Default::default()
        };
        if let Err(err) = archive.upsert_message(&archived_msg, None, None, Some(&text)) {
            log::warn!("failed to upsert optimistic outbound message: {err}");
        }

        let chat_kind = match ChatKind::from_id(&chat_jid) {
            ChatKind::Group => "group",
            ChatKind::Broadcast => "broadcast",
            ChatKind::Newsletter => "newsletter",
            ChatKind::Direct => "direct",
        };
        let title_hint = chat_id_fallback_name(&chat_jid);
        let _ = archive.conn().execute(
            "INSERT INTO chats (
                 id, kind, title, last_text, last_sender, last_from_me, last_status,
                 last_timestamp, unread
             ) VALUES (?1, ?2, ?3, ?4, 'You', 1, 'pending', ?5, 0)
             ON CONFLICT(id) DO UPDATE SET
                 last_text      = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN excluded.last_text ELSE chats.last_text END,
                 last_sender    = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN 'You' ELSE chats.last_sender END,
                 last_from_me   = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN 1 ELSE chats.last_from_me END,
                 last_status    = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN 'pending' ELSE chats.last_status END,
                 last_timestamp = MAX(chats.last_timestamp, excluded.last_timestamp);",
            params![&chat_jid, chat_kind, &title_hint, &text, now_unix],
        );

        let optimistic = Message {
            id: client_msg_id.clone(),
            chat: chat_jid.clone(),
            sender: String::new(),
            sender_name: "You".to_owned(),
            from_me: true,
            timestamp: now_unix,
            history_order: LIVE_HISTORY_ORDER,
            content,
            status: Delivery::Pending,
            quoted,
            reactions: Vec::new(),
            edited: false,
            mentions: mention_refs,
            forwarded: false,
            starred: false,
            pinned: false,
            has_thumbnail: false,
        };
        self.emit(Event::MessageUpsert {
            message: optimistic,
        });
        self.emit_chat_by_id(&chat_jid);

        // Dispatch over the live `whatsapp-rust` client if connected and not in demo mode.
        if !self.demo_mode {
            if let (Some(client), Some(jid)) = (self.wa_client.clone(), parse_jid(&chat_jid)) {
                let msg = build_outgoing_text_message(
                    &text,
                    quoted_id.as_deref(),
                    &mentions,
                );
                let internal_tx = self.internal_tx.clone();
                let chat_clone = chat_jid;
                let id_clone = client_msg_id;
                tokio::spawn(async move {
                    let result: Result<(), String> = async {
                        let wa_msg_id = MessageId::new(&id_clone)
                            .map_err(|err| err.to_string())?;
                        let options = SendOptions::default().with_message_id(wa_msg_id);
                        client
                            .send(SendRequest::new(&jid, msg).with_options(options))
                            .await
                            .map_err(|err| err.to_string())?;
                        Ok(())
                    }
                    .await;
                    let _ = internal_tx.send(WorkerInternal::SendResult {
                        chat_id: chat_clone,
                        message_id: id_clone,
                        error: result.err(),
                    });
                });
            }
        }
    }

    /// Sends an emoji reaction (or clears it when `emoji` is `None`) and updates the archive.
    pub async fn handle_react(
        &mut self,
        chat_id: String,
        message_id: String,
        emoji: Option<String>,
    ) {
        let reaction_text = emoji.unwrap_or_default();
        if let Some(archive) = self.archive.as_ref() {
            let existing: Option<(String, bool, String)> = archive
                .conn()
                .query_row(
                    "SELECT reactions_json, from_me, COALESCE(sender, '')
                     FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&chat_id, &message_id],
                    |row| Ok((row.get(0)?, row.get::<_, i64>(1)? != 0, row.get(2)?)),
                )
                .optional()
                .ok()
                .flatten();
            if let Some((reactions_json, target_from_me, target_sender)) = existing {
                let mut reactions: Vec<Reaction> =
                    serde_json::from_str(&reactions_json).unwrap_or_default();
                reactions.retain(|r| !r.from_me);
                if !reaction_text.is_empty() {
                    reactions.push(Reaction {
                        emoji: reaction_text.clone(),
                        sender: "me".to_owned(),
                        from_me: true,
                        timestamp: now_unix_secs(),
                    });
                }
                let updated_json =
                    serde_json::to_string(&reactions).unwrap_or_else(|_| "[]".to_owned());
                let _ = archive.conn().execute(
                    "UPDATE messages SET reactions_json = ?3 WHERE chat = ?1 AND id = ?2;",
                    params![&chat_id, &message_id, &updated_json],
                );
                self.emit_message_by_id(&chat_id, &message_id);

                if !self.demo_mode {
                    if let (Some(client), Some(jid)) =
                        (self.wa_client.clone(), parse_jid(&chat_id))
                    {
                        let mut key = wa::MessageKey::default();
                        key.remote_jid = Some(chat_id);
                        key.from_me = Some(target_from_me);
                        key.id = Some(message_id);
                        key.participant = (jid.is_group() && !target_from_me)
                            .then_some(target_sender)
                            .filter(|s| !s.is_empty());
                        tokio::spawn(async move {
                            if client.send_reaction_raw(jid, key, &reaction_text).await.is_err() {
                                log::warn!("could not send reaction");
                            }
                        });
                    }
                }
            }
        }
    }

    /// Updates a message's text content in the archive, sends `edit_message_raw` to
    /// WhatsApp, records `edit_ids`, and rolls back locally if the server rejects it.
    pub async fn handle_edit_text(
        &mut self,
        chat_id: String,
        message_id: String,
        new_text: String,
    ) {
        let Some(archive) = self.archive.as_ref() else {
            return;
        };
        let previous: Option<(String, bool)> = archive
            .conn()
            .query_row(
                "SELECT content_json, edited FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                params![&chat_id, &message_id],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)? != 0)),
            )
            .optional()
            .ok()
            .flatten();
        let Some((prev_content_json, prev_edited)) = previous else {
            return;
        };

        let content_json = serde_json::to_string(&Content::Text {
            text: new_text.clone(),
        })
        .unwrap_or_else(|_| "{}".to_owned());
        let has_link = new_text.contains("http://") || new_text.contains("https://");
        if archive
            .conn()
            .execute(
                "UPDATE messages SET content_json = ?3, edited = 1, has_link = ?4
                 WHERE chat = ?1 AND id = ?2;",
                params![&chat_id, &message_id, &content_json, has_link as i64],
            )
            .is_ok()
        {
            let _ = crate::archive::upsert_fts(archive.conn(), &chat_id, &message_id, &new_text);
            let latest_msg_id: Option<String> = archive
                .conn()
                .query_row(
                    "SELECT id FROM messages WHERE chat = ?1
                     ORDER BY timestamp DESC, history_order DESC, rowid DESC LIMIT 1;",
                    params![&chat_id],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten();
            if latest_msg_id.as_deref() == Some(message_id.as_str()) {
                let _ = archive.conn().execute(
                    "UPDATE chats SET last_text = ?2 WHERE id = ?1;",
                    params![&chat_id, &new_text],
                );
                self.emit_chat_by_id(&chat_id);
            }
            self.emit_message_by_id(&chat_id, &message_id);
        }

        if self.demo_mode {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let Some(jid) = parse_jid(&chat_id) else {
            return;
        };
        let proto = build_outgoing_text_message(&new_text, None, &[]);
        let tx = self.internal_tx.clone();
        tokio::spawn(async move {
            match client
                .edit_message_raw(jid, message_id.clone(), proto, EditOptions::default())
                .await
            {
                Ok(sent) => {
                    let _ = tx.send(WorkerInternal::EditResult {
                        chat_id,
                        message_id,
                        previous_content_json: prev_content_json,
                        previous_edited: prev_edited,
                        edit_id: Some(sent.message_id.to_string()),
                        error: None,
                    });
                }
                Err(err) => {
                    let _ = tx.send(WorkerInternal::EditResult {
                        chat_id,
                        message_id,
                        previous_content_json: prev_content_json,
                        previous_edited: prev_edited,
                        edit_id: None,
                        error: Some(err.to_string()),
                    });
                }
            }
        });
    }

    /// Marks a chat as read in the archive, queues single-flight `ReadSync`, and emits
    /// [`Event::ChatUpsert`].
    pub async fn handle_mark_read(&mut self, chat_id: String, up_to_id: Option<String>) {
        let Some(archive) = self.archive.as_ref() else {
            return;
        };
        if let Err(err) = archive.conn().execute(
            "UPDATE chats SET unread = 0, marked_unread = 0, unread_mention = 0 WHERE id = ?1;",
            params![&chat_id],
        ) {
            log::warn!("mark_read local update failed: {err}");
            return;
        }
        let _ = up_to_id;
        self.emit_chat_by_id(&chat_id);

        if !self.demo_mode {
            self.read_sync.enqueue(chat_id, true);
            self.pump_read_and_favorite_sync(Instant::now());
        }
    }

    /// Marks a chat as unread in the archive, queues single-flight `ReadSync`, and emits
    /// [`Event::ChatUpsert`].
    pub async fn handle_mark_unread(&mut self, chat_id: String) {
        if let Some(archive) = self.archive.as_ref() {
            let _ = archive.conn().execute(
                "UPDATE chats SET marked_unread = 1 WHERE id = ?1;",
                params![&chat_id],
            );
            self.emit_chat_by_id(&chat_id);
        }
        if !self.demo_mode {
            self.read_sync.enqueue(chat_id, false);
            self.pump_read_and_favorite_sync(Instant::now());
        }
    }

    /// Updates a boolean chat flag column (`archived`, `favorite`, or `locked`).
    async fn handle_set_chat_flag(&mut self, chat_id: String, column: &str, value: i64) {
        if let Some(archive) = self.archive.as_ref() {
            let sql = match column {
                "archived" => "UPDATE chats SET archived = ?2 WHERE id = ?1;",
                "favorite" => "UPDATE chats SET favorite = ?2 WHERE id = ?1;",
                "locked" => "UPDATE chats SET locked = ?2 WHERE id = ?1;",
                _ => return,
            };
            let _ = archive.conn().execute(sql, params![&chat_id, value]);
            if column == "favorite" && !self.demo_mode {
                let ordered = self.load_favorite_jids();
                self.favorite_sync.set_favorites(ordered);
                self.pump_read_and_favorite_sync(Instant::now());
            }
            self.emit_chat_by_id(&chat_id);
        }
    }

    /// Pins or unpins a chat in the archive and emits [`Event::ChatUpsert`].
    pub async fn handle_set_pinned(&mut self, chat_id: String, pinned: bool) {
        if let Some(archive) = self.archive.as_ref() {
            let pinned_at = pinned.then(now_unix_secs);
            let _ = archive.conn().execute(
                "UPDATE chats SET pinned = ?2, pinned_at = ?3 WHERE id = ?1;",
                params![&chat_id, pinned as i64, pinned_at],
            );
            self.emit_chat_by_id(&chat_id);
        }
    }

    /// Updates a chat's mute expiration timestamp and emits [`Event::ChatUpsert`].
    pub async fn handle_set_muted(&mut self, chat_id: String, muted_until: i64) {
        if let Some(archive) = self.archive.as_ref() {
            let value = (muted_until > 0).then_some(muted_until);
            let _ = archive.conn().execute(
                "UPDATE chats SET muted_until = ?2 WHERE id = ?1;",
                params![&chat_id, value],
            );
            self.emit_chat_by_id(&chat_id);
        }
    }

    /// Saves or clears a chat draft in the archive and emits [`Event::ChatUpsert`].
    pub async fn handle_save_draft(&mut self, chat_id: String, draft: Option<String>) {
        if let Some(archive) = self.archive.as_ref() {
            let text = draft.unwrap_or_default();
            let _ = archive.save_draft(&chat_id, &text, None, now_unix_secs());
            self.emit_chat_by_id(&chat_id);
        }
    }

    /// Executes a local SQLite FTS search query across all chats.
    pub async fn handle_search_fts(&mut self, query: String, limit: u32) {
        self.handle_search_fts_scoped(query, None, limit).await;
    }

    /// Executes a local SQLite FTS search query optionally scoped to `chat_id`.
    pub async fn handle_search_fts_scoped(
        &mut self,
        query: String,
        chat_id: Option<String>,
        limit: u32,
    ) {
        let Some(archive) = self.archive.as_ref() else {
            log::debug!("search_fts skipped: archive not unlocked");
            self.emit(Event::SearchHits {
                query,
                hits: Vec::new(),
            });
            return;
        };

        let capped = limit.clamp(1, 200) as usize;
        let fts_hits = match search_fts(archive.conn(), &query, chat_id.as_deref(), capped) {
            Ok(rows) => rows,
            Err(err) => {
                log::warn!("search_fts failed: {err}");
                Vec::new()
            }
        };

        let hits: Vec<SearchHit> = fts_hits
            .into_iter()
            .map(|h| {
                let (sender_name, timestamp) = archive
                    .conn()
                    .query_row(
                        "SELECT COALESCE(sender_name, ''), timestamp FROM messages
                         WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                        params![&h.chat, &h.msg_id],
                        |row| Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?)),
                    )
                    .optional()
                    .ok()
                    .flatten()
                    .unwrap_or_default();
                SearchHit {
                    chat_id: h.chat,
                    message_id: h.msg_id,
                    sender_name,
                    snippet: h.snippet,
                    timestamp,
                }
            })
            .collect();

        self.emit(Event::SearchHits { query, hits });
    }

    /// Deletes a local message behind a durable barrier commit bound to `self.account_id`.
    pub async fn handle_delete_local(&mut self, chat_jid: String, msg_id: String) {
        let Some(archive) = self.archive.as_ref() else {
            log::warn!("delete_local skipped: archive not unlocked");
            return;
        };

        let acct = self.account_id.as_str();
        let now_unix = now_unix_secs();
        if let Err(err) =
            archive.queue_message_removal(acct, &chat_jid, &msg_id, now_unix, Some("user"))
        {
            log::error!("delete_local queue failed: {err}");
            return;
        }
        if let Err(err) = archive.confirm_message_removal(acct, &chat_jid, &msg_id, now_unix) {
            log::error!("delete_local barrier failed: {err}");
            return;
        }

        let newest: Option<(String, Option<String>, bool, String, i64)> = archive
            .conn()
            .query_row(
                "SELECT content_json, sender_name, from_me, status, timestamp
                 FROM messages WHERE chat = ?1
                 ORDER BY timestamp DESC, history_order DESC, rowid DESC LIMIT 1;",
                params![&chat_jid],
                |row| {
                    Ok((
                        row.get(0)?,
                        row.get(1)?,
                        row.get::<_, i64>(2)? != 0,
                        row.get(3)?,
                        row.get(4)?,
                    ))
                },
            )
            .optional()
            .ok()
            .flatten();
        if let Some((content_json, sender_name, from_me, status, ts)) = newest {
            let preview = serde_json::from_str::<Content>(&content_json)
                .map(|c| c.preview_text())
                .unwrap_or_default();
            let _ = archive.conn().execute(
                "UPDATE chats
                 SET last_text = ?2, last_sender = ?3, last_from_me = ?4,
                     last_status = ?5, last_timestamp = ?6
                 WHERE id = ?1;",
                params![&chat_jid, &preview, &sender_name, from_me as i64, &status, ts],
            );
        } else {
            let _ = archive.conn().execute(
                "UPDATE chats
                 SET last_text = '', last_sender = NULL, last_from_me = 0,
                     last_status = NULL
                 WHERE id = ?1;",
                params![&chat_jid],
            );
        }

        self.emit(Event::MessageDeleted {
            chat_id: chat_jid.clone(),
            message_id: msg_id,
        });
        self.emit_chat_by_id(&chat_jid);
    }

    /// Deletes a message for everyone (revoke) and marks it revoked in the local archive.
    ///
    /// Own messages use a sender revoke; other authors require group-admin rights and are
    /// rejected by the server otherwise. The local row is only rewritten to
    /// [`Content::Revoked`] after the network revoke succeeds.
    pub async fn handle_revoke(&mut self, chat_id: String, message_id: String) {
        // Read the message metadata in a scoped block so no archive borrow is held
        // across the network await below.
        let meta: Option<(bool, Option<String>)> = match self.archive.as_ref() {
            Some(archive) => archive
                .conn()
                .query_row(
                    "SELECT from_me, sender FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&chat_id, &message_id],
                    |row| Ok((row.get::<_, i64>(0)? != 0, row.get(1)?)),
                )
                .optional()
                .ok()
                .flatten(),
            None => None,
        };
        let Some((from_me, sender_opt)) = meta else {
            log::warn!("revoke skipped: archive locked or message not found");
            return;
        };

        if !self.demo_mode {
            let Some(client) = self.wa_client.clone() else {
                self.emit(Event::ErrorToast {
                    message: "Not connected to WhatsApp".to_owned(),
                });
                return;
            };
            let Some(chat_jid) = parse_jid(&chat_id) else {
                self.emit(Event::ErrorToast {
                    message: "Invalid chat address".to_owned(),
                });
                return;
            };
            let Ok(wa_msg_id) = MessageId::new(&message_id) else {
                self.emit(Event::ErrorToast {
                    message: "Invalid message id".to_owned(),
                });
                return;
            };
            let sender_jid = sender_opt
                .as_deref()
                .and_then(parse_jid)
                .filter(|j| !j.user.is_empty());
            let target = match MessageRef::new(&chat_jid, wa_msg_id, sender_jid.as_ref(), from_me) {
                Ok(target) => target,
                Err(err) => {
                    log::warn!("revoke target rejected: {err}");
                    self.emit(Event::ErrorToast {
                        message: "This message cannot be deleted for everyone".to_owned(),
                    });
                    return;
                }
            };
            // `revoke_message` derives the revoke scope from the MessageRef
            // (sender revoke for own messages, admin revoke for group authors).
            if let Err(err) = client.revoke_message(&target).await {
                log::warn!("revoke failed: {err}");
                self.emit(Event::ErrorToast {
                    message: "Could not delete for everyone".to_owned(),
                });
                return;
            }
        }

        let by_admin = !from_me && chat_id.ends_with("@g.us");
        let content_json = serde_json::to_string(&Content::Revoked { by_admin })
            .unwrap_or_else(|_| "{}".to_owned());
        if let Some(archive) = self.archive.as_ref() {
            if let Err(err) = archive.conn().execute(
                "UPDATE messages SET content_json = ?3, kind = 'revoked', has_media = 0, has_link = 0
                 WHERE chat = ?1 AND id = ?2;",
                params![&chat_id, &message_id, &content_json],
            ) {
                log::warn!("revoke local update failed: {err}");
                return;
            }
            let _ = crate::archive::delete_fts(archive.conn(), &chat_id, &message_id);
            let latest_msg_id: Option<String> = archive
                .conn()
                .query_row(
                    "SELECT id FROM messages WHERE chat = ?1
                     ORDER BY timestamp DESC, history_order DESC, rowid DESC LIMIT 1;",
                    params![&chat_id],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten();
            if latest_msg_id.as_deref() == Some(message_id.as_str()) {
                let _ = archive.conn().execute(
                    "UPDATE chats SET last_text = 'This message was deleted' WHERE id = ?1;",
                    params![&chat_id],
                );
            }
        }
        self.emit_message_by_id(&chat_id, &message_id);
        self.emit_chat_by_id(&chat_id);
    }

    /// Loads a page of chats from the encrypted archive and emits [`Event::ChatsPage`].
    pub async fn handle_load_chats(
        &mut self,
        archived: bool,
        favorites_only: bool,
        offset: u32,
        limit: u32,
    ) {
        let Some(archive) = self.archive.as_ref() else {
            self.emit(Event::ChatsPage {
                archived,
                offset,
                chats: Vec::new(),
                has_more: false,
            });
            return;
        };

        let page_limit = limit.clamp(1, 200) as usize;
        let (rows, has_more) =
            match archive.list_chats_filtered(archived, favorites_only, offset as usize, page_limit)
            {
                Ok(pair) => pair,
                Err(err) => {
                    log::warn!("load_chats failed: {err}");
                    (Vec::new(), false)
                }
            };

        let mut filtered: Vec<Chat> = rows
            .into_iter()
            .filter(|c| c.id != STATUS_BROADCAST_JID)
            .filter(|c| !(c.last_text.is_empty() && c.kind == "unsupported"))
            .map(|mut c| {
                if c.last_text.trim() == "Unsupported message" {
                    c.last_text.clear();
                }
                let mut chat = archived_chat_to_model(c);
                self.enrich_chat_model(archive, &mut chat);
                chat
            })
            .collect();

        let mut resolved = 0usize;
        for chat in &mut filtered {
            if resolved >= MAX_LID_RESOLVES_PER_PAGE {
                break;
            }
            if !chat.id.ends_with("@lid") {
                continue;
            }
            let fallback = chat_id_fallback_name(&chat.id);
            if chat.name.is_empty() || chat.name == fallback || chat.name == chat.id {
                if let Some(pn_display) = self.resolve_lid_pn(&chat.id).await {
                    chat.name = pn_display;
                }
                resolved += 1;
            }
        }

        self.emit(Event::ChatsPage {
            archived,
            offset,
            chats: filtered,
            has_more,
        });
    }

    /// Loads a page of messages for `chat_id` and emits [`Event::MessagesPage`].
    pub async fn handle_load_messages(
        &mut self,
        chat_id: String,
        before_timestamp: Option<i64>,
        before_id: Option<String>,
        limit: u32,
    ) {
        let Some(archive) = self.archive.as_ref() else {
            self.emit(Event::MessagesPage {
                chat_id,
                messages: Vec::new(),
                has_more: false,
            });
            return;
        };

        let cursor = if let Some(anchor_id) = before_id.as_deref().filter(|s| !s.is_empty()) {
            archive
                .message_cursor_for_id(&chat_id, anchor_id)
                .ok()
                .flatten()
                .or_else(|| {
                    before_timestamp
                        .filter(|&ts| ts > 0)
                        .map(|ts| MessageCursor {
                            timestamp: ts,
                            history_order: i64::MAX,
                            rowid: i64::MAX,
                        })
                })
        } else {
            before_timestamp
                .filter(|&ts| ts > 0)
                .map(|ts| MessageCursor {
                    timestamp: ts,
                    history_order: i64::MAX,
                    rowid: i64::MAX,
                })
        };
        let page_limit = limit.clamp(1, 200) as usize;

        match archive.list_messages(&chat_id, cursor, page_limit) {
            Ok((rows, next_cursor)) => {
                // `archive.list_messages` returns newest-first (DESC); reverse so the emitted
                // slice is ordered oldest->newest ending at the latest message for `stackFromEnd = true`.
                let messages = rows
                    .into_iter()
                    .rev()
                    .map(|row| self.enrich_message_model(archive, row))
                    .collect();
                self.emit(Event::MessagesPage {
                    chat_id,
                    messages,
                    has_more: next_cursor.is_some(),
                });
            }
            Err(err) => {
                log::warn!("load_messages failed: {err}");
                self.emit(Event::MessagesPage {
                    chat_id,
                    messages: Vec::new(),
                    has_more: false,
                });
            }
        }
    }

    /// Requests older chat history from the linked phone using `fetch_message_history`.
    /// Note: despite WhatsApp protobuf naming, timestamp MUST be in **Unix seconds**.
    pub async fn handle_fetch_older(
        &mut self,
        chat_id: String,
        anchor_id: String,
        count: u32,
    ) {
        if self.link_status != LinkStatus::Connected {
            self.pending_older.remove(&chat_id);
            self.emit(Event::InfoToast {
                message: format!(
                    "Cannot fetch {count} older messages before {anchor_id}: offline"
                ),
            });
            return;
        }
        let anchor_meta: Option<(i64, bool)> = self.archive.as_ref().and_then(|archive| {
            archive
                .conn()
                .query_row(
                    "SELECT timestamp, from_me FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&chat_id, &anchor_id],
                    |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)? != 0)),
                )
                .optional()
                .ok()
                .flatten()
        });
        let Some((ts_secs, from_me)) = anchor_meta else {
            return;
        };
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let Some(jid) = parse_jid(&chat_id) else {
            return;
        };
        if let Some(archive) = self.archive.as_ref() {
            let _ = archive.conn().execute(
                "UPDATE chats SET history_start = 1 WHERE id = ?1;",
                params![&chat_id],
            );
        }
        self.pending_older.insert(chat_id.clone());
        let batch = count.clamp(1, 50);
        // Normalize in case a millisecond timestamp ever slipped in.
        let unix_secs = if ts_secs > 100_000_000_000 {
            ts_secs / 1000
        } else {
            ts_secs
        };
        tokio::spawn(async move {
            match client
                .fetch_message_history(&jid, &anchor_id, from_me, unix_secs, batch as i32)
                .await
            {
                Ok(req_id) => log::info!("fetch_message_history sent for {chat_id}: req={req_id}"),
                Err(err) => log::warn!("fetch_message_history failed for {chat_id}: {err}"),
            }
        });
    }

    /// Downloads and decrypts a WhatsApp media attachment from its stored `message_raw` protobuf.
    ///
    /// `manual` must be `true`: AGENTS.md hard rule 3 requires media downloads only on an
    /// explicit user click. Any non-manual request is refused rather than silently fetched.
    pub async fn handle_download_media(&mut self, chat_id: String, message_id: String, manual: bool) {
        if !manual {
            log::warn!("refusing non-manual media download for message {message_id}");
            self.emit_or_buffer(
                Event::MediaFailed {
                    message_id,
                    reason: "media downloads require an explicit user action".to_owned(),
                },
                Instant::now(),
            );
            return;
        }
        if let Ok(mut cancelled) = self.cancelled_downloads.lock() {
            cancelled.remove(&message_id);
        }
        let Some(archive) = self.archive.as_ref() else {
            self.emit_or_buffer(
                Event::MediaFailed {
                    message_id,
                    reason: "account archive is locked".to_owned(),
                },
                Instant::now(),
            );
            return;
        };
        let Some(client) = self.wa_client.clone() else {
            self.emit_or_buffer(
                Event::MediaFailed {
                    message_id,
                    reason: "not connected to WhatsApp".to_owned(),
                },
                Instant::now(),
            );
            return;
        };

        let raw: Option<Vec<u8>> = archive
            .conn()
            .query_row(
                "SELECT raw FROM message_raw WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                params![&chat_id, &message_id],
                |row| row.get(0),
            )
            .optional()
            .ok()
            .flatten();

        let Some(raw) = raw.filter(|b| !b.is_empty()) else {
            self.emit_or_buffer(
                Event::MediaFailed {
                    message_id,
                    reason: "media metadata unavailable".to_owned(),
                },
                Instant::now(),
            );
            return;
        };

        let msg_meta: Option<(bool, Option<String>)> = archive
            .conn()
            .query_row(
                "SELECT from_me, sender FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                params![&chat_id, &message_id],
                |row| Ok((row.get::<_, i64>(0)? != 0, row.get(1)?)),
            )
            .optional()
            .ok()
            .flatten();

        let decoded = match wa::Message::decode_from_slice(&raw) {
            Ok(msg) => msg,
            Err(_) => {
                self.emit_or_buffer(
                    Event::MediaFailed {
                        message_id,
                        reason: "invalid media metadata".to_owned(),
                    },
                    Instant::now(),
                );
                return;
            }
        };

        let Some((downloadable, mime, ext)) = extract_downloadable(&decoded) else {
            self.emit_or_buffer(
                Event::MediaFailed {
                    message_id,
                    reason: "message does not contain downloadable media".to_owned(),
                },
                Instant::now(),
            );
            return;
        };

        let max_bytes = download_limit_for_mime(&mime);
        if downloadable
            .file_length()
            .is_some_and(|size| size > max_bytes)
        {
            let mb = max_bytes / (1024 * 1024);
            self.emit_or_buffer(
                Event::MediaFailed {
                    message_id,
                    reason: format!("media exceeds {mb} MB limit"),
                },
                Instant::now(),
            );
            return;
        }

        let media_key: Option<[u8; 32]> = downloadable
            .media_key()
            .and_then(|bytes| <[u8; 32]>::try_from(bytes).ok());

        let media_dir = PathBuf::from(&self.config.data_dir)
            .join("accounts")
            .join(self.account_id.as_str())
            .join("media");
        let file_name = scoped_media_filename(&chat_id, &message_id, ext);
        let dest_path = media_dir.join(file_name);
        let tmp_path = PathBuf::from(format!("{}.tmp", dest_path.to_string_lossy()));
        let dest_str = dest_path.to_string_lossy().into_owned();
        let internal_tx = self.internal_tx.clone();
        let cancelled_downloads = Arc::clone(&self.cancelled_downloads);
        let dl_msg_id = message_id.clone();

        let abort_handle = tokio::spawn(async move {
            let _cancel_cleanup = DownloadCancelCleanup {
                set: Arc::clone(&cancelled_downloads),
                message_id: message_id.clone(),
            };
            if is_download_cancelled(&cancelled_downloads, &message_id) {
                let _ = internal_tx.send(WorkerInternal::MediaDownloaded {
                    chat_id,
                    message_id,
                    local_path: None,
                    mime,
                    error: Some("cancelled".to_owned()),
                });
                return;
            }

            let media_dir_clone = media_dir.clone();
            let tmp_create_path = tmp_path.clone();
            let tmp_file = match tokio::task::spawn_blocking(move || -> io::Result<std::fs::File> {
                std::fs::create_dir_all(&media_dir_clone)?;
                std::fs::File::create(&tmp_create_path)
            })
            .await
            {
                Ok(Ok(f)) => f,
                _ => {
                    let _ = internal_tx.send(WorkerInternal::MediaDownloaded {
                        chat_id,
                        message_id,
                        local_path: None,
                        mime,
                        error: Some("could not create local media file".to_owned()),
                    });
                    return;
                }
            };

            let writer = LimitedWriter::new(tmp_file, max_bytes);
            let mut result = client
                .download_to_writer(downloadable.as_ref(), writer, Default::default())
                .await;

            // On expired CDN URL (403/404/410), attempt one media re-upload request and retry once.
            let mut reupload_error: Option<String> = None;
            if let Err(ref first_err) = result {
                let err_str = first_err.to_string();
                let retryable_expired = err_str.contains("403")
                    || err_str.contains("404")
                    || err_str.contains("410");
                let rm_path = tmp_path.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    let _ = std::fs::remove_file(&rm_path);
                })
                .await;

                if retryable_expired && !is_download_cancelled(&cancelled_downloads, &message_id) {
                    if let (Some(key_bytes), Some(chat_jid), Ok(wa_msg_id), Some((from_me, sender_opt))) = (
                        media_key,
                        parse_jid(&chat_id),
                        MessageId::new(&message_id),
                        msg_meta,
                    ) {
                        let sender_jid = sender_opt
                            .as_deref()
                            .and_then(parse_jid)
                            .filter(|j| !j.user.is_empty());
                        let reupload_target =
                            MessageRef::new(&chat_jid, wa_msg_id, sender_jid.as_ref(), from_me);
                        if let Ok(target) = reupload_target {
                            let media_key = whatsapp_rust::MediaKey::from_bytes(key_bytes);
                            let req = MediaReuploadRequest {
                                target,
                                media_key: &media_key,
                            };
                            match client.media_reupload().request(&req).await {
                                Ok(MediaRetryResult::Success { direct_path, .. }) => {
                                    if !is_download_cancelled(&cancelled_downloads, &message_id) {
                                        let retry_tmp = tmp_path.clone();
                                        let retry_file = tokio::task::spawn_blocking(move || {
                                            std::fs::File::create(&retry_tmp)
                                        })
                                        .await;
                                        if let Ok(Ok(file)) = retry_file {
                                            let refreshed = ReuploadedDownloadable {
                                                inner: downloadable,
                                                direct_path,
                                            };
                                            let retry_writer =
                                                LimitedWriter::new(file, max_bytes);
                                            result = client
                                                .download_to_writer(
                                                    &refreshed,
                                                    retry_writer,
                                                    Default::default(),
                                                )
                                                .await;
                                        }
                                    }
                                }
                                Err(MediaReuploadError::Conflict(_)) => {
                                    reupload_error = Some(
                                        "Still fetching from your phone. Try again in a moment"
                                            .to_owned(),
                                    );
                                }
                                Ok(_) | Err(_) => {
                                    reupload_error = Some(
                                        "No longer available on WhatsApp's servers".to_owned(),
                                    );
                                }
                            }
                        }
                    }
                }
            }

            match result {
                Ok(writer) => {
                    if is_download_cancelled(&cancelled_downloads, &message_id) {
                        drop(writer);
                        let rm_path = tmp_path.clone();
                        let _ = tokio::task::spawn_blocking(move || {
                            let _ = std::fs::remove_file(&rm_path);
                        })
                        .await;
                        let _ = internal_tx.send(WorkerInternal::MediaDownloaded {
                            chat_id,
                            message_id,
                            local_path: None,
                            mime,
                            error: Some("cancelled".to_owned()),
                        });
                        return;
                    }
                    let src = tmp_path.clone();
                    let dst = dest_path.clone();
                    let commit_res = tokio::task::spawn_blocking(move || -> io::Result<()> {
                        let file = writer.into_inner();
                        file.sync_all()?;
                        drop(file);
                        std::fs::rename(&src, &dst)?;
                        Ok(())
                    })
                    .await;
                    match commit_res {
                        Ok(Ok(())) => {
                            let _ = internal_tx.send(WorkerInternal::MediaDownloaded {
                                chat_id,
                                message_id,
                                local_path: Some(dest_str),
                                mime,
                                error: None,
                            });
                        }
                        _ => {
                            let rm_path = tmp_path.clone();
                            let _ = tokio::task::spawn_blocking(move || {
                                let _ = std::fs::remove_file(&rm_path);
                            })
                            .await;
                            let _ = internal_tx.send(WorkerInternal::MediaDownloaded {
                                chat_id,
                                message_id,
                                local_path: None,
                                mime,
                                error: Some("could not finalize local media file".to_owned()),
                            });
                        }
                    }
                }
                Err(err) => {
                    let rm_path = tmp_path.clone();
                    let _ = tokio::task::spawn_blocking(move || {
                        let _ = std::fs::remove_file(&rm_path);
                    })
                    .await;
                    let _ = internal_tx.send(WorkerInternal::MediaDownloaded {
                        chat_id,
                        message_id,
                        local_path: None,
                        mime,
                        error: Some(reupload_error.unwrap_or_else(|| err.to_string())),
                    });
                }
            }
        })
        .abort_handle();
        if let Some(prev) = self.active_downloads.insert(dl_msg_id, abort_handle) {
            prev.abort();
        }
    }

    /// Cancels an active media download for `message_id` and aborts the live task
    /// with zero duplicate failure events.
    pub async fn handle_cancel_media(&mut self, message_id: String) {
        if let Ok(mut cancelled) = self.cancelled_downloads.lock() {
            cancelled.insert(message_id.clone());
        }
        if let Some(handle) = self.active_downloads.remove(&message_id) {
            handle.abort();
        }
        self.emit(Event::MediaFailed {
            message_id,
            reason: "cancelled".to_owned(),
        });
    }

    /// Unlocks the app PIN gate using PBKDF2 verification and [`LockLimiter`] backoff,
    /// then **flushes** (never drops) any buffered early events.
    pub async fn handle_unlock_app_pin(&mut self, pin: String) {
        let now = Instant::now();
        let remaining = self.remaining_lock_backoff_secs(now);
        if remaining > 0 {
            self.emit(Event::AppLockState {
                enabled: self.app_lock_hash.is_some(),
                locked: true,
                retry_after_secs: remaining,
            });
            return;
        }

        if let Some(expected_hash) = self.app_lock_hash.clone() {
            let pin_owned = pin.clone();
            let verified = tokio::task::spawn_blocking(move || verify_pin(&pin_owned, &expected_hash))
                .await
                .unwrap_or(false);
            if !verified {
                let delay = self.lock_limiter.record_failure(now);
                self.persist_lock_limiter(delay);
                self.emit(Event::AppLockState {
                    enabled: true,
                    locked: true,
                    retry_after_secs: duration_secs_u32(delay),
                });
                return;
            }
        }

        self.lock_limiter.record_success();
        self.persisted_lock_until = None;
        self.persist_lock_limiter(Duration::ZERO);
        self.events_hidden = false;
        let flushed = self.flush_early_events(now);
        log::info!("app PIN unlocked; flushed {flushed} buffered early events");

        self.emit(Event::AppLockState {
            enabled: self.app_lock_hash.is_some(),
            locked: false,
            retry_after_secs: 0,
        });

        if !self.demo_mode && self.wa_client.is_none() && self.session_db_path.is_some() {
            self.start_bot().await;
        }
    }

    /// Updates or clears the optional app PIN lock (without verifying a current PIN).
    pub async fn handle_set_app_pin(&mut self, new_pin: Option<String>) {
        self.handle_set_app_pin_with_current(None, new_pin).await;
    }

    /// Updates or clears the optional app PIN lock, verifying `current_pin` if already enabled.
    pub async fn handle_set_app_pin_with_current(
        &mut self,
        current_pin: Option<String>,
        new_pin: Option<String>,
    ) {
        let now = Instant::now();
        if let Some(existing_hash) = self.app_lock_hash.clone() {
            let remaining = self.remaining_lock_backoff_secs(now);
            if remaining > 0 {
                self.emit(Event::AppLockState {
                    enabled: true,
                    locked: self.events_hidden,
                    retry_after_secs: remaining,
                });
                return;
            }
            let valid = match current_pin {
                Some(p) => tokio::task::spawn_blocking(move || verify_pin(&p, &existing_hash))
                    .await
                    .unwrap_or(false),
                None => false,
            };
            if !valid {
                let delay = self.lock_limiter.record_failure(now);
                self.persist_lock_limiter(delay);
                self.emit(Event::AppLockState {
                    enabled: true,
                    locked: self.events_hidden,
                    retry_after_secs: duration_secs_u32(delay),
                });
                self.emit(Event::ErrorToast {
                    message: "Current PIN is incorrect".to_owned(),
                });
                return;
            }
        }

        match new_pin {
            Some(pin) => match tokio::task::spawn_blocking(move || hash_app_pin(&pin))
                .await
                .map_err(|err| anyhow::anyhow!("PIN hashing task failed: {err}"))
                .and_then(|res| res.map_err(anyhow::Error::from))
            {
                Ok(hash) => {
                    if let Some(archive) = self.archive.as_ref() {
                        if let Err(err) = archive.set_meta(META_APP_LOCK_HASH, &hash) {
                            log::error!("failed to persist app lock hash: {err}");
                        }
                    }
                    self.app_lock_hash = Some(hash);
                    self.lock_limiter.record_success();
                    self.persist_lock_limiter(Duration::ZERO);
                    self.emit(Event::AppLockState {
                        enabled: true,
                        locked: self.events_hidden,
                        retry_after_secs: 0,
                    });
                }
                Err(err) => {
                    self.emit(Event::ErrorToast {
                        message: format!("Failed to set app PIN: {err}"),
                    });
                }
            },
            None => {
                if let Some(archive) = self.archive.as_ref() {
                    if let Err(err) = archive.set_meta(META_APP_LOCK_HASH, "") {
                        log::error!("failed to clear app lock hash: {err}");
                    }
                }
                self.app_lock_hash = None;
                self.lock_limiter.record_success();
                self.persist_lock_limiter(Duration::ZERO);
                self.events_hidden = false;
                let _ = self.flush_early_events(now);
                self.emit(Event::AppLockState {
                    enabled: false,
                    locked: false,
                    retry_after_secs: 0,
                });
            }
        }
    }

    /// Applies updated device-wide settings in the worker and persists supported fields.
    pub async fn handle_update_settings(&mut self, settings: Settings) {
        self.config.experimental_group_calls = settings.experimental_group_calls;
        self.background_sync_enabled = settings.background_sync_enabled;
        self.notification_hide_preview = settings.notification_hide_preview;
        self.language_code = settings.language_code.clone();
        self.quick_replies = settings.quick_replies.clone();
        self.theme_mode = settings.theme_mode;
        let mut failed = false;
        if let Some(archive) = self.archive.as_ref() {
            let value = if settings.experimental_group_calls {
                "true"
            } else {
                "false"
            };
            if let Err(err) = archive.set_meta(META_EXPERIMENTAL_GROUP_CALLS, value) {
                log::warn!("failed to persist experimental_group_calls setting: {err}");
                failed = true;
            }
            let bool_meta = [
                (META_BACKGROUND_SYNC, settings.background_sync_enabled),
                (META_HIDE_PREVIEW, settings.notification_hide_preview),
            ];
            for (key, enabled) in bool_meta {
                if let Err(err) = archive.set_meta(key, if enabled { "true" } else { "false" }) {
                    log::warn!("failed to persist {key} setting: {err}");
                    failed = true;
                }
            }
            if let Err(err) = archive.set_meta(META_LANGUAGE_CODE, &settings.language_code) {
                log::warn!("failed to persist language_code setting: {err}");
                failed = true;
            }
            let theme_val = match settings.theme_mode {
                ThemeMode::Light => "light",
                ThemeMode::Dark => "dark",
            };
            if let Err(err) = archive.set_meta(META_THEME_MODE, theme_val) {
                log::warn!("failed to persist theme_mode setting: {err}");
                failed = true;
            }
            let quick_replies_json =
                serde_json::to_string(&settings.quick_replies).unwrap_or_else(|_| "[]".to_owned());
            if let Err(err) = archive.set_meta(META_QUICK_REPLIES, &quick_replies_json) {
                log::warn!("failed to persist quick_replies setting: {err}");
                failed = true;
            }
        }
        if failed {
            self.emit(Event::ErrorToast {
                message: "Some settings could not be saved".to_owned(),
            });
        } else {
            self.emit(Event::InfoToast {
                message: "Settings updated".to_owned(),
            });
        }
    }

    /// Toggles demo mode, stopping/starting the live transport accordingly.
    pub async fn handle_set_demo_mode(&mut self, enabled: bool) {
        self.demo_mode = enabled;
        self.emit(Event::DemoModeState { enabled });
        if enabled {
            self.stop_bot().await;
        } else if !self.events_hidden && self.archive.is_some() && self.session_db_path.is_some() {
            self.start_bot().await;
        }
    }

    /// Processes an inbound `whatsapp-rust` event delivered by [`WaEventBridge`].
    async fn handle_wa_event(&mut self, event: Arc<wa_events::Event>) {
        if self.socket_alive {
            self.link_watch.note_activity(Instant::now());
        }
        use wa_events::Event as E;
        match event.as_ref() {
            E::PairingQrCode(qr) => {
                // Never log raw QR payloads.
                // Do not clear `current_pair_code` on background QR rotation.
                let payload = format!("{NATIVE_CAMERA_DEEP_LINK_PREFIX}{}", qr.code);
                self.pairing_retry_attempts = 0;
                self.current_qr = Some(payload.clone());
                self.link_status = LinkStatus::Pairing;
                self.emit(Event::QrCode {
                    payload,
                    expires_in_sec: 20,
                });
                self.emit(Event::LinkStatus {
                    status: self.model_link_status(),
                });
            }
            E::PairingCode(code) => {
                // Never log raw pairing codes.
                let value = code.code.clone();
                self.current_pair_code = Some(value.clone());
                self.link_status = LinkStatus::Pairing;
                self.emit(Event::PairCode { code: value });
                self.emit(Event::LinkStatus {
                    status: self.model_link_status(),
                });
            }
            E::PairingCodeError(err) => {
                self.pairing_code_in_flight = false;
                self.current_pair_code = None;
                self.pairing_phone = None;
                self.emit(Event::ErrorToast {
                    message: format!("Could not link by phone number: {}", err.error),
                });
                self.emit(Event::LinkStatus {
                    status: self.model_link_status(),
                });
                if self.current_qr.is_none() {
                    self.schedule_pairing_retry("Phone pairing failed");
                }
            }
            E::PairingQrCodesExhausted(exhausted) => {
                self.current_qr = None;
                self.emit(Event::LinkStatus {
                    status: self.model_link_status(),
                });
                if exhausted.disconnected {
                    self.schedule_pairing_retry("QR pairing codes expired");
                }
            }
            E::PairSuccess(_) => {
                self.pairing_code_in_flight = false;
                self.current_qr = None;
                self.current_pair_code = None;
                self.pairing_phone = None;
                self.link_status = LinkStatus::Connecting;
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Connecting,
                });
            }
            E::Connected(_) => {
                self.socket_alive = true;
                self.pairing_retry_attempts = 0;
                self.pairing_code_in_flight = false;
                self.history_chats_done = 0;
                self.link_status = LinkStatus::Connected;
                self.link_watch.reset(Instant::now());
                self.group_sync.on_connected();
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Connected,
                });
                self.emit_account_roster_and_profile();
                self.handle_load_chats(false, false, 0, 50).await;
                if !self.demo_mode {
                    let client = self.wa_client.clone();
                    self.group_sync
                        .maybe_list_participating(client.clone(), &self.internal_tx);
                    self.channel_state
                        .spawn_list_subscribed(client.clone(), &self.internal_tx);
                    self.contact_names
                        .maybe_start(client.clone(), true, &self.internal_tx);
                    self.star_recovery
                        .maybe_start(client.clone(), true, &self.internal_tx);
                    if let Some(archive) = self.archive.as_ref() {
                        let _ = statuses::prune_expired_statuses(archive, now_unix_secs());
                    }
                    self.handle_load_statuses().await;
                }
                // Status updates live in the `INITIAL_STATUS_V3` history chunk, which
                // the phone only sends when a device links. A TV paired long ago never
                // sees it again, so ask the phone once per process for the last day of
                // history (statuses expire after 24h anyway). The phone decides whether
                // to answer; a refusal costs nothing.
                if !self.demo_mode && !self.status_history_requested {
                    if let Some(client) = self.wa_client.clone() {
                        self.status_history_requested = true;
                        let since = now_unix_secs().saturating_sub(STATUS_TTL_SECS).max(0) as u64;
                        tokio::spawn(async move {
                            match client
                                .request_full_history_sync(Some(since), Some(1))
                                .await
                            {
                                Ok(request_id) => log::info!(
                                    "requested on-demand history for statuses (request={})",
                                    request_id
                                ),
                                Err(err) => log::debug!(
                                    "on-demand history request declined: {err}"
                                ),
                            }
                        });
                    }
                }
            }
            E::Disconnected(disconnected) => {
                self.socket_alive = false;
                if matches!(self.link_status, LinkStatus::Connected | LinkStatus::Connecting) {
                    self.link_status = LinkStatus::Disconnected;
                    self.emit(Event::LinkStatus {
                        status: ModelLinkStatus::Disconnected {
                            reason: disconnected.reason.to_string(),
                        },
                    });
                }
            }
            E::LoggedOut(_) => {
                self.socket_alive = false;
                self.stop_bot().await;
                self.clear_session_db_files();
                self.early_events.clear();
                self.early_receipts.clear();
                self.group_sync.clear();
                self.channel_state.clear();
                self.avatar_manager.clear();
                self.contact_names.reset();
                self.star_recovery.reset();
                for (_, handle) in self.active_downloads.drain() {
                    handle.abort();
                }
                self.clear_media_cache_dir();
                if let Some(archive) = self.archive.as_ref() {
                    if let Err(err) = archive.clear_content() {
                        log::warn!("failed to clear archive on logout: {err}");
                    }
                }
                self.current_qr = None;
                self.current_pair_code = None;
                self.pairing_phone = None;
                self.pairing_retry_attempts = 0;
                self.pairing_code_in_flight = false;
                self.history_chats_done = 0;
                self.last_frames_received = None;
                self.link_status = LinkStatus::LoggedOut;
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::LoggedOut,
                });
                // Do not auto-restart the bot on a logged-out session: a fresh pairing
                // must be started explicitly by the user.
            }
            E::ConnectFailure(failure) => {
                if !failure.reason.is_logged_out() {
                    let detail = failure
                        .message
                        .as_ref()
                        .map(|m| format!(": {m}"))
                        .unwrap_or_default();
                    self.emit(Event::ErrorToast {
                        message: format!(
                            "WhatsApp connection failed ({:?}){detail}",
                            failure.reason
                        ),
                    });
                }
            }
            E::StreamReplaced(_) => {
                self.emit(Event::ErrorToast {
                    message: "Another WhatsApp Web session replaced this one".to_owned(),
                });
            }
            E::TemporaryBan(ban) => {
                let reason = format!(
                    "WhatsApp has temporarily blocked this account ({:?})",
                    ban.code
                );
                self.socket_alive = false;
                self.link_status = LinkStatus::Failed(reason.clone());
                self.emit(Event::ErrorToast {
                    message: reason.clone(),
                });
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Failed(reason),
                });
            }
            E::ClientOutdated(_) => {
                let reason =
                    "WhatsApp rejected this version of FerrousTV. Update the app".to_owned();
                self.socket_alive = false;
                self.link_status = LinkStatus::Failed(reason.clone());
                self.emit(Event::ErrorToast {
                    message: reason.clone(),
                });
                self.emit(Event::LinkStatus {
                    status: ModelLinkStatus::Failed(reason),
                });
            }
            E::ContactUpdate(update) => {
                self.on_contact_update(update);
            }
            E::GroupUpdate(update) => {
                if let (Some(lid), Some(pn)) = (&update.participant, &update.participant_pn) {
                    let lid_str = lid.to_non_ad_string();
                    self.cache_lid_pn(&lid_str, pn);
                    if let Some(archive) = self.archive.as_ref() {
                        let pn_str = pn.to_non_ad_string();
                        if lid_str.ends_with("@lid") && pn_str.ends_with("@s.whatsapp.net") {
                            if let Err(err) = archive.put_lid(&lid_str, &pn_str) {
                                log::warn!("put_lid failed: {err}");
                            }
                            if let Err(err) = reconcile_lid(archive.conn(), &lid_str, &pn_str) {
                                log::warn!("reconcile_lid failed: {err}");
                            }
                        }
                    }
                }
                let chat_id = update.group_jid.to_non_ad_string();
                match &*update.action {
                    GroupNotificationAction::Create { .. } => {
                        if let Some(archive) = self.archive.as_ref() {
                            let ts = update.timestamp.as_secs() as i64;
                            let _ = archive.conn().execute(
                                "INSERT INTO chats (id, kind, title, last_timestamp)
                                 VALUES (?1, 'group', ?2, ?3)
                                 ON CONFLICT(id) DO NOTHING;",
                                params![&chat_id, chat_id_fallback_name(&chat_id), ts],
                            );
                        }
                        if !self.events_hidden {
                            self.emit_chat_by_id(&chat_id);
                        }
                    }
                    GroupNotificationAction::Locked { .. } => {
                        if let Some(archive) = self.archive.as_ref() {
                            let _ = archive.conn().execute(
                                "UPDATE chats SET locked = 1 WHERE id = ?1;",
                                params![&chat_id],
                            );
                        }
                        if !self.events_hidden {
                            self.emit_chat_by_id(&chat_id);
                        }
                    }
                    GroupNotificationAction::Unlocked => {
                        if let Some(archive) = self.archive.as_ref() {
                            let _ = archive.conn().execute(
                                "UPDATE chats SET locked = 0 WHERE id = ?1;",
                                params![&chat_id],
                            );
                        }
                        if !self.events_hidden {
                            self.emit_chat_by_id(&chat_id);
                        }
                    }
                    GroupNotificationAction::Description { .. } => {
                        if !self.events_hidden {
                            self.emit_chat_by_id(&chat_id);
                        }
                    }
                    _ => {}
                }
                // Force a metadata refresh for any GroupUpdate (incl. subject changes,
                // participant additions/removals, promotions, etc.).
                self.group_sync.enqueue(&chat_id, true, Instant::now());
            }
            E::PictureUpdate(update) => {
                let jid_str = update.jid.to_non_ad_string();
                let canonical = self
                    .archive
                    .as_ref()
                    .map(|a| statuses::canonical_sender_jid(a, &self.lid_pn_cache, &jid_str))
                    .unwrap_or(jid_str);
                self.avatar_manager.invalidate(&canonical, update.removed);
                if update.removed {
                    self.emit(Event::AvatarReady {
                        jid: canonical,
                        path: None,
                    });
                }
            }
            E::CallLogSync(sync) => {
                let peer = sync.call_creator_jid.to_non_ad_string();
                let from_me = sync.from_me;
                log::info!("call log sync received: id={} from_me={from_me}", sync.call_id);
                self.persist_call_summary(&sync.call_id, &peer, from_me, CallStatus::Ended);
            }
            E::CallLogHistory(history) => {
                if let Some(call_id) = history.record.call_id.as_deref() {
                    let peer = history
                        .call_creator_jid
                        .as_ref()
                        .map(|j| j.to_non_ad_string())
                        .unwrap_or_default();
                    let from_me = history.from_me.unwrap_or(false);
                    log::debug!("call log history received: id={call_id} from_me={from_me}");
                    if !peer.is_empty() {
                        self.persist_call_summary(call_id, &peer, from_me, CallStatus::Ended);
                    }
                }
            }
            E::CallEndedElsewhere(call) => {
                log::debug!("call ended elsewhere: id={}", call.call_id);
            }
            E::Messages(batch) => {
                let now = Instant::now();
                for inbound in batch.messages.iter() {
                    // A top-level `<status>` stanza keeps the sender's JID as its chat
                    // (the library's `is_status_stanza` flag says so explicitly). Route
                    // it under the status chat so it is filed as a status, not a DM.
                    let chat_id = if inbound.info.is_status_stanza {
                        STATUS_BROADCAST_JID.to_owned()
                    } else {
                        inbound.info.source.chat.to_non_ad_string()
                    };
                    let sender = inbound.info.source.sender.to_non_ad_string();
                    if let Some(alt) = inbound.info.source.sender_alt.as_ref() {
                        self.cache_lid_pn(&sender, alt);
                    }
                    if let Some(alt) = inbound.info.source.recipient_alt.as_ref() {
                        self.cache_lid_pn(&chat_id, alt);
                    }
                    self.ingest_wa_message(
                        chat_id,
                        sender,
                        inbound.info.id.to_string(),
                        inbound.info.source.is_from_me,
                        inbound.info.timestamp.as_secs() as i64,
                        inbound.info.push_name.to_string(),
                        &inbound.message,
                        now,
                    )
                    .await;
                }
            }
            E::Receipt(receipt) => {
                self.ingest_wa_receipt(receipt);
            }
            E::ChatPresence(presence) => {
                let chat_id = presence.source.chat.to_non_ad_string();
                let sender = presence.source.sender.to_non_ad_string();
                if let Some(alt) = presence.source.sender_alt.as_ref() {
                    self.cache_lid_pn(&sender, alt);
                }
                if let Some(alt) = presence.source.recipient_alt.as_ref() {
                    self.cache_lid_pn(&chat_id, alt);
                }
                if presence.source.is_from_me {
                    return;
                }
                let (composing, recording_audio) = match presence.state {
                    ChatActivity::Typing => (true, false),
                    ChatActivity::RecordingAudio => (false, true),
                    _ => (false, false),
                };
                self.emit_or_buffer(
                    Event::Typing {
                        chat_id,
                        sender,
                        composing,
                        recording_audio,
                    },
                    Instant::now(),
                );
            }
            E::UndecryptableMessage(undecryptable) => {
                let info = &undecryptable.info;
                // Status broadcasts and hidden failures get no placeholder row.
                if info.source.chat.is_status_broadcast()
                    || undecryptable.decrypt_fail_mode == wa_events::DecryptFailMode::Hide
                {
                    return;
                }
                let chat_id = info.source.chat.to_non_ad_string();
                let sender = info.source.sender.to_non_ad_string();
                let msg_id = info.id.to_string();
                let timestamp = info.timestamp.as_secs() as i64;
                let sender_name = if info.push_name.is_empty() {
                    chat_id_fallback_name(&sender)
                } else {
                    info.push_name.to_string()
                };
                let content_json = serde_json::to_string(&Content::Unsupported {
                    hint: "Waiting for this message".to_owned(),
                })
                .unwrap_or_else(|_| "{}".to_owned());
                if let Some(archive) = self.archive.as_ref() {
                    let archived_msg = ArchivedMessage {
                        chat: chat_id.clone(),
                        id: msg_id.clone(),
                        kind: "unsupported".to_owned(),
                        has_media: false,
                        has_link: false,
                        history_order: LIVE_HISTORY_ORDER,
                        timestamp,
                        sender: Some(sender.clone()),
                        sender_name: Some(sender_name.clone()),
                        from_me: info.source.is_from_me,
                        content_json,
                        status: "delivered".to_owned(),
                        quoted_json: None,
                        reactions_json: "[]".to_owned(),
                        mentions_json: "[]".to_owned(),
                        edited: false,
                        forwarded: false,
                        delivered_at: None,
                        read_at: None,
                        ..Default::default()
                    };
                    if let Err(err) = archive.upsert_message(&archived_msg, None, None, None) {
                        log::warn!("failed to persist undecryptable placeholder: {err}");
                    }
                }
                self.emit_message_by_id(&chat_id, &msg_id);
            }
            E::ServerAck(ack) => {
                // A nack means the server rejected the stanza; surface it instead of
                // leaving the message stuck on "sent". Scope by chat when available.
                if ack.class.as_deref() == Some("message") {
                    if let Some(error) = ack.error.as_deref() {
                        log::warn!("server nacked message {}: {error}", ack.id);
                        let chat_opt = ack.from.as_ref().map(|c| c.to_non_ad_string());
                        if let Some(archive) = self.archive.as_ref() {
                            if let Some(ref chat_id) = chat_opt {
                                let _ = archive.conn().execute(
                                    "UPDATE messages SET status = 'failed'
                                     WHERE chat = ?1 AND id = ?2 AND status IN ('pending', 'sent');",
                                    params![chat_id, &ack.id],
                                );
                            } else {
                                let _ = archive.conn().execute(
                                    "UPDATE messages SET status = 'failed'
                                     WHERE id = ?1 AND status IN ('pending', 'sent');",
                                    params![&ack.id],
                                );
                            }
                        }
                        if let Some(ref chat_id) = chat_opt {
                            self.emit_message_by_id(chat_id, &ack.id);
                        }
                    }
                }
            }
            E::PinUpdate(update) => {
                let chat_id = update.jid.to_non_ad_string();
                let pinned = update.action.pinned.unwrap_or(false);
                let at = update.timestamp.as_secs() as i64;
                if let Some(archive) = self.archive.as_ref() {
                    let _ = archive.conn().execute(
                        "UPDATE chats SET pinned = ?2, pinned_at = CASE WHEN ?2 = 1 THEN ?3 ELSE NULL END WHERE id = ?1;",
                        params![&chat_id, pinned as i64, at],
                    );
                }
                self.emit_chat_by_id(&chat_id);
            }
            E::MuteUpdate(update) => {
                let chat_id = update.jid.to_non_ad_string();
                let muted = update.action.muted.unwrap_or(false);
                let until = if muted {
                    // `mute_end_timestamp` is milliseconds; the chats table stores seconds.
                    let ms = update.action.mute_end_timestamp.unwrap_or(0);
                    if ms > 100_000_000_000 { ms / 1000 } else { ms.max(0) }
                } else {
                    0
                };
                if let Some(archive) = self.archive.as_ref() {
                    let _ = archive.conn().execute(
                        "UPDATE chats SET muted_until = ?2 WHERE id = ?1;",
                        params![&chat_id, until],
                    );
                }
                self.emit_chat_by_id(&chat_id);
            }
            E::ArchiveUpdate(update) => {
                let chat_id = update.jid.to_non_ad_string();
                let archived = update.action.archived.unwrap_or(false);
                if let Some(archive) = self.archive.as_ref() {
                    let _ = archive.conn().execute(
                        "UPDATE chats SET archived = ?2 WHERE id = ?1;",
                        params![&chat_id, archived as i64],
                    );
                }
                self.emit_chat_by_id(&chat_id);
            }
            E::LockChatUpdate(update) => {
                let chat_id = update.jid.to_non_ad_string();
                let locked = update.action.locked.unwrap_or(false);
                if let Some(archive) = self.archive.as_ref() {
                    let _ = archive.conn().execute(
                        "UPDATE chats SET locked = ?2 WHERE id = ?1;",
                        params![&chat_id, locked as i64],
                    );
                }
                self.emit_chat_by_id(&chat_id);
            }
            E::MarkChatAsReadUpdate(update) => {
                let chat_id = update.jid.to_non_ad_string();
                let read = update.action.read.unwrap_or(true);
                if let Some(archive) = self.archive.as_ref() {
                    if read {
                        let _ = archive.conn().execute(
                            "UPDATE chats SET unread = 0, marked_unread = 0 WHERE id = ?1;",
                            params![&chat_id],
                        );
                    } else {
                        let _ = archive.conn().execute(
                            "UPDATE chats SET marked_unread = 1 WHERE id = ?1;",
                            params![&chat_id],
                        );
                    }
                }
                self.emit_chat_by_id(&chat_id);
            }
            E::StarUpdate(update) => {
                let chat_id = update.chat_jid.to_non_ad_string();
                let starred = update.action.starred.unwrap_or(false);
                let at = update.timestamp.as_secs() as i64;
                if let Some(archive) = self.archive.as_ref() {
                    if starred {
                        let _ = archive.conn().execute(
                            "INSERT INTO stars (chat, id, starred_at) VALUES (?1, ?2, ?3)
                             ON CONFLICT(chat, id) DO UPDATE SET starred_at = excluded.starred_at;",
                            params![&chat_id, &update.message_id, at],
                        );
                    } else {
                        let _ = archive.conn().execute(
                            "DELETE FROM stars WHERE chat = ?1 AND id = ?2;",
                            params![&chat_id, &update.message_id],
                        );
                    }
                }
                self.emit_message_by_id(&chat_id, &update.message_id);
            }
            E::FavoritesUpdate(update) => {
                let at = update.timestamp.as_secs() as i64;
                if let Some(archive) = self.archive.as_ref() {
                    let _ = archive.conn().execute("DELETE FROM favorites;", []);
                    for (position, favorite) in update.action.favorites.iter().enumerate() {
                        let Some(id) = favorite.id.as_deref() else {
                            continue;
                        };
                        let _ = archive.conn().execute(
                            "INSERT INTO favorites (chat, position, updated_at)
                             VALUES (?1, ?2, ?3)
                             ON CONFLICT(chat) DO UPDATE SET
                                 position = excluded.position,
                                 updated_at = excluded.updated_at;",
                            params![id, position as i64, at],
                        );
                    }
                }
                self.handle_load_chats(false, false, 0, 50).await;
            }
            E::Presence(presence) => {
                log::debug!(
                    "presence update from {}: {:?}",
                    presence.from.to_non_ad_string(),
                    presence.status
                );
            }
            E::PairingCodeRefresh(refresh) => {
                if refresh.force_manual {
                    self.current_pair_code = None;
                }
            }
            E::PairError(error) => {
                self.emit(Event::ErrorToast {
                    message: format!("Pairing failed: {}", error.error),
                });
            }
            E::ContactUpdated(updated) => {
                let contact_id = updated.jid.to_non_ad_string();
                let mut refreshed = false;
                if let Some(archive) = self.archive.as_ref() {
                    if let Some(name) = archive.contact_name(&contact_id).ok().flatten() {
                        let _ = archive.conn().execute(
                            "UPDATE chats SET title = ?2 WHERE id = ?1 AND title != ?2;",
                            params![&contact_id, &name],
                        );
                        refreshed = true;
                    }
                }
                if refreshed && !self.events_hidden {
                    self.emit_chat_by_id(&contact_id);
                    self.handle_load_statuses().await;
                }
            }
            E::ContactNumberChanged(changed) => {
                let old_id = changed.old_jid.to_non_ad_string();
                let new_id = changed.new_jid.to_non_ad_string();
                log::info!("contact number changed: {old_id} -> {new_id}");
                if let Some(archive) = self.archive.as_ref() {
                    let old_name = archive.contact_name(&old_id).ok().flatten();
                    if let Some(name) = old_name {
                        let now_unix = now_unix_secs();
                        let _ = archive.conn().execute(
                            "INSERT INTO contacts (id, display_name, updated_at)
                             VALUES (?1, ?2, ?3)
                             ON CONFLICT(id) DO UPDATE SET
                                 display_name = COALESCE(NULLIF(contacts.display_name, ''), excluded.display_name),
                                 updated_at   = excluded.updated_at;",
                            params![&new_id, &name, now_unix],
                        );
                        let _ = archive.conn().execute(
                            "UPDATE chats SET title = ?2 WHERE id = ?1 AND (title = '' OR title = id);",
                            params![&new_id, &name],
                        );
                    }
                }
                if !self.events_hidden {
                    self.emit_chat_by_id(&new_id);
                    self.handle_load_statuses().await;
                }
            }
            E::FullHistorySyncOnDemandResponse(response) => {
                log::info!(
                    "on-demand history response: request={:?} code={:?}",
                    response.request_id,
                    response.response_code
                );
            }
            E::ContactRemoved(removed) => {
                let contact_id = removed.jid.to_non_ad_string();
                let mut changed = false;
                if let Some(archive) = self.archive.as_ref() {
                    // Preserve `push_name`, clear saved `display_name` & `verified_name`.
                    let _ = archive.conn().execute(
                        "UPDATE contacts SET display_name = NULL, verified_name = NULL, updated_at = ?2
                         WHERE id = ?1;",
                        params![&contact_id, now_unix_secs()],
                    );
                    let fallback = archive
                        .contact_name(&contact_id)
                        .ok()
                        .flatten()
                        .or_else(|| statuses::format_e164_display(&contact_id))
                        .unwrap_or_else(|| chat_id_fallback_name(&contact_id));
                    let _ = archive.conn().execute(
                        "UPDATE chats SET title = ?2 WHERE id = ?1;",
                        params![&contact_id, &fallback],
                    );
                    changed = true;
                }
                if changed && !self.events_hidden {
                    self.emit_chat_by_id(&contact_id);
                    self.handle_load_statuses().await;
                }
            }
            E::HistorySync(lazy) => {
                let sync_type = u32::try_from(lazy.sync_type()).unwrap_or(u32::MAX);
                let progress = lazy.progress().map(|p| p.min(100) as u8).unwrap_or(0);
                // Only update the syncing banner for chat-history sync types.
                if loads_chat_history(sync_type) {
                    self.emit_or_buffer(
                        Event::SyncProgress {
                            percent: progress,
                            chats_done: self.history_chats_done,
                            chats_total: self.history_chats_done,
                            stage: "history_sync".to_owned(),
                        },
                        Instant::now(),
                    );
                }
                // Parse ALL sync types (including PUSH_NAME, INITIAL_STATUS_V3, NON_BLOCKING_DATA, ON_DEMAND).
                let compressed = lazy.compressed_bytes().clone();
                let internal_tx = self.internal_tx.clone();
                let sem = Arc::clone(&self.history_parse_sem);
                tokio::spawn(async move {
                    let _permit = match sem.acquire_owned().await {
                        Ok(p) => p,
                        Err(_) => return,
                    };
                    let result = tokio::task::spawn_blocking(move || {
                        parse_history_chunk(&compressed)
                    })
                    .await
                    .map_err(|err| format!("history parse task panicked: {err}"))
                    .and_then(|res| res);
                    let _ = internal_tx.send(WorkerInternal::HistoryParsed {
                        sync_type,
                        progress,
                        chunk: result,
                    });
                });
            }
            _ => {}
        }
    }

    fn cache_lid_pn(&mut self, lid_id: &str, alt: &Jid) {
        if !lid_id.ends_with("@lid") {
            return;
        }
        let alt_str = alt.to_non_ad_string();
        if alt_str.ends_with("@s.whatsapp.net") {
            let pn_digits = chat_id_fallback_name(&alt_str);
            if !pn_digits.is_empty() && pn_digits.bytes().all(|b| b.is_ascii_digit()) {
                self.lid_pn_cache
                    .insert(lid_id.to_owned(), format!("+{pn_digits}"));
            }
        }
    }

    fn schedule_pairing_retry(&mut self, context: &str) {
        if self.pairing_retry_attempts >= MAX_PAIRING_RETRIES {
            log::warn!(
                "{context}: exhausted {MAX_PAIRING_RETRIES} automatic pairing retries"
            );
            self.current_qr = None;
            self.current_pair_code = None;
            self.pairing_phone = None;
            self.link_status = LinkStatus::Pairing;
            self.emit(Event::ErrorToast {
                message: format!(
                    "{context}. Retry limit reached; please start pairing again."
                ),
            });
            self.emit(Event::LinkStatus {
                status: ModelLinkStatus::Unlinked {
                    qr: None,
                    pair_code: None,
                    pairing_phone: None,
                },
            });
            return;
        }
        self.pairing_retry_attempts = self.pairing_retry_attempts.saturating_add(1);
        let backoff = Duration::from_secs(2u64.saturating_pow(self.pairing_retry_attempts.min(5)));
        log::info!(
            "{context}: scheduling pairing retry {}/{MAX_PAIRING_RETRIES} in {backoff:?}",
            self.pairing_retry_attempts
        );
        let internal_tx = self.internal_tx.clone();
        tokio::spawn(async move {
            tokio::time::sleep(backoff).await;
            let _ = internal_tx.send(WorkerInternal::RetryPairing);
        });
    }

    /// Processes completions from spawned async tasks and blocking history decompression.
    async fn handle_internal(&mut self, msg: WorkerInternal) {
        match msg {
            WorkerInternal::SendResult {
                chat_id,
                message_id,
                error,
            } => {
                let now_unix = now_unix_secs();
                let (new_status, db_status) = match &error {
                    None => {
                        if let Some(archive) = self.archive.as_ref() {
                            let _ = outbox::mark_sent_and_remove(archive.conn(), &message_id);
                            let _ = archive.conn().execute(
                                "UPDATE messages
                                 SET status = CASE
                                     WHEN status IN ('delivered', 'read', 'played') THEN status
                                     ELSE 'sent'
                                 END
                                 WHERE chat = ?1 AND id = ?2;",
                                params![&chat_id, &message_id],
                            );
                        }
                        (Delivery::Sent, "sent")
                    }
                    Some(err) => {
                        if let Some(archive) = self.archive.as_ref() {
                            let _ = outbox::mark_attempt_failed(
                                archive.conn(),
                                &message_id,
                                now_unix,
                                err,
                            );
                            let _ = archive.conn().execute(
                                "UPDATE messages
                                 SET status = CASE
                                     WHEN status IN ('sent', 'delivered', 'read', 'played') THEN status
                                     ELSE 'failed'
                                 END
                                 WHERE chat = ?1 AND id = ?2;",
                                params![&chat_id, &message_id],
                            );
                        }
                        self.emit(Event::ErrorToast {
                            message: format!("Failed to send message: {err}"),
                        });
                        (Delivery::Failed, "failed")
                    }
                };
                let mut updated_chat = false;
                if let Some(archive) = self.archive.as_ref() {
                    let latest_msg_id: Option<String> = archive
                        .conn()
                        .query_row(
                            "SELECT id FROM messages WHERE chat = ?1
                             ORDER BY timestamp DESC, history_order DESC, rowid DESC LIMIT 1;",
                            params![&chat_id],
                            |r| r.get(0),
                        )
                        .optional()
                        .ok()
                        .flatten();
                    if latest_msg_id.as_deref() == Some(message_id.as_str()) {
                        let _ = archive.conn().execute(
                            "UPDATE chats
                             SET last_status = CASE
                                 WHEN last_status IN ('delivered', 'read', 'played') THEN last_status
                                 WHEN last_status = 'sent' AND ?2 = 'failed' THEN last_status
                                 ELSE ?2
                             END
                             WHERE id = ?1;",
                            params![&chat_id, db_status],
                        );
                        updated_chat = true;
                    }
                }
                self.emit(Event::Receipts {
                    chat_id: chat_id.clone(),
                    message_ids: vec![message_id],
                    status: new_status,
                });
                if updated_chat && !self.events_hidden {
                    self.emit_chat_by_id(&chat_id);
                }
            }
            WorkerInternal::PairCodeResult { result } => {
                self.pairing_code_in_flight = false;
                match result {
                    Ok(code) => {
                        // Never log raw pairing codes.
                        self.current_pair_code = Some(code.clone());
                        self.link_status = LinkStatus::Pairing;
                        self.emit(Event::PairCode { code });
                        self.emit(Event::LinkStatus {
                            status: self.model_link_status(),
                        });
                    }
                    Err(err) => {
                        self.pairing_phone = None;
                        self.current_pair_code = None;
                        self.emit(Event::ErrorToast {
                            message: format!("Could not link by phone number: {err}"),
                        });
                        self.emit(Event::LinkStatus {
                            status: self.model_link_status(),
                        });
                        if self.current_qr.is_none() {
                            self.schedule_pairing_retry("Phone pairing failed");
                        }
                    }
                }
            }
            WorkerInternal::HistoryParsed {
                sync_type,
                progress,
                chunk,
            } => match chunk {
                Ok(parsed) => {
                    let count = parsed.chats.len();
                    let (persisted, status_events) = self.persist_history_chunk(parsed);
                    self.history_chats_done = self.history_chats_done.saturating_add(count as u32);
                    log::info!(
                        "history sync type={sync_type}: parsed {count} conversations, persisted {persisted} (cumulative={})",
                        self.history_chats_done
                    );
                    let had_statuses = !status_events.is_empty();
                    for status_msg in status_events {
                        self.emit_or_buffer(
                            Event::MessageUpsert {
                                message: status_msg,
                            },
                            Instant::now(),
                        );
                    }
                    if had_statuses && !self.events_hidden {
                        self.handle_load_statuses().await;
                    }
                    if loads_chat_history(sync_type) {
                        self.emit_or_buffer(
                            Event::SyncProgress {
                                percent: progress,
                                chats_done: self.history_chats_done,
                                chats_total: self.history_chats_done,
                                stage: "history_sync".to_owned(),
                            },
                            Instant::now(),
                        );
                    }
                    if persisted > 0 && !self.events_hidden {
                        self.handle_load_chats(false, false, 0, 80).await;
                    }
                }
                Err(err) => {
                    log::warn!("history sync type={sync_type} decompression failed: {err}");
                }
            },
            WorkerInternal::MediaDownloaded {
                chat_id,
                message_id,
                local_path,
                mime,
                error,
            } => {
                self.active_downloads.remove(&message_id);
                if let Some(reason) = error {
                    // `handle_cancel_media` already emitted `cancelled`; avoid double-emit.
                    if reason == "cancelled" {
                        return;
                    }
                    self.emit_or_buffer(Event::MediaFailed { message_id, reason }, Instant::now());
                    return;
                }
                let Some(path) = local_path else {
                    self.emit_or_buffer(
                        Event::MediaFailed {
                            message_id,
                            reason: "media download produced no file".to_owned(),
                        },
                        Instant::now(),
                    );
                    return;
                };
                if let Some(archive) = self.archive.as_ref() {
                    let existing_json: Option<String> = archive
                        .conn()
                        .query_row(
                            "SELECT content_json FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                            params![&chat_id, &message_id],
                            |row| row.get(0),
                        )
                        .optional()
                        .ok()
                        .flatten();
                    if let Some(raw_json) = existing_json {
                        if let Ok(mut content) = serde_json::from_str::<Content>(&raw_json) {
                            if set_content_local_path(&mut content, path.clone()) {
                                if let Ok(updated_json) = serde_json::to_string(&content) {
                                    let _ = archive.conn().execute(
                                        "UPDATE messages SET content_json = ?3 WHERE chat = ?1 AND id = ?2;",
                                        params![&chat_id, &message_id, &updated_json],
                                    );
                                }
                            }
                        }
                    }
                }
                self.emit_or_buffer(
                    Event::MediaReady {
                        message_id: message_id.clone(),
                        local_path: path,
                        mime,
                    },
                    Instant::now(),
                );
                if !self.events_hidden {
                    self.emit_message_by_id(&chat_id, &message_id);
                }
            }
            WorkerInternal::StatusMediaDownloaded {
                message_id,
                local_path,
                mime,
                error,
            } => {
                if let Some(reason) = error {
                    self.emit_or_buffer(Event::MediaFailed { message_id, reason }, Instant::now());
                    return;
                }
                if let Some(path) = local_path {
                    if let Some(archive) = self.archive.as_ref() {
                        let _ = statuses::set_status_local_path_row(archive, &message_id, &path);
                    }
                    self.emit_or_buffer(
                        Event::MediaReady {
                            message_id,
                            local_path: path,
                            mime,
                        },
                        Instant::now(),
                    );
                    self.handle_load_statuses().await;
                }
            }
            WorkerInternal::GroupsListed { result } => match result {
                Ok(overviews) => {
                    let updated = self
                        .archive
                        .as_ref()
                        .map(|a| groups::apply_group_overviews(a, &overviews))
                        .unwrap_or_default();
                    if !updated.is_empty() && !self.events_hidden {
                        log::info!("list_participating updated {} group titles", updated.len());
                        for id in updated.iter().take(40) {
                            self.emit_chat_by_id(id);
                        }
                    }
                    let now = Instant::now();
                    for ov in &overviews {
                        if ov.subject.as_deref().map(str::trim).unwrap_or("").is_empty() {
                            self.group_sync
                                .enqueue(&ov.id.to_non_ad_string(), false, now);
                        }
                    }
                }
                Err(err) => {
                    log::warn!("list_participating failed: {err}");
                }
            },
            WorkerInternal::GroupMetadataFetched { chat_id, result } => {
                let now = Instant::now();
                match result {
                    Ok(meta) => {
                        self.group_sync.on_metadata_result(&chat_id, None, now);
                        let (updated, pairs) = self
                            .archive
                            .as_ref()
                            .map(|a| groups::apply_group_metadata(a, &meta))
                            .unwrap_or((false, Vec::new()));
                        for (lid, pn) in pairs {
                            if let Some(formatted) = statuses::format_e164_display(&pn) {
                                self.lid_pn_cache.insert(lid.clone(), formatted);
                            }
                            let _ = self.early_receipts.rekey(&lid, &pn);
                        }
                        if updated && !self.events_hidden {
                            self.emit_chat_by_id(&chat_id);
                        }
                    }
                    Err(err) => {
                        self.group_sync
                            .on_metadata_result(&chat_id, Some(&err), now);
                    }
                }
            }
            WorkerInternal::ChannelsListed { generation, result } => match result {
                Ok(list) => {
                    let changes = self.channel_state.apply_subscribed(
                        generation,
                        &list,
                        self.archive.as_ref(),
                    );
                    if let Some(avatar_changes) = changes {
                        for (jid, removed) in avatar_changes {
                            self.avatar_manager.invalidate(&jid, removed);
                        }
                        if !self.events_hidden {
                            self.handle_load_channels().await;
                        }
                    }
                }
                Err(err) => {
                    log::warn!("list_subscribed channels failed: {err}");
                }
            },
            WorkerInternal::ChannelMessagesLoaded {
                jid,
                requested,
                result,
            } => match result {
                Ok(items) => {
                    let channel_name = self
                        .archive
                        .as_ref()
                        .and_then(|a| {
                            a.conn()
                                .query_row(
                                    "SELECT title FROM chats WHERE id = ?1 LIMIT 1;",
                                    params![&jid],
                                    |r| r.get::<_, String>(0),
                                )
                                .optional()
                                .ok()
                                .flatten()
                        })
                        .unwrap_or_else(|| "Channel".to_owned());
                    let has_more = items.len() as u32 >= requested;
                    let mut messages: Vec<Message> = items
                        .iter()
                        .map(|item| {
                            channels::newsletter_message_to_model(
                                &jid,
                                &channel_name,
                                item,
                                |proto| {
                                    extract_history_content(proto)
                                        .map(|(c, _, _, _)| c)
                                        .unwrap_or(Content::Unsupported {
                                            hint: String::new(),
                                        })
                                },
                            )
                        })
                        .collect();
                    messages.sort_by_key(|m| (m.timestamp, m.history_order));
                    self.emit(Event::MessagesPage {
                        chat_id: jid,
                        messages,
                        has_more,
                    });
                }
                Err(err) => {
                    log::warn!("channel get_messages failed for {jid}: {err}");
                    self.emit(Event::MessagesPage {
                        chat_id: jid,
                        messages: Vec::new(),
                        has_more: false,
                    });
                }
            },
            WorkerInternal::FirstNamesRecovered { complete } => {
                self.contact_names
                    .on_finished(complete, self.archive.as_ref());
                if complete && !self.events_hidden {
                    self.handle_load_chats(false, false, 0, 80).await;
                    self.handle_load_statuses().await;
                }
            }
            WorkerInternal::StarsRecovered { complete } => {
                if self.star_recovery.on_finished(complete, self.archive.as_ref())
                    && !self.events_hidden
                {
                    self.handle_load_starred(100).await;
                }
            }
            WorkerInternal::AvatarFetched {
                lookup_id,
                jid,
                full,
                path,
                rate_limited,
            } => {
                let now = Instant::now();
                let current = self
                    .avatar_manager
                    .on_fetched(lookup_id, &jid, full, rate_limited, now);
                if current {
                    if let Some(ref p) = path {
                        if let Some(archive) = self.archive.as_ref() {
                            let hash_val = std::path::Path::new(p)
                                .file_stem()
                                .and_then(|s| s.to_str())
                                .unwrap_or("");
                            if !hash_val.is_empty() {
                                let _ = archive.conn().execute(
                                    "UPDATE chats SET avatar_hash = ?2 WHERE id = ?1;",
                                    params![&jid, hash_val],
                                );
                            }
                        }
                        if self.own_jids().iter().any(|j| j.to_string() == jid) {
                            self.own_avatar_path = Some(p.clone());
                            self.emit_account_roster_and_profile();
                        }
                    }
                    self.emit(Event::AvatarReady { jid, path });
                }
            }
            WorkerInternal::ThumbnailLoaded {
                chat_id,
                message_id,
                jpeg_bytes,
            } => {
                self.emit(Event::ThumbnailReady {
                    chat_id,
                    message_id,
                    jpeg_bytes,
                });
            }
            WorkerInternal::ReadSyncFinished { generation, error } => {
                let now = Instant::now();
                match error {
                    None => {
                        self.read_sync.on_success(generation);
                    }
                    Some(err) => {
                        log::debug!("read_sync failed: {err}");
                        self.read_sync.on_failure(generation, now);
                    }
                }
            }
            WorkerInternal::FavoriteSyncFinished { revision, error } => {
                let now = Instant::now();
                match error {
                    None => {
                        let overtaken = self.favorite_sync.on_success(revision);
                        if overtaken {
                            self.pump_read_and_favorite_sync(now);
                        }
                    }
                    Some(err) => {
                        log::debug!("favorite_sync failed: {err}");
                        self.favorite_sync.on_failure(revision, now);
                    }
                }
            }
            WorkerInternal::EditResult {
                chat_id,
                message_id,
                previous_content_json,
                previous_edited,
                edit_id,
                error,
            } => {
                if let Some(err) = error {
                    log::warn!("edit_message_raw failed for {message_id}: {err}");
                    if let Some(archive) = self.archive.as_ref() {
                        let _ = archive.conn().execute(
                            "UPDATE messages SET content_json = ?3, edited = ?4
                             WHERE chat = ?1 AND id = ?2;",
                            params![
                                &chat_id,
                                &message_id,
                                &previous_content_json,
                                previous_edited as i64
                            ],
                        );
                    }
                    self.emit(Event::ErrorToast {
                        message: "Could not edit message".to_owned(),
                    });
                    self.emit_message_by_id(&chat_id, &message_id);
                } else if let (Some(archive), Some(eid)) = (self.archive.as_ref(), edit_id) {
                    let _ = archive.conn().execute(
                        "INSERT INTO edit_ids (chat, edit_id, message_id, edited_at)
                         VALUES (?1, ?2, ?3, ?4)
                         ON CONFLICT(chat, edit_id) DO NOTHING;",
                        params![&chat_id, &eid, &message_id, now_unix_secs()],
                    );
                }
            }
            WorkerInternal::RetryPairing => {
                if self.link_status == LinkStatus::Pairing
                    && self.current_qr.is_none()
                    && self.current_pair_code.is_none()
                    && !self.demo_mode
                    && !self.events_hidden
                    && self.session_db_path.is_some()
                {
                    self.relink_bot().await;
                }
            }
        }
    }

    async fn resolve_lid_pn(&mut self, jid_str: &str) -> Option<String> {
        if !jid_str.ends_with("@lid") {
            return None;
        }
        if let Some(cached) = self.lid_pn_cache.get(jid_str) {
            return Some(cached.clone());
        }
        // Fall back to the persisted `lids` table so a resolved mapping survives a
        // restart instead of the chat reverting to raw LID digits.
        let persisted = self
            .archive
            .as_ref()
            .and_then(|archive| archive.get_lid(jid_str).ok().flatten());
        if let Some(pn) = persisted {
            let digits = chat_id_fallback_name(&pn);
            if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
                let formatted = format!("+{digits}");
                self.lid_pn_cache.insert(jid_str.to_owned(), formatted.clone());
                return Some(formatted);
            }
        }
        let client = self.wa_client.clone()?;
        let jid = parse_jid(jid_str)?;
        if let Ok(Some(entry)) = client.get_lid_pn_entry(&jid).await {
            let pn_str = format!("{}@s.whatsapp.net", entry.phone_number);
            if let Some(archive) = self.archive.as_ref() {
                let _ = archive.put_lid(jid_str, &pn_str);
                let _ = reconcile_lid(archive.conn(), jid_str, &pn_str);
            }
            let _ = self.early_receipts.rekey(jid_str, &pn_str);
            let formatted = statuses::format_e164_display(&pn_str)
                .unwrap_or_else(|| format!("+{}", entry.phone_number));
            self.lid_pn_cache.insert(jid_str.to_owned(), formatted.clone());
            return Some(formatted);
        }
        None
    }

    /// Removes the account's cached media directory on logout so no stale files remain.
    fn clear_media_cache_dir(&self) {
        if let Some(session_path) = self.session_db_path.as_ref() {
            if let Some(account_dir) = session_path.parent() {
                let media_dir = account_dir.join("media");
                let _ = std::fs::remove_dir_all(media_dir);
            }
        }
    }

    /// Handles an address-book contact update event from WhatsApp.
    fn on_contact_update(&mut self, update: &wa_events::ContactUpdate) {
        if let (Some(lid), Some(pn)) = (&update.action.lid_jid, &update.action.pn_jid) {
            if let (Some(lid_jid), Some(pn_jid)) = (parse_jid(lid), parse_jid(pn)) {
                let lid_str = lid_jid.to_non_ad_string();
                self.cache_lid_pn(&lid_str, &pn_jid);
                if let Some(archive) = self.archive.as_ref() {
                    let pn_str = pn_jid.to_non_ad_string();
                    if lid_str.ends_with("@lid") && pn_str.ends_with("@s.whatsapp.net") {
                        let _ = archive.put_lid(&lid_str, &pn_str);
                        let _ = reconcile_lid(archive.conn(), &lid_str, &pn_str);
                    }
                }
            }
        }
        let contact_id = update.jid.to_non_ad_string();
        let display_name = update
            .action
            .full_name
            .as_deref()
            .or(update.action.first_name.as_deref())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        if let (Some(archive), Some(name)) = (self.archive.as_ref(), display_name.as_deref()) {
            let now_unix = now_unix_secs();
            let _ = archive.conn().execute(
                "INSERT INTO contacts (id, display_name, updated_at)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(id) DO UPDATE SET
                     display_name = excluded.display_name,
                     updated_at   = excluded.updated_at;",
                params![&contact_id, name, now_unix],
            );
            let _ = archive.conn().execute(
                "UPDATE chats SET title = ?2
                 WHERE id = ?1 AND (title = '' OR title = id OR title != ?2);",
                params![&contact_id, name],
            );
            if !self.events_hidden {
                self.emit_chat_by_id(&contact_id);
            }
        }
    }

    /// Persists a lightweight call summary row into `messages` with `kind = 'call'`.
    fn persist_call_summary(
        &self,
        call_id: &str,
        peer_jid: &str,
        from_me: bool,
        status: CallStatus,
    ) {
        let Some(archive) = self.archive.as_ref() else {
            return;
        };
        if call_id.is_empty() || peer_jid.is_empty() {
            return;
        }
        let now_unix = now_unix_secs();
        let content = Content::Call {
            video: false,
            status,
            duration_secs: 0,
        };
        let content_json = serde_json::to_string(&content).unwrap_or_else(|_| "{}".to_owned());
        let archived_msg = ArchivedMessage {
            chat: peer_jid.to_owned(),
            id: format!("call-{call_id}"),
            kind: "call".to_owned(),
            has_media: false,
            has_link: false,
            history_order: LIVE_HISTORY_ORDER,
            timestamp: now_unix,
            sender: Some(peer_jid.to_owned()),
            sender_name: Some(if from_me {
                "You".to_owned()
            } else {
                chat_id_fallback_name(peer_jid)
            }),
            from_me,
            content_json,
            status: "delivered".to_owned(),
            quoted_json: None,
            reactions_json: "[]".to_owned(),
            mentions_json: "[]".to_owned(),
            edited: false,
            forwarded: false,
            delivered_at: None,
            read_at: None,
            ..Default::default()
        };
        if let Err(err) = archive.upsert_message(&archived_msg, None, None, None) {
            log::debug!("failed to persist call summary: {err}");
        }
    }

    fn persist_history_chunk(&mut self, parsed: ParsedHistoryChunk) -> (usize, Vec<Message>) {
        let ParsedHistoryChunk {
            chats,
            push_names,
            lid_mappings,
        } = parsed;

        // First populate in-memory LID->PN cache before opening the DB batch borrow.
        for (lid, pn) in &lid_mappings {
            if lid.ends_with("@lid") && pn.ends_with("@s.whatsapp.net") {
                let digits = chat_id_fallback_name(pn);
                if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
                    self.lid_pn_cache.insert(lid.clone(), format!("+{digits}"));
                }
            }
        }
        for chat in &chats {
            if let (Some(lid), Some(pn)) = (chat.lid_jid.as_deref(), chat.pn_jid.as_deref()) {
                if lid.ends_with("@lid") && pn.ends_with("@s.whatsapp.net") {
                    let digits = chat_id_fallback_name(pn);
                    if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
                        self.lid_pn_cache
                            .insert(lid.to_owned(), format!("+{digits}"));
                    }
                }
            }
        }

        let Some(archive) = self.archive.as_ref() else {
            log::debug!("skipping history sync persistence: archive not unlocked");
            return (0, Vec::new());
        };
        let acct = self.account_id.as_str();
        let now_unix = now_unix_secs();

        // Persist LID->PN mappings and reconcile chats before inserting messages.
        for (lid, pn) in &lid_mappings {
            if lid.ends_with("@lid") && pn.ends_with("@s.whatsapp.net") {
                let _ = archive.put_lid(lid, pn);
                let _ = reconcile_lid(archive.conn(), lid, pn);
            }
        }

        if chats.is_empty() && push_names.is_empty() {
            return (0, Vec::new());
        }

        let batch = match archive.begin_batch() {
            Ok(batch) => batch,
            Err(err) => {
                log::warn!("failed to begin history sync batch: {err}");
                return (0, Vec::new());
            }
        };
        let c = batch.conn();

        let mut push_name_map: HashMap<String, String> = HashMap::with_capacity(push_names.len());
        // Persist push names from history remainder into `contacts`.
        for (id, push_name) in &push_names {
            let trimmed = push_name.trim();
            if id.is_empty() || trimmed.is_empty() {
                continue;
            }
            push_name_map.insert(id.clone(), trimmed.to_owned());
            let _ = c.execute(
                "INSERT INTO contacts (id, push_name, updated_at)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(id) DO UPDATE SET
                     push_name  = excluded.push_name,
                     updated_at = excluded.updated_at;",
                params![id, trimmed, now_unix],
            );
        }

        let mut persisted_chats = 0usize;
        let mut status_events = Vec::new();

        for chat in &chats {
            let is_status_broadcast = chat.id == STATUS_BROADCAST_JID;
            let mut last_ts = chat.last_ts;
            let mut newest_msg_ts = i64::MIN;
            let mut last_text = String::new();
            let mut last_sender: Option<String> = None;
            let mut last_from_me = false;
            let mut last_status: Option<&'static str> = None;

            for msg in &chat.messages {
                if archive.is_message_removed(acct, &chat.id, &msg.id) {
                    continue;
                }
                let existing_content_json: Option<String> = c
                    .query_row(
                        "SELECT content_json FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                        params![&chat.id, &msg.id],
                        |row| row.get(0),
                    )
                    .optional()
                    .ok()
                    .flatten();
                let content_json_to_write = existing_content_json
                    .as_deref()
                    .and_then(|old_json| merge_existing_local_path(old_json, &msg.content))
                    .unwrap_or_else(|| msg.content_json.clone());

                let sender_name_to_write = if !msg.from_me && msg.sender.ends_with("@lid") {
                    let fallback = chat_id_fallback_name(&msg.sender);
                    if msg.sender_name.is_empty()
                        || msg.sender_name == msg.sender
                        || msg.sender_name == fallback
                    {
                        self.lid_pn_cache
                            .get(&msg.sender)
                            .cloned()
                            .unwrap_or_else(|| msg.sender_name.clone())
                    } else {
                        msg.sender_name.clone()
                    }
                } else {
                    msg.sender_name.clone()
                };

                if let Err(err) = c.execute(
                    "INSERT INTO messages (
                         chat, id, kind, has_media, has_link, history_order, timestamp,
                         sender, sender_name, from_me, content_json, status, quoted_json,
                         reactions_json, mentions_json, edited, forwarded, delivered_at, read_at
                     ) VALUES (
                         ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                         ?8, ?9, ?10, ?11, ?12, ?13,
                         '[]', '[]', ?14, ?15, NULL, NULL
                     )
                     ON CONFLICT(chat, id) DO UPDATE SET
                         kind          = CASE WHEN messages.edited = 1 AND excluded.edited = 0 THEN messages.kind ELSE excluded.kind END,
                         has_media     = CASE WHEN messages.edited = 1 AND excluded.edited = 0 THEN messages.has_media ELSE excluded.has_media END,
                         has_link      = CASE WHEN messages.edited = 1 AND excluded.edited = 0 THEN messages.has_link ELSE excluded.has_link END,
                         history_order = MIN(messages.history_order, excluded.history_order),
                         timestamp     = excluded.timestamp,
                         sender        = CASE WHEN excluded.sender != '' THEN excluded.sender ELSE messages.sender END,
                         sender_name   = CASE WHEN excluded.sender_name != '' THEN excluded.sender_name ELSE messages.sender_name END,
                         from_me       = excluded.from_me,
                         content_json  = CASE
                             WHEN messages.edited = 1 AND excluded.edited = 0 THEN messages.content_json
                             ELSE excluded.content_json
                         END,
                         quoted_json   = COALESCE(excluded.quoted_json, messages.quoted_json),
                         edited        = MAX(messages.edited, excluded.edited),
                         forwarded     = MAX(messages.forwarded, excluded.forwarded),
                         status        = CASE
                             WHEN excluded.status = 'failed' AND messages.status IN ('pending', 'failed', '') THEN 'failed'
                             WHEN (CASE excluded.status
                                       WHEN 'played' THEN 5
                                       WHEN 'read' THEN 4
                                       WHEN 'delivered' THEN 3
                                       WHEN 'sent' THEN 2
                                       WHEN 'pending' THEN 1
                                       ELSE 0
                                   END)
                                  >=
                                  (CASE messages.status
                                       WHEN 'played' THEN 5
                                       WHEN 'read' THEN 4
                                       WHEN 'delivered' THEN 3
                                       WHEN 'sent' THEN 2
                                       WHEN 'pending' THEN 1
                                       ELSE 0
                                   END)
                             THEN excluded.status
                             ELSE messages.status
                         END;",
                    params![
                        &chat.id,
                        &msg.id,
                        msg.kind,
                        msg.has_media as i64,
                        msg.has_link as i64,
                        msg.history_order,
                        msg.timestamp,
                        &msg.sender,
                        &sender_name_to_write,
                        msg.from_me as i64,
                        &content_json_to_write,
                        msg.status,
                        &msg.quoted_json,
                        msg.edited as i64,
                        msg.forwarded as i64,
                    ],
                ) {
                    log::warn!("history sync message upsert failed: {err}");
                    continue;
                }
                if msg.raw_bytes.is_some() || msg.thumbnail_bytes.is_some() {
                    if let Err(err) = c.execute(
                        "INSERT INTO message_raw (chat, id, raw, thumbnail)
                         VALUES (?1, ?2, ?3, ?4)
                         ON CONFLICT(chat, id) DO UPDATE SET
                             raw       = COALESCE(excluded.raw, message_raw.raw),
                             thumbnail = COALESCE(excluded.thumbnail, message_raw.thumbnail);",
                        params![
                            &chat.id,
                            &msg.id,
                            msg.raw_bytes.as_deref(),
                            msg.thumbnail_bytes.as_deref()
                        ],
                    ) {
                        log::debug!("history sync message_raw upsert failed: {err}");
                    }
                }
                if let Some(body) = msg.fts_body.as_deref() {
                    if !body.is_empty() {
                        if let Err(err) =
                            crate::archive::upsert_fts(c, &chat.id, &msg.id, body)
                        {
                            log::debug!("history sync fts upsert failed: {err}");
                        }
                    }
                }
                if is_status_broadcast {
                    if now_unix.saturating_sub(msg.timestamp) <= STATUS_TTL_SECS {
                        let canonical = statuses::canonical_sender_jid(
                            archive,
                            &self.lid_pn_cache,
                            &msg.sender,
                        );
                        let push_hint = {
                            let s = msg.sender_name.trim();
                            (!s.is_empty()
                                && !s.eq_ignore_ascii_case("unknown")
                                && !s.ends_with("@lid")
                                && !s.ends_with("@s.whatsapp.net"))
                                .then_some(s)
                        };
                        let resolved_name = statuses::resolve_status_sender_name(
                            archive,
                            &canonical,
                            msg.from_me,
                            push_hint,
                            Some(&push_name_map),
                        );
                        let viewed = self
                            .early_receipts
                            .take_read(STATUS_BROADCAST_JID, &msg.id)
                            .is_some()
                            || msg.from_me;
                        let _ = statuses::upsert_status_row(
                            archive,
                            &msg.id,
                            &canonical,
                            &resolved_name,
                            msg.timestamp,
                            msg.from_me,
                            &content_json_to_write,
                            0,
                            viewed,
                            msg.raw_bytes.as_deref(),
                        );
                        status_events.push(Message {
                            id: msg.id.clone(),
                            chat: chat.id.clone(),
                            sender: canonical,
                            sender_name: resolved_name,
                            from_me: msg.from_me,
                            timestamp: msg.timestamp,
                            history_order: msg.history_order,
                            content: msg.content.clone(),
                            status: parse_delivery(Some(msg.status)),
                            quoted: msg
                                .quoted_json
                                .as_deref()
                                .and_then(|s| serde_json::from_str(s).ok()),
                            reactions: Vec::new(),
                            edited: msg.edited,
                            mentions: Vec::new(),
                            forwarded: msg.forwarded,
                            starred: false,
                            pinned: false,
                            has_thumbnail: msg.thumbnail_bytes.is_some(),
                        });
                    }
                }
                if msg.timestamp >= newest_msg_ts {
                    newest_msg_ts = msg.timestamp;
                    last_ts = last_ts.max(msg.timestamp);
                    last_text = msg.preview.clone();
                    last_sender = Some(sender_name_to_write);
                    last_from_me = msg.from_me;
                    last_status = Some(msg.status);
                }
            }

            // Never show `status@broadcast` in the main chat list — UI reads Status updates directly.
            if is_status_broadcast {
                continue;
            }

            let chat_name_to_write = if chat.id.ends_with("@lid") {
                let fallback = chat_id_fallback_name(&chat.id);
                if chat.name.is_empty() || chat.name == chat.id || chat.name == fallback {
                    self.lid_pn_cache
                        .get(&chat.id)
                        .cloned()
                        .unwrap_or_else(|| chat.name.clone())
                } else {
                    chat.name.clone()
                }
            } else {
                chat.name.clone()
            };

            let archived_opt: Option<i64> = chat.archived.map(|v| v as i64);
            let pinned_opt: Option<i64> = chat.pinned.map(|v| v as i64);
            let (muted_set, muted_val): (i64, Option<i64>) = match chat.muted_until {
                Some(val) => (1, val),
                None => (0, None),
            };

            if let Err(err) = c.execute(
                "INSERT INTO chats (
                     id, kind, title, last_text, last_sender, last_from_me, last_status,
                     last_timestamp, unread, archived, pinned, pinned_at, muted_until
                 ) VALUES (
                     ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                     ?8, ?9, COALESCE(?10, 0), COALESCE(?11, 0), ?12, ?13
                 )
                 ON CONFLICT(id) DO UPDATE SET
                     kind           = excluded.kind,
                     title          = CASE
                         WHEN excluded.title != excluded.id AND excluded.title != '' THEN excluded.title
                         ELSE chats.title
                     END,
                     last_text      = CASE
                         WHEN excluded.last_timestamp >= chats.last_timestamp AND excluded.last_text != '' THEN excluded.last_text
                         ELSE chats.last_text
                     END,
                     last_sender    = CASE
                         WHEN excluded.last_timestamp >= chats.last_timestamp AND excluded.last_sender IS NOT NULL THEN excluded.last_sender
                         ELSE chats.last_sender
                     END,
                     last_from_me   = CASE
                         WHEN excluded.last_timestamp >= chats.last_timestamp AND excluded.last_text != '' THEN excluded.last_from_me
                         ELSE chats.last_from_me
                     END,
                     last_status    = CASE
                         WHEN excluded.last_timestamp >= chats.last_timestamp AND excluded.last_status IS NOT NULL THEN excluded.last_status
                         ELSE chats.last_status
                     END,
                     last_timestamp = CASE
                         WHEN excluded.last_text != '' THEN MAX(chats.last_timestamp, excluded.last_timestamp)
                         ELSE chats.last_timestamp
                     END,
                     unread         = MAX(chats.unread, excluded.unread),
                     archived       = COALESCE(?10, chats.archived),
                     pinned         = COALESCE(?11, chats.pinned),
                     pinned_at      = COALESCE(excluded.pinned_at, chats.pinned_at),
                     muted_until    = CASE WHEN ?14 = 1 THEN ?13 ELSE chats.muted_until END;",
                params![
                    &chat.id,
                    chat.kind,
                    &chat_name_to_write,
                    &last_text,
                    &last_sender,
                    last_from_me as i64,
                    last_status,
                    last_ts,
                    chat.unread as i64,
                    archived_opt,
                    pinned_opt,
                    chat.pinned_at,
                    muted_val,
                    muted_set,
                ],
            ) {
                log::warn!("history sync chat upsert failed: {err}");
                continue;
            }
            persisted_chats += 1;
        }

        if let Err(err) = archive.end_batch(batch) {
            log::warn!("failed to commit history sync batch: {err}");
            return (0, Vec::new());
        }
        (persisted_chats, status_events)
    }

    #[allow(clippy::too_many_arguments)]
    async fn ingest_wa_message(
        &mut self,
        chat_id: String,
        sender: String,
        msg_id: String,
        from_me: bool,
        timestamp: i64,
        push_name: String,
        wa_msg: &wa::Message,
        now: Instant,
    ) {
        if let Some(archive) = self.archive.as_ref() {
            if archive.is_message_removed(self.account_id.as_str(), &chat_id, &msg_id) {
                return;
            }
        }

        // Skip protocol/empty/unknown frames cleanly (never emit "Unsupported message").
        let Some((content, kind, has_media, fts_body)) = extract_history_content(wa_msg) else {
            return;
        };

        let sender_name = if from_me {
            "You".to_owned()
        } else if !push_name.trim().is_empty() {
            push_name.trim().to_owned()
        } else if let Some(pn_display) = self.resolve_lid_pn(&sender).await {
            pn_display
        } else {
            chat_id_fallback_name(&sender)
        };

        // Never log message body text.
        let preview = content.preview_text();
        let has_link = fts_body
            .as_deref()
            .map(|t| t.contains("http://") || t.contains("https://"))
            .unwrap_or(false);
        let content_json = serde_json::to_string(&content).unwrap_or_else(|_| "{}".to_owned());
        let raw_bytes = Some(wa_msg.encode_to_vec());
        let base = wa_msg.get_base_message();
        let thumbnail_bytes = thumbnail_of(base);
        let quoted = history_quote(base);
        let quoted_json = quoted.as_ref().and_then(|q| serde_json::to_string(q).ok());
        let forwarded = forwarded_of(base);
        let is_status_broadcast = chat_id == STATUS_BROADCAST_JID;
        let status_expired =
            is_status_broadcast && now_unix_secs().saturating_sub(timestamp) > STATUS_TTL_SECS;
        let db_status = if from_me { "sent" } else { "delivered" };
        let mut content_to_emit = content;

        if let Some(archive) = self.archive.as_ref() {
            let existing_content_json: Option<String> = archive
                .conn()
                .query_row(
                    "SELECT content_json FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&chat_id, &msg_id],
                    |row| row.get(0),
                )
                .optional()
                .ok()
                .flatten();
            let is_new_message = existing_content_json.is_none();
            let preserved_local_path = existing_content_json
                .as_deref()
                .and_then(|old_json| serde_json::from_str::<Content>(old_json).ok())
                .and_then(|old_content| extract_content_local_path(&old_content).map(str::to_owned));
            let final_content_json = if let Some(path) = preserved_local_path {
                if set_content_local_path(&mut content_to_emit, path) {
                    serde_json::to_string(&content_to_emit).unwrap_or(content_json)
                } else {
                    content_json
                }
            } else {
                content_json
            };

            let archived_msg = ArchivedMessage {
                chat: chat_id.clone(),
                id: msg_id.clone(),
                kind: kind.to_owned(),
                has_media,
                has_link,
                history_order: LIVE_HISTORY_ORDER,
                timestamp,
                sender: Some(sender.clone()),
                sender_name: Some(sender_name.clone()),
                from_me,
                content_json: final_content_json,
                status: db_status.to_owned(),
                quoted_json,
                reactions_json: "[]".to_owned(),
                mentions_json: "[]".to_owned(),
                edited: false,
                forwarded,
                delivered_at: None,
                read_at: None,
                ..Default::default()
            };
            if let Err(err) = archive.upsert_message(
                &archived_msg,
                raw_bytes.as_deref(),
                thumbnail_bytes.as_deref(),
                fts_body.as_deref(),
            ) {
                log::warn!("failed to persist inbound message: {err}");
            }
            if !is_status_broadcast {
            let chat_kind = match ChatKind::from_id(&chat_id) {
                ChatKind::Group => "group",
                ChatKind::Broadcast => "broadcast",
                ChatKind::Newsletter => "newsletter",
                ChatKind::Direct => "direct",
            };
                let title_hint = if !from_me && chat_kind == "direct" {
                    sender_name.clone()
                } else {
                    chat_id_fallback_name(&chat_id)
                };
                let unread_delta = if !from_me && is_new_message {
                    1i64
                } else {
                    0i64
                };
                let _ = archive.conn().execute(
                    "INSERT INTO chats (
                         id, kind, title, last_text, last_sender, last_from_me, last_status, last_timestamp, unread
                     ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                     ON CONFLICT(id) DO UPDATE SET
                         title          = CASE
                             WHEN (chats.title = '' OR chats.title = chats.id) AND excluded.title != '' THEN excluded.title
                             ELSE chats.title
                         END,
                         last_text      = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN excluded.last_text ELSE chats.last_text END,
                         last_sender    = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN excluded.last_sender ELSE chats.last_sender END,
                         last_from_me   = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN excluded.last_from_me ELSE chats.last_from_me END,
                         last_status    = CASE WHEN excluded.last_timestamp >= chats.last_timestamp THEN excluded.last_status ELSE chats.last_status END,
                         last_timestamp = MAX(chats.last_timestamp, excluded.last_timestamp),
                         unread         = chats.unread + excluded.unread;",
                    params![
                        &chat_id,
                        chat_kind,
                        &title_hint,
                        &preview,
                        &sender_name,
                        from_me as i64,
                        db_status,
                        timestamp,
                        unread_delta,
                    ],
                );
            }
        }

        if is_status_broadcast {
            if let Some(archive) = self.archive.as_ref() {
                let canonical = statuses::canonical_sender_jid(archive, &self.lid_pn_cache, &sender);
                let push_hint = (!push_name.trim().is_empty()).then_some(push_name.trim());
                let resolved_name = statuses::resolve_status_sender_name(
                    archive, &canonical, from_me, push_hint, None,
                );
                let bg_argb = base
                    .extended_text_message
                    .as_option()
                    .and_then(|t| t.background_argb)
                    .unwrap_or(0);
                let status_json =
                    serde_json::to_string(&content_to_emit).unwrap_or_else(|_| "{}".to_owned());
                let viewed = self
                    .early_receipts
                    .take_read(STATUS_BROADCAST_JID, &msg_id)
                    .is_some()
                    || from_me;
                let _ = statuses::upsert_status_row(
                    archive,
                    &msg_id,
                    &canonical,
                    &resolved_name,
                    timestamp,
                    from_me,
                    &status_json,
                    bg_argb,
                    viewed,
                    raw_bytes.as_deref(),
                );
            }
            if status_expired {
                return;
            }
            if !self.events_hidden {
                self.handle_load_statuses().await;
            }
            return;
        }

        if status_expired {
            return;
        }

        let model_msg = Message {
            id: msg_id,
            chat: chat_id,
            sender,
            sender_name,
            from_me,
            timestamp,
            history_order: LIVE_HISTORY_ORDER,
            content: content_to_emit,
            status: if from_me {
                Delivery::Sent
            } else {
                Delivery::Delivered
            },
            quoted,
            reactions: Vec::new(),
            edited: false,
            mentions: Vec::new(),
            forwarded,
            starred: false,
            pinned: false,
            has_thumbnail: thumbnail_bytes.is_some(),
        };
        self.emit_or_buffer(Event::MessageUpsert { message: model_msg }, now);
    }

    fn ingest_wa_receipt(&mut self, receipt: &wa_events::Receipt) {
        let chat_id = receipt.source.chat.to_non_ad_string();
        if let Some(alt) = receipt.source.sender_alt.as_ref() {
            let sender = receipt.source.sender.to_non_ad_string();
            self.cache_lid_pn(&sender, alt);
        }
        if matches!(
            receipt.r#type,
            ReceiptType::ReadSelf | ReceiptType::PlayedSelf
        ) {
            if let Some(archive) = self.archive.as_ref() {
                let _ = archive.conn().execute(
                    "UPDATE chats SET unread = 0, marked_unread = 0 WHERE id = ?1;",
                    params![&chat_id],
                );
            }
            if !self.events_hidden {
                self.emit_chat_by_id(&chat_id);
            }
            return;
        }
        let (status, db_status) = match receipt.r#type {
            ReceiptType::Delivered | ReceiptType::Inactive => (Delivery::Delivered, "delivered"),
            ReceiptType::Read => (Delivery::Read, "read"),
            ReceiptType::Played => (Delivery::Played, "played"),
            _ => return,
        };
        let now_unix = now_unix_secs();
        let message_ids: Vec<String> = receipt.message_ids.iter().map(ToString::to_string).collect();
        let mut updated_chat = false;
        if let Some(archive) = self.archive.as_ref() {
            for id in &message_ids {
                match status {
                    Delivery::Delivered => {
                        let _ = archive.conn().execute(
                            "UPDATE messages
                             SET status = CASE WHEN status IN ('read', 'played') THEN status ELSE ?3 END,
                                 delivered_at = COALESCE(delivered_at, ?4)
                             WHERE chat = ?1 AND id = ?2;",
                            params![&chat_id, id, db_status, now_unix],
                        );
                    }
                    Delivery::Read | Delivery::Played => {
                        let _ = archive.conn().execute(
                            "UPDATE messages
                             SET status = CASE WHEN status = 'played' AND ?3 = 'read' THEN status ELSE ?3 END,
                                 read_at = COALESCE(read_at, ?4)
                             WHERE chat = ?1 AND id = ?2;",
                            params![&chat_id, id, db_status, now_unix],
                        );
                    }
                    _ => {}
                }
            }
            let latest_msg_id: Option<String> = archive
                .conn()
                .query_row(
                    "SELECT id FROM messages WHERE chat = ?1
                     ORDER BY timestamp DESC, history_order DESC, rowid DESC LIMIT 1;",
                    params![&chat_id],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten();
            if let Some(latest) = latest_msg_id {
                if message_ids.iter().any(|id| id == &latest) {
                    let _ = archive.conn().execute(
                        "UPDATE chats
                         SET last_status = CASE
                             WHEN last_status = 'played' THEN last_status
                             WHEN last_status = 'read' AND ?2 = 'delivered' THEN last_status
                             ELSE ?2
                         END
                         WHERE id = ?1;",
                        params![&chat_id, db_status],
                    );
                    updated_chat = true;
                }
            }
        }
        self.emit_or_buffer(
            Event::Receipts {
                chat_id: chat_id.clone(),
                message_ids,
                status,
            },
            Instant::now(),
        );
        if updated_chat && !self.events_hidden {
            self.emit_chat_by_id(&chat_id);
        }
    }

    fn remaining_lock_backoff_secs(&self, now: Instant) -> u32 {
        let mem = self
            .lock_limiter
            .can_attempt(now)
            .err()
            .map(duration_secs_u32)
            .unwrap_or(0);
        let persisted = self
            .persisted_lock_until
            .map(|until| (until - now_unix_secs()).max(0) as u32)
            .unwrap_or(0);
        mem.max(persisted)
    }

    fn persist_lock_limiter(&mut self, delay: Duration) {
        let failures = self.lock_limiter.failures();
        let locked_until = if delay.is_zero() {
            0i64
        } else {
            now_unix_secs().saturating_add(duration_secs_u32(delay) as i64)
        };
        self.persisted_lock_until = (locked_until > 0).then_some(locked_until);
        if let Some(archive) = self.archive.as_ref() {
            let _ = archive.set_meta(META_LOCK_FAILURES, &failures.to_string());
            let _ = archive.set_meta(META_LOCK_UNTIL, &locked_until.to_string());
        }
    }

    fn emit_chat_by_id(&self, chat_id: &str) {
        let Some(archive) = self.archive.as_ref() else {
            return;
        };
        let row = archive
            .conn()
            .query_row(
                "SELECT id, kind, title, last_text, last_sender, last_from_me, last_status,
                        last_timestamp, unread, marked_unread, archived, pinned, pinned_at,
                        muted_until, favorite, locked, left, read_only, ephemeral_expiration,
                        voice_speed, history_start,
                        unread_mention, group_subject_known, avatar_hash
                 FROM chats WHERE id = ?1 LIMIT 1;",
                params![chat_id],
                |row| {
                    Ok(ArchivedChat {
                        id: row.get(0)?,
                        kind: row.get(1)?,
                        title: row.get(2)?,
                        last_text: row.get(3)?,
                        last_sender: row.get(4)?,
                        last_from_me: row.get::<_, i64>(5)? != 0,
                        last_status: row.get(6)?,
                        last_timestamp: row.get(7)?,
                        unread: row.get(8)?,
                        marked_unread: row.get::<_, i64>(9)? != 0,
                        archived: row.get::<_, i64>(10)? != 0,
                        pinned: row.get::<_, i64>(11)? != 0,
                        pinned_at: row.get(12)?,
                        muted_until: row.get(13)?,
                        favorite: row.get::<_, i64>(14)? != 0,
                        locked: row.get::<_, i64>(15)? != 0,
                        left: row.get::<_, i64>(16)? != 0,
                        read_only: row.get::<_, i64>(17)? != 0,
                        ephemeral_expiration: row.get(18)?,
                        voice_speed: row.get(19)?,
                        history_start: row.get(20)?,
                        unread_mention: row.get::<_, i64>(21)? != 0,
                        group_subject_known: row.get::<_, i64>(22)? != 0,
                        avatar_hash: row.get(23)?,
                    })
                },
            )
            .optional()
            .ok()
            .flatten();
        if let Some(mut archived) = row {
            if archived.last_text.trim() == "Unsupported message" {
                archived.last_text.clear();
            }
            let mut chat = archived_chat_to_model(archived);
            self.enrich_chat_model(archive, &mut chat);
            self.emit(Event::ChatUpsert { chat });
        }
    }

    fn emit_message_by_id(&self, chat_id: &str, message_id: &str) {
        let Some(archive) = self.archive.as_ref() else {
            return;
        };
        let row = archive
            .conn()
            .query_row(
                "SELECT m.chat, m.id, m.kind, m.has_media, m.has_link, m.history_order, m.timestamp,
                        m.sender, m.sender_name, m.from_me, m.content_json, m.local_path, m.status,
                        m.quoted_json, m.reactions_json, m.mentions_json, m.edited, m.forwarded,
                        m.delivered_at, m.read_at,
                        EXISTS(SELECT 1 FROM stars s WHERE s.chat = m.chat AND s.id = m.id) AS starred,
                        EXISTS(SELECT 1 FROM message_pins p WHERE p.chat = m.chat AND p.id = m.id) AS pinned,
                        EXISTS(SELECT 1 FROM message_raw r WHERE r.chat = m.chat AND r.id = m.id AND r.thumbnail IS NOT NULL) AS has_thumbnail
                 FROM messages m WHERE m.chat = ?1 AND m.id = ?2 LIMIT 1;",
                params![chat_id, message_id],
                |row| {
                    Ok(ArchivedMessage {
                        chat: row.get(0)?,
                        id: row.get(1)?,
                        kind: row.get(2)?,
                        has_media: row.get::<_, i64>(3)? != 0,
                        has_link: row.get::<_, i64>(4)? != 0,
                        history_order: row.get(5)?,
                        timestamp: row.get(6)?,
                        sender: row.get(7)?,
                        sender_name: row.get(8)?,
                        from_me: row.get::<_, i64>(9)? != 0,
                        content_json: row.get(10)?,
                        local_path: row.get(11)?,
                        status: row.get(12)?,
                        quoted_json: row.get(13)?,
                        reactions_json: row.get(14)?,
                        mentions_json: row.get(15)?,
                        edited: row.get::<_, i64>(16)? != 0,
                        forwarded: row.get::<_, i64>(17)? != 0,
                        delivered_at: row.get(18)?,
                        read_at: row.get(19)?,
                        starred: row.get::<_, i64>(20)? != 0,
                        pinned: row.get::<_, i64>(21)? != 0,
                        has_thumbnail: row.get::<_, i64>(22)? != 0,
                    })
                },
            )
            .optional()
            .ok()
            .flatten();
        if let Some(archived) = row {
            let message = self.enrich_message_model(archive, archived);
            self.emit(Event::MessageUpsert { message });
        }
    }

    /// Returns a reference to the device props override.
    pub fn device_props(&self) -> &DevicePropsOverride {
        &self.device_props
    }

    /// Returns whether experimental group calling is enabled.
    pub fn experimental_group_calls(&self) -> bool {
        self.config.experimental_group_calls
    }

    /// Returns known self JIDs (`[me_pn, me_lid]`) for avatar and profile lookups.
    fn own_jids(&self) -> Vec<Jid> {
        let mut out = Vec::new();
        if let Some(pn) = self.own_pn.as_deref().and_then(parse_jid) {
            out.push(pn);
        }
        if let Some(lid) = self.own_lid.as_deref().and_then(parse_jid) {
            out.push(lid);
        }
        out
    }

    /// Populates `draft`, `avatar_hash`, and `unread_mention` from the archive.
    fn enrich_chat_model(&self, archive: &Archive, chat: &mut Chat) {
        let conn = archive.conn();
        chat.draft = conn
            .query_row(
                "SELECT text FROM drafts WHERE chat = ?1 LIMIT 1;",
                params![&chat.id],
                |r| r.get::<_, String>(0),
            )
            .optional()
            .ok()
            .flatten()
            .filter(|s| !s.is_empty());
        if let Ok(Some((hash, mention))) = conn
            .query_row(
                "SELECT avatar_hash, unread_mention FROM chats WHERE id = ?1 LIMIT 1;",
                params![&chat.id],
                |r| Ok((r.get::<_, Option<String>>(0)?, r.get::<_, i64>(1)? != 0)),
            )
            .optional()
        {
            chat.avatar_hash = hash.filter(|s| !s.is_empty());
            chat.unread_mention = mention;
        }
    }

    /// Populates `starred`, `pinned`, and `has_thumbnail` from sibling tables.
    fn enrich_message_model(&self, archive: &Archive, row: ArchivedMessage) -> Message {
        let conn = archive.conn();
        let starred: bool = conn
            .query_row(
                "SELECT 1 FROM stars WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                params![&row.chat, &row.id],
                |_| Ok(true),
            )
            .optional()
            .ok()
            .flatten()
            .unwrap_or(false);
        let pinned: bool = conn
            .query_row(
                "SELECT 1 FROM message_pins
                 WHERE chat = ?1 AND id = ?2
                   AND (expires_at IS NULL OR expires_at > ?3)
                 LIMIT 1;",
                params![&row.chat, &row.id, now_unix_secs()],
                |_| Ok(true),
            )
            .optional()
            .ok()
            .flatten()
            .unwrap_or(false);
        let has_thumbnail: bool = conn
            .query_row(
                "SELECT (thumbnail IS NOT NULL AND length(thumbnail) > 0)
                 FROM message_raw WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                params![&row.chat, &row.id],
                |r| Ok(r.get::<_, i64>(0)? != 0),
            )
            .optional()
            .ok()
            .flatten()
            .unwrap_or(false);

        let mut msg = archived_message_to_model(row);
        msg.starred = starred;
        msg.pinned = pinned;
        msg.has_thumbnail = has_thumbnail;
        msg
    }

    fn load_favorite_jids(&self) -> Vec<String> {
        let Some(archive) = self.archive.as_ref() else {
            return Vec::new();
        };
        let Ok(mut stmt) = archive
            .conn()
            .prepare_cached("SELECT id FROM chats WHERE favorite = 1 ORDER BY id;")
        else {
            return Vec::new();
        };
        stmt.query_map([], |r| r.get::<_, String>(0))
            .ok()
            .map(|rows| rows.flatten().collect())
            .unwrap_or_default()
    }

    fn pump_read_and_favorite_sync(&mut self, now: Instant) {
        if self.demo_mode || self.link_status != LinkStatus::Connected {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        if let Some(op) = self.read_sync.poll_next(now) {
            if let Some(jid) = parse_jid(&op.entry.jid) {
                let c = client.clone();
                let tx = self.internal_tx.clone();
                let generation = op.entry.generation;
                let read = op.entry.read;
                tokio::spawn(async move {
                    let error = c
                        .chat_actions()
                        .mark_chat_as_read(&jid, read, None)
                        .await
                        .err()
                        .map(|e| e.to_string());
                    let _ = tx.send(WorkerInternal::ReadSyncFinished { generation, error });
                });
            } else {
                self.read_sync.on_success(op.entry.generation);
            }
        }
        if let Some(snap) = self.favorite_sync.poll_next(now) {
            let revision = snap.revision;
            let _jids = snap.jids;
            // Favorite list app-state snapshot sync placeholder completion.
            self.favorite_sync.on_success(revision);
        }
    }

    fn emit_account_roster_and_profile(&self) {
        let phone = self.own_phone.clone().unwrap_or_default();
        let name = self
            .own_name
            .clone()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| {
                if !phone.is_empty() {
                    phone.clone()
                } else {
                    "FerrousTV".to_owned()
                }
            });
        let initials: String = name
            .split_whitespace()
            .filter_map(|w| w.chars().next())
            .take(2)
            .collect::<String>()
            .to_uppercase();
        self.emit(Event::AccountRoster {
            accounts: vec![AccountSummary {
                id: self.account_id.clone(),
                slot: 0,
                label: name.clone(),
                phone: (!phone.is_empty()).then_some(phone.clone()),
                link_status: self.model_link_status(),
                active: true,
            }],
        });
        self.emit(Event::ProfileUpdated {
            profile: ProfileSummary {
                name,
                phone,
                initials: if initials.is_empty() {
                    "FT".to_owned()
                } else {
                    initials
                },
                avatar_path: self.own_avatar_path.clone(),
            },
        });
    }

    pub async fn handle_load_channels(&mut self) {
        let Some(archive) = self.archive.as_ref() else {
            self.emit(Event::ChannelsList {
                channels: Vec::new(),
            });
            return;
        };
        let rows = archive.list_channels(100).unwrap_or_default();
        let list: Vec<Chat> = rows
            .into_iter()
            .map(|r| {
                let mut chat = archived_chat_to_model(r);
                self.enrich_chat_model(archive, &mut chat);
                channels::channel_chat_fallback(chat)
            })
            .collect();
        self.emit(Event::ChannelsList { channels: list });
    }

    pub async fn handle_load_channel_messages(
        &mut self,
        jid: String,
        count: u32,
        before_server_id: Option<u64>,
    ) {
        let Some(client) = self.wa_client.clone() else {
            self.emit(Event::MessagesPage {
                chat_id: jid,
                messages: Vec::new(),
                has_more: false,
            });
            return;
        };
        channels::spawn_load_channel_messages(
            client,
            jid,
            count,
            before_server_id,
            self.internal_tx.clone(),
        );
    }

    pub async fn handle_channel_mute(&mut self, jid_str: String, muted: bool) {
        if let Some(archive) = self.archive.as_ref() {
            let val: Option<i64> = muted.then_some(i64::MAX);
            let _ = archive.conn().execute(
                "UPDATE chats SET muted_until = ?2 WHERE id = ?1;",
                params![&jid_str, val],
            );
            self.emit_chat_by_id(&jid_str);
        }
        if self.demo_mode {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let Some(jid) = parse_jid(&jid_str) else {
            return;
        };
        tokio::spawn(async move {
            if let Err(err) = client.newsletter().set_admin_mute(&jid, muted).await {
                log::warn!("channel set_admin_mute failed for {jid_str}: {err}");
            }
        });
    }

    pub async fn handle_channel_leave(&mut self, jid_str: String) {
        if !self.demo_mode {
            if let (Some(client), Some(jid)) = (self.wa_client.clone(), parse_jid(&jid_str)) {
                if let Err(err) = client.newsletter().leave(&jid).await {
                    log::warn!("channel leave failed for {jid_str}: {err}");
                    self.emit(Event::ErrorToast {
                        message: "Could not unfollow channel".to_owned(),
                    });
                    return;
                }
            }
        }
        if let Some(archive) = self.archive.as_ref() {
            let _ = archive
                .conn()
                .execute("DELETE FROM chats WHERE id = ?1;", params![&jid_str]);
        }
        self.emit(Event::ChatRemoved { chat_id: jid_str });
    }

    pub async fn handle_load_statuses(&mut self) {
        let Some(archive) = self.archive.as_ref() else {
            self.emit(Event::StatusesUpdated {
                statuses: Vec::new(),
            });
            return;
        };
        let now_unix = now_unix_secs();
        let _ = statuses::prune_expired_statuses(archive, now_unix);
        let list = statuses::list_active_statuses(archive, &self.lid_pn_cache, now_unix);
        self.emit(Event::StatusesUpdated { statuses: list });
    }

    pub async fn handle_mark_status_viewed(
        &mut self,
        sender: String,
        message_ids: Vec<String>,
    ) {
        if message_ids.is_empty() {
            return;
        }
        if let Some(archive) = self.archive.as_ref() {
            let _ = statuses::mark_statuses_viewed_rows(archive, &message_ids);
        }
        self.handle_load_statuses().await;
        if self.demo_mode {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let Some(sender_jid) = parse_jid(&sender) else {
            return;
        };
        let Some(status_jid) = parse_jid(STATUS_BROADCAST_JID) else {
            return;
        };
        tokio::spawn(async move {
            let id_refs: Vec<&str> = message_ids.iter().map(String::as_str).collect();
            if !id_refs.is_empty() {
                if let Err(err) = client
                    .mark_as_read(&status_jid, Some(&sender_jid), &id_refs)
                    .await
                {
                    log::debug!("status mark_as_read failed: {err}");
                }
            }
        });
    }

    pub async fn handle_download_status_media(&mut self, message_id: String) {
        let Some(client) = self.wa_client.clone() else {
            self.emit(Event::MediaFailed {
                message_id,
                reason: "Not connected to WhatsApp".to_owned(),
            });
            return;
        };
        let raw_opt = self
            .archive
            .as_ref()
            .and_then(|a| statuses::get_status_raw(a, &message_id));
        let Some((sender, raw_bytes)) = raw_opt else {
            self.emit(Event::MediaFailed {
                message_id,
                reason: "status media not available".to_owned(),
            });
            return;
        };
        let Ok(proto) = wa::Message::decode(&mut raw_bytes.as_slice()) else {
            self.emit(Event::MediaFailed {
                message_id,
                reason: "could not decode status media".to_owned(),
            });
            return;
        };
        let Some((downloadable, mime, ext)) = extract_downloadable(&proto) else {
            self.emit(Event::MediaFailed {
                message_id,
                reason: "status has no downloadable media".to_owned(),
            });
            return;
        };
        let max_bytes = download_limit_for_mime(&mime);
        let media_dir = PathBuf::from(&self.config.data_dir)
            .join("accounts")
            .join(self.account_id.as_str())
            .join("media");
        let file_name = scoped_media_filename(&sender, &message_id, ext);
        let dest_path = media_dir.join(file_name);
        let tmp_path = PathBuf::from(format!("{}.tmp", dest_path.to_string_lossy()));
        let dest_str = dest_path.to_string_lossy().into_owned();
        let tx = self.internal_tx.clone();
        tokio::spawn(async move {
            let tmp_create = tmp_path.clone();
            let dir_create = media_dir.clone();
            let file_res = tokio::task::spawn_blocking(move || -> io::Result<std::fs::File> {
                std::fs::create_dir_all(&dir_create)?;
                std::fs::File::create(&tmp_create)
            })
            .await;
            let Ok(Ok(file)) = file_res else {
                let _ = tx.send(WorkerInternal::StatusMediaDownloaded {
                    message_id,
                    local_path: None,
                    mime,
                    error: Some("could not create status media file".to_owned()),
                });
                return;
            };
            let writer = LimitedWriter::new(file, max_bytes);
            match client
                .download_to_writer(downloadable.as_ref(), writer, Default::default())
                .await
            {
                Ok(writer) => {
                    let src = tmp_path.clone();
                    let dst = dest_path.clone();
                    let committed = tokio::task::spawn_blocking(move || -> io::Result<()> {
                        let f = writer.into_inner();
                        f.sync_all()?;
                        drop(f);
                        std::fs::rename(&src, &dst)?;
                        Ok(())
                    })
                    .await;
                    match committed {
                        Ok(Ok(())) => {
                            let _ = tx.send(WorkerInternal::StatusMediaDownloaded {
                                message_id,
                                local_path: Some(dest_str),
                                mime,
                                error: None,
                            });
                        }
                        _ => {
                            let _ = std::fs::remove_file(&tmp_path);
                            let _ = tx.send(WorkerInternal::StatusMediaDownloaded {
                                message_id,
                                local_path: None,
                                mime,
                                error: Some("could not finalize status media file".to_owned()),
                            });
                        }
                    }
                }
                Err(err) => {
                    let _ = std::fs::remove_file(&tmp_path);
                    let _ = tx.send(WorkerInternal::StatusMediaDownloaded {
                        message_id,
                        local_path: None,
                        mime,
                        error: Some(err.to_string()),
                    });
                }
            }
        });
    }

    pub async fn handle_load_starred(&mut self, limit: u32) {
        let Some(archive) = self.archive.as_ref() else {
            self.emit(Event::StarredList {
                messages: Vec::new(),
            });
            return;
        };
        let cap = limit.clamp(1, 200) as i64;
        let Ok(mut stmt) = archive.conn().prepare_cached(
            "SELECT m.chat, m.id, m.kind, m.has_media, m.has_link, m.history_order, m.timestamp,
                    m.sender, m.sender_name, m.from_me, m.content_json, m.local_path, m.status,
                    m.quoted_json, m.reactions_json, m.mentions_json, m.edited, m.forwarded,
                    m.delivered_at, m.read_at,
                    1 AS starred,
                    EXISTS(SELECT 1 FROM message_pins p WHERE p.chat = m.chat AND p.id = m.id) AS pinned,
                    EXISTS(SELECT 1 FROM message_raw r WHERE r.chat = m.chat AND r.id = m.id AND r.thumbnail IS NOT NULL) AS has_thumbnail
             FROM stars s
             JOIN messages m ON m.chat = s.chat AND m.id = s.id
             ORDER BY s.starred_at DESC
             LIMIT ?1;",
        ) else {
            self.emit(Event::StarredList {
                messages: Vec::new(),
            });
            return;
        };
        let rows: Vec<ArchivedMessage> = stmt
            .query_map(params![cap], |row| {
                Ok(ArchivedMessage {
                    chat: row.get(0)?,
                    id: row.get(1)?,
                    kind: row.get(2)?,
                    has_media: row.get::<_, i64>(3)? != 0,
                    has_link: row.get::<_, i64>(4)? != 0,
                    history_order: row.get(5)?,
                    timestamp: row.get(6)?,
                    sender: row.get(7)?,
                    sender_name: row.get(8)?,
                    from_me: row.get::<_, i64>(9)? != 0,
                    content_json: row.get(10)?,
                    local_path: row.get(11)?,
                    status: row.get(12)?,
                    quoted_json: row.get(13)?,
                    reactions_json: row.get(14)?,
                    mentions_json: row.get(15)?,
                    edited: row.get::<_, i64>(16)? != 0,
                    forwarded: row.get::<_, i64>(17)? != 0,
                    delivered_at: row.get(18)?,
                    read_at: row.get(19)?,
                    starred: row.get::<_, i64>(20)? != 0,
                    pinned: row.get::<_, i64>(21)? != 0,
                    has_thumbnail: row.get::<_, i64>(22)? != 0,
                })
            })
            .ok()
            .map(|r| r.flatten().collect())
            .unwrap_or_default();
        let messages = rows
            .into_iter()
            .map(|r| self.enrich_message_model(archive, r))
            .collect();
        self.emit(Event::StarredList { messages });
    }

    pub async fn handle_load_call_history(&mut self, missed_only: bool, limit: u32) {
        let Some(archive) = self.archive.as_ref() else {
            self.emit(Event::CallHistory {
                entries: Vec::new(),
            });
            return;
        };
        let rows = archive.list_calls(limit.clamp(1, 200) as usize).unwrap_or_default();
        let entries: Vec<CallLogEntry> = rows
            .into_iter()
            .filter_map(|row| {
                let content: Content = serde_json::from_str(&row.content_json).ok()?;
                let Content::Call {
                    video,
                    status,
                    duration_secs,
                } = content
                else {
                    return None;
                };
                if missed_only && status != CallStatus::Missed {
                    return None;
                }
                let peer_jid = row.sender.unwrap_or_else(|| row.chat.clone());
                let peer_name = archive
                    .contact_name(&peer_jid)
                    .ok()
                    .flatten()
                    .or_else(|| statuses::format_e164_display(&peer_jid))
                    .unwrap_or_else(|| chat_id_fallback_name(&peer_jid));
                Some(CallLogEntry {
                    id: row.id,
                    peer_jid,
                    peer_name,
                    timestamp: row.timestamp,
                    video,
                    incoming: !row.from_me,
                    status,
                    duration_secs,
                })
            })
            .collect();
        self.emit(Event::CallHistory { entries });
    }

    pub async fn handle_fetch_thumbnail(&mut self, chat_id: String, message_id: String) {
        let bytes_opt: Option<Vec<u8>> = self.archive.as_ref().and_then(|archive| {
            archive
                .conn()
                .query_row(
                    "SELECT thumbnail FROM message_raw WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&chat_id, &message_id],
                    |r| r.get::<_, Option<Vec<u8>>>(0),
                )
                .optional()
                .ok()
                .flatten()
                .flatten()
        });
        let Some(jpeg_bytes) = bytes_opt.filter(|b| !b.is_empty()) else {
            return;
        };
        let tx = self.internal_tx.clone();
        let _ = tokio::task::spawn_blocking(move || {
            let _ = tx.send(WorkerInternal::ThumbnailLoaded {
                chat_id,
                message_id,
                jpeg_bytes,
            });
        });
    }

    pub async fn handle_fetch_avatar(&mut self, jid: String, full: bool) {
        let (cached, due) = self.avatar_manager.lookup_cached(&jid, full, false);
        if let Some(path) = cached {
            self.emit(Event::AvatarReady {
                jid: jid.clone(),
                path: Some(path.to_string_lossy().into_owned()),
            });
        }
        if due && !self.demo_mode {
            let channel_pic = if jid.ends_with("@newsletter") {
                self.channel_state.remembered_picture(&jid, false)
            } else {
                None
            };
            self.avatar_manager.enqueue(&jid, full, false, channel_pic);
            if self.link_status == LinkStatus::Connected {
                let self_jids = self.own_jids();
                self.avatar_manager.pump(
                    self.wa_client.clone(),
                    &self_jids,
                    Instant::now(),
                    &self.internal_tx,
                );
            }
        }
    }

    pub async fn handle_set_message_starred(
        &mut self,
        chat_id: String,
        message_id: String,
        starred: bool,
    ) {
        let from_me = if let Some(archive) = self.archive.as_ref() {
            if starred {
                let _ = archive.conn().execute(
                    "INSERT INTO stars (chat, id, starred_at) VALUES (?1, ?2, ?3)
                     ON CONFLICT(chat, id) DO UPDATE SET starred_at = excluded.starred_at;",
                    params![&chat_id, &message_id, now_unix_secs()],
                );
            } else {
                let _ = archive.conn().execute(
                    "DELETE FROM stars WHERE chat = ?1 AND id = ?2;",
                    params![&chat_id, &message_id],
                );
            }
            archive
                .conn()
                .query_row(
                    "SELECT from_me FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&chat_id, &message_id],
                    |r| Ok(r.get::<_, i64>(0)? != 0),
                )
                .optional()
                .ok()
                .flatten()
                .unwrap_or(false)
        } else {
            return;
        };
        self.emit_message_by_id(&chat_id, &message_id);

        if self.demo_mode {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let (Some(jid), Ok(wa_id)) = (parse_jid(&chat_id), MessageId::new(&message_id)) else {
            return;
        };
        tokio::spawn(async move {
            if let Ok(target) = MessageRef::new(&jid, wa_id, None, from_me) {
                let res = if starred {
                    client.chat_actions().star_message(&target).await
                } else {
                    client.chat_actions().unstar_message(&target).await
                };
                if let Err(err) = res {
                    log::debug!("star app-state sync failed: {err}");
                }
            }
        });
    }

    pub async fn handle_set_message_pinned(
        &mut self,
        chat_id: String,
        message_id: String,
        pinned: bool,
        duration_secs: u32,
    ) {
        let now = now_unix_secs();
        if let Some(archive) = self.archive.as_ref() {
            if pinned {
                let expires_at = (duration_secs > 0).then(|| now.saturating_add(i64::from(duration_secs)));
                let _ = archive.conn().execute(
                    "INSERT INTO message_pins (chat, id, pinned_at, expires_at)
                     VALUES (?1, ?2, ?3, ?4)
                     ON CONFLICT(chat, id) DO UPDATE SET
                         pinned_at = excluded.pinned_at,
                         expires_at = excluded.expires_at;",
                    params![&chat_id, &message_id, now, expires_at],
                );
                // Enforce WhatsApp's 3-pin limit per chat by removing oldest beyond 3.
                let _ = archive.conn().execute(
                    "DELETE FROM message_pins
                     WHERE chat = ?1 AND id NOT IN (
                         SELECT id FROM message_pins WHERE chat = ?1
                         ORDER BY pinned_at DESC LIMIT 3
                     );",
                    params![&chat_id],
                );
            } else {
                let _ = archive.conn().execute(
                    "DELETE FROM message_pins WHERE chat = ?1 AND id = ?2;",
                    params![&chat_id, &message_id],
                );
            }
        }
        self.emit_message_by_id(&chat_id, &message_id);
        self.emit(Event::ChatPinResult { unlocked: true });
    }

    pub async fn handle_delete_for_me(&mut self, chat_id: String, message_id: String) {
        let account = self.account_id.as_str().to_owned();
        if let Some(archive) = self.archive.as_ref() {
            let _ = archive.queue_message_removal(&account, &chat_id, &message_id, now_unix_secs(), Some("delete_for_me"));
            let _ = archive.conn().execute(
                "DELETE FROM messages WHERE chat = ?1 AND id = ?2;",
                params![&chat_id, &message_id],
            );
            let _ = archive.confirm_message_removal(&account, &chat_id, &message_id, now_unix_secs());
        }
        self.emit(Event::MessageDeleted {
            chat_id: chat_id.clone(),
            message_id,
        });
        self.emit_chat_by_id(&chat_id);
    }

    pub async fn handle_forward_message(
        &mut self,
        src_chat: String,
        message_id: String,
        dest_chat: String,
    ) {
        let text_opt: Option<String> = self.archive.as_ref().and_then(|archive| {
            archive
                .conn()
                .query_row(
                    "SELECT content_json FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1;",
                    params![&src_chat, &message_id],
                    |r| r.get::<_, String>(0),
                )
                .optional()
                .ok()
                .flatten()
                .and_then(|raw| serde_json::from_str::<Content>(&raw).ok())
                .map(|c| match c {
                    Content::Text { text } => text,
                    other => other.preview_text(),
                })
                .filter(|s| !s.is_empty())
        });
        let Some(text) = text_opt else {
            self.emit(Event::ErrorToast {
                message: "Cannot forward this message yet".to_owned(),
            });
            return;
        };
        self.msg_seq = self.msg_seq.wrapping_add(1);
        let client_msg_id = format!("ftv-{}-{}", now_unix_millis(), self.msg_seq);
        self.handle_send_text_full(dest_chat, client_msg_id, text, None, Vec::new())
            .await;
    }

    /// Sends a manual typing indicator (`chatstate().send_composing/paused`).
    pub async fn handle_send_composing(&mut self, chat_id: String, composing: bool) {
        if self.demo_mode || self.link_status != LinkStatus::Connected {
            return;
        }
        let Some(client) = self.wa_client.clone() else {
            return;
        };
        let Some(jid) = parse_jid(&chat_id) else {
            return;
        };
        tokio::spawn(async move {
            let res = if composing {
                client.chatstate().send_composing(&jid).await
            } else {
                client.chatstate().send_paused(&jid).await
            };
            if let Err(err) = res {
                log::debug!("chatstate send failed: {err}");
            }
        });
    }
}

fn parse_jid(raw: &str) -> Option<Jid> {
    raw.parse().ok()
}

fn non_empty_str(opt: &Option<String>) -> Option<String> {
    opt.as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

fn chat_id_fallback_name(id: &str) -> String {
    if id.ends_with("@g.us") {
        return "Group".to_owned();
    }
    if id.ends_with("@newsletter") {
        return "Channel".to_owned();
    }
    id.split('@')
        .next()
        .filter(|s| !s.is_empty())
        .unwrap_or(id)
        .to_owned()
}

fn safe_media_stem(message_id: &str) -> String {
    let cleaned: String = message_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(80)
        .collect();
    if cleaned.is_empty() {
        "media".to_owned()
    } else {
        cleaned
    }
}

fn scoped_media_filename(chat_id: &str, message_id: &str, ext: &str) -> String {
    let mut input = Vec::with_capacity(chat_id.len() + 1 + message_id.len());
    input.extend_from_slice(chat_id.as_bytes());
    input.push(0);
    input.extend_from_slice(message_id.as_bytes());
    let hash = digest(&SHA256, &input);
    let prefix = hex::encode(&hash.as_ref()[..12]);
    let stem = safe_media_stem(message_id);
    format!("{prefix}_{stem}.{ext}")
}

fn is_download_cancelled(cancelled: &Arc<Mutex<BTreeSet<String>>>, message_id: &str) -> bool {
    cancelled
        .lock()
        .map(|set| set.contains(message_id))
        .unwrap_or(false)
}

fn media_extension_for_mime(mime: &str, fallback: &'static str) -> &'static str {
    let base = mime.split(';').next().unwrap_or("").trim();
    match base {
        "image/jpeg" | "image/jpg" => "jpg",
        "image/png" => "png",
        "image/webp" => "webp",
        "image/gif" => "gif",
        "image/avif" => "avif",
        "video/mp4" | "video/3gpp" => "mp4",
        "video/x-matroska" => "mkv",
        "video/webm" => "webm",
        "video/quicktime" => "mov",
        "audio/ogg" => "ogg",
        "audio/opus" => "opus",
        "audio/wav" | "audio/x-wav" => "wav",
        "audio/mpeg" => "mp3",
        "audio/mp4" | "audio/aac" => "m4a",
        "application/pdf" => "pdf",
        "text/plain" => "txt",
        "text/csv" => "csv",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => "pptx",
        _ if base.starts_with("video/") => "mp4",
        _ if base.starts_with("image/") => "jpg",
        _ if base.starts_with("audio/") => "ogg",
        _ => fallback,
    }
}

fn extract_downloadable(msg: &wa::Message) -> Option<(Box<dyn Downloadable>, String, &'static str)> {
    let base = msg.get_base_message();
    if let Some(image) = base.image_message.as_option() {
        let mime = image.mimetype.clone().unwrap_or_else(|| "image/jpeg".to_owned());
        let ext = media_extension_for_mime(&mime, "jpg");
        return Some((Box::new(image.clone()), mime, ext));
    }
    if let Some(video) = base
        .video_message
        .as_option()
        .or(base.ptv_message.as_option())
    {
        let mime = video.mimetype.clone().unwrap_or_else(|| "video/mp4".to_owned());
        let ext = media_extension_for_mime(&mime, "mp4");
        return Some((Box::new(video.clone()), mime, ext));
    }
    if let Some(audio) = base.audio_message.as_option() {
        let mime = audio.mimetype.clone().unwrap_or_else(|| "audio/ogg".to_owned());
        let ext = media_extension_for_mime(&mime, "ogg");
        return Some((Box::new(audio.clone()), mime, ext));
    }
    if let Some(doc) = base.document_message.as_option() {
        let mime = doc
            .mimetype
            .clone()
            .unwrap_or_else(|| "application/octet-stream".to_owned());
        let ext = media_extension_for_mime(&mime, "bin");
        return Some((Box::new(doc.clone()), mime, ext));
    }
    if let Some(sticker) = base.sticker_message.as_option() {
        let mime = sticker
            .mimetype
            .clone()
            .unwrap_or_else(|| "image/webp".to_owned());
        let ext = media_extension_for_mime(&mime, "webp");
        return Some((Box::new(sticker.clone()), mime, ext));
    }
    None
}

fn set_content_local_path(content: &mut Content, path: String) -> bool {
    match content {
        Content::Image { local_path, .. }
        | Content::Video { local_path, .. }
        | Content::Audio { local_path, .. }
        | Content::Document { local_path, .. }
        | Content::Sticker { local_path, .. } => {
            *local_path = Some(path);
            true
        }
        _ => false,
    }
}

fn extract_content_local_path(content: &Content) -> Option<&str> {
    match content {
        Content::Image { local_path, .. }
        | Content::Video { local_path, .. }
        | Content::Audio { local_path, .. }
        | Content::Document { local_path, .. }
        | Content::Sticker { local_path, .. } => local_path.as_deref().filter(|s| !s.is_empty()),
        _ => None,
    }
}

fn merge_existing_local_path(existing_json: &str, incoming: &Content) -> Option<String> {
    let existing = serde_json::from_str::<Content>(existing_json).ok()?;
    let existing_path = extract_content_local_path(&existing)?;
    if extract_content_local_path(incoming).is_some() {
        return None;
    }
    let mut merged = incoming.clone();
    if set_content_local_path(&mut merged, existing_path.to_owned()) {
        serde_json::to_string(&merged).ok()
    } else {
        None
    }
}

fn interactive_content(
    title: Option<String>,
    body: Option<String>,
    footer: Option<String>,
) -> Option<(Content, &'static str, bool, Option<String>)> {
    let title = title.unwrap_or_default().trim().to_owned();
    let body = body.unwrap_or_default().trim().to_owned();
    let footer = footer
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty());
    if title.is_empty() && body.is_empty() && footer.is_none() {
        return None;
    }
    let fts = if !body.is_empty() {
        Some(body.clone())
    } else if !title.is_empty() {
        Some(title.clone())
    } else {
        footer.clone()
    };
    Some((Content::Interactive { title, body, footer }, "interactive", false, fts))
}

fn extract_history_content(
    msg: &wa::Message,
) -> Option<(Content, &'static str, bool, Option<String>)> {
    let base = msg.get_base_message();
    if base.protocol_message.is_set()
        || base.reaction_message.is_set()
        || base.enc_reaction_message.is_set()
        || base.pin_in_chat_message.is_set()
        || base.poll_update_message.is_set()
    {
        return None;
    }
    if let Some(text) = base.text_content() {
        let trimmed = text.trim();
        if !trimmed.is_empty() {
            let owned = text.to_owned();
            return Some((Content::Text { text: owned.clone() }, "text", false, Some(owned)));
        }
    }
    if let Some(image) = base.image_message.as_option() {
        let caption = non_empty_str(&image.caption);
        return Some((
            Content::Image {
                caption: caption.clone(),
                mime: image.mimetype.clone().unwrap_or_default(),
                size: image.file_length.unwrap_or(0),
                width: image.width.unwrap_or(0),
                height: image.height.unwrap_or(0),
                local_path: None,
                view_once: msg.is_view_once(),
            },
            "image",
            true,
            caption,
        ));
    }
    if let Some(video) = base
        .video_message
        .as_option()
        .or(base.ptv_message.as_option())
    {
        let caption = non_empty_str(&video.caption);
        return Some((
            Content::Video {
                caption: caption.clone(),
                mime: video.mimetype.clone().unwrap_or_default(),
                size: video.file_length.unwrap_or(0),
                duration_secs: video.seconds.unwrap_or(0),
                width: video.width.unwrap_or(0),
                height: video.height.unwrap_or(0),
                local_path: None,
                gif: video.gif_playback.unwrap_or(false),
                view_once: msg.is_view_once(),
            },
            "video",
            true,
            caption,
        ));
    }
    if let Some(audio) = base.audio_message.as_option() {
        return Some((
            Content::Audio {
                mime: audio.mimetype.clone().unwrap_or_default(),
                size: audio.file_length.unwrap_or(0),
                duration_secs: audio.seconds.unwrap_or(0),
                voice_note: audio.ptt.unwrap_or(false),
                waveform: audio.waveform.clone().unwrap_or_default(),
                local_path: None,
                played: false,
            },
            "audio",
            true,
            None,
        ));
    }
    if let Some(doc) = base.document_message.as_option() {
        let file_name = non_empty_str(&doc.file_name)
            .or_else(|| non_empty_str(&doc.title))
            .unwrap_or_else(|| "Document".to_owned());
        let caption = non_empty_str(&doc.caption);
        let fts = caption.clone().or_else(|| Some(file_name.clone()));
        return Some((
            Content::Document {
                file_name,
                caption,
                mime: doc.mimetype.clone().unwrap_or_default(),
                size: doc.file_length.unwrap_or(0),
                page_count: doc.page_count.unwrap_or(0),
                local_path: None,
            },
            "document",
            true,
            fts,
        ));
    }
    if let Some(sticker) = base.sticker_message.as_option() {
        return Some((
            Content::Sticker {
                mime: sticker.mimetype.clone().unwrap_or_default(),
                animated: sticker.is_animated.unwrap_or(false),
                local_path: None,
            },
            "sticker",
            true,
            None,
        ));
    }
    if let Some(loc) = base.location_message.as_option() {
        let name = non_empty_str(&loc.name);
        return Some((
            Content::Location {
                latitude: loc.degrees_latitude.unwrap_or(0.0),
                longitude: loc.degrees_longitude.unwrap_or(0.0),
                name: name.clone(),
                address: non_empty_str(&loc.address),
                live: loc.is_live.unwrap_or(false),
            },
            "location",
            false,
            name,
        ));
    }
    if let Some(contact) = base.contact_message.as_option() {
        let display_name =
            non_empty_str(&contact.display_name).unwrap_or_else(|| "Contact".to_owned());
        return Some((
            Content::Contact {
                display_name: display_name.clone(),
                vcard: String::new(),
            },
            "contact",
            false,
            Some(display_name),
        ));
    }
    if let Some(interactive) = base.interactive_message.as_option() {
        let title = interactive.header.as_option().and_then(|h| {
            non_empty_str(&h.title).or_else(|| non_empty_str(&h.subtitle))
        });
        let body = interactive.body.as_option().and_then(|b| non_empty_str(&b.text));
        let footer = interactive.footer.as_option().and_then(|f| non_empty_str(&f.text));
        if let Some(parsed) = interactive_content(title, body, footer) {
            return Some(parsed);
        }
    }
    if let Some(buttons) = base.buttons_message.as_option() {
        let title = match buttons.header.as_ref() {
            Some(wa::message::buttons_message::Header::Text(t)) if !t.trim().is_empty() => {
                Some(t.trim().to_owned())
            }
            _ => None,
        };
        let body = non_empty_str(&buttons.content_text);
        let footer = non_empty_str(&buttons.footer_text);
        if let Some(parsed) = interactive_content(title, body, footer) {
            return Some(parsed);
        }
    }
    if let Some(list) = base.list_message.as_option() {
        let title = non_empty_str(&list.title);
        let body = non_empty_str(&list.description);
        let footer = non_empty_str(&list.footer_text);
        if let Some(parsed) = interactive_content(title, body, footer) {
            return Some(parsed);
        }
    }
    if let Some(template) = base.template_message.as_option() {
        let hydrated = template.hydrated_template.as_option().or_else(|| {
            match template.format.as_ref() {
                Some(wa::message::template_message::Format::HydratedFourRowTemplate(h)) => Some(h),
                _ => None,
            }
        });
        if let Some(h) = hydrated {
            let title = match h.title.as_ref() {
                Some(wa::message::template_message::hydrated_four_row_template::Title::HydratedTitleText(t))
                    if !t.trim().is_empty() =>
                {
                    Some(t.trim().to_owned())
                }
                _ => None,
            };
            let body = non_empty_str(&h.hydrated_content_text);
            let footer = non_empty_str(&h.hydrated_footer_text);
            if let Some(parsed) = interactive_content(title, body, footer) {
                return Some(parsed);
            }
        }
    }
    if let Some(resp) = base.buttons_response_message.as_option() {
        if let Some(wa::message::buttons_response_message::Response::SelectedDisplayText(text)) =
            resp.response.as_ref()
        {
            if !text.trim().is_empty() {
                let owned = text.trim().to_owned();
                return Some((Content::Text { text: owned.clone() }, "text", false, Some(owned)));
            }
        }
    }
    if let Some(resp) = base.list_response_message.as_option() {
        let text = non_empty_str(&resp.title).or_else(|| non_empty_str(&resp.description));
        if let Some(owned) = text {
            return Some((Content::Text { text: owned.clone() }, "text", false, Some(owned)));
        }
    }
    if let Some(resp) = base.interactive_response_message.as_option() {
        let text = resp.body.as_option().and_then(|b| non_empty_str(&b.text));
        if let Some(owned) = text {
            return Some((Content::Text { text: owned.clone() }, "text", false, Some(owned)));
        }
    }
    if let Some(resp) = base.template_button_reply_message.as_option() {
        if let Some(owned) = non_empty_str(&resp.selected_display_text) {
            return Some((Content::Text { text: owned.clone() }, "text", false, Some(owned)));
        }
    }
    None
}

/// App version in WhatsApp device-property format.
fn app_version() -> wa::device_props::AppVersion {
    let mut parts = env!("CARGO_PKG_VERSION")
        .split('.')
        .map(|part| part.parse::<u32>().ok());
    let mut proto = wa::device_props::AppVersion::default();
    proto.primary = parts.next().flatten();
    proto.secondary = parts.next().flatten();
    proto.tertiary = parts.next().flatten();
    proto
}

fn context_of(base: &wa::Message) -> Option<&wa::ContextInfo> {
    if let Some(text) = base.extended_text_message.as_option() {
        return text.context_info.as_option();
    }
    if let Some(image) = base.image_message.as_option() {
        return image.context_info.as_option();
    }
    if let Some(video) = base
        .video_message
        .as_option()
        .or(base.ptv_message.as_option())
    {
        return video.context_info.as_option();
    }
    if let Some(audio) = base.audio_message.as_option() {
        return audio.context_info.as_option();
    }
    if let Some(document) = base.document_message.as_option() {
        return document.context_info.as_option();
    }
    if let Some(sticker) = base.sticker_message.as_option() {
        return sticker.context_info.as_option();
    }
    if let Some(location) = base.location_message.as_option() {
        return location.context_info.as_option();
    }
    if let Some(live) = base.live_location_message.as_option() {
        return live.context_info.as_option();
    }
    if let Some(contact) = base.contact_message.as_option() {
        return contact.context_info.as_option();
    }
    None
}

fn forwarded_of(base: &wa::Message) -> bool {
    context_of(base).is_some_and(|context| {
        context.is_forwarded.unwrap_or(false) || context.forwarding_score.unwrap_or(0) > 0
    })
}

fn thumbnail_of(base: &wa::Message) -> Option<Vec<u8>> {
    let bytes = if let Some(image) = base.image_message.as_option() {
        image.jpeg_thumbnail.clone()
    } else if let Some(video) = base
        .video_message
        .as_option()
        .or(base.ptv_message.as_option())
    {
        video.jpeg_thumbnail.clone()
    } else if let Some(document) = base.document_message.as_option() {
        document.jpeg_thumbnail.clone()
    } else if let Some(location) = base.location_message.as_option() {
        location.jpeg_thumbnail.clone()
    } else if let Some(live) = base.live_location_message.as_option() {
        live.jpeg_thumbnail.clone()
    } else if let Some(text) = base.extended_text_message.as_option() {
        text.jpeg_thumbnail.clone()
    } else {
        None
    };
    bytes.filter(|b| !b.is_empty())
}

fn history_quote(base: &wa::Message) -> Option<Quoted> {
    let context = context_of(base)?;
    let id = context.stanza_id.clone().filter(|id| !id.is_empty())?;
    let preview = context
        .quoted_message
        .as_option()
        .and_then(extract_history_content)
        .map(|(c, _, _, _)| c.preview_text())
        .unwrap_or_default();
    Some(Quoted {
        id,
        sender: context.participant.clone().unwrap_or_default(),
        sender_name: String::new(),
        preview,
    })
}

fn parse_history_chunk(compressed: &[u8]) -> Result<ParsedHistoryChunk, String> {
    let mut stream = HistorySyncStream::new(compressed, MAX_DECOMPRESSED);
    let mut chats = Vec::new();
    let mut lid_mappings: Vec<(String, String)> = Vec::new();

    loop {
        let conv = match stream.next_conversation() {
            Ok(Some(conv)) => conv,
            Ok(None) => break,
            Err(err) => return Err(err.to_string()),
        };
        let id = conv.id.trim().to_owned();
        if id.is_empty() {
            continue;
        }
        let lid_jid = non_empty_str(&conv.lid_jid);
        let pn_jid = non_empty_str(&conv.pn_jid);
        if let (Some(lid), Some(pn)) = (lid_jid.as_deref(), pn_jid.as_deref()) {
            lid_mappings.push((lid.to_owned(), pn.to_owned()));
        }
        let name = non_empty_str(&conv.display_name)
            .or_else(|| non_empty_str(&conv.name))
            .unwrap_or_else(|| chat_id_fallback_name(&id));
        let kind = match ChatKind::from_id(&id) {
            ChatKind::Group => "group",
            ChatKind::Broadcast => "broadcast",
            ChatKind::Newsletter => "newsletter",
            ChatKind::Direct => "direct",
        };
        let unread = conv.unread_count.unwrap_or(0);
        let pinned = conv.pinned.map(|raw| raw > 0);
        let pinned_at = conv
            .pinned
            .filter(|&raw| raw > 0)
            .map(|raw| raw as i64);
        let archived = conv.archived;
        let muted_until = conv
            .mute_end_time
            .map(|end| (end != 0).then_some(end as i64));
        let mut last_ts = conv
            .last_msg_timestamp
            .or(conv.conversation_timestamp)
            .unwrap_or(0) as i64;

        let mut messages = Vec::new();
        for entry in &conv.messages {
            let Some(info) = entry.message.as_option() else {
                continue;
            };
            let Some(key) = info.key.as_option() else {
                continue;
            };
            let Some(outer_id) = key.id.as_deref().filter(|s| !s.is_empty()) else {
                continue;
            };
            let Some(original_msg) = info.message.as_option() else {
                continue;
            };

            let outer_base = original_msg.get_base_message();
            let mut msg_id = outer_id.to_owned();
            let mut wa_msg = original_msg;
            let mut edited = original_msg.edited_message.is_set();
            let mut revoked = false;

            if let Some(protocol) = outer_base.protocol_message.as_option() {
                if protocol.r#type == Some(wa::message::protocol_message::Type::MESSAGE_EDIT) {
                    if let (Some(target), Some(edited_body)) = (
                        protocol
                            .key
                            .as_option()
                            .and_then(|k| k.id.as_deref())
                            .filter(|s| !s.is_empty()),
                        protocol.edited_message.as_option(),
                    ) {
                        msg_id = target.to_owned();
                        wa_msg = edited_body;
                        edited = true;
                    } else {
                        continue;
                    }
                } else if protocol.r#type == Some(wa::message::protocol_message::Type::REVOKE) {
                    if let Some(target) = protocol
                        .key
                        .as_option()
                        .and_then(|k| k.id.as_deref())
                        .filter(|s| !s.is_empty())
                    {
                        msg_id = target.to_owned();
                        revoked = true;
                    } else {
                        continue;
                    }
                } else {
                    continue;
                }
            }

            let (content, msg_kind, has_media, fts_body, quoted_json, forwarded, thumbnail_bytes) =
                if revoked {
                    (
                        Content::Revoked { by_admin: false },
                        "revoked",
                        false,
                        None,
                        None,
                        false,
                        None,
                    )
                } else {
                    let Some((content, msg_kind, has_media, fts_body)) =
                        extract_history_content(wa_msg)
                    else {
                        continue;
                    };
                    let base = wa_msg.get_base_message();
                    let quoted_json = history_quote(base)
                        .as_ref()
                        .and_then(|q| serde_json::to_string(q).ok());
                    let forwarded = forwarded_of(base);
                    let thumbnail_bytes = thumbnail_of(base);
                    (
                        content,
                        msg_kind,
                        has_media,
                        fts_body,
                        quoted_json,
                        forwarded,
                        thumbnail_bytes,
                    )
                };

            let from_me = key.from_me.unwrap_or(false);
            let timestamp = info.message_timestamp.unwrap_or(0) as i64;
            last_ts = last_ts.max(timestamp);
            let sender = info
                .participant
                .as_deref()
                .or(key.participant.as_deref())
                .filter(|s| !s.is_empty())
                .or(key.remote_jid.as_deref())
                .unwrap_or(&id)
                .to_owned();
            let sender_name = if from_me {
                "You".to_owned()
            } else {
                non_empty_str(&info.push_name).unwrap_or_else(|| chat_id_fallback_name(&sender))
            };
            let status = match info.status {
                Some(wa::web_message_info::Status::READ) => "read",
                Some(wa::web_message_info::Status::PLAYED) => "played",
                Some(wa::web_message_info::Status::DELIVERY_ACK) => "delivered",
                Some(wa::web_message_info::Status::SERVER_ACK) => "sent",
                Some(wa::web_message_info::Status::PENDING) => "pending",
                Some(wa::web_message_info::Status::ERROR) => "failed",
                _ if from_me => "sent",
                _ => "delivered",
            };
            let preview = content.preview_text();
            let has_link = fts_body
                .as_deref()
                .map(|t| t.contains("http://") || t.contains("https://"))
                .unwrap_or(false);
            let content_json = serde_json::to_string(&content).unwrap_or_else(|_| "{}".to_owned());
            let history_order = entry
                .msg_order_id
                .and_then(|o| i64::try_from(o).ok())
                .unwrap_or(LIVE_HISTORY_ORDER);
            let raw_bytes = Some(wa_msg.encode_to_vec());

            messages.push(ParsedHistoryMessage {
                id: msg_id,
                sender,
                sender_name,
                from_me,
                timestamp,
                history_order,
                kind: msg_kind,
                has_media,
                has_link,
                content,
                content_json,
                preview,
                status,
                quoted_json,
                edited,
                forwarded,
                fts_body,
                raw_bytes,
                thumbnail_bytes,
            });
        }

        // Order oldest -> newest without dropping older history messages.
        messages.sort_by(|a, b| {
            a.timestamp
                .cmp(&b.timestamp)
                .then_with(|| a.history_order.cmp(&b.history_order))
        });

        chats.push(ParsedHistoryChat {
            id,
            name,
            kind,
            unread,
            pinned,
            pinned_at,
            archived,
            muted_until,
            lid_jid,
            pn_jid,
            last_ts,
            messages,
        });
    }

    let remainder = stream.remainder().map_err(|err| err.to_string())?;
    let push_names = remainder
        .pushnames
        .iter()
        .filter_map(|entry| Some((entry.id.clone()?, entry.pushname.clone()?)))
        .collect();
    for entry in &remainder.phone_number_to_lid_mappings {
        if let (Some(lid), Some(pn)) = (entry.lid_jid.as_deref(), entry.pn_jid.as_deref()) {
            lid_mappings.push((lid.to_owned(), pn.to_owned()));
        }
    }

    // Status updates arrive in their own history-sync chunk (`INITIAL_STATUS_V3`)
    // as `statusV3Messages`, not as conversations. Without this the Updates panel
    // stays empty until someone posts a status while the TV is connected.
    let mut status_messages = Vec::new();
    for info in &remainder.status_v3_messages {
        let Some(key) = info.key.as_option() else {
            continue;
        };
        let Some(msg_id) = key.id.as_deref().filter(|s| !s.is_empty()) else {
            continue;
        };
        let Some(original_msg) = info.message.as_option() else {
            continue;
        };
        let base = original_msg.get_base_message();
        if base.protocol_message.is_set()
            || base.reaction_message.is_set()
            || base.enc_reaction_message.is_set()
        {
            continue;
        }
        let Some((content, msg_kind, has_media, fts_body)) = extract_history_content(original_msg)
        else {
            continue;
        };
        let from_me = key.from_me.unwrap_or(false);
        let timestamp = info.message_timestamp.unwrap_or(0) as i64;
        let sender = info
            .participant
            .as_deref()
            .or(key.participant.as_deref())
            .filter(|s| !s.is_empty())
            .or(key.remote_jid.as_deref())
            .filter(|s| !s.is_empty())
            .unwrap_or(STATUS_BROADCAST_JID)
            .to_owned();
        let sender_name = if from_me {
            "You".to_owned()
        } else {
            non_empty_str(&info.push_name).unwrap_or_else(|| chat_id_fallback_name(&sender))
        };
        let preview = content.preview_text();
        let has_link = fts_body
            .as_deref()
            .map(|t| t.contains("http://") || t.contains("https://"))
            .unwrap_or(false);
        let content_json = serde_json::to_string(&content).unwrap_or_else(|_| "{}".to_owned());
        let quoted_json = history_quote(base)
            .as_ref()
            .and_then(|q| serde_json::to_string(q).ok());
        let forwarded = forwarded_of(base);
        let thumbnail_bytes = thumbnail_of(base);
        let raw_bytes = Some(original_msg.encode_to_vec());
        status_messages.push(ParsedHistoryMessage {
            id: msg_id.to_owned(),
            sender,
            sender_name,
            from_me,
            timestamp,
            history_order: LIVE_HISTORY_ORDER,
            kind: msg_kind,
            has_media,
            has_link,
            content,
            content_json,
            preview,
            status: if from_me { "sent" } else { "delivered" },
            quoted_json,
            edited: false,
            forwarded,
            fts_body,
            raw_bytes,
            thumbnail_bytes,
        });
    }
    if !status_messages.is_empty() {
        let last_ts = status_messages
            .iter()
            .map(|m| m.timestamp)
            .max()
            .unwrap_or(0);
        chats.push(ParsedHistoryChat {
            id: STATUS_BROADCAST_JID.to_owned(),
            name: "Status".to_owned(),
            kind: "broadcast",
            unread: 0,
            pinned: None,
            pinned_at: None,
            archived: None,
            muted_until: None,
            lid_jid: None,
            pn_jid: None,
            last_ts,
            messages: status_messages,
        });
    }

    Ok(ParsedHistoryChunk {
        chats,
        push_names,
        lid_mappings,
    })
}

fn build_outgoing_text_message(
    text: &str,
    quoted_id: Option<&str>,
    mentions: &[String],
) -> wa::Message {
    let mut msg = wa::Message::default();
    if quoted_id.is_none() && mentions.is_empty() {
        msg.conversation = Some(text.to_owned());
        return msg;
    }
    let mut ext = wa::message::ExtendedTextMessage::default();
    ext.text = Some(text.to_owned());
    let mut ctx = wa::ContextInfo::default();
    if let Some(qid) = quoted_id {
        ctx.stanza_id = Some(qid.to_owned());
    }
    if !mentions.is_empty() {
        ctx.mentioned_jid = mentions.to_vec();
    }
    ext.context_info = MessageField::some(ctx);
    msg.extended_text_message = MessageField::some(ext);
    msg
}

fn now_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn now_unix_millis() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn duration_secs_u32(d: Duration) -> u32 {
    d.as_secs().min(u32::MAX as u64) as u32
}

fn parse_delivery(raw: Option<&str>) -> Delivery {
    match raw {
        Some("pending") => Delivery::Pending,
        Some("sent") => Delivery::Sent,
        Some("delivered") => Delivery::Delivered,
        Some("read") => Delivery::Read,
        Some("played") => Delivery::Played,
        Some("failed") => Delivery::Failed,
        _ => Delivery::None,
    }
}

fn archived_chat_to_model(row: ArchivedChat) -> Chat {
    let kind = match row.kind.as_str() {
        "group" => ChatKind::Group,
        "broadcast" => ChatKind::Broadcast,
        "newsletter" => ChatKind::Newsletter,
        _ => ChatKind::from_id(&row.id),
    };
    Chat {
        id: row.id,
        name: row.title,
        kind,
        avatar_hash: None,
        last_text: row.last_text,
        last_sender: row.last_sender,
        last_from_me: row.last_from_me,
        last_status: parse_delivery(row.last_status.as_deref()),
        last_timestamp: row.last_timestamp,
        unread: row.unread.clamp(0, u32::MAX as i64) as u32,
        marked_unread: row.marked_unread,
        archived: row.archived,
        pinned: row.pinned,
        pinned_at: row.pinned_at.unwrap_or(0),
        muted_until: row.muted_until.unwrap_or(0),
        favorite: row.favorite,
        locked: row.locked,
        left: row.left,
        read_only: row.read_only,
        unread_mention: false,
        voice_speed: row.voice_speed as f32,
        draft: None,
        disappearing_timer: row
            .ephemeral_expiration
            .unwrap_or(0)
            .clamp(0, u32::MAX as i64) as u32,
    }
}

fn archived_message_to_model(row: ArchivedMessage) -> Message {
    let content: Content = serde_json::from_str(&row.content_json).unwrap_or(Content::Unsupported {
        hint: String::new(),
    });
    let quoted: Option<Quoted> = row
        .quoted_json
        .as_deref()
        .and_then(|s| serde_json::from_str(s).ok());
    let reactions: Vec<Reaction> =
        serde_json::from_str(&row.reactions_json).unwrap_or_default();
    let mentions: Vec<MentionRef> =
        serde_json::from_str(&row.mentions_json).unwrap_or_default();

    Message {
        id: row.id,
        chat: row.chat,
        sender: row.sender.unwrap_or_default(),
        sender_name: row.sender_name.unwrap_or_default(),
        from_me: row.from_me,
        timestamp: row.timestamp,
        history_order: row.history_order,
        content,
        status: parse_delivery(Some(row.status.as_str())),
        quoted,
        reactions,
        edited: row.edited,
        mentions,
        forwarded: row.forwarded,
        starred: false,
        pinned: false,
        has_thumbnail: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_lock::hash_pin_with_rounds;
    use tempfile::tempdir;

    fn test_worker(data_dir: String) -> (AccountWorker, mpsc::Receiver<Event>) {
        let (tx, rx) = mpsc::channel(64);
        let config = BackendConfig {
            data_dir,
            device_model: "BRAVIA 4K VH2".to_owned(),
            low_ram: true,
            experimental_group_calls: false,
        };
        let worker = AccountWorker::new(config, tx, Arc::new(|| {}), UploadGate::new());
        (worker, rx)
    }

    #[test]
    fn presence_policy_is_manual() {
        assert!(matches!(default_presence_policy(), PresencePolicy::Manual));
    }

    #[test]
    fn loads_chat_history_filters_exact_types() {
        assert!(loads_chat_history(0));
        assert!(!loads_chat_history(1));
        assert!(loads_chat_history(2));
        assert!(loads_chat_history(3));
        assert!(!loads_chat_history(4));
        assert!(!loads_chat_history(5));
    }

    #[test]
    fn device_props_formats_model_name() {
        let props = DevicePropsOverride::from_android_model("BRAVIA 4K VH2");
        assert_eq!(props.os_name, "FerrousTV (BRAVIA 4K VH2)");

        let fallback = DevicePropsOverride::from_android_model("   ");
        assert_eq!(fallback.os_name, "FerrousTV (Android TV)");
    }

    #[tokio::test]
    async fn unlock_account_rejects_bad_key_and_opens_encrypted_archive() {
        let dir = tempdir().unwrap();
        let (mut worker, mut rx) = test_worker(dir.path().to_string_lossy().into_owned());

        worker
            .handle_command(Command::UnlockAccount {
                account_id: AccountId::parse("7").unwrap(),
                db_key: vec![1u8; 16],
            })
            .await;
        assert!(worker.archive.is_none());
        assert!(matches!(rx.try_recv(), Ok(Event::ErrorToast { .. })));
        assert!(matches!(
            rx.try_recv(),
            Ok(Event::LinkStatus {
                status: ModelLinkStatus::Failed(_)
            })
        ));

        worker
            .handle_command(Command::UnlockAccount {
                account_id: AccountId::parse("7").unwrap(),
                db_key: vec![0x42u8; 32],
            })
            .await;
        assert!(worker.archive.is_some());
        assert_eq!(worker.account_id.as_str(), "7");
        assert!(!worker.events_hidden);
    }

    #[tokio::test]
    async fn send_search_and_delete_local_use_real_account_id() {
        let dir = tempdir().unwrap();
        let (mut worker, mut rx) = test_worker(dir.path().to_string_lossy().into_owned());
        let acct = AccountId::parse("42").unwrap();

        worker
            .handle_command(Command::UnlockAccount {
                account_id: acct.clone(),
                db_key: vec![0x11u8; 32],
            })
            .await;
        while rx.try_recv().is_ok() {}

        let chat_id = "15551234567@s.whatsapp.net".to_owned();
        worker
            .handle_command(Command::SendText {
                chat_id: chat_id.clone(),
                text: "Hello FerrousTV search token".to_owned(),
                quoted_id: None,
                mentions: Vec::new(),
            })
            .await;

        let msg_id = match rx.try_recv().unwrap() {
            Event::MessageUpsert { message } => {
                assert_eq!(message.chat, chat_id);
                assert_eq!(message.status, Delivery::Pending);
                message.id
            }
            other => panic!("expected MessageUpsert, got {other:?}"),
        };
        assert!(matches!(rx.try_recv(), Ok(Event::ChatUpsert { .. })));

        worker
            .handle_command(Command::SearchFts {
                query: "FerrousTV".to_owned(),
                chat_id: Some(chat_id.clone()),
                limit: 10,
            })
            .await;
        match rx.try_recv().unwrap() {
            Event::SearchHits { hits, .. } => {
                assert_eq!(hits.len(), 1);
                assert_eq!(hits[0].message_id, msg_id);
            }
            other => panic!("expected SearchHits, got {other:?}"),
        }

        worker
            .handle_command(Command::DeleteLocal {
                chat_id: chat_id.clone(),
                message_id: msg_id.clone(),
            })
            .await;
        assert!(matches!(
            rx.try_recv(),
            Ok(Event::MessageDeleted { .. })
        ));
        assert!(matches!(rx.try_recv(), Ok(Event::ChatUpsert { .. })));
        assert!(worker
            .archive
            .as_ref()
            .unwrap()
            .is_message_removed(acct.as_str(), &chat_id, &msg_id));
    }

    #[tokio::test]
    async fn app_lock_verifies_pin_and_flushes_early_events() {
        let dir = tempdir().unwrap();
        let (mut worker, mut rx) = test_worker(dir.path().to_string_lossy().into_owned());
        worker.app_lock_hash = Some(hash_pin_with_rounds("2468", 100_000).unwrap());
        worker.events_hidden = true;

        let buffered_evt = Event::InfoToast {
            message: "queued while locked".to_owned(),
        };
        worker.emit_or_buffer(buffered_evt.clone(), Instant::now());
        assert_eq!(worker.early_events.len(), 1);

        worker
            .handle_command(Command::UnlockAppPin {
                pin: "0000".to_owned(),
            })
            .await;
        assert!(worker.events_hidden);
        assert_eq!(worker.early_events.len(), 1);
        assert!(matches!(
            rx.try_recv(),
            Ok(Event::AppLockState {
                enabled: true,
                locked: true,
                ..
            })
        ));

        worker
            .handle_command(Command::UnlockAppPin {
                pin: "2468".to_owned(),
            })
            .await;
        assert!(!worker.events_hidden);
        assert!(worker.early_events.is_empty());
        assert_eq!(rx.try_recv().unwrap(), buffered_evt);
        assert!(matches!(
            rx.try_recv(),
            Ok(Event::AppLockState {
                enabled: true,
                locked: false,
                retry_after_secs: 0,
            })
        ));
    }

    #[tokio::test]
    async fn demo_mode_and_media_cancel_emit_events() {
        let dir = tempdir().unwrap();
        let (mut worker, mut rx) = test_worker(dir.path().to_string_lossy().into_owned());

        worker
            .handle_command(Command::SetDemoMode { enabled: true })
            .await;
        assert_eq!(rx.try_recv().unwrap(), Event::DemoModeState { enabled: true });

        worker
            .handle_command(Command::CancelMedia {
                message_id: "m1".to_owned(),
            })
            .await;
        assert!(!worker.cancel_upload.is_cancelled());
        assert!(matches!(
            rx.try_recv(),
            Ok(Event::MediaFailed { message_id, .. }) if message_id == "m1"
        ));
    }
}
