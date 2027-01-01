// SPDX-License-Identifier: AGPL-3.0-or-later

//! Import an explicitly authorised, already copied project snapshot.
//!
//! The native caller owns the roots. No root is deserialised from an import
//! request, and no source-document path is opened. Only explicit relative
//! staging bindings are read. A complete manifest is the publication boundary.
//! This module neither opens editor sessions nor restores agent grants.

use std::collections::{BTreeMap, BTreeSet};
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use concat_doc::Document;
use concat_doc::model::{Cover, MediaId, MediaKind, Model};
use serde::de::{self, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};

const MAX_MANIFEST_BYTES: u64 = 64 * 1024 * 1024;
const ORIGINAL: &str = ".bkcut-import-source.json";
const RECEIPT: &str = ".bkcut-import-receipt.json";
const OWNER: &str = ".bkcut-import-owner";
const TEMP_MANIFEST: &str = ".bkcut-import-manifest.tmp";
const MANIFESTS: [&str; 2] = ["concat.json", "wolfcut.json"];

/// Native-owned context. Deliberately has no Serialize/Deserialize implementation.
#[derive(Clone)]
pub struct ImportContext {
    staging_root: PathBuf,
    projects_root: PathBuf,
    registered_projects: Vec<PathBuf>,
    owner_token: Option<String>,
}

impl ImportContext {
    /// Bind the staging and publication roots and the caller's known projects.
    pub fn new(
        staging_root: PathBuf,
        projects_root: PathBuf,
        registered_projects: Vec<PathBuf>,
    ) -> Self {
        Self {
            staging_root,
            projects_root,
            registered_projects,
            owner_token: None,
        }
    }

    /// Bind the native job ledger's private token. Never take this from a request.
    pub fn with_owner_token(mut self, owner_token: String) -> Self {
        self.owner_token = Some(owner_token);
        self
    }
}

/// How a project uses a staged asset.
#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum ReferenceKind {
    /// A file in the media bin.
    Media,
    /// A typeface used by the document.
    Font,
    /// An image used as the project cover.
    PictureCover,
}

/// One external asset discovered while inspecting a manifest.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DependencyReference {
    /// Binding key assigned by the inspector.
    pub reference: String,
    /// The role of this asset in the project.
    pub kind: ReferenceKind,
    /// Original path for matching only. The importer never opens it.
    pub source_path: String,
}

/// Dependencies and identity of a staged project before publication.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Inspection {
    /// Inspection format version.
    pub schema: u32,
    /// Recognised file name of the staged manifest.
    pub manifest_name: String,
    /// SHA-256 of the inspected source bytes.
    pub source_sha256: String,
    /// Display name read from the source.
    pub name: String,
    /// Existing persistent identity, if present.
    pub persistent_project_id: Option<String>,
    /// Assets that require explicit staging bindings.
    pub references: Vec<DependencyReference>,
}

/// A caller-supplied mapping from one reference to a verified staged file.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct AssetBinding {
    /// Key returned by inspection.
    pub reference: String,
    /// Relative path under the staging root.
    pub staged_path: String,
    /// Expected file size in bytes.
    pub bytes: u64,
    /// Expected SHA-256 of the staged contents.
    pub sha256: String,
}

/// Assets authorised for a particular inspected snapshot.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ImportRequest {
    /// Digest that binds this request to the inspected manifest.
    pub source_sha256: String,
    /// Files supplied for the inspected dependencies.
    pub bindings: Vec<AssetBinding>,
}

/// How the importer obtained the resulting project.
#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum ImportDisposition {
    /// This operation published the project.
    Published,
    /// An existing receipt matched the request.
    AlreadyImported,
}

/// Verified result of importing a staged snapshot.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ImportOutcome {
    /// Whether publication was new or already complete.
    pub disposition: ImportDisposition,
    /// Directory of the resulting project.
    pub path: String,
    /// Fingerprint used to identify the import.
    pub fingerprint: String,
    /// Display name of the resulting project.
    pub name: String,
    /// Persistent identity of the resulting project.
    pub persistent_project_id: String,
}

/// State of a previous import after recovery.
#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum RecoveryDisposition {
    /// No matching destination was found.
    Absent,
    /// An incomplete destination owned by this job was removed.
    Cleaned,
    /// The published project was verified.
    Published,
}

/// Result of reconciling an interrupted import.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RecoveryOutcome {
    /// State established by recovery.
    pub disposition: RecoveryDisposition,
    /// Verified project when publication completed.
    pub published: Option<ImportOutcome>,
}

/// Stable failure categories returned to the native import caller.
#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum ImportErrorCode {
    /// The caller supplied invalid roots or ownership information.
    InvalidContext,
    /// A path failed containment or file safety checks.
    UnsafePath,
    /// Multiple candidate manifests were found.
    AmbiguousManifest,
    /// No supported manifest name was found.
    MissingManifest,
    /// Manifest contents could not be decoded or validated.
    MalformedManifest,
    /// The snapshot uses a document format this importer cannot publish.
    UnsupportedDocument,
    /// The project identity is malformed.
    InvalidIdentity,
    /// The inspected source no longer matches the request.
    SourceChanged,
    /// A required dependency was not supplied.
    MissingBinding,
    /// More than one binding matched a dependency.
    AmbiguousBinding,
    /// A binding did not correspond to the inspection.
    UnexpectedBinding,
    /// Staged contents differed from their declared size or digest.
    ChecksumMismatch,
    /// The proposed destination is already occupied.
    DestinationConflict,
    /// The persistent identity conflicts with another project.
    IdentityConflict,
    /// The receipt does not establish the expected import.
    ReceiptMismatch,
    /// The caller cancelled the operation.
    Cancelled,
    /// A filesystem operation failed before publication.
    IoBeforePublication,
    /// The caller must reconcile the destination before retrying.
    PublicationUncertain,
    /// Another operation holds the required resource.
    Busy,
}

/// A bounded report of an import failure.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ImportError {
    /// Machine-readable failure category.
    pub code: ImportErrorCode,
    /// Affected dependency key, when known.
    pub reference: Option<String>,
    /// Possible publication location for recovery.
    pub published_path: Option<String>,
    /// A bounded internal category, never source JSON, credentials or raw I/O text.
    pub details: Option<String>,
}

impl ImportError {
    fn new(code: ImportErrorCode) -> Self {
        Self {
            code,
            reference: None,
            published_path: None,
            details: None,
        }
    }

    fn reference(code: ImportErrorCode, reference: &str) -> Self {
        Self {
            reference: Some(reference.into()),
            ..Self::new(code)
        }
    }

    fn target(mut self, target: &Path) -> Self {
        self.published_path = Some(target.to_string_lossy().into_owned());
        self
    }
}

impl fmt::Display for ImportError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:?}", self.code)
    }
}

impl std::error::Error for ImportError {}

