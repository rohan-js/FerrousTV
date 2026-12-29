//! Subscribed WhatsApp channel (`@newsletter`) management.
//!
//! - Lists followed channels via `client.newsletter().list_subscribed()` on every
//!   `E::Connected`, guarded by a monotonic `generation` counter so stale
//!   responses never overwrite newer state.
//! - Stores real channel names, `muted` state, and `mmg.whatsapp.net` direct-path
//!   preview/full picture references (validated against SSRF rules).
//! - Drops unfollowed empty `@newsletter` rows so stale unfollowed shells never
//!   linger in the Updates panel.
//! - Fetches channel message pages on demand via `client.newsletter().get_messages`.

use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use rusqlite::params;
use tokio::sync::mpsc;
use whatsapp_rust::download::DEFAULT_MEDIA_HOSTS;
use whatsapp_rust::features::{NewsletterMessage, NewsletterMetadata};
use whatsapp_rust::prelude::{Client, Jid};
use whatsapp_rust::wacore_binary::jid::JidExt;

use crate::archive::Archive;
use crate::backend::worker::WorkerInternal;
use crate::model::{Chat, ChatKind, Content, Delivery, Message};
use crate::safety;

/// Cached direct paths for a newsletter channel's avatar.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ChannelPicture {
    pub full: Option<String>,
    pub preview: Option<String>,
}

impl ChannelPicture {
    pub fn of(metadata: &NewsletterMetadata) -> Self {
        Self {
            full: metadata.picture_url.clone(),
            preview: metadata.preview_url.clone(),
        }
    }

    /// Preferred direct path for `full` vs preview, falling back to the other size.
    pub fn path(&self, full: bool) -> Option<&str> {
        let (wanted, other) = if full {
            (&self.full, &self.preview)
        } else {
            (&self.preview, &self.full)
        };
        wanted.as_deref().or(other.as_deref())
    }
}

/// Validates and expands a channel picture direct path into a safe HTTPS URL.
pub fn channel_picture_url(direct_path: &str) -> Option<String> {
    let candidate = if direct_path.starts_with("https://") {
        direct_path.to_owned()
    } else if direct_path.starts_with('/') {
        format!("https://{}{direct_path}", DEFAULT_MEDIA_HOSTS[0])
    } else {
        return None;
    };
    let safe = safety::preview_url(&candidate)?;
    if !safety::is_safe_media_host(&safe) {
        return None;
    }
    Some(safe)
}

/// Tracks channel subscription listing generation and cached picture metadata.
#[derive(Debug, Default)]
pub struct ChannelState {
    pub listed: bool,
    pub generation: u64,
    pictures: HashMap<String, ChannelPicture>,
}

impl ChannelState {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn clear(&mut self) {
        self.listed = false;
        self.pictures.clear();
    }

    /// Returns the remembered picture metadata for a channel JID (unless forced).
    pub fn remembered_picture(&self, jid: &str, force: bool) -> Option<ChannelPicture> {
        if force {
            None
        } else {
            self.pictures.get(jid).cloned()
        }
    }

    /// Spawns `client.newsletter().list_subscribed()` with a monotonic generation.
    pub fn spawn_list_subscribed(
        &mut self,
        client: Option<Arc<Client>>,
        internal_tx: &mpsc::UnboundedSender<WorkerInternal>,
    ) {
        let Some(client) = client else {
            return;
        };
        self.generation = self.generation.wrapping_add(1);
        let generation = self.generation;
        let tx = internal_tx.clone();
        tokio::spawn(async move {
            let result = client
                .newsletter()
                .list_subscribed()
                .await
                .map_err(|err| err.to_string());
            let _ = tx.send(WorkerInternal::ChannelsListed { generation, result });
        });
    }

