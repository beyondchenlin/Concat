// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native agent adapter to the same mutex-owned session used for ordinary
//! phone editing, preview and save. The model cannot invoke this module.
//! The higher native task owner still consumes one exact approval and
//! journals the invocation before entering WindowLink::apply_guarded.

use crate::{OwnerToken, SessionOwner};
use concat_api::{Api, ApiError, ErrorCode, OpenProjects, WindowLink};
use concat_api::{Command, EditorView, VideoSettings};
use concat_host::{Session, agent_media::ExactMediaChecks, export::Exporter};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
};

/// Actual current native project identity; independent of model output.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct CurrentProject {
    /// Stable document identity.
    pub project_id: String,
    /// Native open path.
    pub path: String,
    /// Identity of the particular open, invalid on reopen.
    pub session_id: u64,
    /// Actual current native revision.
    pub revision: u64,
}

/// A native-only, nonblocking final task and selection check. Runs inside
/// the actual editor/owner gate after the real media probes.
pub type NativeEditGuard = dyn Fn(&CurrentProject) -> Result<(), String> + Send + Sync;

struct TrackLocks {
    timeline: String,
    ids: HashSet<String>,
}

/// A one-selection, one-generation, native-only borrow of the actual editor.
/// There is no open/create path or access to a different project's session.
pub struct NativeProjectLink {
    editor: Arc<Mutex<Api>>,
    owner: Arc<SessionOwner>,
    token: OwnerToken,
    path: String,
    project_id: String,
    session_id: u64,
    open: OpenProjects,
    exporter: Exporter,
    locks: Mutex<TrackLocks>,
    final_guard: Option<Arc<NativeEditGuard>>,
}

fn refused(message: impl Into<String>) -> ApiError {
    ApiError::new(ErrorCode::Refused, message)
}
fn owner_error(error: crate::Error) -> ApiError {
    refused(error.to_string())
}
fn unavailable() -> ApiError {
    ApiError::new(
        ErrorCode::NotOpen,
        "the selected native project is no longer open",
    )
}
fn timeline(session: &Session) -> Result<String, ApiError> {
    session
        .showing()
        .map(|id| id.to_string())
        .ok_or_else(|| refused("No current native timeline."))
}
fn validate_locks(session: &Session, ids: &HashSet<String>) -> Result<(), ApiError> {
    let doc = session.document();
    let seq = session
        .showing()
        .ok_or_else(|| refused("No current native timeline."))?;
    let lanes: HashSet<_> = doc
        .lanes
        .index()
        .of(seq)
        .map(|(id, _)| id.to_string())
        .collect();
    if ids.iter().any(|id| !lanes.contains(id)) {
        return Err(refused(
            "native track-lock snapshot does not match the active timeline",
        ));
    }
    Ok(())
}

impl NativeProjectLink {
    /// Bind the selected native UI session and its actual lock state, never
    /// a pathname or revision chosen by model JSON. An unreviewed owner may
    /// inspect recovery state but cannot enter the write gate.
    #[allow(clippy::too_many_arguments)]
    pub fn bind(
        editor: Arc<Mutex<Api>>,
        path: &str,
        expected_session: u64,
        expected_revision: u64,
        owner: Arc<SessionOwner>,
        token: OwnerToken,
        locked_tracks: HashSet<String>,
    ) -> Result<Arc<Self>, ApiError> {
        Self::bind_inner(
            editor,
            path,
            expected_session,
            expected_revision,
            owner,
            token,
            locked_tracks,
            None,
        )
    }