type Result<T> = std::result::Result<T, ImportError>;

fn io_error(error: io::Error) -> ImportError {
    ImportError {
        details: Some(format!("{:?}", error.kind())),
        ..ImportError::new(ImportErrorCode::IoBeforePublication)
    }
}

fn cancelled(flag: &AtomicBool) -> Result<()> {
    if flag.load(Ordering::Acquire) {
        Err(ImportError::new(ImportErrorCode::Cancelled))
    } else {
        Ok(())
    }
}

fn digest(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

fn valid_digest(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn redirected(metadata: &fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        metadata.file_attributes() & 0x400 != 0
    }
    #[cfg(not(windows))]
    {
        metadata.file_type().is_symlink()
    }
}

fn owned_directory(path: &Path) -> Result<PathBuf> {
    if !path.is_absolute() {
        return Err(ImportError::new(ImportErrorCode::InvalidContext));
    }
    let metadata = fs::symlink_metadata(path).map_err(io_error)?;
    if !metadata.is_dir() || redirected(&metadata) {
        return Err(ImportError::new(ImportErrorCode::UnsafePath));
    }
    // Native platform roots may have platform-owned aliases above them.
    // Canonicalise that trusted root once; reject links in every input below it.
    fs::canonicalize(path).map_err(io_error)
}

fn regular_file(path: &Path) -> Result<fs::Metadata> {
    let metadata = fs::symlink_metadata(path).map_err(io_error)?;
    if !metadata.is_file() || redirected(&metadata) {
        return Err(ImportError::new(ImportErrorCode::UnsafePath));
    }
    Ok(metadata)
}

fn relative_file(root: &Path, relative: &str) -> Result<PathBuf> {
    if relative.is_empty()
        || relative.contains(['\\', ':'])
        || relative.chars().any(|c| c.is_control())
        || relative
            .split('/')
            .any(|p| p.is_empty() || p == "." || p == ".." || p.ends_with(['.', ' ']))
        || Path::new(relative)
            .components()
            .any(|c| !matches!(c, Component::Normal(_)))
    {
        return Err(ImportError::new(ImportErrorCode::UnsafePath));
    }
    let mut path = root.to_path_buf();
    let parts: Vec<_> = relative.split('/').collect();
    for (index, part) in parts.iter().enumerate() {
        path.push(part);
        let metadata = fs::symlink_metadata(&path).map_err(io_error)?;
        if redirected(&metadata)
            || (index + 1 == parts.len() && !metadata.is_file())
            || (index + 1 != parts.len() && !metadata.is_dir())
        {
            return Err(ImportError::new(ImportErrorCode::UnsafePath));
        }
    }
    let canonical = fs::canonicalize(&path).map_err(io_error)?;
    if !canonical.starts_with(root) {
        return Err(ImportError::new(ImportErrorCode::UnsafePath));
    }
    Ok(canonical)
}

struct Context {
    staging: PathBuf,
    projects: PathBuf,
    registered: Vec<PathBuf>,
    owner_token: Option<String>,
}

fn context(input: &ImportContext) -> Result<Context> {
    let staging = owned_directory(&input.staging_root)?;
    let projects = owned_directory(&input.projects_root)?;
    if staging.starts_with(&projects) || projects.starts_with(&staging) {
        return Err(ImportError::new(ImportErrorCode::InvalidContext));
    }
    for name in MANIFESTS {
        if fs::symlink_metadata(projects.join(name)).is_ok() {
            return Err(ImportError::new(ImportErrorCode::InvalidContext));
        }
    }
    if input.registered_projects.iter().any(|p| !p.is_absolute()) {
        return Err(ImportError::new(ImportErrorCode::InvalidContext));
    }
    Ok(Context {
        staging,
        projects,
        registered: input.registered_projects.clone(),
        owner_token: input.owner_token.clone(),
    })
}

/// Reject duplicate JSON object keys rather than silently keeping their last value.
struct UniqueValue(Value);

impl<'de> Deserialize<'de> for UniqueValue {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        struct UniqueVisitor;
        impl<'de> Visitor<'de> for UniqueVisitor {
            type Value = UniqueValue;
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("JSON with unique object keys")
            }
            fn visit_bool<E: de::Error>(self, v: bool) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(v.into()))
            }
            fn visit_i64<E: de::Error>(self, v: i64) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(v.into()))
            }
            fn visit_u64<E: de::Error>(self, v: u64) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(v.into()))
            }
            fn visit_f64<E: de::Error>(self, v: f64) -> std::result::Result<Self::Value, E> {
                serde_json::Number::from_f64(v)
                    .map(|n| UniqueValue(Value::Number(n)))
                    .ok_or_else(|| E::custom("non-finite number"))
            }
            fn visit_str<E: de::Error>(self, v: &str) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(v.into()))
            }
            fn visit_string<E: de::Error>(self, v: String) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(v.into()))
            }
            fn visit_none<E: de::Error>(self) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(Value::Null))
            }
            fn visit_unit<E: de::Error>(self) -> std::result::Result<Self::Value, E> {
                Ok(UniqueValue(Value::Null))
            }
            fn visit_seq<A: SeqAccess<'de>>(
                self,
                mut seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                let mut values = Vec::new();
                while let Some(UniqueValue(value)) = seq.next_element()? {
                    values.push(value);
                }
                Ok(UniqueValue(Value::Array(values)))
            }
            fn visit_map<A: MapAccess<'de>>(
                self,
                mut map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                let mut values = serde_json::Map::new();
                while let Some(key) = map.next_key::<String>()? {
                    if values.contains_key(&key) {
                        return Err(de::Error::custom("duplicate object key"));
                    }
                    let UniqueValue(value) = map.next_value()?;
                    values.insert(key, value);
                }
                Ok(UniqueValue(Value::Object(values)))
            }
        }
        deserializer.deserialize_any(UniqueVisitor)
    }
}

fn unique_json(bytes: &[u8]) -> Result<Value> {
    serde_json::from_slice::<UniqueValue>(bytes)
        .map(|v| v.0)
        .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))
}

struct Source {
    inspection: Inspection,
    original: Vec<u8>,
    document: Value,
}

