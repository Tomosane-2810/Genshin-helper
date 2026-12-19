//! Zero-copy Android JNI bindings for `com.genshinhelper.mobile.NativeBridge`.
//!
//! Every entrypoint is wrapped in `catch_unwind` so a Rust panic never aborts the Android JVM.

use crate::engine::MobileEngine;
use jni::JNIEnv;
use jni::objects::{JByteBuffer, JClass, JString};
use jni::sys::{jboolean, jdouble, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::Arc;

fn jstr_to_string(env: &mut JNIEnv, s: JString) -> String {
    env.get_string(&s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn string_to_jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

unsafe fn with_engine<R>(handle: jlong, f: impl FnOnce(&MobileEngine) -> R) -> Option<R> {
    if handle == 0 {
        return None;
    }
    let ptr = handle as *const Arc<MobileEngine>;
    // SAFETY: Caller holds a valid Box<Arc<MobileEngine>> created by `nativeCreate` until `nativeDestroy`.
    let arc = unsafe { &*ptr };
    Some(f(arc.as_ref()))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeCreate(
    mut env: JNIEnv,
    _cls: JClass,
    files_dir: JString,
    cache_dir: JString,
    lang: JString,
) -> jlong {
    let files = jstr_to_string(&mut env, files_dir);
    let cache = jstr_to_string(&mut env, cache_dir);
    let lang_s = jstr_to_string(&mut env, lang);

    catch_unwind(AssertUnwindSafe(|| {
        MobileEngine::new(PathBuf::from(files), PathBuf::from(cache), &lang_s)
            .ok()
            .map(|e| Box::into_raw(Box::new(Arc::new(e))) as jlong)
            .unwrap_or(0)
    }))
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeDestroy(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Reclaims Box<Arc<MobileEngine>> allocated in `nativeCreate`.
        unsafe { drop(Box::from_raw(handle as *mut Arc<MobileEngine>)) };
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeHasDatasets(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) -> jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| e.has_datasets()).unwrap_or(false)
    }))
    .unwrap_or(false);
    if res { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeHydrateDatasets(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) -> jstring {
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| match e.hydrate_datasets() {
            Ok(v) => v.to_string(),
            Err(err) => serde_json::json!({ "ok": false, "error": err.to_string() }).to_string(),
        })
        .unwrap_or_else(|| r#"{"ok":false,"error":"null_engine"}"#.to_owned())
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"error":"panic"}"#.to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeConfigureScreen(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    w: jint,
    h: jint,
    inset_l: jint,
    inset_r: jint,
) -> jstring {
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| {
            e.configure_screen(w.max(0) as u32, h.max(0) as u32, inset_l, inset_r)
        })
        .unwrap_or_else(|| r#"{"ok":false,"error":"null_engine"}"#.to_owned())
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"error":"panic"}"#.to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeSetActive(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    active: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let _ = with_engine(handle, |e| e.set_active(active == JNI_TRUE));
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeSetAutoSync(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    enabled: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let _ = with_engine(handle, |e| e.set_auto_sync(enabled == JNI_TRUE));
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativePushMinimapRgba(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    buf: JByteBuffer,
    crop_w: jint,
    crop_h: jint,
    full_w: jint,
    full_h: jint,
    ts_ms: jlong,
) -> jstring {
    let ptr = match env.get_direct_buffer_address(&buf) {
        Ok(p) => p,
        Err(_) => return string_to_jstr(&mut env, r#"{"ok":false,"error":"non_direct_buffer"}"#),
    };
    let cap = env.get_direct_buffer_capacity(&buf).unwrap_or(0);
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        let slice = std::slice::from_raw_parts(ptr, cap);
        with_engine(handle, |e| {
            e.push_minimap_rgba(
                slice,
                crop_w.max(0) as u32,
                crop_h.max(0) as u32,
                full_w.max(0) as u32,
                full_h.max(0) as u32,
                ts_ms,
            )
        })
        .unwrap_or_else(|| r#"{"ok":false,"error":"null_engine"}"#.to_owned())
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"error":"panic"}"#.to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativePushFullFrameRgba(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    buf: JByteBuffer,
    w: jint,
    h: jint,
    ts_ms: jlong,
) -> jstring {
    let ptr = match env.get_direct_buffer_address(&buf) {
        Ok(p) => p,
        Err(_) => return string_to_jstr(&mut env, r#"{"ok":false,"error":"non_direct_buffer"}"#),
    };
    let cap = env.get_direct_buffer_capacity(&buf).unwrap_or(0);
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        let slice = std::slice::from_raw_parts(ptr, cap);
        with_engine(handle, |e| {
            e.push_full_frame_rgba(slice, w.max(0) as u32, h.max(0) as u32, ts_ms)
        })
        .unwrap_or_else(|| r#"{"ok":false,"error":"null_engine"}"#.to_owned())
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"error":"panic"}"#.to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeRenderRadarRgba(
    env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    w: jint,
    h: jint,
    zoom: jdouble,
    out_buf: JByteBuffer,
) -> jboolean {
    let ptr = match env.get_direct_buffer_address(&out_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = env.get_direct_buffer_capacity(&out_buf).unwrap_or(0);
    let ok = catch_unwind(AssertUnwindSafe(|| unsafe {
        let slice = std::slice::from_raw_parts_mut(ptr, cap);
        with_engine(handle, |e| {
            e.render_radar_rgba(w.max(0) as u32, h.max(0) as u32, zoom, slice)
        })
        .unwrap_or(false)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeDispatchAction(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    action: JString,
) -> jstring {
    let act = jstr_to_string(&mut env, action);
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| e.dispatch_action(&act))
            .unwrap_or_else(|| r#"{"ok":false,"error":"null_engine"}"#.to_owned())
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"error":"panic"}"#.to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeDrainWebEvents(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) -> jstring {
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| e.drain_web_events()).unwrap_or_else(|| "[]".to_owned())
    }))
    .unwrap_or_else(|_| "[]".to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeHandleWebRequest(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    method: JString,
    path: JString,
    body_json: JString,
) -> jstring {
    let m = jstr_to_string(&mut env, method);
    let p = jstr_to_string(&mut env, path);
    let b = jstr_to_string(&mut env, body_json);
    let out = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| e.handle_web_request(&m, &p, &b))
            .unwrap_or_else(|| r#"{"ok":false,"status":503,"error":"null_engine"}"#.to_owned())
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"status":500,"error":"panic"}"#.to_owned());
    string_to_jstr(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_mobile_NativeBridge_nativeGetLanCompanionHtml(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) -> jstring {
    let html = catch_unwind(AssertUnwindSafe(|| unsafe {
        with_engine(handle, |e| e.get_lan_companion_html()).unwrap_or("")
    }))
    .unwrap_or("");
    string_to_jstr(&mut env, html)
}
