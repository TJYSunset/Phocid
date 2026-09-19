use bliss_audio::Song;
use jni::errors::Error;
use jni::objects::{JClass, JPrimitiveArray, JString};
use jni::sys::{jboolean, jfloat, jfloatArray, jint};
use jni::{EnvUnowned, Outcome};
use rubato::audioadapter_buffers::direct::InterleavedSlice;
use rubato::{Fft, FixedSync, Resampler};
use symphonia::core::audio::AudioPlanes;
use symphonia::core::audio::AudioBufferRef;
use symphonia::core::codecs::DecoderOptions;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::{MediaSourceStream, MediaSourceStreamOptions};
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

const SAMPLE_RATE: u32 = 22050;
const MAX_SECONDS: u64 = 90;

/// Resamples the given mono samples to 22050 Hz, mirroring the resampling
/// params used by bliss's own `SymphoniaDecoder`.
fn resample_to_22050(samples: &[f32], sample_rate: u32) -> Result<Vec<f32>, String> {
    if sample_rate == SAMPLE_RATE {
        return Ok(samples.to_vec());
    }
    if samples.is_empty() {
        return Ok(Vec::new());
    }
    let mut resampler = Fft::new(sample_rate as usize, SAMPLE_RATE as usize, 1024, 4, 1, FixedSync::Input)
        .map_err(|e| e.to_string())?;
    let output_len = resampler.process_all_needed_output_len(samples.len());
    let mut output = vec![0f32; output_len];
    let input = InterleavedSlice::new(samples, 1, samples.len()).map_err(|e| e.to_string())?;
    let mut output_adapter =
        InterleavedSlice::new_mut(&mut output, 1, output_len).map_err(|e| e.to_string())?;
    let (_, written) = resampler
        .process_all_into_buffer(&input, &mut output_adapter, samples.len(), None)
        .map_err(|e| e.to_string())?;
    output.truncate(written);
    Ok(output)
}

/// Computes the bliss feature vector for the given mono samples. The samples
/// must be f32le, one channel; they are resampled to 22050 Hz if needed.
pub fn analyze_samples(sample_rate: u32, samples: &[f32]) -> Result<Vec<f32>, String> {
    if samples.is_empty() {
        return Err("empty sample array".to_owned());
    }
    let resampled = resample_to_22050(samples, sample_rate)?;
    let analysis = Song::analyze(&resampled).map_err(|e| e.to_string())?;
    Ok(analysis.as_vec())
}

fn mix_to_mono(planes: &AudioPlanes<f32>, take: usize, out: &mut Vec<f32>) {
    let channels: Vec<&[f32]> = planes.planes().to_vec();
    if channels.len() == 1 {
        out.extend_from_slice(&channels[0][..take]);
        return;
    }
    for i in 0..take {
        let mut acc = 0f32;
        for ch in 0..channels.len() {
            acc += channels[ch][i];
        }
        out.push(acc / channels.len() as f32);
    }
}

fn mix_to_mono_s16(planes: &AudioPlanes<i16>, take: usize, out: &mut Vec<f32>) {
    let channels: Vec<&[i16]> = planes.planes().to_vec();
    if channels.len() == 1 {
        for v in &channels[0][..take] {
            out.push(*v as f32 / 32768.0);
        }
        return;
    }
    for i in 0..take {
        let mut acc = 0i64;
        for ch in 0..channels.len() {
            acc += channels[ch][i] as i64;
        }
        out.push((acc / channels.len() as i64) as f32 / 32768.0);
    }
}

