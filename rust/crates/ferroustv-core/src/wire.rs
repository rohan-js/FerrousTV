//! Compact little-endian binary Command/Event wire protocol using `postcard`.
//!
//! Frame layout (fixed 20-byte header followed by a `postcard`-encoded payload):
//! - byte  0:      `version` (`u8`, currently [`WIRE_VERSION`])
//! - byte  1:      `flags` (`u8`: command / event / event-batch)
//! - bytes 2..4:   `opcode` (`u16` LE)
//! - bytes 4..8:   `account_slot` (`u32` LE)
//! - bytes 8..16:  `req_id` (`u64` LE)
//! - bytes 16..20: `schema_hash` (`u32` LE, must equal [`SCHEMA_HASH`])

use std::fmt;

use serde::{Deserialize, Serialize};

use crate::model::{
    AccountId, AccountSummary, CallLogEntry, CallSnapshot, Chat, ChatId, Delivery, LinkStatus,
    Message, ProfileSummary, SearchHit, Settings, StatusUpdate,
};

/// Wire protocol version byte.
pub const WIRE_VERSION: u8 = 1;

/// Fixed binary header size in bytes.
pub const HEADER_LEN: usize = 20;

/// Safety cap for any single encoded frame (16 MiB).
pub const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;

/// Flag bit indicating a single [`Command`] payload.
pub const FLAG_COMMAND: u8 = 0x01;
/// Flag bit indicating a single [`Event`] payload.
pub const FLAG_EVENT: u8 = 0x02;
/// Flag bit indicating a `Vec<Event>` batch payload.
pub const FLAG_EVENT_BATCH: u8 = 0x04;

/// Computes a deterministic 32-bit FNV-1a schema hash at compile time.
const fn fnv1a_32(bytes: &[u8]) -> u32 {
    let mut hash: u32 = 0x811c_9dc5;
    let mut i = 0;
    while i < bytes.len() {
        hash ^= bytes[i] as u32;
        hash = hash.wrapping_mul(0x0100_0193);
        i += 1;
    }
    hash
}

/// Schema fingerprint checked on every frame header to catch UI/core skew.
pub const SCHEMA_HASH: u32 = fnv1a_32(b"ferroustv-wire-v3:cmd59:evt32");

/// Errors produced while encoding or decoding wire frames.
#[derive(Debug)]
pub enum WireError {
    TruncatedHeader { actual: usize },
    UnsupportedVersion { expected: u8, actual: u8 },
    SchemaMismatch { expected: u32, actual: u32 },
    UnexpectedFlags { expected: u8, actual: u8 },
    OpcodeMismatch { header: u16, payload: u16 },
    FrameTooLarge { len: usize },
    Encode(postcard::Error),
    Decode(postcard::Error),
}

impl fmt::Display for WireError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::TruncatedHeader { actual } => {
                write!(f, "truncated wire header: expected {HEADER_LEN} bytes, got {actual}")
            }
            Self::UnsupportedVersion { expected, actual } => {
                write!(f, "unsupported wire version: expected {expected}, got {actual}")
            }
            Self::SchemaMismatch { expected, actual } => {
                write!(
                    f,
                    "wire schema mismatch: expected 0x{expected:08x}, got 0x{actual:08x}"
                )
            }
            Self::UnexpectedFlags { expected, actual } => {
                write!(f, "unexpected frame flags: expected 0x{expected:02x}, got 0x{actual:02x}")
            }
            Self::OpcodeMismatch { header, payload } => {
                write!(f, "wire opcode mismatch: header 0x{header:04x}, payload 0x{payload:04x}")
            }
            Self::FrameTooLarge { len } => {
                write!(f, "wire frame exceeds limit: {len} bytes > {MAX_FRAME_BYTES}")
            }
            Self::Encode(err) => write!(f, "wire encode error: {err}"),
            Self::Decode(err) => write!(f, "wire decode error: {err}"),
        }
    }
}

