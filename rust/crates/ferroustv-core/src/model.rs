//! Core domain types for FerrousTV, modeled cleanly for WhatsApp on Android TV.

use std::fmt;

use serde::{Deserialize, Serialize};

/// Default quick-reply suggestions tuned for TV remote / D-pad input.
pub const DEFAULT_QUICK_REPLIES: [&str; 7] = [
    "👍",
    "OK",
    "On my way",
    "Can't talk now",
    "Call me",
    "Yes",
    "No",
];

/// Validated account identifier (non-empty ASCII digits, no leading `'0'`).
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub struct AccountId(String);

impl AccountId {
    /// Maximum length accepted for an account identifier string.
    pub const MAX_LEN: usize = 32;

    /// Returns `true` when `value` is non-empty, contains only ASCII digits,
    /// has no leading `'0'`, and fits within [`Self::MAX_LEN`].
    pub fn is_safe(value: &str) -> bool {
        !value.is_empty()
            && value.len() <= Self::MAX_LEN
            && !value.starts_with('0')
            && value.bytes().all(|b| b.is_ascii_digit())
    }

    /// Parses and validates an account identifier.
    pub fn parse(value: impl Into<String>) -> Option<Self> {
        let s = value.into();
        if Self::is_safe(&s) {
            Some(Self(s))
        } else {
            None
        }
    }

    /// Returns the default first account identifier (`"1"`).
    pub fn first() -> Self {
        Self("1".to_owned())
    }

    /// Borrows the underlying identifier string.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl fmt::Display for AccountId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl From<AccountId> for String {
    fn from(id: AccountId) -> Self {
        id.0
    }
}

impl TryFrom<String> for AccountId {
    type Error = &'static str;

    fn try_from(value: String) -> Result<Self, Self::Error> {
        Self::parse(value).ok_or("invalid AccountId: expected non-empty ASCII digits without leading zero")
    }
}

/// WhatsApp chat JID string.
pub type ChatId = String;

/// Broad classification of a WhatsApp chat derived from its JID.
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ChatKind {
    #[default]
    Direct,
    Group,
    Broadcast,
    Newsletter,
}

impl ChatKind {
    /// Classifies a chat JID into direct, group, broadcast, or newsletter channel.
    pub fn from_id(id: &str) -> Self {
        if id.ends_with("@g.us") {
            Self::Group
        } else if id.ends_with("@broadcast") {
            Self::Broadcast
        } else if id.ends_with("@newsletter") {
            Self::Newsletter
        } else {
            Self::Direct
        }
    }

    pub fn is_channel(self) -> bool {
        self == Self::Newsletter
    }
}

/// Delivery receipt progression for an outbound message.
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Delivery {
    #[default]
    None,
    Pending,
    Sent,
    Delivered,
    Read,
    Played,
    Failed,
}

/// Summary row for a chat in the archive and conversation list.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Chat {
    pub id: ChatId,
    pub name: String,
    pub kind: ChatKind,
    pub avatar_hash: Option<String>,
    pub last_text: String,
    pub last_sender: Option<String>,
    pub last_from_me: bool,
    pub last_status: Delivery,
    pub last_timestamp: i64,
    pub unread: u32,
    pub marked_unread: bool,
    pub archived: bool,
    pub pinned: bool,
    pub pinned_at: i64,
    pub muted_until: i64,
    pub favorite: bool,
    pub locked: bool,
    pub left: bool,
    pub read_only: bool,
    pub unread_mention: bool,
    pub voice_speed: f32,
    pub draft: Option<String>,
    pub disappearing_timer: u32,
}

impl Default for Chat {
    fn default() -> Self {
        Self {
            id: String::new(),
            name: String::new(),
            kind: ChatKind::Direct,
            avatar_hash: None,
            last_text: String::new(),
            last_sender: None,
            last_from_me: false,
            last_status: Delivery::None,
            last_timestamp: 0,
            unread: 0,
            marked_unread: false,
            archived: false,
            pinned: false,
            pinned_at: 0,
            muted_until: 0,
            favorite: false,
            locked: false,
            left: false,
            read_only: false,
            unread_mention: false,
            voice_speed: 1.0,
            draft: None,
            disappearing_timer: 0,
        }
    }
}

/// Quoted reply reference attached to a message.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Quoted {
    pub id: String,
    pub sender: String,
    pub sender_name: String,
    pub preview: String,
}

/// Single emoji reaction on a message.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Reaction {
    pub emoji: String,
    pub sender: String,
    pub from_me: bool,
    pub timestamp: i64,
}

/// Resolved `@mention` reference inside a message.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct MentionRef {
    pub jid: String,
    pub display_name: String,
}

/// Terminal or live status of a voice/video call.
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CallStatus {
    #[default]
    Ringing,
    Connecting,
    Active,
    Ended,
    Missed,
    Declined,
    Busy,
    Failed,
}

