// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The editor's whole API, for the native phone app, through one call.
//!
//! The phone app edits through the same API an AI agent does over MCP and a
//! script does over the CLI: `concat_api`'s requests, as JSON, one call
//! each, and its events - an export's progress, a cutout's - as JSON on a
//! callback. So a phone feature is an API method first, and every one the
//! app gains an agent gains too. Kotlin reads and writes the JSON with types
//! generated from `concat --schema`; nothing here knows what a request
//! means.
//!
//! The picture and the sound stay where they were, on [`crate::Engine`]:
//! the Surface it draws on and the clock it plays to are not requests.

use std::sync::{Arc, Mutex};

use concat_api::{Api, ApiError, AppDirs, Request, Response};

/// Where the API's events go: each one as a JSON object, on whichever
/// thread the job that raised it runs.
#[uniffi::export(callback_interface)]
pub trait ApiEvents: Send + Sync {
    /// One event: `{"event": "export.progress", ...}` and the like.
    fn event(&self, json: String);
}

/// The phone's own text-to-speech, as the app hands it over: the read-aloud
/// "Phone voice". The engine calls [`PhoneVoice::say`] on a worker thread,
/// once per piece of the text, and joins the files.
#[uniffi::export(callback_interface)]
pub trait PhoneVoice: Send + Sync {
    /// Says `text` into a WAV at `path`, at `rate` times the voice's own
    /// speed, and returns once the file is written: `None`, or why not.
    fn say(&self, text: String, path: String, rate: f32) -> Option<String>;
}

/// Offers `voice` to read aloud with, from now on. The app calls it once its
/// text-to-speech has started, so a phone with none never lists a voice
/// that cannot read; the first call wins.
#[uniffi::export]
pub fn set_phone_voice(voice: Box<dyn PhoneVoice>) {
    concat_speech::tts::set_system_voice(Box::new(
        move |text: &str, path: &std::path::Path, rate: f32| match voice.say(
            text.to_owned(),
            path.to_string_lossy().into_owned(),
            rate,
        ) {
            None => Ok(()),
            Some(why) => Err(why),
        },
    ));
}

/// How the phone stays awake while a job runs: an export, a transcription
/// or a download takes minutes, and a screen that timed out half a minute
/// in took the work down with it (#695).
#[uniffi::export(callback_interface)]
pub trait KeepAwake: Send + Sync {
    /// `true` when the first job starts, `false` when the last one ends.
    fn stay_awake(&self, on: bool);
}

/// Hands the engine the phone's way of staying awake, for every job from
/// now on. The first call wins.
#[uniffi::export]
pub fn set_keep_awake(hook: Box<dyn KeepAwake>) {
    concat_host::awake::install(Box::new(move |on| hook.stay_awake(on)));
}

/// Probe typed picker records before taking the editor lock. Rejections keep
/// their input positions, so a failed source cannot shift another file's name.
#[cfg(any(target_os = "android", test))]
fn prepare_initial_media_sources(
    sources: &[crate::InitialMediaSource],
) -> Result<(Vec<concat_project::commands::NewMedia>, Vec<usize>), String> {
    if sources.len() > 50 {
        return Err("Too many initial media files".to_owned());
    }
    let mut items = Vec::new();
    let mut rejected = Vec::new();
    for (index, source) in sources.iter().enumerate() {
        match concat_host::media::probe(&source.path) {
            Ok(probe) => {
                let mut item = probe.to_new_media();
                // Preserve the user's full basename; the safe copied path is
                // separate and never reconstructed from this display metadata.
                item.name = source.display_name.clone();
                items.push(item);
            }
            Err(_) => rejected.push(index),
        }
    }
    Ok((items, rejected))
}

