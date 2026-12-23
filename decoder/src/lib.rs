//! Hardened pure-Rust AAC ADTS and M4A decoder for SpeechDog's isolated worker.
//! Rejects malformed ADTS frames, M4A edit lists, fragmented MP4s, and timeline gaps.
//! Resamples incrementally to 16 kHz mono to keep peak memory bounded even on 20-minute clips.

use std::{
    io::Cursor,
    sync::atomic::{AtomicBool, Ordering},
};
use symphonia::core::{
    audio::SampleBuffer,
    codecs::DecoderOptions,
    errors::Error,
    formats::FormatOptions,
    io::MediaSourceStream,
    meta::MetadataOptions,
    probe::Hint,
};

pub const MAX_COMPRESSED_AUDIO: usize = 32 * 1024 * 1024;
pub const MAX_SECONDS: usize = 20 * 60;
pub const OUTPUT_RATE: usize = 16_000;
const MAX_OUTPUT_SAMPLES: usize = MAX_SECONDS * OUTPUT_RATE;

static CANCELLED: AtomicBool = AtomicBool::new(false);

// Symphonia uses UnexpectedEof both at a clean boundary and for truncated frames.
pub fn validate_adts(audio: &[u8]) -> Result<(), String> {
    let mut offset = 0;
    while offset < audio.len() {
        let remaining = &audio[offset..];
        if remaining.len() < 7 || remaining[0] != 0xff || remaining[1] != 0xf1 {
            return Err("invalid or truncated ADTS header".into());
        }
        if (remaining[2] >> 2) & 0x0f >= 13 || remaining[6] & 3 != 0 {
            return Err("unsupported ADTS parameters".into());
        }
        let header_len = 7;
        let frame_len = (((remaining[3] & 3) as usize) << 11)
            | ((remaining[4] as usize) << 3)
            | ((remaining[5] as usize) >> 5);
        if frame_len < header_len || frame_len > remaining.len() {
            return Err("invalid or truncated ADTS frame".into());
        }
        offset += frame_len;
    }
    if offset == 0 {
        return Err("empty audio".into());
    }
    Ok(())
}

/// Incremental linear resampler from `in_rate` to `OUTPUT_RATE` (16 kHz).
struct IncrementalResampler {
    in_rate: u64,
    out_index: u64,
    in_start: u64,
    prev_sample: Option<f32>,
    out: Vec<f32>,
}

impl IncrementalResampler {
    fn new(in_rate: usize) -> Self {
        Self {
            in_rate: in_rate as u64,
            out_index: 0,
            in_start: 0,
            prev_sample: None,
            out: Vec::new(),
        }
    }

    fn push(&mut self, chunk: &[f32]) -> Result<(), String> {
        if chunk.is_empty() {
            return Ok(());
        }
        if self.in_rate == OUTPUT_RATE as u64 {
            if self.out.len() + chunk.len() > MAX_OUTPUT_SAMPLES {
                return Err("audio duration exceeds limit".into());
            }
            self.out.extend_from_slice(chunk);
            self.in_start += chunk.len() as u64;
            return Ok(());
        }
        let chunk_end = self.in_start + chunk.len() as u64;
        loop {
            let pos = self.out_index * self.in_rate;
            let idx = pos / OUTPUT_RATE as u64;
            let frac = (pos % OUTPUT_RATE as u64) as f32 / OUTPUT_RATE as f32;
            // Need sample at idx and (when frac > 0) idx + 1 to interpolate cleanly across chunk boundaries.
            let needed_max = if frac == 0.0 { idx } else { idx + 1 };
            if needed_max >= chunk_end {
                break;
            }
            let a = self.sample_at(idx, chunk);
            let b = if frac == 0.0 { a } else { self.sample_at(idx + 1, chunk) };
            if self.out.len() >= MAX_OUTPUT_SAMPLES {
                return Err("audio duration exceeds limit".into());
            }
            self.out.push(a + (b - a) * frac);
            self.out_index += 1;
        }
        self.prev_sample = chunk.last().copied();
        self.in_start = chunk_end;
        Ok(())
    }

    fn sample_at(&self, global_idx: u64, chunk: &[f32]) -> f32 {
        if global_idx < self.in_start {
            self.prev_sample.unwrap_or(chunk[0])
        } else {
            chunk[(global_idx - self.in_start) as usize]
        }
    }