fn read_source(context: &Context) -> Result<Source> {
    // This protocol transports one earlier manifest, not a native pair.
    // Never mistake an incomplete native transfer for an empty old project.
    for name in [
        "project.concat",
        "project.concat.prev",
        "project.opened.concat",
        "bkcut-save.pending.json",
    ] {
        match fs::symlink_metadata(context.staging.join(name)) {
            Ok(_) => return Err(ImportError::new(ImportErrorCode::UnsupportedDocument)),
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(io_error(error)),
        }
    }
    let mut present = Vec::new();
    for name in MANIFESTS {
        match fs::symlink_metadata(context.staging.join(name)) {
            Ok(metadata) => {
                if !metadata.is_file() || redirected(&metadata) {
                    return Err(ImportError::new(ImportErrorCode::UnsafePath));
                }
                if metadata.len() > MAX_MANIFEST_BYTES {
                    return Err(ImportError::new(ImportErrorCode::MalformedManifest));
                }
                present.push(name);
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(io_error(error)),
        }
    }
    let name = match present.as_slice() {
        [] => return Err(ImportError::new(ImportErrorCode::MissingManifest)),
        [name] => *name,
        _ => return Err(ImportError::new(ImportErrorCode::AmbiguousManifest)),
    };
    let path = context
        .staging
        .to_str()
        .ok_or_else(|| ImportError::new(ImportErrorCode::InvalidContext))?;
    // These are the actual host readers. Neither creates a session nor writes.
    let (document, original) = crate::projects::read_document_as_stored(path)
        .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))?
        .ok_or_else(|| ImportError::new(ImportErrorCode::MissingManifest))?;
    if original.len() as u64 > MAX_MANIFEST_BYTES || unique_json(&original)? != document {
        return Err(ImportError::new(ImportErrorCode::MalformedManifest));
    }
    if let Some(version) = document.get("version")
        && version.as_u64().is_none_or(|n| n == 0)
    {
        return Err(ImportError::new(ImportErrorCode::MalformedManifest));
    }
    let identity = crate::project_identity::from_document(&document)
        .map_err(|_| ImportError::new(ImportErrorCode::InvalidIdentity))?;
    let project = native_project(&document)?;
    let info = crate::projects::open(path)
        .map_err(|_| ImportError::new(ImportErrorCode::UnsupportedDocument))?;
    let references = references(&document, &project)?;
    let again = fs::read(context.staging.join(name)).map_err(io_error)?;
    if again != original {
        return Err(ImportError::new(ImportErrorCode::SourceChanged));
    }
    Ok(Source {
        inspection: Inspection {
            schema: 1,
            manifest_name: name.into(),
            source_sha256: digest(&original),
            name: info.name,
            persistent_project_id: identity,
            references,
        },
        original,
        document,
    })
}

/// A read-only interpretation of the earlier transport document. Only the
/// original JSON is published by this compatibility protocol. Opening the
/// resulting project uses the same native migration as any earlier project.
struct LegacyRead {
    document: Document<Model>,
    media_ids: BTreeMap<String, MediaId>,
}

fn unsupported() -> ImportError {
    ImportError::new(ImportErrorCode::UnsupportedDocument)
}

fn native_project(document: &Value) -> Result<LegacyRead> {
    if document.get(crate::projects::NATIVE_FIELD).is_some()
        || document
            .get("version")
            .is_some_and(|v| !matches!(v.as_u64(), Some(1 | 2)))
    {
        return Err(unsupported());
    }
    let info = crate::projects::describe_manifest("", document).map_err(|_| unsupported())?;
    let settings = crate::session::settings_of(&info).map_err(|_| unsupported())?;
    if info.width > concat_core::frame::MAX_SIDE
        || info.height > concat_core::frame::MAX_SIDE
        || concat_core::time::FrameRate::checked(info.rate_num, info.rate_den).is_none()
    {
        return Err(unsupported());
    }
    if crate::projects::is_settings_only(document) {
        return Ok(LegacyRead {
            document: crate::session::fresh(&settings.frame).map_err(|_| unsupported())?,
            media_ids: BTreeMap::new(),
        });
    }
    crate::projects::validate_legacy_edit_structure(document).map_err(|_| unsupported())?;
    let mut earlier = document.clone();
    if earlier.get("version").is_none() {
        earlier["version"] = 1.into();
    }
    let imported = concat_import::import(&earlier.to_string()).map_err(|_| unsupported())?;
    if imported.document.view.showing.is_none() {
        return Err(unsupported());
    }
    Ok(LegacyRead {
        document: imported.document,
        media_ids: imported.media,
    })
}

fn references(document: &Value, read: &LegacyRead) -> Result<Vec<DependencyReference>> {
    let project = &read.document;
    let mut references = Vec::new();
    let mut media_ids = BTreeSet::new();
    let mut bound_media = BTreeSet::new();
    let mut bound_fonts = BTreeSet::new();
    for (field, kind) in [
        ("media", ReferenceKind::Media),
        ("fonts", ReferenceKind::Font),
    ] {
        let Some(value) = document.get(field) else {
            continue;
        };
        let array = value
            .as_array()
            .ok_or_else(|| ImportError::new(ImportErrorCode::MalformedManifest))?;
        for (index, entry) in array.iter().enumerate() {
            let pointer = format!("/{field}/{index}/path");
            if kind == ReferenceKind::Media {
                let id = entry
                    .get("id")
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty());
                if let Some(id) = id
                    && !media_ids.insert(id)
                {
                    return Err(ImportError::reference(
                        ImportErrorCode::AmbiguousBinding,
                        &pointer,
                    ));
                }
                // Unknown kinds are retained verbatim in the source transfer,
                // but never authorize opening their arbitrary path.
                let expected = match entry.get("kind") {
                    None | Some(Value::Null) => MediaKind::Video,
                    Some(Value::String(k)) if k == "video" => MediaKind::Video,
                    Some(Value::String(k)) if k == "audio" => MediaKind::Audio,
                    Some(Value::String(k)) if k == "image" => MediaKind::Image,
                    _ => continue,
                };
                let id = id
                    .and_then(|id| read.media_ids.get(id))
                    .ok_or_else(unsupported)?;
                let item = project.media.get(*id).ok_or_else(unsupported)?;
                let source = entry.get("path").and_then(Value::as_str).ok_or_else(|| {
                    ImportError::reference(ImportErrorCode::MissingBinding, &pointer)
                })?;
                if item.kind != expected || item.path != source || !bound_media.insert(*id) {
                    return Err(unsupported());
                }
                if source.is_empty()
                    && item.placeholder
                    && entry.get("placeholder").and_then(Value::as_bool) == Some(true)
                {
                    continue;
                }
            } else {
                // The native importer keeps a font once per path. Never guess
                // which of two raw rows a selected dependency belongs to.
                let Some(family) = entry
                    .get("family")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                else {
                    continue;
                };
                let Some(path) = entry
                    .get("path")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                else {
                    continue;
                };
                if !project
                    .fonts
                    .iter()
                    .any(|font| font.family == family && font.path == path)
                {
                    return Err(unsupported());
                }
                if !bound_fonts.insert(path) {
                    return Err(ImportError::reference(
                        ImportErrorCode::AmbiguousBinding,
                        &pointer,
                    ));
                }
            }
            let source = entry
                .get("path")
                .and_then(Value::as_str)
                .filter(|value| !value.is_empty())
                .ok_or_else(|| ImportError::reference(ImportErrorCode::MissingBinding, &pointer))?;
            references.push(DependencyReference {
                reference: pointer,
                kind,
                source_path: source.to_owned(),
            });
        }
    }
    if bound_fonts.len() != project.fonts.len() {
        return Err(unsupported());
    }
    let cover_media = if let Some(Cover::Picture { media }) = &project.cover {
        let item = project.media.get(*media).ok_or_else(unsupported)?;
        let source = document
            .pointer("/cover/path")
            .and_then(Value::as_str)
            .filter(|value| {
                !value.is_empty() && *value == item.path && item.kind == MediaKind::Image
            })
            .ok_or_else(|| {
                ImportError::reference(ImportErrorCode::MissingBinding, "/cover/path")
            })?;
        references.push(DependencyReference {
            reference: "/cover/path".into(),
            kind: ReferenceKind::PictureCover,
            source_path: source.into(),
        });
        Some(*media)
    } else {
        None
    };
    // The importer can synthesize a bin entry for a picture cover. Every
    // other known row must map to an explicitly selected raw media ID.
    for (id, item) in project.media.iter() {
        if !matches!(item.kind, MediaKind::Unknown(_))
            && !bound_media.contains(&id)
            && Some(id) != cover_media
        {
            return Err(unsupported());
        }
    }
    references.sort_by(|a, b| a.reference.cmp(&b.reference));
    Ok(references)
}