    /// Bind a production embedded component with its additional native task
    /// guard. A missing or retired task cannot be bypassed by an approved
    /// protocol message.
    #[allow(clippy::too_many_arguments)]
    pub fn bind_protected(
        editor: Arc<Mutex<Api>>,
        path: &str,
        expected_session: u64,
        expected_revision: u64,
        owner: Arc<SessionOwner>,
        token: OwnerToken,
        locked_tracks: HashSet<String>,
        final_guard: Arc<NativeEditGuard>,
    ) -> Result<Arc<Self>, ApiError> {
        Self::bind_inner(
            editor,
            path,
            expected_session,
            expected_revision,
            owner,
            token,
            locked_tracks,
            Some(final_guard),
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn bind_inner(
        editor: Arc<Mutex<Api>>,
        path: &str,
        expected_session: u64,
        expected_revision: u64,
        owner: Arc<SessionOwner>,
        token: OwnerToken,
        locked_tracks: HashSet<String>,
        final_guard: Option<Arc<NativeEditGuard>>,
    ) -> Result<Arc<Self>, ApiError> {
        let (path, project_id, session_id, timeline, open, exporter) = {
            let api = editor
                .lock()
                .map_err(|_| refused("native editor unavailable"))?;
            owner
                .with_owned(&token, || {
                    let session = api.native_window_session(path)?;
                    session
                        .check_revision(expected_session, expected_revision)
                        .map_err(refused)?;
                    validate_locks(session, &locked_tracks)?;
                    Ok::<_, ApiError>((
                        session.path().to_owned(),
                        session.project_identity().to_owned(),
                        session.session_id(),
                        timeline(session)?,
                        api.open_projects(),
                        api.exporter(),
                    ))
                })
                .map_err(owner_error)??
        };
        Ok(Arc::new(Self {
            editor,
            owner,
            token,
            path,
            project_id,
            session_id,
            open,
            exporter,
            final_guard,
            locks: Mutex::new(TrackLocks {
                timeline,
                ids: locked_tracks,
            }),
        }))
    }

    fn session<'a>(&self, api: &'a Api, path: &str) -> Result<&'a Session, ApiError> {
        let session = api.native_window_session(path)?;
        if session.session_id() != self.session_id
            || session.project_identity() != self.project_id
            || session.path() != self.path
        {
            return Err(unavailable());
        }
        Ok(session)
    }

    fn read<T>(
        &self,
        path: &str,
        read: impl FnOnce(&Session) -> Result<T, ApiError>,
    ) -> Result<T, ApiError> {
        let api = self
            .editor
            .lock()
            .map_err(|_| refused("native editor unavailable"))?;
        self.owner
            .with_owned(&self.token, || read(self.session(&api, path)?))
            .map_err(owner_error)?
    }

    /// The registry of the real editor, to be shared by its embedded borrower.
    pub fn open_projects(&self) -> OpenProjects {
        self.open.clone()
    }

    /// The same export slot; does not authorize export through the agent.
    pub fn exporter(&self) -> Exporter {
        self.exporter.clone()
    }

    /// Read the actual bound project. Reopen, close and retirement are errors.
    pub fn current_project(&self) -> Result<CurrentProject, ApiError> {
        self.read(&self.path, |session| {
            Ok(CurrentProject {
                project_id: session.project_identity().to_owned(),
                path: session.path().to_owned(),
                session_id: session.session_id(),
                revision: session.revision(),
            })
        })
    }

    /// Synchronize the authoritative lock set from the native editor UI, not
    /// the model. Both lock update and edit use the same editor mutex.
    /// A different active timeline requires a fresh explicit lock snapshot.
    pub fn replace_locks_from_native_ui(
        &self,
        session: u64,
        revision: u64,
        ids: HashSet<String>,
    ) -> Result<(), ApiError> {
        self.read(&self.path, |current| {
            current.check_revision(session, revision).map_err(refused)?;
            validate_locks(current, &ids)?;
            let mut locks = self
                .locks
                .lock()
                .map_err(|_| refused("native track locks unavailable"))?;
            *locks = TrackLocks {
                timeline: timeline(current)?,
                ids,
            };
            Ok(())
        })
    }

    /// Check a typed actual save proof against this immutable bound session.
    /// No lock, I/O, or lookup of a newer project is needed after close.
    pub fn owns_written_save(&self, proof: &concat_host::session::WrittenProjectSave) -> bool {
        proof.path() == self.path
            && proof.project_id() == self.project_id
            && proof.session() == self.session_id
    }

