// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use crate::configuration::{ChannelDraft, ConfigurationStore, ModelProtocol};
use crate::conversations::ConversationBindings;
use crate::operations::OperationJournal;
use crate::{Phase, Reconciliation, RecoveryDecision, SessionOwner};

struct Fixture {
    _root: tempfile::TempDir,
    plan: ProfilePlan,
    project: String,
}
impl Fixture {
    fn new() -> Self {
        Self::under(&std::env::temp_dir())
    }
    fn under(parent: &Path) -> Self {
        let root = tempfile::Builder::new()
            .prefix("profile-source-")
            .tempdir_in(parent)
            .unwrap();
        let config = root.path().join("engine-home");
        let data = config.clone();
        let target = root.path().join("new-profiles");
        for path in [&config, &target] {
            fs::create_dir(path).unwrap();
        }
        let project = root.path().join("existing-project");
        fs::create_dir(&project).unwrap();
        fs::write(project.join("concat.json"),b"{\"bkCatProjectId\":\"bkcat-project:0123456789abcdef0123456789abcdef\",\"synthetic\":true}").unwrap();
        let project = project.to_str().unwrap().to_owned();
        fs::write(config.join("settings.json"),serde_json::to_vec(&json!({"downloadSource":"modelscope","downloadBase":"https://example.invalid/models","newProjectDefaults":{"width":1280,"height":720,"matchMedia":false},"server":{"enabled":true,"token":"synthetic-secret-never-export","listen":"0.0.0.0:7420"},"unknownFutureSecret":"synthetic-unknown-secret"})).unwrap()).unwrap();
        fs::write(config.join("recents.json"),serde_json::to_vec(&json!([{"path":project,"name":"Synthetic project","width":1920,"height":1080,"rateNum":24,"rateDen":1,"openedAt":0}])).unwrap()).unwrap();
        fs::create_dir_all(data.join("whisper-models")).unwrap();
        fs::write(
            data.join("whisper-models/tiny.bin"),
            b"synthetic model bytes",
        )
        .unwrap();
        fs::create_dir_all(data.join("voices")).unwrap();
        fs::write(data.join("voices/synthetic.wav"), b"synthetic voice bytes").unwrap();
        fs::create_dir_all(config.join("templates").join("empty-template-folder")).unwrap();
        let config_store = ConfigurationStore::new(config.join(CHANNELS));
        let snapshot = config_store
            .save_channel(
                &config_store.load().unwrap(),
                None,
                ChannelDraft {
                    label: "Synthetic connection".into(),
                    protocol: ModelProtocol::OpenAiCompletions,
                    endpoint: "https://example.invalid/v1".into(),
                    model: "synthetic-model".into(),
                    request_timeout_ms: 60000,
                    max_output_tokens: 1024,
                },
            )
            .unwrap();
        let session = data.join(SESSION);
        fs::create_dir_all(&session).unwrap();
        fs::write(
            session.join(PI),
            include_bytes!("../../tests/fixtures/pi-recovery-1.5.2.sqlite3"),
        )
        .unwrap();
        let pi = open_db(&session.join(PI), false).unwrap();
        let conversation: i64 = pi
            .query_row(
                "SELECT id FROM conversations ORDER BY id LIMIT 1",
                [],
                |row| row.get(0),
            )
            .unwrap();
        drop(pi);
        let conversation = u64::try_from(conversation).unwrap();
        let owner = SessionOwner::acquire(&session).unwrap();
        owner
            .confirm_recovery(
                &owner.token(),
                Reconciliation {
                    project_identity: "synthetic-project".into(),
                    project_revision: "1".into(),
                    session_revision: "1".into(),
                },
                RecoveryDecision::DiscardInterrupted,
            )
            .unwrap();
        let project_id = "bkcat-project:0123456789abcdef0123456789abcdef";
        let bindings = ConversationBindings::open(&owner, &owner.token()).unwrap();
        bindings.bind(project_id, "edit", conversation).unwrap();
        drop(bindings);
        let journal = OperationJournal::open(&owner, &owner.token()).unwrap();
        drop(journal);
        drop(owner);
        let scripts = data.join(SCRIPTS);
        fs::create_dir_all(&scripts).unwrap();
        let store = crate::scripts::ScriptStore::open(&scripts).unwrap();
        store
            .create(project_id, "Synthetic retained script")
            .unwrap();
        drop(store);
        let locations = scripts.join("project-locations");
        fs::create_dir(&locations).unwrap();
        fs::write(
            locations.join(format!("{:x}.json", Sha256::digest(project_id.as_bytes()))),
            serde_json::to_vec(&json!({"format":1,"project_id":project_id,"path":project}))
                .unwrap(),
        )
        .unwrap();
        let snapshots = session.join("native-task-snapshots-v1");
        fs::create_dir(&snapshots).unwrap();
        let request = "synthetic-request";
        let task = crate::task_snapshots::TaskSnapshot {
            schema_version: 1,
            request_id: request.into(),
            conversation_id: conversation,
            project_id: project_id.into(),
            project_path: project.clone(),
            metadata: json!({"model":snapshot.channels()[0]}),
        };
        fs::write(
            snapshots.join(format!("{:x}.json", Sha256::digest(request.as_bytes()))),
            serde_json::to_vec(&task).unwrap(),
        )
        .unwrap();
        let plan = ProfilePlan {
            source: ProfileSource { config, data },
            destination_parent: target,
            destination_name: "import-one".into(),
            include_session_history: true,
            include_models: true,
            mobile_ui: MobilePreferences::new("hu").unwrap(),
        };
        Self {
            _root: root,
            plan,
            project,
        }
    }
    fn source_bytes(&self) -> BTreeMap<PathBuf, Vec<u8>> {
        fn read(at: &Path, into: &mut BTreeMap<PathBuf, Vec<u8>>) {
            for entry in fs::read_dir(at).unwrap() {
                let path = entry.unwrap().path();
                if path.is_dir() {
                    read(&path, into);
                } else {
                    into.insert(path.clone(), fs::read(path).unwrap());
                }
            }
        }
        let mut result = BTreeMap::new();
        read(&self.plan.source.config, &mut result);
        read(&self.plan.source.data, &mut result);
        result
    }
    fn target(&self) -> PathBuf {
        self.plan
            .destination_parent
            .join(&self.plan.destination_name)
    }
}