/// A successful native reread reconciles process preference with durable
/// settings, including a prior save whose post-publication acknowledgement
/// failed. Invalid reads return before activation. This never writes or fetches.
#[cfg(any(target_os = "android", test))]
fn read_active_download_settings(dirs: &AppDirs) -> Result<String, String> {
    let snapshot = concat_host::product_preferences::ProductPreferences::load(&dirs.config)?;
    let (source, base) = snapshot.downloads()?;
    concat_host::models::set_preference(source, &base);
    Ok(serde_json::json!({"source":source.name(),"base":base,"revision":snapshot.revision,
        "transcriberPath":dirs.data.join("whisper-models"),"speechPath":dirs.data.join("tts-models")}).to_string())
}

/// The editor's API, as the phone app holds it: one per process.
#[derive(uniffi::Object)]
pub struct EditorApi {
    api: Arc<Mutex<Api>>,
    // The UI owner retains the actual runtime until destruction is proven.
    // This observer is weak: saving never creates or prolongs a session.
    #[cfg(target_os = "android")]
    agent_runtime: Mutex<Option<std::sync::Weak<crate::embedded::EmbeddedRuntime>>>,
    // Only user save/close calls serialize across disk-write observation.
    // Journal I/O is outside the editor mutex, so previews and manual edits
    // do not wait for agent-related receipt verification.
    #[cfg(target_os = "android")]
    save_sequence: Mutex<()>,
    #[cfg(target_os = "android")]
    product_preferences: Mutex<()>,
    // One product-owned import owner per actual EditorApi. Its roots are
    // bound by the native application context, never by an API Request.
    #[cfg(target_os = "android")]
    project_imports: Mutex<Option<Arc<crate::MobileProjectImports>>>,
}

#[uniffi::export]
impl EditorApi {
    /// The API over the app's own folders: `config_dir` for settings,
    /// recents and templates, `data_dir` for models and caches. Events go
    /// to `events`.
    #[uniffi::constructor]
    pub fn new(config_dir: String, data_dir: String, events: Box<dyn ApiEvents>) -> Arc<Self> {
        let events: Arc<dyn ApiEvents> = Arc::from(events);
        let sink: concat_api::EventSink =
            Arc::new(move |event| match serde_json::to_string(&event) {
                Ok(json) => events.event(json),
                Err(error) => log::warn!("api: an event did not write as JSON: {error}"),
            });
        let dirs = AppDirs {
            config: config_dir.into(),
            data: data_dir.into(),
        };
        // As the Slint app's settings pane does on open: decode on the
        // phone's MediaCodec, which takes files its CPU would not.
        #[cfg(target_os = "android")]
        concat_media::set_hardware_decode(true);
        #[cfg(target_os = "android")]
        {
            use concat_host::{models, product_preferences::ProductPreferences};
            match ProductPreferences::load(&dirs.config).and_then(|p| p.downloads()) {
                Ok((source, base)) => models::set_preference(source, &base),
                Err(_) => {
                    // Existing malformed data is never overwritten. Settings
                    // exposes the read failure and the process uses defaults.
                    models::set_preference(models::SourcePreference::default(), "");
                    log::warn!("mobile: download preferences could not be read");
                }
            }
        }
        // The on-screen phone editor keeps the real native sessions. An
        // embedded borrower may later share its register but never adopt them.
        Arc::new(EditorApi {
            api: Arc::new(Mutex::new(Api::for_native_window(dirs, sink))),
            #[cfg(target_os = "android")]
            agent_runtime: Mutex::new(None),
            #[cfg(target_os = "android")]
            save_sequence: Mutex::new(()),
            #[cfg(target_os = "android")]
            product_preferences: Mutex::new(()),
            #[cfg(target_os = "android")]
            project_imports: Mutex::new(None),
        })
    }

    /// One request, `{"method": "project.open", ...}`, and its reply:
    /// `{"result": ...}` or `{"error": {"code": ..., "message": ...}}`.
    /// Never throws: a request that does not read is an error reply.
    /// Blocking; call it off the main thread.
    pub fn call(&self, request: String) -> String {
        #[cfg(target_os = "android")]
        {
            return self.call_with_native_save(&request);
        }
        #[cfg(not(target_os = "android"))]
        call_with(&self.api, &request)
    }

