// SPDX-License-Identifier: AGPL-3.0-or-later

//! One native component's private message ports. Platform code verifies the
//! bundled page and component capability before passing a payload here.
//! Recovery reads never open writable storage; only a one-shot native UI
//! approval followed by a fresh worker-side reconciliation can do that.

include!("../../../concat-agent/shared/native_runtime/native_session.rs");

#[cfg(test)]
mod tests {
    use super::*;
    use concat_api::{AppDirs, OpenProjects};
    use concat_host::export::Exporter;
    use std::path::PathBuf;

    struct Directory(PathBuf);
    impl Drop for Directory {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    struct Fixture {
        native: NativeSession,
        bridge: Arc<AgentBridge>,
        project: Arc<Mutex<Option<CurrentProject>>>,
        directory: Directory,
    }

    impl Fixture {
        fn new() -> Self {
            let root = std::env::temp_dir()
                .join(format!("bk-cat-native-{}", random_capability().unwrap()));
            fs::create_dir(&root).unwrap();
            let project_path = root.join("project");
            fs::create_dir(&project_path).unwrap();
            fs::write(
                project_path.join("concat.json"),
                b"{\"project\":\"isolated\"}",
            )
            .unwrap();
            let project = Arc::new(Mutex::new(Some(CurrentProject {
                project_id: "native-test-project".into(),
                path: project_path.to_str().unwrap().to_owned(),
                session_id: 7,
                revision: 1,
            })));
            let bridge = Arc::new(
                AgentBridge::acquire(
                    &AppDirs::under(&root),
                    OpenProjects::default(),
                    Exporter::new(),
                )
                .unwrap(),
            );
            let project_reader = Arc::clone(&project);
            let native = NativeSession::with_reader(
                Arc::clone(&bridge),
                random_capability().unwrap(),
                Arc::new(move || Ok(project_reader.lock().unwrap().clone())),
            )
            .unwrap();
            Self {
                native,
                bridge,
                project,
                directory: Directory(root),
            }
        }

        fn acquire(&self) -> Value {
            self.native
                .handle(json!({"method":"ownership.acquire","storageId":STORAGE_ID}))
                .unwrap()
        }

        fn approve(&self, lease: &Value) -> Value {
            let snapshot = self.native.snapshot().unwrap();
            let approval = self
                .native
                .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
                .unwrap();
            self.native
                .handle(bound(
                    lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":approval}),
                ))
                .unwrap()
        }

        fn open_database(&self, lease: &Value) -> String {
            self.approve(lease);
            self.native
                .handle(bound(
                    lease,
                    "sqlite.open",
                    json!({
                        "expectedSchemaVersion":PI_SCHEMA_VERSION,"allowInitializeEmptyStore":true,
                    }),
                ))
                .unwrap()["databaseId"]
                .as_str()
                .unwrap()
                .to_owned()
        }

        // Real files and fixed Pi schema, with only a native inspection row.
        // The original runtime's cancellation execution is covered separately
        // by its integration suite; this helper does not simulate a scheduler.
        fn with_bound_interrupted_task() -> Self {
            let fixture = Self::new();
            let current = {
                let mut project = fixture.project.lock().unwrap();
                let current = project.as_mut().unwrap();
                current.project_id = "bkcat-project:33333333333333333333333333333333".into();
                current.clone()
            };
            fs::write(
                Path::new(&current.path).join("concat.json"),
                serde_json::to_vec(
                    &json!({"project":"isolated", "bkCatProjectId":current.project_id}),
                )
                .unwrap(),
            )
            .unwrap();
            let root = fixture
                .bridge
                .dirs
                .data
                .join("bk-cat")
                .join("script-workspaces");
            fs::create_dir_all(&root).unwrap();
            concat_agent::script_locations::with_project_location(
                &root,
                &current.project_id,
                Path::new(&current.path),
                concat_host::project_identity::read_persisted,
                || Ok(()),
            )
            .unwrap();
            let lease = fixture.acquire();
            let database = fixture.open_database(&lease);
            fixture.native.handle(bound(&lease, "sqlite.exec", json!({
                "databaseId":database,
                "sql":include_str!("../../../concat-agent/tests/fixtures/pi-schema-1.5.2.sql"),
            }))).unwrap();
            fixture.native.handle(bound(&lease, "sqlite.run", json!({
                "databaseId":database,
                "sql":"INSERT INTO tasks (id,conversation_id,kind,status,abort_requested,background,record) VALUES (2,1,'agent','pending',0,0,'{}')",
                "params":[],
            }))).unwrap();
            let bindings = concat_agent::conversations::ConversationBindings::open(
                &fixture.bridge.owner,
                &fixture.bridge.token,
            )
            .unwrap();
            for (mode, id) in [("chat", 1), ("script", 7), ("edit", 9)] {
                bindings.bind(&current.project_id, mode, id).unwrap();
            }
            bindings
                .bind("bkcat-project:44444444444444444444444444444444", "chat", 4)
                .unwrap();
            drop(bindings);
            fixture
        }

