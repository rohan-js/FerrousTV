//! Voice-note audio helpers: OGG BOS deduplication, waveform bar generation,
//! peak normalization, and clip-duration bounds checking.

use std::fmt;

/// Maximum accepted voice-note duration (1 hour).
pub const LONGEST_CLIP_SECONDS: u32 = 3600;

/// Number of RMS amplitude bars stored in WhatsApp voice-note waveforms.
pub const WAVEFORM_BARS: usize = 64;

/// Target peak amplitude when normalizing recorded PCM samples.
pub const NORMALIZE_TARGET_PEAK: f32 = 0.89;

/// Maximum gain multiplier applied during normalization to avoid boosting noise floors.
pub const NORMALIZE_MAX_GAIN: f32 = 10.0;

const OGG_CAPTURE_PATTERN: &[u8; 4] = b"OggS";
const OGG_HEADER_LEN: usize = 27;
const OGG_FLAG_BOS: u8 = 0x02;

/// Validation errors for voice-note PCM clip metadata.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum VoiceError {
    InvalidSampleRate,
    EmptyClip,
    ClipTooLong { duration_secs: u32, max_secs: u32 },
}

impl fmt::Display for VoiceError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidSampleRate => f.write_str("sample rate must be greater than zero"),
            Self::EmptyClip => f.write_str("voice clip contains no samples"),
            Self::ClipTooLong {
                duration_secs,
                max_secs,
            } => write!(
                f,
                "voice clip duration {duration_secs}s exceeds limit of {max_secs}s"
            ),
        }
    }
}

impl std::error::Error for VoiceError {}

/// Strips stray duplicate OGG BOS (`0x02`) pages that appear mid-stream while
/// preserving the very first BOS page and all non-BOS pages intact.
pub fn without_stray_first_pages(data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len());
    let mut offset = 0usize;
    let mut seen_first_bos = false;

    while offset < data.len() {
        if offset + OGG_HEADER_LEN > data.len() || &data[offset..offset + 4] != OGG_CAPTURE_PATTERN
        {
            out.extend_from_slice(&data[offset..]);
            break;
        }
        let header_type = data[offset + 5];
        let seg_count = data[offset + 26] as usize;
        let seg_table_end = offset + OGG_HEADER_LEN + seg_count;
        if seg_table_end > data.len() {
            out.extend_from_slice(&data[offset..]);
            break;
        }
        let body_len: usize = data[offset + OGG_HEADER_LEN..seg_table_end]
            .iter()
            .map(|&b| b as usize)
            .sum();
        let Some(page_end) = seg_table_end.checked_add(body_len) else {
            out.extend_from_slice(&data[offset..]);
            break;
        };
        if page_end > data.len() {
            out.extend_from_slice(&data[offset..]);
            break;
        }

        let is_bos = (header_type & OGG_FLAG_BOS) != 0;
        if is_bos && seen_first_bos {
            // Drop duplicate BOS page mid-stream.
            offset = page_end;
            continue;
        }
        if is_bos {
            seen_first_bos = true;
        }
        out.extend_from_slice(&data[offset..page_end]);
        offset = page_end;
    }

    out
}

/// Computes exactly [`WAVEFORM_BARS`] RMS amplitude bars scaled to `0..=100`.
pub fn waveform_bars(samples: &[f32]) -> Vec<u8> {
    if samples.is_empty() {
        return vec![0u8; WAVEFORM_BARS];
    }

    let mut rms_values = Vec::with_capacity(WAVEFORM_BARS);
    let mut max_rms = 0.0f32;
    let len = samples.len();
    let len_u64 = len as u64;
    let bars_u64 = WAVEFORM_BARS as u64;

    for i in 0..WAVEFORM_BARS {
        let i_u64 = i as u64;
        let start = ((i_u64.saturating_mul(len_u64)) / bars_u64) as usize;
        let raw_end = (((i_u64 + 1).saturating_mul(len_u64)) / bars_u64) as usize;
        let end = raw_end.max(start.saturating_add(1)).min(len);
        let bucket = &samples[start..end];
        let mut sum_sq = 0.0f64;
        for &s in bucket {
            if s.is_finite() {
                let v = s as f64;
                sum_sq += v * v;
            }
        }
        let rms = (sum_sq / bucket.len() as f64).sqrt() as f32;
        if rms > max_rms {
            max_rms = rms;
        }
        rms_values.push(rms);
    }

    if max_rms <= 0.0 {
        return vec![0u8; WAVEFORM_BARS];
    }

    rms_values
        .into_iter()
        .map(|rms| ((rms / max_rms) * 100.0).round().clamp(0.0, 100.0) as u8)
        .collect()
}

/// Convenience wrapper computing [`WAVEFORM_BARS`] RMS bars directly from
/// signed 16-bit PCM samples (`i16`).
pub fn waveform_bars_i16(samples: &[i16]) -> Vec<u8> {
    if samples.is_empty() {
        return vec![0u8; WAVEFORM_BARS];
    }
    let floats: Vec<f32> = samples.iter().map(|&s| s as f32 / 32_768.0).collect();
    waveform_bars(&floats)
}

