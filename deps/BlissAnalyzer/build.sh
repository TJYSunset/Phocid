#!/usr/bin/env bash
set -euo pipefail

# Builds libbliss_jni.so for all four Android ABIs into
# ../../app/src/main/jniLibs/<abi>/ using cargo-ndk.
#
# Prerequisites:
#   - cargo, cargo-ndk and the rustup targets:
#       rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
#   - An Android NDK, reachable via ANDROID_HOME (or ANDROID_SDK_ROOT), or
#     explicitly via ANDROID_NDK_HOME.
#
# Usage: ./build.sh

cd "$(dirname "$0")"

if [[ -z "${ANDROID_NDK_HOME:-}" && -n "${ANDROID_HOME:-}" ]]; then
    export ANDROID_NDK_HOME=$(find "$ANDROID_HOME/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort | tail -n 1 || true)
fi

cargo ndk \
    -t arm64-v8a \
    -t armeabi-v7a \
    -t x86 \
    -t x86_64 \
    -o ../../app/src/main/jniLibs \
    build --release