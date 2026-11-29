// SPDX-License-Identifier: AGPL-3.0-or-later
//! Exact current-schema admission, with no legacy conversion or version guess.
use super::{Failure, Result, check_cancel, db, err, io, open_db};
use rusqlite::Connection;
use serde_json::Value;
use std::{fs, io::Read, path::Path, sync::atomic::AtomicBool};

const CONTRACT: &str = r#"{"piCommit":"d36266e06669c6991a7c9509d1da04d18d30378d","piVersion":"1.5.2","schemas":{"pi2":[{"name":"conversations_by_owner_conversation","kind":"index","table":"conversations","sql":"CREATE INDEX conversations_by_owner_conversation ON conversations (owner_conversation_id, id)"},{"name":"conversations_by_owner_task","kind":"index","table":"conversations","sql":"CREATE INDEX conversations_by_owner_task ON conversations (owner_task_id, id)"},{"name":"document_revisions_by_kind","kind":"index","table":"document_revisions","sql":"CREATE INDEX document_revisions_by_kind ON document_revisions (document_id, kind, seq DESC)"},{"name":"documents_by_address","kind":"index","table":"documents","sql":"CREATE INDEX documents_by_address\n\t\t\tON documents (kind, scope_kind, owner_id, family, key_value, created_at DESC, retired_at)"},{"name":"documents_by_scope","kind":"index","table":"documents","sql":"CREATE INDEX documents_by_scope ON documents (scope_kind, owner_id, id)"},{"name":"documents_by_scope_kind","kind":"index","table":"documents","sql":"CREATE INDEX documents_by_scope_kind ON documents (scope_kind, owner_id, kind, id)"},{"name":"entries_by_conversation","kind":"index","table":"entries","sql":"CREATE INDEX entries_by_conversation ON entries (conversation_id, id DESC)"},{"name":"entry_heads_by_conversation","kind":"index","table":"entries","sql":"CREATE INDEX entry_heads_by_conversation ON entries (conversation_id, id DESC) WHERE head IS NOT NULL"},{"name":"sqlite_autoindex_document_revisions_1","kind":"index","table":"document_revisions","sql":null},{"name":"submissions_by_conversation","kind":"index","table":"submissions","sql":"CREATE INDEX submissions_by_conversation ON submissions (conversation_id, id)"},{"name":"submissions_by_request","kind":"index","table":"submissions","sql":"CREATE INDEX submissions_by_request ON submissions (conversation_id, request_id)"},{"name":"submissions_by_status","kind":"index","table":"submissions","sql":"CREATE INDEX submissions_by_status ON submissions (status, id)"},{"name":"tasks_by_abort_requested","kind":"index","table":"tasks","sql":"CREATE INDEX tasks_by_abort_requested ON tasks (abort_requested, id)"},{"name":"tasks_by_background","kind":"index","table":"tasks","sql":"CREATE INDEX tasks_by_background ON tasks (background, id)"},{"name":"tasks_by_conversation","kind":"index","table":"tasks","sql":"CREATE INDEX tasks_by_conversation ON tasks (conversation_id, id)"},{"name":"tasks_by_kind","kind":"index","table":"tasks","sql":"CREATE INDEX tasks_by_kind ON tasks (kind, id)"},{"name":"tasks_by_status","kind":"index","table":"tasks","sql":"CREATE INDEX tasks_by_status ON tasks (status, id)"},{"name":"conversations","kind":"table","table":"conversations","sql":"CREATE TABLE conversations (\n\t\t\tid INTEGER PRIMARY KEY,\n\t\t\towner_conversation_id INTEGER,\n\t\t\towner_task_id INTEGER,\n\t\t\trecord TEXT NOT NULL CHECK (json_valid(record))\n\t\t) STRICT"},{"name":"document_revisions","kind":"table","table":"document_revisions","sql":"CREATE TABLE document_revisions (\n\t\t\tdocument_id INTEGER NOT NULL,\n\t\t\tseq INTEGER NOT NULL,\n\t\t\tkind TEXT NOT NULL CHECK (kind IN ('base', 'delta')),\n\t\t\tversion INTEGER NOT NULL,\n\t\t\tcontent TEXT NOT NULL CHECK (json_valid(content)),\n\t\t\tPRIMARY KEY (document_id, seq)\n\t\t) STRICT"},{"name":"documents","kind":"table","table":"documents","sql":"CREATE TABLE documents (\n\t\t\tid INTEGER PRIMARY KEY,\n\t\t\tkind TEXT NOT NULL,\n\t\t\tfamily INTEGER NOT NULL CHECK (family IN (0, 1)),\n\t\t\tkey_value TEXT NOT NULL,\n\t\t\tscope_kind TEXT NOT NULL CHECK (scope_kind IN ('session', 'conversation', 'task')),\n\t\t\towner_id INTEGER NOT NULL,\n\t\t\tcreated_at INTEGER NOT NULL,\n\t\t\tretired_at INTEGER,\n\t\t\trecord TEXT NOT NULL CHECK (json_valid(record))\n\t\t) STRICT"},{"name":"durable_metadata","kind":"table","table":"durable_metadata","sql":"CREATE TABLE durable_metadata (\n\t\t\tsingleton INTEGER PRIMARY KEY CHECK (singleton = 1),\n\t\t\tnext_id TEXT NOT NULL,\n\t\t\tnext_seq INTEGER NOT NULL\n\t\t) STRICT"},{"name":"durable_schema","kind":"table","table":"durable_schema","sql":"CREATE TABLE durable_schema (\n\t\t\tsingleton INTEGER PRIMARY KEY CHECK (singleton = 1),\n\t\t\tversion INTEGER NOT NULL CHECK (version >= 0)\n\t\t) STRICT"},{"name":"entries","kind":"table","table":"entries","sql":"CREATE TABLE entries (\n\t\t\tid INTEGER PRIMARY KEY,\n\t\t\tconversation_id INTEGER NOT NULL,\n\t\t\thead INTEGER,\n\t\t\tcommit_seq INTEGER NOT NULL,\n\t\t\trecord TEXT NOT NULL CHECK (json_valid(record))\n\t\t) STRICT"},{"name":"record_ids","kind":"table","table":"record_ids","sql":"CREATE TABLE record_ids (\n\t\t\tid INTEGER PRIMARY KEY,\n\t\t\trecord_type TEXT NOT NULL CHECK (record_type IN ('conversation', 'entry', 'task', 'submission', 'document'))\n\t\t) STRICT"},{"name":"submissions","kind":"table","table":"submissions","sql":"CREATE TABLE submissions (\n\t\t\tid INTEGER PRIMARY KEY,\n\t\t\tconversation_id INTEGER NOT NULL,\n\t\t\trequest_id TEXT,\n\t\t\tstatus TEXT NOT NULL CHECK (status IN ('queued', 'placed', 'done', 'unanswered')),\n\t\t\trecord TEXT NOT NULL CHECK (json_valid(record))\n\t\t) STRICT"},{"name":"tasks","kind":"table","table":"tasks","sql":"CREATE TABLE \"tasks\" (\n\t\t\tid INTEGER PRIMARY KEY,\n\t\t\tconversation_id INTEGER NOT NULL,\n\t\t\tkind TEXT NOT NULL,\n\t\t\tstatus TEXT NOT NULL CHECK (status IN ('pending', 'running', 'waiting', 'sleeping', 'completing', 'terminal')),\n\t\t\tabort_requested INTEGER NOT NULL CHECK (abort_requested IN (0, 1)),\n\t\t\tbackground INTEGER NOT NULL CHECK (background IN (0, 1)),\n\t\t\trecord TEXT NOT NULL CHECK (json_valid(record))\n\t\t) STRICT"}],"bindings":[{"name":"conversation_bindings_target","kind":"index","table":"conversation_bindings","sql":"CREATE INDEX conversation_bindings_target ON conversation_bindings(project_id, mode, sequence)"},{"name":"sqlite_autoindex_conversation_bindings_1","kind":"index","table":"conversation_bindings","sql":null},{"name":"conversation_bindings","kind":"table","table":"conversation_bindings","sql":"CREATE TABLE conversation_bindings (\n        sequence INTEGER PRIMARY KEY AUTOINCREMENT,\n        conversation_id INTEGER UNIQUE NOT NULL CHECK (conversation_id >= 0 AND conversation_id <= 9007199254740991),\n        project_id TEXT NOT NULL,\n        mode TEXT NOT NULL CHECK (mode IN ('chat','script','edit'))\n    )"},{"name":"sqlite_sequence","kind":"table","table":"sqlite_sequence","sql":"CREATE TABLE sqlite_sequence(name,seq)"},{"name":"immutable_conversation_bindings_delete","kind":"trigger","table":"conversation_bindings","sql":"CREATE TRIGGER immutable_conversation_bindings_delete BEFORE DELETE ON conversation_bindings\n        BEGIN SELECT RAISE(ABORT, 'conversation bindings are immutable'); END"},{"name":"immutable_conversation_bindings_update","kind":"trigger","table":"conversation_bindings","sql":"CREATE TRIGGER immutable_conversation_bindings_update BEFORE UPDATE ON conversation_bindings\n        BEGIN SELECT RAISE(ABORT, 'conversation bindings are immutable'); END"}],"operations3":[{"name":"sqlite_autoindex_operations_1","kind":"index","table":"operations","sql":null},{"name":"sqlite_autoindex_saved_documents_1","kind":"index","table":"saved_documents","sql":null},{"name":"operation_reviews","kind":"table","table":"operation_reviews","sql":"CREATE TABLE operation_reviews (\n           operation_id INTEGER PRIMARY KEY, generation TEXT NOT NULL,\n           fact_fingerprint TEXT NOT NULL, review_fingerprint TEXT NOT NULL,\n           facts TEXT NOT NULL\n         )"},{"name":"operations","kind":"table","table":"operations","sql":"CREATE TABLE operations (\n           id INTEGER PRIMARY KEY AUTOINCREMENT,\n           conversation TEXT NOT NULL, task TEXT NOT NULL, call TEXT NOT NULL,\n           request TEXT NOT NULL, project TEXT NOT NULL,\n           session TEXT NOT NULL, expected_revision TEXT NOT NULL,\n           receipt TEXT, result_session TEXT, result_revision TEXT,\n           saved TEXT, notified INTEGER NOT NULL DEFAULT 0 CHECK (notified IN (0,1)),\n           UNIQUE (conversation,task,call),\n           CHECK (saved IS NULL OR receipt IS NOT NULL),\n           CHECK (notified=0 OR saved IS NOT NULL)\n         )"},{"name":"saved_documents","kind":"table","table":"saved_documents","sql":"CREATE TABLE saved_documents (\n           project TEXT NOT NULL, generation TEXT NOT NULL,\n           session TEXT NOT NULL, revision TEXT NOT NULL,\n           evidence TEXT NOT NULL, document TEXT NOT NULL, candidates TEXT NOT NULL,\n           PRIMARY KEY(project,generation,session,revision)\n         )"},{"name":"sqlite_sequence","kind":"table","table":"sqlite_sequence","sql":"CREATE TABLE sqlite_sequence(name,seq)"}],"scripts":[{"name":"sqlite_autoindex_script_candidates_1","kind":"index","table":"script_candidates","sql":null},{"name":"sqlite_autoindex_script_documents_1","kind":"index","table":"script_documents","sql":null},{"name":"sqlite_autoindex_script_documents_2","kind":"index","table":"script_documents","sql":null},{"name":"sqlite_autoindex_script_versions_1","kind":"index","table":"script_versions","sql":null},{"name":"script_candidates","kind":"table","table":"script_candidates","sql":"CREATE TABLE script_candidates (\n        candidate_id TEXT PRIMARY KEY NOT NULL,\n        document_id TEXT NOT NULL REFERENCES script_documents(document_id),\n        base_revision INTEGER NOT NULL CHECK (base_revision > 0),\n        edit_revision INTEGER NOT NULL CHECK (edit_revision >= 0),\n        source_sha256 TEXT NOT NULL CHECK (length(source_sha256) = 64),\n        content TEXT NOT NULL,\n        sha256 TEXT NOT NULL CHECK (length(sha256) = 64)\n    )"},{"name":"script_documents","kind":"table","table":"script_documents","sql":"CREATE TABLE script_documents (\n        project_id TEXT PRIMARY KEY NOT NULL,\n        document_id TEXT UNIQUE NOT NULL,\n        revision INTEGER NOT NULL CHECK (revision > 0),\n        head_version INTEGER NOT NULL CHECK (head_version > 0),\n        selected_version INTEGER,\n        FOREIGN KEY(document_id, selected_version)\n            REFERENCES script_versions(document_id, version) DEFERRABLE INITIALLY DEFERRED\n    )"},{"name":"script_versions","kind":"table","table":"script_versions","sql":"CREATE TABLE script_versions (\n        document_id TEXT NOT NULL REFERENCES script_documents(document_id),\n        version INTEGER NOT NULL CHECK (version > 0),\n        content TEXT NOT NULL,\n        sha256 TEXT NOT NULL CHECK (length(sha256) = 64),\n        candidate_id TEXT REFERENCES script_candidates(candidate_id),\n        PRIMARY KEY(document_id, version)\n    )"},{"name":"immutable_script_candidates_delete","kind":"trigger","table":"script_candidates","sql":"CREATE TRIGGER immutable_script_candidates_delete BEFORE DELETE ON script_candidates\n        BEGIN SELECT RAISE(ABORT, 'script candidates are immutable'); END"},{"name":"immutable_script_candidates_update","kind":"trigger","table":"script_candidates","sql":"CREATE TRIGGER immutable_script_candidates_update BEFORE UPDATE ON script_candidates\n        BEGIN SELECT RAISE(ABORT, 'script candidates are immutable'); END"},{"name":"immutable_script_versions_delete","kind":"trigger","table":"script_versions","sql":"CREATE TRIGGER immutable_script_versions_delete BEFORE DELETE ON script_versions\n        BEGIN SELECT RAISE(ABORT, 'script versions are immutable'); END"},{"name":"immutable_script_versions_update","kind":"trigger","table":"script_versions","sql":"CREATE TRIGGER immutable_script_versions_update BEFORE UPDATE ON script_versions\n        BEGIN SELECT RAISE(ABORT, 'script versions are immutable'); END"}]}}"#;
const PI_COMMIT: &str = "d36266e06669c6991a7c9509d1da04d18d30378d";
const DATABASES: [(&str, &str); 4] = [
    ("data/bk-cat/agent-session/pi-session.sqlite3", "pi2"),
    (
        "data/bk-cat/agent-session/native-conversations.sqlite3",
        "bindings",
    ),
    (
        "data/bk-cat/agent-session/native-operations.sqlite3",
        "operations3",
    ),
    (
        "data/bk-cat/script-workspaces/script-versions.sqlite3",
        "scripts",
    ),
];

