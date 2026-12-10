use concat_media::FrameSource;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jfloat, jint, jstring};
use jni::JNIEnv;
use serde::Deserialize;
use std::path::Path;
use std::sync::OnceLock;

#[cfg(target_os = "android")]
mod speech;

fn throw_error(env: &mut JNIEnv<'_>, message: &str) {
    let _ = env.throw_new("java/lang/IllegalArgumentException", message);
}

fn to_java_string(env: &mut JNIEnv<'_>, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(string) => string.into_raw(),
        Err(error) => {
            eprintln!("CapCraft Rust JNI string conversion failed: {error}");
            std::ptr::null_mut()
        }
    }
}

fn read_bytes(env: &mut JNIEnv<'_>, array: &JByteArray<'_>) -> Result<Vec<u8>, String> {
    let length = env
        .get_array_length(array)
        .map_err(|error| format!("invalid byte array: {error}"))? as usize;
    let mut signed = vec![0i8; length];
    env.get_byte_array_region(array, 0, &mut signed)
        .map_err(|error| format!("cannot read byte array: {error}"))?;
    Ok(signed.into_iter().map(|byte| byte as u8).collect())
}

fn to_java_bytes(env: &mut JNIEnv<'_>, data: &[u8]) -> jbyteArray {
    let Ok(length) = i32::try_from(data.len()) else {
        throw_error(env, "native result is too large for a Java byte array");
        return std::ptr::null_mut();
    };
    let result = match env.new_byte_array(length) {
        Ok(result) => result,
        Err(error) => {
            throw_error(env, &format!("cannot allocate result array: {error}"));
            return std::ptr::null_mut();
        }
    };
    let signed: Vec<i8> = data.iter().map(|byte| *byte as i8).collect();
    if let Err(error) = env.set_byte_array_region(&result, 0, &signed) {
        throw_error(env, &format!("cannot write result array: {error}"));
        return std::ptr::null_mut();
    }
    result.into_raw()
}

fn read_frame(
    env: &mut JNIEnv<'_>,
    rgba: &JByteArray<'_>,
    width: jint,
    height: jint,
) -> Result<concat_core::frame::Frame, String> {
    if width <= 0 || height <= 0 {
        return Err("width and height must be positive".into());
    }
    let (width, height) = (width as u32, height as u32);
    if width > concat_core::frame::MAX_SIDE || height > concat_core::frame::MAX_SIDE {
        return Err(format!(
            "frame dimensions must not exceed {} pixels",
            concat_core::frame::MAX_SIDE
        ));
    }
    let pixels = read_bytes(env, rgba)?;
    concat_core::frame::Frame::from_rgba(width, height, pixels)
        .ok_or_else(|| "RGBA array length must equal width * height * 4".into())
}

fn frame_with_dimensions(frame: &concat_core::frame::Frame) -> Vec<u8> {
    let mut output = Vec::with_capacity(8 + frame.pixels().len());
    output.extend_from_slice(&frame.width().to_le_bytes());
    output.extend_from_slice(&frame.height().to_le_bytes());
    output.extend_from_slice(frame.pixels());
    output
}

/// JNI method for `NativeRustBridge.nativeVersion()`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeVersion(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    to_java_string(&mut env, concat_core::EngineInfo::current().version)
}

/// JNI method for `NativeRustBridge.nativeCapabilitiesJson()`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeCapabilitiesJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    match serde_json::to_string(&concat_core::EngineInfo::current()) {
        Ok(json) => to_java_string(&mut env, &json),
        Err(error) => {
            throw_error(
                &mut env,
                &format!("capability serialization failed: {error}"),
            );
            std::ptr::null_mut()
        }
    }
}