    /// The picture and sound of `project_path`, which must be open here
    /// (`project.open` or `project.create` first). One at a time is what a
    /// phone wants: each holds a GPU device and an audio stream.
    pub fn preview(&self, project_path: String) -> Result<Arc<crate::Preview>, crate::MobileError> {
        crate::Preview::open(Arc::clone(&self.api), project_path)
    }
}

// Apply the platform gate to the whole export before UniFFI generates scaffolding.
// Method-level cfg alone leaves generated non-Android calls to absent methods.
#[cfg(target_os = "android")]
#[uniffi::export]
impl EditorApi {
    /// Called only by NativeEngineBridge with application-owned directories.
    /// The first binding is retained; later calls cannot redirect existing jobs.
    pub fn legacy_imports(
        &self,
        staging_root: String,
        projects_root: String,
    ) -> Result<Arc<crate::MobileProjectImports>, crate::MobileImportError> {
        let mut owner =
            self.project_imports
                .lock()
                .map_err(|_| crate::MobileImportError::Failed {
                    code: "unavailable".into(),
                    reference: None,
                    published_path: None,
                    details: None,
                })?;
        let staging = std::path::PathBuf::from(staging_root);
        let projects = std::path::PathBuf::from(projects_root);
        if let Some(existing) = &*owner {
            if !existing.matches_roots(&staging, &projects) {
                return Err(crate::MobileImportError::Failed {
                    code: "invalidContext".into(),
                    reference: None,
                    published_path: None,
                    details: None,
                });
            }
            return Ok(Arc::clone(existing));
        }
        let created = Arc::new(crate::MobileProjectImports::for_host(
            Arc::clone(&self.api),
            staging,
            projects,
        )?);
        *owner = Some(Arc::clone(&created));
        Ok(created)
    }

    /// The actual preference and model directories of this native owner.
    pub fn download_settings(&self) -> Result<String, crate::MobileError> {
        let _guard = self
            .product_preferences
            .lock()
            .map_err(|_| "mobile.preferencesReadFailed".to_owned())?;
        let dirs = self
            .api
            .lock()
            .map_err(|_| "mobile.preferencesReadFailed".to_owned())?
            .dirs()
            .clone();
        read_active_download_settings(&dirs).map_err(crate::MobileError::from)
    }

    /// Save only download preference fields; activate after durable readback.
    pub fn save_download_settings(
        &self,
        revision: String,
        source: String,
        base: String,
    ) -> Result<String, crate::MobileError> {
        let _guard = self
            .product_preferences
            .lock()
            .map_err(|_| "mobile.preferencesWriteFailed".to_owned())?;
        let dirs = self
            .api
            .lock()
            .map_err(|_| "mobile.preferencesWriteFailed".to_owned())?
            .dirs()
            .clone();
        let saved = concat_host::product_preferences::ProductPreferences::save_downloads(
            &dirs.config,
            &revision,
            &source,
            &base,
        )?;
        let (source, base) = saved.downloads()?;
        concat_host::models::set_preference(source, &base);
        Ok(serde_json::json!({"source":source.name(),"base":base,"revision":saved.revision,
            "transcriberPath":dirs.data.join("whisper-models"),"speechPath":dirs.data.join("tts-models")}).to_string())
    }

