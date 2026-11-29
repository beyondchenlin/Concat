// SPDX-License-Identifier: AGPL-3.0-or-later
//! Internal-only instrumented platform validation. It never acquires a real
//! agent session, model grant, database or project. No native response is sent
//! to any runtime request; only the authentic load event is admitted.
use concat_agent::runtime_host::{PlatformHost, RuntimeCallbacks};
use concat_agent::runtime_resources::random_capability;
use jni::sys::{JNIEnv, jclass, jint};
use serde_json::Value;
use std::sync::{
    Arc,
    atomic::{AtomicU8, Ordering},
    mpsc::{self, Receiver},
};
use std::time::{Duration, Instant};

static PHASE: AtomicU8 = AtomicU8::new(0);
enum Event {
    Frame(String),
    Stopping,
    Closed,
}
fn new_host() -> Result<(Box<dyn PlatformHost>, String, Receiver<Event>), String> {
    let (tx, rx) = mpsc::sync_channel(16);
    let messages = tx.clone();
    let stopping = tx.clone();
    let component = random_capability()?;
    let host = crate::runtime_host::open_bundled(
        &component,
        RuntimeCallbacks {
            message: Arc::new(move |raw| {
                let _ = messages.try_send(Event::Frame(raw));
            }),
            stopping: Arc::new(move |_| {
                let _ = stopping.try_send(Event::Stopping);
            }),
            closed: Arc::new(move |_| {
                let _ = tx.try_send(Event::Closed);
            }),
        },
    )?;
    Ok((host, component, rx))
}
fn loaded(component: &str, rx: &Receiver<Event>) -> Result<(), String> {
    let deadline = Instant::now() + Duration::from_secs(40);
    match rx.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
        Ok(Event::Frame(raw)) => {
            let frame: Value = serde_json::from_str(&raw).map_err(|_| "invalid runtime frame")?;
            if frame["channel"] != "bk-cat-runtime-v1" || frame["component"] != component {
                return Err("runtime frame capability mismatch".into());
            }
            if frame["event"] == "runtime.loadFailed" {
                let code = frame["code"]
                    .as_str()
                    .filter(|c| {
                        c.len() <= 64 && c.bytes().all(|b| b.is_ascii_lowercase() || b == b'-')
                    })
                    .unwrap_or("unknown");
                return Err(format!("original runtime load failed: {code}"));
            }
            if frame["event"] != "runtime.loaded"
                || frame["version"] != "0.1.0"
                || frame["modelTransport"] != "native-scoped-stream"
            {
                return Err("unexpected runtime startup message".into());
            }
            Ok(())
        }
        Ok(_) => Err("runtime stopped before authentic load".into()),
        Err(_) => Err("authentic runtime startup timed out".into()),
    }
}
fn closed(rx: &Receiver<Event>) -> Result<(), String> {
    let deadline = Instant::now() + Duration::from_secs(35);
    let mut stopped = false;
    loop {
        match rx.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
            Ok(Event::Stopping) if !stopped => stopped = true,
            Ok(Event::Closed) if stopped => return Ok(()),
            Ok(_) => return Err("unexpected retirement event or order".into()),
            Err(_) => return Err("platform destruction proof timed out".into()),
        }
    }
}
// Exercise the real immutable snapshot transaction under Android app SELinux,
// independently of model credentials and the live editor's owner.
fn verify_task_snapshot_publication(root: &std::path::Path) -> Result<(), String> {
    use concat_agent::{
        Reconciliation, RecoveryDecision, SessionOwner,
        task_snapshots::{TaskSnapshot, inspect, persist},
    };
    std::fs::create_dir_all(root).map_err(|e| e.to_string())?;
    let owner = SessionOwner::acquire(root).map_err(|e| e.to_string())?;
    let token = owner.token();
    let first = TaskSnapshot {
        schema_version: 1,
        request_id: "android-snapshot-publish-fixture".into(),
        conversation_id: 7,
        project_id: "bkcat-project:00000000000000000000000000000001".into(),
        project_path: "isolated-probe".into(),
        metadata: serde_json::json!({"fixture":true}),
    };
    if persist(&owner, &token, &first).is_ok()
        || inspect(&owner, &token, &first.request_id)?.is_some()
    {
        return Err("snapshot accepted before recovery approval".into());
    }
    owner
        .confirm_recovery(
            &token,
            Reconciliation {
                project_identity: first.project_id.clone(),
                project_revision: "1".into(),
                session_revision: "fixture".into(),
            },
            RecoveryDecision::ContinueAfterRevalidation,
        )
        .map_err(|e| e.to_string())?;
    persist(&owner, &token, &first)?;
    persist(&owner, &token, &first)?;
    let mut changed = first.clone();
    changed.metadata["fixture"] = serde_json::json!(false);
    if persist(&owner, &token, &changed).is_ok()
        || inspect(&owner, &token, &first.request_id)? != Some(first.clone())
    {
        return Err("immutable snapshot conflict not rejected".into());
    }
    let folder = root.join("native-task-snapshots-v1");
    let entries = std::fs::read_dir(folder)
        .map_err(|e| e.to_string())?
        .collect::<Result<Vec<_>, _>>()
        .map_err(|e| e.to_string())?;
    if entries.len() != 1
        || entries[0]
            .file_name()
            .to_string_lossy()
            .starts_with(".pending-")
    {
        return Err("snapshot left a partial file".into());
    }
    owner.revoke();
    owner
        .finish_handoff(std::time::Duration::ZERO)
        .map_err(|e| e.to_string())?;
    drop(owner);
    let next = SessionOwner::acquire(root).map_err(|e| e.to_string())?;
    if inspect(&next, &next.token(), &first.request_id)? != Some(first) {
        return Err("published snapshot did not survive owner handoff".into());
    }
    log::info!("runtime-session-probe: Android immutable task snapshot publication verified");
    Ok(())
}

