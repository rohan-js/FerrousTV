//! Ordered favorite chat list sync queue with `overtaken` flag and capped
//! exponential backoff (`30s` → `15m`).
//!
//! Because favorite chats are an ordered list, a newer snapshot always supersedes
//! any older in-flight snapshot. Setting `overtaken = true` allows the completion
//! handler to discard stale results and immediately schedule the latest list.

use std::time::{Duration, Instant};

/// Initial retry delay after a failed favorite-list sync attempt.
pub const INITIAL_BACKOFF: Duration = Duration::from_secs(30);

/// Maximum retry delay (15 minutes).
pub const MAX_BACKOFF: Duration = Duration::from_secs(15 * 60);

/// Snapshot of ordered favorite chat JIDs.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FavoriteSnapshot {
    /// Ordered list of favorite chat JIDs.
    pub jids: Vec<String>,
    /// Monotonic revision assigned when this snapshot was queued.
    pub revision: u64,
}

/// Queue coordinating ordered favorite-chat updates to the WhatsApp server.
#[derive(Debug, Default)]
pub struct FavoriteSync {
    revision: u64,
    pending: Option<FavoriteSnapshot>,
    in_flight: Option<FavoriteSnapshot>,
    /// Set to `true` when a newer list arrives while an older snapshot is in-flight.
    pub overtaken: bool,
    attempts: u32,
    next_allowed_at: Option<Instant>,
}

impl FavoriteSync {
    /// Creates an empty [`FavoriteSync`] queue.
    pub fn new() -> Self {
        Self::default()
    }

    /// Computes capped exponential backoff: `30s * 2^attempt`, capped at `15m`.
    pub fn backoff_for_attempt(attempt: u32) -> Duration {
        let shift = attempt.min(16);
        let secs = INITIAL_BACKOFF
            .as_secs()
            .saturating_mul(1u64 << shift)
            .min(MAX_BACKOFF.as_secs());
        Duration::from_secs(secs)
    }

    /// Replaces the pending ordered favorite list with `jids`.
    ///
    /// If another snapshot is currently in-flight, marks [`Self::overtaken`] as `true`
    /// so the worker knows to push the newer snapshot right after the active one finishes.
    pub fn set_favorites(&mut self, jids: Vec<String>) -> u64 {
        self.revision = self.revision.wrapping_add(1);
        let rev = self.revision;
        self.pending = Some(FavoriteSnapshot { jids, revision: rev });
        if self.in_flight.is_some() {
            self.overtaken = true;
        }
        rev
    }

    /// Returns `true` if a snapshot is queued and eligible to send at `now`.
    pub fn is_ready(&self, now: Instant) -> bool {
        if self.in_flight.is_some() || self.pending.is_none() {
            return false;
        }
        self.next_allowed_at.map_or(true, |at| now >= at)
    }

    /// Returns `true` if a request is currently in-flight.
    #[inline]
    pub fn is_in_flight(&self) -> bool {
        self.in_flight.is_some()
    }

    /// Polls the next snapshot for dispatch.
    pub fn poll_next(&mut self, now: Instant) -> Option<FavoriteSnapshot> {
        if !self.is_ready(now) {
            return None;
        }
        let snap = self.pending.take()?;
        self.overtaken = false;
        self.in_flight = Some(snap.clone());
        Some(snap)
    }

    /// Marks the active snapshot as successfully synced.
    ///
    /// Returns `true` if the active snapshot was overtaken by a newer list while in-flight.
    pub fn on_success(&mut self, revision: u64) -> bool {
        let Some(active) = self.in_flight.take() else {
            return false;
        };
        if active.revision != revision {
            self.in_flight = Some(active);
            return false;
        }
        self.attempts = 0;
        self.next_allowed_at = None;
        let was_overtaken = self.overtaken;
        self.overtaken = false;
        was_overtaken
    }

    /// Marks the active snapshot as failed and schedules capped exponential backoff.
    ///
    /// If the request was overtaken by a newer list, the older snapshot is dropped
    /// in favor of the pending newer snapshot.
    pub fn on_failure(&mut self, revision: u64, now: Instant) -> Option<Duration> {
        let active = self.in_flight.take()?;
        if active.revision != revision {
            self.in_flight = Some(active);
            return None;
        }

        if !self.overtaken && self.pending.is_none() {
            self.pending = Some(active);
        }
        self.overtaken = false;

        let delay = Self::backoff_for_attempt(self.attempts);
        self.attempts = self.attempts.saturating_add(1);
        self.next_allowed_at = Some(now + delay);
        Some(delay)
    }

    /// Clears any active backoff timer (e.g. when network connectivity returns).
    pub fn reset_backoff(&mut self) {
        self.next_allowed_at = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn overtaken_flag_set_when_updated_in_flight() {
        let t0 = Instant::now();
        let mut sync = FavoriteSync::new();

        let r1 = sync.set_favorites(vec!["a@s.whatsapp.net".into()]);
        let op1 = sync.poll_next(t0).unwrap();
        assert_eq!(op1.revision, r1);
        assert!(!sync.overtaken);

        let r2 = sync.set_favorites(vec!["b@s.whatsapp.net".into(), "a@s.whatsapp.net".into()]);
        assert!(sync.overtaken);

        let was_overtaken = sync.on_success(r1);
        assert!(was_overtaken);
        assert!(!sync.overtaken);

        // Immediately ready to send the newer snapshot.
        let op2 = sync.poll_next(t0).unwrap();
        assert_eq!(op2.revision, r2);
        assert_eq!(op2.jids, vec!["b@s.whatsapp.net", "a@s.whatsapp.net"]);
    }

    #[test]
    fn failure_drops_overtaken_snapshot_and_backs_off() {
        let t0 = Instant::now();
        let mut sync = FavoriteSync::new();

        let r1 = sync.set_favorites(vec!["a@s.whatsapp.net".into()]);
        let _ = sync.poll_next(t0).unwrap();
        let r2 = sync.set_favorites(vec!["c@s.whatsapp.net".into()]);

        let delay = sync.on_failure(r1, t0).unwrap();
        assert_eq!(delay, INITIAL_BACKOFF);
        assert!(sync.poll_next(t0 + Duration::from_secs(5)).is_none());

        let retry = sync.poll_next(t0 + delay).unwrap();
        assert_eq!(retry.revision, r2);
        assert_eq!(retry.jids, vec!["c@s.whatsapp.net"]);
    }

    #[test]
    fn backoff_caps_at_15m() {
        assert_eq!(FavoriteSync::backoff_for_attempt(0), Duration::from_secs(30));
        assert_eq!(FavoriteSync::backoff_for_attempt(10), MAX_BACKOFF);
    }
}