fn add_pending_operation(fixture: &Fixture) -> u64 {
    let session = fixture.plan.source.data.join(SESSION);
    let pi = open_db(&session.join(PI), true).unwrap();
    let conversation: i64 = pi
        .query_row(
            "SELECT id FROM conversations ORDER BY id LIMIT 1",
            [],
            |row| row.get(0),
        )
        .unwrap();
    pi.execute("INSERT INTO tasks(id,conversation_id,kind,status,abort_requested,background,record) VALUES(99002,?1,'pi.tool','running',0,0,?2)",
        rusqlite::params![conversation,json!({"id":99002,"conversationId":conversation,"kind":"pi.tool","version":4,"input":{"kind":"model","callId":"review-call"},"state":{"status":"running"}}).to_string()]).unwrap();
    pi.execute_batch("INSERT INTO record_ids(id,record_type) VALUES(99002,'task'); UPDATE durable_metadata SET next_id='99003'").unwrap();
    drop(pi);
    let journal = open_db(&session.join(OPERATIONS), true).unwrap();
    let request = json!({"method":"edit.applyGuarded","path":fixture.project,"expectedSession":1,"expectedRevision":1});
    journal.execute("INSERT INTO operations(conversation,task,call,request,project,session,expected_revision) VALUES(?1,'99002','review-call',?2,?3,'1','1')",rusqlite::params![conversation.to_string(),request.to_string(),fixture.project]).unwrap();
    journal.last_insert_rowid() as u64
}

#[test]
fn wal_only_committed_changes_are_included_without_altering_the_source() {
    let fixture = Fixture::new();
    let session = fixture.plan.source.data.join(SESSION);
    let scripts = fixture.plan.source.data.join(SCRIPTS);
    let paths = [
        session.join(PI),
        session.join(BINDINGS),
        session.join(OPERATIONS),
        scripts.join(SCRIPT_DB),
    ];
    let connections = paths
        .iter()
        .map(|path| {
            let connection = open_db(path, true).unwrap();
            connection
                .pragma_update(None, "journal_mode", "WAL")
                .unwrap();
            connection
                .pragma_update(None, "wal_autocheckpoint", 0)
                .unwrap();
            connection
        })
        .collect::<Vec<_>>();
    let project_id = "bkcat-project:0123456789abcdef0123456789abcdef";
    connections[0]
        .execute(
            "INSERT INTO conversations(id,record) VALUES(99001,?1)",
            [json!({"id":99001}).to_string()],
        )
        .unwrap();
    connections[0].execute("INSERT INTO tasks(id,conversation_id,kind,status,abort_requested,background,record) VALUES(99002,99001,'pi.tool','running',0,0,?1)",
        [json!({"id":99002,"conversationId":99001,"kind":"pi.tool","version":4,"input":{"kind":"model","callId":"wal-call"},"state":{"status":"running"}}).to_string()]).unwrap();
    connections[0].execute_batch("INSERT INTO record_ids(id,record_type) VALUES(99001,'conversation'),(99002,'task'); UPDATE durable_metadata SET next_id='99003'").unwrap();
    connections[1].execute("INSERT INTO conversation_bindings(conversation_id,project_id,mode) VALUES(99001,?1,'edit')",[project_id]).unwrap();
    let request = json!({"method":"edit.applyGuarded","path":fixture.project,"expectedSession":1,"expectedRevision":1});
    connections[2].execute("INSERT INTO operations(conversation,task,call,request,project,session,expected_revision) VALUES('99001','99002','wal-call',?1,?2,'1','1')",rusqlite::params![request.to_string(),fixture.project]).unwrap();
    let document: String = connections[3]
        .query_row(
            "SELECT document_id FROM script_documents WHERE project_id=?1",
            [project_id],
            |row| row.get(0),
        )
        .unwrap();
    let content = "Script version committed only in its WAL";
    connections[3]
        .execute(
            "INSERT INTO script_versions(document_id,version,content,sha256) VALUES(?1,2,?2,?3)",
            rusqlite::params![
                document,
                content,
                format!("{:x}", Sha256::digest(content.as_bytes()))
            ],
        )
        .unwrap();
    connections[3]
        .execute(
            "UPDATE script_documents SET revision=2,head_version=2 WHERE document_id=?1",
            [document],
        )
        .unwrap();
    let mut bytes = Vec::new();
    for path in &paths {
        for suffix in ["", "-wal", "-shm"] {
            let p = path.with_file_name(format!(
                "{}{suffix}",
                path.file_name().unwrap().to_string_lossy()
            ));
            let content = fs::read(&p).unwrap();
            if suffix == "-wal" {
                assert!(
                    content.len() > 32,
                    "each of the four databases has committed WAL frames"
                );
            }
            bytes.push((p, content));
        }
    }
    drop(connections);
    for (path, bytes) in bytes {
        fs::write(path, bytes).unwrap();
    }
    let before = fixture.source_bytes();
    let outcome = snapshot_profile(&fixture.plan, &AtomicBool::new(false)).unwrap();
    assert_eq!(fixture.source_bytes(), before);
    let connection = open_db(&outcome.data.join(SESSION).join(PI), false).unwrap();
    assert_eq!(
        connection
            .query_row(
                "SELECT count(*) FROM tasks WHERE id=99002 AND conversation_id=99001",
                [],
                |row| row.get::<_, i64>(0)
            )
            .unwrap(),
        1
    );
    let connection = open_db(&outcome.data.join(SESSION).join(BINDINGS), false).unwrap();
    assert_eq!(
        connection
            .query_row(
                "SELECT project_id FROM conversation_bindings WHERE conversation_id=99001",
                [],
                |row| row.get::<_, String>(0)
            )
            .unwrap(),
        project_id
    );
    let connection = open_db(&outcome.data.join(SESSION).join(OPERATIONS), false).unwrap();
    assert_eq!(
        connection
            .query_row(
                "SELECT count(*) FROM operations WHERE conversation='99001' AND task='99002'",
                [],
                |row| row.get::<_, i64>(0)
            )
            .unwrap(),
        1
    );
    let connection = open_db(&outcome.data.join(SCRIPTS).join(SCRIPT_DB), false).unwrap();
    assert_eq!(
        connection
            .query_row(
                "SELECT content FROM script_versions WHERE version=2",
                [],
                |row| row.get::<_, String>(0)
            )
            .unwrap(),
        content
    );
    for path in [
        format!("{SESSION}/{PI}"),
        format!("{SESSION}/{BINDINGS}"),
        format!("{SESSION}/{OPERATIONS}"),
        format!("{SCRIPTS}/{SCRIPT_DB}"),
    ] {
        assert!(!outcome.data.join(format!("{path}-wal")).exists());
        assert!(!outcome.data.join(format!("{path}-shm")).exists());
    }
}

