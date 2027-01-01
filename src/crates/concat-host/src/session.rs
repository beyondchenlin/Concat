// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The engine-owned editing session.
//!
//! Open a project folder and the engine holds the edit: a
//! [`Document`] of the [`Model`], and the [`History`] of how it got there.
//! Every edit is a [`Command`], made as one transaction
//! ([`concat_doc::commands::run`]) and recorded as one step of undo. The
//! window never keeps a model of its own: it draws the snapshot
//! [`Session::document`] hands it, which costs one pointer to copy.
//!
//! # The project folder
//!
//! A project is a folder holding two files:
//!
//! - **`concat.json`**, the manifest: the project's name and the frame its
//!   first timeline starts with. It is what the recents list and the
//!   launch screen read, and it is written when the project is made and
//!   again whenever the name changes.
//! - **`project.concat`**, the document, in concat-doc's file format
//!   ([`concat_doc::file`]), saved through [`concat_doc::save`]: written
//!   whole beside the old one, flushed, read back, the old save kept as
//!   `.prev`, then swapped in. A folder with a manifest and no document is
//!   a project made moments ago, and opens as one empty timeline in the
//!   manifest's frame.
//!
//! A folder whose manifest holds the edit itself, and no document, is a
//! project of an earlier Concat, and opening it makes its document
//! ([`concat_import`]). The import runs in memory first; one that fails
//! fails the open and writes nothing. Then three writes, in this order:
//! the manifest kept exactly as it was beside it
//! ([`projects::earlier_copy_path`], never replaced), the document saved
//! like every save, and the manifest rewritten to the settings alone, its
//! name and frame kept. A crash before the document is saved leaves the
//! folder for the next open to import again; a crash after it leaves a
//! document, which the next open reads like any other. What the import
//! carried over approximately or could not is in [`Session::imported`].
//!
//! # Gestures
//!
//! A knob dragged through a hundred values is one undo step. Each command
//! of the drag is applied with [`Session::apply_within`] naming the
//! gesture; the history joins each to the step before while the name and
//! its generation are the same, and [`Session::end_gesture`] starts a new
//! generation, so the next drag of the same knob is a step of its own.
//!
//! Each move of a drag takes the place of the one before it. Edits that
//! build on one another and are still one undo step, as the clips of one
//! paste are, go through [`Session::apply_part`] instead. [`Fold`] is the
//! choice between the two.

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use concat_doc::commands::{self, Applied, Command};
use concat_doc::file::Note;
use std::num::NonZeroU32;

use concat_doc::model::{
    Color, ColorSpace, Frame, ItemId, LaneId, Media, MediaId, MediaKind, Model, ModelChanges,
    SequenceId,
};
use concat_doc::{Budget, ChangeSet, Document, Entry, History, Origin, Tick};

use crate::project_identity;
use crate::projects;

static NEXT_SESSION_ID: AtomicU64 = AtomicU64::new(1);
fn next_session_id() -> Result<u64, String> {
    NEXT_SESSION_ID
        .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id| id.checked_add(1))
        .map_err(|_| "Native session identity exhausted".to_owned())
}

/// The name of the document's file in a project folder.
pub const DOCUMENT: &str = "project.concat";

/// How long one gesture may go on and still be one step: a drag held for
/// longer than this is two steps. Long enough for any drag a person makes.
const GESTURE_SPAN: Duration = Duration::from_secs(600);

/// Who writes the edits of this process: the window and the API alike.
const ORIGIN: Origin = Origin(0);

/// What the person selected, as the history keeps it beside each step and
/// gives back on undo and redo.
pub type Selection = Vec<ItemId>;

/// What joins a command to the step before it: the gesture's name and its
/// generation.
type GestureKey = (String, u64);