/// Inspect only the native-owned copy. No source-document asset path is opened.
pub fn inspect(input: &ImportContext) -> Result<Inspection> {
    read_source(&context(input)?).map(|source| source.inspection)
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct PublishedAsset {
    reference: String,
    kind: ReferenceKind,
    source_path: String,
    relative_path: String,
    bytes: u64,
    sha256: String,
}

struct PreparedAsset {
    published: PublishedAsset,
    staged_relative: String,
    staged_file: PathBuf,
}

struct Prepared {
    context: Context,
    source: Source,
    assets: Vec<PreparedAsset>,
    fingerprint: String,
    target: PathBuf,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Fingerprint<'a> {
    schema: u32,
    manifest_name: &'a str,
    source_sha256: &'a str,
    source_project_id: &'a Option<String>,
    assets: Vec<&'a PublishedAsset>,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Receipt {
    schema: u32,
    fingerprint: String,
    manifest_name: String,
    source_sha256: String,
    source_project_id: Option<String>,
    result_project_id: String,
    identity_initialized: bool,
    result_manifest_sha256: String,
    name: String,
    assets: Vec<PublishedAsset>,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Ownership {
    schema: u32,
    fingerprint: String,
    token_sha256: String,
    result_project_id: String,
}

fn ownership(prepared: &Prepared, identity: &str) -> Result<Ownership> {
    let token = prepared
        .context
        .owner_token
        .as_deref()
        .filter(|token| valid_digest(token))
        .ok_or_else(|| ImportError::new(ImportErrorCode::InvalidContext))?;
    // Also verifies the real native ID and any pre-existing source identity.
    result_document(prepared, identity)?;
    Ok(Ownership {
        schema: 1,
        fingerprint: prepared.fingerprint.clone(),
        token_sha256: digest(token.as_bytes()),
        result_project_id: identity.into(),
    })
}

fn source_extension(source: &str) -> String {
    source
        .rsplit(['/', '\\'])
        .next()
        .and_then(|name| name.rsplit_once('.').map(|(_, ext)| ext))
        .filter(|ext| {
            !ext.is_empty() && ext.len() <= 16 && ext.bytes().all(|b| b.is_ascii_alphanumeric())
        })
        .map(str::to_ascii_lowercase)
        .unwrap_or_else(|| "bin".into())
}

fn file_digest(path: &Path, stop: &AtomicBool) -> Result<(u64, String)> {
    regular_file(path)?;
    let mut file = File::open(path).map_err(io_error)?;
    if !file.metadata().map_err(io_error)?.is_file() {
        return Err(ImportError::new(ImportErrorCode::UnsafePath));
    }
    let mut bytes = 0_u64;
    let mut hash = Sha256::new();
    let mut buffer = vec![0_u8; 1024 * 1024];
    loop {
        cancelled(stop)?;
        let count = file.read(&mut buffer).map_err(io_error)?;
        if count == 0 {
            break;
        }
        bytes = bytes
            .checked_add(count as u64)
            .ok_or_else(|| ImportError::new(ImportErrorCode::ChecksumMismatch))?;
        hash.update(&buffer[..count]);
    }
    Ok((bytes, format!("{:x}", hash.finalize())))
}

fn prepare(input: &ImportContext, request: &ImportRequest, stop: &AtomicBool) -> Result<Prepared> {
    cancelled(stop)?;
    let context = context(input)?;
    let source = read_source(&context)?;
    if !valid_digest(&request.source_sha256)
        || source.inspection.source_sha256 != request.source_sha256
    {
        return Err(ImportError::new(ImportErrorCode::SourceChanged));
    }
    let mut bindings = BTreeMap::new();
    for binding in &request.bindings {
        if bindings
            .insert(binding.reference.as_str(), binding)
            .is_some()
        {
            return Err(ImportError::reference(
                ImportErrorCode::AmbiguousBinding,
                &binding.reference,
            ));
        }
    }
    let expected: BTreeSet<_> = source
        .inspection
        .references
        .iter()
        .map(|reference| reference.reference.as_str())
        .collect();
    for key in bindings.keys() {
        if !expected.contains(key) {
            return Err(ImportError::reference(
                ImportErrorCode::UnexpectedBinding,
                key,
            ));
        }
    }
    let mut assets = Vec::new();
    for reference in &source.inspection.references {
        cancelled(stop)?;
        let binding = bindings.get(reference.reference.as_str()).ok_or_else(|| {
            ImportError::reference(ImportErrorCode::MissingBinding, &reference.reference)
        })?;
        if binding.bytes == 0 || !valid_digest(&binding.sha256) {
            return Err(ImportError::reference(
                ImportErrorCode::ChecksumMismatch,
                &reference.reference,
            ));
        }
        let staged_file =
            relative_file(&context.staging, &binding.staged_path).map_err(|mut error| {
                if error.code == ImportErrorCode::IoBeforePublication
                    && error.details.as_deref() == Some("NotFound")
                {
                    error.code = ImportErrorCode::MissingBinding;
                }
                error.reference = Some(reference.reference.clone());
                error
            })?;
        let actual = file_digest(&staged_file, stop)?;
        if actual != (binding.bytes, binding.sha256.clone()) {
            return Err(ImportError::reference(
                ImportErrorCode::ChecksumMismatch,
                &reference.reference,
            ));
        }
        assets.push(PreparedAsset {
            published: PublishedAsset {
                reference: reference.reference.clone(),
                kind: reference.kind,
                source_path: reference.source_path.clone(),
                relative_path: format!(
                    "assets/{}.{}",
                    binding.sha256,
                    source_extension(&reference.source_path)
                ),
                bytes: binding.bytes,
                sha256: binding.sha256.clone(),
            },
            staged_relative: binding.staged_path.clone(),
            staged_file,
        });
    }
    let fingerprint = digest(
        &serde_json::to_vec(&Fingerprint {
            schema: 1,
            manifest_name: &source.inspection.manifest_name,
            source_sha256: &source.inspection.source_sha256,
            source_project_id: &source.inspection.persistent_project_id,
            assets: assets.iter().map(|asset| &asset.published).collect(),
        })
        .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))?,
    );
    let target = context.projects.join(format!("import-{fingerprint}"));
    Ok(Prepared {
        context,
        source,
        assets,
        fingerprint,
        target,
    })
}