        fn reopen(&self) -> (Arc<AgentBridge>, NativeSession, Value) {
            let bridge = Arc::new(
                AgentBridge::acquire(
                    &AppDirs::under(&self.directory.0),
                    OpenProjects::default(),
                    Exporter::new(),
                )
                .unwrap(),
            );
            let project = Arc::clone(&self.project);
            let next = NativeSession::with_reader(
                Arc::clone(&bridge),
                random_capability().unwrap(),
                Arc::new(move || Ok(project.lock().unwrap().clone())),
            )
            .unwrap();
            let lease = next
                .handle(json!({"method":"ownership.acquire","storageId":STORAGE_ID}))
                .unwrap();
            (bridge, next, lease)
        }
    }

    fn bound(lease: &Value, method: &str, extra: Value) -> Value {
        let mut payload =
            json!({"method":method,"ownerHandle":lease["handle"],"generation":lease["generation"]});
        payload
            .as_object_mut()
            .unwrap()
            .extend(extra.as_object().unwrap().clone());
        payload
    }

    #[test]
    fn clean_open_project_binds_without_an_extra_click_or_model_authority() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        let snapshot = fixture.native.snapshot().unwrap();
        let approval = fixture
            .native
            .approve_clean_project(snapshot["snapshotId"].as_str().unwrap())
            .unwrap()
            .expect("an already-open clean project is admissible");
        let grant = fixture
            .native
            .handle(bound(
                &lease,
                "ownership.confirm",
                json!({"snapshot":snapshot,"approval":approval}),
            ))
            .unwrap();
        assert_eq!(fixture.bridge.status().unwrap().phase, Phase::Ready);
        assert_eq!(grant["allowInitializeEmptyStore"], true);
        assert!(grant.get("networkPermit").is_none());
        assert!(
            fixture
                .native
                .tasks
                .network("unapproved-model-call")
                .is_err()
        );
        fixture.native.shutdown().unwrap();
    }

    #[test]
    fn missing_project_and_interrupted_work_still_require_explicit_recovery() {
        let missing = Fixture::new();
        *missing.project.lock().unwrap() = None;
        missing.acquire();
        let snapshot = missing.native.snapshot().unwrap();
        assert!(
            missing
                .native
                .approve_clean_project(snapshot["snapshotId"].as_str().unwrap())
                .unwrap()
                .is_none()
        );
        assert_eq!(
            missing.bridge.status().unwrap().phase,
            Phase::RecoveryRequired
        );
        missing.native.shutdown().unwrap();

        let interrupted = Fixture::with_bound_interrupted_task();
        interrupted.native.shutdown().unwrap();
        let (bridge, native, _lease) = interrupted.reopen();
        let snapshot = native.snapshot().unwrap();
        assert_eq!(snapshot["hasInterruptedWork"], true);
        assert!(
            native
                .approve_clean_project(snapshot["snapshotId"].as_str().unwrap())
                .unwrap()
                .is_none()
        );
        assert_eq!(bridge.status().unwrap().phase, Phase::RecoveryRequired);
        native.shutdown().unwrap();
    }

    #[test]
    fn recovery_reads_do_not_open_storage_or_grant_a_second_component() {
        let fixture = Fixture::new();
        assert!(
            fixture
                .native
                .handle(json!({"method":"ownership.acquire","storageId":"C:/arbitrary"}))
                .is_err()
        );
        assert!(fixture.native.handle(json!({"method":"ownership.acquire","storageId":STORAGE_ID,"path":"C:/arbitrary"})).is_err());
        let lease = fixture.acquire();
        let snapshot = fixture
            .native
            .handle(bound(&lease, "recovery.read", json!({})))
            .unwrap();
        assert_eq!(snapshot["schemaVersion"], "empty");
        assert_eq!(snapshot["hasInterruptedWork"], false);
        assert_eq!(snapshot["projectSession"], "7");
        assert_eq!(snapshot["blockedReason"], Value::Null);
        assert!(
            !fixture
                .bridge
                .owner
                .storage_root()
                .join(DATABASE_FILE_NAME)
                .exists()
        );
        assert!(
            !fixture
                .bridge
                .owner
                .storage_root()
                .join(OPERATIONS_FILE_NAME)
                .exists()
        );
        assert_eq!(
            fixture.bridge.status().unwrap().phase,
            Phase::RecoveryRequired
        );
        assert!(
            NativeSession::with_reader(
                Arc::clone(&fixture.bridge),
                "second".into(),
                Arc::new(|| Ok(None))
            )
            .is_err()
        );
        assert!(
            fixture
                .native
                .handle(json!({"method":"ownership.acquire","storageId":STORAGE_ID}))
                .is_err()
        );
        fixture.native.shutdown().unwrap();
    }

