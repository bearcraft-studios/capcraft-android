# CapCraft — Roadmap Lanjutan & Panduan Integrasi Teknis (AI Handoff)

Dokumen ini hanya berisi **pekerjaan yang belum selesai** beserta **peta arsitektur, aturan perangkat adaptif, dan lokasi penempatan kode yang tepat** agar AI atau developer berikutnya dapat melanjutkan pengembangan (termasuk integrasi `.so` Rust/C++ atau modul AI Android) secara presisi tanpa merusak fitur yang sudah berjalan.

---

## 1. Aturan Wajib & Kontrak Sistem (Baca Sebelum Mengedit)

1. **Identitas & SDK Proyek (`app/build.gradle.kts`, `gradle/libs.versions.toml`)**:
   - `namespace`: `io.github.artcraftandroid.capcraft`
   - `applicationId`: `com.aistudio.capcraft.krmvqx` (**jangan diubah**)
   - `minSdk = 29`, `compileSdk = 36`, `targetSdk = 36`, Kotlin `2.3.21`, AGP `9.1.0`
   - **Dilarang**: mengubah `compileSdk`, `signingConfigs`, `debug.keystore*`, atau membuat file `local.properties`.
   - **Catatan kompatibilitas library**: setiap AAR baru harus kompatibel dengan `compileSdk 36` (contoh: `filament-android` / `gltfio-android` dipin di `1.70.1`, jangan dinaikkan ke `1.81.1+` yang mewajibkan API 37).
   - **APK output**: setiap selesai build, sinkronkan APK terbaru ke root repo: `cp app/build/outputs/apk/debug/app-debug.apk app-debug.apk`.

2. **Prinsip Auto-Adaptive Tanpa Mode Lite/Pro Manual**:
   - Jangan pernah menambah toggle manual "Lite Mode / Pro Mode".
   - Semua modul baru yang berat (AI segmentasi, tracking, render tambahan, cache frame) **wajib membaca** `AutoAdaptiveGovernor` (`app/src/main/java/io/github/artcraftandroid/capcraft/core/AutoAdaptiveGovernor.kt`) untuk menentukan anggaran RAM (`DeviceTier.CONSTRAINED` / `BALANCED` / `HIGH`), resolusi proses preview, dan strategi `shouldPreRenderHeavyLayers()`.
   - Semua cache bitmap/native baru **wajib dihubungkan** ke `trimMemory(level)` di `Models.kt` agar HP 32-bit/RAM kecil (seperti Redmi A3) aman dari OOM.
   - **Export (`ExportEngine.kt`) selalu menggunakan media resolusi penuh**, terpisah dari penurunan resolusi preview adaptif.

3. **Fondasi Aktif yang Sudah Berjalan (Jangan Ditimpa / Sudah Selesai)**:
   - *Tahap 1–4 sudah selesai penuh*: `AutoAdaptiveGovernor`, `StreamingAudioSource` + `AudioDsp` (EQ/Compressor/Ducking/Reverb/Time-Stretch/Beat Detector), kompositor `GpuSceneRenderer` (OpenGL ES 3.0 multi-pass, `GL_TEXTURE_3D` LUT `.cube`, 14 blend mode, keyframe Cubic Bezier & animasi 2.5D), serta pipeline Vektor & 3D (`VectorAnimationEngine` AndroidSVG + Lottie `6.7.1`, `Filament3DEngine` `1.70.1` + `GlbBuilder`, `ThreeJsBridgeEngine` + `assets/threejs/three_bridge.html`, lengkap di Timeline, Preview GPU, dan Export).

---

## 2. Sisa Roadmap yang Belum Dikerjakan

### A. Tahap 5 — AI Computer Vision, Tracking & Audio Speech Nyata
*(Saat ini beberapa fungsi di `MediaTools.kt` masih berupa heuristik ringan / penanda JSON. Ganti isinya dengan pemrosesan nyata tanpa mengubah kontrak UI panel yang sudah ada.)*

- [ ] **Remove Background / Cutout Nyata (`cutout.autoRemoved` & `cutout.applied`)**
  - Jalankan segmentasi manusia/objek nyata (via **Google ML Kit Selfie Segmentation** di Gradle **atau** ONNX Runtime dari crate Rust `concat-vision`) untuk menghasilkan mask alpha per frame/cache PNG.
  - Komposisikan mask hasil segmentasi di `GpuSceneRenderer.kt` dan `FrameCompositor.kt` berdasarkan flag `clip.optJSONObject("cutout")`.
- [ ] **Body Effects (`capcraftBody`) & Retouch / Face Landmark**
  - Hubungkan deteksi pose/wajah nyata (ML Kit Pose/Face Detection atau ONNX) agar efek tubuh (`BodyEffects.kt`) mengikuti kontur subjek.