fn result_document(prepared: &Prepared, identity: &str) -> Result<Value> {
    if !crate::project_identity::valid(identity)
        || prepared
            .source
            .inspection
            .persistent_project_id
            .as_deref()
            .is_some_and(|existing| existing != identity)
    {
        return Err(ImportError::new(ImportErrorCode::InvalidIdentity));
    }
    let mut document = prepared.source.document.clone();
    for asset in &prepared.assets {
        let value = document
            .pointer_mut(&asset.published.reference)
            .ok_or_else(|| {
                ImportError::reference(ImportErrorCode::MissingBinding, &asset.published.reference)
            })?;
        if value.as_str() != Some(asset.published.source_path.as_str()) {
            return Err(ImportError::reference(
                ImportErrorCode::SourceChanged,
                &asset.published.reference,
            ));
        }
        *value = prepared
            .target
            .join(&asset.published.relative_path)
            .to_string_lossy()
            .into_owned()
            .into();
    }
    document[crate::project_identity::FIELD] = identity.into();

    // Prove that paths and this one missing host-owned identity are the only changes.
    let mut restored = document.clone();
    for asset in &prepared.assets {
        *restored
            .pointer_mut(&asset.published.reference)
            .ok_or_else(|| ImportError::new(ImportErrorCode::MalformedManifest))? =
            asset.published.source_path.clone().into();
    }
    if prepared.source.inspection.persistent_project_id.is_none() {
        restored
            .as_object_mut()
            .ok_or_else(|| ImportError::new(ImportErrorCode::MalformedManifest))?
            .remove(crate::project_identity::FIELD);
    }
    if restored != prepared.source.document
        || native_project(&document).is_err()
        || crate::project_identity::from_document(&document)
            .ok()
            .flatten()
            .as_deref()
            != Some(identity)
    {
        return Err(ImportError::new(ImportErrorCode::MalformedManifest));
    }
    Ok(document)
}

fn make_receipt(prepared: &Prepared, identity: &str, manifest: &[u8]) -> Receipt {
    Receipt {
        schema: 1,
        fingerprint: prepared.fingerprint.clone(),
        manifest_name: prepared.source.inspection.manifest_name.clone(),
        source_sha256: prepared.source.inspection.source_sha256.clone(),
        source_project_id: prepared.source.inspection.persistent_project_id.clone(),
        result_project_id: identity.into(),
        identity_initialized: prepared.source.inspection.persistent_project_id.is_none(),
        result_manifest_sha256: digest(manifest),
        name: prepared.source.inspection.name.clone(),
        assets: prepared
            .assets
            .iter()
            .map(|asset| asset.published.clone())
            .collect(),
    }
}

fn outcome(prepared: &Prepared, identity: &str, disposition: ImportDisposition) -> ImportOutcome {
    ImportOutcome {
        disposition,
        path: prepared.target.to_string_lossy().into_owned(),
        fingerprint: prepared.fingerprint.clone(),
        name: prepared.source.inspection.name.clone(),
        persistent_project_id: identity.into(),
    }
}

fn read_bounded(path: &Path, maximum: u64) -> Result<Vec<u8>> {
    let metadata = regular_file(path)?;
    if metadata.len() > maximum {
        return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
    }
    let mut bytes = Vec::new();
    File::open(path)
        .map_err(io_error)?
        .take(maximum + 1)
        .read_to_end(&mut bytes)
        .map_err(io_error)?;
    if bytes.len() as u64 > maximum {
        return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
    }
    Ok(bytes)
}

fn existing(prepared: &Prepared, stop: &AtomicBool) -> Result<Option<ImportOutcome>> {
    match fs::symlink_metadata(&prepared.target) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(io_error(error)),
        Ok(metadata) if !metadata.is_dir() || redirected(&metadata) => {
            return Err(
                ImportError::new(ImportErrorCode::DestinationConflict).target(&prepared.target)
            );
        }
        Ok(_) => {}
    }
    let verify = || -> Result<ImportOutcome> {
        let receipt_bytes = read_bounded(&prepared.target.join(RECEIPT), MAX_MANIFEST_BYTES)?;
        unique_json(&receipt_bytes)?;
        let receipt: Receipt = serde_json::from_slice(&receipt_bytes)
            .map_err(|_| ImportError::new(ImportErrorCode::ReceiptMismatch))?;
        if !crate::project_identity::valid(&receipt.result_project_id) {
            return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
        }
        let document = result_document(prepared, &receipt.result_project_id)?;
        let manifest = serde_json::to_vec_pretty(&document)
            .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))?;
        if receipt != make_receipt(prepared, &receipt.result_project_id, &manifest) {
            return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
        }
        let alternate = MANIFESTS
            .into_iter()
            .find(|name| *name != prepared.source.inspection.manifest_name)
            .expect("two names");
        if fs::symlink_metadata(prepared.target.join(alternate)).is_ok() {
            return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
        }
        if read_bounded(&prepared.target.join(ORIGINAL), MAX_MANIFEST_BYTES)?
            != prepared.source.original
            || read_bounded(
                &prepared.target.join(&receipt.manifest_name),
                MAX_MANIFEST_BYTES,
            )? != manifest
        {
            return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
        }
        // Validate the actual stored target through the same native readers.
        let target = prepared
            .target
            .to_str()
            .ok_or_else(|| ImportError::new(ImportErrorCode::InvalidContext))?;
        let actual = crate::projects::read_document(target)
            .map_err(|_| ImportError::new(ImportErrorCode::ReceiptMismatch))?
            .ok_or_else(|| ImportError::new(ImportErrorCode::ReceiptMismatch))?;
        if actual != document
            || native_project(&actual).is_err()
            || crate::projects::open(target).is_err()
            || crate::project_identity::from_document(&actual)
                .ok()
                .flatten()
                .as_deref()
                != Some(receipt.result_project_id.as_str())
        {
            return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
        }
        let mut verified = BTreeSet::new();
        for asset in &prepared.assets {
            cancelled(stop)?;
            if verified.insert(&asset.published.relative_path) {
                let path = relative_file(&prepared.target, &asset.published.relative_path)?;
                if file_digest(&path, stop)?
                    != (asset.published.bytes, asset.published.sha256.clone())
                {
                    return Err(ImportError::reference(
                        ImportErrorCode::ReceiptMismatch,
                        &asset.published.reference,
                    ));
                }
            }
        }
        Ok(outcome(
            prepared,
            &receipt.result_project_id,
            ImportDisposition::AlreadyImported,
        ))
    };
    verify().map(Some).map_err(|mut error| {
        if error.code != ImportErrorCode::Cancelled {
            error.code = ImportErrorCode::ReceiptMismatch;
        }
        error.target(&prepared.target)
    })
}

