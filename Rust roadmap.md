# CapCraft — Roadmap Lengkap Mesin Rust & Build Otomatis GitHub

Dokumen ini menjadi panduan menyeluruh dari **build Rust otomatis di GitHub Actions (tanpa memasukkan `.so` manual)** hingga **roadmap pengembangan fitur maksimal untuk mesin Rust** (GPU `wgpu`, AI Vision, Audio/Speech, serta ekspansi animasi teks, efek, dan transisi).

> **Legenda:** `[x]` = sudah diverifikasi ada di repo. `[ ]` = belum. Setiap centang harus bisa dicek di isi repo atau log Actions, bukan sekadar rencana.
> **Terakhir diselaraskan dengan isi repo: 2026-12-11.**

---

## 0. Kondisi Baseline Saat Ini (Sudah Tersambung di Kotlin)

Jembatan JNI di Kotlin (`app/src/main/java/io/github/artcraftandroid/capcraft/core/NativeRustBridge.kt`) memanggil **12 fungsi** dari `libconcat_android.so` untuk `arm64-v8a` & `armeabi-v7a`. Sumber Rust-nya ada di `RUST/crates/concat-android/src/` (`lib.rs` dan `speech.rs`).

| Domain | Simbol JNI di `NativeRustBridge.kt` | Capability ID | Lokasi Pemakaian di Kotlin |
| :--- | :--- | :--- | :--- |
| Info Engine | `nativeVersion`, `nativeCapabilitiesJson` | — | `NativeRustBridge.kt` |
| Vision Cutout | `nativeCutoutMask`, `nativeApplyBrush` | `vision.cutout.selfie`, `vision.brush.mask` | `CutoutMasks.kt`, `MediaTools.kt` |
| Vision Motion | `nativeTrackCameraMotion` | `vision.camera.motion` | `MediaTools.kt` (`track`, `cameraTrack`, `stabilize`) |
| Vision Optical Flow (*) | `nativeEstimateOpticalFlow` | `vision.optical-flow.motion` | `NativeRustBridge.estimateOpticalFlow` |
| Vision Enhance | `nativeEnhanceFrame` | `vision.enhance.real-esrgan` | `NativeRustBridge.enhanceBitmap` (klip gambar) |
| Media FFmpeg | `nativeProbeMedia`, `nativeDecodeMediaFrame` | `media.ffmpeg.probe`, `media.ffmpeg.software-decode-frame` | `MediaProbeAndThumbs.kt` (pelengkap & fallback) |
| Speech STT | `nativeWhisperTranscribe` | `speech.whisper.offline-captions` | `MediaTools.kt` + `SpeechModels.kt` |
| Speech TTS | `nativeKokoroTts` | `speech.kokoro.tts-wav` | `MediaTools.kt` + `SpeechModels.kt` |
| Voice Denoise | `nativeDenoisePcm` | `speech.gtcrn.voice-denoise-wav` | `MediaTools.kt` + `PlaybackEngine.kt` |

(*) Saat ini `nativeEstimateOpticalFlow` memakai `Tracker` yang sama dengan `nativeTrackCameraMotion` (satu transformasi similaritas per pasangan frame). Ini **belum** optical flow padat/blok.

> **Aturan kompatibilitas proyek Android yang wajib dijaga:**
> `namespace = "io.github.artcraftandroid.capcraft"`, `applicationId = "com.aistudio.capcraft.krmvqx"`, `minSdk = 29`, `compileSdk = 36`, `targetSdk = 36`. Jangan ubah `signingConfigs` atau `debug.keystore*`, dan selalu jaga sinkronisasi budget RAM dengan `AutoAdaptiveGovernor.kt` serta `trimMemory(level)` di `Models.kt`.

### Status Integrasi Native Rust & Backlog GitHub (`MESIN RUST`)
*(Fitur Android/Kotlin murni — Media3 Transformer fallback, ML Kit Pose/Face/Retouch, Motion Blur & Deflicker, Tipografi Teks Pro, AGSL `RuntimeShader`, dan `rive-android` — sudah ada di modul Kotlin; sisa item di bawah adalah pekerjaan Rust/NDK di GitHub Actions.)*

