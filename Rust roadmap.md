# CapCraft — Roadmap Lengkap Mesin Rust & Build Otomatis GitHub

Dokumen ini menjadi panduan menyeluruh dari **tahap mengembalikan sumber Rust agar bisa di-build penuh secara otomatis di GitHub Actions (tanpa memasukkan `.so` manual)** hingga **roadmap pengembangan fitur maksimal untuk mesin Rust** (GPU `wgpu`, AI Vision, Audio/Speech, serta ekspansi animasi teks, efek, dan transisi).

---

## 0. Kondisi Baseline Saat Ini (Sudah Tersambung di Kotlin)

Jembatan JNI di Kotlin (`app/src/main/java/io/github/artcraftandroid/capcraft/core/NativeRustBridge.kt`) sudah aktif dan memanggil 10 fungsi dari `libconcat_android.so` untuk `arm64-v8a` & `armeabi-v7a`:

| Domain | Simbol JNI di `NativeRustBridge.kt` | Capability ID | Lokasi Pemakaian di Kotlin |
| :--- | :--- | :--- | :--- |
| Info Engine | `nativeVersion`, `nativeCapabilitiesJson` | — | `NativeRustBridge.kt` |
| Vision Cutout | `nativeCutoutMask`, `nativeApplyBrush` | `vision.cutout.selfie`, `vision.brush.mask` | `CutoutMasks.kt`, `MediaTools.kt` |
| Vision Motion | `nativeTrackCameraMotion` | `vision.camera.motion` | `MediaTools.kt` (`track`, `cameraTrack`, `stabilize`) |
| Media FFmpeg | `nativeProbeMedia`, `nativeDecodeMediaFrame` | `media.ffmpeg.probe`, `media.ffmpeg.software-decode-frame` | `MediaProbeAndThumbs.kt` (pelengkap & fallback) |
| Speech STT | `nativeWhisperTranscribe` | `speech.whisper.offline-captions` | `MediaTools.kt` + `SpeechModels.kt` (`autoCaptions`, `autoLyrics`, `transcript`) |
| Speech TTS | `nativeKokoroTts` | `speech.kokoro.tts-wav` | `MediaTools.kt` + `SpeechModels.kt` (`textToSpeech`, `speakText`, `enterCaptionsSpoken`) |
| Voice Denoise | `nativeDenoisePcm` | `speech.gtcrn.voice-denoise-wav` | `MediaTools.kt` (`isolateVoice`, `autoLyrics`) + `PlaybackEngine.kt` |

> **Aturan kompatibilitas proyek Android yang wajib dijaga:**
> `namespace = "io.github.artcraftandroid.capcraft"`, `applicationId = "com.aistudio.capcraft.krmvqx"`, `minSdk = 29`, `compileSdk = 36`, `targetSdk = 36`. Jangan ubah `signingConfigs` atau `debug.keystore*`, dan selalu jaga sinkronisasi budget RAM dengan `AutoAdaptiveGovernor.kt` serta `trimMemory(level)` di `Models.kt`.

### Status Integrasi Native Rust & Backlog GitHub (`MESIN RUST`)
*(Seluruh fitur Android/Kotlin murni — Media3 Transformer fallback, ML Kit Pose/Face/Retouch, Motion Blur & Deflicker, Tipografi Teks Pro, AGSL `RuntimeShader`, dan `rive-android` — sudah selesai di modul Kotlin; sisa item di bawah adalah pekerjaan compile Rust/NDK di GitHub Actions.)*

