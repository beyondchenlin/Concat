// SPDX-License-Identifier: AGPL-3.0-or-later
//! Real editor sessions, not a simulated window. No external model calls.
#![cfg(feature = "native-editor")]
use concat_agent::{
    Reconciliation, RecoveryDecision, SessionOwner, editor_link::NativeProjectLink,
};
use concat_api::{Api, AppDirs, ErrorCode, Holder, Reply, Request, Response, WindowLink};
use concat_api::{Command, EditorView};
use concat_host::Session;
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
};

struct Fixture {
    _temp: tempfile::TempDir,
    editor: Arc<Mutex<Api>>,
    owner: Arc<SessionOwner>,
    path: String,
    session: u64,
    revision: u64,
    track: String,
    other: String,
}
fn view(reply: Response) -> EditorView {
    match reply {
        Response::Result(Reply::View(view)) => *view,
        _ => panic!("expected native editor view"),
    }
}
fn err(reply: Response) -> ErrorCode {
    match reply {
        Response::Error(e) => e.code,
        _ => panic!("unexpected successful native operation"),
    }
}
impl Fixture {
    fn new() -> Self {
        let temp = tempfile::tempdir().unwrap();
        let dirs = AppDirs::under(&temp.path().join("app"));
        let mut api = Api::for_native_window(dirs, Arc::new(|_| {}));
        for name in ["Selected", "Other"] {
            view(api.dispatch(Request::ProjectCreate {
                location: temp.path().to_string_lossy().into_owned(),
                name: name.into(),
                video: None,
            }));
        }
        let path = temp.path().join("Selected").to_string_lossy().into_owned();
        let other = temp.path().join("Other").to_string_lossy().into_owned();
        let session = api.native_window_session(&path).unwrap();
        let (id, revision, track) = (
            session.session_id(),
            session.revision(),
            session
                .document()
                .lanes
                .index()
                .of(session.showing().unwrap())
                .next()
                .unwrap()
                .0
                .to_string(),
        );
        let storage = temp.path().join("owner");
        std::fs::create_dir_all(&storage).unwrap();
        let owner = Arc::new(SessionOwner::acquire(&storage).unwrap());
        Self {
            _temp: temp,
            editor: Arc::new(Mutex::new(api)),
            owner,
            path,
            other,
            session: id,
            revision,
            track,
        }
    }
    fn bind(&self, locked: HashSet<String>) -> Arc<NativeProjectLink> {
        NativeProjectLink::bind(
            self.editor.clone(),
            &self.path,
            self.session,
            self.revision,
            self.owner.clone(),
            self.owner.token(),
            locked,
        )
        .unwrap()
    }
    fn approve(&self, link: &NativeProjectLink) {
        let selected = link.current_project().unwrap();
        self.owner
            .confirm_recovery(
                &self.owner.token(),
                Reconciliation {
                    project_identity: selected.project_id,
                    project_revision: selected.revision.to_string(),
                    session_revision: "empty-test-store-reviewed".into(),
                },
                RecoveryDecision::DiscardInterrupted,
            )
            .unwrap();
    }
    fn borrower(&self, link: Arc<NativeProjectLink>) -> Api {
        let dirs = self.editor.lock().unwrap().dirs().clone();
        let mut api = Api::with_dirs(dirs, Arc::new(|_| {}));
        api.share_open_projects(link.open_projects());
        api.share_exporter(link.exporter());
        api.share_window(link as Arc<dyn WindowLink>);
        api
    }
    fn text(&self) -> Command {
        Command::AddTextClip {
            track_id: Some(self.track.clone()),
            above: false,
            start: 0.0,
            style: None,
            duration: Some(2.0),
            offset_y: None,
        }
    }
    fn edit(&self, revision: u64) -> Request {
        Request::EditApplyGuarded {
            path: self.path.clone(),
            expected_session: self.session,
            expected_revision: revision,
            command: Box::new(self.text()),
        }
    }
    fn read<T>(&self, f: impl FnOnce(&Session) -> T) -> T {
        f(self
            .editor
            .lock()
            .unwrap()
            .native_window_session(&self.path)
            .unwrap())
    }
}
#[test]
fn current_editor_and_agent_share_exact_session_and_undo_history() {
    let f = Fixture::new();
    let link = f.bind(HashSet::new());
    let original = f.read(Session::document);
    assert_eq!(link.open_projects().holder(&f.path), Some(Holder::Window));
    let mut agent = f.borrower(link.clone());
    assert_eq!(
        view(agent.dispatch(Request::ProjectGet {
            path: f.path.clone()
        }))
        .session_id,
        f.session
    );
    assert_eq!(err(agent.dispatch(f.edit(f.revision))), ErrorCode::Refused);
    assert!(f.read(Session::document).same_content(&original));
    f.approve(&link);
    let updated = view(agent.dispatch(f.edit(f.revision)));
    assert_eq!(updated.session_id, f.session);
    assert_eq!(updated.revision, f.revision + 1);
    assert_eq!(link.current_project().unwrap().revision, updated.revision);
    let changed = f.read(Session::document);
    assert!(!changed.same_content(&original));
    assert!(updated.can_undo && f.read(Session::can_undo));
    view(f.editor.lock().unwrap().dispatch(Request::EditUndo {
        path: f.path.clone(),
    }));
    assert!(f.read(Session::document).same_content(&original));
    view(f.editor.lock().unwrap().dispatch(Request::EditRedo {
        path: f.path.clone(),
    }));
    assert!(f.read(Session::document).same_content(&changed));
    assert_eq!(
        err(agent.dispatch(f.edit(updated.revision))),
        ErrorCode::Refused
    );
}
#[test]
fn locked_track_and_unguarded_requests_preserve_the_real_project() {
    let f = Fixture::new();
    let link = f.bind(HashSet::from([f.track.clone()]));
    f.approve(&link);
    let mut agent = f.borrower(link.clone());
    let original = f.read(Session::document);
    assert_eq!(err(agent.dispatch(f.edit(f.revision))), ErrorCode::Refused);
    assert_eq!(
        err(agent.dispatch(Request::EditApply {
            path: f.path.clone(),
            command: Box::new(f.text()),
        })),
        ErrorCode::Refused
    );
    assert_eq!(
        err(agent.dispatch(Request::EditUndo {
            path: f.path.clone()
        })),
        ErrorCode::Refused
    );
    assert_eq!(
        err(agent.dispatch(Request::ProjectSave {
            path: f.path.clone(),
            name: None
        })),
        ErrorCode::Refused
    );
    assert!(f.read(Session::document).same_content(&original));
    assert_eq!(f.read(Session::revision), f.revision);
    assert!(
        link.replace_locks_from_native_ui(
            f.session,
            f.revision,
            HashSet::from(["not-a-track".into()])
        )
        .is_err()
    );
    assert_eq!(err(agent.dispatch(f.edit(f.revision))), ErrorCode::Refused);
    link.replace_locks_from_native_ui(f.session, f.revision, HashSet::new())
        .unwrap();
    assert_eq!(
        view(agent.dispatch(f.edit(f.revision))).revision,
        f.revision + 1
    );
}
#[test]
fn wrong_project_close_reopen_and_stale_binding_never_fall_back() {
    let f = Fixture::new();
    let link = f.bind(HashSet::new());
    f.approve(&link);
    let mut agent = f.borrower(link.clone());
    assert_eq!(
        err(agent.dispatch(Request::ProjectGet {
            path: f.other.clone()
        })),
        ErrorCode::NotOpen
    );
    assert!(
        link.apply_guarded(&f.other, f.session, f.revision, f.text())
            .is_err()
    );
    assert!(
        NativeProjectLink::bind(
            f.editor.clone(),
            &f.path,
            f.session + 1,
            f.revision,
            f.owner.clone(),
            f.owner.token(),
            HashSet::new()
        )
        .is_err()
    );
    f.editor.lock().unwrap().close(&f.path, false).unwrap();
    assert!(link.current_project().is_err());
    let reopened = f.editor.lock().unwrap().open(&f.path).unwrap();
    assert_ne!(reopened.session_id, f.session);
    assert!(link.current_project().is_err());
    assert!(matches!(
        agent.dispatch(f.edit(f.revision)),
        Response::Error(_)
    ));
    assert!(!f.read(Session::can_undo));
}
#[test]
fn stop_revokes_reads_and_edits_without_releasing_the_native_project() {
    let f = Fixture::new();
    let link = f.bind(HashSet::new());
    f.approve(&link);
    let mut agent = f.borrower(link.clone());
    let original = f.read(Session::document);
    link.stop();
    assert!(!link.live());
    assert!(link.current_project().is_err());
    assert_eq!(err(agent.dispatch(f.edit(f.revision))), ErrorCode::Refused);
    assert_eq!(link.open_projects().holder(&f.path), Some(Holder::Window));
    assert!(f.read(Session::document).same_content(&original));
    // Manual editing continues even while the retired agent cannot run.
    view(f.editor.lock().unwrap().dispatch(Request::EditApply {
        path: f.path.clone(),
        command: Box::new(f.text()),
    }));
    assert_eq!(f.read(Session::revision), f.revision + 1);
}
#[test]
fn ordinary_api_cannot_use_the_native_owned_guarded_route() {
    let temp = tempfile::tempdir().unwrap();
    let mut api = Api::with_dirs(AppDirs::under(&temp.path().join("app")), Arc::new(|_| {}));
    let path = temp.path().join("Headless").to_string_lossy().into_owned();
    let created = view(api.dispatch(Request::ProjectCreate {
        location: temp.path().to_string_lossy().into_owned(),
        name: "Headless".into(),
        video: None,
    }));
    let doc = created.document().unwrap();
    let track = doc
        .lanes
        .index()
        .of(doc.view.showing.unwrap())
        .next()
        .unwrap()
        .0
        .to_string();
    let command = Command::AddTextClip {
        track_id: Some(track),
        above: false,
        start: 0.0,
        style: None,
        duration: Some(2.0),
        offset_y: None,
    };
    let command = concat_api::wire::to_guarded_doc(&doc, &command).unwrap();
    let media =
        concat_host::agent_media::ExactMediaChecks::probe(&doc, &command, || Ok(())).unwrap();
    assert!(api.native_window_session(&path).is_err());
    assert!(
        api.apply_native_window_guarded(
            &path,
            created.session_id,
            created.revision,
            command,
            &HashSet::new(),
            &media
        )
        .is_err()
    );
    assert_eq!(
        api.open_session(&path).unwrap().revision(),
        created.revision
    );
}

