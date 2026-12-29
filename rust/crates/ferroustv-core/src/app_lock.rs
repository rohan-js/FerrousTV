//! PBKDF2-HMAC-SHA256 PIN/passcode hashing, constant-time verification, and
//! exponential backoff rate limiting for app lock and locked chats.

use std::fmt;
use std::num::NonZeroU32;
use std::time::{Duration, Instant};

use ring::pbkdf2;
use ring::rand::{SecureRandom, SystemRandom};
use zeroize::Zeroizing;

/// Default PBKDF2 iteration count for the device-wide app lock PIN.
pub const APP_LOCK_ROUNDS: u32 = 600_000;

/// Default PBKDF2 iteration count for the per-chat lock passcode.
pub const CHAT_LOCK_ROUNDS: u32 = 200_000;

/// Minimum accepted PBKDF2 iteration count when verifying stored hashes.
pub const MIN_ROUNDS: u32 = 100_000;

/// Maximum accepted iteration count when verifying stored hashes (DoS guard).
pub const MAX_ROUNDS: u32 = 1_000_000;

/// Random salt length in bytes.
pub const SALT_LEN: usize = 16;

/// Derived digest length in bytes.
pub const DIGEST_LEN: usize = 32;

/// Number of free failed attempts before backoff begins.
pub const FREE_ATTEMPTS: u32 = 3;

/// Maximum exponential backoff window in seconds.
pub const MAX_BACKOFF_SECS: u64 = 30;

const SCHEME_PREFIX: &str = "pbkdf2-sha256";

/// Errors produced while hashing a PIN or passcode.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AppLockError {
    EmptyPin,
    InvalidRounds(u32),
    RngFailed,
}

impl fmt::Display for AppLockError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::EmptyPin => f.write_str("PIN cannot be empty"),
            Self::InvalidRounds(r) => write!(f, "invalid PBKDF2 round count: {r}"),
            Self::RngFailed => f.write_str("system random generator failed"),
        }
    }
}

impl std::error::Error for AppLockError {}

/// Hashes an app-lock PIN using [`APP_LOCK_ROUNDS`].
pub fn hash_app_pin(pin: &str) -> Result<String, AppLockError> {
    hash_pin_with_rounds(pin, APP_LOCK_ROUNDS)
}

/// Hashes a chat-lock passcode using [`CHAT_LOCK_ROUNDS`].
pub fn hash_chat_pin(pin: &str) -> Result<String, AppLockError> {
    hash_pin_with_rounds(pin, CHAT_LOCK_ROUNDS)
}

/// Hashes a PIN using an explicit PBKDF2-HMAC-SHA256 round count.
/// Output format: `pbkdf2-sha256$<rounds>$<salt_hex>$<hash_hex>`.
pub fn hash_pin_with_rounds(pin: &str, rounds: u32) -> Result<String, AppLockError> {
    if pin.is_empty() {
        return Err(AppLockError::EmptyPin);
    }
    if !(MIN_ROUNDS..=MAX_ROUNDS).contains(&rounds) {
        return Err(AppLockError::InvalidRounds(rounds));
    }
    let iterations = NonZeroU32::new(rounds).ok_or(AppLockError::InvalidRounds(rounds))?;

    let mut salt = [0u8; SALT_LEN];
    SystemRandom::new()
        .fill(&mut salt)
        .map_err(|_| AppLockError::RngFailed)?;

    let secret = Zeroizing::new(pin.as_bytes().to_vec());
    let mut digest = Zeroizing::new([0u8; DIGEST_LEN]);
    pbkdf2::derive(
        pbkdf2::PBKDF2_HMAC_SHA256,
        iterations,
        &salt,
        &secret,
        digest.as_mut(),
    );

    let salt_hex = hex::encode(salt);
    let digest_hex = Zeroizing::new(hex::encode(*digest));

    Ok(format!(
        "{SCHEME_PREFIX}${rounds}${salt_hex}${}",
        digest_hex.as_str()
    ))
}

/// Verifies `pin` against an encoded hash string in constant time.
/// Rejects empty PINs, malformed strings, and out-of-range round counts (`MIN_ROUNDS..=MAX_ROUNDS`).
pub fn verify_pin(pin: &str, encoded: &str) -> bool {
    if pin.is_empty() {
        return false;
    }
    let mut parts = encoded.split('$');
    let (Some(scheme), Some(rounds_str), Some(salt_hex), Some(hash_hex), None) = (
        parts.next(),
        parts.next(),
        parts.next(),
        parts.next(),
        parts.next(),
    ) else {
        return false;
    };
    if scheme != SCHEME_PREFIX {
        return false;
    }
    let Ok(rounds) = rounds_str.parse::<u32>() else {
        return false;
    };
    if !(MIN_ROUNDS..=MAX_ROUNDS).contains(&rounds) {
        return false;
    }
    let Some(iterations) = NonZeroU32::new(rounds) else {
        return false;
    };
    let Ok(salt) = hex::decode(salt_hex) else {
        return false;
    };
    let Ok(expected) = hex::decode(hash_hex) else {
        return false;
    };
    if salt.len() != SALT_LEN || expected.len() != DIGEST_LEN {
        return false;
    }

    let secret = Zeroizing::new(pin.as_bytes().to_vec());
    pbkdf2::verify(
        pbkdf2::PBKDF2_HMAC_SHA256,
        iterations,
        &salt,
        &secret,
        &expected,
    )
    .is_ok()
}

