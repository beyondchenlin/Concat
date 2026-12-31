// SPDX-License-Identifier: AGPL-3.0-or-later
//! Actual native editor and writing-store integration regression.
#![cfg(feature = "native-editor")]
mod tests {
    use concat_agent::{
        editor_link::CurrentProject,
        script_workspace::{NativeScriptWorkspace, WritingRequest},
    };
    use concat_api::Command;
    use concat_api::{Api, AppDirs, Reply, Request, Response};
    use std::{
        path::PathBuf,
        sync::{
            Arc,
            atomic::{AtomicBool, Ordering},
        },
    };

    struct Fixture {
        _dir: tempfile::TempDir,
        api: Api,
        path: String,
        other: String,
        root: PathBuf,
    }
    impl Fixture {
        fn new() -> Self {
            let dir = tempfile::tempdir().unwrap();
            let mut api =
                Api::for_native_window(AppDirs::under(&dir.path().join("app")), Arc::new(|_| {}));
            for name in ["Writing", "Other"] {
                assert!(matches!(
                    api.dispatch(Request::ProjectCreate {
                        location: dir.path().to_string_lossy().into_owned(),
                        name: name.into(),
                        video: None
                    }),
                    Response::Result(Reply::View(_))
                ));
            }
            let path = dir.path().join("Writing").to_string_lossy().into_owned();
            let other = dir.path().join("Other").to_string_lossy().into_owned();
            let root = dir.path().join("script-workspaces");
            Self {
                _dir: dir,
                api,
                path,
                other,
                root,
            }
        }
        fn capture(&self, path: &str) -> CurrentProject {
            let s = self.api.native_window_session(path).unwrap();
            CurrentProject {
                project_id: s.project_identity().to_owned(),
                path: s.path().to_owned(),
                session_id: s.session_id(),
                revision: s.revision(),
            }
        }
        fn workspace(&self) -> NativeScriptWorkspace {
            NativeScriptWorkspace::open(&self.root, self.capture(&self.path)).unwrap()
        }
        fn native_edit(&mut self) {
            let session = self.api.native_window_session(&self.path).unwrap();
            let doc = session.document();
            let track = doc
                .lanes
                .index()
                .of(session.showing().unwrap())
                .next()
                .unwrap()
                .0
                .to_string();
            assert!(matches!(
                self.api.dispatch(Request::EditApply {
                    path: self.path.clone(),
                    command: Box::new(Command::AddTextClip {
                        track_id: Some(track),
                        above: false,
                        start: 0.0,
                        style: None,
                        duration: Some(2.0),
                        offset_y: None
                    })
                }),
                Response::Result(Reply::View(_))
            ));
        }
    }
    fn bind(request: &WritingRequest) -> Arc<AtomicBool> {
        let revoked = Arc::new(AtomicBool::new(false));
        request.bind_component_revocation(revoked.clone()).unwrap();
        revoked
    }
    #[test]
    fn a_native_project_copy_gets_independent_writing_storage() {
        let mut f = Fixture::new();
        let original = f.capture(&f.path);
        let writing = f.workspace();
        writing
            .edit(&original, "original manuscript".into())
            .unwrap();
        writing.save(&original).unwrap();
        assert!(matches!(
            f.api.dispatch(Request::ProjectClose {
                path: f.path.clone(),
                save: false
            }),
            Response::Result(_)
        ));
        let manifest = concat_host::projects::manifest_path(std::path::Path::new(&f.path));
        let before = std::fs::read(&manifest).unwrap();
        let copy = match f.api.dispatch(Request::ProjectDuplicate {
            path: f.path.clone(),
            name: "Writing copy".into(),
        }) {
            Response::Result(Reply::Project(info)) => info.path,
            Response::Error(error) => panic!("copy refused: {error}"),
            _ => panic!("copy did not return project information"),
        };
        assert_eq!(std::fs::read(&manifest).unwrap(), before);
        for path in [&f.path, &copy] {
            assert!(matches!(
                f.api.dispatch(Request::ProjectOpen { path: path.clone() }),
                Response::Result(_)
            ));
        }
        let original = f.capture(&f.path);
        let copied = f.capture(&copy);
        assert_ne!(original.project_id, copied.project_id);
        let source_writing = NativeScriptWorkspace::open(&f.root, original.clone()).unwrap();
        let copy_writing = NativeScriptWorkspace::open(&f.root, copied.clone()).unwrap();
        assert_eq!(
            source_writing.view(&original).unwrap().text,
            "original manuscript"
        );
        assert!(copy_writing.view(&copied).unwrap().saved.is_none());
        copy_writing
            .edit(&copied, "copy manuscript".into())
            .unwrap();
        copy_writing.save(&copied).unwrap();
        assert_eq!(
            source_writing.view(&original).unwrap().text,
            "original manuscript"
        );
        assert_eq!(source_writing.versions(&original).unwrap().len(), 1);
        assert_eq!(copy_writing.view(&copied).unwrap().text, "copy manuscript");
        assert_eq!(copy_writing.versions(&copied).unwrap().len(), 1);
    }