- [ ] **Object Tracking & Camera Tracking Nyata**
  - Upgrade `MediaTools.track(...)` dan `MediaTools.cameraTrack(...)` menggunakan pelacakan frame-ke-frame nyata (optical flow / template block-matching / KLT) lalu hasilkan keyframe `offsetX`, `offsetY`, `scale`, `rotation` pada array `keys` di clip JSON.
- [ ] **Video Stabilization & Motion Blur / Optical Flow Nyata**
  - Upgrade `MediaTools.stabilize(...)` (`capcraftStabilized`) dan `MediaTools.motionBlur(...)` dengan estimasi pergerakan kamera antar frame + warp transformasi per-frame saat preview & export.
- [ ] **Auto Captions, Auto Lyrics & Transcript Offline Nyata**
  - Upgrade `MediaTools.autoCaptions(...)`, `autoLyrics(...)`, dan `transcript(...)` dari deteksi VAD energi saat ini menjadi Speech-to-Text nyata (via **Sherpa-ONNX / Whisper.cpp** dari `concat-speech` atau pengenal suara offline).
- [ ] **Voice Isolation (Noise Suppression) & Neural TTS Nyata**
  - Upgrade `MediaTools.isolateVoice(...)` (`capcraftIsolated`) dengan model DSP/RNNoise/ONNX peredam bising, dan `textToSpeech(...)` / `speakText(...)` dengan model neural (misalnya Kokoro / VITS via `sherpa-onnx`) bila tersedia.

### B. Mesin Teks Pro, Shader Modern, Rive & Transcoding Fallback
- [ ] **Tipografi Teks Pro (`3.G`)**:
  - Animasi teks per-kata / per-karakter (efek karaoke tersinkron ke subtitle) dan render teks mengikuti kurva/path SVG (`SessionTextTools.kt`, `FrameCompositor.kt`, UI di `TextPanels.kt`).
- [ ] **AGSL `RuntimeShader` (Opsional Android 13+ / API 33+)**:
  - Efek/transisi shader berbasis `android.graphics.RuntimeShader` yang aktif otomatis hanya ketika `Build.VERSION.SDK_INT >= 33`, dengan fallback OpenGL ES yang sudah ada untuk Android 10–12.
- [ ] **Rive (`rive-android`)**:
  - Tambahkan renderer `.riv` interaktif di `VectorAnimationEngine.kt` dan tab baru di `Vector3DPanel.kt`.
- [ ] **Media3 Transformer / FFmpeg Fallback**:
  - Tambahkan jalur fallback dekoder/muxer (AndroidX Media3 Transformer atau `concat-media` FFmpeg) untuk format video non-standar (MKV, WebM alpha, VFR ekstrem) yang gagal di `MediaExtractor`/`MediaCodec` standar.

### C. Integrasi Opsional Native Rust (`MESIN RUST`)
- [ ] **Lengkapi Workspace & Bridge Rust (`src/` -> `libconcat_android.so`)**:
  - Lihat Bagian 4 untuk daftar file yang kurang di `src/` saat ini.
- [ ] **Opsi Native Performa Tinggi**:
  - `resvg` / `ThorVG` (pengganti atau akselerator opsional untuk render SVG kompleks di CPU/Rust).
  - `Google Oboe` (playback audio C++ ultra-low-latency & monitoring rekaman suara).
  - `wgpu-3D / Rend3` (jika seluruh kompositor dipindahkan ke pipeline Rust `concat-render` penuh).

---

## 3. Peta Penempatan File & Kode (Harus Masuk Di Mana)

AI lain **wajib menempatkan setiap perubahan ke lokasi yang tepat** sesuai tabel di bawah ini:

