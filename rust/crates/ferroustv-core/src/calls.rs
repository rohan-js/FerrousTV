//! VoIP call state machine, preemption guards, living-room AEC3 tuning,
//! and adaptive H.264 video tier definitions for FerrousTV.
//!
//! Living-room Android TVs present harsher acoustic environments than phones:
//! TV speakers sit 2–4 meters from far-field USB/remote microphones with long
//! room reverberation and HDMI/BT clock drift. [`LivingRoomAecConfig`] produces
//! tuned AEC3 parameters for both living-room speaker mode and headset mode.

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// Farewell grace period after hangup so final peer frames flush cleanly.
pub const CALL_FAREWELL: Duration = Duration::from_millis(1500);

/// Maximum time an unanswered call may ring before timing out.
pub const RING_LIMIT: Duration = Duration::from_secs(120);

/// Maximum time allowed in [`CallPhase::Placing`] before failing the call.
pub const PLACING_TIMEOUT: Duration = Duration::from_secs(60);

/// Periodic H.264 IDR keyframe cadence during steady-state video calls.
pub const KEYFRAME_EVERY: Duration = Duration::from_secs(5);

/// Initial retry interval when the first decoded keyframe has not yet arrived.
pub const FIRST_KEYFRAME_RETRY: Duration = Duration::from_secs(1);

/// Minimum gap before requesting a decoder resync after packet loss.
pub const RESYNC_GAP: Duration = Duration::from_millis(500);

/// H.264 Annex-B Access Unit Delimiter (AUD) prefix required by some TV MediaCodec decoders.
pub const AUD_PREFIX: [u8; 6] = [0x00, 0x00, 0x00, 0x01, 0x09, 0xF0];

static NEXT_CALL_GENERATION: AtomicU64 = AtomicU64::new(1);

/// Allocates a strictly monotonic call generation identifier for preemption guards.
#[inline]
pub fn next_generation() -> u64 {
    NEXT_CALL_GENERATION.fetch_add(1, Ordering::Relaxed)
}

/// Lifecycle phase of a VoIP audio or video call.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallPhase {
    Placing,
    Dialing,
    Ringing,
    Incoming,
    Connecting,
    Accepted,
    Active,
    Ended,
    Failed,
}

impl CallPhase {
    /// Returns `true` if the call has not reached a terminal state (`Ended` / `Failed`).
    #[inline]
    pub fn is_live(self) -> bool {
        !matches!(self, CallPhase::Ended | CallPhase::Failed)
    }

    /// Returns `true` once the call is negotiating media or actively connected.
    #[inline]
    pub fn is_connected(self) -> bool {
        matches!(
            self,
            CallPhase::Connecting | CallPhase::Accepted | CallPhase::Active
        )
    }
}

/// Complete state machine record for an active or transitioning call.
#[derive(Debug, Clone)]
pub struct CallState {
    /// Monotonic generation assigned at call creation to reject stale callbacks.
    pub generation: u64,
    /// Current lifecycle phase.
    pub phase: CallPhase,
    /// Whether the underlying SRTP/media transport is ready to carry audio/video.
    pub media_ready: bool,
    /// Timestamp when the call became truly active (`Connecting|Accepted` AND `media_ready`).
    pub started: Option<Instant>,
    /// Shared cancellation flag flipped on user hangup or preemption.
    pub cancelled: Arc<AtomicBool>,
    /// Feature gate for experimental group calling (defaults to `false`).
    pub experimental_group_calls: bool,
}

impl CallState {
    /// Creates a new call state in `initial_phase` with a fresh monotonic generation.
    pub fn new(initial_phase: CallPhase) -> Self {
        Self {
            generation: next_generation(),
            phase: initial_phase,
            media_ready: false,
            started: None,
            cancelled: Arc::new(AtomicBool::new(false)),
            experimental_group_calls: false,
        }
    }

    /// Transitions the call to `next_phase` only if `generation` matches the active generation
    /// and the call has not already been cancelled.
    ///
    /// Sets `started` **only** when transitioning into `Connecting | Accepted` AND
    /// `media_ready == true` (and `started` is not already set).
    pub fn transition(&mut self, generation: u64, next_phase: CallPhase, now: Instant) -> bool {
        if generation != self.generation || self.is_cancelled() || !self.phase.is_live() {
            return false;
        }
        if matches!(next_phase, CallPhase::Connecting | CallPhase::Accepted)
            && self.media_ready
            && self.started.is_none()
        {
            self.started = Some(now);
        }
        self.phase = next_phase;
        true
    }

    /// Updates `media_ready` for the matching generation.
    ///
    /// If the call is already in `Connecting | Accepted` and `media_ready` flips to `true`,
    /// stamps `started` immediately.
    pub fn set_media_ready(&mut self, generation: u64, ready: bool, now: Instant) -> bool {
        if generation != self.generation || self.is_cancelled() || !self.phase.is_live() {
            return false;
        }
        self.media_ready = ready;
        if ready
            && matches!(self.phase, CallPhase::Connecting | CallPhase::Accepted)
            && self.started.is_none()
        {
            self.started = Some(now);
        }
        true
    }