fn identity_conflicts(prepared: &Prepared, identity: &str) -> Result<()> {
    let mut paths: BTreeSet<PathBuf> = prepared.context.registered.iter().cloned().collect();
    for entry in fs::read_dir(&prepared.context.projects).map_err(io_error)? {
        let entry = entry.map_err(io_error)?;
        let metadata = fs::symlink_metadata(entry.path()).map_err(io_error)?;
        if metadata.is_dir() && !redirected(&metadata) {
            paths.insert(entry.path());
        }
    }
    for path in paths {
        let canonical = match fs::canonicalize(&path) {
            Ok(path) => path,
            Err(error) if error.kind() == io::ErrorKind::NotFound => continue,
            Err(error) => return Err(io_error(error)),
        };
        if canonical == prepared.target {
            continue;
        }
        let found = crate::project_identity::read_persisted(&path)
            .map_err(|_| ImportError::new(ImportErrorCode::IdentityConflict))?;
        if found.as_deref() == Some(identity) {
            return Err(ImportError::new(ImportErrorCode::IdentityConflict).target(&path));
        }
    }
    Ok(())
}

/// Read-only reconciliation; an incomplete or changed existing target is an error.
pub fn read_back(input: &ImportContext, request: &ImportRequest) -> Result<Option<ImportOutcome>> {
    let stop = AtomicBool::new(false);
    let prepared = prepare(input, request, &stop)?;
    let result = existing(&prepared, &stop)?;
    if let Some(result) = &result {
        identity_conflicts(&prepared, &result.persistent_project_id)?;
    }
    Ok(result)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Phase {
    Validated,
    OwnerPartWritten,
    OwnerWritten,
    TargetCreated,
    AssetCopied(usize),
    BeforeManifest,
    ManifestPrepared,
    ManifestPublished,
}

struct OwnedTarget {
    root: PathBuf,
    owner: Vec<u8>,
    files: Vec<PathBuf>,
    directories: Vec<PathBuf>,
    publication_started: bool,
    complete: bool,
    owner_created: bool,
    owner_complete: bool,
}

impl OwnedTarget {
    fn create(
        root: &Path,
        owner: &[u8],
        hook: &mut impl FnMut(Phase, &Path) -> Result<()>,
    ) -> Result<Self> {
        fs::create_dir(root).map_err(|error| {
            if error.kind() == io::ErrorKind::AlreadyExists {
                ImportError::new(ImportErrorCode::DestinationConflict).target(root)
            } else {
                io_error(error)
            }
        })?;
        let mut target = Self {
            root: root.into(),
            owner: owner.to_vec(),
            files: Vec::new(),
            directories: Vec::new(),
            publication_started: false,
            complete: false,
            owner_created: false,
            owner_complete: false,
        };
        let path = root.join(OWNER);
        let written = (|| -> Result<()> {
            let mut file = OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&path)
                .map_err(io_error)?;
            target.owner_created = true;
            target.files.push(path.clone());
            let middle = owner.len() / 2;
            file.write_all(&owner[..middle]).map_err(io_error)?;
            hook(Phase::OwnerPartWritten, root)?;
            file.write_all(&owner[middle..]).map_err(io_error)?;
            hook(Phase::OwnerWritten, root)?;
            file.sync_all().map_err(io_error)?;
            target.owner_complete = true;
            Ok(())
        })();
        written?;
        Ok(target)
    }

    fn write(&mut self, name: &str, bytes: &[u8]) -> Result<()> {
        let path = self.root.join(name);
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .map_err(io_error)?;
        self.files.push(path);
        file.write_all(bytes)
            .and_then(|()| file.sync_all())
            .map_err(io_error)
    }

    fn assets_directory(&mut self) -> Result<()> {
        let path = self.root.join("assets");
        fs::create_dir(&path).map_err(io_error)?;
        self.directories.push(path);
        Ok(())
    }

    fn copy(&mut self, asset: &PreparedAsset, stop: &AtomicBool) -> Result<()> {
        regular_file(&asset.staged_file)?;
        let mut source = File::open(&asset.staged_file).map_err(io_error)?;
        let path = self.root.join(&asset.published.relative_path);
        let mut output = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .map_err(io_error)?;
        self.files.push(path.clone());
        let mut bytes = 0_u64;
        let mut hash = Sha256::new();
        let mut buffer = vec![0_u8; 1024 * 1024];
        loop {
            cancelled(stop)?;
            let count = source.read(&mut buffer).map_err(io_error)?;
            if count == 0 {
                break;
            }
            output.write_all(&buffer[..count]).map_err(io_error)?;
            hash.update(&buffer[..count]);
            bytes = bytes
                .checked_add(count as u64)
                .ok_or_else(|| ImportError::new(ImportErrorCode::ChecksumMismatch))?;
        }
        output.sync_all().map_err(io_error)?;
        drop(output);
        if (bytes, format!("{:x}", hash.finalize()))
            != (asset.published.bytes, asset.published.sha256.clone())
            || file_digest(&path, stop)? != (asset.published.bytes, asset.published.sha256.clone())
        {
            return Err(ImportError::reference(
                ImportErrorCode::ChecksumMismatch,
                &asset.published.reference,
            ));
        }
        Ok(())
    }

    fn cleanup(&mut self) {
        if self.publication_started || self.complete {
            return;
        }
        if !self.owner_complete {
            // Only this in-memory create_new result grants this narrow cleanup.
            // It is never used to infer ownership after a process restart.
            if self.owner_created
                && regular_file(&self.root.join(OWNER)).is_ok()
                && fs::read(self.root.join(OWNER)).is_ok_and(|bytes| self.owner.starts_with(&bytes))
            {
                let _ = fs::remove_file(self.root.join(OWNER));
            }
            let _ = fs::remove_dir(&self.root); // Empty only; preserve any foreign file.
            return;
        }
        if regular_file(&self.root.join(OWNER)).is_err()
            || fs::read(self.root.join(OWNER)).ok().as_deref() != Some(self.owner.as_slice())
        {
            return;
        }
        // Remove only paths actually created by this invocation. Unknown files
        // keep the directory alive. No recursive removal and no link traversal.
        for path in self.files.iter().rev() {
            if regular_file(path).is_ok() {
                let _ = fs::remove_file(path);
            }
        }
        for path in self.directories.iter().rev() {
            if fs::symlink_metadata(path).is_ok_and(|m| m.is_dir() && !redirected(&m)) {
                let _ = fs::remove_dir(path);
            }
        }
        let _ = fs::remove_dir(&self.root);
    }
}