    #[test]
    fn initial_save_versions_selection_and_reopen_use_real_storage() {
        let f = Fixture::new();
        let p = f.capture(&f.path);
        let w = f.workspace();
        assert!(w.view(&p).unwrap().saved.is_none());
        assert!(w.begin_generation(&p, "write", false).is_err());
        assert!(w.versions(&p).unwrap().is_empty());
        w.edit(&p, "first manuscript".into()).unwrap();
        assert!(w.select(&p, 1).is_err());
        let one = w.save(&p).unwrap().saved.unwrap();
        assert_eq!(one.latest.version, 1);
        assert!(one.selected.is_none());
        w.select(&p, 1).unwrap();
        w.edit(&p, "second manuscript".into()).unwrap();
        assert!(w.select(&p, 1).is_err());
        let two = w.save(&p).unwrap().saved.unwrap();
        assert_eq!(two.latest.version, 2);
        assert_eq!(two.selected.unwrap().version, 1);
        let reopened = f.workspace();
        assert_eq!(reopened.view(&p).unwrap().text, "second manuscript");
        assert_eq!(reopened.versions(&p).unwrap().len(), 2);
        assert_eq!(reopened.try_selection().unwrap().unwrap().version, 1);
    }
    #[test]
    fn generated_candidate_is_not_a_save_or_selection_and_adoption_is_explicit() {
        let f = Fixture::new();
        let p = f.capture(&f.path);
        let w = f.workspace();
        w.edit(&p, "handwritten".into()).unwrap();
        w.save(&p).unwrap();
        let request = w.begin_generation(&p, "rewrite", true).unwrap();
        let _revoked = bind(&request);
        let candidate = w
            .complete(&p, &request, Ok("generated candidate".into()))
            .unwrap();
        assert_eq!(w.view(&p).unwrap().text, "handwritten");
        assert_eq!(w.versions(&p).unwrap().len(), 1);
        assert!(w.try_selection().unwrap().is_none());
        assert_eq!(w.candidates(&p).unwrap().len(), 1);
        assert!(w.complete(&p, &request, Ok("duplicate".into())).is_err());
        let adopted = w.accept_candidate(&p, &candidate.candidate_id).unwrap();
        assert!(adopted.dirty);
        assert_eq!(adopted.text, "generated candidate");
        assert_eq!(w.versions(&p).unwrap().len(), 1);
        let saved = w.save(&p).unwrap().saved.unwrap();
        assert_eq!(saved.latest.version, 2);
        assert_eq!(saved.latest.candidate_id, Some(candidate.candidate_id));
        assert!(saved.selected.is_none());
    }
    #[test]
    fn edited_away_and_back_does_not_allow_stale_candidate_overwrite() {
        let f = Fixture::new();
        let p = f.capture(&f.path);
        let w = f.workspace();
        w.edit(&p, "original".into()).unwrap();
        w.save(&p).unwrap();
        let request = w.begin_generation(&p, "rewrite", true).unwrap();
        let _revoked = bind(&request);
        w.edit(&p, "different".into()).unwrap();
        w.edit(&p, "original".into()).unwrap();
        let c = w.complete(&p, &request, Ok("candidate".into())).unwrap();
        assert!(w.accept_candidate(&p, &c.candidate_id).is_err());
        assert_eq!(w.view(&p).unwrap().text, "original");
        assert_eq!(w.candidates(&p).unwrap().len(), 1);
    }
    #[test]
    fn stop_wrong_project_and_native_revision_change_do_not_persist_late_results() {
        let mut f = Fixture::new();
        let p = f.capture(&f.path);
        let w = f.workspace();
        w.edit(&p, "original".into()).unwrap();
        w.save(&p).unwrap();
        assert!(w.view(&f.capture(&f.other)).is_err());
        let request = w.begin_generation(&p, "rewrite", true).unwrap();
        let revoked = bind(&request);
        revoked.store(true, Ordering::Release);
        assert!(w.complete(&p, &request, Ok("stopped".into())).is_err());
        let request = w.begin_generation(&p, "rewrite", true).unwrap();
        let _revoked = bind(&request);
        f.native_edit();
        let changed = f.capture(&f.path);
        assert_ne!(changed.revision, p.revision);
        assert!(
            w.complete(&changed, &request, Ok("old revision".into()))
                .is_err()
        );
        assert!(w.candidates(&changed).unwrap().is_empty());
        assert_eq!(w.view(&changed).unwrap().text, "original");
    }
    #[test]
    fn explicit_discard_and_reload_cannot_resurrect_old_edit_epoch() {
        let f = Fixture::new();
        let p = f.capture(&f.path);
        let w = f.workspace();
        w.edit(&p, "original".into()).unwrap();
        w.save(&p).unwrap();
        let request = w.begin_generation(&p, "rewrite", true).unwrap();
        let _revoked = bind(&request);
        let c = w.complete(&p, &request, Ok("candidate".into())).unwrap();
        w.edit(&p, "draft not saved".into()).unwrap();
        assert!(w.reload(&p, false).is_err());
        assert_eq!(w.view(&p).unwrap().text, "draft not saved");
        w.reload(&p, true).unwrap();
        assert_eq!(w.view(&p).unwrap().text, "original");
        assert!(w.accept_candidate(&p, &c.candidate_id).is_err());
    }
    #[test]
    fn recovery_uses_the_original_ticket_and_rejects_a_foreign_task() {
        let f = Fixture::new();
        let p = f.capture(&f.path);
        let w = f.workspace();
        w.edit(&p, "original".into()).unwrap();
        w.save(&p).unwrap();
        let request = w.begin_generation(&p, "rewrite", true).unwrap();
        let old = request.recovery_snapshot();
        let id = request.request_id().to_owned();
        w.cancel_generation();
        assert!(w.recover_generation(&p, "different task", &old).is_err());
        let resumed = w.recover_generation(&p, &id, &old).unwrap();
        assert_eq!(resumed.recovery_snapshot(), old);
        let _revoked = bind(&resumed);
        w.complete(&p, &resumed, Ok("recovered".into())).unwrap();
        assert_eq!(w.view(&p).unwrap().text, "original");
        assert_eq!(w.candidates(&p).unwrap().len(), 1);
    }
}
