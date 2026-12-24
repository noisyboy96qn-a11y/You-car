//! JNI bridge from the You-car Android app to Brave's adblock-rust engine.
//!
//! The Android wrapper owns the opaque handle and must call nativeDestroyEngine exactly once.
//! A handle must not be used after it has been destroyed.

use std::sync::Mutex;

use adblock::{
    Engine,
    lists::{FilterSet, ParseOptions},
    request::Request,
};
use jni::{
    JNIEnv,
    objects::{JObject, JString},
    sys::{jboolean, jlong},
};

struct NativeEngine {
    engine: Mutex<Engine>,
}

fn build_engine(filter_list_text: String) -> Engine {
    let mut filter_set = FilterSet::new(false);

    if !filter_list_text.trim().is_empty() {
        filter_set.add_filter_list(filter_list_text, ParseOptions::default());
    }

    Engine::new_with_filter_set(filter_set)
}

fn java_string(env: &mut JNIEnv<'_>, value: JString<'_>) -> Result<String, jni::errors::Error> {
    let value = env.get_string(&value)?;
    Ok(value.into())
}

/// Convert an opaque JNI handle back to the native state.
///
/// # Safety
/// The caller must pass a non-zero handle previously returned by nativeCreateEngine and must
/// ensure nativeDestroyEngine has not run concurrently or already destroyed it.
unsafe fn engine_from_handle<'a>(handle: jlong) -> Option<&'a NativeEngine> {
    if handle == 0 {
        return None;
    }

    // The Kotlin wrapper serializes operations and destruction with synchronized methods.
    let pointer = handle as *const NativeEngine;
    // SAFETY: guaranteed by the handle ownership contract documented above.
    unsafe { pointer.as_ref() }
}

fn to_jboolean(value: bool) -> jboolean {
    if value { 1 } else { 0 }
}

/// Create a native filter engine from a newline-separated ABP/uBlock-compatible ruleset.
///
/// JNI signature:
/// com.otonoj1301.ytcar.adblock.YouCarAdblock.nativeCreateEngine(String): long
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_otonoj1301_ytcar_adblock_YouCarAdblock_nativeCreateEngine(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    filter_list_text: JString<'_>,
) -> jlong {
    let filter_list_text = match java_string(&mut env, filter_list_text) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                format!("Invalid filter list string: {error}"),
            );
            return 0;
        }
    };

    let native = Box::new(NativeEngine {
        engine: Mutex::new(build_engine(filter_list_text)),
    });

    Box::into_raw(native) as jlong
}

/// Replace all rules atomically by compiling a new engine before taking the lock.
///
/// JNI signature:
/// com.otonoj1301.ytcar.adblock.YouCarAdblock.nativeReplaceFilterLists(long, String): boolean
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_otonoj1301_ytcar_adblock_YouCarAdblock_nativeReplaceFilterLists(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
    filter_list_text: JString<'_>,
) -> jboolean {
    let filter_list_text = match java_string(&mut env, filter_list_text) {
        Ok(value) => value,
        Err(_) => return 0,
    };

    // Build outside the mutex so WebView request checks are not blocked during parsing.
    let replacement = build_engine(filter_list_text);

    // SAFETY: the Kotlin wrapper serializes calls and ensures the handle is still alive.
    let Some(native) = (unsafe { engine_from_handle(handle) }) else {
        return 0;
    };

    let Ok(mut current) = native.engine.lock() else {
        // Fail open if the engine lock is poisoned.
        return 0;
    };

    *current = replacement;
    1
}

/// Return true only when Brave's engine says this request should be blocked.
///
/// request_type accepts the ABP names used by adblock-rust (document, script, image,
/// stylesheet, media, font, xmlhttprequest, subdocument, websocket, other).
/// The Android adapter must choose this value conservatively because WebResourceRequest does
/// not expose the browser's actual resource type.
///
/// JNI signature:
/// com.otonoj1301.ytcar.adblock.YouCarAdblock.nativeShouldBlock(
///     long, String, String, String, String
/// ): boolean
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_otonoj1301_ytcar_adblock_YouCarAdblock_nativeShouldBlock(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
    url: JString<'_>,
    source_url: JString<'_>,
    request_type: JString<'_>,
    method: JString<'_>,
) -> jboolean {
    let url = match java_string(&mut env, url) {
        Ok(value) => value,
        Err(_) => return 0,
    };
    let source_url = match java_string(&mut env, source_url) {
        Ok(value) => value,
        Err(_) => return 0,
    };
    let request_type = match java_string(&mut env, request_type) {
        Ok(value) => value,
        Err(_) => return 0,
    };
    let method = match java_string(&mut env, method) {
        Ok(value) => value,
        Err(_) => return 0,
    };

    // Invalid URLs, unsupported schemes and native failures are fail-open.
    let Ok(request) = Request::new(&url, &source_url, &request_type, &method) else {
        return 0;
    };

    // SAFETY: the Kotlin wrapper serializes calls and ensures the handle is still alive.
    let Some(native) = (unsafe { engine_from_handle(handle) }) else {
        return 0;
    };

    let Ok(engine) = native.engine.lock() else {
        return 0;
    };

    to_jboolean(engine.check_network_request(&request).should_block())
}

/// Destroy the engine. The caller must never reuse this handle afterwards.
///
/// JNI signature:
/// com.otonoj1301.ytcar.adblock.YouCarAdblock.nativeDestroyEngine(long): void
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_otonoj1301_ytcar_adblock_YouCarAdblock_nativeDestroyEngine(
    _env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: ownership is transferred back exactly once by the Kotlin wrapper's close().
        unsafe {
            drop(Box::from_raw(handle as *mut NativeEngine));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn should_block(rules: &str, url: &str, source_url: &str, request_type: &str) -> bool {
        let engine = build_engine(rules.to_owned());
        let request = Request::new(url, source_url, request_type, "GET")
            .expect("test request should be valid");
        engine.check_network_request(&request).should_block()
    }

    #[test]
    fn blocks_matching_network_rule() {
        assert!(should_block(
            "||ads.example.com^",
            "https://ads.example.com/banner.js",
            "https://www.youtube.com/watch?v=test",
            "script",
        ));
    }

    #[test]
    fn exception_rule_overrides_block_rule() {
        assert!(!should_block(
            "||ads.example.com^\n@@||ads.example.com/allowed.js^",
            "https://ads.example.com/allowed.js",
            "https://www.youtube.com/watch?v=test",
            "script",
        ));
    }

    #[test]
    fn third_party_modifier_does_not_block_first_party_request() {
        assert!(!should_block(
            "||ads.example.com^$third-party",
            "https://ads.example.com/resource.js",
            "https://ads.example.com/page",
            "script",
        ));
    }

    #[test]
    fn malformed_url_is_handled_as_fail_open_by_adapter() {
        assert!(Request::new("not a URL", "", "other", "GET").is_err());
    }

    #[test]
    fn empty_ruleset_allows_requests() {
        assert!(!should_block(
            "",
            "https://cdn.example.com/video.mp4",
            "https://www.youtube.com/watch?v=test",
            "media",
        ));
    }
}