/// How a command stands to the undo step before it. The name in a fold is
/// its gesture's, which [`Session::end_gesture`] ends.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Fold<'a> {
    /// A step of its own.
    Own,
    /// One move of a drag: it takes the place of the move before it, made
    /// on the document as the gesture found it.
    Move(&'a str),
    /// One of several edits that are a step together: it is made on what
    /// the one before it left.
    Part(&'a str),
}

/// The settings a project's manifest holds: what is not the document.
#[derive(Clone, PartialEq, Debug)]
pub struct ProjectSettings {
    /// The project's name, as the title bar and the recents list show it.
    pub name: String,
    /// The frame a project with no document yet starts its first timeline
    /// in. A document that opens brings each timeline's own frame, and
    /// those are what draws.
    pub frame: Frame,
}

/// What every edit, undo and redo returns: what the edit made, what
/// changed, and whether there is now something to undo or redo, so the
/// window's affordances are never guessing.
#[derive(Clone, Debug)]
pub struct Change {
    /// What the command made and what it would select. On undo and redo,
    /// `selection` is the selection that comes back with the step and
    /// `created` is none.
    pub applied: Applied,
    /// What changed between the document before and the one now current:
    /// what to draw and compile again. `None` when nothing changed.
    pub changes: Option<ModelChanges>,
    /// Whether there is something to undo.
    pub can_undo: bool,
    /// Whether there is something to redo.
    pub can_redo: bool,
}

/// A save captured on the thread that owns the session, to be written on
/// any thread with [`write_save`]: the folder, the name for the manifest,
/// the document as it stood, and its place in this process's write order.
#[derive(Clone)]
pub struct PendingSave {
    /// The project folder.
    folder: PathBuf,
    /// The project's name, for the manifest.
    name: String,
    /// The frame the manifest records, the showing timeline's.
    frame: Frame,
    /// The document to write.
    document: Document<Model>,
    /// Where this save stands in this process's write order: an older
    /// snapshot that reaches the disk after a newer one is skipped.
    ticket: projects::Ticket,
    authority: projects::SaveAuthority,
    project_id: String,
    session: u64,
    revision: u64,
    draft_retained: Option<bool>,
}

impl PendingSave {
    /// Original destination captured by the owning native session.
    pub fn folder(&self) -> &Path {
        &self.folder
    }
    /// Immutable native edit captured with the save ticket.
    pub fn document(&self) -> &Document<Model> {
        &self.document
    }
    /// Verify the current storage of this same native open, without writing.
    /// A legacy project can return None before its first identity binding.
    pub fn verify_current_storage(&self) -> Result<Option<String>, String> {
        projects::verify_save_target(&self.folder, &self.authority, &self.project_id)
    }
    /// Native session of the captured snapshot.
    pub fn session_id(&self) -> u64 {
        self.session
    }
    /// Captured revision, including name and draft retention changes.
    pub fn revision(&self) -> u64 {
        self.revision
    }
    /// Stable native project identity.
    pub fn project_identity(&self) -> &str {
        &self.project_id
    }
}

/// A receipt only for a complete paired save actually verified on disk.
pub struct WrittenProjectSave {
    path: String,
    project_id: String,
    session: u64,
    revision: u64,
    document: Document<Model>,
    evidence: projects::NativePairEvidence,
    authority: projects::SaveAuthority,
}
impl WrittenProjectSave {
    /// Original save destination.
    pub fn path(&self) -> &str {
        &self.path
    }
    /// Persistent project identity.
    pub fn project_id(&self) -> &str {
        &self.project_id
    }
    /// Owning native session.
    pub fn session(&self) -> u64 {
        self.session
    }
    /// Captured revision, not a later UI revision.
    pub fn revision(&self) -> u64 {
        self.revision
    }
    /// The actual native snapshot, not a projected legacy timeline.
    pub fn document(&self) -> &Document<Model> {
        &self.document
    }

    /// A late receipt can credit only the exact native pair it wrote,
    /// including the settings manifest and the persistent identity.
    pub fn verify_current_pair(
        &self,
    ) -> Result<(projects::NativePairEvidence, serde_json::Value), String> {
        let (actual, document) =
            projects::read_native_pair_evidence_for(Path::new(&self.path), Some(&self.authority))?
                .ok_or("Native save has no complete document pair.")?;
        if actual != self.evidence {
            return Err("Native save evidence has been superseded or altered.".into());
        }
        Ok((actual, document))
    }
}

/// Stage the whole user-picked import in one private native document.
/// This is not a guarded assistant operation; it cannot admit new agent
/// permissions. Current lane locks are checked before any source insertion.
fn stage_import(
    document: &Document<Model>,
    items: Vec<Media>,
    place_initial: bool,
    locked: &HashSet<String>,
) -> Result<(commands::Outcome, Vec<Command>), String> {
    let place = place_initial && document.media.is_empty() && document.items.is_empty();
    for media in &items {
        if media.path.trim().is_empty()
            || media.placeholder
            || !matches!(
                media.kind,
                MediaKind::Video | MediaKind::Audio | MediaKind::Image
            )
        {
            return Err("Invalid probed media in the native picker selection.".into());
        }
    }
    let has_visual = items.iter().any(|m| m.kind != MediaKind::Audio);
    let has_audio = items.iter().any(|m| m.kind == MediaKind::Audio);
    let showing = document.view.showing.ok_or("No timeline is showing.")?;
    let existing: Vec<_> = document
        .lanes
        .index()
        .of(showing)
        .map(|(id, _)| id)
        .collect();
    if place {
        for (index, wanted) in [(0, has_visual), (1, has_audio)] {
            if wanted
                && existing
                    .get(index)
                    .is_some_and(|id| locked.contains(&id.to_string()))
            {
                return Err("Initial import touches a locked track.".into());
            }
        }
    }
    let mut draft = document.begin("Import media", ORIGIN);
    let mut combined = Applied::default();
    let mut ops = Vec::new();
    let mut visual = Vec::<MediaId>::new();
    let mut audio = Vec::<MediaId>::new();
    fn apply_one(
        draft: &mut concat_doc::Draft<Model>,
        ops: &mut Vec<Command>,
        combined: &mut Applied,
        command: Command,
    ) -> Result<Applied, String> {
        let out = commands::apply(draft, &command).map_err(|e| e.to_string())?;
        combined.minted.extend(out.minted.iter().copied());
        ops.push(command);
        Ok(out)
    }
    for media in items {
        let kind = media.kind.clone();
        let count = draft.media.len();
        let out = apply_one(
            &mut draft,
            &mut ops,
            &mut combined,
            Command::AddMedia { media },
        )?;
        if draft.media.len() == count {
            continue;
        }
        let id: MediaId = out
            .created
            .and_then(|id| id.typed())
            .ok_or("Native import did not return a media identity.")?;
        combined.created = out.created;
        if kind == MediaKind::Audio {
            audio.push(id);
        } else {
            visual.push(id);
        }
    }
    if place && (!visual.is_empty() || !audio.is_empty()) {
        let needed = if audio.is_empty() { 1 } else { 2 };
        while draft.lanes.index().of(showing).count() < needed {
            apply_one(
                &mut draft,
                &mut ops,
                &mut combined,
                Command::AddTrack { bottom: false },
            )?;
        }
        let lanes: Vec<_> = draft.lanes.index().of(showing).map(|(id, _)| id).collect();
        let mut selected = Vec::new();
        for (ids, index) in [(visual, 0), (audio, 1)] {
            if ids.is_empty() {
                continue;
            }
            let lane = lanes[index];
            let count = ids.len();
            let out = apply_one(
                &mut draft,
                &mut ops,
                &mut combined,
                Command::AddClipsInSequence {
                    media: ids,
                    start: Tick::ZERO,
                    lane: Some(lane),
                    ripple: false,
                },
            )?;
            let placed = out
                .selection
                .ok_or("Initial native insertion has no selection.")?;
            if placed.len() != count
                || placed
                    .iter()
                    .any(|id| draft.items.get(*id).is_none_or(|item| item.lane != lane))
            {
                return Err(
                    "Initial native placement deviated from its picture/sound lane.".into(),
                );
            }
            selected.extend(placed);
        }
        combined.selection = Some(selected);
    }
    if draft.changes().is_empty() {
        return Ok((
            commands::Outcome {
                commit: None,
                applied: Applied::default(),
            },
            ops,
        ));
    }
    let commit = draft.commit().map_err(|e| e.to_string())?;
    Ok((
        commands::Outcome {
            commit: Some(commit),
            applied: combined,
        },
        ops,
    ))
}

/// A prepared native picker selection. The initial edit is already in its
/// one authoritative history before any project folder is published.
pub struct PreparedInitialProject {
    name: String,
    history: History<Model, Command, Selection, GestureKey>,
    session_id: u64,
    selection: Selection,
}
impl PreparedInitialProject {
    /// Empty, invalid or refused selections never publish a directory.
    pub fn prepare(
        name: &str,
        frame: Frame,
        match_media: bool,
        items: Vec<Media>,
    ) -> Result<Self, String> {
        if name.trim().is_empty() || items.is_empty() {
            return Err("No valid initial media.".into());
        }
        let doc = projects::drafts::initial_document(frame, match_media)?;
        let (out, ops) = stage_import(&doc, items, true, &HashSet::new())?;
        let commit = out.commit.ok_or("No initial media could be placed.")?;
        if commit.document().items.is_empty() {
            return Err("No initial media could be placed.".into());
        }
        let selection = out.applied.selection.unwrap_or_default();
        let mut history = History::new(doc, Budget::default());
        history
            .record(commit, Entry::new(ops, Vec::new(), selection.clone()))
            .map_err(|e| e.to_string())?;
        Ok(Self {
            name: name.into(),
            history,
            session_id: next_session_id()?,
            selection,
        })
    }

    /// Publish the exact captured native edit, never a second reconstruction.
    pub fn publish(&self, location: &str) -> Result<projects::ProjectInfo, String> {
        projects::drafts::publish_document(location, &self.name, self.history.current(), true)
    }

    /// Caller owns the project lock. Re-read both bytes and adopt the
    /// original in-memory history only if the published pair still matches.
    pub fn open(self, info: &projects::ProjectInfo) -> Result<Session, String> {
        let (expected_manifest, expected_native) =
            projects::drafts::encoded_pair(&self.name, self.history.current(), true)?;
        let (manifest, source) = projects::read_for_session(&info.path)?;
        let manifest = manifest.ok_or("Published initial project is missing.")?;
        if source.stored_bytes() != Some(expected_manifest.as_slice())
            || source.native_bytes() != Some(expected_native.as_slice())
        {
            return Err("Initial project changed before opening.".into());
        }
        let id = project_identity::from_native(self.history.current().tables())?
            .ok_or("Missing initial identity.")?;
        if project_identity::from_document(&manifest)?.as_deref() != Some(id.as_str()) {
            return Err("Initial project identity changed before opening.".into());
        }
        projects::keep_native_opened_copy(Path::new(&info.path), &expected_native)?;
        let settings = settings_of(&projects::describe_manifest(&info.path, &manifest)?)?;
        let authority = projects::SaveAuthority::opened(id.clone(), source, true);
        Ok(Session {
            session_id: self.session_id,
            revision: 1,
            project_identity: id,
            save_authority: authority,
            draft_present: true,
            draft_retained: true,
            path: info.path.clone(),
            settings,
            history: self.history,
            notes: Vec::new(),
            imported: None,
            upgraded: Vec::new(),
            selection: self.selection,
            gesture: 0,
        })
    }
}

/// Immutable read capability, without history mutation or save authority.
/// It can outlive the open owner, but can never save or edit that owner's project.
#[derive(Clone)]
pub struct SessionSnapshot {
    path: String,
    name: String,
    frame: Frame,
    document: Document<Model>,
    session_id: u64,
    revision: u64,
    project_identity: String,
    can_undo: bool,
    can_redo: bool,
}

impl SessionSnapshot {
    /// Project location at capture time.
    pub fn path(&self) -> &str {
        &self.path
    }
    /// Project display name.
    pub fn name(&self) -> &str {
        &self.name
    }
    /// Frame settings captured with the document.
    pub fn frame(&self) -> Frame {
        self.frame.clone()
    }
    /// Clone the captured document without reading the live session.
    pub fn document(&self) -> Document<Model> {
        self.document.clone()
    }
    /// Timeline shown at capture time.
    pub fn showing(&self) -> Option<SequenceId> {
        self.document.view.showing
    }
    /// Identifier of the session that produced this snapshot.
    pub fn session_id(&self) -> u64 {
        self.session_id
    }
    /// Captured session revision.
    pub fn revision(&self) -> u64 {
        self.revision
    }
    /// Project identity associated with the snapshot.
    pub fn project_identity(&self) -> &str {
        &self.project_identity
    }
    /// Whether undo was available at capture time.
    pub fn can_undo(&self) -> bool {
        self.can_undo
    }
    /// Whether redo was available at capture time.
    pub fn can_redo(&self) -> bool {
        self.can_redo
    }
}

/// One open project: its folder, its settings, its document and its undo
/// history.
pub struct Session {
    session_id: u64,
    revision: u64,
    project_identity: String,
    save_authority: projects::SaveAuthority,
    draft_present: bool,
    draft_retained: bool,
    /// The project folder.
    path: String,
    /// The manifest's settings; the name may change under a save.
    settings: ProjectSettings,
    /// The document and its steps.
    history: History<Model, Command, Selection, GestureKey>,
    /// What the open set aside or put right, for the window to say.
    notes: Vec<Note>,
    /// What making the document of an earlier Concat's project carried
    /// over approximately or could not; `None` when the project opened
    /// from a document of its own.
    imported: Option<Vec<Note>>,
    /// The links to retired effects the open rewrote, old package and new.
    upgraded: Vec<(String, String)>,
    /// What the window has selected, kept with the next step.
    selection: Selection,
    /// The generation of every gesture; [`Session::end_gesture`] moves it
    /// on.
    gesture: u64,
}

impl Session {
    /// Opens a project folder as the editing session.
    ///
    /// A folder with a manifest and no document opens as an empty
    /// project: one timeline in `settings.frame`, four lanes. A document
    /// that is there opens through [`concat_doc::save::open`] (a save left
    /// waiting beside it is taken up first); what it sets aside or puts
    /// right is in [`Session::notes`]. A project of an earlier Concat is
    /// made into a document and saved as one (see the module's docs); what
    /// that carried over approximately is in [`Session::imported`]. A
    /// document that cannot be read, or an earlier project that cannot be
    /// imported, is an error: answering with an empty project would let the
    /// next save replace the edit.
    pub fn open(path: &str, settings: ProjectSettings) -> Result<Session, String> {
        Self::open_inner(path, settings, upgrade_links)
    }

    // The upgrade is the actual effect-catalogue migration in production.
    // Keeping it at this boundary permits exact-source storage/history
    // tests with fixtures that contain no retired effect.
    fn open_inner(
        path: &str,
        _settings: ProjectSettings,
        upgrade: impl FnOnce(Document<Model>) -> (Document<Model>, Vec<(String, String)>),
    ) -> Result<Session, String> {
        let root = Path::new(path);
        // The API/window claims the real project lock before opening.
        projects::recover_native_save(root)?;
        let (manifest, source) = projects::read_for_session(path)?;
        let manifest = manifest
            .ok_or("Native project manifest is missing; open cannot create a replacement.")?;
        let settings = settings_of(&projects::describe_manifest(path, &manifest)?)?;
        let existing_id = project_identity::from_document(&manifest)?;
        let mut imported = None;
        let (document, notes, legacy) = if let Some(bytes) = source.native_bytes() {
            if !projects::is_settings_only(&manifest) {
                return Err("Both legacy edit state and a native document exist; explicit recovery is required.".into());
            }
            let opened = concat_doc::file::read(bytes).map_err(|error| error.to_string())?;
            match (
                existing_id.as_deref(),
                project_identity::from_native(opened.document.tables())?.as_deref(),
            ) {
                (Some(expected), Some(actual)) if expected == actual => {}
                (Some(_), None) | (None, None) => {}
                _ => return Err("Manifest and native document have different ownership.".into()),
            }
            projects::keep_native_opened_copy(root, bytes)?;
            (opened.document, opened.notes, false)
        } else if !projects::is_settings_only(&manifest) {
            projects::validate_legacy_edit_structure(&manifest)?;
            let bytes = source
                .stored_bytes()
                .ok_or("Legacy document bytes are missing.")?;
            let text = std::str::from_utf8(bytes).map_err(|error| error.to_string())?;
            let version = manifest
                .get("version")
                .map(|v| v.as_u64())
                .unwrap_or(Some(1));
            if !matches!(version, Some(1 | 2)) {
                return Err("Unsupported legacy document edition.".into());
            }
            let normalized;
            let text = if manifest.get("version").is_none() {
                let mut value = manifest.clone();
                value["version"] = 1.into();
                normalized = value.to_string();
                normalized.as_str()
            } else {
                text
            };
            let (document, notes) =
                concat_import::import_project(text).map_err(|error| error.to_string())?;
            projects::keep_earlier_copy(path, bytes)?;
            imported = Some(notes);
            (document, Vec::new(), true)
        } else {
            (fresh(&settings.frame)?, Vec::new(), false)
        };
        let id = match existing_id.as_ref() {
            Some(id) => id.clone(),
            None => project_identity::new()?,
        };
        let document = project_identity::bind_native(document, &id)?;
        let (document, upgraded) = upgrade(document);
        let authority = projects::SaveAuthority::opened(id.clone(), source, existing_id.is_some());
        let marker = manifest.get("bkCutDraft");
        let draft_present =
            marker.is_some_and(|v| v.get("version").and_then(serde_json::Value::as_u64) == Some(1));
        let draft_retained = !draft_present
            || marker
                .and_then(|v| v.get("retained"))
                .and_then(serde_json::Value::as_bool)
                != Some(false)
            || projects::drafts::external_work_retained(root);
        let mut session = Session {
            session_id: next_session_id()?,
            revision: 1,
            project_identity: id,
            save_authority: authority,
            draft_present,
            draft_retained,
            path: path.to_owned(),
            settings,
            history: History::new(document, Budget::default()),
            notes,
            imported,
            upgraded,
            selection: Vec::new(),
            gesture: 0,
        };
        // Publish a legacy conversion only through the verified pair writer
        // after the exact original manifest is backed up. No second writable
        // legacy model remains, including on interrupted publication.
        if legacy {
            session.save(None)?;
        }
        Ok(session)
    }

    /// What making this project's document from an earlier Concat's
    /// project carried over approximately or could not, in plain words,
    /// each naming its clip: `Some` when this open made the document so
    /// (empty when all of it came over as it was), `None` when the project
    /// opened from a document of its own.
    pub fn imported(&self) -> Option<&[Note]> {
        self.imported.as_deref()
    }

    /// Opens the project a [`projects::ProjectInfo`] describes.
    pub fn open_info(info: &projects::ProjectInfo) -> Result<Session, String> {
        Session::open(&info.path, settings_of(info)?)
    }

    /// What this open set aside or put right, in plain words: parts a later
    /// build wrote, parts a damaged file broke, a save that had been left
    /// waiting. Empty for most documents.
    pub fn notes(&self) -> &[Note] {
        &self.notes
    }

    /// The links to retired effects this open read as links to the
    /// effects that stand in for them, old package and new. Empty when the
    /// document named none; the change is the document's once it is saved.
    pub fn upgraded(&self) -> &[(String, String)] {
        &self.upgraded
    }

    /// The project folder.
    pub fn path(&self) -> &str {
        &self.path
    }

    /// Stable identity of this native project, independent of its folder.
    pub fn project_identity(&self) -> &str {
        &self.project_identity
    }
    /// Identity of this open session, never reused in a process.
    pub fn session_id(&self) -> u64 {
        self.session_id
    }
    /// Monotonic version shared by manual edits, reviewed edits, and saves.
    pub fn revision(&self) -> u64 {
        self.revision
    }
    /// Refuse old callbacks, even if a project was reopened at the same path.
    pub fn check_revision(&self, session: u64, revision: u64) -> Result<(), String> {
        if self.session_id != session || self.revision != revision {
            return Err("The plan or callback belongs to a stale native session/revision.".into());
        }
        Ok(())
    }

    /// The project's name.
    pub fn name(&self) -> &str {
        &self.settings.name
    }

    /// The sequence showing, if the document has one.
    pub fn showing(&self) -> Option<SequenceId> {
        self.history.current().view.showing
    }

    /// The frame of the sequence showing: what the monitor and an export
    /// draw. The manifest's when the document has no sequence.
    pub fn frame(&self) -> Frame {
        let document = self.history.current();
        document
            .view
            .showing
            .and_then(|showing| document.sequences.get(showing))
            .map_or_else(
                || self.settings.frame.clone(),
                |sequence| sequence.frame.clone(),
            )
    }

    /// Capture read-only state from one owning session and revision.
    pub fn snapshot(&self) -> SessionSnapshot {
        SessionSnapshot {
            path: self.path.clone(),
            name: self.name().to_owned(),
            frame: self.frame(),
            document: self.document(),
            session_id: self.session_id,
            revision: self.revision,
            project_identity: self.project_identity.clone(),
            can_undo: self.can_undo(),
            can_redo: self.can_redo(),
        }
    }

    /// The document as it stands: a snapshot, one pointer to copy, that
    /// later edits never change.
    pub fn document(&self) -> Document<Model> {
        self.history.current().clone()
    }

    /// Whether there is something to undo.
    pub fn can_undo(&self) -> bool {
        self.history.can_undo()
    }

    /// Whether there is something to redo.
    pub fn can_redo(&self) -> bool {
        self.history.can_redo()
    }

    /// The label of the step undo would take back, for the menu.
    pub fn undo_label(&self) -> Option<&str> {
        self.history.next_undo().map(|step| step.label())
    }

    /// The label of the step redo would make again.
    pub fn redo_label(&self) -> Option<&str> {
        self.history.next_redo().map(|step| step.label())
    }

    /// Tells the session what is selected, so that the next step keeps it
    /// and undo gives it back.
    pub fn set_selection(&mut self, items: Selection) {
        self.selection = items;
    }

    /// Applies one command as a step of its own.
    ///
    /// A command that changes nothing makes no step and answers with
    /// `changes: None`. A command the model's rules refuse leaves the
    /// document as it was and answers with why, in plain words.
    pub fn apply(&mut self, command: &Command) -> Result<Change, String> {
        self.apply_as(Fold::Own, command)
    }

    /// Applies one command as a move of `gesture`: while the name is the
    /// same and [`Session::end_gesture`] has not been called, each command
    /// takes the place of the one before, so a drag is one undo step that
    /// holds its last move alone.
    pub fn apply_within(&mut self, gesture: &str, command: &Command) -> Result<Change, String> {
        self.apply_as(Fold::Move(gesture), command)
    }

    /// Applies one command as a part of the step `gesture` names: made on
    /// what the part before it left, and undone with it, until
    /// [`Session::end_gesture`]. A part that is refused leaves the ones
    /// before it standing.
    pub fn apply_part(&mut self, gesture: &str, command: &Command) -> Result<Change, String> {
        self.apply_as(Fold::Part(gesture), command)
    }

    /// Applies one command, folded into the step before it as `fold` says.
    pub fn apply_as(&mut self, fold: Fold<'_>, command: &Command) -> Result<Change, String> {
        // A move of a gesture already under way is made on the document
        // as it was when the gesture began, not on the last move: its
        // commands set values, and made one on another they kept what each
        // did on the way. A speed dragged down pushed the next clip along
        // to make room, and dragged back up left it pushed, the lane
        // emptied behind it (#967). Taken back first, the step is made
        // again whole; a move the rules refuse puts it back. A part is
        // made on the parts before it, so nothing is taken back for one:
        // a paste of two clips would lose the first (#1159).
        let rebased = match fold {
            Fold::Own | Fold::Part(_) => false,
            Fold::Move(name) => {
                !self.history.can_redo()
                    && self.history.next_undo().is_some_and(|step| {
                        step.origin() == ORIGIN
                            && step
                                .key()
                                .is_some_and(|(key, at)| key == name && *at == self.gesture)
                    })
            }
        };
        if rebased {
            self.history.undo();
        }
        let outcome = match commands::run(self.history.current(), command, ORIGIN) {
            Ok(outcome) => outcome,
            Err(error) => {
                if rebased {
                    self.history.redo();
                }
                return Err(error.to_string());
            }
        };
        self.record_outcome(fold, rebased, command, outcome)
    }

    /// Import the current user-picked selection. Only the first import of
    /// a native draft auto-places; established projects add to the bin.
    pub fn import_media(
        &mut self,
        items: Vec<Media>,
        locks: &HashSet<String>,
    ) -> Result<Change, String> {
        let (out, ops) = stage_import(self.history.current(), items, self.draft_present, locks)?;
        self.record_outcome(Fold::Own, false, &Command::Batch { commands: ops }, out)
    }

    /// Execute an already-authorized strict plan on the same native history.
    /// The host checks executor ownership and supplies current locks in this
    /// callback; this method never accepts a plan's stale lock snapshot.
    pub fn apply_guarded(
        &mut self,
        command: &Command,
        locks: &HashSet<String>,
        expected_session: u64,
        expected_revision: u64,
    ) -> Result<Change, String> {
        self.check_revision(expected_session, expected_revision)?;
        let lane_locks: HashSet<LaneId> = locks
            .iter()
            .map(|id| id.parse::<LaneId>().map_err(|error| error.to_string()))
            .collect::<Result<_, _>>()?;
        let sequence = self.showing().ok_or("No current native timeline.")?;
        let outcome = commands::run_guarded(
            self.history.current(),
            command,
            &commands::GuardScope {
                revision: self.history.current().revision(),
                sequence,
                locked_lanes: &lane_locks,
            },
            ORIGIN,
        )
        .map_err(|error| error.to_string())?;
        self.record_outcome(Fold::Own, false, command, outcome)
    }

    fn record_outcome(
        &mut self,
        fold: Fold<'_>,
        rebased: bool,
        command: &Command,
        outcome: commands::Outcome,
    ) -> Result<Change, String> {
        let Some(commit) = outcome.commit else {
            // Back where the gesture began: no step, and not one to redo.
            if rebased {
                self.history.drop_redo();
            }
            return Ok(self.change(outcome.applied, None));
        };
        let next = self
            .revision
            .checked_add(1)
            .ok_or("Native project revision exhausted.")?;
        let changes = commit.changes().clone();
        let after = outcome
            .applied
            .selection
            .clone()
            .unwrap_or_else(|| self.selection.clone());
        let mut entry = Entry::new(vec![command.clone()], self.selection.clone(), after.clone());
        if let Fold::Move(name) | Fold::Part(name) = fold {
            entry = entry.coalescing((name.to_owned(), self.gesture), GESTURE_SPAN);
        }
        self.history
            .record(commit, entry)
            .map_err(|error| error.to_string())?;
        self.selection = after;
        self.revision = next;
        self.draft_retained = true;
        Ok(self.change(outcome.applied, Some(changes)))
    }

    fn change(&self, applied: Applied, changes: Option<ModelChanges>) -> Change {
        Change {
            applied,
            changes,
            can_undo: self.history.can_undo(),
            can_redo: self.history.can_redo(),
        }
    }

    fn restored(&mut self, restored: concat_doc::Restored<Model, Selection>) -> Change {
        self.selection.clone_from(&restored.selection);
        let applied = Applied {
            selection: Some(restored.selection),
            ..Applied::default()
        };
        self.change(applied, Some(restored.changes))
    }

    /// Ends the gesture in progress: the next command naming it starts a
    /// new undo step.
    pub fn end_gesture(&mut self) {
        self.gesture = self.gesture.wrapping_add(1);
    }

    /// Steps the history back one step. `None` when there is nothing to
    /// undo.
    pub fn undo(&mut self) -> Option<Change> {
        let next = self.revision.checked_add(1)?;
        let restored = self.history.undo()?;
        self.revision = next;
        Some(self.restored(restored))
    }

    /// Steps the history forward one step. `None` when there is nothing to
    /// redo.
    pub fn redo(&mut self) -> Option<Change> {
        let next = self.revision.checked_add(1)?;
        let restored = self.history.redo()?;
        self.revision = next;
        Some(self.restored(restored))
    }

    /// Takes a new name, if there is one, and captures what a save must
    /// write. The disk write is [`write_save`]'s, so it can happen off the
    /// thread that owns the session; [`Session::save`] does both.
    pub fn prepare_save(&mut self, name: Option<&str>) -> Result<PendingSave, String> {
        if let Some(name) = name {
            let trimmed = name.trim();
            if !trimmed.is_empty() && trimmed != self.settings.name {
                let next = self
                    .revision
                    .checked_add(1)
                    .ok_or("Native project revision exhausted.")?;
                self.settings.name = trimmed.to_owned();
                self.revision = next;
                self.draft_retained = true;
            }
        }
        Ok(PendingSave {
            folder: PathBuf::from(&self.path),
            name: self.settings.name.clone(),
            frame: self.frame(),
            document: self.document(),
            ticket: projects::ticket(),
            authority: self.save_authority.clone(),
            project_id: self.project_identity.clone(),
            session: self.session_id,
            revision: self.revision,
            draft_retained: self.draft_present.then_some(self.draft_retained),
        })
    }

    /// Save the captured native pair. A superseded snapshot has no receipt.
    pub fn save(&mut self, name: Option<&str>) -> Result<(), String> {
        self.save_with_receipt(name).map(|_| ())
    }

    /// The verified native write receipt used by the assistant save boundary.
    pub fn save_with_receipt(
        &mut self,
        name: Option<&str>,
    ) -> Result<Option<WrittenProjectSave>, String> {
        let pending = self.prepare_save(name)?;
        write_save_with_receipt(&pending)
    }

    /// Preserve an explicit keep action or independent writing/conversation.
    pub fn preserve_draft(&mut self) -> Result<(), String> {
        if !self.draft_retained {
            let next = self
                .revision
                .checked_add(1)
                .ok_or("Native project revision exhausted.")?;
            projects::drafts::retain_external_work(Path::new(&self.path))?;
            self.revision = next;
            self.draft_retained = true;
        }
        Ok(())
    }

    /// Only a real, empty, unretained draft can be reused.
    pub fn is_unused_draft(&self) -> bool {
        let doc = self.history.current();
        self.draft_present
            && !self.draft_retained
            && !projects::drafts::external_work_retained(Path::new(&self.path))
            && doc.media.is_empty()
            && doc.items.is_empty()
    }

    /// The sequence showing, flattened into what the renderer draws: what
    /// export and the monitor consume. See [`concat_export::flatten`].
    pub fn flattened_clips(&self) -> Vec<concat_export::ExportClip> {
        let document = self.history.current();
        match document.view.showing {
            Some(sequence) => {
                concat_export::flatten::clips(document, sequence, Some(Path::new(&self.path)))
            }
            None => Vec::new(),
        }
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        // The caller releases the native project lock only after this drop.
        projects::revoke_native_authority(&self.save_authority);
    }
}

/// Write a captured pair through the owning session's actual authority.
pub fn write_save(pending: &PendingSave) -> Result<(), String> {
    write_save_with_receipt(pending).map(|_| ())
}

/// No receipt for a superseded save, a revoked session, or a partial write.
pub fn write_save_with_receipt(
    pending: &PendingSave,
) -> Result<Option<WrittenProjectSave>, String> {
    let saved = projects::save_document_ordered_evidence(
        &pending.folder,
        &document_path(&pending.folder),
        &pending.name,
        &pending.frame,
        &pending.document,
        pending.ticket,
        &pending.authority,
        pending.draft_retained,
    )?;
    Ok(saved.map(|evidence| WrittenProjectSave {
        path: pending.folder.to_string_lossy().into_owned(),
        project_id: pending.project_id.clone(),
        session: pending.session,
        revision: pending.revision,
        document: pending.document.clone(),
        evidence,
        authority: pending.authority.clone(),
    }))
}

/// Where the copy of the document as it was last opened is kept, beside
/// it: what the person can go back to whatever this run's saves did.
pub fn opened_copy_path(root: &Path) -> PathBuf {
    root.join("project.opened.concat")
}

/// The settings a recents entry or a manifest gives.
pub fn settings_of(info: &projects::ProjectInfo) -> Result<ProjectSettings, String> {
    let rate = concat_doc::Rate::new(
        u32::try_from(info.rate_num).unwrap_or(0),
        u32::try_from(info.rate_den).unwrap_or(0),
    )
    .map_err(|error| format!("{} has no frame rate it can play at: {error}", info.path))?;
    let (Some(width), Some(height)) = (NonZeroU32::new(info.width), NonZeroU32::new(info.height))
    else {
        return Err(format!("{} has a frame with no size", info.path));
    };
    let [r, g, b, a] = info.canvas;
    Ok(ProjectSettings {
        name: info.name.clone(),
        frame: Frame {
            width,
            height,
            rate,
            canvas: Color { r, g, b, a },
            color: ColorSpace::Sdr,
        },
    })
}

/// The document of a project with none yet: one timeline in `frame`,
/// with its lanes, showing.
pub(crate) fn fresh(frame: &Frame) -> Result<Document<Model>, String> {
    let empty = Document::<Model>::new();
    let made =
        commands::run(&empty, &Command::AddTimeline, ORIGIN).map_err(|error| error.to_string())?;
    let mut document = made.commit.map_or(empty, |commit| commit.into_document());
    if let Some(sequence) = document.view.showing {
        let framed = commands::run(
            &document,
            &Command::SetTimelineVideo {
                sequence,
                frame: frame.clone(),
            },
            ORIGIN,
        )
        .map_err(|error| error.to_string())?;
        if let Some(commit) = framed.commit {
            document = commit.into_document();
        }
    }
    Ok(document)
}

/// The document with every link to a retired effect read as a link to the
/// effect that stands in for it (its `[[replaces]]`), knobs carried over,
/// and the pairs of package ids that changed, each once. Made as the
/// document's starting point, not as a step of undo; a rewrite the
/// model's rules refuse is left out and the document opens as it was.
pub(crate) fn upgrade_links(document: Document<Model>) -> (Document<Model>, Vec<(String, String)>) {
    use concat_doc::model::{Content, Effect};
    let catalogue = concat_effects::Catalogue::builtin();
    let mut upgraded: Vec<(String, String)> = Vec::new();
    let mut upgrade = |effect: &mut Effect| -> bool {
        // Keys travel at their ticks, written as numbers and read back.
        let mut link = concat_export::flatten::link_of(effect, |at| at.get() as f64);
        let old = link.id.clone();
        if !catalogue.upgrade(&mut link) {
            return false;
        }
        if old != link.id && !upgraded.contains(&(old.clone(), link.id.clone())) {
            upgraded.push((old, link.id.clone()));
        }
        effect.package = link.id;
        effect.enabled = link.enabled;
        effect.params = link
            .params
            .iter()
            .map(|(name, value)| (name.clone(), concat_doc::model::Param::fixed(Some(*value))))
            .collect();
        for (name, keys) in link.keys {
            let param = effect
                .params
                .entry(name)
                .or_insert_with(|| concat_doc::model::Param::fixed(None));
            param.keys = keys
                .into_iter()
                .map(|key| concat_doc::model::Key {
                    at: concat_doc::Tick::new(key.at.round() as i64),
                    value: key.value,
                    ease: concat_doc::model::Ease::Bezier {
                        x1: key.ease.x1,
                        y1: key.ease.y1,
                        x2: key.ease.x2,
                        y2: key.ease.y2,
                    },
                })
                .collect();
        }
        true
    };
    let mut changed = Vec::new();
    for (id, item) in document.items.iter() {
        let mut item = item.as_ref().clone();
        let mut any = false;
        let chains = item.effects.iter_mut().chain(item.filters.iter_mut());
        for effect in chains.filter_map(concat_doc::model::Entry::known_mut) {
            any |= upgrade(effect);
        }
        if let Content::Transition(effect) = &mut item.content {
            any |= upgrade(effect);
        }
        if let Some(cut_in) = &mut item.cut_in {
            any |= upgrade(&mut cut_in.effect);
        }
        if any {
            changed.push((id, item));
        }
    }
    if changed.is_empty() {
        return (document, upgraded);
    }
    let mut draft = document.begin("Upgrade effects", ORIGIN);
    for (id, item) in changed {
        if draft.items.replace(id, item).is_err() {
            return (document, Vec::new());
        }
    }
    match draft.commit() {
        Ok(commit) => (commit.into_document(), upgraded),
        Err(error) => {
            log::warn!(
                "project: the retired effects could not be read as their stand-ins: {error}"
            );
            (document, Vec::new())
        }
    }
}

/// The document's file in the project folder `root`.
pub fn document_path(root: &Path) -> PathBuf {
    root.join(DOCUMENT)
}

/// The document of the project folder `root`, read for a look and not
/// for editing (the launch screen's poster and length): `None` when the
/// folder has no document yet. Nothing is written, a save left waiting
/// included.
pub fn read_document(root: &Path) -> Result<Option<Document<Model>>, String> {
    // A read-only consumer cannot recover a journal or adopt a waiting
    // document. It sees only a consistent, captured pair.
    let (manifest, source) = projects::read_for_session(&root.to_string_lossy())?;
    let Some(bytes) = source.native_bytes() else {
        return Ok(None);
    };
    let manifest = manifest.ok_or("Native project manifest is missing.")?;
    let opened = concat_doc::file::read(bytes).map_err(|error| error.to_string())?;
    let manifest_id = project_identity::from_document(&manifest)?;
    let native_id = project_identity::from_native(opened.document.tables())?;
    if manifest_id != native_id {
        return Err("Native project identity mismatch.".into());
    }
    Ok(Some(opened.document))
}

#[cfg(test)]
mod tests {
    use super::*;
    use concat_doc::commands::LaneFlag;

    fn made(scratch: &Path) -> projects::ProjectInfo {
        projects::create(
            &scratch.to_string_lossy(),
            "Fresh",
            1280,
            720,
            25,
            1,
            [0, 0, 0, 255],
        )
        .expect("creates")
    }

    fn a_lane(session: &Session) -> concat_doc::model::LaneId {
        let document = session.document();
        let showing = session.showing().expect("a timeline shows");
        let lane = document.lanes.index().of(showing).next();
        lane.expect("a lane").0
    }

    #[test]
    fn a_fresh_project_opens_as_one_timeline_in_its_frame_and_saves_and_reopens() {
        let scratch = tempfile::tempdir().expect("scratch");
        let info = made(scratch.path());
        let mut session = Session::open_info(&info).expect("opens the manifest alone");
        assert!(!session.can_undo());
        assert_eq!(session.frame().width.get(), 1280);
        assert_eq!(session.frame().rate.num(), 25);
        let change = session
            .apply(&Command::AddTrack { bottom: false })
            .expect("adds a lane");
        assert!(change.can_undo && change.changes.is_some());
        assert!(change.applied.created.is_some());
        session.save(Some("Renamed")).expect("saves");
        assert!(document_path(Path::new(&info.path)).is_file());

        let reopened = Session::open_info(&projects::open(&info.path).expect("reads the manifest"))
            .expect("reopens");
        assert_eq!(reopened.name(), "Renamed", "the manifest took the new name");
        assert!(reopened.notes().is_empty());
        assert!(reopened.document().same_content(&session.document()));
        assert!(
            !reopened.can_undo(),
            "history is the session's, not the file's"
        );
    }

    #[test]
    fn undo_and_redo_step_through_edits_and_say_what_changed() {
        let scratch = tempfile::tempdir().expect("scratch");
        let mut session = Session::open_info(&made(scratch.path())).expect("opens");
        let before = session.document();
        session
            .apply(&Command::AddTrack { bottom: true })
            .expect("adds");
        let undone = session.undo().expect("undoes");
        assert!(!undone.can_undo && undone.can_redo);
        assert!(session.document().same_content(&before));
        let redone = session.redo().expect("redoes");
        assert!(redone.can_undo && !redone.can_redo);
        assert!(session.undo().is_some() && session.undo().is_none());
    }

    #[test]
    fn a_gesture_is_one_step_until_it_ends() {
        let scratch = tempfile::tempdir().expect("scratch");
        let mut session = Session::open_info(&made(scratch.path())).expect("opens");
        let lane = a_lane(&session);
        for value in [true, false, true] {
            session
                .apply_within(
                    "mute",
                    &Command::SetTrackFlag {
                        lane,
                        flag: LaneFlag::Muted,
                        value,
                    },
                )
                .expect("mutes");
        }
        session.end_gesture();
        session
            .apply_within(
                "mute",
                &Command::SetTrackFlag {
                    lane,
                    flag: LaneFlag::Muted,
                    value: false,
                },
            )
            .expect("unmutes");
        assert!(session.undo().is_some(), "the second gesture");
        assert!(session.undo().is_some(), "the first, whole");
        assert!(session.undo().is_none());
    }

    /// A gesture's moves are each made on the document as the gesture
    /// found it: a lane muted and unmuted in one drag is no step at all,
    /// with nothing to redo, and the last move is the only one kept
    /// (#967). The second gesture, one step of its own, leaves the first's
    /// intact beneath it.
    #[test]
    fn a_gesture_ends_as_its_last_move_made_once() {
        let scratch = tempfile::tempdir().expect("scratch");
        let mut session = Session::open_info(&made(scratch.path())).expect("opens");
        let lane = a_lane(&session);
        let before = session.document();
        let mute = |session: &mut Session, value: bool| {
            session
                .apply_within(
                    "mute",
                    &Command::SetTrackFlag {
                        lane,
                        flag: LaneFlag::Muted,
                        value,
                    },
                )
                .expect("mutes")
        };
        mute(&mut session, true);
        let back = mute(&mut session, false);
        assert!(!back.can_undo && !back.can_redo, "no step, none to redo");
        assert!(session.document().same_content(&before));
        mute(&mut session, true);
        session.end_gesture();
        session
            .apply_within("track", &Command::AddTrack { bottom: true })
            .expect("adds a lane");
        assert!(session.undo().is_some(), "the lane");
        assert!(session.undo().is_some(), "the mute");
        assert!(session.document().same_content(&before));
        assert!(session.undo().is_none());
    }

    /// Parts of a step build on one another: every lane added is there, a
    /// refused part leaves the ones before it, a later part can change
    /// what an earlier one made, and one undo takes back the lot (#1159).
    #[test]
    fn the_parts_of_a_step_all_stand_and_are_undone_together() {
        let scratch = tempfile::tempdir().expect("scratch");
        let mut session = Session::open_info(&made(scratch.path())).expect("opens");
        let before = session.document();
        let lanes = before.lanes.iter().count();
        let mut last = None;
        for _ in 0..3 {
            last = session
                .apply_part("paste", &Command::AddTrack { bottom: false })
                .expect("adds a lane")
                .applied
                .created;
        }
        assert_eq!(session.document().lanes.iter().count(), lanes + 3);
        let empty = Command::DuplicateClips { items: Vec::new() };
        let _ = session.apply_part("paste", &empty);
        assert_eq!(session.document().lanes.iter().count(), lanes + 3);
        let lane = last.and_then(|id| id.typed()).expect("the lane's id");
        session
            .apply_part(
                "paste",
                &Command::SetTrackFlag {
                    lane,
                    flag: LaneFlag::Muted,
                    value: true,
                },
            )
            .expect("the lane an earlier part made is there to mute");
        session.end_gesture();
        session
            .apply_part("paste", &Command::AddTrack { bottom: false })
            .expect("a second paste");
        assert!(session.undo().is_some(), "the second paste");
        assert_eq!(session.document().lanes.iter().count(), lanes + 3);
        assert!(session.undo().is_some(), "the first, whole");
        assert!(session.document().same_content(&before));
        assert!(session.undo().is_none());
    }

    #[test]
    fn a_command_that_changes_nothing_is_no_step() {
        let scratch = tempfile::tempdir().expect("scratch");
        let mut session = Session::open_info(&made(scratch.path())).expect("opens");
        let lane = a_lane(&session);
        let change = session
            .apply(&Command::SetTrackFlag {
                lane,
                flag: LaneFlag::Visible,
                value: true,
            })
            .expect("applies");
        assert!(change.changes.is_none() && !change.can_undo);
    }

    #[test]
    fn a_damaged_document_is_refused_rather_than_replaced() {
        let scratch = tempfile::tempdir().expect("scratch");
        let info = made(scratch.path());
        let file = document_path(Path::new(&info.path));
        std::fs::write(&file, br#"{"concat-project":1,"items":{"#).expect("writes");
        assert!(Session::open_info(&info).is_err());
        assert_eq!(
            std::fs::read(&file).expect("reads"),
            br#"{"concat-project":1,"items":{"#
        );
    }

    #[test]
    fn reopening_the_same_path_invalidates_a_plan() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let first = Session::open_info(&info).unwrap();
        let id = first.session_id();
        let revision = first.revision();
        drop(first);
        let second = Session::open_info(&info).unwrap();
        assert_ne!(second.session_id(), id);
        assert!(second.check_revision(id, revision).is_err());
    }
    #[test]
    fn manual_edit_and_undo_still_invalidate_old_plans() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = Session::open_info(&made(scratch.path())).unwrap();
        let original = session.document();
        let id = session.session_id();
        let rev = session.revision();
        session.apply(&Command::AddTrack { bottom: false }).unwrap();
        session.undo().unwrap();
        assert!(session.document().same_content(&original));
        assert!(session.check_revision(id, rev).is_err());
        let before_redo = session.revision();
        session.redo().unwrap();
        assert!(session.revision() > before_redo);
    }
    #[test]
    fn lock_rejection_does_not_advance_a_native_session_revision() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = Session::open_info(&made(scratch.path())).unwrap();
        let lane = a_lane(&session);
        let id = session.session_id();
        let rev = session.revision();
        let before = session.document();
        let command = Command::AddTextClip {
            lane: Some(lane),
            above: false,
            start: concat_doc::Tick::ZERO,
            len: Some(concat_doc::TickLen::new(2 * concat_doc::TICKS_PER_SECOND).unwrap()),
            title: None,
            offset_y: None,
        };
        assert!(
            session
                .apply_guarded(&command, &HashSet::from([lane.to_string()]), id, rev)
                .is_err()
        );
        assert_eq!(session.revision(), rev);
        assert!(session.document().same_content(&before));
        assert!(!session.can_undo());
        session
            .apply_guarded(&command, &HashSet::new(), id, rev)
            .unwrap();
        assert!(session.revision() > rev);
        session.undo().unwrap();
        assert!(session.document().same_content(&before));
    }
    #[test]
    fn renaming_invalidates_plans_but_unchanged_or_empty_names_do_not() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = Session::open_info(&made(scratch.path())).unwrap();
        let id = session.session_id();
        let rev = session.revision();
        let renamed = session.prepare_save(Some("  Renamed  ")).unwrap();
        assert_eq!(renamed.name, "Renamed");
        assert_eq!(session.revision(), rev + 1);
        assert!(session.check_revision(id, rev).is_err());
        let rev = session.revision();
        for name in [
            None,
            Some("Renamed"),
            Some("  Renamed  "),
            Some(""),
            Some(" \t\n "),
        ] {
            assert_eq!(session.prepare_save(name).unwrap().revision(), rev);
        }
        session.revision = u64::MAX;
        assert!(session.prepare_save(Some("Cannot fit")).is_err());
        assert_eq!(session.name(), "Renamed");
        assert!(session.prepare_save(None).is_ok());
    }
    #[test]
    fn an_old_snapshot_written_after_a_rename_is_not_the_current_saved_version() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = Session::open_info(&made(scratch.path())).unwrap();
        let old = session.prepare_save(None).unwrap();
        let after = session.prepare_save(Some("After")).unwrap();
        let receipt = write_save_with_receipt(&old).unwrap().unwrap();
        assert_eq!(receipt.revision(), old.revision());
        assert!(
            session
                .check_revision(receipt.session(), receipt.revision())
                .is_err()
        );
        let receipt = write_save_with_receipt(&after).unwrap().unwrap();
        assert!(
            session
                .check_revision(receipt.session(), receipt.revision())
                .is_ok()
        );
        assert!(write_save_with_receipt(&old).unwrap().is_none());
        assert_eq!(projects::open(session.path()).unwrap().name, "After");
    }
    #[test]
    fn a_snapshot_is_immutable_and_leaves_the_session_alone() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = Session::open_info(&made(scratch.path())).unwrap();
        let snapshot = session.document();
        let count = snapshot.lanes.len();
        session.apply(&Command::AddTrack { bottom: false }).unwrap();
        assert_eq!(snapshot.lanes.len(), count);
        assert_ne!(session.document().lanes.len(), count);
    }

    #[test]
    fn readonly_snapshot_survives_owner_close_without_revoking_live_writes() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let lock = crate::lock::ProjectLock::acquire(Path::new(&info.path), "test").unwrap();
        let mut live = Session::open_info(&info).unwrap();
        let frozen = live.snapshot();
        let count = frozen.document().lanes.len();
        let id = frozen.project_identity().to_owned();
        let owner = frozen.session_id();
        let old_revision = frozen.revision();
        assert!(!frozen.can_undo() && !frozen.can_redo());
        let copy = frozen.clone();
        drop(copy);
        live.apply(&Command::AddTrack { bottom: false }).unwrap();
        live.save(Some("New title")).unwrap();
        assert_eq!(frozen.document().lanes.len(), count);
        assert_ne!(live.document().lanes.len(), count);
        assert_ne!(frozen.name(), live.name());
        assert_eq!(frozen.revision(), old_revision);
        assert!(live.revision() > old_revision && live.can_undo());
        drop(live);
        drop(lock);
        let _lock = crate::lock::ProjectLock::acquire(Path::new(&info.path), "reopen").unwrap();
        let mut reopened = Session::open_info(&info).unwrap();
        assert_eq!(reopened.project_identity(), id);
        assert_ne!(reopened.session_id(), owner);
        assert!(reopened.check_revision(owner, old_revision).is_err());
        assert_eq!(reopened.name(), "New title");
        assert_eq!(frozen.document().lanes.len(), count);
        drop(frozen);
        reopened.save(None).unwrap();
    }

    #[test]
    fn missing_native_document_never_reopens_as_an_empty_project() {
        let temp = tempfile::tempdir().unwrap();
        let info = made(temp.path());
        let mut session = Session::open_info(&info).unwrap();
        session.apply(&Command::AddTrack { bottom: false }).unwrap();
        session.save(None).unwrap();
        drop(session);
        let root = Path::new(&info.path);
        let manifest = std::fs::read(root.join("concat.json")).unwrap();
        let raw = std::fs::read(root.join("project.concat")).unwrap();
        std::fs::remove_file(root.join("project.concat")).unwrap();
        assert!(Session::open_info(&info).is_err());
        assert!(read_document(root).is_err());
        assert_eq!(std::fs::read(root.join("concat.json")).unwrap(), manifest);
        std::fs::write(root.join("project.concat"), raw).unwrap();
        assert!(Session::open_info(&info).is_ok());
        // Simulate the older pre-marker paired document, with an opened copy.
        let mut older: serde_json::Value = serde_json::from_slice(&manifest).unwrap();
        older
            .as_object_mut()
            .unwrap()
            .remove(projects::NATIVE_FIELD);
        std::fs::write(root.join("concat.json"), older.to_string()).unwrap();
        std::fs::remove_file(root.join("project.concat")).unwrap();
        assert!(Session::open_info(&info).is_err());
    }

    #[test]
    fn persistent_identity_survives_save_reopen_undo_and_folder_move() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let mut session = Session::open_info(&info).unwrap();
        let identity = session.project_identity().to_owned();
        let original = session.document();
        session.apply(&Command::AddTrack { bottom: false }).unwrap();
        session.undo().unwrap();
        assert!(session.document().same_content(&original));
        session.save(None).unwrap();
        drop(session);
        let moved = scratch.path().join("Moved");
        std::fs::rename(&info.path, &moved).unwrap();
        let mut reopened =
            Session::open_info(&projects::open(&moved.to_string_lossy()).unwrap()).unwrap();
        assert_eq!(reopened.project_identity(), identity);
        reopened.save(Some("Renamed")).unwrap();
        assert_eq!(
            project_identity::read_persisted(&moved).unwrap().as_deref(),
            Some(identity.as_str())
        );
    }
    #[test]
    fn a_closed_session_revokes_every_captured_write() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let mut session = Session::open_info(&info).unwrap();
        let pending = session.prepare_save(None).unwrap();
        drop(session);
        assert!(write_save_with_receipt(&pending).is_err());
        assert!(!document_path(Path::new(&info.path)).exists());
        let mut reopened = Session::open_info(&info).unwrap();
        reopened.save(None).unwrap();
        assert!(document_path(Path::new(&info.path)).exists());
        assert!(write_save_with_receipt(&pending).is_err());
    }
    #[test]
    fn corrupted_persistent_metadata_is_not_replaced_by_a_fresh_identity() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let mut session = Session::open_info(&info).unwrap();
        session.save(None).unwrap();
        drop(session);
        let file = projects::manifest_path(Path::new(&info.path));
        let mut manifest: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        manifest[project_identity::FIELD] = serde_json::Value::Null;
        let bytes = serde_json::to_vec(&manifest).unwrap();
        std::fs::write(&file, &bytes).unwrap();
        assert!(Session::open_info(&info).is_err());
        assert_eq!(std::fs::read(&file).unwrap(), bytes);
    }
    #[test]
    fn native_pair_manifest_external_change_is_not_overwritten() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let mut session = Session::open_info(&info).unwrap();
        session.save(None).unwrap();
        let file = projects::manifest_path(Path::new(&info.path));
        let mut value: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        value["name"] = "Externally changed".into();
        let bytes = serde_json::to_vec(&value).unwrap();
        std::fs::write(&file, &bytes).unwrap();
        assert!(session.save(Some("My rename")).is_err());
        assert_eq!(std::fs::read(&file).unwrap(), bytes);
    }
    #[test]
    fn legacy_native_conversion_keeps_the_exact_original_and_identity() {
        let scratch = tempfile::tempdir().unwrap();
        let info = made(scratch.path());
        let root = Path::new(&info.path);
        let file = projects::manifest_path(root);
        let mut manifest: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        let id = project_identity::from_document(&manifest).unwrap().unwrap();
        manifest["version"] = 2.into();
        manifest["activeTimelineId"] = "TL1".into();
        manifest["timelines"] = serde_json::json!([{"id":"TL1","name":"Timeline 1",
            "tracks":[{"id":"T1"}],"clips":[{"id":"c1","trackId":"T1","kind":"text","name":"Preserve",
                "start":0.0,"duration":2.0,"text":{"content":"Preserve","futureStyle":"retained"}}]}]);
        manifest["media"] = serde_json::json!([]);
        let exact = serde_json::to_vec_pretty(&manifest).unwrap();
        std::fs::write(&file, &exact).unwrap();
        let session = Session::open_info(&info).unwrap();
        assert!(session.imported().is_some());
        assert_eq!(session.project_identity(), id);
        assert_eq!(
            std::fs::read(projects::earlier_copy_path(root)).unwrap(),
            exact
        );
        let manifest: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert!(projects::is_settings_only(&manifest));
        let native = std::fs::read(document_path(root)).unwrap();
        assert!(String::from_utf8_lossy(&native).contains("futureStyle"));
        let before = session.document();
        drop(session);
        let reopened = Session::open_info(&projects::open(&info.path).unwrap()).unwrap();
        assert!(reopened.document().same_content(&before));
    }

    fn picker_media(path: &str, kind: MediaKind) -> Media {
        Media {
            path: path.into(),
            name: path.into(),
            kind: kind.clone(),
            length: Some(concat_doc::TickLen::new(2 * concat_doc::TICKS_PER_SECOND).unwrap()),
            rate: Some(concat_doc::Rate::FPS_29_97),
            size: concat_doc::model::Size::new(1080, 1920),
            has_sound: kind == MediaKind::Video,
            ..Media::default()
        }
    }
    fn draft_session(root: &Path) -> Session {
        let info =
            projects::drafts::create_draft(root.to_str().unwrap(), "Draft", Frame::hd(), true)
                .unwrap();
        Session::open_info(&info).unwrap()
    }
    fn lane_names(doc: &Document<Model>, lane: LaneId) -> Vec<(String, f64)> {
        doc.items
            .index()
            .on_lane(lane)
            .map(|(id, _, _)| {
                let item = doc.items.get(id).unwrap();
                (item.name.clone(), item.start.display_seconds())
            })
            .collect()
    }

    #[test]
    fn native_selection_preserves_order_separates_audio_and_undoes_once() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = draft_session(scratch.path());
        let before = session.document();
        let change = session
            .import_media(
                vec![
                    picker_media("sound-a", MediaKind::Audio),
                    picker_media("picture-a", MediaKind::Video),
                    picker_media("sound-b", MediaKind::Audio),
                    picker_media("picture-b", MediaKind::Image),
                ],
                &HashSet::new(),
            )
            .unwrap();
        assert!(change.can_undo);
        let doc = session.document();
        let lanes: Vec<_> = doc
            .lanes
            .index()
            .of(session.showing().unwrap())
            .map(|(id, _)| id)
            .collect();
        assert_eq!(
            lane_names(&doc, lanes[0]),
            vec![("picture-a".into(), 0.0), ("picture-b".into(), 2.0)]
        );
        assert_eq!(
            lane_names(&doc, lanes[1]),
            vec![("sound-a".into(), 0.0), ("sound-b".into(), 2.0)]
        );
        assert_eq!(doc.items.len(), 4);
        assert_eq!(
            (session.frame().width.get(), session.frame().height.get()),
            (1080, 1920)
        );
        assert_eq!(session.frame().rate, concat_doc::Rate::FPS_29_97);
        session.undo().unwrap();
        assert!(session.document().same_content(&before));
        assert!(!session.can_undo());
        session.redo().unwrap();
        assert!(session.document().same_content(&doc));
    }

    #[test]
    fn native_late_lock_and_invalid_selection_leave_model_mint_and_history_unchanged() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = draft_session(scratch.path());
        let before = session.document();
        let revision = session.revision();
        let audio_lane = before
            .lanes
            .index()
            .of(session.showing().unwrap())
            .nth(1)
            .unwrap()
            .0;
        let items = vec![
            picker_media("picture", MediaKind::Video),
            picker_media("sound", MediaKind::Audio),
        ];
        assert!(
            session
                .import_media(items.clone(), &HashSet::from([audio_lane.to_string()]))
                .is_err()
        );
        let mut invalid = items;
        invalid[1].path.clear();
        assert!(session.import_media(invalid, &HashSet::new()).is_err());
        assert_eq!(session.document().tables(), before.tables());
        assert_eq!(session.document().mint(), before.mint());
        assert_eq!(session.revision(), revision);
        assert!(!session.can_undo());
        session
            .import_media(
                vec![picker_media("picture", MediaKind::Video)],
                &HashSet::new(),
            )
            .unwrap();
        assert_eq!(session.document().media.len(), 1);
    }

    #[test]
    fn native_audio_only_waits_and_later_import_remains_in_bin() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = draft_session(scratch.path());
        session
            .import_media(
                vec![picker_media("sound", MediaKind::Audio)],
                &HashSet::new(),
            )
            .unwrap();
        assert_eq!(
            commands::initial_format::state(&session.document()),
            commands::initial_format::State::Waiting
        );
        session
            .import_media(
                vec![picker_media("picture", MediaKind::Video)],
                &HashSet::new(),
            )
            .unwrap();
        let doc = session.document();
        assert_eq!(doc.items.len(), 1);
        assert_eq!(doc.media.len(), 2);
        let video = doc
            .media
            .iter()
            .find(|(_, m)| m.name == "picture")
            .unwrap()
            .0;
        let lane = doc
            .lanes
            .index()
            .of(session.showing().unwrap())
            .next()
            .unwrap()
            .0;
        session
            .apply(&Command::AddClipsInSequence {
                media: vec![video],
                start: Tick::ZERO,
                lane: Some(lane),
                ripple: false,
            })
            .unwrap();
        assert_eq!(
            commands::initial_format::state(&session.document()),
            commands::initial_format::State::Matched
        );
    }

    #[test]
    fn native_manual_frame_before_probe_completion_survives_import_and_undo() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = draft_session(scratch.path());
        let mut chosen = Frame::hd();
        chosen.width = 1280.try_into().unwrap();
        chosen.height = 720.try_into().unwrap();
        let sequence = session.showing().unwrap();
        session
            .apply(&Command::SetTimelineVideo {
                sequence,
                frame: chosen.clone(),
            })
            .unwrap();
        session
            .import_media(
                vec![picker_media("picture", MediaKind::Video)],
                &HashSet::new(),
            )
            .unwrap();
        assert_eq!(session.frame(), chosen);
        session.undo().unwrap();
        assert_eq!(session.frame(), chosen);
        assert_eq!(
            commands::initial_format::state(&session.document()),
            commands::initial_format::State::UserSet
        );
    }

    #[test]
    fn native_prepared_picker_refuses_empty_and_preserves_original_undo_after_publish() {
        let scratch = tempfile::tempdir().unwrap();
        let location = scratch.path().to_str().unwrap();
        assert!(PreparedInitialProject::prepare("Empty", Frame::hd(), true, vec![]).is_err());
        let mut bad = picker_media("bad", MediaKind::Video);
        bad.path.clear();
        assert!(PreparedInitialProject::prepare("Bad", Frame::hd(), true, vec![bad]).is_err());
        assert_eq!(std::fs::read_dir(location).unwrap().count(), 0);
        let prepared = PreparedInitialProject::prepare(
            "Picked",
            Frame::hd(),
            true,
            vec![picker_media("picture", MediaKind::Video)],
        )
        .unwrap();
        let info = prepared.publish(location).unwrap();
        assert!(
            prepared.publish(location).is_err(),
            "no clobber on same name"
        );
        let root = Path::new(&info.path);
        assert!(root.join(DOCUMENT).is_file());
        assert!(projects::is_settings_only(
            &projects::read_document(&info.path).unwrap().unwrap()
        ));
        let mut session = prepared.open(&info).unwrap();
        assert!(session.can_undo());
        assert_eq!(session.document().items.len(), 1);
        assert!(!session.is_unused_draft());
        session.undo().unwrap();
        assert!(session.document().items.is_empty());
        assert!(session.document().media.is_empty());
        assert!(!session.can_undo());
        assert!(!session.is_unused_draft());
        session.redo().unwrap();
        assert_eq!(session.document().items.len(), 1);
        session.save(None).unwrap();
    }

    #[test]
    fn native_prepared_picker_rejects_changed_published_document_without_replay() {
        let scratch = tempfile::tempdir().unwrap();
        let location = scratch.path().to_str().unwrap();
        let prepared = PreparedInitialProject::prepare(
            "Picked",
            Frame::hd(),
            true,
            vec![picker_media("picture", MediaKind::Video)],
        )
        .unwrap();
        let info = prepared.publish(location).unwrap();
        let path = document_path(Path::new(&info.path));
        let mut bytes = std::fs::read(&path).unwrap();
        bytes.push(b'\n');
        std::fs::write(&path, &bytes).unwrap();
        assert!(prepared.open(&info).is_err());
        assert_eq!(std::fs::read(path).unwrap(), bytes);
    }

    #[test]
    fn duplicate_picker_file_is_not_inserted_twice_and_later_duplicates_are_noops() {
        let scratch = tempfile::tempdir().unwrap();
        let mut session = draft_session(scratch.path());
        let item = picker_media("picture", MediaKind::Video);
        session
            .import_media(vec![item.clone(), item.clone()], &HashSet::new())
            .unwrap();
        assert_eq!(session.document().media.len(), 1);
        assert_eq!(session.document().items.len(), 1);
        let revision = session.revision();
        let no_change = session.import_media(vec![item], &HashSet::new()).unwrap();
        assert!(no_change.changes.is_none());
        assert_eq!(session.revision(), revision);
    }
}