    fn finish(mut self) -> Result<Vec<f32>, String> {
        if self.in_rate != OUTPUT_RATE as u64 {
            let target_count = ((self.in_start * OUTPUT_RATE as u64) / self.in_rate) as usize;
            if self.out.len() > target_count {
                self.out.truncate(target_count);
            } else {
                let last = self.prev_sample.unwrap_or(0.0);
                while self.out.len() < target_count {
                    if self.out.len() >= MAX_OUTPUT_SAMPLES {
                        return Err("audio duration exceeds limit".into());
                    }
                    self.out.push(last);
                }
            }
        }
        Ok(self.out)
    }
}

pub fn decode_audio(audio: &[u8], cancelled: &AtomicBool) -> Result<Vec<f32>, String> {
    if audio.is_empty() || audio.len() > MAX_COMPRESSED_AUDIO {
        return Err("input exceeds limit or is empty".into());
    }
    let is_adts = audio.len() >= 2 && audio[0] == 0xff && audio[1] & 0xf6 == 0xf0;
    let is_mp4 = !is_adts && audio.get(4..8) == Some(b"ftyp");
    if !is_adts && !is_mp4 {
        return Err("unsupported audio container".into());
    }
    if is_adts {
        validate_adts(audio)?;
    }
    let stream = MediaSourceStream::new(Box::new(Cursor::new(audio.to_vec())), Default::default());
    let mut probe = symphonia::core::probe::Probe::default();
    probe.register_all::<symphonia::default::formats::AdtsReader>();
    probe.register_all::<symphonia::default::formats::IsoMp4Reader>();
    let mut format = probe
        .format(
            &Hint::new(),
            stream,
            &FormatOptions::default(),
            &MetadataOptions::default(),
        )
        .map_err(|e| e.to_string())?
        .format;
    let track = format.default_track().ok_or("missing audio track")?;
    let id = track.id;
    let time_base = track.codec_params.time_base;
    let mut decoder = symphonia::default::get_codecs()
        .make(&track.codec_params, &DecoderOptions::default())
        .map_err(|e| e.to_string())?;

    let mut sample_rate = 0usize;
    let mut source_frames = 0usize;
    let mut resampler: Option<IncrementalResampler> = None;
    let mut mono_scratch = Vec::new();

    loop {
        if cancelled.load(Ordering::Acquire) {
            return Err("cancelled".into());
        }
        let packet = match format.next_packet() {
            Ok(packet) => packet,
            Err(Error::IoError(e)) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
            Err(e) => return Err(e.to_string()),
        };
        if packet.track_id() != id {
            continue;
        }
        let decoded = decoder.decode(&packet).map_err(|e| e.to_string())?;
        let rate = decoded.spec().rate as usize;
        let channels = decoded.spec().channels.count();
        if !(8_000..=48_000).contains(&rate)
            || !(1..=2).contains(&channels)
            || (sample_rate != 0 && sample_rate != rate)
        {
            return Err("unsupported audio parameters".into());
        }
        if sample_rate == 0 {
            sample_rate = rate;
            resampler = Some(IncrementalResampler::new(rate));
        }
        if is_mp4 {
            let tb = time_base.ok_or("missing time base")?;
            let scale = u128::from(tb.numer) * rate as u128;
            if u128::from(packet.ts()) * scale != source_frames as u128 * u128::from(tb.denom)
                || u128::from(packet.dur()) * scale != decoded.frames() as u128 * u128::from(tb.denom)
            {
                return Err("unsupported presentation timeline".into());
            }
        }
        if source_frames + decoded.frames() > MAX_SECONDS * rate {
            return Err("audio duration exceeds limit".into());
        }
        let mut buf = SampleBuffer::<f32>::new(decoded.capacity() as u64, *decoded.spec());
        buf.copy_interleaved_ref(decoded);
        mono_scratch.clear();
        mono_scratch.extend(
            buf.samples()
                .chunks_exact(channels)
                .map(|c| c.iter().sum::<f32>() / channels as f32),
        );
        source_frames += mono_scratch.len();
        resampler.as_mut().unwrap().push(&mono_scratch)?;
    }
    if sample_rate == 0 {
        return Err("empty audio".into());
    }
    resampler.unwrap().finish()
}

