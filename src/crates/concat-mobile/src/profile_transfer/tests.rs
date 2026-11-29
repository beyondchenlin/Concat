// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use concat_agent::configuration::{ChannelDraft, ConfigurationStore, ModelProtocol};
use concat_agent::conversations::ConversationBindings;
use concat_agent::operations::OperationJournal;
use concat_agent::scripts::ScriptStore;
use concat_agent::{Reconciliation, RecoveryDecision, SessionOwner};
use std::collections::BTreeMap;

const JOB: &str = "11111111111111111111111111111111";
const NAMESPACE: &str = "22222222222222222222222222222222";
const PROJECT: &str = "bkcat-project:0123456789abcdef0123456789abcdef";
struct Fixture {
    _root: tempfile::TempDir,
    layout: Layout,
}
fn bytes(root: &Path) -> BTreeMap<PathBuf, Vec<u8>> {
    let mut result = BTreeMap::new();
    fn visit(root: &Path, result: &mut BTreeMap<PathBuf, Vec<u8>>) {
        for entry in fs::read_dir(root).unwrap() {
            let path = entry.unwrap().path();
            if path.is_dir() {
                visit(&path, result)
            } else {
                result.insert(path.clone(), fs::read(path).unwrap());
            }
        }
    }
    visit(root, &mut result);
    result
}
fn copy_tree(source: &Path, destination: &Path) {
    fs::create_dir(destination).unwrap();
    for entry in fs::read_dir(source).unwrap() {
        let source = entry.unwrap().path();
        let dest = destination.join(source.file_name().unwrap());
        if source.is_dir() {
            copy_tree(&source, &dest)
        } else {
            fs::copy(source, dest).unwrap();
        }
    }
}
fn recover(owner: &SessionOwner) {
    owner
        .confirm_recovery(
            &owner.token(),
            Reconciliation {
                project_identity: "synthetic".into(),
                project_revision: "1".into(),
                session_revision: "1".into(),
            },
            RecoveryDecision::DiscardInterrupted,
        )
        .unwrap();
}
impl Fixture {
    fn new() -> Self {
        let root = tempfile::tempdir().unwrap();
        let files = root.path().join("files");
        let base = files.join("app.concat.editor");
        fs::create_dir_all(&base).unwrap();
        fs::create_dir_all(files.join("bkcut-profile-transfer-v1/jobs").join(JOB)).unwrap();
        fs::create_dir(files.join("bkcut-profiles-v1")).unwrap();
        fs::write(
            base.join("settings.json"),
            br#"{"downloadSource":"auto","unknownFutureSecret":"synthetic-not-a-real-secret"}"#,
        )
        .unwrap();
        fs::write(base.join("recents.json"), b"[]").unwrap();
        fs::create_dir(base.join("voices")).unwrap();
        fs::write(base.join("voices/synthetic.wav"), b"synthetic-audio").unwrap();
        let store = ConfigurationStore::new(base.join("bk-cat/model-settings"));
        store
            .save_channel(
                &store.load().unwrap(),
                None,
                ChannelDraft {
                    label: "synthetic".into(),
                    protocol: ModelProtocol::OpenAiCompletions,
                    endpoint: "https://example.invalid/v1".into(),
                    model: "synthetic".into(),
                    request_timeout_ms: 60000,
                    max_output_tokens: 1024,
                },
            )
            .unwrap();
        let session = base.join("bk-cat/agent-session");
        fs::create_dir_all(&session).unwrap();
        fs::write(
            session.join("pi-session.sqlite3"),
            include_bytes!("../../../concat-agent/tests/fixtures/pi-recovery-1.5.2.sqlite3"),
        )
        .unwrap();
        let pi = rusqlite::Connection::open(session.join("pi-session.sqlite3")).unwrap();
        let conversation: i64 = pi
            .query_row(
                "SELECT id FROM conversations ORDER BY id LIMIT 1",
                [],
                |r| r.get(0),
            )
            .unwrap();
        drop(pi);
        let owner = SessionOwner::acquire(&session).unwrap();
        recover(&owner);
        let bindings = ConversationBindings::open(&owner, &owner.token()).unwrap();
        bindings.bind(PROJECT, "edit", conversation as u64).unwrap();
        drop(bindings);
        drop(OperationJournal::open(&owner, &owner.token()).unwrap());
        drop(owner);
        let scripts = base.join("bk-cat/script-workspaces");
        fs::create_dir_all(&scripts).unwrap();
        let script = ScriptStore::open(&scripts).unwrap();
        script.create(PROJECT, "synthetic saved script").unwrap();
        drop(script);
        Self {
            _root: root,
            layout: Layout { files, base },
        }
    }
    fn base(&self) -> Selection {
        Selection {
            id: "base".into(),
            namespace: "".into(),
            receipt: "".into(),
        }
    }
    fn import(&self) -> Selection {
        execute(
            &self.layout,
            Request::Snapshot {
                version: 1,
                job: JOB.into(),
                selection: self.base(),
                language: "hu".into(),
                models: false,
                history: true,
            },
        )
        .unwrap();
        let work = self.layout.job(JOB).unwrap();
        copy_tree(&work.join("snapshot"), &work.join("incoming-1"));
        let origin = execute(
            &self.layout,
            Request::VerifySnapshot {
                version: 1,
                job: JOB.into(),
                staged: "incoming-1".into(),
            },
        )
        .unwrap()["receipt"]
            .as_str()
            .unwrap()
            .to_owned();
        let result = execute(
            &self.layout,
            Request::Import {
                version: 1,
                job: JOB.into(),
                staged: "incoming-1".into(),
                origin: origin.clone(),
            },
        )
        .unwrap();
        let second = execute(
            &self.layout,
            Request::Import {
                version: 1,
                job: JOB.into(),
                staged: "incoming-1".into(),
                origin: origin.clone(),
            },
        )
        .unwrap();
        assert_eq!(result, second);
        execute(
            &self.layout,
            Request::VerifyImport {
                version: 1,
                job: JOB.into(),
                origin,
            },
        )
        .unwrap();
        assert_eq!(result["language"], "hu");
        assert_eq!(result["connections"], 1);
        Selection {
            id: JOB.into(),
            namespace: NAMESPACE.into(),
            receipt: result["receipt"].as_str().unwrap().into(),
        }
    }
}