/// Decodes any non-opus audio file to mono f32 at its native sample rate,
/// capped at MAX_SECONDS, via Symphonia.
pub fn decode_symphonia(path: &str) -> Result<(u32, Vec<f32>), String> {
    let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let mss = MediaSourceStream::new(Box::new(file), MediaSourceStreamOptions::default());
    let ext = path.rsplit('.').next().unwrap_or("");
    let mut hint = Hint::new();
    hint.with_extension(ext);
    let probed = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .map_err(|e| e.to_string())?;
    let mut format = probed.format;
    let track = format
        .default_track()
        .ok_or_else(|| "no audio track".to_owned())?;
    let track_id = track.id;
    let codec_params = track.codec_params.clone();
    let mut decoder = symphonia::default::get_codecs()
        .make(&codec_params, &DecoderOptions::default())
        .map_err(|e| e.to_string())?;

    let mut frames: Vec<f32> = Vec::new();
    let mut sample_rate: u32 = 0;
    let mut capped = false;

    while !capped {
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(_) => break,
        };
        if packet.track_id() != track_id {
            continue;
        }
        match decoder.decode(&packet) {
            Ok(decoded) => {
                if sample_rate == 0 {
                    sample_rate = decoded.spec().rate;
                }
                let nframes = decoded.frames();
                let room = (sample_rate * MAX_SECONDS as u32).saturating_sub(frames.len() as u32) as usize;
                let take = room.min(nframes);
                match &decoded {
                    AudioBufferRef::F32(buf) => mix_to_mono(&buf.planes(), take, &mut frames),
                    AudioBufferRef::S16(buf) => {
                        mix_to_mono_s16(&buf.planes(), take, &mut frames)
                    }
                    _ => return Err("unsupported sample format".to_owned()),
                }
                if (frames.len() as u64) >= sample_rate as u64 * MAX_SECONDS {
                    capped = true;
                }
            }
            Err(_) => continue,
        }
    }

    if frames.is_empty() {
        return Err("no audio data".to_owned());
    }
    if sample_rate == 0 {
        sample_rate = 44100;
    }
    Ok((sample_rate, frames))
}

/// Vendored libopus linkage (Android only; built per-ABI by `native/*/libopus.a`).
#[cfg(target_os = "android")]
mod opus_ffi {
    use libc::c_int;

    #[repr(C)]
    pub struct OpusDecoder {
        _private: [u8; 0],
    }

    #[link(name = "opus")]
    extern "C" {
        pub fn opus_decoder_create(fs: c_int, channels: c_int, error: *mut c_int) -> *mut OpusDecoder;
        pub fn opus_decoder_destroy(st: *mut OpusDecoder);
        pub fn opus_decode_float(
            st: *mut OpusDecoder,
            data: *const u8,
            len: c_int,
            pcm: *mut f32,
            frame_size: c_int,
            decode_fec: c_int,
        ) -> c_int;
    }
}

/// Decodes an Ogg/Opus file (bypassing MediaCodec, which is unreliably slow on
/// this device under churn) via the vendored `libopus`.
#[cfg(target_os = "android")]
pub fn decode_opus(path: &str) -> Result<(u32, Vec<f32>), String> {
    use ogg::reading::PacketReader;
    use std::io::BufReader;

    let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let mut reader = PacketReader::new(BufReader::new(file));
    let _head = reader.read_packet().map_err(|e| e.to_string())?;
    let _tags = reader.read_packet().map_err(|e| e.to_string())?;

    let mut err = 0;
    let decoder = unsafe { opus_ffi::opus_decoder_create(48000, 2, &mut err) };
    if decoder.is_null() {
        return Err(format!("opus_decoder_create failed err={err}"));
    }

    let mut frames: Vec<f32> = Vec::new();
    let mut scratch = vec![0f32; 5760 * 2];
    let result = (|| -> Result<(), String> {
        while let Ok(Some(pkt)) = reader.read_packet() {
            let data = pkt.data;
            if data.is_empty() {
                continue;
            }
            let n = unsafe {
                opus_ffi::opus_decode_float(
                    decoder,
                    data.as_ptr(),
                    data.len() as i32,
                    scratch.as_mut_ptr(),
                    5760,
                    0,
                )
            };
            if n < 0 {
                continue;
            }
            for i in 0..n as usize {
                frames.push((scratch[2 * i] + scratch[2 * i + 1]) * 0.5);
            }
            if (frames.len() as u64) >= 48000 * MAX_SECONDS {
                break;
            }
        }
        Ok(())
    })();
    unsafe { opus_ffi::opus_decoder_destroy(decoder) };
    result?;

    if frames.is_empty() {
        return Err("no audio data".to_owned());
    }
    Ok((48000, frames))
}

