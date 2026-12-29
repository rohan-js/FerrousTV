//! Stale-while-revalidate preview avatar fetcher with LRU disk cache
//! capped for low-RAM Android TV devices.
//!
//! - Freshness: `AVATAR_FRESH = 24h`, revalidate window `AVATAR_REVALIDATE = 15m`.
//! - Concurrency cap: `AVATARS_IN_FLIGHT = 4`.
//! - 429 rate-limit `Pace`: exponential backoff `30s -> 15m`.
//! - Byte-compare no-change skip so identical images do not trigger redundant UI reloads.
//! - Invalidates cached files on `E::PictureUpdate`.
//! - LRU disk cache capped at `MAX_CACHE_FILES = 200` files / `MAX_CACHE_BYTES = 10 MiB`.

use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use ring::digest::{digest, SHA256};
use tokio::sync::mpsc;
use tokio::task::AbortHandle;
use whatsapp_rust::http::HttpRequest;
use whatsapp_rust::prelude::{Client, Jid};
use whatsapp_rust::{ProfilePictureRequest, ProfilePictureTarget, ProfilePictureType};

use crate::backend::worker::channels::{channel_picture_url, ChannelPicture};
use crate::backend::worker::WorkerInternal;
use crate::safety;

/// Freshness window before an avatar is re-validated in the background.
pub const AVATAR_FRESH: Duration = Duration::from_secs(24 * 60 * 60);

/// Minimum spacing between background revalidations for the same avatar.
pub const AVATAR_REVALIDATE: Duration = Duration::from_secs(15 * 60);

/// Maximum simultaneous avatar network requests.
pub const AVATARS_IN_FLIGHT: usize = 4;

/// Per-request timeout for avatar lookups and downloads.
pub const AVATAR_TIMEOUT: Duration = Duration::from_secs(15);

/// Maximum avatar files retained on disk (TV eMMC budget).
pub const MAX_CACHE_FILES: usize = 200;

/// Maximum total avatar cache size on disk (10 MiB).
pub const MAX_CACHE_BYTES: u64 = 10 * 1024 * 1024;

/// Maximum single avatar payload accepted (2 MiB).
const MAX_SINGLE_AVATAR_BYTES: usize = 2 * 1024 * 1024;

/// Initial 429 backoff (30s).
const PACE_INITIAL: Duration = Duration::from_secs(30);

/// Maximum 429 backoff (15m).
const PACE_MAX: Duration = Duration::from_secs(15 * 60);

/// Exponential rate-limit backoff tracker for profile-picture lookups.
#[derive(Debug, Default)]
struct Pace {
    attempts: u32,
    next_allowed_at: Option<Instant>,
}

impl Pace {
    fn is_ready(&self, now: Instant) -> bool {
        self.next_allowed_at.map_or(true, |at| now >= at)
    }

    fn on_rate_limited(&mut self, now: Instant) -> Duration {
        let shift = self.attempts.min(10);
        let secs = PACE_INITIAL
            .as_secs()
            .saturating_mul(1u64 << shift)
            .min(PACE_MAX.as_secs());
        let delay = Duration::from_secs(secs);
        self.attempts = self.attempts.saturating_add(1);
        self.next_allowed_at = Some(now + delay);
        delay
    }

    fn on_ok(&mut self) {
        self.attempts = 0;
        self.next_allowed_at = None;
    }
}

/// Request waiting in the avatar fetch queue.
#[derive(Debug, Clone)]
struct PendingAvatar {
    jid: String,
    full: bool,
    force: bool,
    channel_pic: Option<ChannelPicture>,
}

/// Manages stale-while-revalidate avatar downloads and bounded LRU storage.
#[derive(Debug, Default)]
pub struct AvatarManager {
    cache_dir: Option<PathBuf>,
    pace: Pace,
    in_flight: HashMap<(String, bool), (u64, AbortHandle)>,
    pending: VecDeque<PendingAvatar>,
    pending_keys: HashSet<(String, bool)>,
    last_attempt: HashMap<(String, bool), Instant>,
    next_lookup_id: u64,
}

