// SPDX-License-Identifier: AGPL-3.0-or-later
//! Explicit conversions for an already copied, private, unpublished profile.
//!
//! The caller owns the staging directory and discards it on any error. This
//! module must never receive an old profile, a published profile, or a live
//! database. It checks every selected database before the first schema write.
//! Original task records and operation facts are copied without reinterpretation.
//! Existing recovery reviews are deliberately left for the caller's complete
//! relationship validation, then its common authorization-invalidation step.

use std::fs::{self, OpenOptions};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use rusqlite::{Connection, OpenFlags, TransactionBehavior};
use serde_json::Value;

const CONTRACT: &str = include_str!("schemas.json");
const PI_COMMIT: &str = "d36266e06669c6991a7c9509d1da04d18d30378d";
const DATABASES: [(&str, Kind); 4] = [
    ("data/bk-cat/agent-session/pi-session.sqlite3", Kind::Pi),
    (
        "data/bk-cat/agent-session/native-conversations.sqlite3",
        Kind::Bindings,
    ),
    (
        "data/bk-cat/agent-session/native-operations.sqlite3",
        Kind::Operations,
    ),
    (
        "data/bk-cat/script-workspaces/script-versions.sqlite3",
        Kind::Scripts,
    ),
];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum UpgradeFailure {
    UnsupportedSchema,
    InvalidDatabase,
    Io,
    Cancelled,
}
type Result<T> = std::result::Result<T, UpgradeFailure>;

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub(super) struct UpgradeSummary {
    pub pi_one_to_two: bool,
    pub operation_tables_added: u32,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Kind {
    Pi,
    Bindings,
    Operations,
    Scripts,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct Object {
    name: String,
    kind: String,
    table: String,
    sql: Option<String>,
}

struct Plan {
    path: PathBuf,
    kind: Kind,
    schema: String,
}

fn db(_: rusqlite::Error) -> UpgradeFailure {
    UpgradeFailure::InvalidDatabase
}
fn io(_: std::io::Error) -> UpgradeFailure {
    UpgradeFailure::Io
}
fn cancel(flag: &AtomicBool) -> Result<()> {
    if flag.load(Ordering::Acquire) {
        Err(UpgradeFailure::Cancelled)
    } else {
        Ok(())
    }
}

// Only whitespace outside SQL literals/quoted identifiers is normalized.
// Literal contents remain exact; an unknown CHECK constraint cannot become
// equal merely because its string value contains different whitespace.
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

fn contract() -> Result<Value> {
    let value: Value =
        serde_json::from_str(CONTRACT).map_err(|_| UpgradeFailure::UnsupportedSchema)?;
    if value["piCommit"].as_str() != Some(PI_COMMIT) || value["piVersion"].as_str() != Some("1.5.2")
    {
        return Err(UpgradeFailure::UnsupportedSchema);
    }
    Ok(value)
}

fn expected(contract: &Value, key: &str) -> Result<Vec<Object>> {
    contract["schemas"][key]
        .as_array()
        .ok_or(UpgradeFailure::UnsupportedSchema)?
        .iter()
        .map(|row| {
            Ok(Object {
                name: row["name"]
                    .as_str()
                    .ok_or(UpgradeFailure::UnsupportedSchema)?
                    .into(),
                kind: row["kind"]
                    .as_str()
                    .ok_or(UpgradeFailure::UnsupportedSchema)?
                    .into(),
                table: row["table"]
                    .as_str()
                    .ok_or(UpgradeFailure::UnsupportedSchema)?
                    .into(),
                sql: if row["sql"].is_null() {
                    None
                } else {
                    Some(normalize(
                        row["sql"]
                            .as_str()
                            .ok_or(UpgradeFailure::UnsupportedSchema)?,
                    ))
                },
            })
        })
        .collect()
}

fn schema(connection: &Connection) -> Result<Vec<Object>> {
    let mut statement = connection
        .prepare("SELECT name,type,tbl_name,sql FROM sqlite_schema ORDER BY type,name")
        .map_err(db)?;
    let mut rows = statement.query([]).map_err(db)?;
    let mut result = Vec::new();
    while let Some(row) = rows.next().map_err(db)? {
        let sql: Option<String> = row.get(3).map_err(db)?;
        if result.len() >= 64 || sql.as_ref().is_some_and(|sql| sql.len() > 131_072) {
            return Err(UpgradeFailure::UnsupportedSchema);
        }
        result.push(Object {
            name: row.get(0).map_err(db)?,
            kind: row.get(1).map_err(db)?,
            table: row.get(2).map_err(db)?,
            sql: sql.map(|sql| normalize(&sql)),
        });
    }
    Ok(result)
}

fn open(path: &Path, writable: bool) -> Result<Connection> {
    let metadata = fs::symlink_metadata(path).map_err(io)?;
    if !metadata.is_file() || metadata.file_type().is_symlink() {
        return Err(UpgradeFailure::UnsupportedSchema);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if metadata.file_attributes() & 0x400 != 0 {
            return Err(UpgradeFailure::UnsupportedSchema);
        }
    }
    let flags = if writable {
        OpenFlags::SQLITE_OPEN_READ_WRITE
    } else {
        OpenFlags::SQLITE_OPEN_READ_ONLY
    };
    let connection =
        crate::sqlite_path::open(path, flags | OpenFlags::SQLITE_OPEN_NO_MUTEX).map_err(db)?;
    connection
        .execute_batch(
            "PRAGMA trusted_schema=OFF; PRAGMA foreign_keys=ON; PRAGMA recursive_triggers=OFF;",
        )
        .map_err(db)?;
    Ok(connection)
}

fn recognize(connection: &Connection, kind: Kind, contract: &Value) -> Result<String> {
    let objects = schema(connection)?;
    let keys: &[&str] = match kind {
        Kind::Pi => &["pi1", "pi2"],
        Kind::Bindings => &["bindings"],
        Kind::Operations => &["operations0", "operations1", "operations2", "operations3"],
        Kind::Scripts => &["scripts"],
    };
    let key = keys
        .iter()
        .copied()
        .find(|key| expected(contract, key).is_ok_and(|expected| objects == expected))
        .ok_or(UpgradeFailure::UnsupportedSchema)?;
    let user: i64 = connection
        .pragma_query_value(None, "user_version", |row| row.get(0))
        .map_err(db)?;
    let app: i64 = connection
        .pragma_query_value(None, "application_id", |row| row.get(0))
        .map_err(db)?;
    let valid = match kind {
        Kind::Pi => {
            // durable_schema.version, read through SQLite (including WAL), is
            // the Pi logical version. PRAGMA user_version is not that version.
            let (count, version): (i64, Option<i64>) = connection
                .query_row(
                    "SELECT count(*), max(version) FROM durable_schema WHERE singleton=1",
                    [],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .map_err(db)?;
            count == 1 && version == Some(if key == "pi1" { 1 } else { 2 }) && user == 0 && app == 0
        }
        Kind::Bindings => user == 1 && app == 0x424b4342,
        Kind::Operations => user == 0 && app == 0,
        Kind::Scripts => user == 1 && app == 0x424b4353,
    };
    if !valid {
        return Err(UpgradeFailure::UnsupportedSchema);
    }
    Ok(key.into())
}

fn integrity(connection: &Connection) -> Result<()> {
    let integrity: String = connection
        .pragma_query_value(None, "integrity_check", |row| row.get(0))
        .map_err(db)?;
    if integrity != "ok" {
        return Err(UpgradeFailure::InvalidDatabase);
    }
    let mut check = connection.prepare("PRAGMA foreign_key_check").map_err(db)?;
    if check.query([]).map_err(db)?.next().map_err(db)?.is_some() {
        return Err(UpgradeFailure::InvalidDatabase);
    }
    Ok(())
}

/// Called only after the existing migration copied and consolidated its owned
/// stage. On success the caller must still validate all records/relationships,
/// invalidate old reviews, seal and inventory, then publish without overwrite.
pub(super) fn upgrade_staged_databases(
    root: &Path,
    cancellation: &AtomicBool,
) -> Result<UpgradeSummary> {
    upgrade_with(root, cancellation, &mut |_| Ok(()))
}

fn upgrade_with(
    root: &Path,
    cancellation: &AtomicBool,
    observe: &mut impl FnMut(usize) -> Result<()>,
) -> Result<UpgradeSummary> {
    let contract = contract()?;
    let mut plans = Vec::new();
    // Preflight all four databases before mutating even the first one. A newer
    // database or extra trigger/table/column is not treated as an old format.
    for (relative, kind) in DATABASES {
        cancel(cancellation)?;
        let path = root.join(relative);
        match fs::symlink_metadata(&path) {
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                for suffix in ["-wal", "-shm", "-journal"] {
                    let sidecar = root.join(format!("{relative}{suffix}"));
                    match fs::symlink_metadata(sidecar) {
                        Ok(_) => return Err(UpgradeFailure::InvalidDatabase),
                        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                        Err(error) => return Err(io(error)),
                    }
                }
            }
            Err(error) => return Err(io(error)),
            Ok(_) => {
                let connection = open(&path, false)?;
                let schema = recognize(&connection, kind, &contract)?;
                integrity(&connection)?;
                plans.push(Plan { path, kind, schema });
            }
        }
    }
    cancel(cancellation)?;
    let mut summary = UpgradeSummary::default();
    for plan in plans {
        let target = match plan.kind {
            Kind::Pi => "pi2",
            Kind::Operations => "operations3",
            _ => &plan.schema,
        };
        if plan.schema == target {
            continue;
        }
        cancel(cancellation)?;
        let mut connection = open(&plan.path, true)?;
        let transaction = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(db)?;
        if recognize(&transaction, plan.kind, &contract)? != plan.schema {
            return Err(UpgradeFailure::UnsupportedSchema);
        }
        let statements: Vec<&str> = if plan.kind == Kind::Pi {
            contract["piMigrations"]
                .as_array()
                .ok_or(UpgradeFailure::UnsupportedSchema)?
                .iter()
                .find(|migration| migration["version"].as_u64() == Some(2))
                .ok_or(UpgradeFailure::UnsupportedSchema)?["statements"]
                .as_array()
                .ok_or(UpgradeFailure::UnsupportedSchema)?
                .iter()
                .map(|sql| sql.as_str().ok_or(UpgradeFailure::UnsupportedSchema))
                .collect::<Result<_>>()?
        } else {
            let mut statements = Vec::new();
            if plan.schema == "operations0" || plan.schema == "operations2" {
                statements.push(
                    contract["nativeStatements"]["saved_documents"]
                        .as_str()
                        .ok_or(UpgradeFailure::UnsupportedSchema)?,
                );
            }
            if plan.schema == "operations0" || plan.schema == "operations1" {
                statements.push(
                    contract["nativeStatements"]["operation_reviews"]
                        .as_str()
                        .ok_or(UpgradeFailure::UnsupportedSchema)?,
                );
            }
            statements
        };
        for (index, sql) in statements.iter().enumerate() {
            cancel(cancellation)?;
            transaction.execute_batch(sql).map_err(db)?;
            observe(index)?;
        }
        if plan.kind == Kind::Pi
            && transaction
                .execute(
                    "UPDATE durable_schema SET version=2 WHERE singleton=1 AND version=1",
                    [],
                )
                .map_err(db)?
                != 1
        {
            return Err(UpgradeFailure::UnsupportedSchema);
        }
        if recognize(&transaction, plan.kind, &contract)? != target {
            return Err(UpgradeFailure::UnsupportedSchema);
        }
        integrity(&transaction)?;
        cancel(cancellation)?;
        transaction.commit().map_err(db)?;
        connection
            .close()
            .map_err(|_| UpgradeFailure::InvalidDatabase)?;
        OpenOptions::new()
            .write(true)
            .open(&plan.path)
            .map_err(io)?
            .sync_all()
            .map_err(io)?;
        if plan.kind == Kind::Pi {
            summary.pi_one_to_two = true;
        } else {
            summary.operation_tables_added += statements.len() as u32;
        }
    }
    Ok(summary)
}

#[cfg(test)]
#[path = "schema_upgrade_tests.rs"]
mod tests;