#[test]
fn corrupt_schema_or_cross_database_binding_is_refused_before_publication() {
    for corruption in ["schema", "binding", "orphan_wal"] {
        let fixture = Fixture::new();
        let session = fixture.plan.source.data.join(SESSION);
        if corruption == "schema" {
            let connection = open_db(&session.join(PI), true).unwrap();
            connection
                .execute("UPDATE durable_schema SET version=999", [])
                .unwrap();
        }
        if corruption == "binding" {
            fs::remove_file(session.join(PI)).unwrap();
        }
        if corruption == "orphan_wal" {
            fs::remove_file(session.join(PI)).unwrap();
            fs::write(session.join(format!("{PI}-wal")), b"orphan").unwrap();
        }
        let before = fixture.source_bytes();
        assert!(snapshot_profile(&fixture.plan, &AtomicBool::new(false)).is_err());
        assert_eq!(fixture.source_bytes(), before);
        assert!(!fixture.target().exists());
    }
}

#[test]
fn source_membership_change_and_publish_competitor_leave_foreign_files_untouched() {
    for interference in [
        "source",
        "source_missing_root",
        "target",
        "stage",
        "stage_empty_directory",
    ] {
        let fixture = Fixture::new();
        let error = migrate_with(
            &fixture.plan,
            &AtomicBool::new(false),
            &mut |phase, stage| {
                if phase == "before_publish" {
                    if interference == "source" {
                        fs::write(
                            fixture.plan.source.data.join("voices/new.wav"),
                            b"new source item",
                        )
                        .unwrap();
                    }
                    if interference == "source_missing_root" {
                        fs::create_dir(fixture.plan.source.data.join("audio")).unwrap();
                    }
                    if interference == "target" {
                        fs::create_dir(fixture.target()).unwrap();
                        fs::write(fixture.target().join("keep"), b"competitor").unwrap();
                    }
                    if interference == "stage" {
                        fs::write(stage.join("foreign"), b"foreign stage item").unwrap();
                    }
                    if interference == "stage_empty_directory" {
                        fs::create_dir(stage.join("foreign-empty")).unwrap();
                    }
                }
                Ok(())
            },
        )
        .unwrap_err();
        if interference == "target" {
            assert_eq!(error.kind, Failure::DestinationExists);
            assert_eq!(
                fs::read(fixture.target().join("keep")).unwrap(),
                b"competitor"
            );
        }
        if interference == "source" {
            assert!(fixture.plan.source.data.join("voices/new.wav").exists());
        }
        if interference == "source_missing_root" {
            assert_eq!(error.kind, Failure::SourceChanged);
            assert!(fixture.plan.source.data.join("audio").is_dir());
        }
        if interference == "stage" {
            assert_eq!(
                fs::read(error.cleanup_required.as_ref().unwrap().join("foreign")).unwrap(),
                b"foreign stage item"
            );
        }
        if interference == "stage_empty_directory" {
            assert!(
                error
                    .cleanup_required
                    .as_ref()
                    .unwrap()
                    .join("foreign-empty")
                    .is_dir()
            );
        }
    }
}