impl std::error::Error for WireError {}

/// Fixed 20-byte little-endian frame header.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub struct WireHeader {
    pub version: u8,
    pub flags: u8,
    pub opcode: u16,
    pub account_slot: u32,
    pub req_id: u64,
    pub schema_hash: u32,
}

impl WireHeader {
    /// Serializes the header into a 20-byte little-endian array.
    pub fn encode(&self) -> [u8; HEADER_LEN] {
        let mut buf = [0u8; HEADER_LEN];
        buf[0] = self.version;
        buf[1] = self.flags;
        buf[2..4].copy_from_slice(&self.opcode.to_le_bytes());
        buf[4..8].copy_from_slice(&self.account_slot.to_le_bytes());
        buf[8..16].copy_from_slice(&self.req_id.to_le_bytes());
        buf[16..20].copy_from_slice(&self.schema_hash.to_le_bytes());
        buf
    }

    /// Parses and strictly validates the header prefix from `bytes`.
    pub fn decode(bytes: &[u8]) -> Result<Self, WireError> {
        if bytes.len() < HEADER_LEN {
            return Err(WireError::TruncatedHeader {
                actual: bytes.len(),
            });
        }
        let header = Self {
            version: bytes[0],
            flags: bytes[1],
            opcode: u16::from_le_bytes([bytes[2], bytes[3]]),
            account_slot: u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]),
            req_id: u64::from_le_bytes([
                bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14],
                bytes[15],
            ]),
            schema_hash: u32::from_le_bytes([bytes[16], bytes[17], bytes[18], bytes[19]]),
        };
        if header.version != WIRE_VERSION {
            return Err(WireError::UnsupportedVersion {
                expected: WIRE_VERSION,
                actual: header.version,
            });
        }
        if header.schema_hash != SCHEMA_HASH {
            return Err(WireError::SchemaMismatch {
                expected: SCHEMA_HASH,
                actual: header.schema_hash,
            });
        }
        Ok(header)
    }
}

