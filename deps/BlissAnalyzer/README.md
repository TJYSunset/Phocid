# BlissAnalyzer

JNI bridge exposing [`bliss-audio`](https://github.com/Polochon-street/bliss-rs) to the Android app for offline "similar songs" recommendations.

## Rebuilding the native library

The four `libbliss_jni.so` files in `app/src/main/jniLibs/` are checked in so a plain Gradle build doesn't need Rust. To rebuild them:

1. Install the Rust toolchain, [`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk) and the Android targets:
   ```sh
   rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
   ```
2. Make sure an Android NDK is reachable via `ANDROID_HOME` (or `ANDROID_SDK_ROOT`).
3. Run:
   ```sh
   ./build.sh
   ```

Optionally, build through Gradle with the `withRust` property:

```sh
./gradlew -PwithRust :app:assembleDebug
```

## API

Exactly one export is provided:

- `org.sunsetware.phocid.data.BlissNative.analyze(path)`: returns the 20-feature `float[]` analysis of the audio file at `path`, or `null` if the file can't be decoded.

## License

GPL-3.0, see `LICENSE` in the bliss-rs upstream repository. Credited in the app's third-party license screen.