/// Message payload (externally tagged for compatibility with both `postcard` and JSON).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Content {
    Text {
        text: String,
    },
    Image {
        caption: Option<String>,
        mime: String,
        size: u64,
        width: u32,
        height: u32,
        local_path: Option<String>,
        view_once: bool,
    },
    Video {
        caption: Option<String>,
        mime: String,
        size: u64,
        duration_secs: u32,
        width: u32,
        height: u32,
        local_path: Option<String>,
        gif: bool,
        view_once: bool,
    },
    Audio {
        mime: String,
        size: u64,
        duration_secs: u32,
        voice_note: bool,
        waveform: Vec<u8>,
        local_path: Option<String>,
        played: bool,
    },
    Document {
        file_name: String,
        caption: Option<String>,
        mime: String,
        size: u64,
        page_count: u32,
        local_path: Option<String>,
    },
    Sticker {
        mime: String,
        animated: bool,
        local_path: Option<String>,
    },
    Location {
        latitude: f64,
        longitude: f64,
        name: Option<String>,
        address: Option<String>,
        live: bool,
    },
    Contact {
        display_name: String,
        vcard: String,
    },
    Poll {
        question: String,
        options: Vec<String>,
        multi_select: bool,
        selected: Vec<u32>,
    },
    Call {
        video: bool,
        status: CallStatus,
        duration_secs: u32,
    },
    DisappearingTimer {
        seconds: u32,
    },
    Revoked {
        by_admin: bool,
    },
    Unsupported {
        hint: String,
    },
    PhoneOnly {
        reason: String,
    },
    Interactive {
        title: String,
        body: String,
        footer: Option<String>,
    },
}

impl Content {
    /// Produces a short single-line preview suitable for chat lists.
    ///
    /// **Privacy warning:** The returned string may contain user message content
    /// and PII — do **not** write it to logs.
    pub fn preview_text(&self) -> String {
        match self {
            Self::Text { text } => text.clone(),
            Self::Image { caption, .. } => caption
                .as_deref()
                .filter(|s| !s.is_empty())
                .map(|c| format!("Photo: {c}"))
                .unwrap_or_else(|| "Photo".to_owned()),
            Self::Video { caption, gif, .. } => {
                let label = if *gif { "GIF" } else { "Video" };
                caption
                    .as_deref()
                    .filter(|s| !s.is_empty())
                    .map(|c| format!("{label}: {c}"))
                    .unwrap_or_else(|| label.to_owned())
            }
            Self::Audio { voice_note, .. } => {
                if *voice_note {
                    "Voice message".to_owned()
                } else {
                    "Audio".to_owned()
                }
            }
            Self::Document { file_name, .. } => format!("Document: {file_name}"),
            Self::Sticker { .. } => "Sticker".to_owned(),
            Self::Location { name, live, .. } => {
                if let Some(name) = name.as_deref().filter(|s| !s.is_empty()) {
                    format!("Location: {name}")
                } else if *live {
                    "Live location".to_owned()
                } else {
                    "Location".to_owned()
                }
            }
            Self::Contact { display_name, .. } => format!("Contact: {display_name}"),
            Self::Poll { question, .. } => format!("Poll: {question}"),
            Self::Call { video, status, .. } => {
                let kind = if *video { "Video call" } else { "Voice call" };
                match status {
                    CallStatus::Missed => format!("Missed {kind}"),
                    CallStatus::Declined => format!("Declined {kind}"),
                    _ => kind.to_owned(),
                }
            }
            Self::DisappearingTimer { seconds } => {
                if *seconds == 0 {
                    "Disappearing messages turned off".to_owned()
                } else {
                    format!("Disappearing messages: {seconds}s")
                }
            }
            Self::Revoked { .. } => "This message was deleted".to_owned(),
            Self::Unsupported { hint } => {
                if hint.is_empty() {
                    "Unsupported message".to_owned()
                } else {
                    hint.clone()
                }
            }
            Self::PhoneOnly { reason } => {
                if reason.is_empty() {
                    "Open on your phone to view".to_owned()
                } else {
                    reason.clone()
                }
            }
            Self::Interactive { title, body, .. } => {
                if !title.is_empty() {
                    title.clone()
                } else {
                    body.clone()
                }
            }
        }
    }
}

/// Full persisted message record.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Message {
    pub id: String,
    pub chat: ChatId,
    pub sender: String,
    pub sender_name: String,
    pub from_me: bool,
    pub timestamp: i64,
    pub history_order: i64,
    pub content: Content,
    pub status: Delivery,
    pub quoted: Option<Quoted>,
    pub reactions: Vec<Reaction>,
    pub edited: bool,
    pub mentions: Vec<MentionRef>,
    pub forwarded: bool,
    pub starred: bool,
    pub pinned: bool,
    pub has_thumbnail: bool,
}

