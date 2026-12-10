use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jstring};
use sherpa_onnx::{
    GenerationConfig, OfflineSpeechDenoiser, OfflineSpeechDenoiserConfig,
    OfflineSpeechDenoiserGtcrnModelConfig, OfflineSpeechDenoiserModelConfig, OfflineTts,
    OfflineTtsConfig, OfflineTtsKokoroModelConfig, OfflineTtsModelConfig,
};
use std::path::{Path, PathBuf};
use whisper_rs::{FullParams, SamplingStrategy, WhisperContext, WhisperContextParameters};

fn fail(env: &mut JNIEnv<'_>, message: &str) {
    let _ = env.throw_new("java/lang/IllegalArgumentException", message);
}

fn jstring_value(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String, String> {
    env.get_string(value)
        .map(Into::into)
        .map_err(|error| format!("cannot read Java string: {error}"))
}

fn result_string(env: &mut JNIEnv<'_>, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(value) => value.into_raw(),
        Err(error) => {
            fail(env, &format!("cannot create Java string: {error}"));
            std::ptr::null_mut()
        }
    }
}

fn read_array(env: &mut JNIEnv<'_>, array: &JByteArray<'_>) -> Result<Vec<u8>, String> {
    let len = env
        .get_array_length(array)
        .map_err(|error| format!("invalid audio byte array: {error}"))? as usize;
    let mut input = vec![0i8; len];
    env.get_byte_array_region(array, 0, &mut input)
        .map_err(|error| format!("cannot read audio byte array: {error}"))?;
    Ok(input.into_iter().map(|byte| byte as u8).collect())
}

fn path_string(value: String, label: &str) -> Result<String, String> {
    if value.is_empty() || value.contains('\0') {
        Err(format!("{label} path is empty or invalid"))
    } else {
        Ok(value)
    }
}