#[test]
fn a_failure_after_publication_retains_the_complete_profile_and_new_work() {
    let fixture = Fixture::new();
    let before = fixture.source_bytes();
    let error = migrate_with(
        &fixture.plan,
        &AtomicBool::new(false),
        &mut |phase, root| {
            if phase == "published" {
                fs::write(
                    root.join("data").join("new-work.mp4"),
                    b"already used by a new process",
                )
                .unwrap();
            }
            Ok(())
        },
    )
    .unwrap_err();
    assert_eq!(error.kind, Failure::SourceChanged);
    assert_eq!(error.cleanup_required, Some(fixture.target()));
    assert_eq!(
        fs::read(fixture.target().join("data").join("new-work.mp4")).unwrap(),
        b"already used by a new process"
    );
    assert!(fixture.target().join(RECEIPT).is_file());
    assert!(
        fixture
            .target()
            .join("data")
            .join(SESSION)
            .join(PI)
            .is_file()
    );
    assert_eq!(fixture.source_bytes(), before);
}

#[test]
fn old_recovery_reviews_are_invalidated_without_losing_original_operation_facts() {
    let fixture = Fixture::new();
    let id = add_pending_operation(&fixture);
    let original = fixture.plan.source.data.join(SESSION).join(OPERATIONS);
    let connection = open_db(&original, true).unwrap();
    connection.execute("INSERT INTO operation_reviews(operation_id,generation,fact_fingerprint,review_fingerprint,facts) VALUES(?1,'1',?2,?3,'{}')",rusqlite::params![id as i64,"a".repeat(64),"b".repeat(64)]).unwrap();
    drop(connection);
    let before = fixture.source_bytes();
    let outcome = snapshot_profile(&fixture.plan, &AtomicBool::new(false)).unwrap();
    assert_eq!(outcome.receipt.invalidated_recovery_reviews, 1);
    assert_eq!(fixture.source_bytes(), before);
    let old = open_db(&original, false).unwrap();
    let new = open_db(&outcome.data.join(SESSION).join(OPERATIONS), false).unwrap();
    assert_eq!(
        old.query_row("SELECT count(*) FROM operation_reviews", [], |row| row
            .get::<_, i64>(0))
            .unwrap(),
        1
    );
    assert_eq!(
        new.query_row("SELECT count(*) FROM operation_reviews", [], |row| row
            .get::<_, i64>(0))
            .unwrap(),
        0
    );
    for sql in [
        "SELECT request FROM operations ORDER BY id",
        "SELECT project FROM operations ORDER BY id",
    ] {
        assert_eq!(
            old.query_row(sql, [], |row| row.get::<_, String>(0))
                .unwrap(),
            new.query_row(sql, [], |row| row.get::<_, String>(0))
                .unwrap()
        );
    }
    drop(new);
    drop(old);
    let owner = SessionOwner::acquire(outcome.data.join(SESSION)).unwrap();
    assert_eq!(owner.status().unwrap().phase, Phase::RecoveryRequired);
}

#[test]
fn original_record_and_script_location_conflicts_are_refused() {
    for corruption in [
        "record_identity",
        "operation_task",
        "script_digest",
        "location_collision",
    ] {
        let fixture = Fixture::new();
        let session = fixture.plan.source.data.join(SESSION);
        let scripts = fixture.plan.source.data.join(SCRIPTS);
        if corruption == "record_identity" {
            let connection = open_db(&session.join(PI), true).unwrap();
            connection
                .execute("UPDATE tasks SET record=json_set(record,'$.id',999999)", [])
                .unwrap();
        }
        if corruption == "operation_task" {
            add_pending_operation(&fixture);
            let connection = open_db(&session.join(OPERATIONS), true).unwrap();
            connection
                .execute("UPDATE operations SET task='999999'", [])
                .unwrap();
        }
        if corruption == "script_digest" {
            let connection = open_db(&scripts.join(SCRIPT_DB), true).unwrap();
            let document: String = connection
                .query_row("SELECT document_id FROM script_documents", [], |row| {
                    row.get(0)
                })
                .unwrap();
            connection.execute("INSERT INTO script_versions(document_id,version,content,sha256) VALUES(?1,2,'changed',?2)",rusqlite::params![document,"0".repeat(64)]).unwrap();
        }
        if corruption == "location_collision" {
            let other = "bkcat-project:fedcba9876543210fedcba9876543210";
            fs::write(
                scripts
                    .join("project-locations")
                    .join(format!("{:x}.json", Sha256::digest(other.as_bytes()))),
                serde_json::to_vec(&json!({"format":1,"project_id":other,"path":fixture.project}))
                    .unwrap(),
            )
            .unwrap();
        }
        let before = fixture.source_bytes();
        let result = snapshot_profile(&fixture.plan, &AtomicBool::new(false));
        assert!(
            result.is_err(),
            "conflicting synthetic relation must be refused"
        );
        assert!(!fixture.target().exists());
        assert_eq!(fixture.source_bytes(), before);
    }
}