// Exercise the actual shared native approval, editor and durable journal
// chain. The two fixture UI decisions are explicit test-only user actions;
// no model, JavaScript runtime or production project is involved.
#[test]
fn native_approval_journal_and_actual_editor_are_one_chain() {
    use concat_agent::{
        editor_protocol::{EditCheckpoint, dispatch_embedded},
        operations::{Invocation, OperationJournal, inspect_operations},
        tool_approval::{NativeToolPermissions, PermissionUi},
    };
    use serde_json::json;
    use std::{
        thread,
        time::{Duration, Instant},
    };
    struct TestUi;
    impl PermissionUi for TestUi {
        fn text(&self, key: &str) -> String {
            // This fixture tests the authorization transaction. The original
            // 19 locale/preview security tests exercise the real strings.
            match key {
                "permission.currentProject" => "{0}\n{1}".into(),
                "permission.batch" => "{0}\n{1}".into(),
                "permission.addText" => "{0} {1} {2} {3}".into(),
                _ => key.into(),
            }
        }
        fn changed(&self) {}
    }
    let f = Fixture::new();
    let link = f.bind(HashSet::new());
    f.approve(&link);
    let mut agent = f.borrower(link.clone());
    let journal = Mutex::new(Some(Arc::new(
        OperationJournal::open(&f.owner, &f.owner.token()).unwrap(),
    )));
    let inv = Mutex::new(None);
    let token = f.owner.token();
    let original = f.read(Session::document);
    // Reject every native API request outside the existing embedded allowlist.
    let denied = dispatch_embedded(
        &mut agent,
        &f.owner,
        &token,
        &journal,
        &inv,
        Request::EditApply {
            path: f.path.clone(),
            command: Box::new(f.text()),
        },
        |_, _, _| Ok(()),
    );
    assert_eq!(denied.unwrap_err().code, ErrorCode::Refused);
    let missing = dispatch_embedded(
        &mut agent,
        &f.owner,
        &token,
        &journal,
        &inv,
        f.edit(f.revision),
        |_, _, _| Ok(()),
    );
    assert_eq!(missing.unwrap_err().code, ErrorCode::Refused);
    let encoded = serde_json::to_value(f.edit(f.revision)).unwrap();
    let mut arguments = encoded.as_object().unwrap().clone();
    assert_eq!(arguments.remove("method").unwrap(), "edit.applyGuarded");
    let frame = json!({"jsonrpc":"2.0","id":7,"method":"tools/call",
        "params":{"name":"edit_apply_guarded","arguments":arguments}});
    let approved_request = || {
        let mut exact = frame
            .pointer("/params/arguments")
            .unwrap()
            .as_object()
            .unwrap()
            .clone();
        exact.insert("method".into(), json!("edit.applyGuarded"));
        let request: Request = serde_json::from_value(serde_json::Value::Object(exact)).unwrap();
        assert_eq!(serde_json::to_value(&request).unwrap(), encoded);
        request
    };
    let gate = Arc::new(NativeToolPermissions::new(Arc::new(TestUi)));
    let decide = |call: &str, approved: bool| -> (Invocation, Option<String>) {
        let invocation = Invocation {
            conversation_id: 9,
            task_id: 4,
            call_id: call.into(),
        };
        let copy = invocation.clone();
        let request = frame.clone();
        let worker_gate = gate.clone();
        let worker = thread::spawn(move || worker_gate.authorize(&request, Some(&copy)));
        let deadline = Instant::now() + Duration::from_secs(3);
        let id = loop {
            if let Some(id) = gate.view().unwrap().pending_id {
                break id;
            }
            assert!(
                Instant::now() < deadline,
                "native approval card not emitted"
            );
            thread::yield_now();
        };
        assert!(
            f.read(Session::document).same_content(&original),
            "waiting for consent cannot edit"
        );
        gate.decide_from_ui(&id, approved).unwrap();
        let result = worker.join().unwrap();
        if approved {
            (invocation, result.unwrap())
        } else {
            assert!(result.is_err());
            (invocation, None)
        }
    };
    let (_, ticket) = decide("denied", false);
    assert!(ticket.is_none());
    assert!(f.read(Session::document).same_content(&original));
    let (approved, ticket) = decide("accepted", true);
    let ticket = ticket.unwrap();
    gate.consume(&frame, Some(&approved), &ticket).unwrap();
    *inv.lock().unwrap() = Some(approved.clone());
    let mut points = Vec::new();
    let reply = dispatch_embedded(
        &mut agent,
        &f.owner,
        &token,
        &journal,
        &inv,
        approved_request(),
        |point, id, _| {
            points.push((point, id));
            Ok(())
        },
    )
    .unwrap();
    assert!(
        gate.consume(&frame, Some(&approved), &ticket).is_err(),
        "one-use approval"
    );

    assert_eq!(reply["sessionId"], f.session);
    assert_eq!(reply["revision"], f.revision + 1);
    assert_eq!(points.len(), 3);
    assert_eq!(
        points.iter().map(|p| p.0).collect::<Vec<_>>(),
        [
            EditCheckpoint::Intent,
            EditCheckpoint::Applied,
            EditCheckpoint::Receipt
        ]
    );
    assert!(points.iter().all(|p| p.1 == points[0].1));
    assert!(!f.read(Session::document).same_content(&original));
    assert_eq!(
        inspect_operations(&f.owner, &token)
            .unwrap()
            .applied_not_saved,
        1
    );
    let replay = dispatch_embedded(
        &mut agent,
        &f.owner,
        &token,
        &journal,
        &inv,
        approved_request(),
        |_, _, _| panic!("replayed edit entered native checkpoint"),
    );
    assert_eq!(replay.unwrap_err().code, ErrorCode::Refused);
    assert_eq!(f.read(Session::revision), f.revision + 1);
    let (response, proof) =
        f.editor
            .lock()
            .unwrap()
            .dispatch_with_native_save(Request::ProjectSave {
                path: f.path.clone(),
                name: None,
            });
    assert!(matches!(response, Response::Result(_)));
    let proof = proof.expect("actual native Written proof");
    assert!(link.owns_written_save(&proof));
    assert!(proof.document().same_content(&f.read(Session::document)));
    assert_eq!(proof.revision(), f.revision + 1);
    assert_eq!(
        journal
            .lock()
            .unwrap()
            .as_ref()
            .unwrap()
            .record_native_saved(&proof)
            .unwrap(),
        1
    );
    let counts = inspect_operations(&f.owner, &token).unwrap();
    assert_eq!(counts.applied_not_saved, 0);
    assert_eq!(counts.saved_not_notified, 1);
}

