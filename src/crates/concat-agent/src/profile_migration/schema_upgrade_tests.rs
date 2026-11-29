// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use std::collections::BTreeMap;
use std::sync::atomic::AtomicU64;

struct Fixture {
    root: PathBuf,
}
impl Fixture {
    fn new(pi: u32, operations: u32) -> Self {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let parent = std::env::var_os("BK_CUT_SCHEMA_TEST_ROOT")
            .map(PathBuf::from)
            .unwrap_or_else(std::env::temp_dir);
        let root = loop {
            let path = parent.join(format!(
                "bkcut-schema-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            match fs::create_dir(&path) {
                Ok(()) => break path,
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(error) => panic!("cannot create owned synthetic fixture: {error}"),
            }
        };
        let fixture = Self { root };
        let contract = contract().unwrap();
        for (relative, kind) in DATABASES {
            let path = fixture.root.join(relative);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            if kind == Kind::Pi {
                // These statements are the pinned upstream originals, already
                // compared with databases made by its original migration runner.
                // Self-contained fixtures also run in normal cargo test without
                // any checkout, external fixture path, or network dependency.
                let connection = Connection::open(&path).unwrap();
                connection
                    .execute_batch(contract["piSchemaTable"].as_str().unwrap())
                    .unwrap();
                connection
                    .execute(
                        "INSERT INTO durable_schema(singleton,version) VALUES(1,0)",
                        [],
                    )
                    .unwrap();
                for migration in contract["piMigrations"].as_array().unwrap() {
                    let version = migration["version"].as_u64().unwrap();
                    if version > u64::from(pi) {
                        continue;
                    }
                    let transaction = connection.unchecked_transaction().unwrap();
                    for statement in migration["statements"].as_array().unwrap() {
                        transaction
                            .execute_batch(statement.as_str().unwrap())
                            .unwrap();
                    }
                    transaction
                        .execute(
                            "UPDATE durable_schema SET version=?1 WHERE singleton=1",
                            [i64::try_from(version).unwrap()],
                        )
                        .unwrap();
                    transaction.commit().unwrap();
                }
                // Match production's already consolidated private stage.
                connection
                    .pragma_update(None, "journal_mode", "DELETE")
                    .unwrap();
            } else {
                let connection = Connection::open(&path).unwrap();
                let native = &contract["nativeStatements"];
                match kind {
                    Kind::Operations => {
                        connection
                            .execute_batch(native["operations"].as_str().unwrap())
                            .unwrap();
                        if operations & 1 != 0 {
                            connection
                                .execute_batch(native["saved_documents"].as_str().unwrap())
                                .unwrap();
                        }
                        if operations & 2 != 0 {
                            connection
                                .execute_batch(native["operation_reviews"].as_str().unwrap())
                                .unwrap();
                        }
                    }
                    Kind::Bindings | Kind::Scripts => {
                        let key = if kind == Kind::Bindings {
                            "bindings"
                        } else {
                            "scripts"
                        };
                        for sql in native[key].as_array().unwrap() {
                            connection.execute_batch(sql.as_str().unwrap()).unwrap();
                        }
                        connection
                            .pragma_update(
                                None,
                                "application_id",
                                if kind == Kind::Bindings {
                                    0x424b4342
                                } else {
                                    0x424b4353
                                },
                            )
                            .unwrap();
                        connection.pragma_update(None, "user_version", 1).unwrap();
                    }
                    Kind::Pi => unreachable!(),
                }
            }
        }
        fixture
    }
    fn path(&self, kind: Kind) -> PathBuf {
        self.root
            .join(DATABASES.iter().find(|(_, k)| *k == kind).unwrap().0)
    }
    fn connection(&self, kind: Kind) -> Connection {
        open(&self.path(kind), true).unwrap()
    }
    fn bytes(&self) -> BTreeMap<PathBuf, Vec<u8>> {
        fn walk(root: &Path, out: &mut BTreeMap<PathBuf, Vec<u8>>) {
            for entry in fs::read_dir(root).unwrap() {
                let path = entry.unwrap().path();
                if path.is_dir() {
                    walk(&path, out);
                } else {
                    out.insert(path.clone(), fs::read(path).unwrap());
                }
            }
        }
        let mut out = BTreeMap::new();
        walk(&self.root, &mut out);
        out
    }
    fn upgrade(&self) -> UpgradeSummary {
        upgrade_staged_databases(&self.root, &AtomicBool::new(false)).unwrap()
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.root).unwrap();
    }
}