| Komponen / Yang Ingin Ditambahkan | Path Tujuan yang Benar | Tugas / Kontrak Integrasi |
| :--- | :--- | :--- |
| **Library `.so` Hasil Compile (Rust / C++ / ONNX / FFmpeg)** | `app/src/main/jniLibs/arm64-v8a/` dan `app/src/main/jniLibs/armeabi-v7a/` | Taruh `libconcat_android.so` dan runtime dinamisnya (`libc++_shared.so`, `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, dll). **Wajib sertakan `armeabi-v7a`** jika ingin tetap jalan di HP 32-bit (seperti Redmi A3). |
| **Dependency Gradle / AAR Baru** | `gradle/libs.versions.toml` lalu `app/build.gradle.kts` | Deklarasikan versi & artifact di `[versions]` / `[libraries]`, panggil dengan `implementation(libs....)`. |
| **Aturan Keep ProGuard** | `app/proguard-rules.pro` | Tambahkan `-keep` untuk class JNI, `@JavascriptInterface`, model C/FFI, atau library reflection baru. |
| **Permission Hardware / AI** | `app/src/main/AndroidManifest.xml` | Deklarasikan `<uses-permission>` minimal yang dibutuhkan saja; permission berbahaya (`CAMERA`, `RECORD_AUDIO`) harus memakai `rememberLauncherForActivityResult` di Compose. |
| **Wrapper JNI Rust (Baru)** | `app/src/main/java/io/github/artcraftandroid/capcraft/core/NativeRustBridge.kt` *(buat baru)* | Load `.so` di blok `init` dengan `try { System.loadLibrary(...) } catch (_: UnsatisfiedLinkError)` agar aplikasi **tidak crash** jika ABI tertentu belum tersedia dan otomatis fallback ke implementasi Kotlin. |
| **AI Vision, Tracking, Cutout, Stabilize, STT/TTS** | `app/src/main/java/io/github/artcraftandroid/capcraft/core/MediaTools.kt` | **Ini titik masuk resmi** yang sudah dipanggil UI (`RemoveBgPanel.kt`, `StabilizePanel.kt`, `Tracking.kt`, `AutoCaptions.kt`, `SpeechPanel.kt`, `IsolateVoice.kt`, `MotionBlur.kt`, `BodyEffects.kt`). Ganti logika simulasi/heuristik di dalamnya dengan engine ML Kit / JNI Rust. |
| **Kompositor Preview OpenGL ES** | `app/src/main/java/io/github/artcraftandroid/capcraft/core/GpuSceneRenderer.kt` & `GpuShaders.kt` | Tempat upload tekstur dinamis, shader mask cutout, AGSL/GLSL pass baru. Cek slot `dynamicLayerTextures` dan `consumePendingGlTrim()` untuk kebersihan tekstur GL. |
| **Kompositor CPU & Export Video/GIF** | `app/src/main/java/io/github/artcraftandroid/capcraft/core/FrameCompositor.kt` & `ExportEngine.kt` | Pastikan setiap efek/mask/animasi baru di GPU juga dirender identik di `FrameCompositor.renderBitmap(...)` dan kotak hitungnya masuk di `clipBoxes(...)` agar drag/pinch di preview tetap aktif. |
| **Audio Engine & DSP** | `app/src/main/java/io/github/artcraftandroid/capcraft/core/StreamingAudioSource.kt` & `AudioDsp.kt` | Tambah filter audio/noise isolation/Oboe hook di jalur PCM streaming tanpa menahan seluruh file audio di RAM. |
| **Vektor (SVG/Lottie/Rive) & 3D** | `VectorAnimationEngine.kt`, `Filament3DEngine.kt`, `GlbBuilder.kt`, `ThreeJsBridgeEngine.kt` | Renderer offscreen + `LruCache` adaptif. Daftarkan fungsi trim ke `trimMemory(level)` di `Models.kt`. |
| **Asset JS/Shader Offline** | `app/src/main/assets/threejs/` (atau subfolder assets baru) | Simpan script HTML/JS/model ringan offline di `app/src/main/assets/` agar app 100% bisa dipakai tanpa internet. |
| **Model Timeline & Perintah Edit** | `Models.kt`, `TimelineEngine.kt`, `MobileSession.kt`, `SessionTextTools.kt` | Tambah `kind` clip baru di `TimelineEngine.kindOf()` & `opLabel()`, dan mutasi undo-able di `MobileSession.mutate(...)`. |
| **State Editor & Import File** | `app/src/main/java/io/github/artcraftandroid/capcraft/ui/editor/EditorViewModel.kt` | Tambah sealed `Panel` baru dan coroutine `Threads.commands` + `Media.importUri(...)`. |
| **Bottom Dock & Pemilih Dokumen** | `app/src/main/java/io/github/artcraftandroid/capcraft/ui/editor/Dock.kt` | Tambah tool di `rootTools`, `groupTools`, atau `clipTools` (gunakan ikon terverifikasi di `LucideIcons.kt` / `MaterialIcons.kt`). |
| **Render Track Timeline** | `app/src/main/java/io/github/artcraftandroid/capcraft/ui/editor/Timeline.kt` | Tambah warna/chip/thumbnail pada `drawClip(...)` untuk jenis clip baru agar tidak jatuh ke cabang default Effect/Filter. |
| **Panel Kontrol & Inspector UI** | `app/src/main/java/io/github/artcraftandroid/capcraft/ui/editor/panels/PanelHost.kt` & `ui/editor/panels/*.kt` | Buat composable panel baru memakai `PanelFrame`, `Tabs`, `ChoiceGrid`, `ValueSlider`, serta daftarkan di `when (p)` pada `PanelHost.kt`. |
| **Label UI** | `app/src/main/res/values/strings.xml` | Taruh teks UI/label baru sebagai string resource deskriptif. |

---

## 4. Panduan Compile Folder Rust (`src/crates/`) Menjadi `.so` Android

Folder `src/` berisi kode sumber crate Rust asli (`concat-project`, `concat-render`, `concat-effects`, `concat-media`, `concat-export`, `concat-text`, `concat-vision`, `concat-speech`, `concat-host`) beserta 3 skrip build di `src/scripts/`:
- `src/scripts/ffmpeg-mobile.sh` — meng-compile static archive LGPL FFmpeg (`lib/*.a`) dengan akselerasi `MediaCodec` + flag alignment `16 KB page size` (`-Wl,-z,max-page-size=16384`).
- `src/scripts/sherpa-mobile.sh` — mengunduh `libsherpa-onnx-c-api.so`, `libonnxruntime.so`, dan `libc++_shared.so` untuk ABI target.
- `src/scripts/mobile-env.sh` — mengekspor `FFMPEG_DIR`, `SHERPA_ONNX_LIB_DIR`, `ANDROID_NDK_HOME`, `ANDROID_JAR`, dan `RUSTFLAGS` (wajib 16 KB page alignment untuk Android 15+).

### ⚠️ Catatan Penting Kondisi Folder `src/` Saat Ini
Sebelum menjalankan `cargo ndk` di PC atau GitHub Actions, AI/developer **harus memeriksa dan melengkapi 4 hal yang saat ini tidak ada di folder `src/`**:
1. **`src/Cargo.toml` (Workspace Root)** dan **`src/Cargo.lock`**: crate-crate di `src/crates/*/Cargo.toml` menggunakan `.workspace = true`, sehingga root `Cargo.toml` harus dibuat/dipulihkan untuk mendaftarkan `[workspace] members = ["crates/*"]` dan `[workspace.dependencies]`.
2. **`src/crates/concat-core`**: semua crate mereferensikan `concat-core.workspace = true`, jadi source `concat-core` harus disertakan dari repo induk atau disesuaikan dependensinya.
3. **Crate FFI/JNI Android (`concat-android`)**: `src/scripts/mobile-env.sh` menargetkan `cargo ndk ... build -p concat-android` (`crate-type = ["cdylib"]`), sehingga perlu ada crate wrapper C-ABI/JNI yang mengekspor simbol `Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_*` dari `concat-vision`, `concat-speech`, `concat-media`, dan `concat-text`.
4. **Dukungan ABI 32-bit (Opsional Redmi A3)**: `ffmpeg-mobile.sh`, `sherpa-mobile.sh`, dan `mobile-env.sh` saat ini baru punya case `aarch64-linux-android` (`arm64-v8a`) dan `x86_64-linux-android`. Tambahkan case `armv7a-linux-androideabi` (`armeabi-v7a`, `--arch=arm --cpu=armv7-a`) jika `.so` akan dijalankan pada proses 32-bit.

### Urutan Compile di Mesin Linux/macOS atau GitHub Actions CI
*(Tidak bisa dijalankan di server builder Android AI Studio karena `cargo`, `rustc`, dan `Android NDK` tidak terpasang di container ini.)*

```bash
# 0. Toolchain wajib (sesuai src/rust-toolchain.toml: Rust 1.93.1)
rustup target add aarch64-linux-android armv7-linux-androideabi
cargo install cargo-ndk
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/<versi-ndk>

# 1. Masuk ke folder Rust
cd src

# 2. Build FFmpeg mobile & fetch Sherpa-ONNX (untuk arm64-v8a)
./scripts/ffmpeg-mobile.sh aarch64-linux-android
./scripts/sherpa-mobile.sh aarch64-linux-android

# 3. Export environment & compile shared library Rust
eval "$(./scripts/mobile-env.sh aarch64-linux-android)"
cargo ndk -t arm64-v8a --platform 29 build --release -p concat-android

# 4. Salin semua .so ke modul Android
mkdir -p ../app/src/main/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/libconcat_android.so ../app/src/main/jniLibs/arm64-v8a/
cp vendor/sherpa-onnx/jniLibs/arm64-v8a/*.so ../app/src/main/jniLibs/arm64-v8a/
```

### Checklist Verifikasi Setelah Menambah Fitur / `.so`
1. Jalankan kompilasi Gradle Android (`./gradlew :app:assembleDebug` atau tool `compile_applet`) dan pastikan `mergeDebugJniLibFolders` tidak menabrak duplikat `.so` (`libc++_shared.so` hanya boleh satu versi per ABI).
2. Pastikan APK debug ter-update di root proyek (`app-debug.apk`).
3. Uji alur fitur pada `CONSTRAINED` tier (`AutoAdaptiveGovernor`) agar tetap stabil tanpa OOM.