#[test]
fn protected_native_link_rechecks_task_at_the_final_editor_gate() {
    let f = Fixture::new();
    let allowed = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let gate = Arc::clone(&allowed);
    let link = NativeProjectLink::bind_protected(
        f.editor.clone(),
        &f.path,
        f.session,
        f.revision,
        f.owner.clone(),
        f.owner.token(),
        HashSet::new(),
        Arc::new(move |_| {
            if gate.load(std::sync::atomic::Ordering::Acquire) {
                Ok(())
            } else {
                Err("native task retired or not bound".into())
            }
        }),
    )
    .unwrap();
    f.approve(&link);
    let mut borrower = f.borrower(link);
    let original = f.read(Session::document);
    assert_eq!(
        err(borrower.dispatch(f.edit(f.revision))),
        ErrorCode::Refused
    );
    assert!(f.read(Session::document).same_content(&original));
    assert_eq!(f.read(Session::revision), f.revision);
    allowed.store(true, std::sync::atomic::Ordering::Release);
    let updated = view(borrower.dispatch(f.edit(f.revision)));
    assert_eq!(updated.revision, f.revision + 1);
    assert!(!f.read(Session::document).same_content(&original));
}

#[test]
fn native_save_proof_cannot_follow_another_project_or_a_reopened_session() {
    let f = Fixture::new();
    let link = f.bind(HashSet::new());
    f.approve(&link);
    let mut editor = f.editor.lock().unwrap();
    let (reply, other) = editor.dispatch_with_native_save(Request::ProjectSave {
        path: f.other.clone(),
        name: None,
    });
    assert!(matches!(reply, Response::Result(_)));
    assert!(!link.owns_written_save(&other.unwrap()));
    let (reply, close) = editor.dispatch_with_native_save(Request::ProjectClose {
        path: f.path.clone(),
        save: false,
    });
    assert!(matches!(reply, Response::Result(_)));
    assert!(close.is_none());
    assert!(matches!(
        editor.dispatch(Request::ProjectOpen {
            path: f.path.clone()
        }),
        Response::Result(_)
    ));
    let (reply, reopened) = editor.dispatch_with_native_save(Request::ProjectSave {
        path: f.path.clone(),
        name: None,
    });
    assert!(matches!(reply, Response::Result(_)));
    assert!(!link.owns_written_save(&reopened.unwrap()));
}

