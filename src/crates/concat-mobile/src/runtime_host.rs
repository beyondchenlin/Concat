// SPDX-License-Identifier: AGPL-3.0-or-later
//! Android platform adapter for the reviewed script-only runtime.
//! This layer grants neither model access, storage ownership nor edit authority.

use concat_agent::runtime_host::{PlatformHost, RuntimeCallbacks};
use concat_agent::runtime_resources::RuntimeResources;
use concat_agent::transport::MAX_BRIDGE_FRAME_BYTES;
use jni::objects::{Global, JClass, JObject, JString};
use jni::{Env, JavaVM, jni_sig, jni_str, sys};
use std::collections::HashMap;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

mod bundled {
    include!(concat!(env!("OUT_DIR"), "/agent_assets.rs"));
}
static CLASS: OnceLock<Global<JClass<'static>>> = OnceLock::new();
static FOREGROUND: AtomicU64 = AtomicU64::new(0);

fn call<T>(
    action: impl FnOnce(&mut Env<'_>, &Global<JClass<'static>>) -> jni::errors::Result<T>,
) -> Result<T, String> {
    let class = CLASS.get().ok_or("Android runtime host unavailable")?;
    JavaVM::singleton()
        .and_then(|vm| {
            vm.attach_current_thread(|env| {
                let result = action(env, class);
                if env.exception_check() {
                    env.exception_clear();
                }
                result
            })
        })
        .map_err(|_| "Android runtime JNI operation failed".into())
}

struct HostState {
    instance: String,
    epoch: u64,
    callbacks: RuntimeCallbacks,
    accepting: AtomicBool,
    stopping_notified: AtomicBool,
    closed: AtomicBool,
}

impl HostState {
    fn request_close(&self) {
        self.accepting.store(false, Ordering::Release);
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        let result = call(|env, class| {
            let id = env.new_string(&self.instance)?;
            env.call_static_method(
                class,
                jni_str!("close"),
                jni_sig!("(Ljava/lang/String;)V"),
                &[(&id).into()],
            )?;
            Ok(())
        });
        if result.is_err() {
            self.stopping("Android runtime could not acknowledge close".into());
            // A JNI exception is not proof that the Java view is destroyed.
            log::error!("Android runtime teardown failed; ownership retained");
        }
    }

    fn stopping(&self, reason: String) {
        self.accepting.store(false, Ordering::Release);
        if !self.stopping_notified.swap(true, Ordering::AcqRel) {
            (self.callbacks.stopping)(reason);
        }
    }

    fn closed(&self, reason: String) {
        self.stopping(reason.clone());
        if self.closed.swap(true, Ordering::AcqRel) {
            return;
        }
        if let Ok(mut all) = hosts().lock() {
            all.remove(&self.instance);
        }
        (self.callbacks.closed)(reason);
    }
}

fn hosts() -> &'static Mutex<HashMap<String, Arc<HostState>>> {
    static HOSTS: OnceLock<Mutex<HashMap<String, Arc<HostState>>>> = OnceLock::new();
    HOSTS.get_or_init(|| Mutex::new(HashMap::new()))
}

struct AndroidHost {
    state: Arc<HostState>,
}

impl PlatformHost for AndroidHost {
    fn post_message(&self, message: &str) -> Result<(), String> {
        if !self.state.accepting.load(Ordering::Acquire)
            || FOREGROUND.load(Ordering::Acquire) != self.state.epoch
        {
            return Err("Android runtime is no longer active".into());
        }
        if message.len() > MAX_BRIDGE_FRAME_BYTES {
            return Err("Android runtime message exceeds its bound".into());
        }
        call(|env, class| {
            let id = env.new_string(&self.state.instance)?;
            let message = env.new_string(message)?;
            env.call_static_method(
                class,
                jni_str!("send"),
                jni_sig!("(Ljava/lang/String;Ljava/lang/String;)V"),
                &[(&id).into(), (&message).into()],
            )?;
            Ok(())
        })
    }
    fn close(&self) {
        self.state.request_close();
    }
}
impl Drop for AndroidHost {
    fn drop(&mut self) {
        self.close();
    }
}

/// Native-only factory for the common runtime owner. Call off the UI thread.
/// The caller must already have admitted the exact project/session generation.
/// This function only admits a platform component, not a model or edit task.
pub fn open_bundled(
    component: &str,
    callbacks: RuntimeCallbacks,
) -> Result<Box<dyn PlatformHost>, String> {
    let epoch = FOREGROUND.load(Ordering::Acquire);
    if epoch == 0 || CLASS.get().is_none() {
        return Err("runtime.activityUnavailable".into());
    }
    let dirs = concat_host::AppDirs::locate().map_err(|_| "runtime.storageUnavailable")?;
    let resources = bundled_resources(&dirs, component)?;
    open_resources(&resources, callbacks)
}