/// Decodes a direct ByteBuffer (full capacity of sealed SharedMemory) containing AAC ADTS or M4A
/// bytes into 16 kHz mono float PCM. Returns null on invalid audio, oversized input, or cancellation.
#[unsafe(no_mangle)]
pub extern "system" fn Java_im_collie_speechdog_ipc_AudioDecoderNative_decodePcm16k<'a>(
    env: jni::JNIEnv<'a>,
    _class: jni::objects::JClass<'a>,
    audio: jni::objects::JByteBuffer<'a>,
) -> jni::sys::jfloatArray {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Vec<f32>, String> {
        let size = env
            .get_direct_buffer_capacity(&audio)
            .map_err(|e| e.to_string())?;
        if size == 0 || size > MAX_COMPRESSED_AUDIO {
            return Err("input exceeds limit or is empty".into());
        }
        let ptr = env
            .get_direct_buffer_address(&audio)
            .map_err(|e| e.to_string())?;
        // SAFETY: Caller holds the read-only direct ByteBuffer alive for the duration of this JNI call.
        let bytes = unsafe { std::slice::from_raw_parts(ptr, size) };
        decode_audio(bytes, &CANCELLED)
    }));
    match result {
        Ok(Ok(samples)) => match env.new_float_array(samples.len() as jni::sys::jsize) {
            Ok(array) => {
                if env.set_float_array_region(&array, 0, &samples).is_ok() {
                    array.into_raw()
                } else {
                    std::ptr::null_mut()
                }
            }
            Err(_) => std::ptr::null_mut(),
        },
        _ => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_im_collie_speechdog_ipc_AudioDecoderNative_cancel(
    _env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
) {
    CANCELLED.store(true, Ordering::Release);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_complete_adts_frames_and_rejects_truncation() {
        let frame = [0xff, 0xf1, 0x50, 0x80, 0x01, 0x3f, 0xfc, 0xaa, 0xbb];
        assert!(validate_adts(&frame).is_ok());
        let mut two = frame.to_vec();
        two.extend_from_slice(&frame);
        assert!(validate_adts(&two).is_ok());
        for len in 1..frame.len() {
            assert!(validate_adts(&frame[..len]).is_err(), "accepted {len} bytes");
        }
        two.pop();
        assert!(validate_adts(&two).is_err());
        for second in [0xf0, 0xf9, 0xf8] {
            let mut unsupported = frame;
            unsupported[1] = second;
            assert!(validate_adts(&unsupported).is_err());
        }
        let mut multiple_blocks = frame;
        multiple_blocks[6] |= 1;
        assert!(validate_adts(&multiple_blocks).is_err());
    }

    #[test]
    fn truncated_containers_never_produce_samples() {
        let cancelled = AtomicBool::new(false);
        for prefix in [b"\xff\xf1".as_slice(), b"\x00\x00\x01\x00ftyp"] {
            for length in 0..256 {
                let mut audio = prefix.to_vec();
                audio.resize(length, 0);
                assert!(decode_audio(&audio, &cancelled).is_err());
            }
        }
    }

    #[test]
    fn rejects_unsupported_containers() {
        let cancelled = AtomicBool::new(false);
        assert!(decode_audio(b"RIFF\x00\x00\x00\x00WAVEfmt ", &cancelled).is_err());
        assert!(decode_audio(b"OggS\x00\x02", &cancelled).is_err());
        assert!(decode_audio(b"", &cancelled).is_err());
    }

    #[test]
    fn incremental_resampler_matches_batch_linear_resampling() {
        for &rate in &[16_000usize, 24_000, 44_100, 48_000] {
            let source: Vec<f32> = (0..3000).map(|i| (i as f32 * 0.01).sin()).collect();
            let mut inc = IncrementalResampler::new(rate);
            for chunk in source.chunks(137) {
                inc.push(chunk).unwrap();
            }
            let got = inc.finish().unwrap();
            let expected_len = ((source.len() as u64 * OUTPUT_RATE as u64) / rate as u64) as usize;
            assert_eq!(got.len(), expected_len, "rate={rate}");
            for (i, &g) in got.iter().enumerate() {
                let pos = i as u64 * rate as u64;
                let idx = (pos / OUTPUT_RATE as u64) as usize;
                let frac = (pos % OUTPUT_RATE as u64) as f32 / OUTPUT_RATE as f32;
                let a = source[idx];
                let b = source.get(idx + 1).copied().unwrap_or(a);
                let exp = a + (b - a) * frac;
                assert!((g - exp).abs() < 1e-5, "rate={rate} i={i} got={g} exp={exp}");
            }
        }
    }
}