/// Normalizes PCM samples in place toward peak `0.89`, capped at `10.0x` gain.
pub fn normalize_samples(samples: &mut [f32]) {
    let peak = samples
        .iter()
        .copied()
        .filter(|s| s.is_finite())
        .map(f32::abs)
        .fold(0.0f32, f32::max);

    if peak <= 0.0 {
        return;
    }

    let gain = (NORMALIZE_TARGET_PEAK / peak).min(NORMALIZE_MAX_GAIN);
    for s in samples {
        if s.is_finite() {
            *s = (*s * gain).clamp(-1.0, 1.0);
        } else {
            *s = 0.0;
        }
    }
}

/// Validates sample count and sample rate against [`LONGEST_CLIP_SECONDS`].
/// Returns the clip duration in seconds on success.
pub fn check_clip_bounds(samples: usize, sample_rate: u32) -> Result<f32, VoiceError> {
    if sample_rate == 0 {
        return Err(VoiceError::InvalidSampleRate);
    }
    if samples == 0 {
        return Err(VoiceError::EmptyClip);
    }
    let duration = samples as f64 / sample_rate as f64;
    if duration > LONGEST_CLIP_SECONDS as f64 {
        return Err(VoiceError::ClipTooLong {
            duration_secs: duration.ceil() as u32,
            max_secs: LONGEST_CLIP_SECONDS,
        });
    }
    Ok(duration as f32)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_ogg_page(header_type: u8, body: &[u8]) -> Vec<u8> {
        let mut page = Vec::with_capacity(OGG_HEADER_LEN + 1 + body.len());
        page.extend_from_slice(OGG_CAPTURE_PATTERN);
        page.push(0); // version
        page.push(header_type);
        page.extend_from_slice(&[0u8; 8]); // granule
        page.extend_from_slice(&1u32.to_le_bytes()); // serial
        page.extend_from_slice(&0u32.to_le_bytes()); // sequence
        page.extend_from_slice(&0u32.to_le_bytes()); // crc
        page.push(1); // 1 segment
        page.push(body.len() as u8);
        page.extend_from_slice(body);
        page
    }

    #[test]
    fn strips_duplicate_bos_pages() {
        let first = make_ogg_page(OGG_FLAG_BOS, b"head");
        let audio = make_ogg_page(0x00, b"data1");
        let stray_bos = make_ogg_page(OGG_FLAG_BOS, b"dup");
        let eos = make_ogg_page(0x04, b"end");

        let mut stream = Vec::new();
        stream.extend_from_slice(&first);
        stream.extend_from_slice(&audio);
        stream.extend_from_slice(&stray_bos);
        stream.extend_from_slice(&eos);

        let cleaned = without_stray_first_pages(&stream);
        assert_eq!(cleaned.len(), first.len() + audio.len() + eos.len());
        assert!(cleaned.starts_with(&first));
        assert!(cleaned.ends_with(&eos));
    }

    #[test]
    fn computes_waveform_bars_and_normalizes() {
        assert_eq!(waveform_bars(&[]), vec![0u8; WAVEFORM_BARS]);

        let mut quiet = vec![0.01f32, -0.02, 0.01, 0.0];
        normalize_samples(&mut quiet);
        // Peak 0.02 * 10.0x max gain = 0.2 (below 0.89).
        assert!((quiet[1].abs() - 0.2).abs() < 1e-5);

        let mut loud = vec![0.25f32, -0.5, 0.1, 0.0];
        normalize_samples(&mut loud);
        assert!((loud[1].abs() - NORMALIZE_TARGET_PEAK).abs() < 1e-5);

        let bars = waveform_bars(&loud);
        assert_eq!(bars.len(), WAVEFORM_BARS);
        assert_eq!(*bars.iter().max().unwrap(), 100);
    }

    #[test]
    fn waveform_bars_handles_single_and_large_bucket_counts() {
        let single = waveform_bars(&[0.5]);
        assert_eq!(single.len(), WAVEFORM_BARS);
        assert_eq!(*single.iter().max().unwrap(), 100);

        let samples: Vec<f32> = (0..10_000).map(|i| (i as f32 / 10_000.0).sin()).collect();
        let bars = waveform_bars(&samples);
        assert_eq!(bars.len(), WAVEFORM_BARS);
        assert_eq!(*bars.iter().max().unwrap(), 100);

        let pcm16: Vec<i16> = (0..1_000).map(|i| ((i as f32 / 100.0).sin() * 16_000.0) as i16).collect();
        let bars16 = waveform_bars_i16(&pcm16);
        assert_eq!(bars16.len(), WAVEFORM_BARS);
        assert_eq!(*bars16.iter().max().unwrap(), 100);
        assert_eq!(waveform_bars_i16(&[]), vec![0u8; WAVEFORM_BARS]);
    }

    #[test]
    fn enforces_clip_duration_bounds() {
        assert!(matches!(
            check_clip_bounds(100, 0),
            Err(VoiceError::InvalidSampleRate)
        ));
        assert!(matches!(
            check_clip_bounds(0, 48_000),
            Err(VoiceError::EmptyClip)
        ));
        assert_eq!(check_clip_bounds(48_000 * 5, 48_000).unwrap(), 5.0);
        assert!(matches!(
            check_clip_bounds(48_000 * (LONGEST_CLIP_SECONDS as usize + 1), 48_000),
            Err(VoiceError::ClipTooLong { .. })
        ));
    }
}
