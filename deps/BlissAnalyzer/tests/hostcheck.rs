use std::path::Path;

use bliss_jni as lib;

#[test]
fn host_decodes_symphonia_wav() {
    let path = "/tmp/opencode/test.wav";
    if !Path::new(path).exists() {
        eprintln!("skipping: {path} missing");
        return;
    }
    let (sr, samples) = lib::decode_symphonia(path).expect("symphonia decode failed");
    assert!(!samples.is_empty());
    assert!(samples.len() > 100_000);
    let features = lib::analyze_samples(sr, &samples).expect("analyze failed");
    assert_eq!(features.len(), 23);
    eprintln!("wav ok sr={sr} samples={} features=23", samples.len());
}

#[test]
#[ignore] // needs android build (vendored libopus) — exercised on-device instead
fn host_decodes_opus_is_skipped() {}