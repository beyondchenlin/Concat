// SPDX-License-Identifier: AGPL-3.0-or-later
//! One Android adapter. The model runner is invoked only from the caption worker.
use concat_speech::chinese_transcribe::{self, Backend, Punctuation, Recognition, Recognizer};
use jni::objects::{Global, JClass, JObject, JString};
use jni::{Env, JavaVM, jni_sig, jni_str};
use std::{path::Path, sync::Arc};

struct AndroidBackend {
    class: Arc<Global<JClass<'static>>>,
}

type JResult<T> = jni::errors::Result<T>;
fn call<T>(f: impl FnOnce(&mut Env<'_>) -> JResult<T>) -> Result<T, String> {
    JavaVM::singleton()
        .and_then(|vm| {
            vm.attach_current_thread(|env| {
                let result = env.with_local_frame(32, f);
                if env.exception_check() {
                    env.exception_clear();
                    return Err(jni::errors::Error::NullPtr(
                        "local speech runtime exception",
                    ));
                }
                result
            })
        })
        .map_err(|_| {
            "Android local speech runtime failed; check model files and device memory".to_owned()
        })
}
fn path_str(path: &Path) -> Result<&str, String> {
    path.to_str().ok_or("invalid local model path".into())
}

struct Session {
    object: Global<JObject<'static>>,
}
impl Drop for Session {
    fn drop(&mut self) {
        if call(|env| {
            env.call_method(&self.object, jni_str!("close"), jni_sig!("()V"), &[])?;
            Ok(())
        })
        .is_err()
        {
            log::warn!("local speech model release failed");
        }
    }
}
fn string_result<'local>(env: &mut Env<'local>, object: JObject<'local>) -> JResult<String> {
    let string = env.cast_local::<JString>(object)?;
    let chars = env.get_string(&string)?;
    Ok(chars.into())
}
impl Recognizer for Session {
    fn recognize(&mut self, samples: &[f32]) -> Result<Recognition, String> {
        let result = call(|env| {
            let audio = env.new_float_array(samples.len())?;
            audio.set_region(env, 0, samples)?;
            let value = env
                .call_method(
                    &self.object,
                    jni_str!("recognize"),
                    jni_sig!("([F)Ljava/lang/String;"),
                    &[(&audio).into()],
                )?
                .l()?;
            string_result(env, value)
        })?;
        serde_json::from_str(&result)
            .map_err(|_| "invalid local speech recognition result".to_owned())
    }
}
impl Punctuation for Session {
    fn restore(&mut self, text: &str) -> Result<String, String> {
        call(|env| {
            let text = env.new_string(text)?;
            let value = env
                .call_method(
                    &self.object,
                    jni_str!("restore"),
                    jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
                    &[(&text).into()],
                )?
                .l()?;
            string_result(env, value)
        })
    }
}
impl Backend for AndroidBackend {
    fn available(&self) -> bool {
        call(|env| {
            env.call_static_method(&*self.class, jni_str!("available"), jni_sig!("()Z"), &[])?
                .z()
        })
        .unwrap_or(false)
    }

    fn recognizer(
        &self,
        model: &Path,
        tokens: &Path,
        threads: usize,
    ) -> Result<Box<dyn Recognizer>, String> {
        let model = path_str(model)?;
        let tokens = path_str(tokens)?;
        let object = call(|env| {
            let model = env.new_string(model)?;
            let tokens = env.new_string(tokens)?;
            let value = env.call_static_method(&*self.class,jni_str!("openRecognizer"),jni_sig!("(Ljava/lang/String;Ljava/lang/String;I)Lapp/concat/editor/ChineseCaptionRecognizer;"),&[(&model).into(),(&tokens).into(),(threads as i32).into()])?.l()?;
            env.new_global_ref(value)
        })?;
        Ok(Box::new(Session { object }))
    }
    fn punctuation(&self, model: &Path, threads: usize) -> Result<Box<dyn Punctuation>, String> {
        let model = path_str(model)?;
        let object = call(|env| {
            let model = env.new_string(model)?;
            let value = env
                .call_static_method(
                    &*self.class,
                    jni_str!("openPunctuation"),
                    jni_sig!("(Ljava/lang/String;I)Lapp/concat/editor/ChineseCaptionPunctuation;"),
                    &[(&model).into(), (threads as i32).into()],
                )?
                .l()?;
            env.new_global_ref(value)
        })?;
        Ok(Box::new(Session { object }))
    }
}
/// SAFETY: context is live on the calling JNI thread.
pub(crate) unsafe fn install(
    vm: *mut jni::sys::JavaVM,
    context: jni::sys::jobject,
) -> Result<(), String> {
    if vm.is_null() || context.is_null() {
        return Err("no Android context".into());
    }
    let vm = unsafe { JavaVM::from_raw(vm) };
    let class = vm
        .attach_current_thread(|env| {
            let context = unsafe { JObject::from_raw(env, context) };
            let result = (|| {
                let app = env
                    .call_method(
                        &context,
                        jni_str!("getApplicationContext"),
                        jni_sig!("()Landroid/content/Context;"),
                        &[],
                    )?
                    .l()?;
                let loader = env
                    .call_method(
                        &app,
                        jni_str!("getClassLoader"),
                        jni_sig!("()Ljava/lang/ClassLoader;"),
                        &[],
                    )?
                    .l()?;
                let name = env.new_string("app.concat.editor.ChineseCaptionRuntime")?;
                let class = env
                    .call_method(
                        &loader,
                        jni_str!("loadClass"),
                        jni_sig!("(Ljava/lang/String;)Ljava/lang/Class;"),
                        &[(&name).into()],
                    )?
                    .l()?;
                let class = env.cast_local::<JClass>(class)?;
                // Capture the app class loader's class during JNI setup. The model
                // worker verifies the native library on demand, never during boot.
                env.new_global_ref(class)
            })();
            if env.exception_check() {
                env.exception_clear();
            }
            result
        })
        .map_err(|_| "Android local speech runtime unavailable".to_owned())?;
    chinese_transcribe::install(Box::new(AndroidBackend {
        class: Arc::new(class),
    }));
    Ok(())
}