#[test]
fn snapshot_import_preserve_current_configuration_scope_locale_and_four_stores() {
    let fixture=Fixture::new(); let before=fixture.source_bytes();
    let snapshot=snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap();
    assert_eq!(snapshot.receipt.protocol,PROTOCOL);
    assert_eq!(snapshot.receipt.purpose,TransferPurpose::Snapshot);
    assert_eq!(snapshot.receipt.mobile_ui.language,"hu");
    assert_eq!(snapshot.receipt.credentials.len(),1);
    assert!(snapshot.receipt.credentials_require_reauthorization);
    assert!(!snapshot.receipt.external_projects_copied);
    assert!(!snapshot.receipt.activation_performed);
    let old=ConfigurationStore::new(fixture.plan.source.config.join(CHANNELS)).load().unwrap();
    let expected=crate::credentials::CredentialScope::new(old.channels()[0].id.as_str(),&old.channels()[0].service_origin().unwrap()).unwrap();
    assert_eq!(snapshot.receipt.credentials[0].scope_key,expected.key_id());
    let prefs:Value=serde_json::from_slice(&fs::read(snapshot.config.join("settings.json")).unwrap()).unwrap();
    assert_eq!(prefs["downloadSource"],"modelscope");
    assert_eq!(prefs["newProjectDefaults"]["width"],1280);
    assert!(prefs.get("server").is_none());
    assert!(prefs.get("unknownFutureSecret").is_none());
    let sealed_before=inventory(&snapshot.root,&AtomicBool::new(false)).unwrap();
    let imported=import_snapshot(&snapshot.root,&fixture.plan.destination_parent,"imported",&AtomicBool::new(false)).unwrap();
    assert_eq!(imported.receipt.purpose,TransferPurpose::Imported);
    assert_eq!(imported.receipt.mobile_ui,snapshot.receipt.mobile_ui);
    assert_eq!(imported.receipt.credentials,snapshot.receipt.credentials);
    assert_eq!(ConfigurationStore::new(imported.config.join(CHANNELS)).load().unwrap(),old);
    assert_eq!(inventory(&snapshot.root,&AtomicBool::new(false)).unwrap(),sealed_before);
    assert_eq!(verify_snapshot(&imported.root).unwrap(),imported.receipt);
    for file in &snapshot.receipt.files {
        let bytes=fs::read(snapshot.root.join(&file.path)).unwrap();
        for secret in [b"synthetic-secret-never-export".as_slice(),b"synthetic-unknown-secret".as_slice()] {
            assert!(!bytes.windows(secret.len()).any(|window|window==secret));
        }
    }
    assert_eq!(before,fixture.source_bytes());
    assert_eq!(imported.receipt.project_paths,vec![fixture.project.clone()]);
    let session=imported.data.join(SESSION);
    assert!(!session.join(crate::OWNER_FILE_NAME).exists());
    let owner=SessionOwner::acquire(&session).unwrap();
    assert_eq!(owner.status().unwrap().phase,Phase::RecoveryRequired);
    let options=crate::sqlite::SqliteOpenOptions { expected_schema_version:crate::sqlite::PI_SCHEMA_VERSION,allow_initialize_empty_store:false };
    assert!(ConversationBindings::open(&owner,&owner.token()).is_err());
    assert!(OperationJournal::open(&owner,&owner.token()).is_err());
    assert!(crate::sqlite::NativeSqlite::open(&owner,&owner.token(),"synthetic-transfer-owner",options).is_err());
    owner.confirm_recovery(&owner.token(),Reconciliation { project_identity:"synthetic-project".into(),project_revision:"1".into(),session_revision:"1".into() },RecoveryDecision::DiscardInterrupted).unwrap();
    let project_id="bkcat-project:0123456789abcdef0123456789abcdef";
    let bindings=ConversationBindings::open(&owner,&owner.token()).unwrap();
    assert!(bindings.latest(project_id,"edit").unwrap().is_some());
    let journal=OperationJournal::open(&owner,&owner.token()).unwrap();
    let mut pi=crate::sqlite::NativeSqlite::open(&owner,&owner.token(),"synthetic-transfer-owner",options).unwrap();
    let request:crate::sqlite::SqliteRequest=serde_json::from_value(json!({"method":"sqlite.get","ownerHandle":"synthetic-transfer-owner","generation":owner.token().generation().to_string(),"databaseId":pi.database_id(),"sql":"SELECT count(*) AS count FROM conversations","params":[]})).unwrap();
    assert!(pi.handle(&request).unwrap()["count"].as_i64().unwrap()>0); pi.close().unwrap();
    let scripts=crate::scripts::ScriptStore::open(&imported.data.join(SCRIPTS)).unwrap();
    let mut draft=crate::scripts::ScriptDraft::from_snapshot(scripts.load(project_id).unwrap().unwrap());
    draft.set_text("New synthetic result after import".into()).unwrap(); scripts.save(&mut draft).unwrap();
    drop((scripts,pi,journal,bindings,owner));
    assert!(import_snapshot(&snapshot.root,&fixture.plan.destination_parent,"imported",&AtomicBool::new(false)).is_err());
    let reopened=crate::scripts::ScriptStore::open_read_only(&imported.data.join(SCRIPTS)).unwrap();
    assert_eq!(reopened.load(project_id).unwrap().unwrap().latest.content,"New synthetic result after import");
    drop(reopened);
    let reexport=ProfilePlan {
        source:ProfileSource{config:imported.config.clone(),data:imported.data.clone()},
        destination_parent:fixture.plan.destination_parent.clone(),destination_name:"reexported-new-work".into(),
        include_session_history:true,include_models:true,mobile_ui:imported.receipt.mobile_ui.clone(),
    };
    let saved_again=snapshot_profile(&reexport,&AtomicBool::new(false)).unwrap();
    let script=crate::scripts::ScriptStore::open_read_only(&saved_again.data.join(SCRIPTS)).unwrap();
    assert_eq!(script.load(project_id).unwrap().unwrap().latest.content,"New synthetic result after import");
    assert_eq!(before,fixture.source_bytes());
}

