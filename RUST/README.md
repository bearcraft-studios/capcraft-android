# CapCraft Rust Android bridge

This directory contains the Rust workspace and NDK build path for CapCraft Android. The Kotlin wrapper remains optional: when the native library is absent or fails, existing Kotlin processing remains available.

## Android native outputs

For `arm64-v8a` and `armeabi-v7a`, the Android package includes four native libraries under `app/src/main/jniLibs/<abi>/`:

- `libconcat_android.so` — JNI entry points and Rust feature code.
- `libsherpa-onnx-c-api.so` — Sherpa-ONNX runtime library.
- `libonnxruntime.so` — ONNX Runtime 1.27.1 from the pinned Sherpa release.
- `libc++_shared.so` — the C++ runtime from the selected Android NDK.

The Kotlin app excludes `x86_64`. The ONNX binding uses API 27 with dynamic loading, so the Rust bridge does not fetch or copy another ONNX runtime binary.

## Implemented JNI operations

`NativeRustBridge.nativeCutoutMask` takes tightly packed RGBA8 pixels and image dimensions. It runs the bundled selfie segmentation model through `concat-vision` and returns a grayscale PNG probability mask.

`NativeRustBridge.nativeApplyBrush` takes a grayscale PNG mask, a JSON array of project-format strokes, and the source aspect ratio. It uses the mask painting implementation from `concat-vision`. Smart-brush tools use the crate's confidence-based fallback; this endpoint does not accept a separate smart-region model result.

`NativeRustBridge.nativeTrackCameraMotion` analyzes two RGBA8 frames with the crate's optical-flow tracker. It returns JSON containing the estimated similarity transform or a `flat` status. Translation values use normalized frame-height units.

`NativeRustBridge.nativeProbeMedia` inspects a file's container, video stream, frame cadence, and audio streams through FFmpeg. `nativeDecodeMediaFrame` requests software decoding and returns tightly packed RGBA8 pixels for the first frame at or after a timestamp. These JNI endpoints cover probing and frame fallback, not whole-file transcoding.

`NativeRustBridge.nativeWhisperTranscribe` runs Whisper.cpp offline over mono float32 little-endian PCM at 16 kHz. It returns a JSON array of text segments with start/end times in seconds. The caller supplies the Whisper model file and decodes/resamples audio to that PCM format.

`NativeRustBridge.nativeKokoroTts` uses Sherpa-ONNX to synthesize a WAV from a downloaded Kokoro model folder. The folder must include an ONNX model, `voices.bin`, and `tokens.txt`; optional eSpeak-NG data and lexicons improve language support. `nativeDenoisePcm` runs Sherpa's GTCRN offline speech denoiser on mono float32 little-endian PCM and writes a WAV. The caller supplies the GTCRN ONNX model. These interfaces return JSON with the output path, sample rate, and duration.

The workspace includes the original `concat-core`, `concat-project`, `concat-vision`, and `concat-media` sources needed by these operations. Android builds link static FFmpeg archives from `RUST/vendor/ffmpeg/<target>` into `libconcat_android.so`; FFmpeg shared libraries are not packaged. JNI errors are raised as `IllegalArgumentException`; Kotlin convenience methods convert failures to `null` so callers can use their existing fallback.

The bridge exposes offline captions, Kokoro neural TTS, GTCRN speech denoising, and FFmpeg probe/frame fallback. Model downloads and conversion of the app's audio clips to PCM are caller responsibilities. Voice denoising requires a GTCRN model file. Whole-file media transcoding is not exposed yet.

## Build and test

The GitHub workflow pins Rust 1.93.1, installs Android NDK 27, cross-builds both ARM ABIs, fetches the runtime libraries, assembles the debug APK, and checks that no x86-64 libraries are packaged.

Install Rust, Android SDK/NDK, and `cargo-ndk`, then run:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
cargo install cargo-ndk
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/<installed-version>"
./RUST/build-android.sh
./RUST/fetch-sherpa-android.sh
./gradlew :app:assembleDebug
```

`build-android.sh` builds static FFmpeg prefixes for both ARM targets when their archives are missing. Set `BUILD_FFMPEG=0` to reuse prefixes already present under `RUST/vendor/ffmpeg/`.

To run host-side checks without an ONNX Runtime host library:

```sh
cargo fmt --manifest-path RUST/Cargo.toml -p concat-android -- --check
cargo test --manifest-path RUST/Cargo.toml -p concat-core -p concat-project -p concat-vision -- \
  --skip the_model_loads_and_answers_a_mask_of_its_size \
  --skip the_person_model_works_at_the_pictures_shape
```

The two skipped tests perform model inference and require a host-compatible `libonnxruntime.so`. The JNI crate's full host check additionally needs FFmpeg 8+ headers and libraries through `FFMPEG_DIR`; Android builds get the static FFmpeg prefix from the build script.