fn task_records(connection: &Connection) -> Vec<(i64, String, String)> {
    connection
        .prepare("SELECT id,status,record FROM tasks ORDER BY id")
        .unwrap()
        .query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))
        .unwrap()
        .collect::<std::result::Result<_, _>>()
        .unwrap()
}
fn seed_facts(fixture: &Fixture) {
    let pi = fixture.connection(Kind::Pi);
    pi.execute(
        "INSERT INTO conversations(id,record) VALUES(1,?1)",
        ["{\"id\":1,\"synthetic\":true}"],
    )
    .unwrap();
    for (index, status) in ["pending", "running", "waiting", "completing", "terminal"]
        .iter()
        .enumerate()
    {
        let record = format!(
            "{{ \"id\" : {}, \"conversationId\": 1, \"state\": {{\"status\":\"{status}\"}}, \"text\": \"合成  字节\\n保留\" }}",
            index + 2
        );
        pi.execute("INSERT INTO tasks(id,conversation_id,kind,status,abort_requested,background,record) VALUES(?1,1,'synthetic',?2,0,0,?3)", rusqlite::params![index as i64 + 2, status, record]).unwrap();
    }
    let ops = fixture.connection(Kind::Operations);
    ops.execute("INSERT INTO operations(id,conversation,task,call,request,project,session,expected_revision) VALUES(7,'1','2','synthetic-call',?1,'synthetic-project','1','1')", ["{ \"synthetic\": true }"]).unwrap();
}

