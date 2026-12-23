//! Single-flight read/unread synchronization queue with capped exponential backoff
//! and monotonic generation guard.
//!
//! When the user marks a chat read or unread on the TV, concurrent taps or reconnects
//! must not race stale acknowledgements out of order. Only one sync request may be
//! in-flight at a time; newer mutations advance the per-chat generation so stale
//! completions are safely ignored.

use std::collections::BTreeMap;
use std::time::{Duration, Instant};

/// Initial retry delay after a failed read/unread sync attempt.
pub const INITIAL_BACKOFF: Duration = Duration::from_secs(30);

/// Maximum retry delay (15 minutes).
pub const MAX_BACKOFF: Duration = Duration::from_secs(15 * 60);

/// Desired read state for a single chat JID.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadStateEntry {
    /// Target chat JID.
    pub jid: String,
    /// `true` to mark read, `false` to mark unread.
    pub read: bool,
    /// Monotonic generation assigned when this mutation was enqueued.
    pub generation: u64,
}

/// An in-flight read/unread sync operation handed to the network layer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InFlightRead {
    /// Entry being synced.
    pub entry: ReadStateEntry,
    /// Attempt number (0-indexed).
    pub attempt: u32,
}

/// Single-flight read/unread sync queue with exponential backoff (`30s` → `15m`).
#[derive(Debug, Default)]
pub struct ReadSync {
    next_gen: u64,
    pending: BTreeMap<String, ReadStateEntry>,
    in_flight: Option<InFlightRead>,
    attempts: u32,
    next_allowed_at: Option<Instant>,
}

impl ReadSync {
    /// Creates an empty [`ReadSync`] queue.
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

    /// Enqueues or supersedes the desired read state for `jid`.
    ///
    /// Returns the assigned monotonic generation.
    pub fn enqueue(&mut self, jid: impl Into<String>, read: bool) -> u64 {
        self.next_gen = self.next_gen.wrapping_add(1);
        let generation = self.next_gen;
        let jid = jid.into();
        self.pending.insert(
            jid.clone(),
            ReadStateEntry {
                jid,
                read,
                generation,
            },
        );
        generation
    }

    /// Returns `true` if there is a queued item ready to send at `now`.
    pub fn is_ready(&self, now: Instant) -> bool {
        if self.in_flight.is_some() || self.pending.is_empty() {
            return false;
        }
        self.next_allowed_at.map_or(true, |at| now >= at)
    }

    /// Returns `true` if a request is currently in-flight.
    #[inline]
    pub fn is_in_flight(&self) -> bool {
        self.in_flight.is_some()
    }

    /// Number of distinct chats awaiting sync (excluding an in-flight entry).
    #[inline]
    pub fn pending_count(&self) -> usize {
        self.pending.len()
    }

    /// Pops the next pending entry for single-flight dispatch if allowed at `now`.
    pub fn poll_next(&mut self, now: Instant) -> Option<InFlightRead> {
        if !self.is_ready(now) {
            return None;
        }
        let key = self.pending.keys().next()?.clone();
        let entry = self.pending.remove(&key)?;
        let op = InFlightRead {
            entry,
            attempt: self.attempts,
        };
        self.in_flight = Some(op.clone());
        Some(op)
    }

    /// Marks the in-flight request as succeeded.
    ///
    /// Returns `true` if the generation matched the active in-flight entry.
    pub fn on_success(&mut self, generation: u64) -> bool {
        let Some(active) = self.in_flight.take() else {
            return false;
        };
        if active.entry.generation != generation {
            // Stale completion; leave current backoff intact.
            self.in_flight = Some(active);
            return false;
        }
        self.attempts = 0;
        self.next_allowed_at = None;
        true
    }

    /// Marks the in-flight request as failed, re-queueing it unless superseded by a
    /// newer generation for the same JID, and schedules capped exponential backoff.
    ///
    /// Returns the scheduled backoff duration if the failure matched the active entry.
    pub fn on_failure(&mut self, generation: u64, now: Instant) -> Option<Duration> {
        let active = self.in_flight.take()?;
        if active.entry.generation != generation {
            self.in_flight = Some(active);
            return None;
        }

        // Only re-enqueue if no newer mutation replaced this JID while in-flight.
        let superseded = self
            .pending
            .get(&active.entry.jid)
            .map_or(false, |e| e.generation > active.entry.generation);
        if !superseded {
            self.pending.insert(active.entry.jid.clone(), active.entry);
        }

        let delay = Self::backoff_for_attempt(self.attempts);
        self.attempts = self.attempts.saturating_add(1);
        self.next_allowed_at = Some(now + delay);
        Some(delay)
    }

    /// Clears backoff timer and resets attempt count immediately (e.g. after network reconnect).
    pub fn reset_backoff(&mut self) {
        self.attempts = 0;
        self.next_allowed_at = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn backoff_curve_starts_at_30s_and_caps_at_15m() {
        assert_eq!(ReadSync::backoff_for_attempt(0), Duration::from_secs(30));
        assert_eq!(ReadSync::backoff_for_attempt(1), Duration::from_secs(60));
        assert_eq!(ReadSync::backoff_for_attempt(2), Duration::from_secs(120));
        assert_eq!(ReadSync::backoff_for_attempt(5), Duration::from_secs(900));
        assert_eq!(ReadSync::backoff_for_attempt(20), MAX_BACKOFF);
    }

    #[test]
    fn single_flight_and_generation_guard() {
        let t0 = Instant::now();
        let mut q = ReadSync::new();

        let g1 = q.enqueue("123@s.whatsapp.net", true);
        let op = q.poll_next(t0).expect("should dispatch");
        assert_eq!(op.entry.generation, g1);

        // Cannot dispatch a second concurrent op.
        q.enqueue("456@s.whatsapp.net", false);
        assert!(q.poll_next(t0).is_none());

        // Stale completion is rejected.
        assert!(!q.on_success(g1 + 99));
        assert!(q.is_in_flight());

        // Matching completion clears in-flight.
        assert!(q.on_success(g1));
        assert!(!q.is_in_flight());
        assert_eq!(q.pending_count(), 1);
    }

    #[test]
    fn failure_does_not_overwrite_newer_generation() {
        let t0 = Instant::now();
        let mut q = ReadSync::new();

        let g1 = q.enqueue("123@s.whatsapp.net", true);
        let op = q.poll_next(t0).unwrap();
        assert_eq!(op.entry.generation, g1);

        // User toggles back to unread while g1 is in-flight.
        let g2 = q.enqueue("123@s.whatsapp.net", false);
        assert!(g2 > g1);

        let delay = q.on_failure(g1, t0).unwrap();
        assert_eq!(delay, INITIAL_BACKOFF);

        // Blocked until backoff expires.
        assert!(q.poll_next(t0 + Duration::from_secs(10)).is_none());

        // Newer state (false / g2) must win.
        let retry = q.poll_next(t0 + delay).unwrap();
        assert_eq!(retry.entry.generation, g2);
        assert!(!retry.entry.read);
    }
}