fn run_session() -> Result<(), String> {
    use crate::agent::{
        AgentBridge,
        generation::GenerationRequest,
        tasks::{RecoveredTask, SubmissionIntent},
    };
    use crate::embedded::{EmbeddedRuntime, RuntimeUi};
    use concat_agent::{Phase, tool_approval::PermissionUi};
    use concat_api::Request;
    use std::collections::HashSet;
    struct NoEvents;
    impl crate::api::ApiEvents for NoEvents {
        fn event(&self, _: String) {}
    }
    struct ProbeUi(AtomicU8);
    impl PermissionUi for ProbeUi {
        fn text(&self, key: &str) -> String {
            key.to_owned()
        }
        fn changed(&self) {}
    }
    impl RuntimeUi for ProbeUi {
        fn accepted(&self, _: SubmissionIntent) {
            self.0.store(1, Ordering::Release);
        }
        fn recover_writing(
            &self,
            _: &RecoveredTask,
            _: Arc<std::sync::atomic::AtomicBool>,
        ) -> Result<GenerationRequest, String> {
            self.0.store(2, Ordering::Release);
            Err("unexpected writing recovery in a clean fixture".into())
        }
        fn complete_writing(&self, _: GenerationRequest, _: Result<String, String>) {
            self.0.store(3, Ordering::Release);
        }
    }
    let root = concat_host::AppDirs::locate()
        .map_err(|_| "app data unavailable")?
        .data
        .join("bk-cat")
        .join("native-session-probes")
        .join(random_capability()?);
    let config = root.join("config");
    let data = root.join("data");
    let projects = root.join("projects");
    for path in [&config, &data, &projects] {
        std::fs::create_dir_all(path).map_err(|e| e.to_string())?;
    }
    verify_task_snapshot_publication(&root.join("task-snapshot-publish-probe"))?;
    let editor = crate::EditorApi::new(
        config.to_string_lossy().into_owned(),
        data.to_string_lossy().into_owned(),
        Box::new(NoEvents),
    );
    let create = Request::ProjectCreate {
        location: projects.to_string_lossy().into_owned(),
        name: "SessionProbe".into(),
        video: None,
    };
    let response: Value = serde_json::from_str(
        &editor.call(serde_json::to_string(&create).map_err(|e| e.to_string())?),
    )
    .map_err(|e| e.to_string())?;
    let view = response
        .get("result")
        .filter(|value| value.is_object())
        .ok_or("real project creation failed")?;
    let path = projects.join("SessionProbe").to_string_lossy().into_owned();
    let selected = editor.capture_agent_project(&path)?;
    if view["sessionId"].as_u64() != Some(selected.session_id)
        || view["revision"].as_u64() != Some(selected.revision)
    {
        return Err("actual native session mismatch".into());
    }
    let ui = Arc::new(ProbeUi(AtomicU8::new(0)));
    let bridge = Arc::new(AgentBridge::acquire_for_editor(
        &editor,
        &selected,
        HashSet::new(),
        ui.clone(),
        Arc::new(|_| Err("probe has no native edit authorization".into())),
    )?);
    let runtime = EmbeddedRuntime::start(&editor.agent_dirs()?, Arc::clone(&bridge))?;
    editor.observe_agent_runtime(&runtime, &selected)?;
    let wait = |closed: bool| -> Result<(), String> {
        let deadline = Instant::now() + Duration::from_secs(40);
        loop {
            let view = runtime.view();
            if !view.error.is_empty() {
                return Err(format!("native session lifecycle failed: {}", view.error));
            }
            if closed && view.closed && bridge.status()?.phase == Phase::Released {
                return Ok(());
            }
            if !closed
                && view.phase == "ready"
                && bridge.status()?.phase == Phase::Ready
                && view.loaded
            {
                if view.task_running
                    || view
                        .configuration
                        .as_ref()
                        .is_some_and(|value| !value.is_null())
                    || ui.0.load(Ordering::Acquire) != 0
                {
                    return Err("clean connection unexpectedly authorized a task or model".into());
                }
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err("native session lifecycle timed out".into());
            }
            std::thread::sleep(Duration::from_millis(25));
        }
    };
    let result: Result<(), String> = (|| {
        wait(false)?;
        let status = bridge.status()?;
        if status.phase != Phase::Ready {
            return Err("owner was not ready".into());
        }
        if editor.capture_agent_project(&path)? != selected {
            return Err("clean startup mutated the project".into());
        }
        // The actual clean SQLite database must exist; never simulate the
        // connection-ready state from a page's text alone.
        let storage = data.join("bk-cat").join("agent-session");
        if !storage
            .join(concat_agent::sqlite::DATABASE_FILE_NAME)
            .is_file()
        {
            return Err("original runtime never opened its native database".into());
        }
        let save = Request::ProjectSave {
            path: path.clone(),
            name: None,
        };
        let saved: Value = serde_json::from_str(
            &editor.call(serde_json::to_string(&save).map_err(|e| e.to_string())?),
        )
        .map_err(|e| e.to_string())?;
        if saved.get("result").is_none() || editor.capture_agent_project(&path)? != selected {
            return Err("actual native save did not preserve the selected editor revision".into());
        }
        log::info!("runtime-session-probe: actual native save observer exercised");
        log::info!(
            "runtime-session-probe: actual project, clean recovery, native database and ready owner verified"
        );
        Ok(())
    })();
    runtime.stop();
    let retired = wait(true);
    result?;
    retired?;
    if ui.0.load(Ordering::Acquire) != 0 || editor.capture_agent_project(&path)? != selected {
        return Err("session probe admitted unexpected work".into());
    }
    log::info!(
        "runtime-session-probe: no model grant, no project edit; component destroyed and owner released"
    );
    let assistant = crate::MobileAssistant::new(Arc::clone(&editor), Box::new(NoEvents));
    assistant
        .connect(path.clone(), "en".into(), "{}".into(), Vec::new())
        .map_err(|e| e.to_string())?;
    let state = |released: bool| -> Result<Value, String> {
        let deadline = Instant::now() + Duration::from_secs(45);
        loop {
            let value: Value =
                serde_json::from_str(&assistant.snapshot().map_err(|e| e.to_string())?)
                    .map_err(|e| e.to_string())?;
            if value["error"].as_str().is_some_and(|s| !s.is_empty()) {
                return Err("production controller runtime fault".into());
            }
            if released && value["closed"] == true && value["released"] == true {
                return Ok(value);
            }
            if !released && value["phase"] == "ready" && value["taskRunning"] == false {
                return Ok(value);
            }
            if Instant::now() >= deadline {
                return Err("production controller readiness deadline".into());
            }
            std::thread::sleep(Duration::from_millis(30));
        }
    };
    let tested: Result<(), String> = (|| {
        state(false)?;
        if crate::mobile_assistant::reserve_model_settings().is_ok() {
            return Err("live session did not exclude model mutation".into());
        }
        let models: Value = serde_json::from_str(&assistant.models().map_err(|e| e.to_string())?)
            .map_err(|e| e.to_string())?;
        if models["channels"].as_array().is_none_or(|a| !a.is_empty()) {
            return Err("isolated controller unexpectedly has a model".into());
        }
        if assistant
            .send(
                "no model permitted".into(),
                false,
                "missing".into(),
                0,
                Vec::new(),
            )
            .is_ok()
        {
            return Err("unconfigured model admitted".into());
        }
        if assistant.decide_tool("not-native".into(), true).is_ok() {
            return Err("fabricated approval accepted".into());
        }
        assistant
            .edit_manuscript("native controller draft".into())
            .map_err(|e| e.to_string())?;
        let saved: Value =
            serde_json::from_str(&assistant.save_manuscript().map_err(|e| e.to_string())?)
                .map_err(|e| e.to_string())?;
        if saved["latestVersion"] != "1"
            || saved["dirty"] != false
            || !saved["selectedVersion"].is_null()
        {
            return Err("controller save/selection contract".into());
        }
        assistant.select_version(1).map_err(|e| e.to_string())?;
        if assistant.version_text(1).map_err(|e| e.to_string())? != "native controller draft" {
            return Err("controller version readback".into());
        }
        if editor.capture_agent_project(&path)? != selected {
            return Err("controller changed timeline without task".into());
        }
        Ok(())
    })();
    assistant.stop();
    let released = state(true);
    tested?;
    released?;
    let lease = crate::mobile_assistant::reserve_model_settings().map_err(|e| e.to_string())?;
    drop(lease);
    log::info!(
        "runtime-session-probe: production mobile controller ready, no-model rejection, fake-approval rejection, writing save/read/select and configuration exclusion passed"
    );
    Ok(())
}