#[test]
fn actual_close_write_carries_the_saved_revision_but_headless_and_failed_calls_do_not() {
    let f = Fixture::new();
    let link = f.bind(HashSet::new());
    f.approve(&link);
    let mut editor = f.editor.lock().unwrap();
    let (reply, proof) = editor.dispatch_with_native_save(Request::ProjectClose {
        path: f.path.clone(),
        save: true,
    });
    assert!(matches!(reply, Response::Result(_)));
    let proof = proof.expect("close wrote manifest");
    assert!(link.owns_written_save(&proof));
    assert_eq!(proof.session(), f.session);
    assert_eq!(proof.revision(), f.revision);
    assert!(
        concat_host::session::read_document(std::path::Path::new(&f.path))
            .unwrap()
            .unwrap()
            .same_content(proof.document())
    );
    assert!(proof.verify_current_pair().is_ok());
    let manifest = concat_host::projects::manifest_path(std::path::Path::new(&f.path));
    let bytes = std::fs::read(&manifest).unwrap();
    let mut altered = bytes.clone();
    altered.push(b' ');
    std::fs::write(&manifest, altered).unwrap();
    assert!(
        proof.verify_current_pair().is_err(),
        "same edit with altered manifest cannot credit a stale pair"
    );
    std::fs::write(&manifest, bytes).unwrap();
    assert!(proof.verify_current_pair().is_ok());
    let (reply, failed) = editor.dispatch_with_native_save(Request::ProjectSave {
        path: f.path.clone(),
        name: None,
    });
    assert!(matches!(reply, Response::Error(_)));
    assert!(failed.is_none());
    let root = tempfile::tempdir().unwrap();
    let mut plain = Api::with_dirs(AppDirs::under(&root.path().join("app")), Arc::new(|_| {}));
    let path = root.path().join("Headless").to_string_lossy().into_owned();
    view(plain.dispatch(Request::ProjectCreate {
        location: root.path().to_string_lossy().into_owned(),
        name: "Headless".into(),
        video: None,
    }));
    let (reply, proof) = plain.dispatch_with_native_save(Request::ProjectSave { path, name: None });
    assert!(matches!(reply, Response::Result(_)));
    assert!(proof.is_none());
}