pub(crate) fn bundled_resources(
    dirs: &concat_host::AppDirs,
    component: &str,
) -> Result<RuntimeResources, String> {
    RuntimeResources::checked(
        bundled::ASSETS,
        dirs.data.join("bk-cat").join("web-runtime").join(component),
        component,
        include_str!("../../concat/src/embedded/transport.js"),
    )
}

pub(crate) fn open_resources(
    resources: &RuntimeResources,
    callbacks: RuntimeCallbacks,
) -> Result<Box<dyn PlatformHost>, String> {
    let epoch = FOREGROUND.load(Ordering::Acquire);
    if epoch == 0 || CLASS.get().is_none() {
        return Err("runtime.activityUnavailable".into());
    }
    let asset = |path: &str| -> Result<String, String> {
        let (_, bytes) = resources
            .resource(path)
            .ok_or("verified runtime asset missing")?;
        String::from_utf8(bytes).map_err(|_| "verified runtime asset is not UTF-8".into())
    };
    let document = asset("/index.html")?;
    let runtime = asset("/runtime.js")?;
    let bootstrap = asset("/bootstrap.js")?;
    let transport = asset("/transport.js")?;
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let sequence = NEXT
        .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| n.checked_add(1))
        .map_err(|_| "Android runtime identity exhausted")?;
    let instance = format!("android-{}-{sequence}", std::process::id());
    let state = Arc::new(HostState {
        instance: instance.clone(),
        epoch,
        callbacks,
        accepting: AtomicBool::new(true),
        stopping_notified: AtomicBool::new(false),
        closed: AtomicBool::new(false),
    });
    {
        let mut all = hosts()
            .lock()
            .map_err(|_| "Android runtime registry failed")?;
        if !all.is_empty() {
            return Err("the preceding Android runtime has not acknowledged destruction".into());
        }
        if FOREGROUND.load(Ordering::Acquire) != epoch {
            return Err("runtime.activityUnavailable".into());
        }
        all.insert(instance.clone(), Arc::clone(&state));
    }
    let created = call(|env, class| {
        let id = env.new_string(&instance)?;
        let document = env.new_string(&document)?;
        let runtime = env.new_string(&runtime)?;
        let bootstrap = env.new_string(&bootstrap)?;
        let transport = env.new_string(&transport)?;
        env.call_static_method(class, jni_str!("create"),
            jni_sig!("(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"),
            &[(epoch as i64).into(), (&id).into(), (&document).into(), (&runtime).into(), (&bootstrap).into(), (&transport).into()])?;
        Ok(())
    });
    if created.is_err() {
        // The queue may already own the creation. Retire but retain the native
        // registry entry until Java proves no view exists or destruction ends.
        state.stopping("Android runtime JNI creation failed".into());
        state.request_close();
    }
    Ok(Box::new(AndroidHost { state }))
}

/// Whether the exact Java adapter and native callbacks were installed.
/// Trusted JNI check used before any blocking native ownership operation.
pub(crate) fn on_ui_thread() -> Result<bool, String> {
    call(|env, class| {
        env.call_static_method(class, jni_str!("isUiThread"), jni_sig!("()Z"), &[])?
            .z()
    })
}

pub(crate) fn available() -> bool {
    CLASS.get().is_some()
}

/// Install the fixed class via the application class loader. No view or
/// Activity is retained, and initialization does not authorize a model call.
/// # Safety
/// The VM and context are live arguments from ConcatNative.init.
pub(crate) unsafe fn install(vm: *mut sys::JavaVM, context: sys::jobject) -> Result<(), String> {
    if available() {
        return Ok(());
    }
    if vm.is_null() || context.is_null() {
        return Err("runtime host context unavailable".into());
    }
    let vm = unsafe { JavaVM::from_raw(vm) };
    let class = vm
        .attach_current_thread(|env| {
            let context = unsafe { JObject::from_raw(env, context) };
            let result = (|| {
                let loader = env
                    .call_method(
                        &context,
                        jni_str!("getClassLoader"),
                        jni_sig!("()Ljava/lang/ClassLoader;"),
                        &[],
                    )?
                    .l()?;
                let name = env.new_string("app.concat.editor.BKCatRuntime")?;
                let loaded = env
                    .call_method(
                        &loader,
                        jni_str!("loadClass"),
                        jni_sig!("(Ljava/lang/String;)Ljava/lang/Class;"),
                        &[(&name).into()],
                    )?
                    .l()?;
                let class = env.cast_local::<JClass>(loaded)?;
                register(env, &class)?;
                env.new_global_ref(class)
            })();
            if env.exception_check() {
                env.exception_clear();
            }
            result
        })
        .map_err(|_: jni::errors::Error| "runtime host class registration failed")?;
    CLASS
        .set(class)
        .map_err(|_| "runtime host already installed".into())
}