#[test]
fn exact_bridge_roundtrip_reopens_all_four_native_stores_and_keeps_source_bytes() {
    let fixture = Fixture::new();
    let before = bytes(&fixture.layout.base);
    let selected = fixture.import();
    execute(
        &fixture.layout,
        Request::VerifySelection {
            version: 1,
            selection: selected.clone(),
        },
    )
    .unwrap();
    let dirs = fixture.layout.selection(&selected).unwrap();
    let session = dirs.data.join("bk-cat/agent-session");
    let owner = SessionOwner::acquire(&session).unwrap();
    recover(&owner);
    let bindings = ConversationBindings::open(&owner, &owner.token()).unwrap();
    assert!(bindings.latest(PROJECT, "edit").unwrap().is_some());
    let journal = OperationJournal::open(&owner, &owner.token()).unwrap();
    let options = concat_agent::sqlite::SqliteOpenOptions {
        expected_schema_version: concat_agent::sqlite::PI_SCHEMA_VERSION,
        allow_initialize_empty_store: false,
    };
    let mut pi = concat_agent::sqlite::NativeSqlite::open(
        &owner,
        &owner.token(),
        "synthetic-bridge-owner",
        options,
    )
    .unwrap();
    let request:concat_agent::sqlite::SqliteRequest=serde_json::from_value(json!({"method":"sqlite.get","ownerHandle":"synthetic-bridge-owner",
        "generation":owner.token().generation().to_string(),"databaseId":pi.database_id(),"sql":"SELECT count(*) AS count FROM conversations","params":[]})).unwrap();
    assert!(pi.handle(&request).unwrap()["count"].as_i64().unwrap() > 0);
    pi.close().unwrap();
    drop((pi, journal, bindings, owner));
    let scripts = ScriptStore::open(&dirs.data.join("bk-cat/script-workspaces")).unwrap();
    let mut draft =
        concat_agent::scripts::ScriptDraft::from_snapshot(scripts.load(PROJECT).unwrap().unwrap());
    draft.set_text("later saved work".into()).unwrap();
    scripts.save(&mut draft).unwrap();
    drop(scripts);
    // Startup after first activation must allow later saved work without an obsolete whole-tree hash.
    execute(
        &fixture.layout,
        Request::CheckSelection {
            version: 1,
            selection: selected.clone(),
        },
    )
    .unwrap();
    assert!(
        execute(
            &fixture.layout,
            Request::VerifySelection {
                version: 1,
                selection: selected
            }
        )
        .is_err()
    );
    assert_eq!(before, bytes(&fixture.layout.base));
}
#[test]
fn full_pre_activation_verification_obeys_the_process_runtime_lease() {
    let fixture = Fixture::new();
    let selected = fixture.import();
    let dirs = fixture.layout.selection(&selected).unwrap();
    let scripts = ScriptStore::open(&dirs.data.join("bk-cat/script-workspaces")).unwrap();
    assert_eq!(
        execute(
            &fixture.layout,
            Request::VerifySelection {
                version: 1,
                selection: selected.clone()
            }
        )
        .unwrap_err(),
        "SourceBusy"
    );
    execute(
        &fixture.layout,
        Request::CheckSelection {
            version: 1,
            selection: selected,
        },
    )
    .unwrap();
    drop(scripts);
}
#[test]
fn local_identifiers_and_versions_cannot_select_arbitrary_paths() {
    let fixture = Fixture::new();
    for raw in [
        r#"{"command":"protocol","version":2}"#,
        r#"{"command":"protocol","version":1,"path":"/other"}"#,
        r#"{"command":"verify_snapshot","version":1,"job":"../base","staged":"incoming-1"}"#,
    ] {
        match serde_json::from_str::<Request>(raw) {
            Ok(request) => assert!(execute(&fixture.layout, request).is_err()),
            Err(_) => {}
        }
    }
    assert!(
        fixture
            .layout
            .selection(&Selection {
                id: "base".into(),
                namespace: NAMESPACE.into(),
                receipt: "".into()
            })
            .is_err()
    );
    assert!(fixture.layout.input(JOB, "incoming-1/../snapshot").is_err());
}
#[test]
fn substituted_receipt_and_directory_links_cannot_activate() {
    use std::os::unix::fs::symlink;
    let fixture = Fixture::new();
    let selected = fixture.import();
    let profile = fixture.layout.profile(JOB).unwrap();
    let receipt = profile.join(RECEIPT);
    let saved = fixture._root.path().join("receipt-preserved");
    fs::rename(&receipt, &saved).unwrap();
    symlink(&saved, &receipt).unwrap();
    assert!(fixture.layout.selection(&selected).is_err());
    fs::remove_file(&receipt).unwrap();
    fs::rename(&saved, &receipt).unwrap();
    let config = profile.join("config");
    let moved = fixture._root.path().join("config-preserved");
    fs::rename(&config, &moved).unwrap();
    symlink(&moved, &config).unwrap();
    assert!(fixture.layout.selection(&selected).is_err());
    assert!(moved.join("settings.json").is_file());
}