#[test]
fn original_pi_one_to_two_preserves_exact_task_facts_and_native_versions() {
    let fixture = Fixture::new(1, 0);
    seed_facts(&fixture);
    let before = task_records(&fixture.connection(Kind::Pi));
    let bindings = fs::read(fixture.path(Kind::Bindings)).unwrap();
    let scripts = fs::read(fixture.path(Kind::Scripts)).unwrap();
    let upgraded = fixture.upgrade();
    assert_eq!(
        upgraded,
        UpgradeSummary {
            pi_one_to_two: true,
            operation_tables_added: 2
        }
    );
    let pi = fixture.connection(Kind::Pi);
    assert_eq!(task_records(&pi), before);
    assert_eq!(
        pi.query_row("SELECT version FROM durable_schema", [], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        2
    );
    assert_eq!(
        pi.query_row(
            "SELECT count(*) FROM tasks WHERE status='running'",
            [],
            |r| r.get::<_, i64>(0)
        )
        .unwrap(),
        1
    );
    // The added state is accepted only after the pinned original migration.
    pi.execute("UPDATE tasks SET status='sleeping' WHERE id=2", [])
        .unwrap();
    let ops = fixture.connection(Kind::Operations);
    assert_eq!(
        ops.query_row("SELECT request FROM operations WHERE id=7", [], |r| r
            .get::<_, String>(0))
            .unwrap(),
        "{ \"synthetic\": true }"
    );
    assert_eq!(fs::read(fixture.path(Kind::Bindings)).unwrap(), bindings);
    assert_eq!(fs::read(fixture.path(Kind::Scripts)).unwrap(), scripts);
}

#[test]
fn current_pi_and_each_historical_operations_combination_are_supported() {
    for mask in 0..4 {
        let fixture = Fixture::new(2, mask);
        seed_facts(&fixture);
        let pi_before = fs::read(fixture.path(Kind::Pi)).unwrap();
        let summary = fixture.upgrade();
        assert_eq!(
            summary,
            UpgradeSummary {
                pi_one_to_two: false,
                operation_tables_added: 2 - mask.count_ones()
            }
        );
        assert_eq!(fs::read(fixture.path(Kind::Pi)).unwrap(), pi_before);
        assert_eq!(
            recognize(
                &fixture.connection(Kind::Operations),
                Kind::Operations,
                &contract().unwrap()
            )
            .unwrap(),
            "operations3"
        );
        let once = fixture.bytes();
        assert_eq!(fixture.upgrade(), UpgradeSummary::default());
        assert_eq!(fixture.bytes(), once);
    }
}

#[test]
fn upgrade_leaves_prior_reviews_for_validation_and_common_invalidation() {
    let fixture = Fixture::new(1, 2);
    seed_facts(&fixture);
    let ops = fixture.connection(Kind::Operations);
    ops.execute("INSERT INTO operation_reviews(operation_id,generation,fact_fingerprint,review_fingerprint,facts) VALUES(7,'old-generation','old-fact','old-review','{}')", []).unwrap();
    drop(ops);
    assert_eq!(fixture.upgrade().operation_tables_added, 1);
    let ops = fixture.connection(Kind::Operations);
    assert_eq!(
        ops.query_row("SELECT count(*) FROM operation_reviews", [], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        1
    );
    // Do not silently erase malformed old evidence before full-profile
    // validators see it. The caller performs its existing validation, then
    // the existing invalidation step; this conversion grants no authority.
    assert_eq!(
        ops.query_row("SELECT count(*) FROM operations", [], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        1
    );
}

#[test]
fn unknown_last_database_is_refused_before_any_earlier_upgrade() {
    for sql in [
        "ALTER TABLE script_documents ADD COLUMN unknown_extension TEXT",
        "CREATE TABLE extension_state(value TEXT)",
        "CREATE TRIGGER unexpected AFTER INSERT ON script_documents BEGIN SELECT 1; END",
        "PRAGMA user_version=2",
        "PRAGMA application_id=1",
    ] {
        let fixture = Fixture::new(1, 0);
        fixture
            .connection(Kind::Scripts)
            .execute_batch(sql)
            .unwrap();
        let before = fixture.bytes();
        assert_eq!(
            upgrade_staged_databases(&fixture.root, &AtomicBool::new(false)),
            Err(UpgradeFailure::UnsupportedSchema)
        );
        assert!(fixture.bytes() == before, "rejected stage changed");
    }
}

#[test]
fn newer_or_disagreeing_pi_logical_versions_are_refused() {
    for (schema, version) in [(1, 2), (2, 1), (2, 3), (2, 0)] {
        let fixture = Fixture::new(schema, 0);
        fixture
            .connection(Kind::Pi)
            .execute("UPDATE durable_schema SET version=?1", [version])
            .unwrap();
        let before = fixture.bytes();
        assert_eq!(
            upgrade_staged_databases(&fixture.root, &AtomicBool::new(false)),
            Err(UpgradeFailure::UnsupportedSchema)
        );
        assert!(fixture.bytes() == before, "rejected stage changed");
    }
}

#[test]
fn interruption_after_task_copy_rolls_back_without_losing_original_records() {
    let fixture = Fixture::new(1, 0);
    seed_facts(&fixture);
    let before = fixture.bytes();
    let error = upgrade_with(&fixture.root, &AtomicBool::new(false), &mut |step| {
        if step == 2 {
            Err(UpgradeFailure::Io)
        } else {
            Ok(())
        }
    })
    .unwrap_err();
    assert_eq!(error, UpgradeFailure::Io);
    assert_eq!(fixture.bytes(), before);
    assert_eq!(
        recognize(
            &fixture.connection(Kind::Pi),
            Kind::Pi,
            &contract().unwrap()
        )
        .unwrap(),
        "pi1"
    );
}

#[test]
fn cancellation_before_or_during_conversion_retains_original_stage_bytes() {
    for during in [false, true] {
        let fixture = Fixture::new(1, 0);
        seed_facts(&fixture);
        let before = fixture.bytes();
        let cancellation = AtomicBool::new(!during);
        let error = upgrade_with(&fixture.root, &cancellation, &mut |_| {
            cancellation.store(true, Ordering::Release);
            Ok(())
        })
        .unwrap_err();
        assert_eq!(error, UpgradeFailure::Cancelled);
        assert_eq!(fixture.bytes(), before);
    }
}

#[test]
fn absent_optional_databases_are_allowed_but_orphan_logs_are_not() {
    let fixture = Fixture::new(2, 3);
    for kind in [Kind::Bindings, Kind::Operations, Kind::Scripts] {
        fs::remove_file(fixture.path(kind)).unwrap();
    }
    assert_eq!(fixture.upgrade(), UpgradeSummary::default());
    let sidecar = fixture.path(Kind::Scripts).with_extension("sqlite3-wal");
    fs::write(&sidecar, b"synthetic orphan").unwrap();
    let before = fixture.bytes();
    assert_eq!(
        upgrade_staged_databases(&fixture.root, &AtomicBool::new(false)),
        Err(UpgradeFailure::InvalidDatabase)
    );
    assert_eq!(fixture.bytes(), before);
}

#[test]
fn wal_logical_version_is_checked_instead_of_main_header_or_unreplayed_copy() {
    let fixture = Fixture::new(2, 0);
    let pi = fixture.connection(Kind::Pi);
    pi.pragma_update(None, "journal_mode", "WAL").unwrap();
    pi.pragma_update(None, "wal_autocheckpoint", 0).unwrap();
    pi.execute("UPDATE durable_schema SET version=99", [])
        .unwrap();
    let main_before = fs::read(fixture.path(Kind::Pi)).unwrap();
    // The synthetic source remains open; recognition is read-only and must
    // see its committed WAL version rather than the old main-file value.
    assert_eq!(
        upgrade_staged_databases(&fixture.root, &AtomicBool::new(false)),
        Err(UpgradeFailure::UnsupportedSchema)
    );
    assert_eq!(fs::read(fixture.path(Kind::Pi)).unwrap(), main_before);
    assert_eq!(
        recognize(
            &fixture.connection(Kind::Operations),
            Kind::Operations,
            &contract().unwrap()
        )
        .unwrap(),
        "operations0"
    );
    drop(pi);
}

#[test]
fn whitespace_inside_sql_literals_never_matches_a_different_constraint() {
    assert_ne!(
        normalize("CHECK (value='a b')"),
        normalize("CHECK (value='a  b')")
    );
    assert_eq!(
        normalize("CREATE TABLE x (\n value TEXT\n)"),
        "CREATE TABLE x ( value TEXT )"
    );
    assert_ne!(
        normalize("CHECK (value='a''  b')"),
        normalize("CHECK (value='a'' b')")
    );
}