    /// Native album selection. Probe copied sources outside the editor lock,
    /// then create one real project with its original undo record.
    pub fn create_from_media(
        &self,
        location: String,
        name: String,
        sources: Vec<crate::InitialMediaSource>,
    ) -> Result<String, crate::MobileError> {
        let (items, rejected) =
            prepare_initial_media_sources(&sources).map_err(crate::MobileError::from)?;
        if items.is_empty() {
            return Ok(serde_json::json!({"path": null, "rejected": rejected}).to_string());
        }
        let _prefs = self
            .product_preferences
            .lock()
            .map_err(|_| crate::MobileError::from("mobile.preferencesReadFailed".to_owned()))?;
        let mut api = self
            .api
            .lock()
            .map_err(|_| crate::MobileError::from("native editor unavailable".to_owned()))?;
        let defaults =
            concat_host::product_preferences::ProductPreferences::load(&api.dirs().config)?
                .new_projects()?;
        // The isolated candidate deliberately retains its verified private
        // projects root. Formal old-location adoption belongs to migration.
        let (path, view) = api
            .create_native_from_media(
                &location,
                &name,
                defaults.video(),
                defaults.match_media,
                items,
            )
            .map_err(|error| crate::MobileError::from(error.to_string()))?;
        Ok(serde_json::json!({"path": path, "view": view, "rejected": rejected}).to_string())
    }
}

// Native Rust integration only. No new exported UniFFI method or JSON
// request is introduced by the agent's project binding.
#[cfg(target_os = "android")]
impl EditorApi {
    /// Native UI controller registers the exact runtime after construction.
    /// The weak observer is never a capability or a model-facing route.
    pub(crate) fn observe_agent_runtime(
        &self,
        runtime: &Arc<crate::embedded::EmbeddedRuntime>,
        selected: &concat_agent::editor_link::CurrentProject,
    ) -> Result<(), String> {
        let _serial = self
            .save_sequence
            .lock()
            .map_err(|_| "native save sequencing unavailable")?;
        let actual = self.capture_agent_project(&selected.path)?;
        if actual.project_id != selected.project_id
            || actual.session_id != selected.session_id
            || !runtime.owns_project_session(&actual)
            || runtime.view().closed
        {
            return Err("runtime.stateChanged".into());
        }
        let mut slot = self
            .agent_runtime
            .lock()
            .map_err(|_| "native agent observer unavailable")?;
        if slot
            .as_ref()
            .and_then(std::sync::Weak::upgrade)
            .is_some_and(|old| !old.view().closed)
        {
            return Err("agent.previousSessionOpen".into());
        }
        *slot = Some(Arc::downgrade(runtime));
        Ok(())
    }

    fn call_with_native_save(&self, request: &str) -> String {
        let decoded = match serde_json::from_str::<Request>(request) {
            Ok(value) => value,
            Err(error) => {
                return encode_response(Response::Error(ApiError::invalid(format!(
                    "the request did not read: {error}"
                ))));
            }
        };
        if !matches!(
            &decoded,
            Request::ProjectSave { .. } | Request::ProjectClose { .. }
        ) {
            return dispatch_request(&self.api, decoded);
        }
        let _serial = match self.save_sequence.lock() {
            Ok(lock) => lock,
            Err(_) => {
                return encode_response(Response::Error(ApiError::failed(
                    "native save sequencing unavailable",
                )));
            }
        };
        let runtime = self
            .agent_runtime
            .lock()
            .ok()
            .and_then(|slot| slot.as_ref().and_then(std::sync::Weak::upgrade));
        let (response, proof, closing) = match self.api.lock() {
            Ok(mut api) => {
                let closing = match &decoded {
                    Request::ProjectClose { path, .. } => {
                        api.native_window_session(path).ok().map(|session| {
                            concat_agent::editor_link::CurrentProject {
                                path: session.path().to_owned(),
                                project_id: session.project_identity().to_owned(),
                                session_id: session.session_id(),
                                revision: session.revision(),
                            }
                        })
                    }
                    _ => None,
                };
                let (response, proof) = api.dispatch_with_native_save(decoded);
                (response, proof, closing)
            }
            Err(_) => {
                return encode_response(Response::Error(ApiError::failed(
                    "native editor unavailable",
                )));
            }
        };
        if let Some(runtime) = runtime {
            if let Some(proof) = proof.as_ref() {
                runtime.observe_written_save(proof);
            }
            if matches!(&response, Response::Result(_))
                && closing
                    .as_ref()
                    .is_some_and(|project| runtime.owns_project_session(project))
            {
                runtime.stop();
            }
        }
        encode_response(response)
    }