    /// Cancels this call atomically and transitions to [`CallPhase::Ended`].
    pub fn cancel(&mut self) {
        self.cancelled.store(true, Ordering::Release);
        if self.phase.is_live() {
            self.phase = CallPhase::Ended;
        }
    }

    /// Returns `true` if cancellation has been requested for this call.
    #[inline]
    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Acquire)
    }
}

/// Echo-path strength sub-config matching `sonora_aec3::EchoCanceller3Config`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct EpStrengthConfig {
    /// Default ERLE echo-path decay length (`-0.985` for reverberant living rooms).
    pub default_len: f32,
}

/// Refined linear filter sub-config matching `sonora_aec3::EchoCanceller3Config`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RefinedFilterConfig {
    /// Adaptive filter tail length in 4 ms blocks (`48` low-RAM, `60` high-RAM, `13` headset).
    pub length_blocks: usize,
}

/// Filter wrapper matching `sonora_aec3::EchoCanceller3Config`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FilterConfig {
    pub refined: RefinedFilterConfig,
}

/// Delay estimator sub-config matching `sonora_aec3::EchoCanceller3Config`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DelayConfig {
    /// Safety headroom in samples to absorb HDMI/USB buffering jitter.
    pub delay_headroom_samples: usize,
    /// Hysteresis limit in blocks before switching estimated delay.
    pub hysteresis_limit_blocks: usize,
}

/// Echo removal control sub-config matching `sonora_aec3::EchoCanceller3Config`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EchoRemovalControlConfig {
    /// Enables drift compensation between TV speaker output and USB/remote mic input.
    pub has_clock_drift: bool,
}

/// Tuned living-room AEC3 parameter bundle exported to `sonora_aec3::EchoCanceller3Config`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LivingRoomAecConfig {
    pub ep_strength: EpStrengthConfig,
    pub filter: FilterConfig,
    pub delay: DelayConfig,
    pub echo_removal_control: EchoRemovalControlConfig,
}

impl LivingRoomAecConfig {
    /// Filter length in blocks for low-RAM (≤ 2 GB) TVs in speaker mode (~192 ms tail).
    pub const LOW_RAM_BLOCKS: usize = 48;

    /// Filter length in blocks for high-RAM TVs in speaker mode (~240 ms tail).
    pub const HIGH_RAM_BLOCKS: usize = 60;

    /// Compact filter length in blocks when a Bluetooth/wired headset is attached (~52 ms tail).
    pub const HEADSET_BLOCKS: usize = 13;

    /// Builds a living-room speaker-mode AEC3 configuration tuned for TV acoustics.
    pub fn for_living_room(low_ram: bool) -> Self {
        Self {
            ep_strength: EpStrengthConfig {
                default_len: -0.985,
            },
            filter: FilterConfig {
                refined: RefinedFilterConfig {
                    length_blocks: if low_ram {
                        Self::LOW_RAM_BLOCKS
                    } else {
                        Self::HIGH_RAM_BLOCKS
                    },
                },
            },
            delay: DelayConfig {
                delay_headroom_samples: 96,
                hysteresis_limit_blocks: 2,
            },
            echo_removal_control: EchoRemovalControlConfig {
                has_clock_drift: true,
            },
        }
    }

    /// Returns a lower-CPU headset-mode configuration with `13` refined filter blocks.
    pub fn headset_mode() -> Self {
        Self {
            ep_strength: EpStrengthConfig {
                default_len: -0.985,
            },
            filter: FilterConfig {
                refined: RefinedFilterConfig {
                    length_blocks: Self::HEADSET_BLOCKS,
                },
            },
            delay: DelayConfig {
                delay_headroom_samples: 96,
                hysteresis_limit_blocks: 2,
            },
            echo_removal_control: EchoRemovalControlConfig {
                has_clock_drift: true,
            },
        }
    }
}

/// Adaptive H.264 video quality tier supported by FerrousTV MediaCodec pipelines.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoTier {
    /// 854x480 @ 600 kbps.
    P480,
    /// 960x540 @ 1.3 Mbps.
    P540,
    /// 1280x720 @ 1.8 Mbps @ 25 fps.
    P720,
}

/// Encoding profile constants associated with a [`VideoTier`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VideoTierSpec {
    pub tier: VideoTier,
    pub width: u32,
    pub height: u32,
    pub bitrate_bps: u32,
    pub fps: u32,
}

/// Static adaptive bitrate ladder for FerrousTV video calls.
pub const VIDEO_TIERS: [VideoTierSpec; 3] = [
    VideoTierSpec {
        tier: VideoTier::P480,
        width: 854,
        height: 480,
        bitrate_bps: 600_000,
        fps: 25,
    },
    VideoTierSpec {
        tier: VideoTier::P540,
        width: 960,
        height: 540,
        bitrate_bps: 1_300_000,
        fps: 25,
    },
    VideoTierSpec {
        tier: VideoTier::P720,
        width: 1280,
        height: 720,
        bitrate_bps: 1_800_000,
        fps: 25,
    },
];

