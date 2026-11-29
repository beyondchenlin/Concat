// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native per-submission authority. Pi owns conversations, tasks and scheduling;
//! this module only binds one explicit UI action to its native project and limits.

include!("../../../concat-agent/shared/native_runtime/native_tasks.rs");

impl TaskLanguages {
    pub(crate) fn capture(content: Option<&str>) -> Self {
        Self::capture_for(crate::i18n::current(), content)
    }
}
impl NativeTasks {
    /// Reuse the exact common final task gate with the desktop's actual Studio.
    pub(crate) fn validate_edit(
        &self,
        studio: &crate::studio::Studio,
        session: u64,
        revision: u64,
    ) -> Result<(), String> {
        let current = studio.session.as_ref().ok_or("agent.openProject")?;
        let current = CurrentProject {
            project_id: current.project_identity().to_owned(),
            path: current.path().to_owned(),
            session_id: current.session_id(),
            revision: current.revision(),
        };
        self.validate_edit_context(
            &current,
            session,
            revision,
            studio.script.selection_settled(),
            studio.script.selected_binding().as_ref(),
        )
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use concat_agent::configuration::{ChannelDraft, ModelProtocol};
    use concat_agent::credentials::{CredentialError, CredentialScope, CredentialStore, Secret};
    use concat_agent::{Reconciliation, RecoveryDecision};
    use concat_api::{AppDirs, OpenProjects};
    use concat_host::export::Exporter;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicUsize, Ordering};

    const PROJECT: &str = "bkcat-project:0123456789abcdef0123456789abcdef";
    const OTHER_PROJECT: &str = "bkcat-project:fedcba9876543210fedcba9876543210";
    const CONVERSATION: u64 = 71;
    const TASK: &str = "isolated-native-task";
    const PERMIT: &str = "isolated-native-permit";

    #[test]
    fn mode_instructions_keep_read_only_and_native_edit_authority_distinct() {
        assert!(TaskMode::Chat.authority_instructions().contains("只读"));
        assert!(TaskMode::Script.authority_instructions().contains("只读"));
        let edit = TaskMode::Edit.authority_instructions();
        assert!(edit.contains("受控写入"));
        assert!(edit.contains("edit_apply_guarded"));
        assert!(edit.contains("原生审批"));
        assert!(edit.contains("调用工具触发原生批准卡"));
        assert!(edit.contains("批准前不会修改工程"));
        assert!(edit.contains("文字同意不替代原生批准票据"));
        assert!(edit.contains("明确仅要方案"));
        assert!(!edit.contains("只读"));
        assert!(
            !TaskMode::Chat
                .authority_instructions()
                .contains("edit_apply_guarded")
        );
        assert!(
            !TaskMode::Script
                .authority_instructions()
                .contains("edit_apply_guarded")
        );
    }

    #[test]
    fn user_display_metadata_keeps_the_complete_native_model_input_and_task_binding() {
        let display = "  请保留换行\n用户要求：这是我输入的正文。  ";
        let wrapped = format!(
            "原生当前工程上下文：{{\"projectId\":\"{PROJECT}\",\"expectedSession\":17,\"expectedRevision\":3}}\n任务权限：只读。\n{display}"
        );
        for mode in [TaskMode::Chat, TaskMode::Script, TaskMode::Edit] {
            let mut intent = SubmissionIntent {
                languages: crate::agent::tasks::TaskLanguages::default(),
                model: None,
                id: TASK.into(),
                project: CurrentProject {
                    project_id: PROJECT.into(),
                    path: "isolated-project".into(),
                    session_id: 17,
                    revision: 3,
                },
                mode,
                input: display.into(),
                ui_draft: display.into(),
                reference_keys: vec![],
                selected: None,
                generation: None,
            };
            let payload = intent.runtime_payload(&wrapped, PERMIT, Some(CONVERSATION));
            assert_eq!(payload["input"], wrapped);
            assert_eq!(payload["displayText"], display);
            assert_eq!(payload["taskId"], TASK);
            assert_eq!(payload["networkPermit"], PERMIT);
            assert_eq!(payload["mode"], mode.as_str());
            assert_eq!(payload["conversationId"], CONVERSATION);
            for legacy_draft in ["", " \n\t"] {
                intent.ui_draft = legacy_draft.into();
                let legacy = intent.runtime_payload(&wrapped, PERMIT, None);
                assert!(legacy.get("displayText").is_none());
                assert!(legacy.get("conversationId").is_none());
                assert_eq!(legacy["input"], wrapped);
            }
        }
    }