- [x] **Bridge Rust Vision, Media & Speech (`NativeRustBridge.kt` ↔ `libconcat_android.so`)**:
  - 12 simbol JNI tersambung di Kotlin dan diekspor di Rust, dengan fallback Kotlin bila library gagal dimuat.
  - Library native (`libconcat_android.so`, `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, `libc++_shared.so`) untuk `arm64-v8a` & `armeabi-v7a` **dibuat oleh GitHub Actions dan dibungkus ke APK**; folder `app/src/main/jniLibs/` sengaja tidak di-commit (commit `c40e099`).
- [ ] **Tambahan Simbol JNI yang Masih Perlu Dikerjakan**:
  - [x] `nativeEstimateOpticalFlow` (diekspor, masih versi tracker — lihat Tahap 3).
  - [x] `nativeEnhanceFrame` (diekspor dari `concat-vision/enhance.rs`).
  - [ ] Ekspor JNI pose/face/retouch.
  - [ ] Ekspor JNI deflicker.
- [ ] **Opsi Native Performa Tinggi**:
  - `resvg` / `ThorVG` (akselerator opsional untuk render SVG kompleks di CPU/Rust).
  - `Google Oboe` (playback audio C++ ultra-low-latency & monitoring rekaman suara).
  - `wgpu-3D / Rend3` (jika seluruh kompositor dipindahkan ke pipeline Rust `concat-render` penuh).

---

## 1. Tahap 1 — Build Rust Penuh di GitHub (Tanpa Upload `.so` Manual)

**Status: selesai.** Workspace yang di-build ada di **`RUST/`** (5 crate: `concat-core`, `concat-project`, `concat-vision`, `concat-media`, `concat-android`). Folder **`src/`** menyimpan 9 crate engine yang lebih lengkap (`concat-project`, `concat-effects`, `concat-media`, `concat-vision`, `concat-speech`, `concat-render`, `concat-export`, `concat-text`, `concat-host`), tetapi `src/` **belum bisa di-build**: tidak ada `src/Cargo.toml`, `concat-core`, maupun `concat-android` di sana, dan `concat-effects` tidak punya `Cargo.toml`.

- [x] **Workspace root `RUST/Cargo.toml` + `RUST/Cargo.lock`**: `resolver = "3"`, edition 2024, `[workspace.dependencies]` (termasuk `ort` `load-dynamic`), dan `[profile.release]` mobile (`opt-level = 3`, `lto = "thin"`, `codegen-units = 1`, `panic = "abort"`, `strip = "symbols"`).
- [x] **`concat-core` dan `concat-android`** ada di `RUST/crates/`; `concat-android` menghasilkan `libconcat_android.so` dengan 12 simbol JNI.
- [x] **Dukungan ABI 32-bit `armeabi-v7a` (Redmi A3)**: `armv7-linux-androideabi` ada di workflow, dan `RUST/build-android.sh` membangun FFmpeg statis untuk kedua target.
- [x] **Workflow otomatis `.github/workflows/android-rust.yml`**: Rust 1.93.1 + NDK 27.2.12479018, ambil Sherpa-ONNX (`RUST/fetch-sherpa-android.sh`), build kedua ABI (`RUST/build-android.sh`), verifikasi simbol JNI, `cargo test` untuk `concat-core`/`concat-project`/`concat-vision`, build `:app:assembleDebug`, cek 4 library ada di APK untuk kedua ABI dan tanpa `x86_64`, lalu upload artifact `capcraft-android-rust-debug`.
- [x] **Run Actions terbaru hijau** (dikonfirmasi pengguna setelah commit `5a07374`, 2026-12-11).
- [x] **Verifikasi `nm` di workflow mencakup seluruh 12 simbol JNI** (commit `5a07374`, run hijau).

> **Catatan penting `jniLibs`:** pastikan hanya ada **satu versi `libc++_shared.so` per ABI** di `app/src/main/jniLibs/<abi>/` agar task Gradle `mergeDebugJniLibFolders` tidak bentrok.

---

## 2. Tahap 2 — Mengaktifkan Pipeline GPU & Export Penuh (`concat-render` + `concat-export`)

Saat ini Kotlin masih merender preview/export melalui `GpuSceneRenderer.kt` dan `FrameCompositor.kt`. Kompositor `wgpu` (Vulkan) ada di `src/crates/concat-render` dan `concat-export`, tetapi **belum masuk workspace `RUST/`**.

- [ ] **Prasyarat: masukkan crate engine dari `src/` ke workspace `RUST/`**, satu crate per commit, dan pastikan tiap crate lulus `cargo check` di Actions. Urutan dependensi (dari `src/Cargo.lock`):
  - [ ] `concat-effects` (butuh `Cargo.toml` baru: `concat-core`, `concat-project`, `naga`, `serde`, `thiserror`, `toml`)
  - [ ] `concat-render` (butuh `wgpu`, `pollster`, `half`, `concat-vision`, `concat-effects`)
  - [ ] `concat-export`
  - [ ] `concat-text` (16 MB berisi font; dipindah lewat git, bukan API GitHub)
  - [ ] `concat-speech`, `concat-host`
- [ ] **Zero-Copy Preview via `ANativeWindow` / `Surface`**
  - Ekspor handle surface Android (`ANativeWindow_fromSurface`) dari `SurfaceView` / `TextureView` ke `wgpu` di `concat-render`.
  - Menghilangkan penyalinan `ByteArray` RGBA bolak-balik lewat JNI sehingga preview timeline 1080p/4K, LUT `.cube`, blend mode, dan transisi shader berjalan di GPU.
- [ ] **Export Penuh di Rust (`concat-export` + `concat-media/encode.rs`)**
  - Pakai `concat-export` (`flatten.rs`, `chains.rs`, `resolve.rs`) + FFmpeg (`--enable-jni --enable-mediacodec`) agar hasil export MP4/GIF identik dengan preview. Saat ini JNI hanya probe dan decode satu frame; transcoding penuh belum diekspor (`!json.contains("media.transcode")` di test).
- [ ] **Smart Prefetch & Disk/RAM Cache (`concat-media/prefetch.rs` & `pool.rs`)**
  - Sambungkan `trimMemory(level)` dari Android (`Models.kt`) ke buffer pool Rust agar HP RAM 3–4 GB (`DeviceTier.CONSTRAINED`) tetap aman dari OOM.

---

## 3. Tahap 3 — Memaksimalkan Fitur AI Vision & Audio/Speech Nyata

- [ ] **AI Video Upscaler / HD Enhance**
  - [x] JNI `nativeEnhanceFrame` (model ONNX dari file, faktor 1/2/4, campuran `strength`) via `concat-vision/enhance.rs`.
  - [x] Kotlin memakainya untuk klip gambar, dengan unduh dan verifikasi model.
  - [ ] Pemakaian untuk klip video (frame demi frame) dan pengukuran memori di tier `CONSTRAINED`.
- [ ] **Akselerasi Hardware NPU/GPU untuk ONNX (`NNAPI` / Vulkan EP)**
  - `RUST/Cargo.toml` memakai `ort` dengan `load-dynamic` + `api-27` tanpa fitur `nnapi`. Daftarkan Execution Provider hardware dengan fallback otomatis ke CPU agar **Cutout**, **GTCRN Denoise**, dan **Upscaler** lebih cepat.
- [ ] **Body Effects (`BodyEffects.kt`) & Retouch Wajah Nyata**
  - Tambahkan model ONNX ringan di `concat-vision` (MoveNet/BlazePose + Face Landmark) agar efek tubuh menempel presisi.
- [ ] **Optical Flow Padat SIMD NEON untuk `Motion Blur`, `Slow-Mo`, & `Deflicker`**
  - Simbol JNI sudah ada, tetapi isinya masih estimasi transformasi tunggal. Implementasikan flow blok/padat dengan NEON agar `motionBlur`, `smoothSlowMotion`, dan `removeFlicker` memproses antar-frame secara nyata.
- [ ] **Expressive Speech & Voice Cloning (`concat-speech/src/chatterbox.rs`)**
  - Crate `concat-speech` masih di `src/` (belum di workspace `RUST/`). Kokoro saat ini lewat `concat-android/src/speech.rs` dengan Sherpa-ONNX.
- [ ] **Audio Ultra-Low-Latency dengan Google Oboe (`concat-media/audio.rs` & `scrub.rs`)**
  - Hubungkan graph audio Rust ke Oboe (`AAudio` / `OpenSL ES`) agar scrubbing, monitoring rekaman, EQ, reverb, dan time-stretch tanpa glitch.

---

## 4. Tahap 4 — Memperbanyak Animasi Teks, Efek Visual, Transisi, & Aset Modular

Arsitektur `concat-effects` dan `concat-text` (di `src/`) disiapkan agar konten kreatif bisa ditambah terus tanpa membongkar mesin inti. Semua item di tahap ini bergantung pada prasyarat Tahap 2 (crate masuk workspace `RUST/`).

### A. Memperbanyak Efek & Transisi (`concat-effects/src/catalogue.rs` + `shader.rs`)
- [ ] **Tambah Paket Shader WGSL Baru**:
  - Efek 1-input (`effect.wgsl`): *CRT/Analog VHS, Halation Film, Lens Flare, Radial/Zoom Blur, Glitch RGB Split, Kaleidoscope, Tilt-Shift, Neon Edge, Fisheye, Motion Trails*.
  - Transisi 2-input (`[transition]` + `progress`): *Whip Pan, Zoom In/Out Blur, Ink Bleed, Luma Wipe, Glitch Cut, Page Curl, Spin/Swirl, Light Leak Burn*.
- [ ] **Sistem Unduh Paket Efek / LUT On-Demand (`Catalogue::load_dir`)**:
  - Sambungkan `load_dir()` ke Android (`EngineEnv.modelsDir` atau folder `effects/`) untuk merilis efek, filter, LUT, dan transisi baru dari server/GitHub Releases tanpa update APK.
- [ ] **Expression Animation (`concat-effects/src/expr.rs`)**:
  - Manfaatkan evaluator ekspresi untuk efek yang berdenyut mengikuti *beat* dari `detectBeats(...)`.

### B. Memperbanyak Animasi Teks Pro (`concat-text` + `TextPanels.kt`)
`concat-text` membawa `rustybuzz`, `fontdb`, `ttf-parser`, `unicode-bidi`, `unicode-linebreak`, dan `tiny-skia`:
- [ ] **Animasi Per-Kata & Per-Karakter (In / Out / Loop)**: *Typewriter, Word Pop, Bounce In, Wave Loop, Split Reveal, Glitch Shake, Neon Flicker, Rubber Stretch*.
- [ ] **Teks Mengikuti Kurva / Path SVG** (outline glyph `ttf-parser` + kurva Bezier).
- [ ] **Efek Karaoke Otomatis Tersinkron Whisper**:
  - `nativeWhisperTranscribe` saat ini hanya mengembalikan segmen (`start`, `end`, `text`). Tambahkan timestamp level kata, lalu sorot kata aktif saat playback dan export.

### C. Vektor, Stiker, & 3D Lanjutan
- [ ] **Render SVG Kompleks di Rust (`concat-media/svg.rs` / `resvg`)**.
- [ ] **Integrasi Rive (`.riv`)** untuk template lower-third, intro/outro, dan stiker interaktif. (Dependensi `rive-android` sudah masuk di sisi Kotlin; belum diverifikasi sebagai fitur lengkap.)
- [ ] **Template Video Lengkap (`concat-effects/src/template.rs`)**: transisi, LUT, beat-marker, dan teks animasi dalam satu ketukan.

---

## 5. Checklist Ringkas Sebelum Naik Rilis Penuh

- [ ] **Verifikasi 16 KB Page Alignment**: semua `.so` di `jniLibs/arm64-v8a` (`libconcat_android.so`, `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, `libc++_shared.so`) lulus cek alignment `16384` (syarat Google Play Android 15+). Tambahkan sebagai langkah verifikasi di workflow.
- [ ] **Uji `CONSTRAINED` Tier (`AutoAdaptiveGovernor`)**: ukur memori puncak saat `wgpu` + `Whisper` + `GTCRN` + `Cutout` + `Enhance` dipakai bergantian di perangkat RAM 3–4 GB.
- [ ] **Fallback Aman Tetap Dijaga**: pertahankan fallback Kotlin (`MediaCodec`/`GpuSceneRenderer`/`TextToSpeech`) bila build berjalan di ABI yang belum dikompilasi (mis. emulator `x86_64`; saat ini APK memang tanpa `x86_64`).