impl Default for Message {
    fn default() -> Self {
        Self {
            id: String::new(),
            chat: String::new(),
            sender: String::new(),
            sender_name: String::new(),
            from_me: false,
            timestamp: 0,
            history_order: 0,
            content: Content::Text {
                text: String::new(),
            },
            status: Delivery::None,
            quoted: None,
            reactions: Vec::new(),
            edited: false,
            mentions: Vec::new(),
            forwarded: false,
            starred: false,
            pinned: false,
            has_thumbnail: false,
        }
    }
}

/// Connection / linking lifecycle of an account session (externally tagged for `postcard`).
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LinkStatus {
    #[default]
    Starting,
    Unlinked {
        qr: Option<String>,
        pair_code: Option<String>,
        pairing_phone: Option<String>,
    },
    Connecting,
    Connected,
    Disconnected {
        reason: String,
    },
    LoggedOut,
    Failed(String),
}

impl fmt::Debug for LinkStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Starting => f.write_str("Starting"),
            Self::Unlinked {
                qr,
                pair_code,
                pairing_phone,
            } => f
                .debug_struct("Unlinked")
                .field("qr", &qr.as_ref().map(|_| "[REDACTED]"))
                .field("pair_code", &pair_code.as_ref().map(|_| "[REDACTED]"))
                .field(
                    "pairing_phone",
                    &pairing_phone.as_ref().map(|_| "[REDACTED]"),
                )
                .finish(),
            Self::Connecting => f.write_str("Connecting"),
            Self::Connected => f.write_str("Connected"),
            Self::Disconnected { reason } => f
                .debug_struct("Disconnected")
                .field("reason", reason)
                .finish(),
            Self::LoggedOut => f.write_str("LoggedOut"),
            Self::Failed(reason) => f.debug_tuple("Failed").field(reason).finish(),
        }
    }
}

/// Brief account roster entry exposed to the UI.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AccountSummary {
    pub id: AccountId,
    pub slot: u32,
    pub label: String,
    pub phone: Option<String>,
    pub link_status: LinkStatus,
    pub active: bool,
}

impl fmt::Debug for AccountSummary {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("AccountSummary")
            .field("id", &self.id)
            .field("slot", &self.slot)
            .field("label", &self.label)
            .field("phone", &self.phone.as_ref().map(|_| "[REDACTED]"))
            .field("link_status", &self.link_status)
            .field("active", &self.active)
            .finish()
    }
}

/// UI color scheme preference.
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ThemeMode {
    #[default]
    Dark,
    Light,
}

/// Device-wide FerrousTV settings shared across accounts.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Settings {
    pub theme_mode: ThemeMode,
    pub language_code: String,
    pub background_sync_enabled: bool,
    pub notification_hide_preview: bool,
    pub experimental_group_calls: bool,
    pub quick_replies: Vec<String>,
    pub app_lock_hash: Option<String>,
    pub chat_lock_code_hash: Option<String>,
}

impl fmt::Debug for Settings {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Settings")
            .field("theme_mode", &self.theme_mode)
            .field("language_code", &self.language_code)
            .field("background_sync_enabled", &self.background_sync_enabled)
            .field("notification_hide_preview", &self.notification_hide_preview)
            .field("experimental_group_calls", &self.experimental_group_calls)
            .field("quick_replies", &self.quick_replies)
            .field(
                "app_lock_hash",
                &self.app_lock_hash.as_ref().map(|_| "[REDACTED]"),
            )
            .field(
                "chat_lock_code_hash",
                &self.chat_lock_code_hash.as_ref().map(|_| "[REDACTED]"),
            )
            .finish()
    }
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            theme_mode: ThemeMode::Dark,
            language_code: "en".to_owned(),
            background_sync_enabled: false,
            notification_hide_preview: true,
            experimental_group_calls: false,
            quick_replies: DEFAULT_QUICK_REPLIES
                .iter()
                .map(|s| (*s).to_owned())
                .collect(),
            app_lock_hash: None,
            chat_lock_code_hash: None,
        }
    }
}

/// Per-account settings persisted independently per WhatsApp account.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct AccountSettings {
    pub send_read_receipts: bool,
    pub send_typing: bool,
    pub auto_download: bool,
    pub last_chat: Option<ChatId>,
    pub notifications: bool,
    pub voice_speed: f32,
}

impl Default for AccountSettings {
    fn default() -> Self {
        Self {
            send_read_receipts: true,
            send_typing: true,
            auto_download: false,
            last_chat: None,
            notifications: true,
            voice_speed: 1.0,
        }
    }
}