#[test]
fn matching_retry_is_idempotent_and_new_source_revision_requires_new_destination() {
    let fixture=Fixture::new();
    let first=snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap();
    assert!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap().already_imported);
    let imported=import_snapshot(&first.root,&fixture.plan.destination_parent,"import-one",&AtomicBool::new(false));
    // The fixture's snapshot already owns import-one: never overwrite it.
    assert_eq!(imported.unwrap_err().kind,Failure::InvalidPlan);
    let imported=import_snapshot(&first.root,&fixture.plan.destination_parent,"import-two",&AtomicBool::new(false)).unwrap();
    assert!(import_snapshot(&first.root,&fixture.plan.destination_parent,"import-two",&AtomicBool::new(false)).unwrap().already_imported);
    fs::write(fixture.plan.source.data.join("voices/new.wav"),b"a new source result").unwrap();
    assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::DestinationExists);
    let mut updated=fixture.plan.clone(); updated.destination_name="newer-snapshot".into();
    let newer=snapshot_profile(&updated,&AtomicBool::new(false)).unwrap();
    assert_ne!(first.receipt.source_revision,newer.receipt.source_revision);
    assert_eq!(verify_snapshot(&first.root).unwrap(),first.receipt);
    assert_eq!(verify_snapshot(&imported.root).unwrap(),imported.receipt);
}

#[test]
fn owner_and_both_sqlite_journal_mode_writers_are_refused_without_source_writes() {
    let fixture=Fixture::new();
    let mut before_owner=fixture.source_bytes();
    let owner=SessionOwner::acquire(fixture.plan.source.data.join(SESSION)).unwrap();
    assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::SourceBusy);
    drop(owner);
    let mut after_owner=fixture.source_bytes();
    before_owner.retain(|path,_|path.file_name().and_then(|n|n.to_str())!=Some(crate::OWNER_FILE_NAME));
    after_owner.retain(|path,_|path.file_name().and_then(|n|n.to_str())!=Some(crate::OWNER_FILE_NAME));
    assert_eq!(before_owner,after_owner);
    let mut serial=0;
    for relative in [format!("{SESSION}/{PI}"),format!("{SESSION}/{BINDINGS}"),format!("{SESSION}/{OPERATIONS}"),format!("{SCRIPTS}/{SCRIPT_DB}")] {
        for mode in ["DELETE","WAL"] {
            serial+=1;
            let database=fixture.plan.source.data.join(&relative);
            let setup=open_db(&database,true).unwrap();setup.pragma_update(None,"journal_mode",mode).unwrap();drop(setup);
            let before=fixture.source_bytes();
            let barrier=fixture._root.path().join(format!("writer-{serial}"));
            let mut child=std::process::Command::new(std::env::current_exe().unwrap())
                .args(["--exact","profile_transfer::tests::external_writer_holder","--ignored","--test-threads=1"])
                .env("BK_CUT_TRANSFER_SYNTHETIC_WRITER",&database)
                .env("BK_CUT_TRANSFER_SYNTHETIC_BARRIER",&barrier)
                .env("BK_CUT_TRANSFER_SYNTHETIC_MODE",mode)
                .stdout(std::process::Stdio::null()).spawn().unwrap();
            let deadline=std::time::Instant::now();
            while !barrier.with_extension("ready").exists() {
                assert!(deadline.elapsed()<std::time::Duration::from_secs(20),"synthetic writer startup timeout");
                assert!(child.try_wait().unwrap().is_none(),"synthetic writer exited before its lock");
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::SourceBusy);
            let probe=std::process::Command::new(std::env::current_exe().unwrap())
                .args(["--exact","profile_transfer::tests::external_writer_lock_probe","--ignored","--test-threads=1"])
                .env("BK_CUT_TRANSFER_SYNTHETIC_WRITER",&database).output().unwrap();
            fs::write(barrier.with_extension("release"),b"release").unwrap();
            assert!(child.wait().unwrap().success());
            assert!(probe.status.success(),"original external writer lock was lost");
            assert_eq!(fixture.source_bytes(),before);
        }
    }
    assert!(!fixture.target().exists());
}

#[test]
fn cancellation_and_copy_failure_retain_inert_stages_and_existing_results() {
    for mode in ["cancel","io"] {
        let fixture=Fixture::new();let before=fixture.source_bytes();let cancel=AtomicBool::new(false);
        fs::write(fixture.plan.destination_parent.join("existing-result.mp4"),b"retained previous result").unwrap();
        let failure=migrate_with(&fixture.plan,&cancel,&mut |phase,_| {
            if phase=="chunk" { if mode=="cancel" { cancel.store(true,Ordering::Release); } else { return Err(err(Failure::Io)); } }
            Ok(())
        }).unwrap_err();
        assert_eq!(failure.kind,if mode=="cancel"{Failure::Cancelled}else{Failure::Io});
        let retained=failure.cleanup_required.unwrap();assert!(retained.is_dir());assert!(!retained.join(RECEIPT).exists());
        assert_eq!(before,fixture.source_bytes());assert!(!fixture.target().exists());
        assert_eq!(fs::read(fixture.plan.destination_parent.join("existing-result.mp4")).unwrap(),b"retained previous result");
    }
}