#[derive(Debug, PartialEq, Eq)]
struct Object {
    name: String,
    kind: String,
    table: String,
    sql: Option<String>,
}

// Only whitespace outside literals/quoted identifiers is normalized. Unknown
// CHECK constraints or extra objects never become an accepted current schema.
fn normalize(sql: &str) -> String {
    let mut output = String::new();
    let mut quoted = None;
    let mut whitespace = false;
    for c in sql.chars() {
        if let Some(end) = quoted {
            output.push(c);
            if c == end {
                quoted = None;
            }
        } else if c.is_ascii_whitespace() {
            whitespace = !output.is_empty();
        } else {
            if whitespace {
                output.push(' ');
                whitespace = false;
            }
            output.push(c);
            quoted = match c {
                '\'' | '"' | '`' => Some(c),
                '[' => Some(']'),
                _ => None,
            };
        }
    }
    output
}

fn schema(connection: &Connection) -> Result<Vec<Object>> {
    let mut statement = connection
        .prepare("SELECT name,type,tbl_name,sql FROM sqlite_schema ORDER BY type,name")
        .map_err(db)?;
    let mut rows = statement.query([]).map_err(db)?;
    let mut found = Vec::new();
    while let Some(row) = rows.next().map_err(db)? {
        let sql: Option<String> = row.get(3).map_err(db)?;
        if found.len() >= 64 || sql.as_ref().is_some_and(|v| v.len() > 131_072) {
            return Err(err(Failure::UnsupportedSchema));
        }
        found.push(Object {
            name: row.get(0).map_err(db)?,
            kind: row.get(1).map_err(db)?,
            table: row.get(2).map_err(db)?,
            sql: sql.map(|v| normalize(&v)),
        });
    }
    Ok(found)
}