fn run() -> Result<(), String> {
    if PHASE
        .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return Err("probe already used in this process".into());
    }
    run_session()?;
    let (host, component, rx) = new_host()?;
    loaded(&component, &rx)?;
    log::info!("runtime-host-probe: authentic original runtime.loaded");
    if new_host().is_ok() {
        return Err("duplicate platform host was admitted".into());
    }
    log::info!("runtime-host-probe: duplicate component rejected");
    host.close();
    if host.post_message("{}").is_ok() {
        return Err("retired host accepted message".into());
    }
    closed(&rx)?;
    log::info!("runtime-host-probe: explicit stop and destruction acknowledged");
    drop(host);
    // A second explicit creation proves handoff; the instrumentation then
    // backgrounds the Activity. No implicit reconnect or replay is allowed.
    let (next, new_component, new_rx) = new_host()?;
    if new_component == component {
        return Err("component capability reused".into());
    }
    loaded(&new_component, &new_rx)?;
    PHASE.store(2, Ordering::Release);
    closed(&new_rx)?;
    if next.post_message("{}").is_ok() || new_host().is_ok() {
        return Err("background runtime or fresh background creation was admitted".into());
    }
    log::info!("runtime-host-probe: foreground retirement and background rejection verified");
    PHASE.store(3, Ordering::Release);
    Ok(())
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_concat_editor_BKRuntimeHostProbe_run(
    _env: *mut JNIEnv,
    _class: jclass,
) -> jint {
    match std::panic::catch_unwind(run) {
        Ok(Ok(())) => 0,
        Ok(Err(error)) => {
            // Error is a fixed validation label, not a provider body or
            // arbitrary Java/JavaScript exception. Only the bounded fixed
            // startup error code may be appended.
            log::error!("runtime-host-probe failed: {error}");
            PHASE.store(4, Ordering::Release);
            1
        }
        Err(_) => {
            PHASE.store(4, Ordering::Release);
            2
        }
    }
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_concat_editor_BKRuntimeHostProbe_phase(
    _env: *mut JNIEnv,
    _class: jclass,
) -> jint {
    i32::from(PHASE.load(Ordering::Acquire))
}