impl Drop for OwnedTarget {
    fn drop(&mut self) {
        self.cleanup();
    }
}

fn sync_directory(path: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(path)
        .and_then(|file| file.sync_all())
        .map_err(io_error)?;
    #[cfg(not(unix))]
    let _ = path;
    Ok(())
}

fn root_lock(prepared: &Prepared) -> Result<crate::lock::ProjectLock> {
    let lock_path = prepared.context.projects.join(crate::lock::FILE);
    match fs::symlink_metadata(&lock_path) {
        Ok(metadata) if !metadata.is_file() || redirected(&metadata) => {
            return Err(ImportError::new(ImportErrorCode::UnsafePath));
        }
        Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(io_error(error)),
        _ => {}
    }
    crate::lock::ProjectLock::acquire(&prepared.context.projects, "legacy-import").map_err(
        |error| match error {
            crate::lock::LockError::Held(_) => ImportError::new(ImportErrorCode::Busy),
            crate::lock::LockError::Io(_) => ImportError::new(ImportErrorCode::IoBeforePublication),
        },
    )
}

/// Publish the exact staged snapshot. Cancellation after publication cannot undo it.
pub fn publish(
    input: &ImportContext,
    request: &ImportRequest,
    stop: &AtomicBool,
) -> Result<ImportOutcome> {
    publish_with_hook(input, request, stop, |_, _| Ok(()))
}

/// The observer is crate-private and exists to exercise real transaction boundaries.
pub(crate) fn publish_with_hook(
    input: &ImportContext,
    request: &ImportRequest,
    stop: &AtomicBool,
    mut hook: impl FnMut(Phase, &Path) -> Result<()>,
) -> Result<ImportOutcome> {
    let prepared = prepare(input, request, stop)?;
    let _lock = root_lock(&prepared)?;
    if let Some(result) = existing(&prepared, stop)? {
        identity_conflicts(&prepared, &result.persistent_project_id)?;
        return Ok(result);
    }
    let identity = match &prepared.source.inspection.persistent_project_id {
        Some(identity) => identity.clone(),
        None => crate::project_identity::new()
            .map_err(|_| ImportError::new(ImportErrorCode::InvalidIdentity))?,
    };
    identity_conflicts(&prepared, &identity)?;
    let document = result_document(&prepared, &identity)?;
    let manifest = serde_json::to_vec_pretty(&document)
        .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))?;
    if manifest.len() as u64 > MAX_MANIFEST_BYTES {
        return Err(ImportError::new(ImportErrorCode::MalformedManifest));
    }
    let receipt = make_receipt(&prepared, &identity, &manifest);
    let receipt_bytes = serde_json::to_vec_pretty(&receipt)
        .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))?;
    if receipt_bytes.len() as u64 > MAX_MANIFEST_BYTES {
        return Err(ImportError::new(ImportErrorCode::MalformedManifest));
    }
    hook(Phase::Validated, &prepared.target)?;
    cancelled(stop)?;
    let owner = serde_json::to_vec_pretty(&ownership(&prepared, &identity)?)
        .map_err(|_| ImportError::new(ImportErrorCode::MalformedManifest))?;
    let mut target = OwnedTarget::create(&prepared.target, &owner, &mut hook)?;
    let work = (|| -> Result<()> {
        hook(Phase::TargetCreated, &prepared.target)?;
        cancelled(stop)?;
        target.assets_directory()?;
        let mut copied = BTreeSet::new();
        for (index, asset) in prepared.assets.iter().enumerate() {
            if copied.insert(asset.published.relative_path.clone()) {
                target.copy(asset, stop)?;
            }
            hook(Phase::AssetCopied(index), &prepared.target)?;
        }
        target.write(ORIGINAL, &prepared.source.original)?;
        // Recheck every input before any complete project becomes visible.
        let current = read_source(&prepared.context)?;
        if current.original != prepared.source.original {
            return Err(ImportError::new(ImportErrorCode::SourceChanged));
        }
        for asset in &prepared.assets {
            let path = relative_file(&prepared.context.staging, &asset.staged_relative)?;
            if file_digest(&path, stop)? != (asset.published.bytes, asset.published.sha256.clone())
            {
                return Err(ImportError::reference(
                    ImportErrorCode::SourceChanged,
                    &asset.published.reference,
                ));
            }
        }
        target.write(RECEIPT, &receipt_bytes)?;
        sync_directory(&prepared.target.join("assets"))?;
        sync_directory(&prepared.target)?;
        hook(Phase::BeforeManifest, &prepared.target)?;
        cancelled(stop)?;
        let mut temporary = tempfile::Builder::new()
            .prefix(TEMP_MANIFEST)
            .rand_bytes(0)
            .tempfile_in(&prepared.target)
            .map_err(io_error)?;
        temporary
            .write_all(&manifest)
            .and_then(|()| temporary.as_file().sync_all())
            .map_err(io_error)?;
        hook(Phase::ManifestPrepared, &prepared.target)?;
        cancelled(stop)?;
        // Once the no-clobber publication starts, never remove the result:
        // even a later sync error can follow a successful durable commit.
        target.publication_started = true;
        let published = temporary
            .persist_noclobber(
                prepared
                    .target
                    .join(&prepared.source.inspection.manifest_name),
            )
            .map_err(|error| io_error(error.error))?;
        published.sync_all().map_err(io_error)?;
        sync_directory(&prepared.target)?;
        sync_directory(&prepared.context.projects)?;
        hook(Phase::ManifestPublished, &prepared.target)?;
        // Ignore a late cancel; it cannot revoke an already published project.
        let checking = AtomicBool::new(false);
        if existing(&prepared, &checking)?.is_none() {
            return Err(ImportError::new(ImportErrorCode::ReceiptMismatch));
        }
        Ok(())
    })();
    if let Err(mut error) = work {
        if target.publication_started {
            error.code = ImportErrorCode::PublicationUncertain;
            error.published_path = Some(prepared.target.to_string_lossy().into_owned());
        }
        return Err(error);
    }
    target.complete = true;
    Ok(outcome(&prepared, &identity, ImportDisposition::Published))
}

fn recovery_conflict(prepared: &Prepared) -> ImportError {
    ImportError::new(ImportErrorCode::DestinationConflict).target(&prepared.target)
}

fn prefix_bytes(path: &Path, expected: &[u8], prepared: &Prepared) -> Result<()> {
    let bytes =
        read_bounded(path, expected.len() as u64).map_err(|_| recovery_conflict(prepared))?;
    if !expected.starts_with(&bytes) {
        return Err(recovery_conflict(prepared));
    }
    Ok(())
}