fn tts_config(model_dir: &Path) -> Result<OfflineTtsConfig, String> {
    let mut models: Vec<PathBuf> = std::fs::read_dir(model_dir)
        .map_err(|error| format!("cannot open Kokoro model folder: {error}"))?
        .filter_map(Result::ok)
        .map(|entry| entry.path())
        .filter(|path| {
            path.extension()
                .is_some_and(|extension| extension == "onnx")
        })
        .collect();
    models.sort();
    let model = models
        .first()
        .ok_or_else(|| "Kokoro model folder has no ONNX model".to_owned())?;
    let voices_file = model_dir.join("voices.bin");
    let tokens_file = model_dir.join("tokens.txt");
    let required = [model, &voices_file, &tokens_file];
    if let Some(missing) = required.iter().find(|path| !path.is_file()) {
        return Err(format!(
            "Kokoro model file is missing: {}",
            missing.display()
        ));
    }
    let optional_file = |name: &str| {
        let path = model_dir.join(name);
        path.is_file().then(|| path.to_string_lossy().into_owned())
    };
    let optional_dir = |name: &str| {
        let path = model_dir.join(name);
        path.is_dir().then(|| path.to_string_lossy().into_owned())
    };
    let lexicons: Vec<String> = ["lexicon-us-en.txt", "lexicon-zh.txt"]
        .iter()
        .filter_map(|name| optional_file(name))
        .collect();
    Ok(OfflineTtsConfig {
        model: OfflineTtsModelConfig {
            kokoro: OfflineTtsKokoroModelConfig {
                model: Some(model.to_string_lossy().into_owned()),
                voices: optional_file("voices.bin"),
                tokens: optional_file("tokens.txt"),
                data_dir: optional_dir("espeak-ng-data"),
                dict_dir: optional_dir("dict"),
                lexicon: (!lexicons.is_empty()).then(|| lexicons.join(",")),
                ..Default::default()
            },
            num_threads: std::thread::available_parallelism()
                .map(|count| count.get().min(4) as i32)
                .unwrap_or(2),
            provider: Some("cpu".to_owned()),
            ..Default::default()
        },
        ..Default::default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeWhisperTranscribe(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    pcm_f32_le: JByteArray<'_>,
    model_path: JString<'_>,
    language: JString<'_>,
) -> jstring {
    let result = (|| {
        let bytes = read_array(&mut env, &pcm_f32_le)?;
        const PCM_RATE: usize = 16_000;
        if bytes.is_empty() || bytes.len() % 4 != 0 || bytes.len() > 4 * 60 * PCM_RATE * 30 {
            return Err(
                "Whisper input must be non-empty mono float32 PCM at 16 kHz, at most 30 minutes"
                    .to_owned(),
            );
        }
        let samples: Vec<f32> = bytes
            .chunks_exact(4)
            .map(|chunk| f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]))
            .collect();
        if samples.iter().any(|sample| !sample.is_finite()) {
            return Err("Whisper PCM contains a non-finite sample".to_owned());
        }
        let model_path = PathBuf::from(path_string(
            jstring_value(&mut env, &model_path)?,
            "Whisper model",
        )?);
        if !model_path.is_file() {
            return Err(format!(
                "Whisper model does not exist: {}",
                model_path.display()
            ));
        }
        let requested_language = jstring_value(&mut env, &language)?;
        let context =
            WhisperContext::new_with_params(&model_path, WhisperContextParameters::default())
                .map_err(|error| format!("cannot load Whisper model: {error}"))?;
        let mut state = context
            .create_state()
            .map_err(|error| format!("cannot create Whisper state: {error}"))?;
        let threads = std::thread::available_parallelism()
            .map(|count| count.get().saturating_sub(1).clamp(1, 4) as i32)
            .unwrap_or(2);
        let language = if requested_language.trim().is_empty() || requested_language == "auto" {
            if context.is_multilingual() {
                "auto"
            } else {
                "en"
            }
        } else {
            requested_language.as_str()
        };
        let mut params = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
        params.set_n_threads(threads);
        params.set_language(Some(language));
        params.set_print_special(false);
        params.set_print_progress(false);
        params.set_print_realtime(false);
        params.set_print_timestamps(false);
        params.set_suppress_blank(true);
        state
            .full(params, &samples)
            .map_err(|error| format!("Whisper transcription failed: {error}"))?;
        let segments: Vec<_> = state
            .as_iter()
            .filter_map(|segment| {
                let start = segment.start_timestamp() as f64 / 100.0;
                let end = segment.end_timestamp() as f64 / 100.0;
                let text = segment.to_str_lossy().ok()?.trim().to_owned();
                (!text.is_empty() && end >= start).then_some(serde_json::json!({
                    "start": start,
                    "end": end,
                    "text": text
                }))
            })
            .collect();
        serde_json::to_string(&segments)
            .map_err(|error| format!("caption serialization failed: {error}"))
    })();
    match result {
        Ok(json) => result_string(&mut env, &json),
        Err(error) => {
            fail(&mut env, &format!("offline transcription failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeKokoroTts(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    model_dir: JString<'_>,
    text: JString<'_>,
    speaker: jint,
    speed: jni::sys::jfloat,
    output_path: JString<'_>,
) -> jstring {
    let result = (|| {
        let model_dir = PathBuf::from(path_string(jstring_value(&mut env, &model_dir)?, "model")?);
        let text = jstring_value(&mut env, &text)?;
        if text.trim().is_empty() || text.chars().count() > 10_000 {
            return Err("TTS text must contain 1 to 10,000 characters".to_owned());
        }
        if speaker < 0 || !speed.is_finite() {
            return Err("speaker must be non-negative and speed must be finite".to_owned());
        }
        let output_path = PathBuf::from(path_string(
            jstring_value(&mut env, &output_path)?,
            "output",
        )?);
        if let Some(parent) = output_path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| format!("cannot create output folder: {error}"))?;
        }
        let config = tts_config(&model_dir)?;
        let tts = OfflineTts::create(&config)
            .ok_or_else(|| "Sherpa-ONNX could not load the Kokoro model".to_owned())?;
        if speaker >= tts.num_speakers() {
            return Err(format!(
                "speaker index {speaker} is outside the model's {} voices",
                tts.num_speakers()
            ));
        }
        let generation = GenerationConfig {
            sid: speaker,
            speed: speed.clamp(0.5, 2.0),
            ..Default::default()
        };
        let audio = tts
            .generate_with_config::<fn(&[f32], f32) -> bool>(&text, &generation, None)
            .ok_or_else(|| "Sherpa-ONNX failed to synthesize speech".to_owned())?;
        let rate = audio.sample_rate();
        let sample_count = audio.samples().len();
        if sample_count == 0 || rate <= 0 {
            return Err("TTS returned empty audio".to_owned());
        }
        let saved = audio.save(&output_path.to_string_lossy());
        if !saved {
            return Err(format!("could not write WAV to {}", output_path.display()));
        }
        serde_json::to_string(&serde_json::json!({
            "path": output_path.to_string_lossy(),
            "sampleRate": rate,
            "durationSeconds": sample_count as f64 / rate as f64
        }))
        .map_err(|error| format!("TTS result serialization failed: {error}"))
    })();
    match result {
        Ok(json) => result_string(&mut env, &json),
        Err(error) => {
            fail(&mut env, &format!("neural TTS failed: {error}"));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeDenoisePcm(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    pcm_f32_le: JByteArray<'_>,
    sample_rate: jint,
    model_path: JString<'_>,
    output_path: JString<'_>,
) -> jstring {
    let result = (|| {
        if !(8_000..=96_000).contains(&sample_rate) {
            return Err("sample rate must be between 8 kHz and 96 kHz".to_owned());
        }
        let bytes = read_array(&mut env, &pcm_f32_le)?;
        if bytes.is_empty()
            || bytes.len() % 4 != 0
            || bytes.len() > 4 * 60 * 60 * sample_rate as usize
        {
            return Err(
                "PCM input must be non-empty little-endian float32, at most one hour".to_owned(),
            );
        }
        let samples: Vec<f32> = bytes
            .chunks_exact(4)
            .map(|chunk| f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]))
            .collect();
        if samples.iter().any(|sample| !sample.is_finite()) {
            return Err("PCM contains a non-finite sample".to_owned());
        }
        let model_path = path_string(jstring_value(&mut env, &model_path)?, "GTCRN model")?;
        if !Path::new(&model_path).is_file() {
            return Err(format!("GTCRN model does not exist: {model_path}"));
        }
        let output_path = PathBuf::from(path_string(
            jstring_value(&mut env, &output_path)?,
            "output",
        )?);
        if let Some(parent) = output_path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| format!("cannot create output folder: {error}"))?;
        }
        let config = OfflineSpeechDenoiserConfig {
            model: OfflineSpeechDenoiserModelConfig {
                gtcrn: OfflineSpeechDenoiserGtcrnModelConfig {
                    model: Some(model_path),
                },
                num_threads: std::thread::available_parallelism()
                    .map(|count| count.get().min(4) as i32)
                    .unwrap_or(2),
                ..Default::default()
            },
        };
        let denoiser = OfflineSpeechDenoiser::create(&config)
            .ok_or_else(|| "Sherpa-ONNX could not load the GTCRN model".to_owned())?;
        let denoised = denoiser.run(&samples, sample_rate);
        if denoised.samples.is_empty() || denoised.sample_rate <= 0 {
            return Err("voice denoiser returned empty audio".to_owned());
        }
        if !sherpa_onnx::write(
            &output_path.to_string_lossy(),
            &denoised.samples,
            denoised.sample_rate,
        ) {
            return Err(format!("could not write WAV to {}", output_path.display()));
        }
        serde_json::to_string(&serde_json::json!({
            "path": output_path.to_string_lossy(),
            "sampleRate": denoised.sample_rate,
            "durationSeconds": denoised.samples.len() as f64 / denoised.sample_rate as f64
        }))
        .map_err(|error| format!("denoiser result serialization failed: {error}"))
    })();
    match result {
        Ok(json) => result_string(&mut env, &json),
        Err(error) => {
            fail(&mut env, &format!("voice isolation failed: {error}"));
            std::ptr::null_mut()
        }
    }
}
