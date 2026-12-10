// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah and Concat contributors

//! Core vocabulary of the Concat engine.
//!
//! This crate holds the types that every other crate needs to agree on, and
//! nothing else. It has no dependencies and does no IO.
//!
//! - [`time`] - exact rational timestamps. Every time value in Concat is a
//!   [`time::Rational`] number of seconds. Never `f64`.
//! - [`arena`] - generational arenas and `Copy` handles, the way Concat models
//!   graphs.
//! - [`frame`] - a decoded RGBA8 image buffer.
//! - [`timeline`] - projects, tracks and clips.
//!
//! If you are about to add a dependency to this crate, the thing you are adding
//! probably belongs in `concat-media` or `concat-render` instead.

pub mod animate;
pub mod arena;
pub mod frame;
pub mod mask;
pub mod retime;
pub mod shader;
pub mod time;
pub mod timeline;

pub use frame::Frame;
pub use retime::SpeedCurve;
pub use shader::{Lut, RevealMap, ShaderPass, Stage, TransitionPass};
pub use time::{FrameRate, Rational, TimeRange};
pub use timeline::{Blend, Clip, ClipId, Project, Timeline, Track, TrackId, TrackKind};

/// Metadata and capability contract shared by the native bridge and engine crates.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct EngineInfo {
    pub name: &'static str,
    pub version: &'static str,
    pub bridge_ready: bool,
    pub capabilities: Vec<&'static str>,
}

impl EngineInfo {
    /// Reports the functionality compiled into this Android bridge.
    pub fn current() -> Self {
        Self {
            name: "CapCraft Rust",
            version: env!("CARGO_PKG_VERSION"),
            bridge_ready: true,
            capabilities: vec![
                "bridge.metadata",
                "vision.cutout.selfie",
                "vision.brush.mask",
                "vision.camera.motion",
                "vision.optical-flow.motion",
                "vision.enhance.real-esrgan",
                "media.ffmpeg.probe",
                "media.ffmpeg.software-decode-frame",
                "speech.whisper.offline-captions",
                "speech.kokoro.tts-wav",
                "speech.gtcrn.voice-denoise-wav",
            ],
        }
    }
}
