// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The two things UniFFI cannot carry: the app's `Context` (which cpal's
//! AAudio host reads through ndk-context to size its buffers) and a
//! `Surface` (whose ANativeWindow the render thread draws on). Both are
//! plain JNI functions on `app.concat.editor.ConcatNative`, which the
//! Kotlin side reaches after `System.loadLibrary("concat_mobile")`.

use jni_sys::{JNIEnv, jclass, jlong, jobject, jstring};

/// `ConcatNative.initForIdentity(context, files, applicationId)`: the log - a file in the app's
/// folder, which Settings shares, and logcat - and the JavaVM and Context
/// for ndk-context. `files` is the app's private files folder. Once per
/// process; later calls do nothing.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_concat_editor_ConcatNative_initForIdentity(
    env: *mut JNIEnv,
    _class: jclass,
    context: jobject,
    files: jstring,
    application_id: jstring,
) {
    // Validate before ONCE: even the first native log must use the selected
    // product identity, and a later call cannot bypass the same check.
    let supplied_identity = unsafe { string_of(env, application_id) };
    if supplied_identity.as_deref() != Some(concat_host::AppDirs::android_application_id()) {
        unsafe {
            let functions = &**env;
            let exception = functions.FindClass.expect("FindClass")(
                env,
                b"java/lang/IllegalStateException\0".as_ptr().cast(),
            );
            if !exception.is_null() {
                functions.ThrowNew.expect("ThrowNew")(
                    env,
                    exception,
                    b"BK CUT native and application identities do not match\0"
                        .as_ptr()
                        .cast(),
                );
                functions.DeleteLocalRef.expect("DeleteLocalRef")(env, exception);
            }
        }
        return;
    }
    static ONCE: std::sync::Once = std::sync::Once::new();
    ONCE.call_once(|| {
        // SAFETY: env is the calling thread's JNIEnv, valid for this call,
        // and `files` a live java.lang.String from it.
        let files = unsafe { string_of(env, files) };
        open_log(files.as_deref());
        // SAFETY: env is the calling thread's JNIEnv, valid for this call.
        unsafe {
            let functions = &**env;
            let mut vm = std::ptr::null_mut();
            let get_vm = functions.GetJavaVM.expect("GetJavaVM");
            if get_vm(env, &mut vm) != 0 || vm.is_null() {
                log::error!("no JavaVM");
                return;
            }
            let global = functions.NewGlobalRef.expect("NewGlobalRef")(env, context);
            ndk_context::initialize_android_context(vm.cast(), global.cast());
            // The vault is independent of ordinary editing. Failure leaves
            // shared credential access unavailable (no plaintext fallback).
            if crate::credentials::install(vm.cast(), context.cast()).is_err() {
                log::warn!("product secure credential adapter unavailable");
            }
            if crate::runtime_host::install(vm.cast(), context.cast()).is_err() {
                log::warn!("product runtime host unavailable");
            }
            if crate::chinese_captions::install(vm.cast(), context.cast()).is_err() {
                log::warn!("local Chinese caption runtime unavailable; Whisper remains available");
            }
        }
        log::info!("BK CUT {} starting", env!("CARGO_PKG_VERSION"));
    });
}

/// The log, as the desktop and the Slint app before this one kept it: a
/// file under the app's data folder - `files/<selected product data identifier>/logs`, the
/// folder the engine's settings and models are in - with every line also
/// in logcat, and panics and native crashes written into it.
fn open_log(files: Option<&str>) {
    let logcat = android_logger::AndroidLogger::new(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("concat"),
    );
    if let Some(files) = files {
        // The bases the engine finds its folders under, as the Slint app
        // named them: the app's private files folder.
        // SAFETY: called once, from the first native call, before the
        // engine starts a thread; the JVM's threads do not read the C
        // environment.
        unsafe {
            std::env::set_var("XDG_CONFIG_HOME", files);
            std::env::set_var("XDG_DATA_HOME", files);
        }
    }
    concat_host::crash::catch();
    concat_host::logs::catch_panics();
    let opened = match concat_host::AppDirs::locate() {
        Ok(dirs) => concat_host::logs::open(&dirs, Some(Box::new(logcat))).map(|_| ()),
        Err(error) => concat_host::logs::open_console(Some(Box::new(logcat))).and(Err(error)),
    };
    if let Err(error) = opened {
        log::warn!("log: no file for this run's log ({error}); it goes to logcat only");
    }
    // A driver that crashed the last run is not handed this one (#906).
    if let Ok(dirs) = concat_host::AppDirs::locate() {
        let rung = crate::gpu_guard::start(&dirs.data);
        crate::render::set_floor(rung);
        if rung > 0 {
            // The compositor - exports, thumbnails - reads this as OpenGL
            // ES first on a phone (concat-render's rungs_for).
            // SAFETY: as above, before the engine starts a thread.
            unsafe { std::env::set_var("CONCAT_GPU", "software") };
        }
    }
}