#[cfg(not(target_os = "android"))]
pub fn decode_opus(path: &str) -> Result<(u32, Vec<f32>), String> {
    let _ = path;
    Err("opus decoder not built for host".to_owned())
}

/// Decodes the file at [path] and returns its bliss feature vector. Opus files
/// are decoded in-process with the vendored `libopus`; everything else via
/// Symphonia. Both paths bypass Android's `MediaCodec`.
pub fn analyze_audio_file(path: &str, is_opus: bool) -> Result<Vec<f32>, String> {
    let (sample_rate, samples) = if is_opus {
        decode_opus(path)?
    } else {
        decode_symphonia(path)?
    };
    analyze_samples(sample_rate, &samples)
}

/// JNI entry point. Analyzes the given mono f32 samples and returns their
/// bliss feature vector as a `float[]`, or `null` if the analysis failed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_sunsetware_phocid_data_BlissNative_analyzeSamples<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    samples: JPrimitiveArray<'local, jfloat>,
    sample_rate: jint,
) -> jfloatArray {
    let result = env
        .with_env(|env| -> std::result::Result<jfloatArray, Error> {
            let len = samples.len(env)?;
            let mut buffer = vec![0f32; len];
            samples.get_region(env, 0, &mut buffer)?;
            let features = analyze_samples(sample_rate as u32, &buffer)
                .map_err(|_| Error::JavaException)?;
            let array = JPrimitiveArray::new(env, features.len())?;
            array.set_region(env, 0, features.as_slice())?;
            Ok(array.into_raw() as jfloatArray)
        })
        .into_outcome();
    match result {
        Outcome::Ok(array) => array,
        _ => std::ptr::null_mut(),
    }
}

/// JNI entry point. Decodes the audio file at [path] in-process and returns its
/// bliss feature vector, or `null` on failure. [is_opus] selects the vendored
/// libopus decoder; anything else goes through Symphonia.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_sunsetware_phocid_data_BlissNative_analyzeAudioFile<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    is_opus: jboolean,
) -> jfloatArray {
    let result = env
        .with_env(|env| -> std::result::Result<jfloatArray, Error> {
            let path: String = path.to_string();
            let features = analyze_audio_file(&path, is_opus).map_err(|_| Error::JavaException)?;
            let array = JPrimitiveArray::new(env, features.len())?;
            array.set_region(env, 0, features.as_slice())?;
            Ok(array.into_raw() as jfloatArray)
        })
        .into_outcome();
    match result {
        Outcome::Ok(array) => array,
        _ => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resample_downsamples() {
        let input: Vec<f32> = (0..48000).map(|i| (i as f32 / 48000.0 * 440.0).sin()).collect();
        let out = resample_to_22050(&input, 48000).unwrap();
        assert_eq!(out.len(), 22050);
        assert!(!out.is_empty());
    }

    #[test]
    fn analyze_returns_feature_vector() {
        let samples: Vec<f32> = (0..SAMPLE_RATE * 30)
            .map(|i| 0.5 * (i as f32 / SAMPLE_RATE as f32 * 440.0 * std::f32::consts::TAU).sin())
            .collect();
        let features = analyze_samples(SAMPLE_RATE, &samples).unwrap();
        assert_eq!(features.len(), 23, "unexpected feature count {}", features.len());
        assert!(features.iter().all(|x| x.is_finite()));
    }

    #[test]
    fn analyze_errors_on_empty() {
        assert!(analyze_samples(SAMPLE_RATE, &[]).is_err());
    }
}