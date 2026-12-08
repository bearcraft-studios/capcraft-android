<h1 align="center">CapCraft for Android</h1>

<p align="center">
  <b>CapCraft for Android is an open-source mobile video and photo editor built with Kotlin and Jetpack Compose.</b><br>
  Credits to the original maintainers, <a href="https://github.com/jub0t">jub0t</a> and the Concat contributors.
</p>

<p align="center">
  <img alt="Kotlin engine" src="https://img.shields.io/badge/engine-Kotlin%20%C2%B7%20MediaCodec-lightblue?style=flat">
  <img alt="Kotlin and Jetpack Compose" src="https://img.shields.io/badge/UI-Kotlin%20%C2%B7%20Jetpack%20Compose-blue?style=flat">
  <img alt="Minimum: Android 10 (API 29)" src="https://img.shields.io/badge/min-Android%2010%20%28API%2029%29-blue?style=flat">
  <img alt="Target: Android 16 (API 36)" src="https://img.shields.io/badge/target-Android%2016%20%28API%2036%29-blue?style=flat">
  <img alt="License: AGPL-3.0-or-later" src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue?style=flat">
</p>

## Features

* **Projects & Storage:** Create projects from device videos and photos via the system Photo Picker; autosave, rename, duplicate, trash, and restore.
* **Timeline Editor:** Multi-track editing with trim, move, split, delete, duplicate, replace, multi-select, undo/redo, and pinch-to-zoom.
* **Clip Controls:** Speed and speed curves, freeze frame, reverse, volume and fades, crop, mask, chroma key, and keyframes.
* **Layers, Filters & Effects:** Overlays with blend modes, opacity, transforms, animations, 80+ filters/LUTs, color adjustments (HSL, curves, color wheels), video/body effects, and transitions.
* **Text, Stickers & Captions:** Text templates, fonts, styles, bubbles, animations, text-to-speech, stickers/shapes/drawing, manual & spoken captions, and SRT/VTT import.
* **Audio & Export:** Sound effects, voiceover, extract audio, voice effects, beat detection, and export up to 4K 24–60 fps MP4, GIF, or photo.

## Building Instructions

CapCraft is a pure Kotlin and Jetpack Compose Android application backed by Android `MediaExtractor`, `MediaCodec`, `MediaMuxer`, `AudioTrack`, `TextToSpeech`, and `Canvas` rendering.

* Open the project root in Android Studio or build with Gradle (`./gradlew :app:assembleDebug` / `./gradlew :app:assembleRelease`) targeting Android SDK 36 and JDK 17+.

## License

[AGPL-3.0-or-later](LICENSE). CapCraft for Android is not affiliated with, endorsed by, or connected to ByteDance or CapCut.