    /// Applies a `list_subscribed()` result if its generation is still current.
    /// Returns the list of channel JIDs whose avatar changed (with `removed` flag).
    pub fn apply_subscribed(
        &mut self,
        generation: u64,
        metadata_list: &[NewsletterMetadata],
        archive: Option<&Archive>,
    ) -> Option<Vec<(String, bool)>> {
        if generation != self.generation {
            return None;
        }
        self.listed = true;
        let mut avatar_changes = Vec::new();
        let mut followed_ids = HashSet::with_capacity(metadata_list.len());

        for meta in metadata_list {
            let jid = meta.jid.to_non_ad_string();
            if !jid.ends_with("@newsletter") {
                continue;
            }
            followed_ids.insert(jid.clone());

            let pic = ChannelPicture::of(meta);
            let prev = self.pictures.insert(jid.clone(), pic.clone());
            if prev.as_ref().is_some_and(|p| p != &pic) {
                let removed = pic.path(true).is_none() && pic.path(false).is_none();
                avatar_changes.push((jid.clone(), removed));
            }

            if let Some(archive) = archive {
                let name = meta.name.trim();
                let muted_until: Option<i64> = match meta.muted {
                    Some(true) => Some(i64::MAX),
                    Some(false) => None,
                    None => None,
                };
                let _ = archive.conn().execute(
                    "INSERT INTO chats (id, kind, title, muted_until, read_only, last_timestamp)
                     VALUES (?1, 'newsletter', ?2, ?3, 1, 0)
                     ON CONFLICT(id) DO UPDATE SET
                         kind = 'newsletter',
                         title = CASE WHEN ?2 <> '' THEN ?2 ELSE chats.title END,
                         muted_until = CASE
                             WHEN ?4 = 1 THEN ?3
                             ELSE chats.muted_until
                         END,
                         read_only = 1;",
                    params![
                        &jid,
                        name,
                        muted_until,
                        i64::from(meta.muted.is_some()),
                    ],
                );
            }
        }

        if let Some(archive) = archive {
            drop_unfollowed_empty_channels(archive.conn(), &followed_ids);
        }

        Some(avatar_changes)
    }
}

/// Removes `@newsletter` rows that are neither followed nor have any archived messages.
pub fn drop_unfollowed_empty_channels(conn: &rusqlite::Connection, followed: &HashSet<String>) {
    let Ok(mut stmt) = conn.prepare_cached(
        "SELECT c.id FROM chats c
         WHERE c.id LIKE '%@newsletter'
           AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.chat = c.id LIMIT 1);",
    ) else {
        return;
    };
    let Ok(rows) = stmt.query_map([], |row| row.get::<_, String>(0)) else {
        return;
    };
    let to_delete: Vec<String> = rows
        .flatten()
        .filter(|id| !followed.contains(id))
        .collect();
    for id in to_delete {
        let _ = conn.execute("DELETE FROM chats WHERE id = ?1;", params![&id]);
    }
}

/// Spawns `client.newsletter().get_messages(&jid, count, before_server_id)`.
pub fn spawn_load_channel_messages(
    client: Arc<Client>,
    jid_str: String,
    count: u32,
    before_server_id: Option<u64>,
    internal_tx: mpsc::UnboundedSender<WorkerInternal>,
) {
    let clamped = count.clamp(1, 100);
    tokio::spawn(async move {
        let result = match jid_str.parse::<Jid>() {
            Ok(jid) => client
                .newsletter()
                .get_messages(jid, clamped, before_server_id)
                .await
                .map_err(|err| err.to_string()),
            Err(err) => Err(format!("invalid channel JID: {err}")),
        };
        let _ = internal_tx.send(WorkerInternal::ChannelMessagesLoaded {
            jid: jid_str,
            requested: clamped,
            result,
        });
    });
}

/// Converts a `NewsletterMessage` from `whatsapp-rust` into FerrousTV's wire `Message`.
pub fn newsletter_message_to_model(
    chat_id: &str,
    channel_name: &str,
    item: &NewsletterMessage,
    extract_content: impl Fn(&whatsapp_rust::prelude::wa::Message) -> Content,
) -> Message {
    let msg_id = item
        .message_id
        .as_ref()
        .map(ToString::to_string)
        .unwrap_or_else(|| format!("srv-{}", item.server_id));
    let content = match item.message.as_ref() {
        Some(proto) => extract_content(proto),
        None => Content::Revoked { by_admin: true },
    };
    Message {
        id: msg_id,
        chat: chat_id.to_owned(),
        sender: chat_id.to_owned(),
        sender_name: if channel_name.is_empty() {
            "Channel".to_owned()
        } else {
            channel_name.to_owned()
        },
        from_me: item.is_sender,
        timestamp: item.timestamp.min(i64::MAX as u64) as i64,
        history_order: item.server_id.min(i64::MAX as u64) as i64,
        content,
        status: Delivery::Delivered,
        ..Message::default()
    }
}

/// Maps a channel archive row to a wire `Chat` with `ChatKind::Newsletter`.
pub fn channel_chat_fallback(mut chat: Chat) -> Chat {
    chat.kind = ChatKind::Newsletter;
    chat.read_only = true;
    if chat.name.trim().is_empty() || chat.name.ends_with("@newsletter") {
        chat.name = "Channel".to_owned();
    }
    chat
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn channel_picture_url_validates_host() {
        let ok = channel_picture_url("/v/t61.24694-24/abc.jpg?oh=1&oe=2");
        assert_eq!(
            ok.as_deref(),
            Some("https://mmg.whatsapp.net/v/t61.24694-24/abc.jpg?oh=1&oe=2")
        );
        assert!(channel_picture_url("http://127.0.0.1/evil.jpg").is_none());
        assert!(channel_picture_url("relative/without/slash.jpg").is_none());
    }
}