#[test]
fn old_unknown_schema_and_old_configuration_are_explicitly_refused() {
    for case in ["pi-one","operations-old","extra-schema","configuration-one"] {
        let fixture=Fixture::new();
        match case {
            "pi-one"=> { open_db(&fixture.plan.source.data.join(SESSION).join(PI),true).unwrap().execute("UPDATE durable_schema SET version=1",[]).unwrap(); },
            "operations-old"=> { open_db(&fixture.plan.source.data.join(SESSION).join(OPERATIONS),true).unwrap().execute_batch("DROP TABLE operation_reviews").unwrap(); },
            "extra-schema"=> { open_db(&fixture.plan.source.data.join(SESSION).join(PI),true).unwrap().execute_batch("CREATE TABLE unknown_future_state(id INTEGER)").unwrap(); },
            "configuration-one"=> {
                let path=fixture.plan.source.config.join(CHANNELS).join(crate::configuration::CONFIGURATION_FILE);
                let mut doc:Value=serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();doc["schema_version"]=json!(1);fs::write(path,serde_json::to_vec(&doc).unwrap()).unwrap();
            },_=>unreachable!(),
        }
        let before=fixture.source_bytes();let error=snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err();
        assert_eq!(error.kind,Failure::UnsupportedSchema);assert_eq!(before,fixture.source_bytes());assert!(!fixture.target().exists());
    }
}

#[test]
fn tampered_unknown_or_active_envelopes_cannot_be_imported() {
    for case in ["hash","protocol","extra-file","owner","wal"] {
        let fixture=Fixture::new();let snapshot=snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap();
        let mut receipt=snapshot.receipt.clone();
        match case {
            "hash"=>fs::write(snapshot.data.join("voices/synthetic.wav"),b"changed").unwrap(),
            "protocol"=>receipt.protocol="unrecognized-old-backup".into(),
            "extra-file"=>fs::write(snapshot.root.join("unrecognized-private-store"),b"not admitted").unwrap(),
            "owner"=>fs::write(snapshot.data.join(SESSION).join(crate::OWNER_FILE_NAME),b"active").unwrap(),
            "wal"=>fs::write(snapshot.data.join(SESSION).join(format!("{PI}-wal")),b"unsealed").unwrap(),
            _=>unreachable!(),
        }
        if ["extra-file","owner","wal"].contains(&case) {
            let (files,directories)=inventory(&snapshot.root,&AtomicBool::new(false)).unwrap();receipt.files=files;receipt.directories=directories;
        }
        fs::write(snapshot.root.join(RECEIPT),serde_json::to_vec(&receipt).unwrap()).unwrap();
        assert!(import_snapshot(&snapshot.root,&fixture.plan.destination_parent,"rejected",&AtomicBool::new(false)).is_err());
        assert!(!fixture.plan.destination_parent.join("rejected").exists());
    }
}

#[test]
fn mobile_projection_accepts_exact_current_types_and_27_locales_without_credential_fields() {
    for language in ["hu","zh-Hans","zh-TW","pt-BR","ar"] { MobilePreferences::new(language).unwrap(); }
    assert!(MobilePreferences::new("unknown-language").is_err());
    let (safe,omitted)=settings(json!({"downloadSource":"modelscope","downloadBase":"https://example.invalid/models","newProjectDefaults":{"width":1280,"height":720,"matchMedia":true,"unknownToken":"secret"},"server":{"enabled":true,"token":"secret"},"apiKey":"secret"})).unwrap();
    assert_eq!(omitted,vec!["apiKey","server"]);
    assert!(safe["newProjectDefaults"].get("unknownToken").is_none());
    assert_eq!(settings(safe.clone()).unwrap().0,safe);
    for value in [json!({"downloadSource":123}),json!({"downloadBase":"https://user:secret@example.invalid"}),json!({"downloadBase":"https://example.invalid/?token=secret"}),json!({"newProjectDefaults":{"width":-1}}),json!({"newProjectDefaults":{"rateNum":"30"}})] {
        assert!(settings(value).is_err());
    }
}

#[test]
fn source_hard_links_and_directory_links_are_refused() {
    let fixture=Fixture::new();
    fs::hard_link(fixture.plan.source.data.join("voices/synthetic.wav"),fixture._root.path().join("outside-hardlink")).unwrap();
    assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::LinkedOrUnsupported);
    #[cfg(unix)] {
        let fixture=Fixture::new();let source=fixture.plan.source.data.join("voices");
        let outside=fixture._root.path().join("separate-voices");fs::rename(&source,&outside).unwrap();
        std::os::unix::fs::symlink(&outside,&source).unwrap();
        assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::LinkedOrUnsupported);
        let fixture=Fixture::new();let file=fixture.plan.source.data.join("voices/synthetic.wav");
        let outside=fixture._root.path().join("separate-file");fs::rename(&file,&outside).unwrap();
        std::os::unix::fs::symlink(&outside,&file).unwrap();
        assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::LinkedOrUnsupported);
    }
    #[cfg(windows)] {
        let fixture=Fixture::new();let source=fixture.plan.source.data.join("voices");
        let outside=fixture._root.path().join("separate-voices");fs::rename(&source,&outside).unwrap();
        let command=PathBuf::from(std::env::var_os("SYSTEMROOT").unwrap()).join("System32").join("cmd.exe");
        assert!(std::process::Command::new(command).args(["/d","/c","mklink","/J"]).arg(&source).arg(&outside).output().unwrap().status.success());
        assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::LinkedOrUnsupported);
    }
}