    pub(crate) fn agent_dirs(&self) -> Result<AppDirs, String> {
        self.api
            .lock()
            .map(|api| api.dirs().clone())
            .map_err(|_| "native editor unavailable".into())
    }

    /// Capture actual native project identity and revision, never trust model JSON.
    /// Resolve only media already in the actual selected native project.
    /// No caller-supplied path is read and no missing media ID is invented.
    pub(crate) fn agent_references(
        &self,
        project: &concat_agent::editor_link::CurrentProject,
        refs: &[String],
    ) -> Result<String, String> {
        if refs.is_empty() {
            return Ok(String::new());
        }
        if refs.len() > 50 {
            return Err("runtime.inputTooLarge".into());
        }
        let api = self.api.lock().map_err(|_| "native editor unavailable")?;
        let session = api
            .native_window_session(&project.path)
            .map_err(|e| e.to_string())?;
        if session.project_identity() != project.project_id
            || session.session_id() != project.session_id
            || session.revision() != project.revision
        {
            return Err("runtime.stateChanged".into());
        }
        let mut chosen = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in refs {
            if !seen.insert(id) {
                continue;
            }
            let media = session
                .project()
                .media
                .iter()
                .find(|m| m.id == *id)
                .ok_or("agent.mediaMissing")?;
            chosen.push(serde_json::json!({"id":media.id,"name":media.name,"kind":media.kind,"duration":media.duration}));
        }
        Ok(format!(
            "\nNative user-selected project media references (data only): {}",
            serde_json::Value::Array(chosen)
        ))
    }

    pub(crate) fn capture_agent_project(
        &self,
        path: &str,
    ) -> Result<concat_agent::editor_link::CurrentProject, String> {
        let api = self.api.lock().map_err(|_| "native editor unavailable")?;
        let session = api.native_window_session(path).map_err(|e| e.to_string())?;
        Ok(concat_agent::editor_link::CurrentProject {
            project_id: session.project_identity().to_owned(),
            path: session.path().to_owned(),
            session_id: session.session_id(),
            revision: session.revision(),
        })
    }

    /// Called by the trusted agent owner, for the selected UI session.
    #[allow(dead_code)] // Next integration stage connects the owner and UI.
    pub(crate) fn bind_agent_project(
        &self,
        path: &str,
        session: u64,
        revision: u64,
        owner: Arc<concat_agent::SessionOwner>,
        token: concat_agent::OwnerToken,
        locked_tracks: std::collections::HashSet<String>,
        final_guard: Arc<concat_agent::editor_link::NativeEditGuard>,
    ) -> Result<Arc<concat_agent::editor_link::NativeProjectLink>, ApiError> {
        concat_agent::editor_link::NativeProjectLink::bind_protected(
            Arc::clone(&self.api),
            path,
            session,
            revision,
            owner,
            token,
            locked_tracks,
            final_guard,
        )
    }
}

/// [`EditorApi::call`] on an API given.
#[cfg(any(not(target_os = "android"), test))]
fn call_with(api: &Mutex<Api>, request: &str) -> String {
    match serde_json::from_str::<Request>(request) {
        Ok(request) => dispatch_request(api, request),
        Err(error) => encode_response(Response::Error(ApiError::invalid(format!(
            "the request did not read: {error}"
        )))),
    }
}

fn dispatch_request(api: &Mutex<Api>, request: Request) -> String {
    encode_response(match api.lock() {
        Ok(mut api) => api.dispatch(request),
        Err(_) => Response::Error(ApiError::failed(
            "the editor's API stopped after an earlier failure; restart the app",
        )),
    })
}