/// Commands sent from the UI host into the Rust core.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub enum Command {
    Init {
        data_dir: String,
        cache_dir: String,
        app_version: String,
    },
    UnlockAccount {
        account_id: AccountId,
        db_key: Vec<u8>,
    },
    CreateAccount {
        label: String,
    },
    SwitchAccount {
        account_id: AccountId,
    },
    RemoveAccount {
        account_id: AccountId,
    },
    PairWithPhone {
        phone_number: String,
    },
    StartQrPairing,
    SendText {
        chat_id: ChatId,
        text: String,
        quoted_id: Option<String>,
        mentions: Vec<String>,
    },
    SendQuickReply {
        chat_id: ChatId,
        reply_index: u8,
        text: String,
    },
    React {
        chat_id: ChatId,
        message_id: String,
        emoji: Option<String>,
    },
    EditText {
        chat_id: ChatId,
        message_id: String,
        new_text: String,
    },
    Revoke {
        chat_id: ChatId,
        message_id: String,
    },
    DeleteLocal {
        chat_id: ChatId,
        message_id: String,
    },
    DownloadMedia {
        chat_id: ChatId,
        message_id: String,
        manual: bool,
    },
    CancelMedia {
        message_id: String,
    },
    LoadChats {
        archived: bool,
        favorites_only: bool,
        offset: u32,
        limit: u32,
    },
    LoadMessages {
        chat_id: ChatId,
        before_timestamp: Option<i64>,
        before_id: Option<String>,
        limit: u32,
    },
    FetchOlder {
        chat_id: ChatId,
        anchor_id: String,
        count: u32,
    },
    SearchFts {
        query: String,
        chat_id: Option<ChatId>,
        limit: u32,
    },
    MarkRead {
        chat_id: ChatId,
        up_to_id: Option<String>,
    },
    MarkUnread {
        chat_id: ChatId,
    },
    SetArchived {
        chat_id: ChatId,
        archived: bool,
    },
    SetPinned {
        chat_id: ChatId,
        pinned: bool,
    },
    SetFavorite {
        chat_id: ChatId,
        favorite: bool,
    },
    SetMuted {
        chat_id: ChatId,
        muted_until: i64,
    },
    SetLocked {
        chat_id: ChatId,
        locked: bool,
    },
    SaveDraft {
        chat_id: ChatId,
        draft: Option<String>,
    },
    UpdateSettings {
        settings: Settings,
    },
    UnlockAppPin {
        pin: String,
    },
    SetAppPin {
        current_pin: Option<String>,
        new_pin: Option<String>,
    },
    UnlockChatPin {
        chat_id: ChatId,
        pin: String,
    },
    SetDemoMode {
        enabled: bool,
    },
    EnterStandby,
    ForceReconnect,
    NetworkChanged {
        online: bool,
        metered: bool,
    },
    TrimMemory {
        level: u8,
    },
    StartCall {
        peer_jid: String,
        video: bool,
    },
    AnswerCall {
        call_id: String,
        video: bool,
    },
    DeclineCall {
        call_id: String,
    },
    HangupCall {
        call_id: String,
    },
    SetCallMuted {
        call_id: String,
        muted: bool,
    },
    SetCallCamera {
        call_id: String,
        enabled: bool,
    },
    Shutdown,
    LoadChannels,
    LoadChannelMessages {
        jid: ChatId,
        count: u32,
        before_server_id: Option<u64>,
    },
    ChannelMute {
        jid: ChatId,
        muted: bool,
    },
    ChannelLeave {
        jid: ChatId,
    },
    LoadStatuses,
    MarkStatusViewed {
        sender: String,
        message_ids: Vec<String>,
    },
    DownloadStatusMedia {
        message_id: String,
    },
    LoadStarred {
        limit: u32,
    },
    LoadCallHistory {
        missed_only: bool,
        limit: u32,
    },
    FetchThumbnail {
        chat_id: ChatId,
        message_id: String,
    },
    FetchAvatar {
        jid: String,
        full: bool,
    },
    SetMessageStarred {
        chat_id: ChatId,
        message_id: String,
        starred: bool,
    },
    SetMessagePinned {
        chat_id: ChatId,
        message_id: String,
        pinned: bool,
        duration_secs: u32,
    },
    DeleteForMe {
        chat_id: ChatId,
        message_id: String,
    },
    ForwardMessage {
        src_chat: ChatId,
        message_id: String,
        dest_chat: ChatId,
    },
    SendComposing {
        chat_id: ChatId,
        composing: bool,
    },
}