#[test]
fn wrong_engine_shape_missing_parent_and_traversal_are_rejected() {
    let fixture=Fixture::new();let before=fixture.source_bytes();
    let mut plan=fixture.plan.clone();plan.source.data=fixture._root.path().to_owned();
    assert_eq!(snapshot_profile(&plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::InvalidPlan);
    plan=fixture.plan.clone();plan.destination_name="../escape".into();assert!(snapshot_profile(&plan,&AtomicBool::new(false)).is_err());
    plan=fixture.plan.clone();plan.destination_parent=fixture._root.path().join("missing-parent");assert!(snapshot_profile(&plan,&AtomicBool::new(false)).is_err());
    assert!(!plan.destination_parent.exists());assert_eq!(before,fixture.source_bytes());
}

#[test]
fn runtime_leases_cover_live_script_connections_and_draining_session_permits() {
    let fixture=Fixture::new();
    let scripts=crate::scripts::ScriptStore::open(&fixture.plan.source.data.join(SCRIPTS)).unwrap();
    let database=fixture.plan.source.data.join(SCRIPTS).join(SCRIPT_DB);
    let before=fixture.source_bytes();
    let connection=open_db(&database,true).unwrap();connection.execute_batch("BEGIN IMMEDIATE").unwrap();
    let competitor=|| {
        let result=std::process::Command::new(std::env::current_exe().unwrap())
            .args(["--exact","profile_transfer::tests::external_writer_lock_probe","--ignored","--test-threads=1"])
            .env("BK_CUT_TRANSFER_SYNTHETIC_WRITER",&database).output().unwrap();
        assert!(result.status.success(),"external synthetic writer must still observe the original lock");
    };
    competitor();
    assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::SourceBusy);
    competitor();
    connection.execute_batch("ROLLBACK").unwrap();drop(connection);drop(scripts);
    assert_eq!(before,fixture.source_bytes());
    let owner=SessionOwner::acquire(fixture.plan.source.data.join(SESSION)).unwrap();
    owner.confirm_recovery(&owner.token(),Reconciliation { project_identity:"synthetic-project".into(),project_revision:"1".into(),session_revision:"1".into() },RecoveryDecision::DiscardInterrupted).unwrap();
    let permit=owner.begin(&owner.token()).unwrap();drop(owner);
    assert_eq!(snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap_err().kind,Failure::SourceBusy);
    drop(permit);
    let offline=OfflineLease::acquire().unwrap();
    assert!(SessionOwner::acquire(fixture.plan.source.data.join(SESSION)).is_err());
    assert!(crate::scripts::ScriptStore::open(&fixture.plan.source.data.join(SCRIPTS)).is_err());
    drop(offline);
    snapshot_profile(&fixture.plan,&AtomicBool::new(false)).unwrap();
}

#[test]
#[ignore = "only invoked as an isolated synthetic competing process"]
fn external_writer_lock_probe() {
    let path=PathBuf::from(std::env::var_os("BK_CUT_TRANSFER_SYNTHETIC_WRITER").expect("synthetic parent invocation"));
    assert!(path.file_name().and_then(|n|n.to_str()).is_some_and(|n|[PI,BINDINGS,OPERATIONS,SCRIPT_DB].contains(&n)));
    assert!(path.components().any(|p|p.as_os_str().to_string_lossy().starts_with("profile-source-")));
    let connection=open_db(&path,true).unwrap();
    let failure=connection.execute_batch("BEGIN IMMEDIATE").unwrap_err();
    assert!(matches!(failure,rusqlite::Error::SqliteFailure(error,_) if matches!(error.code,rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked)));
}

#[test]
#[ignore = "only invoked as an isolated synthetic writer holder"]
fn external_writer_holder() {
    let path=PathBuf::from(std::env::var_os("BK_CUT_TRANSFER_SYNTHETIC_WRITER").expect("synthetic parent invocation"));
    assert!(path.components().any(|p|p.as_os_str().to_string_lossy().starts_with("profile-source-")));
    let barrier=PathBuf::from(std::env::var_os("BK_CUT_TRANSFER_SYNTHETIC_BARRIER").expect("synthetic barrier"));
    assert!(barrier.components().any(|p|p.as_os_str().to_string_lossy().starts_with("profile-source-")));
    let mode=std::env::var("BK_CUT_TRANSFER_SYNTHETIC_MODE").unwrap();assert!(["DELETE","WAL"].contains(&mode.as_str()));
    let connection=open_db(&path,true).unwrap();connection.pragma_update(None,"journal_mode",mode).unwrap();
    connection.execute_batch("BEGIN IMMEDIATE").unwrap();
    fs::write(barrier.with_extension("ready"),b"locked").unwrap();
    let deadline=std::time::Instant::now();
    while !barrier.with_extension("release").exists() {
        assert!(deadline.elapsed()<std::time::Duration::from_secs(30),"synthetic parent release timeout");
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    connection.execute_batch("ROLLBACK").unwrap();
}