impl AvatarManager {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn set_cache_dir(&mut self, dir: PathBuf) {
        self.cache_dir = Some(dir);
    }

    pub fn clear(&mut self) {
        for (_, (_, handle)) in self.in_flight.drain() {
            handle.abort();
        }
        self.pending.clear();
        self.pending_keys.clear();
        self.last_attempt.clear();
        self.pace.on_ok();
    }

    /// Computes the deterministic SHA-256 cache file path for `(jid, full)`.
    pub fn avatar_path(&self, jid: &str, full: bool) -> Option<PathBuf> {
        let dir = self.cache_dir.as_ref()?;
        let size = if full { "full" } else { "prev" };
        let hash = digest(&SHA256, format!("{jid}:{size}").as_bytes());
        let name = format!("{}.jpg", hex::encode(&hash.as_ref()[..12]));
        Some(dir.join(name))
    }

    /// Invalidates cached copies for `jid` (both preview and full) and optionally
    /// schedules a forced refresh when the picture changed rather than being removed.
    pub fn invalidate(&mut self, jid: &str, removed: bool) {
        for full in [false, true] {
            let key = (jid.to_owned(), full);
            if let Some((_, handle)) = self.in_flight.remove(&key) {
                handle.abort();
            }
            self.last_attempt.remove(&key);
            if let Some(path) = self.avatar_path(jid, full) {
                let _ = std::fs::remove_file(path);
            }
        }
        if !removed {
            self.enqueue(jid, false, true, None);
        }
    }

    /// Returns an existing cached path if present and non-empty, along with whether a
    /// background revalidation/fetch should be scheduled.
    pub fn lookup_cached(&self, jid: &str, full: bool, force: bool) -> (Option<PathBuf>, bool) {
        let Some(path) = self.avatar_path(jid, full) else {
            return (None, false);
        };
        let meta = std::fs::metadata(&path).ok();
        let age = meta
            .as_ref()
            .and_then(|m| m.modified().ok())
            .and_then(|m| m.elapsed().ok());
        let existing = meta.filter(|m| m.len() > 0).map(|_| path);
        let due = match (force, age) {
            (true, _) => true,
            (false, Some(elapsed)) => elapsed >= AVATAR_FRESH,
            (false, None) => true,
        };
        (existing, due)
    }

    /// Queues an avatar lookup if not already queued or in-flight.
    pub fn enqueue(
        &mut self,
        jid: &str,
        full: bool,
        force: bool,
        channel_pic: Option<ChannelPicture>,
    ) {
        let key = (jid.to_owned(), full);
        if self.in_flight.contains_key(&key) {
            return;
        }
        if !force {
            if let Some(last) = self.last_attempt.get(&key) {
                if last.elapsed() < AVATAR_REVALIDATE {
                    return;
                }
            }
        }
        if self.pending_keys.contains(&key) {
            if force {
                if let Some(item) = self
                    .pending
                    .iter_mut()
                    .find(|p| p.jid == jid && p.full == full)
                {
                    item.force = true;
                    if channel_pic.is_some() {
                        item.channel_pic = channel_pic;
                    }
                }
            }
            return;
        }
        self.pending_keys.insert(key);
        self.pending.push_back(PendingAvatar {
            jid: jid.to_owned(),
            full,
            force,
            channel_pic,
        });
    }