impl Command {
    /// Returns the stable numeric opcode for this command variant.
    pub fn opcode(&self) -> u16 {
        match self {
            Self::Init { .. } => 1,
            Self::UnlockAccount { .. } => 2,
            Self::CreateAccount { .. } => 3,
            Self::SwitchAccount { .. } => 4,
            Self::RemoveAccount { .. } => 5,
            Self::PairWithPhone { .. } => 6,
            Self::StartQrPairing => 7,
            Self::SendText { .. } => 10,
            Self::SendQuickReply { .. } => 11,
            Self::React { .. } => 12,
            Self::EditText { .. } => 13,
            Self::Revoke { .. } => 14,
            Self::DeleteLocal { .. } => 15,
            Self::DownloadMedia { .. } => 16,
            Self::CancelMedia { .. } => 17,
            Self::LoadChats { .. } => 20,
            Self::LoadMessages { .. } => 21,
            Self::FetchOlder { .. } => 22,
            Self::SearchFts { .. } => 23,
            Self::MarkRead { .. } => 30,
            Self::MarkUnread { .. } => 31,
            Self::SetArchived { .. } => 32,
            Self::SetPinned { .. } => 33,
            Self::SetFavorite { .. } => 34,
            Self::SetMuted { .. } => 35,
            Self::SetLocked { .. } => 36,
            Self::SaveDraft { .. } => 37,
            Self::UpdateSettings { .. } => 40,
            Self::UnlockAppPin { .. } => 41,
            Self::SetAppPin { .. } => 42,
            Self::UnlockChatPin { .. } => 43,
            Self::SetDemoMode { .. } => 44,
            Self::EnterStandby => 50,
            Self::ForceReconnect => 51,
            Self::NetworkChanged { .. } => 52,
            Self::TrimMemory { .. } => 53,
            Self::StartCall { .. } => 60,
            Self::AnswerCall { .. } => 61,
            Self::DeclineCall { .. } => 62,
            Self::HangupCall { .. } => 63,
            Self::SetCallMuted { .. } => 64,
            Self::SetCallCamera { .. } => 65,
            Self::Shutdown => 99,
            Self::LoadChannels => 24,
            Self::LoadChannelMessages { .. } => 25,
            Self::ChannelMute { .. } => 26,
            Self::ChannelLeave { .. } => 27,
            Self::LoadStatuses => 28,
            Self::MarkStatusViewed { .. } => 29,
            Self::DownloadStatusMedia { .. } => 38,
            Self::LoadStarred { .. } => 39,
            Self::LoadCallHistory { .. } => 45,
            Self::FetchThumbnail { .. } => 46,
            Self::FetchAvatar { .. } => 47,
            Self::SetMessageStarred { .. } => 48,
            Self::SetMessagePinned { .. } => 49,
            Self::DeleteForMe { .. } => 54,
            Self::ForwardMessage { .. } => 55,
            Self::SendComposing { .. } => 56,
        }
    }
}

/// Events pushed from the Rust core to the UI host.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub enum Event {
    Ready {
        schema_hash: u32,
        active_account: AccountId,
    },
    LinkStatus {
        status: LinkStatus,
    },
    AccountRoster {
        accounts: Vec<AccountSummary>,
    },
    SyncProgress {
        percent: u8,
        chats_done: u32,
        chats_total: u32,
        stage: String,
    },
    QrCode {
        payload: String,
        expires_in_sec: u32,
    },
    PairCode {
        code: String,
    },
    ChatsPage {
        archived: bool,
        offset: u32,
        chats: Vec<Chat>,
        has_more: bool,
    },
    ChatUpsert {
        chat: Chat,
    },
    ChatRemoved {
        chat_id: ChatId,
    },
    MessagesPage {
        chat_id: ChatId,
        messages: Vec<Message>,
        has_more: bool,
    },
    MessageUpsert {
        message: Message,
    },
    MessageDeleted {
        chat_id: ChatId,
        message_id: String,
    },
    SearchHits {
        query: String,
        hits: Vec<SearchHit>,
    },
    Receipts {
        chat_id: ChatId,
        message_ids: Vec<String>,
        status: Delivery,
    },
    Typing {
        chat_id: ChatId,
        sender: String,
        composing: bool,
        recording_audio: bool,
    },
    AppLockState {
        enabled: bool,
        locked: bool,
        retry_after_secs: u32,
    },
    NotificationRaised {
        chat_id: ChatId,
        title: String,
        /// Always `None` when `hide_preview` is `true`.
        preview: Option<String>,
        hide_preview: bool,
        timestamp: i64,
    },
    MediaProgress {
        message_id: String,
        percent: u8,
    },
    MediaReady {
        message_id: String,
        local_path: String,
        mime: String,
    },
    MediaFailed {
        message_id: String,
        reason: String,
    },
    ChatPinResult {
        unlocked: bool,
    },
    DemoModeState {
        enabled: bool,
    },
    CallState {
        call: Option<CallSnapshot>,
    },
    InfoToast {
        message: String,
    },
    ErrorToast {
        message: String,
    },
    ChannelsList {
        channels: Vec<Chat>,
    },
    StatusesUpdated {
        statuses: Vec<StatusUpdate>,
    },
    StarredList {
        messages: Vec<Message>,
    },
    CallHistory {
        entries: Vec<CallLogEntry>,
    },
    ThumbnailReady {
        chat_id: ChatId,
        message_id: String,
        jpeg_bytes: Vec<u8>,
    },
    AvatarReady {
        jid: String,
        path: Option<String>,
    },
    ProfileUpdated {
        profile: ProfileSummary,
    },
}