/// Native entry for the project picker. Credentials never enter engine events or logs.
///
/// # Safety
/// The VM supplies a live request string and an optional ConnectivityManager.
/// The network callback runs synchronously on this JNI thread.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_concat_editor_ConcatNative_cloudSyncChecked(
    env: *mut JNIEnv,
    _class: jclass,
    input: jstring,
    unmetered_only: jobject,
) -> jstring {
    use serde_json::{Value, json};
    let reply = std::panic::catch_unwind(|| -> Result<Value, String> {
        // SAFETY: the input is live for this invocation.
        let source = unsafe { string_of(env, input) }.ok_or("无效请求")?;
        let request: Value = serde_json::from_str(&source).map_err(|_| "无效请求")?;
        let dirs = concat_host::AppDirs::locate()?;
        let mut fonts = std::collections::BTreeMap::new();
        for (family, file) in request["faces"].as_object().ok_or("字体列表缺失")? {
            let file = file
                .as_str()
                .filter(|s| !s.is_empty() && !s.contains(['/', '\\', ':']))
                .ok_or("字体文件无效")?;
            fonts.insert(
                family.clone(),
                dirs.config.join("fonts").join(format!("quick-v1-{file}")),
            );
        }
        // SAFETY: The framework object's local reference and its class are valid
        // until this native frame returns. No JNI handle is sent to a worker.
        let functions = unsafe { &**env };
        let metered = if unmetered_only.is_null() {
            None
        } else {
            unsafe {
                let class = functions.GetObjectClass.expect("GetObjectClass")(env, unmetered_only);
                if class.is_null() {
                    functions.ExceptionClear.expect("ExceptionClear")(env);
                    return Err("无法检查网络状态".into());
                }
                let method = functions.GetMethodID.expect("GetMethodID")(
                    env,
                    class,
                    c"isActiveNetworkMetered".as_ptr(),
                    c"()Z".as_ptr(),
                );
                if method.is_null() {
                    functions.ExceptionClear.expect("ExceptionClear")(env);
                    return Err("无法检查网络状态".into());
                }
                Some(method)
            }
        };
        let allowed = || {
            let Some(method) = metered else { return true };
            // SAFETY: isActiveNetworkMetered takes no arguments and returns a boolean.
            unsafe {
                let value = functions.CallBooleanMethodA.expect("CallBooleanMethodA")(
                    env,
                    unmetered_only,
                    method,
                    std::ptr::null(),
                );
                if functions.ExceptionCheck.expect("ExceptionCheck")(env) != 0 {
                    functions.ExceptionClear.expect("ExceptionClear")(env);
                    return false;
                }
                value == 0
            }
        };
        concat_host::projects::cloud::run_with_network_check(&dirs, &request, &fonts, &allowed)
    })
    .unwrap_or_else(|_| Err("云同步暂不可用".into()))
    .unwrap_or_else(|error| json!({"error":error}));
    let text: Vec<u16> = reply.to_string().encode_utf16().collect();
    // SAFETY: NewString copies the valid UTF-16 buffer before returning.
    unsafe { ((**env).NewString.expect("NewString"))(env, text.as_ptr(), text.len() as i32) }
}

/// A Java string's characters, or None for null.
///
/// # Safety
/// `env` is the calling thread's JNIEnv and `string` a reference from it.
unsafe fn string_of(env: *mut JNIEnv, string: jstring) -> Option<String> {
    if string.is_null() {
        return None;
    }
    // SAFETY: as the function's contract says; the characters are let go
    // before returning.
    unsafe {
        let functions = &**env;
        // JNI's modified UTF-8 encodes supplementary characters as two
        // surrogate code units. Read UTF-16 directly to preserve draft text.
        let len = functions.GetStringLength?(env, string);
        let release = functions.ReleaseStringChars?;
        let chars = functions.GetStringChars?(env, string, std::ptr::null_mut());
        if chars.is_null() {
            return None;
        }
        let owned = String::from_utf16(std::slice::from_raw_parts(chars, len as usize));
        release(env, string, chars);
        owned.ok()
    }
}

/// `ConcatNative.windowFromSurface(surface)`: the Surface's ANativeWindow
/// with one reference acquired, as a long, or 0. `Engine.attachSurface`
/// takes that reference over.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_concat_editor_ConcatNative_windowFromSurface(
    env: *mut JNIEnv,
    _class: jclass,
    surface: jobject,
) -> jlong {
    // SAFETY: env and surface are this call's own arguments.
    let window = unsafe { ndk_sys::ANativeWindow_fromSurface(env.cast(), surface.cast()) };
    window as jlong
}

/// The observer may be installed only after native class registration succeeds.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_concat_editor_ConcatNative_runtimeHostAvailable(
    _env: *mut JNIEnv,
    _class: jclass,
) -> jni_sys::jboolean {
    if crate::runtime_host::available() {
        1
    } else {
        0
    }
}