    #[test]
    fn a_page_cannot_approve_recovery_or_change_native_evidence() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        let snapshot = fixture.native.snapshot().unwrap();
        let fabricated = json!({"snapshotId":snapshot["snapshotId"],"decision":"continue","approvalId":"made-up"});
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":fabricated})
                ))
                .is_err()
        );
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "sqlite.open",
                    json!({"expectedSchemaVersion":2,"allowInitializeEmptyStore":true})
                ))
                .is_err()
        );
        let approval = fixture
            .native
            .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
            .unwrap();
        let mut forged = snapshot.clone();
        forged["projectRevision"] = json!("999");
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":forged,"approval":approval})
                ))
                .is_err()
        );
        assert_eq!(
            fixture.bridge.status().unwrap().phase,
            Phase::RecoveryRequired
        );
        assert!(
            !fixture
                .bridge
                .owner
                .storage_root()
                .join(DATABASE_FILE_NAME)
                .exists()
        );
        // The mismatched attempt consumed the one-shot intent.
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":approval})
                ))
                .is_err()
        );
        fixture.native.shutdown().unwrap();
    }

    #[test]
    fn a_native_approval_rechecks_project_and_file_contents_before_activation() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        let snapshot = fixture.native.snapshot().unwrap();
        let approval = fixture
            .native
            .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
            .unwrap();
        fixture.project.lock().unwrap().as_mut().unwrap().revision += 1;
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":approval})
                ))
                .is_err()
        );
        assert_eq!(
            fixture.bridge.status().unwrap().phase,
            Phase::RecoveryRequired
        );

        let snapshot = fixture.native.snapshot().unwrap();
        let approval = fixture
            .native
            .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
            .unwrap();
        let path = fixture
            .project
            .lock()
            .unwrap()
            .as_ref()
            .unwrap()
            .path
            .clone();
        // Same native revision, different saved document: counts or path alone
        // cannot validate the previously displayed snapshot.
        fs::write(
            Path::new(&path).join("concat.json"),
            b"{\"project\":\"changed\"}",
        )
        .unwrap();
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":approval})
                ))
                .is_err()
        );
        assert_eq!(
            fixture.bridge.status().unwrap().phase,
            Phase::RecoveryRequired
        );
        fixture.native.shutdown().unwrap();
    }

    #[test]
    fn no_open_project_is_readable_but_cannot_enable_execution() {
        let fixture = Fixture::new();
        fixture.project.lock().unwrap().take();
        let lease = fixture.acquire();
        let snapshot = fixture.native.snapshot().unwrap();
        assert_eq!(snapshot["projectSession"], "none");
        assert_eq!(snapshot["projectPath"], Value::Null);
        assert!(
            snapshot["blockedReason"]
                .as_str()
                .unwrap()
                .contains("agent.openProject")
        );
        assert!(
            fixture
                .native
                .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
                .is_err()
        );
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "sqlite.open",
                    json!({"expectedSchemaVersion":2,"allowInitializeEmptyStore":true})
                ))
                .is_err()
        );
        fixture.native.shutdown().unwrap();
    }

    #[test]
    fn revoked_database_can_rollback_and_close_but_page_cannot_release_os_owner() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        let database = fixture.open_database(&lease);
        let tx = fixture
            .native
            .handle(bound(
                &lease,
                "sqlite.begin",
                json!({"databaseId":database}),
            ))
            .unwrap();
        fixture.bridge.stop();
        assert!(fixture.native.handle(bound(&lease, "sqlite.exec", json!({
            "databaseId":database,"transactionId":tx["transactionId"],"sql":"CREATE TABLE late (value TEXT)",
        }))).is_err());
        fixture
            .native
            .handle(bound(
                &lease,
                "sqlite.rollback",
                json!({"databaseId":database,"transactionId":tx["transactionId"]}),
            ))
            .unwrap();
        fixture
            .native
            .handle(bound(
                &lease,
                "sqlite.close",
                json!({"databaseId":database}),
            ))
            .unwrap();
        let result = fixture
            .native
            .handle(bound(&lease, "ownership.drainAndRelease", json!({})))
            .unwrap();
        assert_eq!(result["released"], false);
        assert!(
            AgentBridge::acquire(
                &AppDirs::under(&fixture.directory.0),
                OpenProjects::default(),
                Exporter::new()
            )
            .is_err()
        );
        fixture.native.shutdown().unwrap();
        let next = AgentBridge::acquire(
            &AppDirs::under(&fixture.directory.0),
            OpenProjects::default(),
            Exporter::new(),
        )
        .unwrap();
        assert_eq!(next.status().unwrap().phase, Phase::RecoveryRequired);
        assert!(next.status().unwrap().generation > fixture.bridge.status().unwrap().generation);
        next.finish_handoff(Duration::ZERO).unwrap();
    }

    #[test]
    fn interrupted_tasks_without_native_project_bindings_block_both_decisions() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        let database = fixture.open_database(&lease);
        fixture
            .native
            .handle(bound(
                &lease,
                "sqlite.exec",
                json!({
                    "databaseId":database,
                    "sql":include_str!("../../../concat-agent/tests/fixtures/pi-schema-1.5.2.sql"),
                }),
            ))
            .unwrap();
        fixture.native.handle(bound(&lease, "sqlite.run", json!({
            "databaseId":database,
            "sql":"INSERT INTO tasks (id,conversation_id,kind,status,abort_requested,background,record) VALUES (1,1,'agent','pending',0,0,'{}')",
            "params":[],
        }))).unwrap();
        fixture.native.shutdown().unwrap();

        let bridge = Arc::new(
            AgentBridge::acquire(
                &AppDirs::under(&fixture.directory.0),
                OpenProjects::default(),
                Exporter::new(),
            )
            .unwrap(),
        );
        let project = Arc::clone(&fixture.project);
        let next = NativeSession::with_reader(
            Arc::clone(&bridge),
            random_capability().unwrap(),
            Arc::new(move || Ok(project.lock().unwrap().clone())),
        )
        .unwrap();
        next.handle(json!({"method":"ownership.acquire","storageId":STORAGE_ID}))
            .unwrap();
        let snapshot = next.snapshot().unwrap();
        assert_eq!(snapshot["schemaVersion"], 2);
        assert_eq!(snapshot["hasInterruptedWork"], true);
        assert_eq!(snapshot["canDiscardInterrupted"], false);
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
                .is_err()
        );
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .is_err()
        );
        assert_eq!(bridge.status().unwrap().phase, Phase::RecoveryRequired);
        assert!(next.state().unwrap().database.is_none());
        next.shutdown().unwrap();
    }

    #[test]
    fn explicit_discard_is_bound_to_all_project_conversations_and_grants_no_model_task() {
        let fixture = Fixture::with_bound_interrupted_task();
        fixture.native.shutdown().unwrap();
        let (bridge, next, lease) = fixture.reopen();
        let database = bridge.owner.storage_root().join(DATABASE_FILE_NAME);
        let bindings = bridge.owner.storage_root().join(CONVERSATIONS_FILE_NAME);
        let before_database = fs::read(&database).unwrap();
        let before_bindings = fs::read(&bindings).unwrap();
        let snapshot = next.snapshot().unwrap();
        assert_eq!(snapshot["hasInterruptedWork"], true);
        assert_eq!(snapshot["canDiscardInterrupted"], true);
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
                .is_err()
        );
        assert!(next.handle(bound(&lease, "ownership.confirm", json!({
            "snapshot":snapshot,"approval":{"snapshotId":snapshot["snapshotId"],"decision":"discard","approvalId":"fabricated"},
        }))).is_err());
        assert_eq!(bridge.status().unwrap().phase, Phase::RecoveryRequired);
        assert!(next.state().unwrap().database.is_none());
        let approval = next
            .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
            .unwrap();
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .is_err()
        );
        let grant = next
            .handle(bound(
                &lease,
                "ownership.confirm",
                json!({"snapshot":snapshot,"approval":approval}),
            ))
            .unwrap();
        assert_eq!(grant["discardConversationIds"], json!([1, 7, 9]));
        assert_eq!(grant["allowInitializeEmptyStore"], false);
        assert!(grant.get("networkPermit").is_none());
        assert!(next.tasks.network("no-native-task").is_err());
        assert!(
            next.tasks
                .authorize_tool(
                    &mut json!({"method":"tools/call","params":{"name":"concat_version"}}),
                    None
                )
                .is_err()
        );
        assert!(next.state().unwrap().database.is_none());
        assert_eq!(fs::read(database).unwrap(), before_database);
        assert_eq!(fs::read(bindings).unwrap(), before_bindings);
        assert!(
            next.handle(bound(
                &lease,
                "ownership.confirm",
                json!({"snapshot":snapshot,"approval":approval})
            ))
            .is_err()
        );
        next.shutdown().unwrap();
    }

    #[test]
    fn discard_rechecks_project_and_mapping_fingerprints_after_the_native_click() {
        for mutation in ["revision", "manifest", "bindings"] {
            let fixture = Fixture::with_bound_interrupted_task();
            fixture.native.shutdown().unwrap();
            let (bridge, next, lease) = fixture.reopen();
            let snapshot = next.snapshot().unwrap();
            let approval = next
                .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .unwrap();
            match mutation {
                "revision" => fixture.project.lock().unwrap().as_mut().unwrap().revision += 1,
                "manifest" => {
                    let path = fixture
                        .project
                        .lock()
                        .unwrap()
                        .as_ref()
                        .unwrap()
                        .path
                        .clone();
                    fs::write(
                        Path::new(&path).join("concat.json"),
                        b"{\"project\":\"replaced\"}",
                    )
                    .unwrap();
                }
                "bindings" => {
                    use std::io::Write;
                    // Even a change outside parsed row counts invalidates the
                    // exact file fingerprint captured by the displayed review.
                    fs::OpenOptions::new()
                        .append(true)
                        .open(bridge.owner.storage_root().join(CONVERSATIONS_FILE_NAME))
                        .unwrap()
                        .write_all(&[0])
                        .unwrap();
                }
                _ => unreachable!(),
            }
            assert!(
                next.handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":approval})
                ))
                .is_err(),
                "{mutation}"
            );
            assert_eq!(bridge.status().unwrap().phase, Phase::RecoveryRequired);
            assert!(next.state().unwrap().database.is_none());
            next.shutdown().unwrap();
        }
    }

    #[test]
    fn discard_review_hashes_the_actual_legacy_manifest_with_unchanged_identity() {
        let fixture = Fixture::with_bound_interrupted_task();
        let project = fixture.project.lock().unwrap().as_ref().unwrap().clone();
        let legacy = Path::new(&project.path).join("wolfcut.json");
        fs::rename(Path::new(&project.path).join("concat.json"), &legacy).unwrap();
        fixture.native.shutdown().unwrap();
        let (bridge, next, lease) = fixture.reopen();
        let snapshot = next.snapshot().unwrap();
        assert_eq!(snapshot["canDiscardInterrupted"], true);
        let approval = next
            .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
            .unwrap();
        let mut document: Value = serde_json::from_slice(&fs::read(&legacy).unwrap()).unwrap();
        document["project"] = json!("changed after the native review");
        fs::write(&legacy, serde_json::to_vec(&document).unwrap()).unwrap();
        assert_eq!(
            concat_host::project_identity::read_persisted(Path::new(&project.path))
                .unwrap()
                .as_deref(),
            Some(project.project_id.as_str())
        );
        assert!(
            next.handle(bound(
                &lease,
                "ownership.confirm",
                json!({"snapshot":snapshot,"approval":approval})
            ))
            .is_err()
        );
        assert_eq!(bridge.status().unwrap().phase, Phase::RecoveryRequired);
        assert!(next.state().unwrap().database.is_none());
        next.shutdown().unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn redirected_current_project_path_cannot_receive_a_discard_scope() {
        let fixture = Fixture::with_bound_interrupted_task();
        fixture.native.shutdown().unwrap();
        let original = fixture
            .project
            .lock()
            .unwrap()
            .as_ref()
            .unwrap()
            .path
            .clone();
        let link = fixture.directory.0.join("linked-project");
        std::os::unix::fs::symlink(&original, &link).unwrap();
        fixture.project.lock().unwrap().as_mut().unwrap().path = link.to_str().unwrap().into();
        let (_, next, _) = fixture.reopen();
        let snapshot = next.snapshot().unwrap();
        assert_eq!(snapshot["canDiscardInterrupted"], false);
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .is_err()
        );
        next.shutdown().unwrap();
    }

    #[test]
    fn discard_final_verification_is_single_use_and_requires_terminal_unchanged_native_facts() {
        for mutation in [
            "none",
            "unfinished",
            "revision",
            "manifest",
            "bindings",
            "journal",
        ] {
            let fixture = Fixture::with_bound_interrupted_task();
            fixture.native.shutdown().unwrap();
            let (bridge, next, lease) = fixture.reopen();
            let snapshot = next.snapshot().unwrap();
            let approval = next
                .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .unwrap();
            next.handle(bound(
                &lease,
                "ownership.confirm",
                json!({"snapshot":snapshot,"approval":approval}),
            ))
            .unwrap();
            let project = fixture.project.lock().unwrap().as_ref().unwrap().clone();
            assert!(!next.state().unwrap().execution_ready());
            let intent = crate::agent::tasks::SubmissionIntent {
                languages: crate::agent::tasks::TaskLanguages::default(),
                model: None,
                id: "must-not-start".into(),
                project: project.clone(),
                mode: crate::agent::tasks::TaskMode::Chat,
                input: "do not call a model".into(),
                ui_draft: String::new(),
                reference_keys: Vec::new(),
                selected: None,
                generation: None,
            };
            assert!(
                next.prepare_submission(&intent, Ok)
                    .unwrap_err()
                    .to_string()
                    .contains("agent.errorRecoveryPending")
            );
            let database = next
                .handle(bound(
                    &lease,
                    "sqlite.open",
                    json!({
                        "expectedSchemaVersion":PI_SCHEMA_VERSION,"allowInitializeEmptyStore":false,
                    }),
                ))
                .unwrap()["databaseId"]
                .as_str()
                .unwrap()
                .to_owned();
            // Exercise the final native verifier against real on-disk facts.
            // This is a fixture-only state update, not evidence of original Pi
            // cancellation; the runtime integration executes that actual path.
            if mutation != "unfinished" {
                next.handle(bound(&lease, "sqlite.run", json!({
                    "databaseId":database,"sql":"UPDATE tasks SET status='terminal', abort_requested=1 WHERE id=2", "params":[],
                }))).unwrap();
            }
            match mutation {
                "revision" => fixture.project.lock().unwrap().as_mut().unwrap().revision += 1,
                "manifest" => {
                    let path = concat_host::projects::manifest_path(Path::new(&project.path));
                    let mut document: Value =
                        serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
                    document["project"] = json!("edited during discard");
                    fs::write(path, serde_json::to_vec(&document).unwrap()).unwrap();
                }
                "bindings" => {
                    use std::io::Write;
                    fs::OpenOptions::new()
                        .append(true)
                        .open(bridge.owner.storage_root().join(CONVERSATIONS_FILE_NAME))
                        .unwrap()
                        .write_all(&[0])
                        .unwrap();
                }
                "journal" => {
                    let journal = bridge.journal.lock().unwrap().clone().unwrap();
                    let invocation = Invocation {
                        conversation_id: 1,
                        task_id: 2,
                        call_id: "unsettled-during-discard".into(),
                    };
                    let request = json!({"method":"edit.applyGuarded","path":project.path,"expectedSession":7,"expectedRevision":1});
                    journal
                        .prepare(&invocation, &request, &project.path, 7, 1)
                        .unwrap();
                }
                _ => {}
            }
            let result = next.handle(bound(&lease, "recovery.discardVerified", json!({})));
            if mutation == "none" {
                assert_eq!(result.unwrap(), json!({"verified":true}));
                assert!(next.state().unwrap().execution_ready());
            } else {
                assert!(result.is_err(), "{mutation}");
                assert!(!next.state().unwrap().execution_ready());
                assert!(
                    next.prepare_submission(&intent, Ok)
                        .unwrap_err()
                        .to_string()
                        .contains("agent.errorRecoveryPending")
                );
            }
            assert!(
                next.handle(bound(&lease, "recovery.discardVerified", json!({})))
                    .is_err()
            );
            assert!(next.tasks.network("no-model-authorization").is_err());
            next.shutdown().unwrap();
        }
    }

    #[test]
    fn a_live_project_copy_cannot_receive_a_discard_scope() {
        let fixture = Fixture::with_bound_interrupted_task();
        fixture.native.shutdown().unwrap();
        let original = fixture
            .project
            .lock()
            .unwrap()
            .as_ref()
            .unwrap()
            .path
            .clone();
        let copy = fixture.directory.0.join("copy");
        fs::create_dir(&copy).unwrap();
        fs::copy(
            Path::new(&original).join("concat.json"),
            copy.join("concat.json"),
        )
        .unwrap();
        fixture.project.lock().unwrap().as_mut().unwrap().path = copy.to_str().unwrap().into();
        let (_, next, _) = fixture.reopen();
        let snapshot = next.snapshot().unwrap();
        assert_eq!(snapshot["canDiscardInterrupted"], false);
        assert!(
            snapshot["blockedReason"]
                .as_str()
                .unwrap()
                .contains("agent.errorProjectIdentity")
        );
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .is_err()
        );
        next.shutdown().unwrap();
    }

    #[test]
    fn each_unsettled_native_edit_stage_requires_explicit_review_and_preserves_original_facts() {
        for stage in ["intent", "applied", "saved"] {
            let fixture = Fixture::with_bound_interrupted_task();
            let project = fixture.project.lock().unwrap().as_ref().unwrap().clone();
            {
                let journal = fixture.bridge.journal.lock().unwrap().clone().unwrap();
                let invocation = Invocation {
                    conversation_id: 1,
                    task_id: 2,
                    call_id: format!("discard-{stage}"),
                };
                let request = json!({"method":"edit.applyGuarded","path":project.path,"expectedSession":7,"expectedRevision":1});
                let concat_agent::operations::Admission::New(id) = journal
                    .prepare(&invocation, &request, &project.path, 7, 1)
                    .unwrap()
                else {
                    panic!("new intent")
                };
                if stage != "intent" {
                    journal
                        .record_receipt(id, 7, 2, &json!({"sessionId":7,"revision":2}))
                        .unwrap();
                }
                if stage == "saved" {
                    let document: Value = serde_json::from_slice(
                        &fs::read(Path::new(&project.path).join("concat.json")).unwrap(),
                    )
                    .unwrap();
                    assert_eq!(
                        fixture
                            .bridge
                            .record_saved(&project.path, 7, 2, &document)
                            .unwrap(),
                        1
                    );
                }
            }
            let counts = inspect_operations(&fixture.bridge.owner, &fixture.bridge.token).unwrap();
            assert_eq!(
                (
                    counts.needs_project_reconciliation,
                    counts.applied_not_saved,
                    counts.saved_not_notified
                ),
                match stage {
                    "intent" => (1, 0, 0),
                    "applied" => (0, 1, 0),
                    "saved" => (0, 0, 1),
                    _ => unreachable!(),
                },
            );
            fixture.native.shutdown().unwrap();
            let (bridge, next, lease) = fixture.reopen();
            let snapshot = next.snapshot().unwrap();
            assert_eq!(snapshot["canDiscardInterrupted"], true, "{stage}");
            assert_eq!(snapshot["hasInterruptedWork"], true);
            assert_eq!(snapshot["operationFacts"]["unreviewedCurrent"], 1);
            assert!(
                next.approve_clean_project(snapshot["snapshotId"].as_str().unwrap())
                    .unwrap()
                    .is_none()
            );
            assert!(
                next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
                    .is_err(),
                "legacy work without immutable native metadata cannot acquire today's task choices"
            );
            let approval = next
                .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "discard")
                .unwrap();
            let grant = next
                .handle(bound(
                    &lease,
                    "ownership.confirm",
                    json!({"snapshot":snapshot,"approval":approval}),
                ))
                .unwrap();
            assert_eq!(grant["reconciledOperations"], true);
            assert!(grant.get("networkPermit").is_none());
            assert!(grant.get("resumeTask").is_none());
            assert!(
                !next.state().unwrap().execution_ready(),
                "original local cleanup still needs final native verification"
            );
            assert_eq!(
                inspect_operations(&bridge.owner, &bridge.token).unwrap(),
                counts,
                "review does not turn unknown into applied or applied into saved"
            );
            assert_eq!(
                inspect_recovery(&bridge.owner, &bridge.token, &project.path)
                    .unwrap()
                    .unreviewed_current,
                0
            );
            next.shutdown().unwrap();
        }
    }

    #[test]
    fn reviewing_one_projects_facts_does_not_grant_storage_or_resume_other_projects() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        fixture.approve(&lease);
        let current = fixture.project.lock().unwrap().as_ref().unwrap().clone();
        let other = fixture.directory.0.join("other-project");
        fs::create_dir(&other).unwrap();
        fs::write(other.join("concat.json"), b"{\"project\":\"other\"}").unwrap();
        let journal = fixture.bridge.journal.lock().unwrap().clone().unwrap();
        for (path, call) in [
            (current.path.clone(), "current"),
            (other.to_string_lossy().into_owned(), "other"),
        ] {
            journal.prepare(&Invocation{conversation_id:1,task_id:2,call_id:call.into()},
                &json!({"method":"edit.applyGuarded","path":path,"expectedSession":7,"expectedRevision":1}),&path,7,1).unwrap();
        }
        drop(journal);
        fixture.native.shutdown().unwrap();
        let (bridge, next, lease) = fixture.reopen();
        let snapshot = next.snapshot().unwrap();
        assert_eq!(snapshot["canReviewCurrentProject"], true);
        assert_eq!(snapshot["canContinueInterrupted"], false);
        assert!(
            next.approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "continue")
                .is_err()
        );
        let approval = next
            .approve_from_ui(snapshot["snapshotId"].as_str().unwrap(), "review")
            .unwrap();
        let grant = next
            .handle(bound(
                &lease,
                "ownership.confirm",
                json!({"snapshot":snapshot,"approval":approval}),
            ))
            .unwrap();
        assert_eq!(grant["reviewedOnly"], true);
        assert_eq!(grant["remainingOtherOperations"], 1);
        assert!(grant.get("resumeTask").is_none());
        assert!(grant.get("discardConversationIds").is_none());
        assert!(
            next.handle(bound(
                &lease,
                "sqlite.open",
                json!({"expectedSchemaVersion":2,"allowInitializeEmptyStore":true})
            ))
            .is_err()
        );
        assert!(
            next.handle(bound(&lease, "recovery.resumeVerified", json!({})))
                .is_err()
        );
        assert!(!next.state().unwrap().execution_ready());
        let review = inspect_recovery(&bridge.owner, &bridge.token, &current.path).unwrap();
        assert_eq!(review.unreviewed_current, 0);
        assert_eq!(review.pending_other_projects, 1);
        assert_eq!(review.inspection.needs_project_reconciliation, 2);
        next.shutdown().unwrap();
    }

    #[test]
    fn real_protocol_handshake_does_not_grant_edit_authority() {
        let fixture = Fixture::new();
        let lease = fixture.acquire();
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "mcp.send",
                    json!({"message":{
                        "jsonrpc":"2.0","id":0,"method":"initialize",
                        "params":{"protocolVersion":"unreviewed","capabilities":{},
                            "clientInfo":{"name":"native-port-test","version":"1"}},
                    }})
                ))
                .is_err()
        );
        let reply = fixture
            .native
            .handle(bound(
                &lease,
                "mcp.send",
                json!({"message":{
                    "jsonrpc":"2.0","id":1,"method":"initialize",
                    "params":{"protocolVersion":"2025-11-25","capabilities":{},
                        "clientInfo":{"name":"native-port-test","version":"1"}},
                }}),
            ))
            .unwrap();
        assert_eq!(reply["result"]["protocolVersion"], "2025-11-25");
        fixture
            .native
            .handle(bound(
                &lease,
                "mcp.send",
                json!({"message":{
                    "jsonrpc":"2.0","method":"notifications/initialized",
                }}),
            ))
            .unwrap();
        assert_eq!(
            fixture.bridge.status().unwrap().phase,
            Phase::RecoveryRequired
        );
        assert!(
            fixture
                .native
                .handle(bound(
                    &lease,
                    "mcp.send",
                    json!({"message":{
                        "jsonrpc":"2.0","id":2,"method":"tools/call",
                        "params":{"name":"edit_apply_guarded","arguments":{}},
                    }})
                ))
                .is_err()
        );
        fixture.approve(&lease);
        assert!(
            fixture
                .native
                .handle(bound(&lease, "recovery.discardVerified", json!({})))
                .is_err()
        );
        // Recovery alone cannot substitute model arguments for original Pi
        // tool identity. This is refused before an edit intent exists.
        assert!(fixture.native.handle(bound(&lease, "mcp.send", json!({"message":{
            "jsonrpc":"2.0","id":3,"method":"tools/call",
            "params":{"name":"edit_apply_guarded","arguments":{},"_meta":{"callId":"forged"}},
        }}))).is_err());
        assert_eq!(
            inspect_operations(&fixture.bridge.owner, &fixture.bridge.token)
                .unwrap()
                .needs_project_reconciliation,
            0
        );
        fixture.native.shutdown().unwrap();
    }

    #[test]
    fn saved_completion_requires_an_actual_bound_page_acknowledgement() {
        for revoke_before_ack in [false, true] {
            let fixture = Fixture::new();
            let lease = fixture.acquire();
            assert!(
                fixture
                    .native
                    .take_saved_notifications()
                    .unwrap()
                    .is_empty()
            );
            fixture.approve(&lease);
            let id = {
                let journal = fixture.bridge.journal.lock().unwrap().clone().unwrap();
                let path = fixture
                    .project
                    .lock()
                    .unwrap()
                    .as_ref()
                    .unwrap()
                    .path
                    .clone();
                let invocation = Invocation {
                    conversation_id: 1,
                    task_id: 2,
                    call_id: "save-delivery".into(),
                };
                let request = json!({"method":"edit.applyGuarded","path":path,"expectedSession":7,"expectedRevision":1});
                let concat_agent::operations::Admission::New(id) =
                    journal.prepare(&invocation, &request, &path, 7, 1).unwrap()
                else {
                    panic!("new intent");
                };
                journal
                    .record_receipt(id, 7, 2, &json!({"sessionId":7,"revision":2}))
                    .unwrap();
                let document = json!({"project":"isolated"});
                assert_eq!(
                    fixture.bridge.record_saved(&path, 7, 2, &document).unwrap(),
                    1
                );
                id
            };
            let acknowledge = bound(
                &lease,
                "operation.acknowledge",
                json!({"operationId":id.to_string()}),
            );
            assert!(
                fixture.native.handle(acknowledge.clone()).is_err(),
                "guessing an id before delivery is refused"
            );
            let notifications = fixture.native.take_saved_notifications().unwrap();
            assert_eq!(notifications.len(), 1);
            assert_eq!(notifications[0]["operationId"], id.to_string());
            assert_eq!(notifications[0]["ownerHandle"], lease["handle"]);
            assert_eq!(notifications[0]["generation"], lease["generation"]);
            assert_eq!(
                inspect_operations(&fixture.bridge.owner, &fixture.bridge.token)
                    .unwrap()
                    .notified,
                0
            );
            let mut forged = acknowledge.clone();
            forged["generation"] = json!("0");
            assert!(fixture.native.handle(forged).is_err());
            if revoke_before_ack {
                fixture.bridge.stop();
                assert!(fixture.native.handle(acknowledge).is_err());
                assert!(fixture.native.take_saved_notifications().is_err());
            } else {
                fixture.native.handle(acknowledge.clone()).unwrap();
                assert_eq!(
                    inspect_operations(&fixture.bridge.owner, &fixture.bridge.token)
                        .unwrap()
                        .notified,
                    1
                );
                assert!(fixture.native.handle(acknowledge).is_err());
                assert!(
                    fixture
                        .native
                        .take_saved_notifications()
                        .unwrap()
                        .is_empty()
                );
            }
            fixture.native.shutdown().unwrap();
        }
    }

    #[test]
    fn read_only_fingerprinting_observes_revocation_between_blocks() {
        let fixture = Fixture::new();
        let path = fixture.directory.0.join("large-evidence");
        fs::write(&path, vec![7_u8; 256 * 1024]).unwrap();
        let checks = std::cell::Cell::new(0);
        let result = fingerprint(&path, &mut Sha256::new(), || {
            checks.set(checks.get() + 1);
            if checks.get() == 3 {
                fixture.bridge.stop();
            }
            fixture.native.check_owned()
        });
        assert!(result.is_err());
        assert_eq!(checks.get(), 3);
        assert_eq!(fixture.bridge.status().unwrap().phase, Phase::Draining);
        fixture.native.shutdown().unwrap();
    }
}