pub(super) fn validate(root: &Path, cancel: &AtomicBool) -> Result<()> {
    let contract: Value =
        serde_json::from_str(CONTRACT).map_err(|_| err(Failure::UnsupportedSchema))?;
    if contract["piCommit"] != PI_COMMIT || contract["piVersion"] != "1.5.2" {
        return Err(err(Failure::UnsupportedSchema));
    }
    for (relative, key) in DATABASES {
        check_cancel(cancel)?;
        let path = root.join(relative);
        match fs::symlink_metadata(&path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                for suffix in ["-wal", "-shm", "-journal"] {
                    match fs::symlink_metadata(root.join(format!("{relative}{suffix}"))) {
                        Ok(_) => return Err(err(Failure::InvalidSession)),
                        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                        Err(e) => return Err(io(e)),
                    }
                }
                continue;
            }
            Err(e) => return Err(io(e)),
            Ok(_) => {}
        }
        // Export consolidates the owned copy first. An import envelope must
        // already be sealed in rollback-journal mode, so read-only validation
        // cannot need to create/update a shared-memory file beside its input.
        for suffix in ["-wal", "-shm", "-journal"] {
            match fs::symlink_metadata(root.join(format!("{relative}{suffix}"))) {
                Ok(_) => return Err(err(Failure::InvalidSession)),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(io(e)),
            }
        }
        let mut _pin = super::Guard::file(&path)?;
        let mut header = [0u8; 20];
        _pin.file.read_exact(&mut header).map_err(io)?;
        if &header[..16] != b"SQLite format 3\0" || header[18] != 1 || header[19] != 1 {
            return Err(err(Failure::InvalidSession));
        }
        let connection = open_db(&path, false)?;
        let expected = contract["schemas"][key]
            .as_array()
            .ok_or_else(|| err(Failure::UnsupportedSchema))?
            .iter()
            .map(|row| {
                Ok(Object {
                    name: row["name"]
                        .as_str()
                        .ok_or_else(|| err(Failure::UnsupportedSchema))?
                        .into(),
                    kind: row["kind"]
                        .as_str()
                        .ok_or_else(|| err(Failure::UnsupportedSchema))?
                        .into(),
                    table: row["table"]
                        .as_str()
                        .ok_or_else(|| err(Failure::UnsupportedSchema))?
                        .into(),
                    sql: if row["sql"].is_null() {
                        None
                    } else {
                        Some(normalize(
                            row["sql"]
                                .as_str()
                                .ok_or_else(|| err(Failure::UnsupportedSchema))?,
                        ))
                    },
                })
            })
            .collect::<Result<Vec<_>>>()?;
        if schema(&connection)? != expected {
            return Err(err(Failure::UnsupportedSchema));
        }
        let user: i64 = connection
            .pragma_query_value(None, "user_version", |r| r.get(0))
            .map_err(db)?;
        let application: i64 = connection
            .pragma_query_value(None, "application_id", |r| r.get(0))
            .map_err(db)?;
        let correct = match key {
            "pi2" => {
                let (count, version): (i64, Option<i64>) = connection
                    .query_row(
                        "SELECT count(*),max(version) FROM durable_schema WHERE singleton=1",
                        [],
                        |r| Ok((r.get(0)?, r.get(1)?)),
                    )
                    .map_err(db)?;
                count == 1 && version == Some(2) && user == 0 && application == 0
            }
            "bindings" => user == 1 && application == 0x424b4342,
            "scripts" => user == 1 && application == 0x424b4353,
            "operations3" => user == 0 && application == 0,
            _ => false,
        };
        if !correct {
            return Err(err(Failure::UnsupportedSchema));
        }
        let integrity: String = connection
            .pragma_query_value(None, "integrity_check", |r| r.get(0))
            .map_err(db)?;
        if integrity != "ok" {
            return Err(err(Failure::InvalidSession));
        }
        let mut statement = connection.prepare("PRAGMA foreign_key_check").map_err(db)?;
        if statement
            .query([])
            .map_err(db)?
            .next()
            .map_err(db)?
            .is_some()
        {
            return Err(err(Failure::InconsistentReferences));
        }
    }
    Ok(())
}