/// Rate limiter for PIN attempts: 3 free tries, then `2s, 4s, 8s, 16s, 30s`
/// (`min(1s * 2^(failures - 3), 30s)`).
#[derive(Clone, Debug, Default)]
pub struct LockLimiter {
    failures: u32,
    locked_until: Option<Instant>,
}

impl LockLimiter {
    pub fn new() -> Self {
        Self::default()
    }

    /// Computes the cooldown duration after `failures` consecutive failed attempts.
    pub fn backoff_for_failures(failures: u32) -> Duration {
        if failures <= FREE_ATTEMPTS {
            return Duration::ZERO;
        }
        let exp = (failures - FREE_ATTEMPTS).min(10);
        let secs = 1u64
            .checked_shl(exp)
            .unwrap_or(MAX_BACKOFF_SECS)
            .min(MAX_BACKOFF_SECS);
        Duration::from_secs(secs)
    }

    /// Returns `Ok(())` when an attempt is allowed at `now`, or `Err(remaining)`.
    pub fn can_attempt(&self, now: Instant) -> Result<(), Duration> {
        if let Some(until) = self.locked_until {
            if now < until {
                return Err(until.duration_since(now));
            }
        }
        Ok(())
    }

    /// Records a failed attempt and returns the applied backoff duration.
    pub fn record_failure(&mut self, now: Instant) -> Duration {
        self.failures = self.failures.saturating_add(1);
        let delay = Self::backoff_for_failures(self.failures);
        if delay.is_zero() {
            self.locked_until = None;
        } else {
            self.locked_until = Some(now + delay);
        }
        delay
    }

    /// Resets failure count and clears any active cooldown after a successful unlock.
    pub fn record_success(&mut self) {
        self.failures = 0;
        self.locked_until = None;
    }

    /// Number of consecutive failures since the last successful unlock.
    pub fn failures(&self) -> u32 {
        self.failures
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hashes_and_verifies_pin_with_format_check() {
        let encoded = hash_pin_with_rounds("2468", MIN_ROUNDS).unwrap();
        assert!(encoded.starts_with(&format!("pbkdf2-sha256${MIN_ROUNDS}$")));
        assert!(verify_pin("2468", &encoded));
        assert!(!verify_pin("1357", &encoded));
        assert!(!verify_pin("", &encoded));
    }

    #[test]
    fn rejects_dos_round_counts_and_malformed_hashes() {
        let salt = hex::encode([1u8; SALT_LEN]);
        let hash = hex::encode([2u8; DIGEST_LEN]);
        let too_few = format!("{SCHEME_PREFIX}${}${salt}${hash}", MIN_ROUNDS - 1);
        let too_many = format!("{SCHEME_PREFIX}${}${salt}${hash}", MAX_ROUNDS + 1);
        let zero_rounds = format!("{SCHEME_PREFIX}$0${salt}${hash}");
        assert!(!verify_pin("1234", &too_few));
        assert!(!verify_pin("1234", &too_many));
        assert!(!verify_pin("1234", &zero_rounds));
        assert!(!verify_pin("1234", "garbage"));
        assert!(!verify_pin("", &too_many));
        assert!(matches!(
            hash_pin_with_rounds("1234", MIN_ROUNDS - 1),
            Err(AppLockError::InvalidRounds(_))
        ));
        assert!(matches!(
            hash_pin_with_rounds("1234", MAX_ROUNDS + 1),
            Err(AppLockError::InvalidRounds(_))
        ));
    }

    #[test]
    fn lock_limiter_applies_exponential_backoff_capped_at_30s() {
        let start = Instant::now();
        let mut limiter = LockLimiter::new();

        assert_eq!(limiter.record_failure(start), Duration::ZERO);
        assert_eq!(limiter.record_failure(start), Duration::ZERO);
        assert_eq!(limiter.record_failure(start), Duration::ZERO);
        assert_eq!(limiter.record_failure(start), Duration::from_secs(2));
        assert!(limiter.can_attempt(start).is_err());
        assert_eq!(limiter.record_failure(start), Duration::from_secs(4));
        assert_eq!(limiter.record_failure(start), Duration::from_secs(8));
        assert_eq!(limiter.record_failure(start), Duration::from_secs(16));
        assert_eq!(limiter.record_failure(start), Duration::from_secs(30));
        assert_eq!(limiter.record_failure(start), Duration::from_secs(30));

        limiter.record_success();
        assert_eq!(limiter.failures(), 0);
        assert!(limiter.can_attempt(start).is_ok());
    }
}
