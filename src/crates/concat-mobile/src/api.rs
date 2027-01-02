// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The editor's whole API, for the native phone app, through one call.
//!
//! The phone app edits through the same API an AI agent does over MCP and a
//! script does over the CLI: `concat_api`'s requests, as JSON, one call
//! each, and its events - an export's progress, a cutout's - as JSON on a
//! callback. So a phone feature is an API method first, and every one the
//! app gains an agent gains too. Nothing here knows what a request means.
//!
//! One thing differs from the API's own replies: where one carries an
//! editor view, its `project` is the phone's view of the edit
//! ([`crate::view`]), made from the open session's document, not the
//! document's file. The app reads the edit in that one shape and never
//! the file format.
//!
//! The picture and the sound stay where they were, on [`crate::Engine`]:
//! the Surface it draws on and the clock it plays to are not requests.

use std::sync::{Arc, Mutex};

use concat_api::{Api, ApiError, AppDirs, Reply, Request, Response};
#[cfg(any(target_os = "android", test))]
use serde_json::Value;

#[cfg(target_os = "android")]
#[path = "generation.rs"]
mod generation;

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
) -> Result<(Vec<concat_doc::model::Media>, Vec<usize>), String> {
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
            generation::clean_inputs(&dirs.data);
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
                defaults.frame(),
                defaults.match_media,
                items,
            )
            .map_err(|error| crate::MobileError::from(error.to_string()))?;
        // The phone receives the same native projection as ordinary edit
        // replies, not the storage representation of the document.
        let document = api
            .native_window_session(&path)
            .map_err(|error| crate::MobileError::from(error.to_string()))?
            .document();
        let projected = crate::view::reply(&view, &document);
        let view = projected
            .get("result")
            .ok_or_else(|| crate::MobileError::from("Native picker view is missing.".to_owned()))?;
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

    // Local-only operations of the native library. They do not enter the shared
    // project/agent request surface or hold the editor mutex during decoding.
    fn material_job(&self, value: serde_json::Value) -> Result<serde_json::Value, String> {
        use concat_footage::material::{self, Job, Request as Analysis};
        static RUNNING: Mutex<Option<(String, Arc<Job>)>> = Mutex::new(None);
        let id = value["task"]
            .as_str()
            .filter(|id| !id.is_empty() && id.len() <= 80)
            .ok_or("缺少任务编号")?
            .to_owned();
        match value["action"].as_str() {
            Some("search") => {
                let sources: Vec<material::Source> =
                    serde_json::from_value(value["sources"].clone()).map_err(|_| "素材清单无效")?;
                let hits = material::search(
                    &self.agent_dirs()?,
                    &sources,
                    value["text"].as_str().unwrap_or_default(),
                );
                return Ok(serde_json::json!({"hits":hits}));
            }
            Some("references") => {
                let files: Vec<String> =
                    serde_json::from_value(value["files"].clone()).map_err(|_| "原片清单无效")?;
                let projects: Vec<String> = serde_json::from_value(value["projects"].clone())
                    .map_err(|_| "工程清单无效")?;
                let root = std::path::Path::new(value["root"].as_str().ok_or("缺少工程目录")?);
                return Ok(
                    serde_json::json!({"projects":material::references(root,&projects,&files)?}),
                );
            }
            Some("bind") => {
                material::bind(
                    &self.agent_dirs()?,
                    std::path::Path::new(value["path"].as_str().ok_or("缺少原片")?),
                    value["work"].as_str().ok_or("缺少作品")?,
                    value["project"].as_str().ok_or("缺少工程")?,
                )?;
                return Ok(serde_json::json!({}));
            }
            _ => {}
        }
        let mut req: Analysis = serde_json::from_value(value).map_err(|_| "素材请求无效")?;
        let job = Arc::new(Job::default());
        {
            let mut slot = RUNNING.lock().map_err(|_| "分析不可用")?;
            if req.action == "cancel" {
                if let Some((token, running)) = slot.as_ref()
                    && token == &id
                {
                    running.cancel();
                }
                return Ok(serde_json::json!({}));
            }
            if slot.is_some() {
                return Err("另一个素材正在分析，请稍后重试".into());
            }
            *slot = Some((id, job.clone()));
        }
        let answer = self.agent_dirs().and_then(|dirs| {
            let export = req.action == "mp4";
            if export {
                req.action = "read".into();
            }
            let result = job.run(&dirs, &req, |_| {})?;
            if export {
                let temp = dirs.data.join("material-exports").join(format!(
                    "{}-{}",
                    std::process::id(),
                    std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .unwrap_or_default()
                        .as_nanos()
                ));
                let path = job.export_clip(&req, &result, req.index, &temp, 1, |_| {});
                if path.is_err() {
                    let _ = std::fs::remove_dir(&temp);
                }
                return Ok(serde_json::json!({"file":path?}));
            }
            serde_json::to_value(result).map_err(|_| "无法读取分析结果".to_owned())
        });
        *RUNNING.lock().map_err(|_| "分析不可用")? = None;
        answer
    }

    fn call_with_native_save(&self, request: &str) -> String {
        // This pass is offline. The subsequent provider request accepts
        // short windows only, never this local planning payload.
        if request.contains("captions.linePlan")
            && let Ok(value) = serde_json::from_str::<Value>(request)
            && value["method"] == "captions.linePlan"
        {
            let plans = (|| {
                let cap = value.get("cap")?.as_u64()?.clamp(6, 24) as usize;
                let cues: Vec<(String, String, bool)> =
                    serde_json::from_value(value.get("cues")?.clone()).ok()?;
                Some(concat_host::captions::caption_review_plan(&cues, cap))
            })();
            return serde_json::json!({"result":plans.unwrap_or_default()}).to_string();
        }
        // Native UI only. No editor mutex, project access or agent tools are
        // needed for a batch of optional subtitle boundary suggestions.
        if (request.contains("captions.modelReady") || request.contains("captions.boundaries"))
            && let Ok(value) = serde_json::from_str::<Value>(request)
            && let Some(method @ ("captions.modelReady" | "captions.boundaries")) =
                value["method"].as_str()
        {
            let result = (|| {
                let _lease = crate::mobile_assistant::reserve_model_settings().ok()?;
                let dirs = AppDirs::locate().ok()?;
                let store = concat_agent::configuration::ConfigurationStore::new(
                    dirs.config.join("bk-cat").join("model-settings"),
                );
                if method == "captions.modelReady" {
                    let vault = concat_agent::credentials::platform_store().ok()?;
                    return Some(Value::Bool(
                        concat_agent::network::catalogue::caption_model_ready(
                            &store,
                            vault.as_ref(),
                        ),
                    ));
                }
                let windows: Vec<(String, String)> =
                    serde_json::from_value(value.get("windows")?.clone()).ok()?;
                let offsets =
                    concat_agent::network::catalogue::suggest_caption_breaks(&store, &windows)?;
                Some(serde_json::json!(offsets))
            })();
            return serde_json::json!({"result":result.unwrap_or(Value::Bool(false))}).to_string();
        }
        if request.contains("generation.snapshot")
            && let Ok(value) = serde_json::from_str::<Value>(request)
            && value["method"] == "generation.snapshot"
        {
            return match generation::snapshot(&self.api, &value) {
                Ok(result) => serde_json::json!({"result":result}).to_string(),
                Err(msg) => encode_response(Response::Error(ApiError::failed(msg))),
            };
        }
        if request.contains("material.analyze")
            && let Ok(value) = serde_json::from_str::<serde_json::Value>(request)
            && value["method"] == "material.analyze"
        {
            return match self.material_job(value) {
                Ok(result) => serde_json::json!({"result":result}).to_string(),
                Err(msg) => encode_response(Response::Error(ApiError::failed(msg))),
            };
        }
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
        let document = session.document();
        let mut chosen = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in refs {
            if !seen.insert(id) {
                continue;
            }
            let media_id = id
                .parse::<concat_doc::model::MediaId>()
                .map_err(|_| "agent.mediaMissing")?;
            let media = document.media.get(media_id).ok_or("agent.mediaMissing")?;
            use concat_doc::model::MediaKind;
            let kind = match media.kind {
                MediaKind::Video => "video",
                MediaKind::Audio => "audio",
                MediaKind::Image => "image",
                MediaKind::Unknown(_) => return Err("agent.mediaMissing".into()),
            };
            let duration = media.length.map(|len| len.dur().display_seconds());
            chosen.push(
                serde_json::json!({"id":id,"name":media.name,"kind":kind,"duration":duration}),
            );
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
    let lock = || {
        api.lock().map_err(|_| {
            ApiError::failed("the editor's API stopped after an earlier failure; restart the app")
        })
    };
    // The timeline is already visible while Preview::open needs the editor.
    // File decoding, PNG compression and peak extraction must not own that lock.
    let response = match request {
        Request::MediaFilmstrip {
            file,
            from,
            to,
            count,
            height,
        } => concat_api::filmstrip(&file, from, to, count, height, true)
            .map(Reply::Picture)
            .into(),
        Request::MediaPeaks {
            path,
            file,
            stream,
            per_second,
        } => {
            let project = path
                .as_deref()
                .map(|path| Ok(lock()?.open_session(path)?.path().to_owned()))
                .transpose();
            project
                .and_then(|project| {
                    concat_api::peaks(&file, stream, project.as_deref(), per_second)
                })
                .map(Reply::Peaks)
                .into()
        }
        other => match lock() {
            Ok(mut api) => api.dispatch(other),
            Err(error) => Response::Error(error),
        },
    };
    encode_response(response)
}

fn encode_response(response: Response) -> String {
    // Project the exact snapshot returned by the dispatcher. Reopening or
    // rereading a session here could attach a newer document to an older revision.
    if let Response::Result(Reply::View(view)) = &response {
        return match view.document() {
            Ok(document) => crate::view::reply(view, &document).to_string(),
            Err(why) => encode_response(crate::view::unread(why)),
        };
    }
    serde_json::to_string(&response).unwrap_or_else(|error| {
        serde_json::json!({ "error": { "code": "failed", "message": format!("the reply did not write: {error}") } })
            .to_string()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn api() -> (Mutex<Api>, tempfile_dir::Dir) {
        api_with(Arc::new(|_| {}))
    }

    fn api_with(events: concat_api::EventSink) -> (Mutex<Api>, tempfile_dir::Dir) {
        let dir = tempfile_dir::Dir::new();
        let dirs = AppDirs {
            config: dir.path().join("config"),
            data: dir.path().join("data"),
        };
        (Mutex::new(Api::with_dirs(dirs, events)), dir)
    }

    #[test]
    fn timeline_decode_does_not_queue_behind_the_editor_lock() {
        let (api, dir) = api();
        let missing = dir.path().join("missing.mp4");
        let guard = api.lock().unwrap();
        std::thread::scope(|scope| {
            let (tx, rx) = std::sync::mpsc::channel();
            let editor = &api;
            scope.spawn(move || {
                for request in [
                    json!({"method":"media.filmstrip","file":missing,"from":0.0,"to":0.0,"count":1,"height":64}),
                    json!({"method":"media.peaks","file":missing,"path":null,"perSecond":20}),
                ] {
                    let decoded: Request = serde_json::from_value(request).unwrap();
                    let reply = dispatch_request(editor, decoded);
                    assert!(serde_json::from_str::<Value>(&reply).unwrap().get("error").is_some());
                }
                let _ = tx.send(());
            });
            let finished = rx.recv_timeout(std::time::Duration::from_secs(5));
            drop(guard);
            finished.expect("standalone media requests must not take the editor lock");
        });
    }

    /// One request as the app sends it, and the result it gets; a refusal
    /// fails the test.
    fn result(api: &Mutex<Api>, request: Value) -> Value {
        let reply: Value =
            serde_json::from_str(&call_with(api, &request.to_string())).expect("JSON");
        assert!(reply.get("error").is_none(), "{request} gave {reply}");
        reply["result"].clone()
    }

    fn edit(api: &Mutex<Api>, path: &str, command: Value) -> Value {
        result(
            api,
            json!({ "method": "edit.apply", "path": path, "command": command }),
        )
    }

    /// Makes a project as the app does, using the published path from the reply.
    fn create(api: &Mutex<Api>, dir: &tempfile_dir::Dir) -> (Value, String) {
        let created = result(
            api,
            json!({
                "method": "project.create",
                "location": dir.path(),
                "name": "Phone",
                "video": { "width": 1080, "height": 1920, "rateNum": 30, "rateDen": 1 },
            }),
        );
        let path = created["createdPath"]
            .as_str()
            .expect("published folder")
            .to_owned();
        (created, path)
    }

    /// The timeline the app shows: the one `activeTimelineId` names.
    fn showing(view: &Value) -> &Value {
        let active = &view["project"]["activeTimelineId"];
        view["project"]["timelines"]
            .as_array()
            .and_then(|all| all.iter().find(|timeline| &timeline["id"] == active))
            .expect("the timeline showing is listed")
    }

    fn clips<'a>(view: &'a Value, kind: &str) -> Vec<&'a Value> {
        let mut found: Vec<&Value> = showing(view)["clips"]
            .as_array()
            .expect("clips")
            .iter()
            .filter(|clip| clip["kind"] == kind)
            .collect();
        let start = |clip: &Value| clip["start"].as_f64().unwrap_or(f64::NAN);
        found.sort_by(|a, b| start(a).total_cmp(&start(b)));
        found
    }

    fn id(value: &Value) -> String {
        value.as_str().expect("an id is a string").to_owned()
    }

    fn near(value: &Value, expected: f64) -> bool {
        value.as_f64().is_some_and(|v| (v - expected).abs() < 1e-6)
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
                concat_doc::model::Frame::hd(),
                true,
                items,
            )
            .unwrap();
        let expected = ["会议片段 一号.mov", "family-trip original.mov"];
        let document = view.document().unwrap();
        let projected = crate::view::project(&document);
        assert_eq!(
            projected["media"]
                .as_array()
                .unwrap()
                .iter()
                .map(|item| item["name"].as_str().unwrap())
                .collect::<Vec<_>>(),
            expected
        );
        let active = projected["activeTimelineId"].as_str().unwrap();
        let timeline = projected["timelines"]
            .as_array()
            .unwrap()
            .iter()
            .find(|timeline| timeline["id"].as_str() == Some(active))
            .unwrap();
        assert_eq!(
            timeline["clips"]
                .as_array()
                .unwrap()
                .iter()
                .map(|clip| clip["name"].as_str().unwrap())
                .collect::<Vec<_>>(),
            expected
        );
        owner.save(&path, None).unwrap();
        owner.close(&path, false).unwrap();
        let reopened = owner.open(&path).unwrap();
        let document = reopened.document().unwrap();
        let projected = crate::view::project(&document);
        assert_eq!(
            projected["media"]
                .as_array()
                .unwrap()
                .iter()
                .map(|item| item["name"].as_str().unwrap())
                .collect::<Vec<_>>(),
            expected
        );
        let bytes = std::fs::read(std::path::Path::new(&path).join("project.concat")).unwrap();
        let saved = concat_doc::file::read(&bytes).unwrap().document;
        let saved = crate::view::project(&saved);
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

    /// An edit with one of every kind of clip the phone shows, made
    /// through the requests the app sends: a video cut at twice the speed
    /// and trimmed, a second cut after it with a transition over the cut,
    /// the first one's sound detached, a title with words styled apart, a
    /// shape, a layer, a caption lane, effects and filters with keys, a
    /// mask, a crop, an animation, a cover, and a second timeline.
    fn everything(api: &Mutex<Api>, path: &str) -> Value {
        let media = id(&edit(
            api,
            path,
            json!({ "op": "addMedia", "item": {
                "path": "/footage/a.mp4", "name": "a.mp4", "duration": 10.0, "kind": "video",
                "width": 1920, "height": 1080, "frameRateFraction": "30/1", "hasAudio": true,
            }}),
        )["createdId"]);
        let view = edit(
            api,
            path,
            json!({ "op": "addClipsInSequence", "mediaIds": [media, media], "start": 0.0 }),
        );
        let cuts = clips(&view, "video");
        let (first, second) = (id(&cuts[0]["id"]), id(&cuts[1]["id"]));
        edit(
            api,
            path,
            json!({ "op": "setClipSpeed", "clipId": first, "speed": 2.0, "ripple": true }),
        );
        edit(
            api,
            path,
            json!({ "op": "trimClip", "clipId": first, "edge": "start", "delta": 0.5, "ripple": false }),
        );
        edit(
            api,
            path,
            json!({ "op": "setClipKey", "clipId": first, "property": "scale", "at": 0.5, "value": 1.5 }),
        );
        edit(
            api,
            path,
            json!({ "op": "updateClip", "clipId": first, "patch": {
                "videoEffects": [{ "id": "concat.warm", "params": { "amount": 0.5 },
                    "keys": { "amount": [{ "at": 0.0, "value": 0.0 }, { "at": 1.0, "value": 1.0 }] } }],
                "filters": [{ "id": "concat.echo", "params": { "mix": 0.3 }, "enabled": false }],
                "masks": [{ "name": "Heart", "source": { "kind": "shape", "shape": "heart", "width": 0.5, "height": 0.4 },
                    "feather": 0.2, "invert": true,
                    "keys": { "x": [{ "at": 0.0, "value": 0.0 }, { "at": 0.5, "value": 0.1 }] } }],
                "crop": { "left": 0.1, "top": 0.0, "right": 0.2, "bottom": 0.05 },
                "motion": { "in": { "kind": "fade", "seconds": 0.4 }, "loop": { "kind": "pulse", "seconds": 1.0, "amount": 0.5 } },
                "volume": 0.5, "fadeIn": 0.25, "flipH": true, "opacity": 0.8,
            }}),
        );
        edit(api, path, json!({ "op": "detachAudio", "clipId": first }));
        let now = result(api, json!({ "method": "project.get", "path": path }));
        let cut = clips(&now, "video")[1]["start"].as_f64().expect("a start");
        edit(
            api,
            path,
            json!({ "op": "addTransitionClip", "start": cut - 0.5, "transitionId": "concat.dissolve",
                "name": "Dissolve", "duration": 1.0 }),
        );
        edit(
            api,
            path,
            json!({ "op": "addTextClip", "start": 0.0, "duration": 2.0, "above": true, "style": {
                "content": "Hello world", "fontSize": 0.08, "color": "#ff0000",
                "runs": [{ "start": 6, "end": 11, "color": "#00ff00", "italic": true }],
            }}),
        );
        edit(
            api,
            path,
            json!({ "op": "addShapeClip", "start": 6.0, "duration": 1.0, "name": "Star", "above": true,
                "style": { "kind": "star" } }),
        );
        edit(
            api,
            path,
            json!({ "op": "addLayerClip", "start": 6.0, "duration": 1.0, "effectId": "concat.glow", "name": "Glow" }),
        );
        edit(
            api,
            path,
            json!({ "op": "placeCaptions", "look": { "style": { "fontSize": 0.06, "color": "#ffff00" }, "offsetY": 0.3 },
                "cues": [{ "start": 8.0, "duration": 1.0, "text": "Hi" }] }),
        );
        let view = edit(
            api,
            path,
            json!({ "op": "setCover", "cover": { "kind": "frame", "time": 1.5 } }),
        );
        // A second timeline, then the first shown again.
        let first_timeline = id(&view["project"]["activeTimelineId"]);
        edit(api, path, json!({ "op": "addTimeline" }));
        let view = edit(
            api,
            path,
            json!({ "op": "selectTimeline", "timelineId": first_timeline }),
        );
        assert_eq!(view["project"]["activeTimelineId"], json!(first_timeline));
        assert_eq!(id(&cuts[0]["id"]), first);
        assert_eq!(id(&cuts[1]["id"]), second);
        view
    }

    #[test]
    fn the_phone_reads_every_kind_of_clip_in_its_own_names_and_units() {
        let (api, dir) = api();
        let (_, path) = create(&api, &dir);
        let view = everything(&api, &path);
        let project = &view["project"];
        assert!(
            view.get("settings").is_some() && view["canUndo"] == true,
            "{view}"
        );

        // The timelines: both listed, only the one showing with its lanes.
        let timelines = project["timelines"].as_array().expect("timelines");
        assert_eq!(timelines.len(), 2);
        let other = timelines
            .iter()
            .find(|timeline| timeline["id"] != project["activeTimelineId"])
            .expect("the other timeline");
        assert!(
            other.get("clips").is_none() && other.get("tracks").is_none(),
            "{other}"
        );
        let timeline = showing(&view);
        assert_eq!(
            (&timeline["video"]["width"], &timeline["video"]["height"]),
            (&json!(1080), &json!(1920)),
            "the frame the project was made with"
        );
        assert_eq!(
            (&timeline["video"]["rateNum"], &timeline["video"]["rateDen"]),
            (&json!(30), &json!(1))
        );

        // The bin.
        let media = &project["media"][0];
        assert_eq!(media["path"], "/footage/a.mp4");
        assert_eq!(media["kind"], "video");
        assert!(near(&media["duration"], 10.0));
        assert_eq!(
            (&media["width"], &media["height"]),
            (&json!(1920), &json!(1080))
        );
        assert_eq!(project["cover"], json!({ "kind": "frame", "time": 1.5 }));

        // The video cut: twice the speed, its head trimmed half a second.
        let cut = clips(&view, "video")[0];
        assert_eq!(cut["mediaId"], media["id"]);
        assert_eq!(cut["name"], "a.mp4");
        assert!(near(&cut["speed"], 2.0), "{cut}");
        assert!(near(&cut["start"], 0.5), "{cut}");
        assert!(near(&cut["duration"], 4.5), "{cut}");
        assert!(near(&cut["sourceStart"], 1.0), "{cut}");
        assert!(
            near(&cut["volume"], 0.5) && near(&cut["opacity"], 0.8),
            "{cut}"
        );
        assert!(
            near(&cut["fadeIn"], 0.25) && near(&cut["fadeOut"], 0.0),
            "{cut}"
        );
        // Its sound plays from the clip detached from it.
        assert_eq!((&cut["flipH"], &cut["muted"]), (&json!(true), &json!(true)));
        assert!(
            near(&cut["scale"], 1.0) && near(&cut["offsetX"], 0.0),
            "{cut}"
        );
        assert_eq!(
            cut["keys"],
            json!([{ "property": "scale", "at": 0.5, "value": 1.5, "ease": [0.0, 0.0, 1.0, 1.0] }])
        );
        assert_eq!(
            cut["videoEffects"],
            json!([{ "id": "concat.warm", "params": { "amount": 0.5 }, "enabled": true,
                "keys": { "amount": [
                    { "at": 0.0, "value": 0.0, "ease": [0.0, 0.0, 1.0, 1.0] },
                    { "at": 1.0, "value": 1.0, "ease": [0.0, 0.0, 1.0, 1.0] } ] } }])
        );
        // Its sound chain went with its sound.
        assert_eq!(cut["filters"], json!([]));
        let mask = &cut["masks"][0];
        assert!(
            mask["id"].as_str().is_some_and(|id| !id.is_empty()),
            "{mask}"
        );
        assert_eq!(mask["source"]["kind"], "shape");
        assert_eq!(mask["source"]["shape"], "heart");
        assert_eq!(
            (&mask["invert"], &mask["name"]),
            (&json!(true), &json!("Heart"))
        );
        assert!(near(&mask["feather"], 0.2) && near(&mask["source"]["width"], 0.5));
        assert!(near(&mask["keys"]["x"][1]["at"], 0.5), "{mask}");
        assert_eq!(
            cut["crop"],
            json!({ "left": 0.1, "top": 0.0, "right": 0.2, "bottom": 0.05 })
        );
        assert_eq!(
            cut["motion"]["in"],
            json!({ "kind": "fade", "seconds": 0.4 })
        );
        assert_eq!(
            cut["motion"]["loop"],
            json!({ "kind": "pulse", "seconds": 1.0, "amount": 0.5 })
        );
        assert!(cut["motion"]["out"].is_null(), "{cut}");
        let second = clips(&view, "video")[1];
        assert!(
            second.get("crop").is_none() && second.get("motion").is_none(),
            "{second}"
        );
        assert_eq!(second["masks"], json!([]));

        // The sound detached from it, on a lane of its own.
        let sound = clips(&view, "audio")[0];
        assert_eq!(sound["mediaId"], media["id"]);
        assert_ne!(sound["trackId"], cut["trackId"]);
        assert!(
            near(&sound["start"], 0.5) && near(&sound["sourceStart"], 1.0),
            "{sound}"
        );
        assert!(
            near(&sound["speed"], 2.0) && near(&sound["volume"], 0.5),
            "{sound}"
        );
        assert_eq!(sound["muted"], false);
        assert_eq!(
            sound["filters"],
            json!([{ "id": "concat.echo", "params": { "mix": 0.3 }, "enabled": false, "keys": {} }])
        );

        // The transition over the cut between the two.
        let transition = clips(&view, "transition")[0];
        assert_eq!(transition["name"], "Dissolve");
        assert!(near(&transition["duration"], 1.0), "{transition}");
        assert_eq!(transition["videoEffects"][0]["id"], "concat.dissolve");
        assert!(transition.get("mediaId").is_none(), "{transition}");

        // The title, its last word styled apart.
        let title = clips(&view, "text")
            .into_iter()
            .find(|clip| clip["text"]["content"] == "Hello world")
            .expect("the title");
        assert_eq!(title["text"]["color"], "#ff0000");
        assert!(near(&title["text"]["fontSize"], 0.08));
        assert_eq!(title["text"]["runs"][0]["start"], 6);
        assert_eq!(title["text"]["runs"][0]["color"], "#00ff00");
        assert_eq!(title["text"]["runs"][0]["italic"], true);
        assert_eq!(title["name"], "Hello world");

        // The shape, the layer and its effect.
        let shape = clips(&view, "shape")[0];
        assert_eq!(shape["name"], "Star");
        assert!(shape.get("text").is_none(), "{shape}");
        let layer = clips(&view, "layer")[0];
        assert_eq!(layer["videoEffects"][0]["id"], "concat.glow");

        // The caption lane's look, and its caption.
        let tracks = timeline["tracks"].as_array().expect("tracks");
        let captions = tracks
            .iter()
            .find(|track| track.get("captions").is_some())
            .expect("a caption lane");
        assert_eq!(captions["captions"]["style"]["color"], "#ffff00");
        assert!(near(&captions["captions"]["offsetY"], 0.3));
        assert_eq!(captions["captions"]["style"]["content"], "");
        assert!(
            clips(&view, "text")
                .iter()
                .any(|clip| clip["trackId"] == captions["id"] && clip["text"]["content"] == "Hi")
        );

        // Lanes bottom first: the cuts are on the lowest, the caption lane,
        // made last on top, is the last.
        assert_eq!(tracks[0]["id"], cut["trackId"]);
        assert_eq!(
            tracks.last().map(|track| &track["id"]),
            Some(&captions["id"])
        );
        assert!(
            tracks
                .iter()
                .all(|track| track["visible"] == true && track["muted"] == false)
        );

        // Every clip on a lane listed, with every field the app reads.
        let lanes: Vec<&Value> = tracks.iter().map(|track| &track["id"]).collect();
        for clip in showing(&view)["clips"].as_array().expect("clips") {
            assert!(lanes.contains(&&clip["trackId"]), "{clip}");
            for field in [
                "id",
                "kind",
                "name",
                "start",
                "duration",
                "sourceStart",
                "volume",
                "speed",
                "videoEffects",
                "filters",
                "scale",
                "offsetX",
                "offsetY",
                "rotation",
                "opacity",
                "muted",
                "flipH",
                "fadeIn",
                "fadeOut",
                "keys",
                "masks",
            ] {
                assert!(
                    clip.get(field).is_some_and(|v| !v.is_null()),
                    "{field} of {clip}"
                );
            }
        }
    }

    #[test]
    fn what_the_phone_reads_sent_back_whole_changes_nothing() {
        let (api, dir) = api();
        let (_, path) = create(&api, &dir);
        let before = everything(&api, &path);
        let cut = clips(&before, "video")[0];
        let title = clips(&before, "text")
            .into_iter()
            .find(|clip| clip["text"]["content"] == "Hello world")
            .expect("the title");
        let lane = showing(&before)["tracks"]
            .as_array()
            .and_then(|tracks| tracks.iter().find(|track| track.get("captions").is_some()))
            .expect("a caption lane");
        let after = edit(
            &api,
            &path,
            json!({ "op": "batch", "commands": [
                { "op": "updateClip", "clipId": cut["id"], "patch": {
                    "videoEffects": cut["videoEffects"], "filters": cut["filters"],
                    "masks": cut["masks"], "crop": cut["crop"], "motion": cut["motion"],
                }},
                { "op": "updateClip", "clipId": title["id"], "patch": { "text": title["text"] } },
                { "op": "setCaptionLook", "trackId": lane["id"], "look": lane["captions"] },
                { "op": "setCover", "cover": before["project"]["cover"] },
            ]}),
        );
        assert_eq!(after["project"], before["project"]);
    }

    /// What `Smoke.kt` asks of the engine on CI's emulators, in its order,
    /// with the view read after each as the app reads it.
    #[test]
    fn the_smoke_export_runs_on_what_the_phone_reads() {
        let (events, heard) = std::sync::mpsc::channel::<Value>();
        let events = Mutex::new(events);
        let (api, dir) = api_with(Arc::new(move |event| {
            if let (Ok(event), Ok(events)) = (serde_json::to_value(&event), events.lock()) {
                let _ = events.send(event);
            }
        }));
        let (created, path) = create(&api, &dir);
        assert_eq!(created["settings"]["name"], "Phone");
        assert_eq!(showing(&created)["clips"], json!([]));
        assert!(
            !showing(&created)["tracks"]
                .as_array()
                .expect("tracks")
                .is_empty()
        );

        let clip = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../concat-media/fixtures/picture-starts-late.mov")
            .canonicalize()
            .expect("the fixture");
        let clip = clip.to_string_lossy();
        let imported = result(
            &api,
            json!({ "method": "media.import", "path": path, "file": clip }),
        );
        let media = imported["project"]["media"]
            .as_array()
            .and_then(|bin| bin.iter().find(|media| media["path"] == clip.as_ref()))
            .expect("the bin has the clip, at the path imported");
        assert_eq!(media["kind"], "video");

        let placed = edit(
            &api,
            &path,
            json!({ "op": "addClipsInSequence", "mediaIds": [media["id"]], "start": 0.0,
                "trackId": null, "ripple": false }),
        );
        let on = clips(&placed, "video");
        assert_eq!(on.len(), 1, "{placed}");
        assert_eq!(on[0]["mediaId"], media["id"]);
        assert!(
            on[0]["duration"].as_f64().is_some_and(|d| d > 0.0),
            "{placed}"
        );

        result(&api, json!({ "method": "project.save", "path": path }));
        let output = dir.path().join("smoke.mov");
        let started = result(
            &api,
            json!({ "method": "export.run", "path": path, "output": output, "width": 1080,
                "height": 1920, "crf": 23, "preset": "veryfast", "codec": "h264" }),
        );
        let job = started["job"].clone();
        assert!(job.is_string(), "{started}");
        let ended = loop {
            let event = heard
                .recv_timeout(std::time::Duration::from_secs(300))
                .expect("the export ends");
            if event["job"] == job
                && (event["event"] == "export.done" || event["event"] == "export.failed")
            {
                break event;
            }
        };
        assert_eq!(ended["event"], "export.done", "{ended}");
        assert!(std::fs::metadata(&output).is_ok_and(|file| file.len() > 0));
    }
}