    #[test]
    fn oversized_user_display_is_rejected_before_another_task_or_credential_access() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let intent = SubmissionIntent {
            languages: crate::agent::tasks::TaskLanguages::default(),
            model: None,
            id: "not-admitted".into(),
            project: fixture.project(),
            mode: TaskMode::Chat,
            input: "valid short model input".into(),
            ui_draft: "字".repeat(256 * 1024 / 3 + 1),
            reference_keys: vec![],
            selected: None,
            generation: None,
        };
        let reads = fixture.credentials.reads.load(Ordering::SeqCst);
        assert_eq!(
            fixture.tasks.prepare(&intent, Ok).unwrap_err().to_string(),
            "runtime.inputTooLarge"
        );
        assert_eq!(fixture.credentials.reads.load(Ordering::SeqCst), reads);
        assert_eq!(
            fixture.tasks.task.lock().unwrap().as_ref().unwrap().id,
            TASK
        );
        fixture.network.check_current().unwrap();
    }

    #[test]
    fn empty_input_and_busy_task_keep_distinct_codes_without_admitting_work() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let reads = fixture.credentials.reads.load(Ordering::SeqCst);
        let mut intent = SubmissionIntent {
            languages: TaskLanguages::default(),
            model: None,
            id: "not-admitted".into(),
            project: fixture.project(),
            mode: TaskMode::Chat,
            input: " \n\t".into(),
            ui_draft: " \n\t".into(),
            reference_keys: vec![],
            selected: None,
            generation: None,
        };
        for language in ["en", "zh-Hans", "ja"] {
            intent.languages.interface_language = language.into();
            assert_eq!(
                fixture.tasks.prepare(&intent, Ok).unwrap_err().to_string(),
                "agent.enterRequest"
            );
        }
        intent.input = "A new valid request".into();
        intent.ui_draft = intent.input.clone();
        assert_eq!(
            fixture.tasks.prepare(&intent, Ok).unwrap_err().to_string(),
            "runtime.taskBusy"
        );
        assert_eq!(fixture.credentials.reads.load(Ordering::SeqCst), reads);
        assert_eq!(
            fixture.tasks.task.lock().unwrap().as_ref().unwrap().id,
            TASK
        );
        fixture.network.check_current().unwrap();
    }

    #[test]
    fn complete_frame_budget_precedes_vault_authority_and_allows_valid_retry() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let project = fixture.project();
        let snapshot = fixture.tasks.startup.lock().unwrap().clone().unwrap();
        fixture.tasks.abandon();
        let original_reads = fixture.credentials.reads.load(Ordering::SeqCst);
        let vault_opens = AtomicUsize::new(0);
        let draft = "\u{1}".repeat(200_000);
        let mut intent = SubmissionIntent {
            languages: crate::agent::tasks::TaskLanguages::default(),
            model: None,
            id: "bounded-native-input".into(),
            project: project.clone(),
            mode: TaskMode::Chat,
            input: draft.clone(),
            ui_draft: draft,
            reference_keys: vec![],
            selected: None,
            generation: None,
        };
        let encode = |payload| {
            crate::embedded::encode_frame(
                "actual-component-with-complete-envelope",
                json!({"id":format!("native:{}", u64::MAX),"payload":payload}),
            )
            .map_err(SubmissionError::from)
        };
        let Err(error) = fixture.tasks.admit_prepared(
            &intent,
            PreparedInput {
                project: project.clone(),
                snapshot: snapshot.clone(),
                input: format!("原生完整上下文\n{}", intent.input),
                conversation: None,
            },
            |payload| {
                // This bounded user/native input fits the larger current
                // bridge budget. Exercise a caller-owned complete-envelope
                // failure with explicit test padding, never a larger draft.
                let valid = encode(payload.clone())?;
                let limit = concat_agent::transport::MAX_BRIDGE_FRAME_BYTES;
                assert!(valid.len() < limit);
                crate::embedded::encode_frame(
                    "actual-component-with-complete-envelope",
                    json!({
                        "id": format!("native:{}", u64::MAX),
                        "payload": payload,
                        "fixtureEnvelopePadding": " ".repeat(limit),
                    }),
                )
                .map_err(SubmissionError::from)
            },
            || {
                vault_opens.fetch_add(1, Ordering::SeqCst);
                Ok(fixture.credentials.clone())
            },
        ) else {
            panic!("the oversized complete frame must be rejected before authority");
        };
        assert!(matches!(
            error,
            SubmissionError::RejectedInput("runtime.inputTooLarge")
        ));
        assert_eq!(vault_opens.load(Ordering::SeqCst), 0);
        assert_eq!(
            fixture.credentials.reads.load(Ordering::SeqCst),
            original_reads
        );
        assert!(fixture.tasks.task.lock().unwrap().is_none());
        assert!(fixture.tasks.network.lock().unwrap().is_none());
        assert_eq!(
            fixture.bridge.status().unwrap().phase,
            concat_agent::Phase::Ready
        );

        intent.input = "请解释当前工程，并保留我的换行。\n第二行。".into();
        intent.ui_draft = intent.input.clone();
        let full_input = format!("原生完整上下文\n{}", intent.input);
        let encoded = fixture
            .tasks
            .admit_prepared(
                &intent,
                PreparedInput {
                    project,
                    snapshot,
                    input: full_input.clone(),
                    conversation: None,
                },
                encode,
                || {
                    vault_opens.fetch_add(1, Ordering::SeqCst);
                    Ok(fixture.credentials.clone())
                },
            )
            .unwrap();
        let frame: Value = serde_json::from_str(&encoded).unwrap();
        assert_eq!(frame["payload"]["input"], full_input);
        assert_eq!(frame["payload"]["displayText"], intent.ui_draft);
        assert_eq!(frame["id"], format!("native:{}", u64::MAX));
        assert_eq!(vault_opens.load(Ordering::SeqCst), 1);
        assert_eq!(
            fixture.credentials.reads.load(Ordering::SeqCst),
            original_reads + 1
        );
        assert_eq!(
            fixture.tasks.task.lock().unwrap().as_ref().unwrap().id,
            intent.id
        );
        fixture
            .tasks
            .network
            .lock()
            .unwrap()
            .as_ref()
            .unwrap()
            .check_current()
            .unwrap();
        fixture.tasks.abandon();
    }

    struct Directory(PathBuf);
    impl Drop for Directory {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    // This is an isolated fake vault, never the platform credential store.
    // Its random test-only value is held in the zeroing Secret container and
    // never sent to a socket, written to the project or printed in assertions.
    struct Credentials {
        scope: CredentialScope,
        secret: Secret,
        reads: AtomicUsize,
    }
    impl CredentialStore for Credentials {
        fn read(&self, scope: &CredentialScope) -> Result<Option<Secret>, CredentialError> {
            if scope != &self.scope {
                return Err(CredentialError::InvalidScope);
            }
            self.reads.fetch_add(1, Ordering::SeqCst);
            Secret::new(self.secret.expose_secret().to_owned()).map(Some)
        }
        fn write(&self, _: &CredentialScope, _: &Secret) -> Result<(), CredentialError> {
            Err(CredentialError::Unavailable)
        }
        fn delete(&self, _: &CredentialScope) -> Result<(), CredentialError> {
            Err(CredentialError::Unavailable)
        }
    }

    struct Fixture {
        tasks: NativeTasks,
        network: Arc<ModelNetwork>,
        credentials: Arc<Credentials>,
        bridge: Arc<AgentBridge>,
        // Last field: all real SQLite/owner handles close before deletion.
        _directory: Directory,
    }

    // Reuse the existing isolated vault/network/task setup for runtime
    // completion tests. No platform credential store or model socket is used.
    fn seed_task(
        tasks: &NativeTasks,
        project: CurrentProject,
        mode: TaskMode,
        expected_conversation: Option<u64>,
    ) -> (Arc<ModelNetwork>, Arc<Credentials>) {
        let saved = tasks
            .store
            .save_channel(
                &tasks.store.load().unwrap(),
                None,
                ChannelDraft {
                    label: "Isolated task-authority fixture".into(),
                    protocol: ModelProtocol::OpenAiCompletions,
                    endpoint: "https://native-task.invalid/explicit/v1".into(),
                    model: "fixture-only".into(),
                    request_timeout_ms: 1_000,
                    max_output_tokens: 128,
                },
            )
            .unwrap();
        let id = saved.channels()[0].id.clone();
        let snapshot = tasks.store.select(&saved, Some(&id)).unwrap();
        let channel = snapshot.active().unwrap();
        let credentials = Arc::new(Credentials {
            scope: CredentialScope::new(channel.id.as_str(), &channel.service_origin().unwrap())
                .unwrap(),
            secret: Secret::new(random_capability().unwrap()).unwrap(),
            reads: AtomicUsize::new(0),
        });
        let network = Arc::new(
            ModelNetwork::authorize(
                Arc::clone(&tasks.bridge.owner),
                tasks.bridge.token.clone(),
                tasks.store.clone(),
                snapshot.clone(),
                credentials.clone(),
            )
            .unwrap(),
        );
        *tasks.startup.lock().unwrap() = Some(snapshot);
        *tasks.network.lock().unwrap() = Some(Arc::clone(&network));
        *tasks.task.lock().unwrap() = Some(AuthorizedTask {
            id: TASK.into(),
            permit: PERMIT.into(),
            project,
            mode,
            selected: (mode == TaskMode::Edit).then(|| VersionBinding {
                project_id: PROJECT.into(),
                document_id: "fixture-document".into(),
                version: 2,
                sha256: "a".repeat(64),
            }),
            expected_conversation,
            conversation: None,
            changed_by_native_tool: false,
            metadata: None,
            recovered_submission: None,
            network: Arc::clone(&network),
        });
        (network, credentials)
    }

    pub(crate) fn install_bound_edit_task(
        tasks: &NativeTasks,
        project: CurrentProject,
        id: &str,
        conversation: u64,
    ) {
        let _ = seed_task(tasks, project, TaskMode::Edit, Some(conversation));
        let mut slot = tasks.task.lock().unwrap();
        let task = slot.as_mut().unwrap();
        task.id = id.to_owned();
        task.conversation = Some(conversation);
        task.selected = None;
    }

    impl Fixture {
        fn new(mode: TaskMode, expected_conversation: Option<u64>) -> Self {
            let directory = Directory(std::env::temp_dir().join(format!(
                "bk-cat-task-authority-{}",
                random_capability().unwrap()
            )));
            std::fs::create_dir(&directory.0).unwrap();
            let dirs = AppDirs::under(&directory.0);
            let bridge = Arc::new(
                AgentBridge::acquire(&dirs, OpenProjects::default(), Exporter::new()).unwrap(),
            );
            bridge
                .confirm_recovery(
                    Reconciliation {
                        project_identity: PROJECT.into(),
                        project_revision: "3".into(),
                        session_revision: "1".into(),
                    },
                    RecoveryDecision::DiscardInterrupted,
                )
                .unwrap();
            let tasks = NativeTasks::new(Arc::clone(&bridge));
            let (network, credentials) = seed_task(
                &tasks,
                CurrentProject {
                    project_id: PROJECT.into(),
                    path: directory.0.join("project").to_string_lossy().into_owned(),
                    session_id: 17,
                    revision: 3,
                },
                mode,
                expected_conversation,
            );
            Self {
                tasks,
                network,
                credentials,
                bridge,
                _directory: directory,
            }
        }

        fn invocation(&self, conversation: u64) -> Invocation {
            Invocation {
                conversation_id: conversation,
                task_id: 89,
                call_id: "fixture-call".into(),
            }
        }

        fn message(&self, tool: &str) -> Value {
            let task = self.tasks.task.lock().unwrap();
            let task = task.as_ref().unwrap();
            json!({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
                "name":tool,"arguments":{"path":task.project.path,
                    "expectedSession":task.project.session_id,"expectedRevision":task.project.revision,
                    "command":{"op":"batch","commands":[]}}
            }})
        }

        fn authorize(&self, message: &mut Value, conversation: u64) -> Result<(), String> {
            self.tasks
                .authorize_tool(message, Some(&self.invocation(conversation)))
        }

        fn project(&self) -> CurrentProject {
            self.tasks
                .task
                .lock()
                .unwrap()
                .as_ref()
                .unwrap()
                .project
                .clone()
        }
    }

    fn write_native_identity(path: &Path, project_id: &str) {
        std::fs::create_dir_all(path).unwrap();
        std::fs::write(
            path.join("concat.json"),
            serde_json::to_vec(&json!({(concat_host::project_identity::FIELD): project_id}))
                .unwrap(),
        )
        .unwrap();
    }

    #[test]
    fn recovery_completion_requires_this_inputs_native_receipt_and_exact_saved_document() {
        use concat_agent::operations::{Admission, inspect_recovery};
        let fixture = Fixture::new(TaskMode::Chat, None);
        let project = fixture.project();
        write_native_identity(Path::new(&project.path), PROJECT);
        let original = fixture.tasks.startup.lock().unwrap().clone().unwrap();
        let channel = original.active().unwrap().clone();
        let metadata = DurableTaskMetadata {
            version: 1,
            mode: TaskMode::Edit,
            languages: TaskLanguages::default(),
            model: channel.clone(),
            model_configuration: runtime_configuration_for(
                &fixture.tasks.store,
                &original,
                &channel,
            ),
            input: "original edit".into(),
            ui_draft: "original edit".into(),
            selected: None,
            generation_snapshot: None,
        };
        let invocation = fixture.invocation(CONVERSATION);
        let mut scope = RecoveryTaskScope {
            snapshot: concat_agent::task_snapshots::TaskSnapshot {
                schema_version: 1,
                request_id: TASK.into(),
                conversation_id: CONVERSATION,
                project_id: PROJECT.into(),
                project_path: project.path.clone(),
                metadata: serde_json::to_value(&metadata).unwrap(),
            },
            submission_id: 22,
            task_ids: vec![89],
            invocations: vec![invocation.clone()],
            metadata,
        };
        let journal = fixture.bridge.journal.lock().unwrap().clone().unwrap();
        let request = json!({"method":"edit.applyGuarded","path":project.path,"expectedSession":17,"expectedRevision":3});
        let Admission::New(id) = journal
            .prepare(&invocation, &request, &project.path, 17, 3)
            .unwrap()
        else {
            panic!("new intent")
        };
        let inspect = || {
            inspect_recovery(&fixture.bridge.owner, &fixture.bridge.token, &project.path).unwrap()
        };
        assert!(
            !recovered_saved_change(&scope, &inspect()),
            "unknown intent is never success"
        );
        journal
            .record_receipt(id, 17, 4, &json!({"sessionId":17,"revision":4}))
            .unwrap();
        assert!(
            !recovered_saved_change(&scope, &inspect()),
            "applied without save is not recovered saved work"
        );
        let document: Value = serde_json::from_slice(
            &std::fs::read(Path::new(&project.path).join("concat.json")).unwrap(),
        )
        .unwrap();
        assert_eq!(
            journal
                .record_saved_document(&project.path, 17, 4, &document)
                .unwrap(),
            1
        );
        assert!(recovered_saved_change(&scope, &inspect()));
        scope.invocations[0].call_id = "another-input-call".into();
        assert!(
            !recovered_saved_change(&scope, &inspect()),
            "same conversation does not imply same original input"
        );
        scope.invocations[0] = invocation;
        std::fs::write(
            Path::new(&project.path).join("concat.json"),
            b"{\"changed-after-save\":true}",
        )
        .unwrap();
        assert!(
            !recovered_saved_change(&scope, &inspect()),
            "an overwritten document is not the proven saved output"
        );
        let early = Invocation {
            conversation_id: CONVERSATION,
            task_id: 90,
            call_id: "save-before-receipt".into(),
        };
        let Admission::New(_id)=journal.prepare(&early,&json!({"method":"edit.applyGuarded","path":project.path,"expectedSession":17,"expectedRevision":4}),&project.path,17,4).unwrap() else {panic!("early intent")};
        let document = json!({"changed-after-save":true});
        assert_eq!(
            journal
                .record_saved_document(&project.path, 17, 5, &document)
                .unwrap(),
            0
        );
        scope.invocations = vec![early];
        assert!(
            !recovered_saved_change(&scope, &inspect()),
            "an early save alone does not prove the operation applied"
        );
    }

    #[test]
    fn a_project_copy_cannot_restore_history_or_enter_task_preparation() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let original = fixture.project();
        write_native_identity(Path::new(&original.path), PROJECT);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();

        // First register through the pre-existing script-workspace entry, not
        // a second conversation-only identity table.
        let root = fixture
            .bridge
            .dirs
            .data
            .join("bk-cat")
            .join("script-workspaces");
        std::fs::create_dir_all(&root).unwrap();
        concat_agent::script_locations::with_project_location(
            &root,
            PROJECT,
            Path::new(&original.path),
            concat_host::project_identity::read_persisted,
            || Ok(()),
        )
        .unwrap();
        assert_eq!(
            fixture.tasks.latest_at(&original).unwrap(),
            Some(CONVERSATION)
        );

        let copy_path = fixture._directory.0.join("copy");
        std::fs::create_dir(&copy_path).unwrap();
        std::fs::copy(
            Path::new(&original.path).join("concat.json"),
            copy_path.join("concat.json"),
        )
        .unwrap();
        let copy = CurrentProject {
            path: copy_path.to_str().unwrap().into(),
            session_id: 18,
            ..original.clone()
        };
        assert!(fixture.tasks.latest_at(&copy).is_err());
        let admitted = std::cell::Cell::new(false);
        assert!(
            fixture
                .tasks
                .at_project_location(&copy, || {
                    admitted.set(true);
                    Ok(())
                })
                .is_err()
        );
        assert!(
            !admitted.get(),
            "the same preparation gate refuses before reading a saved script or granting network access"
        );
        assert_eq!(
            fixture.tasks.latest_at(&original).unwrap(),
            Some(CONVERSATION)
        );
        assert_eq!(fixture.credentials.reads.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn moving_the_native_project_keeps_its_conversation_without_rebinding() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let original = fixture.project();
        write_native_identity(Path::new(&original.path), PROJECT);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        assert_eq!(
            fixture.tasks.latest_at(&original).unwrap(),
            Some(CONVERSATION)
        );
        let moved_path = fixture._directory.0.join("moved");
        std::fs::rename(&original.path, &moved_path).unwrap();
        let moved = CurrentProject {
            path: moved_path.to_str().unwrap().into(),
            session_id: 18,
            ..original.clone()
        };
        assert_eq!(fixture.tasks.latest_at(&moved).unwrap(), Some(CONVERSATION));
        assert!(fixture.tasks.latest_at(&original).is_err());
        assert_eq!(
            inspect_latest(
                &fixture.bridge.owner,
                &fixture.bridge.token,
                PROJECT,
                "chat"
            )
            .unwrap(),
            Some(CONVERSATION)
        );
    }

    #[test]
    fn reusing_an_old_folder_for_another_project_does_not_reuse_its_messages() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let original = fixture.project();
        write_native_identity(Path::new(&original.path), PROJECT);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        assert_eq!(
            fixture.tasks.latest_at(&original).unwrap(),
            Some(CONVERSATION)
        );
        let moved_path = fixture._directory.0.join("moved");
        std::fs::rename(&original.path, &moved_path).unwrap();
        write_native_identity(Path::new(&original.path), OTHER_PROJECT);
        let replacement = CurrentProject {
            project_id: OTHER_PROJECT.into(),
            session_id: 18,
            ..original.clone()
        };
        assert_eq!(fixture.tasks.latest_at(&replacement).unwrap(), None);
        let moved = CurrentProject {
            path: moved_path.to_str().unwrap().into(),
            session_id: 19,
            ..original
        };
        assert_eq!(fixture.tasks.latest_at(&moved).unwrap(), Some(CONVERSATION));
        assert_eq!(fixture.tasks.latest_at(&replacement).unwrap(), None);
    }

    #[test]
    fn missing_or_replaced_native_identity_refuses_history_and_preparation() {
        let fixture = Fixture::new(TaskMode::Chat, None);
        let current = fixture.project();
        let path = Path::new(&current.path);
        std::fs::create_dir_all(path).unwrap();
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        for document in [
            json!({"name":"legacy without persistent identity"}),
            json!({(concat_host::project_identity::FIELD):OTHER_PROJECT}),
        ] {
            std::fs::write(
                path.join("concat.json"),
                serde_json::to_vec(&document).unwrap(),
            )
            .unwrap();
            assert!(fixture.tasks.latest_at(&current).is_err());
            let admitted = std::cell::Cell::new(false);
            assert!(
                fixture
                    .tasks
                    .at_project_location(&current, || {
                        admitted.set(true);
                        Ok(())
                    })
                    .is_err()
            );
            assert!(!admitted.get());
            assert_eq!(
                serde_json::from_slice::<Value>(&std::fs::read(path.join("concat.json")).unwrap())
                    .unwrap(),
                document
            );
        }
        assert_eq!(fixture.credentials.reads.load(Ordering::SeqCst), 1);
        assert_eq!(
            inspect_latest(
                &fixture.bridge.owner,
                &fixture.bridge.token,
                PROJECT,
                "chat"
            )
            .unwrap(),
            Some(CONVERSATION)
        );
    }

    #[test]
    fn reused_conversation_is_not_authority_until_native_bind_completes() {
        let fixture = Fixture::new(TaskMode::Chat, Some(CONVERSATION));
        assert!(fixture.tasks.network(PERMIT).is_err());
        for tool in [
            "concat_version",
            "project_get",
            "timeline_read",
            "edit_apply_guarded",
        ] {
            assert!(
                fixture
                    .authorize(&mut fixture.message(tool), CONVERSATION)
                    .is_err()
            );
        }
        assert!(!fixture.tasks.may_present(CONVERSATION, None));
        assert!(fixture.tasks.bind(TASK, CONVERSATION + 1).is_err());
        assert!(fixture.tasks.bind("other-task", CONVERSATION).is_err());
        assert!(fixture.tasks.network(PERMIT).is_err());

        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        assert!(fixture.tasks.network(PERMIT).is_ok());
        assert!(fixture.tasks.network("another-permit").is_err());
        assert!(fixture.tasks.may_present(CONVERSATION, None));
        assert_eq!(
            inspect_latest(
                &fixture.bridge.owner,
                &fixture.bridge.token,
                PROJECT,
                "chat"
            )
            .unwrap(),
            Some(CONVERSATION)
        );
        assert_eq!(fixture.credentials.reads.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn native_binding_refuses_cross_project_cross_mode_and_lossy_original_ids() {
        for (project, mode) in [(OTHER_PROJECT, "chat"), (PROJECT, "edit")] {
            let fixture = Fixture::new(TaskMode::Chat, None);
            let bindings =
                ConversationBindings::open(&fixture.bridge.owner, &fixture.bridge.token).unwrap();
            bindings.bind(project, mode, CONVERSATION).unwrap();
            drop(bindings);
            assert!(fixture.tasks.bind(TASK, CONVERSATION).is_err());
            assert_eq!(
                fixture.tasks.bind(TASK, 9_007_199_254_740_992).unwrap_err(),
                "runtime.invalidRequest"
            );
            assert!(fixture.tasks.network(PERMIT).is_err());
            assert_eq!(
                inspect_latest(&fixture.bridge.owner, &fixture.bridge.token, project, mode)
                    .unwrap(),
                Some(CONVERSATION)
            );
        }
    }

    #[test]
    fn chat_and_script_tasks_cannot_turn_read_tools_into_project_edits() {
        for mode in [TaskMode::Chat, TaskMode::Script] {
            let fixture = Fixture::new(mode, None);
            fixture.tasks.bind(TASK, CONVERSATION).unwrap();
            for tool in [
                "concat_version",
                "project_get",
                "timeline_read",
                "effects_list",
                "template_list",
            ] {
                let mut message = fixture.message(tool);
                if matches!(tool, "effects_list" | "template_list") {
                    message["params"]["arguments"] = json!({});
                }
                fixture.authorize(&mut message, CONVERSATION).unwrap();
                assert_eq!(
                    fixture
                        .authorize(&mut message, CONVERSATION + 1)
                        .unwrap_err(),
                    "permission.taskScope"
                );
                assert_eq!(
                    fixture
                        .tasks
                        .authorize_tool(&mut message, None)
                        .unwrap_err(),
                    "permission.missingInvocation"
                );
            }
            let mut filtered_effects = fixture.message("effects_list");
            filtered_effects["params"]["arguments"] = json!({"kind":"effect"});
            fixture
                .authorize(&mut filtered_effects, CONVERSATION)
                .unwrap();
            for tool in ["effects_list", "template_list"] {
                // A model cannot smuggle another project's path or arbitrary
                // input through globally read-only metadata tools.
                assert_eq!(
                    fixture
                        .authorize(&mut fixture.message(tool), CONVERSATION)
                        .unwrap_err(),
                    "permission.invalidArguments"
                );
            }
            for tool in ["edit_apply_guarded", "project_delete", "media_upload"] {
                assert_eq!(
                    fixture
                        .authorize(&mut fixture.message(tool), CONVERSATION)
                        .unwrap_err(),
                    if tool == "edit_apply_guarded" {
                        "permission.readOnlyTask"
                    } else {
                        "permission.taskScope"
                    }
                );
            }
            for tool in ["project_get", "timeline_read"] {
                let mut message = fixture.message(tool);
                message["params"]["arguments"]["path"] = json!("another-project");
                assert_eq!(
                    fixture.authorize(&mut message, CONVERSATION).unwrap_err(),
                    "permission.taskScope"
                );
            }
        }
    }

    #[test]
    fn direct_edit_needs_exact_project_but_only_template_needs_selected_script() {
        let fixture = Fixture::new(TaskMode::Edit, None);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        let valid = fixture.message("edit_apply_guarded");
        let mut admitted = valid.clone();
        fixture.authorize(&mut admitted, CONVERSATION).unwrap();
        assert_eq!(
            admitted, valid,
            "native admission never rewrites a stale plan into a current one"
        );
        for (field, wrong) in [
            ("path", json!("another-project")),
            ("expectedSession", json!(18)),
            ("expectedRevision", json!(4)),
            ("expectedSession", json!("17")),
        ] {
            let mut message = valid.clone();
            message["params"]["arguments"][field] = wrong;
            assert_eq!(
                fixture.authorize(&mut message, CONVERSATION).unwrap_err(),
                if field == "path" {
                    "permission.taskScope"
                } else {
                    "permission.editContextChanged"
                }
            );
        }
        // A selected version permits the full-video template path.
        let mut selected_template = valid.clone();
        selected_template["params"]["arguments"]["command"] =
            json!({"op":"applySingleMainTemplate","plan":{}});
        fixture
            .authorize(&mut selected_template, CONVERSATION)
            .unwrap();
        // Without a selected version, ordinary exact edits still work.
        fixture
            .tasks
            .task
            .lock()
            .unwrap()
            .as_mut()
            .unwrap()
            .selected = None;
        fixture.authorize(&mut valid.clone(), CONVERSATION).unwrap();
        // A model cannot hide a full-video template inside a direct edit.
        assert!(
            fixture
                .authorize(&mut selected_template, CONVERSATION)
                .is_err()
        );
        let mut nested_template = valid;
        nested_template["params"]["arguments"]["command"] = json!({
            "op":"batch", "commands":[
                {"op":"addCaption", "text":"safe"},
                {"op":"applySingleMainTemplate", "plan":{}}
            ]
        });
        assert!(
            fixture
                .authorize(&mut nested_template, CONVERSATION)
                .is_err()
        );
    }

    #[test]
    fn stop_owner_retirement_and_configuration_change_invalidate_bound_task() {
        for reason in ["stop", "owner", "configuration"] {
            let fixture = Fixture::new(TaskMode::Edit, None);
            fixture.tasks.bind(TASK, CONVERSATION).unwrap();
            match reason {
                "stop" => fixture.tasks.cancel(),
                "owner" => fixture.bridge.stop(),
                _ => {
                    let prior = fixture.tasks.store.load().unwrap();
                    let bound = prior.active().unwrap().clone();
                    let unselected = fixture.tasks.store.select(&prior, None).unwrap();
                    assert!(unselected.active().is_none());
                    // The application default is independent of the captured
                    // task. Only a change to its actual connection revokes it.
                    fixture.network.check_current().unwrap();
                    fixture.tasks.bind(TASK, CONVERSATION).unwrap();
                    fixture
                        .authorize(&mut fixture.message("project_get"), CONVERSATION)
                        .unwrap();
                    let changed = fixture
                        .tasks
                        .store
                        .save_channel(
                            &unselected,
                            Some(&bound.id),
                            ChannelDraft {
                                label: bound.label.clone(),
                                protocol: bound.protocol,
                                endpoint: bound.endpoint.clone(),
                                model: bound.model.clone(),
                                request_timeout_ms: bound.request_timeout_ms + 1,
                                max_output_tokens: bound.max_output_tokens,
                            },
                        )
                        .unwrap();
                    assert_ne!(changed.channel(&bound.id).unwrap().version, bound.version);
                }
            }
            assert!(fixture.network.check_current().is_err());
            assert!(fixture.tasks.bind(TASK, CONVERSATION).is_err());
            for tool in ["concat_version", "project_get", "edit_apply_guarded"] {
                assert!(
                    fixture
                        .authorize(&mut fixture.message(tool), CONVERSATION)
                        .is_err()
                );
            }
            // Capturing a network object for cleanup grants no new admission.
            assert!(
                fixture
                    .tasks
                    .network(PERMIT)
                    .unwrap()
                    .check_current()
                    .is_err()
            );
            assert_eq!(fixture.credentials.reads.load(Ordering::SeqCst), 1);
        }
    }

    #[test]
    fn completion_is_correlated_once_and_revokes_existing_network_handles() {
        let fixture = Fixture::new(TaskMode::Script, None);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        assert!(fixture.tasks.finish("another-task", CONVERSATION).is_err());
        assert!(fixture.tasks.finish(TASK, CONVERSATION + 1).is_err());
        fixture.network.check_current().unwrap();
        assert!(!fixture.tasks.finish(TASK, CONVERSATION).unwrap());
        assert!(fixture.network.check_current().is_err());
        assert!(fixture.tasks.network(PERMIT).is_err());
        assert!(fixture.tasks.bind(TASK, CONVERSATION).is_err());
        assert!(fixture.tasks.finish(TASK, CONVERSATION).is_err());
        assert!(!fixture.tasks.may_present(CONVERSATION, None));
        assert!(fixture.tasks.may_present(CONVERSATION, Some(CONVERSATION)));
    }

    #[test]
    fn model_prose_and_unrecorded_tool_replies_do_not_count_as_native_edits() {
        let fixture = Fixture::new(TaskMode::Edit, None);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        let invocation = fixture.invocation(CONVERSATION);
        let reply = json!({"sessionId":17,"revision":4,"applied":true});
        let response = json!({"jsonrpc":"2.0","id":1,"result":{
            "isError":false,"structuredContent":reply,
        }});
        assert_eq!(
            fixture
                .tasks
                .record_edit_result(&invocation, &response)
                .unwrap_err(),
            "runtime.editReceiptUnconfirmed",
            "a fabricated positive result cannot bypass the operation journal"
        );
        assert_eq!(
            fixture
                .tasks
                .record_edit_result(&invocation, &json!({"result":{"isError":false}}))
                .unwrap_err(),
            "runtime.editReceiptUnconfirmed"
        );
        fixture
            .tasks
            .record_edit_result(
                &invocation,
                &json!({"result":{"isError":true,"structuredContent":reply}}),
            )
            .unwrap();
        fixture
            .tasks
            .record_edit_result(
                &invocation,
                &json!({"result":{"isError":false,"structuredContent":{
                    "sessionId":17,"revision":3
                }}}),
            )
            .unwrap();
        assert!(!fixture.tasks.finish(TASK, CONVERSATION).unwrap());
    }

    #[test]
    fn only_an_original_bound_and_persisted_changed_edit_marks_completion() {
        let fixture = Fixture::new(TaskMode::Edit, None);
        fixture.tasks.bind(TASK, CONVERSATION).unwrap();
        let invocation = fixture.invocation(CONVERSATION);
        let project = fixture.project();
        let journal = fixture.bridge.journal.lock().unwrap().clone().unwrap();
        let request = json!({"method":"edit.applyGuarded","path":project.path,
            "expectedSession":project.session_id,"expectedRevision":project.revision,
            "command":{"op":"batch","commands":[]}});
        let operation = match journal
            .prepare(
                &invocation,
                &request,
                &project.path,
                project.session_id,
                project.revision,
            )
            .unwrap()
        {
            concat_agent::operations::Admission::New(id) => id,
            other => panic!("new original Pi call expected: {other:?}"),
        };
        let native_reply = json!({
            "sessionId":project.session_id, "revision":project.revision + 1,
            "canUndo":true, "canRedo":false,
            "settings":{"name":"reviewed-project","width":1920,"height":1080,
                "rateNum":30,"rateDen":1},
            "project":{"activeTimelineId":"main","media":[],"timelines":[{
                "id":"main","name":"Main","tracks":[],"clips":[]
            }]}
        });
        let summary = concat_mcp::summary::view(&native_reply);
        assert_ne!(
            native_reply, summary,
            "real native receipts are not MCP summaries"
        );
        let response = json!({"result":{"isError":false,"structuredContent":summary}});
        assert_eq!(
            fixture
                .tasks
                .record_edit_result(&invocation, &response)
                .unwrap_err(),
            "runtime.editReceiptUnconfirmed"
        );
        journal
            .record_receipt(
                operation,
                project.session_id,
                project.revision + 1,
                &native_reply,
            )
            .unwrap();
        let forged = Invocation {
            call_id: "not-the-original-call".into(),
            ..invocation.clone()
        };
        assert_eq!(
            fixture
                .tasks
                .record_edit_result(&forged, &response)
                .unwrap_err(),
            "runtime.editReceiptUnconfirmed"
        );
        let cross_conversation = Invocation {
            conversation_id: CONVERSATION + 1,
            ..invocation.clone()
        };
        assert_eq!(
            fixture
                .tasks
                .record_edit_result(&cross_conversation, &response)
                .unwrap_err(),
            "runtime.editReceiptUnconfirmed"
        );
        let mut inaccurate = response.clone();
        inaccurate["result"]["structuredContent"]["timeline"]["id"] = json!("forged");
        assert_eq!(
            fixture
                .tasks
                .record_edit_result(&invocation, &inaccurate)
                .unwrap_err(),
            "runtime.editReceiptUnconfirmed"
        );
        fixture
            .tasks
            .record_edit_result(&invocation, &response)
            .unwrap();
        assert!(fixture.tasks.finish(TASK, CONVERSATION).unwrap());
    }
}

#[cfg(test)]
mod reply_language_tests {
    use super::TaskLanguages;

    #[test]
    fn automatic_reply_policy_accepts_legacy_recovery_metadata_without_locale_injection() {
        let current = TaskLanguages::capture(Some("ja"));
        assert_eq!(current.reply_language, "auto");
        assert_eq!(current.content_language, "ja");
        assert!(current.validate().is_ok());
        let mut legacy = current.clone();
        legacy.reply_language = "de".into();
        assert!(legacy.validate().is_ok());
        legacy.reply_language = "arbitrary prompt".into();
        assert!(legacy.validate().is_err());
        let mut invalid_content = current;
        invalid_content.content_language = "auto".into();
        assert!(invalid_content.validate().is_err());
    }
}