- [x] **Bridge Rust Vision, Media & Speech (`app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}` -> `NativeRustBridge.kt`)**:
  - `libconcat_android.so` (`vision.*`, `media.ffmpeg.*`, `speech.*`), `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, dan `libc++_shared.so` untuk ABI 64-bit & 32-bit sudah terpasang dan tersambung penuh di Kotlin bersama aturan keep ProGuard.
- [ ] **Tambahan Simbol JNI yang Masih Perlu Dikerjakan di GitHub (`concat-android`)**:
  - Ekspor JNI tambahan untuk pose/face/retouch & optical-flow motion blur / deflicker dari `concat-vision` sebagai akselerator native atas pipeline ML Kit/Kotlin.
- [ ] **Opsi Native Performa Tinggi**:
  - `resvg` / `ThorVG` (akselerator opsional untuk render SVG kompleks di CPU/Rust).
  - `Google Oboe` (playback audio C++ ultra-low-latency & monitoring rekaman suara).
  - `wgpu-3D / Rend3` (jika seluruh kompositor dipindahkan ke pipeline Rust `concat-render` penuh).

---

## 1. Tahap 1 — Mengembalikan Build Rust Penuh di GitHub (Tanpa Upload `.so` Manual)

Status implementasi: **selesai untuk pipeline Android**. Workspace khusus bridge Android berada di `RUST/`; sumber engine desktop yang lebih lengkap tetap berada di `src/`. Commit `275afed` sudah lulus [GitHub Actions](https://github.com/hafefrock/capcraft-android/actions/runs/48590587647) untuk build Rust kedua ABI, verifikasi simbol JNI, test crate, build APK debug, dan verifikasi library native di dalam APK.

Workspace `RUST/` berisi lima crate yang diperlukan untuk bridge Android (`concat-core`, `concat-project`, `concat-vision`, `concat-media`, `concat-android`).

### A. 4 Komponen `src/` yang Harus Dilengkapi di Repo GitHub
1. **Workspace Root (`src/Cargo.toml` & `src/Cargo.lock`)**
   - Daftarkan `[workspace] members = ["crates/*"]` dan seluruh `[workspace.dependencies]` (seperti `wgpu`, `ort`, `serde`, `serde_json`, `pollster`, `concat-core`, dll.) karena setiap `src/crates/*/Cargo.toml` menggunakan `.workspace = true`.
   - Tambahkan `[profile.release]` khusus mobile:
     ```toml
     [profile.release]
     opt-level = 3
     lto = "thin"
     codegen-units = 1
     strip = "symbols"
     ```
2. **Crate Dasar (`src/crates/concat-core`)**
   - Pulihkan/masukkan `concat-core` dari repo induk agar seluruh crate tidak error saat resolusi dependensi.
3. **Crate JNI Android (`src/crates/concat-android`)**
   - Set `crate-type = ["cdylib"]` dan nama library `concat_android` sehingga menghasilkan `libconcat_android.so`.
   - Pertahankan **seluruh 10 simbol JNI** dengan package `io.github.artcraftandroid.capcraft.core.NativeRustBridge` agar kode Kotlin tetap kompatibel 100%, sambil siap ditambah simbol baru di tahap selanjutnya.
4. **Dukungan ABI 32-bit `armeabi-v7a` (Selesai untuk pipeline Android)**
   - Tambahkan target `armv7a-linux-androideabi` ke:
     - `src/scripts/ffmpeg-mobile.sh`: case `--arch=arm --cpu=armv7-a --enable-neon` + linker `--extra-ldflags="-Wl,-z,max-page-size=16384"`.
     - `src/scripts/sherpa-mobile.sh`: pemetaan ke folder `jniLibs/armeabi-v7a`.
     - `src/scripts/mobile-env.sh`: pemetaan ABI `armeabi-v7a` serta flag wajib Android 15+ (`-C link-arg=-Wl,-z,max-page-size=16384`).

### B. Alur Workflow Otomatis GitHub Actions (`.github/workflows/android-rust-build.yml`)
Dengan workflow ini, Anda **tidak perlu commit `.so` raksasa ke Git**—setiap *push*, GitHub Actions akan menyusun `FFmpeg` + `Sherpa-ONNX` + `libconcat_android.so` lalu langsung membungkus APK:

```yaml
name: Build CapCraft (Rust + Android)

on:
  push:
    branches: [ main ]
  workflow_dispatch:

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4

      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 17

      - uses: android-actions/setup-android@v3
      - name: Install NDK & SDK Platform
        run: sdkmanager "platforms;android-36" "ndk;27.2.12479018"

      - name: Setup Rust Toolchain (pinned 1.93.1)
        uses: dtolnay/rust-toolchain@master
        with:
          toolchain: 1.93.1
          targets: aarch64-linux-android,armv7-linux-androideabi

      - name: Install cargo-ndk
        uses: taiki-e/install-action@cargo-ndk

      - name: Cache FFmpeg & Sherpa-ONNX vendor
        id: cache-vendor
        uses: actions/cache@v4
        with:
          path: src/vendor
          key: vendor-${{ runner.os }}-${{ hashFiles('src/scripts/*.sh', 'src/Cargo.lock') }}

      - name: Build FFmpeg & Fetch Sherpa-ONNX (arm64-v8a)
        if: steps.cache-vendor.outputs.cache-hit != 'true'
        working-directory: src
        run: |
          export ANDROID_HOME=${ANDROID_HOME:-$ANDROID_SDK_ROOT}
          export ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)
          ./scripts/ffmpeg-mobile.sh aarch64-linux-android
          ./scripts/sherpa-mobile.sh aarch64-linux-android

      - name: Compile libconcat_android.so & Sync jniLibs
        working-directory: src
        run: |
          export ANDROID_HOME=${ANDROID_HOME:-$ANDROID_SDK_ROOT}
          export ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)
          eval "$(./scripts/mobile-env.sh aarch64-linux-android)"
          cargo ndk -t arm64-v8a --platform 29 build --release -p concat-android
          mkdir -p ../app/src/main/jniLibs/arm64-v8a
          cp target/aarch64-linux-android/release/libconcat_android.so ../app/src/main/jniLibs/arm64-v8a/
          cp vendor/sherpa-onnx/jniLibs/arm64-v8a/*.so ../app/src/main/jniLibs/arm64-v8a/

      - name: Build Android APK
        run: ./gradlew :app:assembleDebug

      - uses: actions/upload-artifact@v4
        with:
          name: capcraft-debug-apk
          path: app/build/outputs/apk/debug/app-debug.apk
```

> **Catatan penting `jniLibs`:** Pastikan hanya ada **satu versi `libc++_shared.so` per ABI** di `app/src/main/jniLibs/<abi>/` agar task Gradle `mergeDebugJniLibFolders` tidak bentrok.

---

## 2. Tahap 2 — Mengaktifkan Pipeline GPU & Export Penuh (`concat-render` + `concat-export`)

Saat ini Kotlin masih merender preview/export melalui `GpuSceneRenderer.kt` dan `FrameCompositor.kt`, padahal `src/crates/concat-render` dan `concat-export` sudah menyimpan mesin kompositor lengkap berbasis **`wgpu` (Vulkan)**.

- [ ] **Zero-Copy Preview via `ANativeWindow` / `Surface`**
  - Ekspor handle surface Android (`ANativeWindow_fromSurface`) dari `SurfaceView` / `TextureView` ke `wgpu` di `concat-render`.
  - Menghilangkan penyalinan `ByteArray` RGBA bolak-balik lewat JNI sehingga preview timeline 1080p/4K, LUT `.cube`, blend mode, dan transisi shader berjalan murni di GPU pada 60 fps.
- [ ] **Export Penuh di Rust (`concat-export` + `concat-media/encode.rs`)**
  - Pakai `concat-export` (`flatten.rs`, `chains.rs`, `resolve.rs`) + `FFmpeg 8.1` (`--enable-jni --enable-mediacodec` di `concat-media/hardware.rs`) agar hasil export MP4/GIF **100% identik dengan preview**, mendukung *pipelining* multi-thread tanpa bottleneck JVM/Bitmap GC.
- [ ] **Smart Prefetch & Disk/RAM Cache (`concat-media/prefetch.rs` & `pool.rs`)**
  - Sambungkan `trimMemory(level)` dari Android (`Models.kt`) ke buffer pool Rust agar HP RAM 3–4 GB (`DeviceTier.CONSTRAINED` di `AutoAdaptiveGovernor`) tetap aman dari OOM.

---

## 3. Tahap 3 — Memaksimalkan Fitur AI Vision & Audio/Speech Nyata

- [ ] **AI Video Upscaler / HD Enhance (`concat-render/src/upscale.rs` & `concat-vision/src/enhance.rs`)**
  - Ekspor JNI untuk modul *upscale* dan *enhance* yang sudah ada di Rust agar fitur **Enhance** tidak sekadar filter kontras, melainkan pemulihan ketajaman & *de-artifacting* nyata.
- [ ] **Akselerasi Hardware NPU/GPU untuk ONNX (`NNAPI` / Vulkan EP)**
  - `concat-vision/Cargo.toml` sudah memasang fitur `ort` `nnapi` di target Android. Daftarkan Execution Provider hardware secara aman (dengan fallback otomatis ke CPU XNNPACK/NEON) agar **Cutout**, **GTCRN Denoise**, dan **Upscaler** berjalan 3–5× lebih cepat dan hemat baterai.
- [ ] **Body Effects (`BodyEffects.kt`) & Retouch Wajah Nyata**
  - Tambahkan model ONNX ringan di `concat-vision` (seperti *MoveNet/BlazePose* untuk 17–33 titik tubuh + *Face Landmark* untuk retouch kulit/mata/senyum) agar efek tubuh menempel presisi mengikuti gerakan subjek.
- [ ] **Optical Flow SIMD NEON untuk `Motion Blur`, `Slow-Mo`, & `Deflicker`**
  - Implementasikan estimasi gerak *dense/block optical flow* terakselerasi `aarch64 NEON` di `concat-vision` agar fitur `motionBlur`, `smoothSlowMotion`, dan `removeFlicker` di `MediaTools.kt` memproses piksel antar-frame secara nyata.
- [ ] **Expressive Speech & Voice Cloning (`concat-speech/src/chatterbox.rs`)**
  - `concat-speech` sudah memiliki implementasi `chatterbox.rs`. Optimalkan atau sediakan varian terkuantisasi INT8/FP16 opsional agar pengguna bisa melakukan *voice cloning* atau intonasi suara lebih ekspresif di samping 36 suara Kokoro.
- [ ] **Audio Ultra-Low-Latency dengan Google Oboe (`concat-media/audio.rs` & `scrub.rs`)**
  - Hubungkan graph audio Rust ke **Oboe (`AAudio` / `OpenSL ES`)** agar *audio scrubbing*, pemantauan (*monitoring*) rekaman suara, EQ, reverb, dan time-stretch tanpa *audio glitch*.

---

## 4. Tahap 4 — Memperbanyak Animasi Teks, Efek Visual, Transisi, & Aset Modular

Arsitektur `concat-effects` dan `concat-text` sudah dibangun agar konten kreatif bisa ditambah terus-menerus tanpa membongkar ulang mesin inti.

### A. Memperbanyak Efek & Transisi (`concat-effects/src/catalogue.rs` + `shader.rs`)
- [ ] **Tambah Paket Shader WGSL Baru**:
  - Efek 1-input (`effect.wgsl`): *CRT/Analog VHS, Halation Film, Lens Flare, Radial/Zoom Blur, Glitch RGB Split, Kaleidoscope, Tilt-Shift, Neon Edge, Fisheye, Motion Trails*.
  - Transisi 2-input (`[transition]` + `progress`): *Whip Pan, Zoom In/Out Blur, Ink Bleed, Luma Wipe, Glitch Cut, Page Curl, Spin/Swirl, Light Leak Burn*.
- [ ] **Sistem Unduh Paket Efek / LUT On-Demand (`Catalogue::load_dir`)**:
  - `concat-effects` sudah mendukung `load_dir()` untuk memuat paket shader + `.cube` LUT dari direktori lokal/unduhan. Dengan menyambungkan ini ke Android (`EngineEnv.modelsDir` atau folder `effects/`), Anda bisa **merilis efek, filter, LUT, dan transisi baru dari server/GitHub Releases tanpa wajib update APK di Play Store**.
- [ ] **Expression Animation (`concat-effects/src/expr.rs`)**:
  - Manfaatkan evaluator ekspresi di `expr.rs` untuk efek yang berdenyut otomatis mengikuti *beat* musik dari `detectBeats(...)`.

### B. Memperbanyak Animasi Teks Pro (`concat-text` + `TextPanels.kt`)
`concat-text` sudah membawa **HarfBuzz murni Rust (`rustybuzz`)**, `fontdb`, `ttf-parser`, `unicode-bidi`, `unicode-linebreak`, dan `tiny-skia`:
- [ ] **Animasi Per-Kata & Per-Karakter (In / Out / Loop)**:
  - Render transformasi per-glyph/per-kluster di `concat-text` untuk animasi *Typewriter, Word Pop, Bounce In, Wave Loop, Split Reveal, Glitch Shake, Neon Flicker, Rubber Stretch*.
- [ ] **Teks Mengikuti Kurva / Path SVG**:
  - Gunakan outline glyph `ttf-parser` + kurva Bezier untuk menempelkan teks melengkung di atas path, lalu raster ke tekstur `tiny-skia` atau mesh `wgpu`.
- [ ] **Efek Karaoke Otomatis Tersinkron Whisper**:
  - Ekspor timestamp level kata (*word-level timestamps*) dari `whisper-rs` (`concat-speech`) ke `MediaTools.kt`, lalu sorot kata aktif satu per satu saat playback dan export.

### C. Vektor, Stiker, & 3D Lanjutan
- [ ] **Render SVG Kompleks di Rust (`concat-media/svg.rs` / `resvg`)**: Akselerasi rasterisasi stiker vektor/bubbles beresolusi tinggi hingga 4K tanpa membebani CPU UI thread.
- [ ] **Integrasi Rive (`.riv`)**: Tambahkan runtime interaktif Rive untuk template *lower-third*, intro/outro, dan stiker interaktif yang parameternya bisa diubah dari editor.
- [ ] **Template Video Lengkap (`concat-effects/src/template.rs`)**: Paket template siap pakai yang menggabungkan transisi, LUT, musik beat-marker, dan teks animasi dalam satu ketukan.

---

## 5. Checklist Ringkas Sebelum Naik Rilis Penuh

1. **Verifikasi 16 KB Page Alignment**: Pastikan semua `.so` di `jniLibs/arm64-v8a` (`libconcat_android.so`, `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, `libc++_shared.so`) lulus cek alignment `16384` (syarat wajib Google Play Android 15+).
2. **Uji `CONSTRAINED` Tier (`AutoAdaptiveGovernor`)**: Uji pemakaian memori puncak saat `wgpu` + `Whisper` + `GTCRN` + `Cutout` dipakai bergantian di perangkat RAM 3–4 GB.
3. **Fallback Aman Tetap Dijaga**: Pertahankan fallback Kotlin (`MediaCodec`/`GpuSceneRenderer`/`TextToSpeech`) bila pengguna menjalankan build di ABI yang belum dikompilasi (mis. emulator `x86_64`).
