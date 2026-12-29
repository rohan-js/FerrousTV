//! Connection liveness watchdog for Android TV Wi-Fi and Ethernet sockets.
//!
//! Smart TVs frequently experience silent NAT timeouts, HDMI-CEC standby sleep,
//! and half-open Wi-Fi sockets where TCP keepalive never fires. [`LinkWatch`]
//! polls every [`CHECK_INTERVAL`] and classifies the link state so the worker
//! can reset stale sockets immediately.

use std::time::{Duration, Instant};

/// Cadence at which the worker asks [`LinkWatch`] to evaluate socket health.
pub const CHECK_INTERVAL: Duration = Duration::from_secs(5);

/// Maximum time without any inbound frame/activity before treating the socket as silent.
pub const SILENCE_LIMIT: Duration = Duration::from_secs(120);

/// Wall/monotonic gap between consecutive checks that indicates the TV slept or froze.
pub const SLEEP_GAP: Duration = Duration::from_secs(30);

/// Outcome returned by [`LinkWatch::check`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    /// Socket is connected and healthy.
    Ok,
    /// Underlying transport reported a lost socket or closed stream.
    SocketLost,
    /// Elapsed gap between checks exceeded [`SLEEP_GAP`] (system sleep / suspend).
    Slept,
    /// No inbound traffic seen within [`SILENCE_LIMIT`] while expecting a live link.
    Silent,
}

impl Verdict {
    /// Returns `true` when the caller should tear down and reconnect the transport.
    #[inline]
    pub fn requires_reconnect(self) -> bool {
        !matches!(self, Verdict::Ok)
    }
}

/// Tracks last-seen activity and check timestamps to detect half-open TV sockets.
#[derive(Debug, Clone)]
pub struct LinkWatch {
    last_check: Instant,
    last_activity: Instant,
    silence_limit: Duration,
    sleep_gap: Duration,
}

impl LinkWatch {
    /// Creates a new watchdog anchored at `now`.
    pub fn new(now: Instant) -> Self {
        Self {
            last_check: now,
            last_activity: now,
            silence_limit: SILENCE_LIMIT,
            sleep_gap: SLEEP_GAP,
        }
    }

    /// Creates a watchdog with custom thresholds (useful for testing or tuned profiles).
    pub fn with_thresholds(now: Instant, silence_limit: Duration, sleep_gap: Duration) -> Self {
        Self {
            last_check: now,
            last_activity: now,
            silence_limit,
            sleep_gap,
        }
    }

    /// Records inbound network activity (pong, stanza, keepalive ack, etc.).
    #[inline]
    pub fn note_activity(&mut self, now: Instant) {
        self.last_activity = now;
    }

    /// Resets both timers after establishing a fresh socket or waking from standby.
    #[inline]
    pub fn reset(&mut self, now: Instant) {
        self.last_check = now;
        self.last_activity = now;
    }

    /// Evaluates link health at timestamp `now`.
    ///
    /// Priority order:
    /// 1. `socket_alive == false` → [`Verdict::SocketLost`]
    /// 2. `now - last_check >= sleep_gap` → [`Verdict::Slept`]
    /// 3. `now - last_activity >= silence_limit` → [`Verdict::Silent`]
    /// 4. Otherwise → [`Verdict::Ok`]
    pub fn check(&mut self, now: Instant, socket_alive: bool) -> Verdict {
        let gap = now.saturating_duration_since(self.last_check);
        self.last_check = now;

        if !socket_alive {
            return Verdict::SocketLost;
        }
        if gap >= self.sleep_gap {
            return Verdict::Slept;
        }
        if now.saturating_duration_since(self.last_activity) >= self.silence_limit {
            return Verdict::Silent;
        }
        Verdict::Ok
    }

    /// Duration since the last recorded inbound activity.
    #[inline]
    pub fn silent_for(&self, now: Instant) -> Duration {
        now.saturating_duration_since(self.last_activity)
    }
}

impl Default for LinkWatch {
    fn default() -> Self {
        Self::new(Instant::now())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn healthy_link_stays_ok() {
        let t0 = Instant::now();
        let mut watch = LinkWatch::new(t0);

        let v = watch.check(t0 + CHECK_INTERVAL, true);
        assert_eq!(v, Verdict::Ok);
        assert!(!v.requires_reconnect());
    }

    #[test]
    fn dead_socket_takes_priority() {
        let t0 = Instant::now();
        let mut watch = LinkWatch::new(t0);

        let v = watch.check(t0 + Duration::from_secs(1), false);
        assert_eq!(v, Verdict::SocketLost);
        assert!(v.requires_reconnect());
    }

    #[test]
    fn sleep_gap_triggers_slept() {
        let t0 = Instant::now();
        let mut watch = LinkWatch::new(t0);

        let v = watch.check(t0 + SLEEP_GAP, true);
        assert_eq!(v, Verdict::Slept);
    }

    #[test]
    fn silence_limit_triggers_silent() {
        let t0 = Instant::now();
        let mut watch = LinkWatch::new(t0);

        // Poll periodically so we never trip SLEEP_GAP.
        let mut t = t0;
        for _ in 0..23 {
            t += CHECK_INTERVAL;
            assert_eq!(watch.check(t, true), Verdict::Ok);
        }
        // At 120s without activity, Silent fires.
        t += CHECK_INTERVAL;
        assert_eq!(watch.check(t, true), Verdict::Silent);
    }

    #[test]
    fn activity_resets_silence_timer() {
        let t0 = Instant::now();
        let mut watch = LinkWatch::new(t0);

        let mut t = t0;
        for _ in 0..20 {
            t += CHECK_INTERVAL;
            assert_eq!(watch.check(t, true), Verdict::Ok);
        }
        watch.note_activity(t);
        for _ in 0..20 {
            t += CHECK_INTERVAL;
            assert_eq!(watch.check(t, true), Verdict::Ok);
        }
    }
}