impl VideoTier {
    /// Returns the encoding specification for this tier.
    pub const fn spec(self) -> VideoTierSpec {
        match self {
            VideoTier::P480 => VIDEO_TIERS[0],
            VideoTier::P540 => VIDEO_TIERS[1],
            VideoTier::P720 => VIDEO_TIERS[2],
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn call_phase_live_and_connected_flags() {
        assert!(CallPhase::Placing.is_live());
        assert!(!CallPhase::Placing.is_connected());
        assert!(CallPhase::Connecting.is_connected());
        assert!(CallPhase::Accepted.is_connected());
        assert!(CallPhase::Active.is_connected());
        assert!(!CallPhase::Ended.is_live());
        assert!(!CallPhase::Failed.is_live());
    }

    #[test]
    fn started_only_set_when_connecting_or_accepted_and_media_ready() {
        let t0 = Instant::now();
        let mut call = CallState::new(CallPhase::Placing);
        let generation = call.generation;
        assert!(!call.experimental_group_calls);

        // Ringing without media ready does not stamp started.
        assert!(call.transition(generation, CallPhase::Ringing, t0));
        assert!(call.started.is_none());

        // Connecting without media ready still does not stamp started.
        assert!(call.transition(generation, CallPhase::Connecting, t0 + Duration::from_secs(1)));
        assert!(call.started.is_none());

        // Once media becomes ready during Connecting, started is stamped.
        let t_ready = t0 + Duration::from_secs(2);
        assert!(call.set_media_ready(generation, true, t_ready));
        assert_eq!(call.started, Some(t_ready));
    }

    #[test]
    fn started_stamped_on_transition_if_media_already_ready() {
        let t0 = Instant::now();
        let mut call = CallState::new(CallPhase::Dialing);
        let generation = call.generation;

        assert!(call.set_media_ready(generation, true, t0));
        assert!(call.started.is_none());

        let t_accept = t0 + Duration::from_secs(3);
        assert!(call.transition(generation, CallPhase::Accepted, t_accept));
        assert_eq!(call.started, Some(t_accept));
    }

    #[test]
    fn generation_and_cancel_preempt_stale_transitions() {
        let c1 = CallState::new(CallPhase::Placing);
        let mut c2 = CallState::new(CallPhase::Incoming);
        assert!(c2.generation > c1.generation);

        // Stale generation from c1 cannot mutate c2.
        assert!(!c2.transition(c1.generation, CallPhase::Accepted, Instant::now()));
        assert_eq!(c2.phase, CallPhase::Incoming);

        // Cancelling blocks further transitions.
        c2.cancel();
        assert!(c2.is_cancelled());
        assert_eq!(c2.phase, CallPhase::Ended);
        assert!(!c2.transition(c2.generation, CallPhase::Active, Instant::now()));
    }

    #[test]
    fn terminal_phases_cannot_resurrect() {
        let now = Instant::now();
        let mut ended = CallState::new(CallPhase::Ended);
        assert!(!ended.transition(ended.generation, CallPhase::Active, now));
        assert!(!ended.set_media_ready(ended.generation, true, now));
        assert_eq!(ended.phase, CallPhase::Ended);

        let mut failed = CallState::new(CallPhase::Failed);
        assert!(!failed.transition(failed.generation, CallPhase::Connecting, now));
        assert!(!failed.set_media_ready(failed.generation, true, now));
        assert_eq!(failed.phase, CallPhase::Failed);
    }

    #[test]
    fn living_room_aec_config_bounds() {
        let low = LivingRoomAecConfig::for_living_room(true);
        assert_eq!(low.ep_strength.default_len, -0.985);
        assert_eq!(low.filter.refined.length_blocks, 48);
        assert_eq!(low.delay.delay_headroom_samples, 96);
        assert_eq!(low.delay.hysteresis_limit_blocks, 2);
        assert!(low.echo_removal_control.has_clock_drift);

        let high = LivingRoomAecConfig::for_living_room(false);
        assert_eq!(high.filter.refined.length_blocks, 60);

        let headset = LivingRoomAecConfig::headset_mode();
        assert_eq!(headset.filter.refined.length_blocks, 13);
    }

    #[test]
    fn video_tier_table_matches_spec() {
        assert_eq!(VideoTier::P480.spec().bitrate_bps, 600_000);
        assert_eq!(VideoTier::P540.spec().bitrate_bps, 1_300_000);
        assert_eq!(VideoTier::P720.spec().bitrate_bps, 1_800_000);
        assert_eq!(VideoTier::P720.spec().fps, 25);
        assert_eq!(AUD_PREFIX, [0, 0, 0, 1, 0x09, 0xF0]);
    }
}