    /// Check the pre-close editor identity without reentering the editor mutex.
    pub fn owns_project_session(&self, current: &CurrentProject) -> bool {
        current.path == self.path
            && current.project_id == self.project_id
            && current.session_id == self.session_id
    }

    /// Retire the exact owner generation. Does not wait or release storage;
    /// the runtime owner must prove platform destruction and drain first.
    pub fn stop(&self) {
        self.owner.request_stop();
    }
}

impl WindowLink for NativeProjectLink {
    fn live(&self) -> bool {
        self.owner.with_owned(&self.token, || ()).is_ok()
    }
    fn view(&self, path: &str) -> Result<EditorView, ApiError> {
        self.read(path, |session| Ok(concat_api::view_of(session, None)))
    }
    fn snapshot(&self, path: &str) -> Result<concat_host::session::SessionSnapshot, ApiError> {
        self.read(path, |session| Ok(session.snapshot()))
    }

    fn apply_guarded(
        &self,
        path: &str,
        expected_session: u64,
        expected_revision: u64,
        command: Command,
    ) -> Result<EditorView, ApiError> {
        // No mutex is held during real-file probes; the original permit remains
        // counted in flight. Manual editing, scrub and preview need not wait
        // for model-related file probing.
        let permit = self.owner.begin(&self.token).map_err(owner_error)?;
        let captured = {
            let api = self
                .editor
                .lock()
                .map_err(|_| refused("native editor unavailable"))?;
            permit
                .with_valid(|| {
                    let current = self.session(&api, path)?;
                    current
                        .check_revision(expected_session, expected_revision)
                        .map_err(refused)?;
                    Ok::<_, ApiError>(current.document())
                })
                .map_err(owner_error)??
        };
        let command = concat_api::wire::to_guarded_doc(&captured, &command).map_err(refused)?;
        let media = ExactMediaChecks::probe(&captured, &command, || {
            permit.with_valid(|| ()).map_err(|e| e.to_string())
        })
        .map_err(refused)?;
        // Lock editor before entering the short owner gate. Stop can revoke
        // while a queued edit waits for the editor lock; it never runs later.
        let mut api = self
            .editor
            .lock()
            .map_err(|_| refused("native editor unavailable"))?;
        permit
            .with_valid(|| {
                let current = self.session(&api, path)?;
                current
                    .check_revision(expected_session, expected_revision)
                    .map_err(refused)?;
                let locks = self
                    .locks
                    .lock()
                    .map_err(|_| refused("native track locks unavailable"))?;
                if timeline(current)? != locks.timeline {
                    return Err(refused(
                        "active timeline changed; refresh native track locks",
                    ));
                }
                // A removed locked track is harmless; a newly locked track must be
                // reflected by native UI through replace_locks_from_native_ui.
                if let Some(guard) = self.final_guard.as_ref() {
                    let project = CurrentProject {
                        project_id: current.project_identity().to_owned(),
                        path: current.path().to_owned(),
                        session_id: current.session_id(),
                        revision: current.revision(),
                    };
                    guard(&project).map_err(refused)?;
                }
                api.apply_native_window_guarded(
                    &self.path,
                    expected_session,
                    expected_revision,
                    command,
                    &locks.ids,
                    &media,
                )
            })
            .map_err(owner_error)?
    }

    fn apply(&self, _path: &str, _command: Command) -> Result<EditorView, ApiError> {
        Err(refused("only guarded native agent edits are admitted"))
    }
    fn set_video(&self, _path: &str, _video: VideoSettings) -> Result<EditorView, ApiError> {
        Err(refused(
            "unguarded native agent video changes are not admitted",
        ))
    }
    fn undo(&self, _path: &str) -> Result<EditorView, ApiError> {
        Err(refused("agent undo is not an unguarded operation"))
    }
    fn redo(&self, _path: &str) -> Result<EditorView, ApiError> {
        Err(refused("agent redo is not an unguarded operation"))
    }
    fn save(&self, _path: &str) -> Result<(), ApiError> {
        Err(refused(
            "agent save requires a revision-bound durable native save receipt",
        ))
    }
}