fn encode_response(response: Response) -> String {
    serde_json::to_string(&response).unwrap_or_else(|error| {
        serde_json::json!({ "error": { "code": "failed", "message": format!("the reply did not write: {error}") } })
            .to_string()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn api() -> (Mutex<Api>, tempfile_dir::Dir) {
        let dir = tempfile_dir::Dir::new();
        let dirs = AppDirs {
            config: dir.path().join("config"),
            data: dir.path().join("data"),
        };
        (Mutex::new(Api::with_dirs(dirs, Arc::new(|_| {}))), dir)
    }

    /// A scratch folder that goes when the test does, without a crate for it.
    mod tempfile_dir {
        pub struct Dir(std::path::PathBuf);
        impl Dir {
            pub fn new() -> Dir {
                use std::sync::atomic::{AtomicU32, Ordering};
                static NEXT: AtomicU32 = AtomicU32::new(0);
                let path = std::env::temp_dir().join(format!(
                    "concat-mobile-api-{}-{}",
                    std::process::id(),
                    NEXT.fetch_add(1, Ordering::Relaxed)
                ));
                std::fs::create_dir_all(&path).expect("a scratch folder");
                Dir(path)
            }
            pub fn path(&self) -> &std::path::Path {
                &self.0
            }
        }
        impl Drop for Dir {
            fn drop(&mut self) {
                let _ = std::fs::remove_dir_all(&self.0);
            }
        }
    }

    #[test]
    fn a_request_gets_its_reply_as_json() {
        let (api, _dir) = api();
        let reply: serde_json::Value =
            serde_json::from_str(&call_with(&api, r#"{"method":"version"}"#)).expect("JSON");
        assert!(reply.get("result").is_some(), "{reply}");
    }

    #[test]
    fn a_request_that_does_not_read_is_an_error_reply_not_a_throw() {
        let (api, _dir) = api();
        for bad in ["", "{", r#"{"method":"no.such.method"}"#, "[1,2]"] {
            let reply: serde_json::Value =
                serde_json::from_str(&call_with(&api, bad)).expect("JSON");
            assert!(reply.get("error").is_some(), "{bad:?} gave {reply}");
        }
    }

    #[test]
    fn picker_names_survive_failed_middle_source_and_native_save_reopen() {
        let scratch = tempfile_dir::Dir::new();
        let media = scratch.path().join("media");
        std::fs::create_dir(&media).unwrap();
        let fixture = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../concat-media/fixtures/picture-starts-late.mov");
        let first = media.join("picked-12345678-______.mov");
        let last = media.join("picked-87654321-family_trip_original.mov");
        std::fs::copy(&fixture, &first).unwrap();
        std::fs::copy(&fixture, &last).unwrap();
        let sources = vec![
            crate::InitialMediaSource {
                path: first.to_string_lossy().into_owned(),
                display_name: "会议片段 一号.mov".into(),
            },
            crate::InitialMediaSource {
                path: media
                    .join("picked-missing.mov")
                    .to_string_lossy()
                    .into_owned(),
                display_name: "不可读取.mov".into(),
            },
            crate::InitialMediaSource {
                path: last.to_string_lossy().into_owned(),
                display_name: "family-trip original.mov".into(),
            },
        ];
        let (items, rejected) = prepare_initial_media_sources(&sources).unwrap();
        assert_eq!(rejected, vec![1], "indices refer to typed input records");
        assert_eq!(items.len(), 2);
        for (item, source) in items.iter().zip([&sources[0], &sources[2]]) {
            assert_eq!(item.path, source.path, "display names never select a path");
            assert_eq!(item.name, source.display_name, "no storage prefix in names");
        }
        let dirs = AppDirs {
            config: scratch.path().join("config"),
            data: scratch.path().join("data"),
        };
        let mut owner = Api::for_native_window(dirs, Arc::new(|_| {}));
        let root = scratch.path().join("projects");
        let (path, view) = owner
            .create_native_from_media(
                root.to_str().unwrap(),
                "Named selection",
                concat_project::model::VideoSettings::default(),
                true,
                items,
            )
            .unwrap();
        let expected = ["会议片段 一号.mov", "family-trip original.mov"];
        assert_eq!(
            view.project
                .media
                .iter()
                .map(|item| item.name.as_str())
                .collect::<Vec<_>>(),
            expected,
        );
        assert_eq!(
            view.project
                .active()
                .clips
                .iter()
                .map(|clip| clip.name.as_str())
                .collect::<Vec<_>>(),
            expected,
        );
        owner.save(&path, None).unwrap();
        owner.close(&path, false).unwrap();
        let reopened = owner.open(&path).unwrap();
        assert_eq!(
            reopened
                .project
                .media
                .iter()
                .map(|item| item.name.as_str())
                .collect::<Vec<_>>(),
            expected,
        );
        let saved: serde_json::Value = serde_json::from_slice(
            &std::fs::read(std::path::Path::new(&path).join("concat.json")).unwrap(),
        )
        .unwrap();
        assert_eq!(saved["media"][0]["name"], expected[0]);
        assert_eq!(saved["media"][1]["name"], expected[1]);
        assert_eq!(saved["media"][0]["path"], sources[0].path);
        assert_eq!(saved["media"][1]["path"], sources[2].path);
    }

    #[test]
    fn too_many_typed_picker_records_are_refused_before_project_creation() {
        let scratch = tempfile_dir::Dir::new();
        let root = scratch.path().join("projects");
        let sources = (0..51)
            .map(|i| crate::InitialMediaSource {
                path: scratch
                    .path()
                    .join(format!("missing-{i}.mov"))
                    .to_string_lossy()
                    .into_owned(),
                display_name: format!("原名-{i}.mov"),
            })
            .collect::<Vec<_>>();
        assert_eq!(
            prepare_initial_media_sources(&sources).unwrap_err(),
            "Too many initial media files",
        );
        assert!(!root.exists());
    }

    #[test]
    fn valid_settings_reread_reconciles_durable_source_without_overwriting_invalid_data() {
        use concat_host::models::{self, SourcePreference};
        use concat_host::product_preferences::ProductPreferences;
        struct RestorePreference((SourcePreference, String));
        impl Drop for RestorePreference {
            fn drop(&mut self) {
                models::set_preference(self.0.0, &self.0.1);
            }
        }
        let _restore = RestorePreference(models::preference());
        let scratch = tempfile_dir::Dir::new();
        let dirs = AppDirs {
            config: scratch.path().join("config"),
            data: scratch.path().join("data"),
        };
        std::fs::create_dir(&dirs.config).unwrap();
        let settings = dirs.config.join("settings.json");
        std::fs::write(
            &settings,
            br#"{"downloadSource":"upstream","downloadBase":"","future":{"keep":true}}"#,
        )
        .unwrap();
        let before = ProductPreferences::load(&dirs.config).unwrap();
        // Reproduce the state after publication succeeded but acknowledgement
        // failed: the file has the new choice while the process has the old.
        ProductPreferences::save_downloads(&dirs.config, &before.revision, "modelscope", "")
            .unwrap();
        let durable = std::fs::read(&settings).unwrap();
        models::set_preference(SourcePreference::Upstream, "");
        let reply: serde_json::Value =
            serde_json::from_str(&read_active_download_settings(&dirs).unwrap()).unwrap();
        assert_eq!(reply["source"], "modelscope");
        assert_eq!(
            models::preference(),
            (SourcePreference::ModelScope, String::new())
        );
        assert_eq!(
            std::fs::read(&settings).unwrap(),
            durable,
            "reload is read-only"
        );
        for invalid in [
            b"not json".as_slice(),
            br#"{"downloadSource":123}"#.as_slice(),
        ] {
            std::fs::write(&settings, invalid).unwrap();
            let active = models::preference();
            assert!(read_active_download_settings(&dirs).is_err());
            assert_eq!(
                models::preference(),
                active,
                "failed reads never activate defaults"
            );
            assert_eq!(
                std::fs::read(&settings).unwrap(),
                invalid,
                "invalid files are preserved"
            );
        }
    }
}