    /// Launches queued avatar fetches up to [`AVATARS_IN_FLIGHT`], respecting 429 `Pace`.
    pub fn pump(
        &mut self,
        client: Option<Arc<Client>>,
        self_jids: &[Jid],
        now: Instant,
        internal_tx: &mpsc::UnboundedSender<WorkerInternal>,
    ) {
        if !self.pace.is_ready(now) || self.in_flight.len() >= AVATARS_IN_FLIGHT {
            return;
        }
        let Some(client) = client else {
            return;
        };
        while self.in_flight.len() < AVATARS_IN_FLIGHT {
            let Some(req) = self.pending.pop_front() else {
                break;
            };
            let key = (req.jid.clone(), req.full);
            self.pending_keys.remove(&key);
            let Some(dest_path) = self.avatar_path(&req.jid, req.full) else {
                continue;
            };
            self.last_attempt.insert(key.clone(), now);
            self.next_lookup_id = self.next_lookup_id.wrapping_add(1);
            let lookup_id = self.next_lookup_id;

            let is_channel = req.jid.ends_with("@newsletter");
            let is_group = req.jid.ends_with("@g.us");
            let is_self = self_jids.iter().any(|j| j.to_string() == req.jid);
            let candidates: Vec<Jid> = if is_self {
                self_jids.to_vec()
            } else if let Ok(jid) = req.jid.parse::<Jid>() {
                vec![jid]
            } else {
                continue;
            };

            let client_clone = client.clone();
            let tx = internal_tx.clone();
            let jid_str = req.jid.clone();
            let full = req.full;
            let channel_pic = req.channel_pic;
            let cache_dir = self.cache_dir.clone();

            let handle = tokio::spawn(async move {
                let res = tokio::time::timeout(AVATAR_TIMEOUT, async {
                    let url_opt = if is_channel {
                        let pic = match channel_pic {
                            Some(p) => p,
                            None => {
                                let meta = client_clone
                                    .newsletter()
                                    .get_metadata(&candidates[0])
                                    .await
                                    .map_err(|e| (e.to_string(), false))?;
                                ChannelPicture::of(&meta)
                            }
                        };
                        pic.path(full).and_then(channel_picture_url)
                    } else {
                        let mut found_url = None;
                        'outer: for candidate in &candidates {
                            let target = if is_group {
                                ProfilePictureTarget::Group(candidate)
                            } else {
                                ProfilePictureTarget::Contact(candidate)
                            };
                            for use_preview in [!full, false] {
                                let size = if use_preview {
                                    ProfilePictureType::Preview
                                } else {
                                    ProfilePictureType::Full
                                };
                                match client_clone
                                    .pictures()
                                    .lookup(ProfilePictureRequest::new(target, size))
                                    .await
                                {
                                    Ok(lookup) => {
                                        if let Some(found) = lookup.into_found() {
                                            if let Some(safe) = safety::preview_url(&found.url) {
                                                found_url = Some(safe);
                                                break 'outer;
                                            }
                                        }
                                    }
                                    Err(err) => {
                                        let msg = err.to_string();
                                        let limited = msg.contains("429")
                                            || msg.to_ascii_lowercase().contains("rate");
                                        if limited {
                                            return Err((msg, true));
                                        }
                                    }
                                }
                            }
                        }
                        found_url
                    };

                    let Some(url) = url_opt else {
                        return Ok(None);
                    };
                    let resp = client_clone
                        .http_client()
                        .execute(HttpRequest::get(url))
                        .await
                        .map_err(|e| (e.to_string(), false))?;
                    if resp.status_code == 429 {
                        return Err(("HTTP 429 rate limited".to_owned(), true));
                    }
                    if resp.status_code != 200 {
                        return Err((format!("HTTP {}", resp.status_code), false));
                    }
                    if resp.body.is_empty() || resp.body.len() > MAX_SINGLE_AVATAR_BYTES {
                        return Ok(None);
                    }
                    Ok(Some(resp.body))
                })
                .await;

                match res {
                    Ok(Ok(Some(bytes))) => {
                        let stored = tokio::task::spawn_blocking(move || {
                            let changed = store_avatar_bytes(&dest_path, &bytes)?;
                            if let Some(dir) = cache_dir.as_deref() {
                                enforce_lru_cap(dir, MAX_CACHE_FILES, MAX_CACHE_BYTES);
                            }
                            Ok::<(PathBuf, bool), String>((dest_path, changed))
                        })
                        .await
                        .ok()
                        .and_then(Result::ok);

                        let _ = tx.send(WorkerInternal::AvatarFetched {
                            lookup_id,
                            jid: jid_str,
                            full,
                            path: stored.map(|(p, _)| p.to_string_lossy().into_owned()),
                            rate_limited: false,
                        });
                    }
                    Ok(Ok(None)) => {
                        let _ = tx.send(WorkerInternal::AvatarFetched {
                            lookup_id,
                            jid: jid_str,
                            full,
                            path: None,
                            rate_limited: false,
                        });
                    }
                    Ok(Err((err, limited))) => {
                        log::debug!("avatar fetch failed for {jid_str}: {err}");
                        let _ = tx.send(WorkerInternal::AvatarFetched {
                            lookup_id,
                            jid: jid_str,
                            full,
                            path: None,
                            rate_limited: limited,
                        });
                    }
                    Err(_) => {
                        log::debug!("avatar fetch timed out for {jid_str}");
                        let _ = tx.send(WorkerInternal::AvatarFetched {
                            lookup_id,
                            jid: jid_str,
                            full,
                            path: None,
                            rate_limited: false,
                        });
                    }
                }
            })
            .abort_handle();

            self.in_flight.insert(key, (lookup_id, handle));
        }
    }

    /// Completes an in-flight lookup, returning `true` if it matched the current generation.
    pub fn on_fetched(
        &mut self,
        lookup_id: u64,
        jid: &str,
        full: bool,
        rate_limited: bool,
        now: Instant,
    ) -> bool {
        let key = (jid.to_owned(), full);
        let current = self
            .in_flight
            .get(&key)
            .is_some_and(|(id, _)| *id == lookup_id);
        if current {
            self.in_flight.remove(&key);
        }
        if rate_limited {
            let delay = self.pace.on_rate_limited(now);
            log::warn!("avatar lookup rate-limited; backing off {delay:?}");
        } else {
            self.pace.on_ok();
        }
        current
    }
}