impl Event {
    /// Returns the stable numeric opcode for this event variant.
    pub fn opcode(&self) -> u16 {
        match self {
            Self::Ready { .. } => 1,
            Self::LinkStatus { .. } => 2,
            Self::AccountRoster { .. } => 3,
            Self::SyncProgress { .. } => 4,
            Self::QrCode { .. } => 5,
            Self::PairCode { .. } => 6,
            Self::ChatsPage { .. } => 10,
            Self::ChatUpsert { .. } => 11,
            Self::ChatRemoved { .. } => 12,
            Self::MessagesPage { .. } => 13,
            Self::MessageUpsert { .. } => 14,
            Self::MessageDeleted { .. } => 15,
            Self::SearchHits { .. } => 16,
            Self::Receipts { .. } => 17,
            Self::Typing { .. } => 18,
            Self::AppLockState { .. } => 20,
            Self::NotificationRaised { .. } => 21,
            Self::MediaProgress { .. } => 22,
            Self::MediaReady { .. } => 23,
            Self::MediaFailed { .. } => 24,
            Self::ChatPinResult { .. } => 25,
            Self::DemoModeState { .. } => 26,
            Self::CallState { .. } => 30,
            Self::InfoToast { .. } => 40,
            Self::ErrorToast { .. } => 41,
            Self::ChannelsList { .. } => 42,
            Self::StatusesUpdated { .. } => 43,
            Self::StarredList { .. } => 44,
            Self::CallHistory { .. } => 45,
            Self::ThumbnailReady { .. } => 46,
            Self::AvatarReady { .. } => 47,
            Self::ProfileUpdated { .. } => 48,
        }
    }

    /// Constructs a `NotificationRaised` event that strictly honors `hide_preview`.
    pub fn notification_raised(
        chat_id: ChatId,
        title: String,
        body: String,
        hide_preview: bool,
        timestamp: i64,
    ) -> Self {
        Self::NotificationRaised {
            chat_id,
            title,
            preview: if hide_preview { None } else { Some(body) },
            hide_preview,
            timestamp,
        }
    }
}

fn encode_frame<T: Serialize>(
    flags: u8,
    opcode: u16,
    account_slot: u32,
    req_id: u64,
    payload: &T,
) -> Result<Vec<u8>, WireError> {
    let body = postcard::to_allocvec(payload).map_err(WireError::Encode)?;
    let total = HEADER_LEN + body.len();
    if total > MAX_FRAME_BYTES {
        return Err(WireError::FrameTooLarge { len: total });
    }
    let header = WireHeader {
        version: WIRE_VERSION,
        flags,
        opcode,
        account_slot,
        req_id,
        schema_hash: SCHEMA_HASH,
    };
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&header.encode());
    out.extend_from_slice(&body);
    Ok(out)
}

fn decode_frame<T: for<'de> Deserialize<'de>>(
    expected_flags: u8,
    bytes: &[u8],
) -> Result<(WireHeader, T), WireError> {
    if bytes.len() > MAX_FRAME_BYTES {
        return Err(WireError::FrameTooLarge { len: bytes.len() });
    }
    let header = WireHeader::decode(bytes)?;
    if header.flags != expected_flags {
        return Err(WireError::UnexpectedFlags {
            expected: expected_flags,
            actual: header.flags,
        });
    }
    let payload = postcard::from_bytes(&bytes[HEADER_LEN..]).map_err(WireError::Decode)?;
    Ok((header, payload))
}