/// Full-text search hit returned by the archive.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SearchHit {
    pub chat_id: ChatId,
    pub message_id: String,
    pub sender_name: String,
    pub snippet: String,
    pub timestamp: i64,
}

/// Active call snapshot emitted to the UI.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct CallSnapshot {
    pub call_id: String,
    pub peer_jid: String,
    pub peer_name: String,
    pub video: bool,
    pub incoming: bool,
    pub status: CallStatus,
    pub muted: bool,
    pub camera_on: bool,
    pub duration_secs: u32,
}

/// Persisted WhatsApp status update (`status@broadcast`) emitted to Updates panel.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct StatusUpdate {
    pub id: String,
    pub sender: String,
    pub sender_name: String,
    pub timestamp: i64,
    pub from_me: bool,
    pub kind: String,
    pub caption: String,
    pub background_argb: u32,
    pub viewed: bool,
    pub has_thumbnail: bool,
    pub local_path: Option<String>,
    pub mime: String,
}

/// Call history row emitted to Calls panel.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct CallLogEntry {
    pub id: String,
    pub peer_jid: String,
    pub peer_name: String,
    pub timestamp: i64,
    pub video: bool,
    pub incoming: bool,
    pub status: CallStatus,
    pub duration_secs: u32,
}

/// Own linked user profile summary for nav rail and header.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProfileSummary {
    pub name: String,
    pub phone: String,
    pub initials: String,
    pub avatar_path: Option<String>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn account_id_safety() {
        assert!(AccountId::is_safe("1"));
        assert!(AccountId::is_safe("42"));
        assert!(AccountId::is_safe("1234567890"));
        assert_eq!(AccountId::first().as_str(), "1");
        assert!(AccountId::parse("7").is_some());

        assert!(!AccountId::is_safe(""));
        assert!(!AccountId::is_safe("0"));
        assert!(!AccountId::is_safe("01"));
        assert!(!AccountId::is_safe("1a"));
        assert!(!AccountId::is_safe("-1"));
        assert!(!AccountId::is_safe("1/2"));
        assert!(!AccountId::is_safe(" 1"));
        assert!(!AccountId::is_safe(&"1".repeat(AccountId::MAX_LEN + 1)));
        assert!(AccountId::parse("0123").is_none());
    }

    #[test]
    fn chat_kind_classification() {
        assert_eq!(ChatKind::from_id("15551234567@s.whatsapp.net"), ChatKind::Direct);
        assert_eq!(ChatKind::from_id("12345@lid"), ChatKind::Direct);
        assert_eq!(ChatKind::from_id("120363000000000000@g.us"), ChatKind::Group);
        assert_eq!(ChatKind::from_id("status@broadcast"), ChatKind::Broadcast);
        assert_eq!(ChatKind::from_id("12345@broadcast"), ChatKind::Broadcast);
    }

    #[test]
    fn settings_defaults_match_tv_privacy_posture() {
        let s = Settings::default();
        assert_eq!(s.theme_mode, ThemeMode::Dark);
        assert!(!s.background_sync_enabled);
        assert!(s.notification_hide_preview);
        assert!(!s.experimental_group_calls);
        assert_eq!(s.quick_replies.len(), 7);
        assert_eq!(s.quick_replies[0], "👍");
        assert_eq!(s.quick_replies[6], "No");
    }

    #[test]
    fn redacted_debug_omits_secrets_and_pii() {
        let status = LinkStatus::Unlinked {
            qr: Some("SECRET_QR_TOKEN".to_owned()),
            pair_code: Some("1234-5678".to_owned()),
            pairing_phone: Some("+15550001111".to_owned()),
        };
        let status_dbg = format!("{status:?}");
        assert!(!status_dbg.contains("SECRET_QR_TOKEN"));
        assert!(!status_dbg.contains("1234-5678"));
        assert!(!status_dbg.contains("+15550001111"));
        assert!(status_dbg.contains("[REDACTED]"));

        let acct = AccountSummary {
            id: AccountId::first(),
            slot: 0,
            label: "Primary".to_owned(),
            phone: Some("+15559998888".to_owned()),
            link_status: status,
            active: true,
        };
        let acct_dbg = format!("{acct:?}");
        assert!(!acct_dbg.contains("+15559998888"));
        assert!(acct_dbg.contains("[REDACTED]"));

        let settings = Settings {
            app_lock_hash: Some("HASH_APP_SECRET".to_owned()),
            chat_lock_code_hash: Some("HASH_CHAT_SECRET".to_owned()),
            ..Settings::default()
        };
        let settings_dbg = format!("{settings:?}");
        assert!(!settings_dbg.contains("HASH_APP_SECRET"));
        assert!(!settings_dbg.contains("HASH_CHAT_SECRET"));
        assert!(settings_dbg.contains("[REDACTED]"));
    }
}