fn prefix_file(path: &Path, expected: &Path, prepared: &Prepared, stop: &AtomicBool) -> Result<()> {
    let actual_length = regular_file(path)?.len();
    if actual_length > regular_file(expected)?.len() {
        return Err(recovery_conflict(prepared));
    }
    let mut actual = File::open(path).map_err(io_error)?;
    let mut source = File::open(expected).map_err(io_error)?;
    let mut actual_buffer = vec![0_u8; 1024 * 1024];
    let mut source_buffer = vec![0_u8; 1024 * 1024];
    let mut remaining = actual_length;
    while remaining != 0 {
        cancelled(stop)?;
        let count = remaining.min(actual_buffer.len() as u64) as usize;
        actual
            .read_exact(&mut actual_buffer[..count])
            .map_err(io_error)?;
        source
            .read_exact(&mut source_buffer[..count])
            .map_err(io_error)?;
        if actual_buffer[..count] != source_buffer[..count] {
            return Err(recovery_conflict(prepared));
        }
        remaining -= count as u64;
    }
    Ok(())
}

/// Explicit recovery only. Read-back remains read-only and never reclaims data.
///
/// A private native token plus a complete bound ownership record is required.
/// Every remaining file must be a known full artifact or an exact prefix of one.
/// A final manifest, an unknown file or an unproven owner is never deleted.
pub fn recover_unpublished(
    input: &ImportContext,
    request: &ImportRequest,
    stop: &AtomicBool,
) -> Result<RecoveryOutcome> {
    let prepared = prepare(input, request, stop)?;
    let _token = prepared
        .context
        .owner_token
        .as_deref()
        .filter(|token| valid_digest(token))
        .ok_or_else(|| ImportError::new(ImportErrorCode::InvalidContext))?;
    let _lock = root_lock(&prepared)?;
    match fs::symlink_metadata(&prepared.target) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            return Ok(RecoveryOutcome {
                disposition: RecoveryDisposition::Absent,
                published: None,
            });
        }
        Err(error) => return Err(io_error(error)),
        Ok(metadata) if !metadata.is_dir() || redirected(&metadata) => {
            return Err(recovery_conflict(&prepared));
        }
        Ok(_) => {}
    }
    // Presence alone stops reclamation, including a corrupt final manifest.
    if MANIFESTS
        .iter()
        .any(|name| fs::symlink_metadata(prepared.target.join(name)).is_ok())
    {
        let published = existing(&prepared, stop)?.ok_or_else(|| recovery_conflict(&prepared))?;
        identity_conflicts(&prepared, &published.persistent_project_id)?;
        return Ok(RecoveryOutcome {
            disposition: RecoveryDisposition::Published,
            published: Some(published),
        });
    }
    let owner_bytes = read_bounded(&prepared.target.join(OWNER), 16 * 1024)
        .map_err(|_| recovery_conflict(&prepared))?;
    unique_json(&owner_bytes).map_err(|_| recovery_conflict(&prepared))?;
    let owner: Ownership =
        serde_json::from_slice(&owner_bytes).map_err(|_| recovery_conflict(&prepared))?;
    let expected_owner = ownership(&prepared, &owner.result_project_id)?;
    if owner != expected_owner
        || owner_bytes
            != serde_json::to_vec_pretty(&expected_owner)
                .map_err(|_| recovery_conflict(&prepared))?
    {
        return Err(recovery_conflict(&prepared));
    }
    let document = result_document(&prepared, &owner.result_project_id)?;
    let manifest =
        serde_json::to_vec_pretty(&document).map_err(|_| recovery_conflict(&prepared))?;
    let receipt = serde_json::to_vec_pretty(&make_receipt(
        &prepared,
        &owner.result_project_id,
        &manifest,
    ))
    .map_err(|_| recovery_conflict(&prepared))?;
    let artifacts: BTreeMap<&str, &[u8]> = BTreeMap::from([
        (ORIGINAL, prepared.source.original.as_slice()),
        (RECEIPT, receipt.as_slice()),
        (TEMP_MANIFEST, manifest.as_slice()),
    ]);
    let assets: BTreeMap<&str, &PreparedAsset> = prepared
        .assets
        .iter()
        .map(|asset| (asset.published.relative_path.as_str(), asset))
        .collect();
    let mut owned_files = Vec::new();
    let mut assets_directory = None;
    // Finish all ownership/content checks before deleting a single path.
    for entry in fs::read_dir(&prepared.target).map_err(io_error)? {
        cancelled(stop)?;
        let entry = entry.map_err(io_error)?;
        let name = entry
            .file_name()
            .into_string()
            .map_err(|_| recovery_conflict(&prepared))?;
        let metadata = fs::symlink_metadata(entry.path()).map_err(io_error)?;
        if redirected(&metadata) {
            return Err(recovery_conflict(&prepared));
        }
        match name.as_str() {
            OWNER if metadata.is_file() => {}
            "assets" if metadata.is_dir() => {
                for asset_entry in fs::read_dir(entry.path()).map_err(io_error)? {
                    cancelled(stop)?;
                    let asset_entry = asset_entry.map_err(io_error)?;
                    let leaf = asset_entry
                        .file_name()
                        .into_string()
                        .map_err(|_| recovery_conflict(&prepared))?;
                    let relative = format!("assets/{leaf}");
                    let expected = assets
                        .get(relative.as_str())
                        .ok_or_else(|| recovery_conflict(&prepared))?;
                    let path = relative_file(&prepared.target, &relative)?;
                    prefix_file(&path, &expected.staged_file, &prepared, stop)?;
                    owned_files.push(path);
                }
                assets_directory = Some(entry.path());
            }
            name if metadata.is_file() && artifacts.contains_key(name) => {
                prefix_bytes(&entry.path(), artifacts[name], &prepared)?;
                owned_files.push(entry.path());
            }
            _ => return Err(recovery_conflict(&prepared)),
        }
    }
    // Recheck immutable ownership and final-manifest absence under the same lock.
    if fs::read(prepared.target.join(OWNER)).map_err(io_error)? != owner_bytes
        || MANIFESTS
            .iter()
            .any(|name| fs::symlink_metadata(prepared.target.join(name)).is_ok())
    {
        return Err(recovery_conflict(&prepared));
    }
    cancelled(stop)?;
    // Cleanup is one bounded operation: proof stays until all known artifacts go.
    for path in owned_files {
        fs::remove_file(path).map_err(io_error)?;
    }
    if let Some(path) = assets_directory {
        fs::remove_dir(path).map_err(io_error)?;
    }
    fs::remove_file(prepared.target.join(OWNER)).map_err(io_error)?;
    fs::remove_dir(&prepared.target).map_err(io_error)?;
    sync_directory(&prepared.context.projects)?;
    Ok(RecoveryOutcome {
        disposition: RecoveryDisposition::Cleaned,
        published: None,
    })
}