fn register(env: &mut Env, class: &JClass) -> jni::errors::Result<()> {
    // SAFETY: These fixed declarations agree with the compiled Java adapter.
    let methods = unsafe {
        [
            jni::NativeMethod::from_raw_parts(
                jni_str!("runtimeMessage"),
                jni_str!("(Ljava/lang/String;Ljava/lang/String;)V"),
                runtime_message as *mut c_void,
            ),
            jni::NativeMethod::from_raw_parts(
                jni_str!("runtimeStopping"),
                jni_str!("(Ljava/lang/String;Ljava/lang/String;)V"),
                runtime_stopping as *mut c_void,
            ),
            jni::NativeMethod::from_raw_parts(
                jni_str!("runtimeClosed"),
                jni_str!("(Ljava/lang/String;Ljava/lang/String;)V"),
                runtime_closed as *mut c_void,
            ),
            jni::NativeMethod::from_raw_parts(
                jni_str!("runtimeActivityState"),
                jni_str!("(JZ)V"),
                runtime_activity_state as *mut c_void,
            ),
        ]
    };
    unsafe { env.register_native_methods(class, &methods) }
}

fn receive(instance: sys::jstring, body: sys::jstring, action: fn(&HostState, String)) {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if instance.is_null() || body.is_null() {
            return;
        }
        let read = JavaVM::singleton().and_then(|vm| {
            vm.attach_current_thread(|env| {
                let instance = unsafe { JString::from_raw(env, instance) };
                let body = unsafe { JString::from_raw(env, body) };
                Ok::<_, jni::errors::Error>((
                    instance.mutf8_chars(env)?.to_string(),
                    body.mutf8_chars(env)?.to_string(),
                ))
            })
        });
        let Ok((instance, body)) = read else {
            log::error!("Android runtime callback had invalid JNI strings");
            return;
        };
        let state = hosts()
            .lock()
            .ok()
            .and_then(|all| all.get(&instance).cloned());
        if let Some(state) = state {
            action(&state, body);
        }
    }));
    if result.is_err() {
        log::error!("Android runtime callback failed; no handoff acknowledged");
    }
}

unsafe extern "system" fn runtime_message(
    _env: *mut sys::JNIEnv,
    _class: sys::jclass,
    instance: sys::jstring,
    message: sys::jstring,
) {
    receive(instance, message, |state, message| {
        if !state.accepting.load(Ordering::Acquire)
            || FOREGROUND.load(Ordering::Acquire) != state.epoch
        {
            return;
        }
        if message.len() > MAX_BRIDGE_FRAME_BYTES {
            state.stopping("runtime.protocolViolation".into());
            state.request_close();
            return;
        }
        (state.callbacks.message)(message);
    });
}
unsafe extern "system" fn runtime_stopping(
    _env: *mut sys::JNIEnv,
    _class: sys::jclass,
    instance: sys::jstring,
    reason: sys::jstring,
) {
    receive(instance, reason, HostState::stopping);
}
unsafe extern "system" fn runtime_closed(
    _env: *mut sys::JNIEnv,
    _class: sys::jclass,
    instance: sys::jstring,
    reason: sys::jstring,
) {
    receive(instance, reason, HostState::closed);
}
unsafe extern "system" fn runtime_activity_state(
    _env: *mut sys::JNIEnv,
    _class: sys::jclass,
    epoch: sys::jlong,
    foreground: sys::jboolean,
) {
    if std::panic::catch_unwind(|| {
        let Ok(epoch) = u64::try_from(epoch) else {
            return;
        };
        if epoch == 0 {
            return;
        }
        if foreground != sys::JNI_FALSE {
            FOREGROUND.store(epoch, Ordering::Release);
        } else {
            let _ = FOREGROUND.compare_exchange(epoch, 0, Ordering::AcqRel, Ordering::Acquire);
            let retiring: Vec<_> = hosts()
                .lock()
                .map(|all| {
                    all.values()
                        .filter(|state| state.epoch == epoch)
                        .cloned()
                        .collect()
                })
                .unwrap_or_default();
            for state in retiring {
                state.stopping("lifecycle.activityPaused".into());
            }
        }
    })
    .is_err()
    {
        log::error!("Android foreground notification failed");
    }
}
