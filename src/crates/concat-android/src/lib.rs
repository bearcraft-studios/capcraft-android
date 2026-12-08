// SPDX-License-Identifier: AGPL-3.0-or-later

//! The JNI door between the Kotlin app and the Rust engine.
//!
//! Kotlin side: `core/NativeRustBridge.kt`. Every export here is named after
//! that class, so the symbol the VM looks up is
//! `Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_<name>`.
//!
//! The rules this file keeps, so the app never has to trust it blindly:
//!
//! - a panic never crosses into Java: every export runs under `guard`, and a
//!   panic comes back as a null result, which Kotlin reads as "the native
//!   path is not available, use the Kotlin one";
//! - an export takes and returns plain JVM types (strings, primitives), so
//!   no Rust type ever has to be kept alive from the Java side;
//! - what the engine can do is declared by cargo features, and
//!   `nativeCapabilities` reports what this build actually carries.

use std::panic::{AssertUnwindSafe, catch_unwind};

use jni::JNIEnv;
use jni::objects::JClass;
use jni::sys::{jint, jstring};

/// Bumped whenever an export's name or signature changes. Kotlin refuses to
/// call into a library whose number is not the one it was written for.
const BRIDGE_ABI: jint = 1;

/// Runs `body`, turning a panic into `None` so it cannot unwind into the VM.
fn guard<T>(body: impl FnOnce() -> T) -> Option<T> {
    catch_unwind(AssertUnwindSafe(body)).ok()
}

/// A Java string holding `text`, or null when the VM cannot make one.
fn java_string(env: &mut JNIEnv, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(string) => string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// The JSON `nativeCapabilities` answers with.
fn capabilities_json() -> String {
    format!(
        concat!(
            "{{\"abi\":{abi},\"version\":\"{version}\",\"android\":{android},",
            "\"pointerBits\":{bits},\"vision\":{vision},\"speech\":{speech},",
            "\"media\":{media},\"text\":{text}}}"
        ),
        abi = BRIDGE_ABI,
        version = env!("CARGO_PKG_VERSION"),
        android = cfg!(target_os = "android"),
        bits = usize::BITS,
        vision = cfg!(feature = "vision"),
        speech = cfg!(feature = "speech"),
        media = cfg!(feature = "media"),
        text = cfg!(feature = "text"),
    )
}

/// Sends the engine's `log` output to logcat. Safe to call more than once.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeInitLogging(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = guard(|| {
        #[cfg(target_os = "android")]
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("concat"),
        );
    });
}

/// The bridge's ABI number, `BRIDGE_ABI`; 0 if the call itself failed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeAbi(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    guard(|| BRIDGE_ABI).unwrap_or(0)
}

/// The version of this library, from its crate manifest.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    match guard(|| env!("CARGO_PKG_VERSION")) {
        Some(version) => java_string(&mut env, version),
        None => std::ptr::null_mut(),
    }
}

/// What this build carries, as one JSON object; see `capabilities_json`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_artcraftandroid_capcraft_core_NativeRustBridge_nativeCapabilities(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    match guard(capabilities_json) {
        Some(json) => java_string(&mut env, &json),
        None => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn capabilities_is_one_json_object() {
        let json = capabilities_json();
        assert!(json.starts_with('{') && json.ends_with('}'));
        assert!(json.contains(&format!("\"abi\":{BRIDGE_ABI}")));
        assert!(json.contains("\"vision\":false"));
    }

    #[test]
    fn guard_turns_a_panic_into_none() {
        assert_eq!(guard(|| 1), Some(1));
        assert_eq!(guard(|| -> i32 { panic!("boom") }), None);
    }
}