/// Runs the bundled selfie-segmentation ONNX model on RGBA pixels and returns
/// an 8-bit grayscale PNG mask (0=background, 255=foreground).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeCutoutMask(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    rgba: JByteArray<'_>,
    width: jint,
    height: jint,
) -> jbyteArray {
    let result = (|| {
        let frame = read_frame(&mut env, &rgba, width, height)?;
        static SEGMENTER: OnceLock<Result<concat_vision::Segmenter, String>> = OnceLock::new();
        let segmenter = SEGMENTER
            .get_or_init(concat_vision::Segmenter::selfie)
            .as_ref()
            .map_err(Clone::clone)?;
        segmenter.mask(&frame).map(|mask| mask.to_png())
    })();
    match result {
        Ok(png) => to_java_bytes(&mut env, &png),
        Err(error) => {
            throw_error(&mut env, &format!("cutout inference failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
enum ToolName {
    SmartBrush,
    Brush,
    SmartEraser,
    Eraser,
}

impl From<ToolName> for concat_project::model::BrushTool {
    fn from(tool: ToolName) -> Self {
        match tool {
            ToolName::SmartBrush => Self::SmartBrush,
            ToolName::Brush => Self::Brush,
            ToolName::SmartEraser => Self::SmartEraser,
            ToolName::Eraser => Self::Eraser,
        }
    }
}

#[derive(Deserialize)]
struct BrushStroke {
    tool: ToolName,
    size: f64,
    points: Vec<[f64; 2]>,
}

/// Applies project-format brush strokes to a grayscale mask PNG. Smart
/// brushes use the mask-confidence fallback; no region model is exposed here.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeApplyBrush(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    mask_png: JByteArray<'_>,
    strokes_json: JString<'_>,
    aspect: jfloat,
) -> jbyteArray {
    let result = (|| {
        let encoded = read_bytes(&mut env, &mask_png)?;
        let mask = concat_vision::Mask::from_png(&encoded)
            .ok_or_else(|| "mask must be a readable grayscale PNG".to_owned())?;
        let json: String = env
            .get_string(&strokes_json)
            .map_err(|error| format!("cannot read stroke JSON: {error}"))?
            .into();
        let input: Vec<BrushStroke> = serde_json::from_str(&json)
            .map_err(|error| format!("invalid strokes JSON: {error}"))?;
        let strokes: Vec<concat_project::model::Stroke> = input
            .into_iter()
            .map(|stroke| concat_project::model::Stroke {
                tool: stroke.tool.into(),
                size: stroke.size,
                points: stroke.points,
                at: None,
            })
            .filter_map(concat_project::model::Stroke::tidy)
            .collect();
        let painted = concat_vision::strokes::paint(&mask, &strokes, aspect, &|_| None);
        Ok::<_, String>(painted.to_png())
    })();
    match result {
        Ok(png) => to_java_bytes(&mut env, &png),
        Err(error) => {
            throw_error(&mut env, &format!("brush correction failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

/// Measures camera/background motion between two RGBA frames. Transform
/// translations use normalized frame-height units from concat-vision.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeTrackCameraMotion(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    first_rgba: JByteArray<'_>,
    second_rgba: JByteArray<'_>,
    width: jint,
    height: jint,
) -> jstring {
    let result = (|| {
        let first = read_frame(&mut env, &first_rgba, width, height)?;
        let second = read_frame(&mut env, &second_rgba, width, height)?;
        let mut tracker = concat_vision::stabilize::track::Tracker::new();
        let _ = tracker.push(concat_vision::stabilize::track::Gray::of_frame(&first));
        let measured = tracker.push(concat_vision::stabilize::track::Gray::of_frame(&second));
        let value = match measured {
            concat_vision::stabilize::track::Measured::Moved(transform) => serde_json::json!({
                "status": "moved",
                "transform": {
                    "a": transform.a,
                    "b": transform.b,
                    "tx": transform.tx,
                    "ty": transform.ty,
                    "scale": transform.scale(),
                    "rotationRadians": transform.angle()
                }
            }),
            concat_vision::stabilize::track::Measured::Flat => {
                serde_json::json!({"status": "flat"})
            }
            concat_vision::stabilize::track::Measured::First => {
                serde_json::json!({"status": "first"})
            }
        };
        serde_json::to_string(&value)
            .map_err(|error| format!("motion serialization failed: {error}"))
    })();
    match result {
        Ok(json) => to_java_string(&mut env, &json),
        Err(error) => {
            throw_error(&mut env, &format!("camera motion analysis failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

/// Measures frame-to-frame optical flow for motion blur and smooth slow-motion.
/// The result uses the same normalized transform contract as camera tracking,
/// but has a dedicated capability and JNI symbol for effect pipelines.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeEstimateOpticalFlow(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    first_rgba: JByteArray<'_>,
    second_rgba: JByteArray<'_>,
    width: jint,
    height: jint,
) -> jstring {
    let result = (|| {
        let first = read_frame(&mut env, &first_rgba, width, height)?;
        let second = read_frame(&mut env, &second_rgba, width, height)?;
        let mut tracker = concat_vision::stabilize::track::Tracker::new();
        let _ = tracker.push(concat_vision::stabilize::track::Gray::of_frame(&first));
        let measured = tracker.push(concat_vision::stabilize::track::Gray::of_frame(&second));
        let value = match measured {
            concat_vision::stabilize::track::Measured::Moved(transform) => serde_json::json!({
                "status": "moved",
                "transform": {
                    "a": transform.a,
                    "b": transform.b,
                    "tx": transform.tx,
                    "ty": transform.ty,
                    "scale": transform.scale(),
                    "rotationRadians": transform.angle()
                }
            }),
            concat_vision::stabilize::track::Measured::Flat => {
                serde_json::json!({"status": "flat"})
            }
            concat_vision::stabilize::track::Measured::First => {
                serde_json::json!({"status": "first"})
            }
        };
        serde_json::to_string(&value)
            .map_err(|error| format!("optical-flow serialization failed: {error}"))
    })();
    match result {
        Ok(json) => to_java_string(&mut env, &json),
        Err(error) => {
            throw_error(&mut env, &format!("optical-flow analysis failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

/// Restores and optionally enlarges one RGBA frame with the supplied ONNX model.
/// The result is [width LE, height LE, packed RGBA8], matching the Kotlin decoder.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeEnhanceFrame(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    rgba: JByteArray<'_>,
    width: jint,
    height: jint,
    model_path: JString<'_>,
    factor: jint,
    strength: jfloat,
) -> jbyteArray {
    let result = (|| {
        if !matches!(factor, 1 | 2 | 4) {
            return Err("enhance factor must be 1, 2, or 4".to_owned());
        }
        if !strength.is_finite() || !(0.0..=1.0).contains(&strength) {
            return Err("enhance strength must be finite and between 0 and 1".to_owned());
        }
        let model_path: String = env
            .get_string(&model_path)
            .map_err(|error| format!("cannot read enhance model path: {error}"))?
            .into();
        if model_path.trim().is_empty() {
            return Err("enhance model path must not be empty".to_owned());
        }
        let frame = read_frame(&mut env, &rgba, width, height)?;
        let enhancer = concat_vision::Enhancer::load(Path::new(&model_path))
            .map_err(|error| format!("enhance model load failed: {error}"))?;
        let enhanced = enhancer
            .enhance(&frame, factor as u32)
            .map_err(|error| format!("enhance inference failed: {error}"))?;
        let mixed = concat_vision::enhance::mix(enhanced, &frame, strength);
        Ok::<_, String>(frame_with_dimensions(&mixed))
    })();
    match result {
        Ok(bytes) => to_java_bytes(&mut env, &bytes),
        Err(error) => {
            throw_error(&mut env, &error);
            std::ptr::null_mut()
        }
    }
}

/// Probes a media file with FFmpeg and returns container stream metadata.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeProbeMedia(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
) -> jstring {
    let result = (|| {
        let path: String = env
            .get_string(&path)
            .map_err(|error| format!("cannot read media path: {error}"))?
            .into();
        let info = concat_media::probe(&path).map_err(|error| error.to_string())?;
        let video = info.video.as_ref().map(|stream| {
            serde_json::json!({
                "index": stream.index,
                "codec": stream.codec,
                "width": stream.width,
                "height": stream.height,
                "frameRate": format!("{}", stream.frame_rate),
                "cadence": format!("{}", stream.cadence)
            })
        });
        let audio: Vec<_> = info
            .audio_streams
            .iter()
            .map(|stream| {
                serde_json::json!({
                    "index": stream.index,
                    "codec": stream.codec,
                    "sampleRate": stream.sample_rate,
                    "channels": stream.channels,
                    "title": stream.title,
                    "language": stream.language
                })
            })
            .collect();
        serde_json::to_string(&serde_json::json!({
            "path": info.path,
            "duration": info.duration.map(|duration| duration.to_string()),
            "video": video,
            "audio": audio
        }))
        .map_err(|error| format!("media metadata serialization failed: {error}"))
    })();
    match result {
        Ok(json) => to_java_string(&mut env, &json),
        Err(error) => {
            throw_error(&mut env, &format!("FFmpeg probe failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

/// Software-decodes one frame at or after the requested source time to packed RGBA8.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeDecodeMediaFrame(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
    seconds: jfloat,
) -> jbyteArray {
    let result = (|| {
        if !seconds.is_finite() || seconds < 0.0 {
            return Err("frame time must be a finite non-negative number of seconds".to_owned());
        }
        let path: String = env
            .get_string(&path)
            .map_err(|error| format!("cannot read media path: {error}"))?
            .into();
        let micros = (f64::from(seconds) * 1_000_000.0).round() as i64;
        let start = concat_core::Rational::new(micros, 1_000_000);
        let options = concat_media::DecodeOptions::default()
            .starting_at(start)
            .limited_to(1)
            .in_software();
        let mut decoder =
            concat_media::Decoder::open(&path, &options).map_err(|error| error.to_string())?;
        let frame = decoder
            .next_frame()
            .map_err(|error| error.to_string())?
            .ok_or_else(|| "no decodable video frame at or after the requested time".to_owned())?;
        if frame.depth() != concat_core::frame::Depth::Eight {
            return Err("decoder returned an unsupported non-8-bit frame".to_owned());
        }
        Ok::<_, String>(frame.into_pixels())
    })();
    match result {
        Ok(rgba) => to_java_bytes(&mut env, &rgba),
        Err(error) => {
            throw_error(&mut env, &format!("FFmpeg software decode failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::ToolName;

    #[test]
    fn brush_tool_names_follow_project_json_contract() {
        assert!(serde_json::from_str::<ToolName>("\"smartBrush\"").is_ok());
        assert!(serde_json::from_str::<ToolName>("\"eraser\"").is_ok());
        assert!(serde_json::from_str::<ToolName>("\"unknown\"").is_err());
    }

    #[test]
    fn only_compiled_capabilities_are_reported() {
        let json = serde_json::to_string(&concat_core::EngineInfo::current()).unwrap();
        assert!(json.contains("vision.cutout.selfie"));
        assert!(json.contains("vision.optical-flow.motion"));
        assert!(json.contains("vision.enhance.real-esrgan"));
        assert!(json.contains("speech.whisper.offline-captions"));
        assert!(json.contains("speech.kokoro.tts-wav"));
        assert!(json.contains("speech.gtcrn.voice-denoise-wav"));
        assert!(json.contains("media.ffmpeg.probe"));
        assert!(json.contains("media.ffmpeg.software-decode-frame"));
        assert!(!json.contains("media.transcode"));
    }
}