/// Byte-compares against the existing file and writes atomically (`.tmp` -> `rename`)
/// only when the content actually changed. Returns `true` if bytes changed.
fn store_avatar_bytes(path: &Path, bytes: &[u8]) -> Result<bool, String> {
    if let Ok(existing) = std::fs::read(path) {
        if existing == bytes {
            return Ok(false);
        }
    }
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = path.with_extension("jpg.tmp");
    std::fs::write(&tmp, bytes).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, path).map_err(|e| {
        let _ = std::fs::remove_file(&tmp);
        e.to_string()
    })?;
    Ok(true)
}

/// Evicts oldest avatar files when total count or byte size exceeds caps.
fn enforce_lru_cap(dir: &Path, max_files: usize, max_bytes: u64) {
    let Ok(read_dir) = std::fs::read_dir(dir) else {
        return;
    };
    let mut entries: Vec<(PathBuf, u64, SystemTime)> = Vec::new();
    let mut total_bytes = 0u64;
    for entry in read_dir.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("jpg") {
            continue;
        }
        if let Ok(meta) = entry.metadata() {
            let size = meta.len();
            let modified = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
            total_bytes = total_bytes.saturating_add(size);
            entries.push((path, size, modified));
        }
    }
    if entries.len() <= max_files && total_bytes <= max_bytes {
        return;
    }
    entries.sort_by_key(|(_, _, modified)| *modified);
    let mut remaining_files = entries.len();
    for (path, size, _) in entries {
        if remaining_files <= max_files && total_bytes <= max_bytes {
            break;
        }
        if std::fs::remove_file(&path).is_ok() {
            remaining_files = remaining_files.saturating_sub(1);
            total_bytes = total_bytes.saturating_sub(size);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn byte_compare_skips_redundant_write() {
        let dir = tempdir().unwrap();
        let file = dir.path().join("abc.jpg");
        assert!(store_avatar_bytes(&file, b"img1").unwrap());
        assert!(!store_avatar_bytes(&file, b"img1").unwrap());
        assert!(store_avatar_bytes(&file, b"img2").unwrap());
        assert_eq!(std::fs::read(&file).unwrap(), b"img2");
    }

    #[test]
    fn lru_cap_evicts_oldest() {
        let dir = tempdir().unwrap();
        for i in 0..5 {
            let p = dir.path().join(format!("f{i}.jpg"));
            std::fs::write(&p, vec![0u8; 10]).unwrap();
        }
        enforce_lru_cap(dir.path(), 3, 1024);
        let kept = std::fs::read_dir(dir.path()).unwrap().count();
        assert_eq!(kept, 3);
    }
}