/// Encodes a single [`Command`] frame.
pub fn encode_command(
    account_slot: u32,
    req_id: u64,
    cmd: &Command,
) -> Result<Vec<u8>, WireError> {
    encode_frame(FLAG_COMMAND, cmd.opcode(), account_slot, req_id, cmd)
}

/// Decodes and validates a single [`Command`] frame.
pub fn decode_command(bytes: &[u8]) -> Result<(WireHeader, Command), WireError> {
    let (header, cmd): (WireHeader, Command) = decode_frame(FLAG_COMMAND, bytes)?;
    if header.opcode != cmd.opcode() {
        return Err(WireError::OpcodeMismatch {
            header: header.opcode,
            payload: cmd.opcode(),
        });
    }
    Ok((header, cmd))
}

/// Encodes a single [`Event`] frame.
pub fn encode_event(
    account_slot: u32,
    req_id: u64,
    event: &Event,
) -> Result<Vec<u8>, WireError> {
    encode_frame(FLAG_EVENT, event.opcode(), account_slot, req_id, event)
}

/// Decodes and validates a single [`Event`] frame.
pub fn decode_event(bytes: &[u8]) -> Result<(WireHeader, Event), WireError> {
    let (header, evt): (WireHeader, Event) = decode_frame(FLAG_EVENT, bytes)?;
    if header.opcode != evt.opcode() {
        return Err(WireError::OpcodeMismatch {
            header: header.opcode,
            payload: evt.opcode(),
        });
    }
    Ok((header, evt))
}

/// Encodes a batch of [`Event`] values in a single frame.
pub fn encode_event_batch(
    account_slot: u32,
    req_id: u64,
    events: &[Event],
) -> Result<Vec<u8>, WireError> {
    let opcode = events.first().map_or(0, Event::opcode);
    encode_frame(FLAG_EVENT_BATCH, opcode, account_slot, req_id, &events)
}

/// Decodes and validates a batch of [`Event`] values from a frame.
pub fn decode_event_batch(bytes: &[u8]) -> Result<(WireHeader, Vec<Event>), WireError> {
    decode_frame(FLAG_EVENT_BATCH, bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Content;

    #[test]
    fn command_round_trip() {
        let cmd = Command::SendText {
            chat_id: "15551234567@s.whatsapp.net".to_owned(),
            text: "On my way!".to_owned(),
            quoted_id: Some("msg-1".to_owned()),
            mentions: vec!["15559876543@s.whatsapp.net".to_owned()],
        };
        let encoded = encode_command(2, 99, &cmd).unwrap();
        let (header, decoded) = decode_command(&encoded).unwrap();
        assert_eq!(header.version, WIRE_VERSION);
        assert_eq!(header.flags, FLAG_COMMAND);
        assert_eq!(header.opcode, cmd.opcode());
        assert_eq!(header.account_slot, 2);
        assert_eq!(header.req_id, 99);
        assert_eq!(header.schema_hash, SCHEMA_HASH);
        assert_eq!(decoded, cmd);
    }

    #[test]
    fn event_and_batch_round_trip() {
        let evt = Event::MessageUpsert {
            message: Message {
                id: "m1".to_owned(),
                chat: "120363000@g.us".to_owned(),
                content: Content::Text {
                    text: "Hello TV".to_owned(),
                },
                ..Message::default()
            },
        };
        let encoded = encode_event(0, 7, &evt).unwrap();
        let (header, decoded) = decode_event(&encoded).unwrap();
        assert_eq!(header.flags, FLAG_EVENT);
        assert_eq!(decoded, evt);

        let batch = vec![
            evt,
            Event::InfoToast {
                message: "Synced".to_owned(),
            },
        ];
        let encoded_batch = encode_event_batch(1, 12, &batch).unwrap();
        let (batch_header, decoded_batch) = decode_event_batch(&encoded_batch).unwrap();
        assert_eq!(batch_header.flags, FLAG_EVENT_BATCH);
        assert_eq!(batch_header.account_slot, 1);
        assert_eq!(decoded_batch, batch);
    }

    #[test]
    fn rejects_schema_mismatch_and_bad_version() {
        let mut frame = encode_command(0, 1, &Command::EnterStandby).unwrap();
        let bad_hash = SCHEMA_HASH.wrapping_add(1).to_le_bytes();
        frame[16..20].copy_from_slice(&bad_hash);
        assert!(matches!(
            decode_command(&frame),
            Err(WireError::SchemaMismatch { .. })
        ));

        let mut bad_ver = encode_command(0, 1, &Command::Shutdown).unwrap();
        bad_ver[0] = WIRE_VERSION + 1;
        assert!(matches!(
            decode_command(&bad_ver),
            Err(WireError::UnsupportedVersion { .. })
        ));

        assert!(matches!(
            decode_command(&[1, 2, 3]),
            Err(WireError::TruncatedHeader { actual: 3 })
        ));
    }

    #[test]
    fn notification_respects_hide_preview() {
        let hidden = Event::notification_raised(
            "c1".to_owned(),
            "Alice".to_owned(),
            "Secret text".to_owned(),
            true,
            1_700_000_000,
        );
        match hidden {
            Event::NotificationRaised {
                preview,
                hide_preview,
                ..
            } => {
                assert!(hide_preview);
                assert!(preview.is_none());
            }
            _ => panic!("expected NotificationRaised"),
        }

        let visible = Event::notification_raised(
            "c1".to_owned(),
            "Alice".to_owned(),
            "Dinner at 7".to_owned(),
            false,
            1_700_000_000,
        );
        match visible {
            Event::NotificationRaised {
                preview,
                hide_preview,
                ..
            } => {
                assert!(!hide_preview);
                assert_eq!(preview.as_deref(), Some("Dinner at 7"));
            }
            _ => panic!("expected NotificationRaised"),
        }
    }

    #[test]
    fn v2_command_and_event_round_trip() {
        let commands = vec![
            Command::UnlockAccount {
                account_id: AccountId::first(),
                db_key: vec![0xab; 32],
            },
            Command::StartQrPairing,
            Command::DownloadMedia {
                chat_id: "15551234567@s.whatsapp.net".to_owned(),
                message_id: "msg-media-1".to_owned(),
                manual: true,
            },
            Command::CancelMedia {
                message_id: "msg-media-1".to_owned(),
            },
            Command::SetDemoMode { enabled: true },
        ];
        for (i, cmd) in commands.into_iter().enumerate() {
            let encoded = encode_command(0, i as u64, &cmd).unwrap();
            let (header, decoded) = decode_command(&encoded).unwrap();
            assert_eq!(header.opcode, cmd.opcode());
            assert_eq!(header.schema_hash, SCHEMA_HASH);
            assert_eq!(decoded, cmd);
        }

        let events = vec![
            Event::QrCode {
                payload: "2@qr-payload".to_owned(),
                expires_in_sec: 60,
            },
            Event::PairCode {
                code: "ABCD-1234".to_owned(),
            },
            Event::MediaProgress {
                message_id: "msg-media-1".to_owned(),
                percent: 42,
            },
            Event::MediaReady {
                message_id: "msg-media-1".to_owned(),
                local_path: "/data/media/clip.mp4".to_owned(),
                mime: "video/mp4".to_owned(),
            },
            Event::MediaFailed {
                message_id: "msg-media-1".to_owned(),
                reason: "network timeout".to_owned(),
            },
            Event::ChatPinResult { unlocked: true },
            Event::DemoModeState { enabled: false },
        ];
        for (i, evt) in events.into_iter().enumerate() {
            let encoded = encode_event(0, i as u64, &evt).unwrap();
            let (header, decoded) = decode_event(&encoded).unwrap();
            assert_eq!(header.opcode, evt.opcode());
            assert_eq!(header.schema_hash, SCHEMA_HASH);
            assert_eq!(decoded, evt);
        }
    }
}
