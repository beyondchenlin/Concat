// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah and Concat contributors

//! The Concat API: the one dispatcher every way of driving the editor
//! without its window goes through.
//!
//! The command line, a daemon on a socket, an MCP server, a plugin: each is
//! a transport, and a transport is a loop that reads a [`Request`], hands
//! it to [`Api::dispatch`], and writes the [`Response`] back, forwarding
//! the [`Event`]s the API's jobs raise as they come. Nothing about what a
//! request *means* lives in a transport, so two of them cannot disagree,
//! and a method added here reaches all of them. What a line transport puts
//! around the three is the JSON-RPC 2.0 envelope in [`rpc`].
//!
//! The crate decides nothing about the edit either. Edits are
//! `concat_doc` commands, as [`Command`] carries them; projects, media,
//! templates, titles, cutouts and exports are `concat_host`'s. What this
//! crate owns is the choreography the window performs by hand - probe then
//! add, find masks and paint titles before rendering, save through the
//! session - stated once so a file exported here is the file the window
//! would have written.
//!
//! One [`Api`] holds one session per open project folder. It is not
//! thread-safe by design: a transport that serves several callers owns the
//! one `Api` and serialises through it, the way the window's event loop
//! does. A method that would keep everyone waiting - an export - runs as a
//! job on its own thread instead: [`Api::dispatch`] returns its name at
//! once and the job reports through the [`EventSink`] the API was made
//! with, from that thread, which is why the sink must be `Send + Sync`.

#[cfg(feature = "schema")]
mod contract;
#[cfg(test)]
mod initial_media_tests;
mod job;
pub mod message;
#[cfg(test)]
mod project_close_tests;
#[cfg(test)]
mod project_duplicate_tests;
pub mod rpc;
mod subtitle_rules;
pub mod wire;

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use base64::Engine as _;
use concat_core::Halt;
use concat_doc::commands::Command as DocCommand;
use concat_doc::model::{self as dm, ItemId, Model};
use concat_doc::{AnyId, Document};
use concat_effects::Catalogue;
use concat_effects::manifest::Kind;
use concat_export::{ExportClip, ExportRequest};
pub use concat_host::AppDirs;
use concat_host::cutout::{self, AnalyseRequest, Cutouts};
use concat_host::export::{self, Exporter};
pub use concat_host::jobs::alive;
use concat_host::preview::{FrameSpec, Monitor};
use concat_host::stabilize::{StabilizeRequest, Stabilizers};
use concat_host::templates::{self, SlotFill};
use concat_host::{ProjectInfo, Session, Titles, lock, media, projects};
pub use wire::{Command, VideoSettings};

/// Temporary rendering hints for the phone's text panel.
pub enum TextDrag {
    /// Reuse an existing painting for a size gesture.
    Resize(f64),
    /// Repaint the edited glyphs at the fitted monitor resolution.
    Repaint(u32, u32),
}

pub use message::{
    API_VERSION, ApiError, CaptionEditOp, CaptionInfo, CaptionLayoutChange, CaptionLayoutInfo,
    CaptionSegment, CaptionStyleInfo, CaptionWord, CaptionWordInfo, CaptionsEdited, ClipBounds,
    Dirs, Done, EditorView, ErrorCode, Event, ExportSpec, Fill, JobState, JobStatus, ModelInfo,
    ModelsInfo, PackageInfo, ParamInfo, PeaksInfo, Picture, Reply, Request, Response, SettingsView,
    ShapeCard, Started, VersionInfo, VoiceItem, Written,
};

/// The export sheet's middle quality, and what an export gets when the
/// caller says nothing.
const DEFAULT_CRF: u8 = 20;
/// The x264 preset every export uses unless told otherwise.
const DEFAULT_PRESET: &str = "medium";

/// What every build of the API serves, before what is decided by the
/// build or the embedder is added; see [`VersionInfo::capabilities`].
const CAPABILITIES: &[&str] = &["events", "captions", "models", "speech"];

/// The JSON Schema of [`Request`]: one alternative per method, each the
/// object its params are with `method` naming it, and every type a request
/// carries - an edit [`Command`] and all it holds - under `$defs`. The
/// descriptions are this crate's and `concat_doc`'s doc comments, so
/// what a caller is told about a field is what its maintainer wrote next
/// to it. Generated, never written by hand: a method or a command field
/// added to the types is in the schema on the next build.
#[cfg(feature = "schema")]
pub use contract::contract_schema;

/// The JSON Schema of [`Request`] alone; see [`contract_schema`] for the
/// whole contract.
#[cfg(feature = "schema")]
pub fn request_schema() -> serde_json::Value {
    serde_json::to_value(schemars::schema_for!(Request)).unwrap_or_default()
}

/// Where a job's events go. Called from the job's thread, so a transport
/// that writes them to a caller locks its writer inside.
pub type EventSink = Arc<dyn Fn(Event) + Send + Sync>;

/// The largest frame a preview or an export may ask for, a side: 8K, the
/// engine's own ceiling. A caller with the token is trusted to edit, not
/// to ask the machine for seventeen gigabytes of pixels (audit 2026-09-23,
/// #4).
pub const MAX_SIDE: u32 = concat_core::frame::MAX_SIDE;
/// The highest constant rate factor any codec here takes.
const MAX_CRF: u8 = 63;
/// The fastest frame rate an export may ask for.
const MAX_RATE: f64 = 240.0;

/// Who holds a project folder open on this machine.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Holder {
    /// The window, on screen.
    Window,
    /// The API, for a caller on a socket.
    Api,
}

impl std::fmt::Display for Holder {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Holder::Window => "the window",
            Holder::Api => "the API",
        })
    }
}

/// Why a project folder could not be claimed.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// The other side of this process has it: the window, or the API it
    /// serves.
    Here(Holder),
    /// Another process has it - a second window, `concat --mcp`, the CLI -
    /// as its lock file says.
    Elsewhere(lock::Owner),
    /// The operating-system lock could not be established safely.
    Unavailable(String),
}

impl std::fmt::Display for Refusal {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Refusal::Here(holder) => write!(f, "open in {holder}"),
            Refusal::Unavailable(why) => {
                write!(f, "unavailable because its project lock failed: {why}")
            }
            Refusal::Elsewhere(owner) => {
                let what = if owner.role == "window" {
                    "a BK CUT window"
                } else {
                    "another BK CUT process"
                };
                match owner.pid {
                    Some(pid) => write!(f, "open in {what} (process {pid})"),
                    None => write!(f, "open in {what}"),
                }
            }
        }
    }
}

/// One claimed folder: who has it in this process, and the lock that
/// keeps every other process off it.
struct Claim {
    holder: Holder,
    /// Every writable claim owns a real operating-system lock.
    _lock: lock::ProjectLock,
}

/// The project folders open on this machine and who has each, shared
/// between a window and the API it embeds, so neither opens a folder the
/// other is editing and saves over its work (audit 2026-09-23, #5). Cheap
/// to clone; every clone is the same register.
///
/// Each claimed folder is also locked against every other process
/// ([`lock::ProjectLock`]): a second window, `concat --mcp` working on its
/// own, the CLI. The lock goes with the claim, and with the process if it
/// dies, so a crash leaves a folder the next opener takes over.
#[derive(Clone, Default)]
pub struct OpenProjects(Arc<Mutex<BTreeMap<String, Claim>>>);

impl OpenProjects {
    /// Claims `path` for `holder`. Refused, naming who has it, when the
    /// other side of this process does or another process does; claiming
    /// again what one already holds is fine.
    pub fn claim(&self, path: &str, holder: Holder) -> Result<(), Refusal> {
        let key = key_of(path);
        let mut open = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        match open.get(&key) {
            Some(claim) if claim.holder != holder => Err(Refusal::Here(claim.holder)),
            Some(_) => Ok(()),
            None => {
                let role = match holder {
                    Holder::Window => "window",
                    Holder::Api => "api",
                };
                let lock = match lock::ProjectLock::acquire(Path::new(path), role) {
                    Ok(lock) => lock,
                    Err(lock::LockError::Held(owner)) => return Err(Refusal::Elsewhere(owner)),
                    Err(lock::LockError::Io(why)) => return Err(Refusal::Unavailable(why)),
                };
                open.insert(
                    key,
                    Claim {
                        holder,
                        _lock: lock,
                    },
                );
                Ok(())
            }
        }
    }

    /// Gives `path` back, whoever had it.
    pub fn release(&self, path: &str) {
        let key = key_of(path);
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .remove(&key);
    }

    /// Who has `path` open, if anyone.
    pub fn holder(&self, path: &str) -> Option<Holder> {
        let key = key_of(path);
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(&key)
            .map(|claim| claim.holder)
    }
}

/// The way to the project open in the window, for a window that lets
/// scripts edit it ("live mode", #337).
///
/// A request naming that project is not refused but run against the
/// window's own session, on the window's thread: the edit lands on screen
/// and in the window's undo history, one step a call. What a request means
/// stays here; the window only lends its session. Every method names the
/// project it was asked about, and answers [`ErrorCode::NotOpen`] when, by
/// the time the window gets to it, the window has moved on to another
/// project or the switch has been turned off.
///
/// The methods block until the window has answered, so they are called
/// from the API's thread and never from the window's.
pub trait WindowLink: Send + Sync {
    /// Whether the window lets scripts edit its project just now - the
    /// switch on its Automation page.
    fn live(&self) -> bool;

    /// The window's session as it stands.
    fn view(&self, path: &str) -> Result<EditorView, ApiError>;

    /// A copy of the window's session to read or render from; see
    /// [`Session::snapshot`].
    fn snapshot(&self, path: &str) -> Result<concat_host::session::SessionSnapshot, ApiError>;

    /// Applies one edit, as one undo step.
    fn apply(&self, path: &str, command: Command) -> Result<EditorView, ApiError>;

    /// A version-bound edit for an embedded agent. A window must opt in to
    /// this guarded path; the legacy script path is never its fallback.
    fn apply_guarded(
        &self,
        _path: &str,
        _expected_session: u64,
        _expected_revision: u64,
        _command: Command,
    ) -> Result<EditorView, ApiError> {
        Err(ApiError::new(
            ErrorCode::Refused,
            "guarded edits are not enabled in this window",
        ))
    }

    /// Sets the frame and rate of the timeline on screen, as an edit.
    fn set_video(&self, path: &str, video: VideoSettings) -> Result<EditorView, ApiError>;

    /// Steps the window's history back one edit.
    fn undo(&self, path: &str) -> Result<EditorView, ApiError>;

    /// Steps the window's history forward one edit.
    fn redo(&self, path: &str) -> Result<EditorView, ApiError>;

    /// Saves the project as the window's own save does.
    fn save(&self, path: &str) -> Result<(), ApiError>;
}

/// Committed picture used for non-destructive, unkeyed effect knob previews.
pub struct EffectPreview {
    session: u64,
    revision: u64,
    slots: BTreeMap<ItemId, usize>,
    clips: Arc<Vec<ExportClip>>,
}

impl EffectPreview {
    /// The exact committed picture, shared with the renderer.
    pub fn clips(&self) -> Arc<Vec<ExportClip>> {
        Arc::clone(&self.clips)
    }

    /// Only scalar changes to an existing chain can reuse the picture.
    /// Other patches, keyframes and stale sessions take the normal edit path.
    pub fn adjusting(&self, session: &Session, command: &Command) -> Option<Vec<ExportClip>> {
        session.check_revision(self.session, self.revision).ok()?;
        let Command::UpdateClip { clip_id, patch } = command else {
            return None;
        };
        let slot = *self.slots.get(&clip_id.parse::<ItemId>().ok()?)?;
        let mut rest = patch.clone();
        let links = rest.video_effects.take()?;
        let original = &self.clips[slot].effects;
        if rest != wire::ClipPatch::default() || original.len() != links.len() {
            return None;
        }
        for (old, new) in original.iter().zip(&links) {
            if old.id != new.id
                || old.enabled != new.enabled
                || !old.keys.is_empty()
                || !new.keys.is_empty()
                || new.params.values().any(|number| !number.is_finite())
            {
                return None;
            }
        }
        let mut clips = self.clips.as_ref().clone();
        for (effect, link) in clips[slot].effects.iter_mut().zip(links) {
            effect.params = link.params;
        }
        Some(clips)
    }
}

/// The dispatcher: the open sessions and the services behind them.
pub struct Api {
    dirs: AppDirs,
    /// Open projects by canonical folder path.
    sessions: BTreeMap<String, Session>,
    /// The native phone owns its actual on-screen sessions through this API.
    session_holder: Holder,
    /// Where this API may write: a created project, an instantiated
    /// template, an export or a preview file lands under one of these.
    /// Empty means anywhere, for the process's own owner at a terminal.
    roots: Vec<PathBuf>,
    /// Which project folders are open on this machine, across this API
    /// and a window it is embedded in.
    open: OpenProjects,
    titles: Titles,
    cutouts: Arc<Cutouts>,
    stabilizers: Arc<Stabilizers>,
    monitor: Monitor,
    exporter: Exporter,
    events: EventSink,
    jobs: Jobs,
    /// Every job's last known state and each running one's stop flag, fed
    /// by the events on their way to `events`.
    book: Arc<job::Book>,
    /// [`VersionInfo::capabilities`], in the order they were added.
    capabilities: Vec<String>,
    /// The window this API is embedded in, when it lends its project.
    window: Option<Arc<dyn WindowLink>>,
    /// The speech model, kept loaded between transcriptions.
    transcriber: Arc<concat_speech::Transcriber>,
    /// The reading-aloud model, kept loaded between readings.
    speech: Arc<concat_speech::Speech>,
    /// The one-at-a-time slot reversed copies are written through.
    reversers: Arc<concat_host::Reversers>,
}

/// A way to stop the jobs of one [`Api`] from any thread, without waiting
/// for its thread to be free: what a server that is shutting down calls
/// before it waits for that thread. Cheap to clone.
#[derive(Clone)]
pub struct Stopper {
    book: Arc<job::Book>,
    cutouts: Arc<Cutouts>,
}

impl Stopper {
    /// How many jobs this API started are running now: what a stop would
    /// cancel, for a front end that asks before it stops them.
    pub fn running(&self) -> usize {
        self.book.running()
    }

    /// Asks every job this API started to stop at its next frame - its
    /// own and no other, even where the export slot is shared with a
    /// window. Each then ends with [`ErrorCode::Cancelled`]. How many
    /// were running.
    pub fn cancel_all(&self) -> usize {
        let running = self.book.cancel_all();
        if running > 0 {
            // A job still finding masks is in the analysis, not the
            // render; the analysis is this API's own.
            self.cutouts.cancel();
        }
        running
    }
}

impl Api {
    /// An API over this machine's app directories, reporting its jobs
    /// through `events`.
    pub fn new(events: EventSink) -> Result<Api, String> {
        Ok(Api::with_dirs(AppDirs::locate()?, events))
    }

    /// An API over the given directories: a test's scratch, or an embedder
    /// with a home of its own.
    pub fn with_dirs(dirs: AppDirs, events: EventSink) -> Api {
        let book = Arc::new(job::Book::default());
        let events: EventSink = {
            let book = Arc::clone(&book);
            Arc::new(move |event: Event| {
                book.record(&event);
                events(event);
            })
        };
        Api {
            book,
            titles: Titles::new(&dirs),
            cutouts: Arc::new(Cutouts::new(&dirs.data)),
            stabilizers: Arc::new(Stabilizers::new()),
            monitor: Monitor::new(),
            exporter: Exporter::new(),
            sessions: BTreeMap::new(),
            session_holder: Holder::Api,
            roots: Vec::new(),
            open: OpenProjects::default(),
            events,
            jobs: Jobs::default(),
            dirs,
            capabilities: CAPABILITIES.iter().map(|name| (*name).to_owned()).collect(),
            window: None,
            transcriber: Arc::new(concat_speech::Transcriber::new()),
            speech: Arc::new(concat_speech::Speech::new()),
            reversers: Arc::new(concat_host::Reversers::new()),
        }
    }

    /// Construct the actual on-screen native editor, not a model-facing API.
    /// Use once per native application process; its preview and manual edits
    /// continue to use the same sessions and history as before.
    pub fn for_native_window(dirs: AppDirs, events: EventSink) -> Api {
        let mut api = Self::with_dirs(dirs, events);
        api.session_holder = Holder::Window;
        api
    }

    /// The register that a separately authorized native agent must share.
    pub fn open_projects(&self) -> OpenProjects {
        self.open.clone()
    }

    /// The directories this API works under.
    pub fn dirs(&self) -> &AppDirs {
        &self.dirs
    }

    /// Adds a name to [`VersionInfo::capabilities`]: what the transport
    /// or embedder around this API serves that the API cannot know of
    /// itself, such as the sockets it is listening on. A name already
    /// there is not repeated.
    pub fn add_capability(&mut self, name: &str) {
        if !self.capabilities.iter().any(|known| known == name) {
            self.capabilities.push(name.to_owned());
        }
    }

    /// What stops this API's jobs from another thread; see [`Stopper`].
    pub fn stopper(&self) -> Stopper {
        Stopper {
            book: Arc::clone(&self.book),
            cutouts: Arc::clone(&self.cutouts),
        }
    }

    /// [`Request::ExportStatus`].
    pub fn job_status(&mut self, job: &str) -> Result<JobStatus, ApiError> {
        self.jobs.reap(&self.book);
        self.book.status(job).ok_or_else(|| {
            ApiError::new(
                ErrorCode::NotFound,
                format!("no job {job}: it never ran, or ended long ago"),
            )
        })
    }

    /// The export slot, for an embedder that shares it with a window.
    pub fn exporter(&self) -> Exporter {
        self.exporter.clone()
    }

    /// Takes an embedder's export slot in place of its own, so "one export
    /// at a time" holds across a window and this API together.
    pub fn share_exporter(&mut self, exporter: Exporter) {
        self.exporter = exporter;
    }

    /// Takes an embedder's register of open projects in place of its own,
    /// so a folder the window has open is refused here, and the other way
    /// round.
    pub fn share_open_projects(&mut self, open: OpenProjects) {
        self.open = open;
    }

    /// Takes the way to the window's open project: a request naming it is
    /// run there while [`WindowLink::live`] says so, and refused as before
    /// while it does not. Pairs with [`Api::share_open_projects`], whose
    /// register says which project that is.
    pub fn share_window(&mut self, window: Arc<dyn WindowLink>) {
        self.window = Some(window);
        self.add_capability("project.live");
    }

    /// The window, when `path` is the project it has open and lets
    /// scripts edit. A project of the API's own is never the window's.
    fn live(&self, path: &str) -> Option<Arc<dyn WindowLink>> {
        let window = self.window.as_ref()?;
        if self.sessions.contains_key(&key_of(path))
            || self.open.holder(path) != Some(Holder::Window)
            || !window.live()
        {
            return None;
        }
        Some(Arc::clone(window))
    }

    /// Confines every write to `roots`: from here on a created project, an
    /// instantiated template, an export and a preview file must land under
    /// one of them, and any other path is `refused`. Reads - a probe, a
    /// project opened by path - are not confined. An empty list confines
    /// nothing, which is right for the process's own owner at a terminal
    /// and wrong for a socket.
    pub fn restrict_writes_to(&mut self, roots: Vec<PathBuf>) {
        self.roots = roots
            .into_iter()
            .map(|root| root.canonicalize().unwrap_or(root))
            .collect();
    }

    /// The roots writes are confined to; empty when they are not.
    pub fn roots(&self) -> &[PathBuf] {
        &self.roots
    }

    /// `path` as somewhere this API may write, or why not.
    fn writable(&self, path: &str) -> Result<(), ApiError> {
        if self.roots.is_empty() {
            return Ok(());
        }
        let outside = || {
            let roots = self
                .roots
                .iter()
                .map(|root| root.display().to_string())
                .collect::<Vec<_>>()
                .join(", ");
            ApiError::new(
                ErrorCode::Refused,
                format!("{path} is outside where this API writes ({roots})"),
            )
        };
        let given = Path::new(path);
        // A `..` past the part of the path that exists cannot be resolved
        // and would walk out of a root on paper while staying under it in
        // this check; there is no reason a caller needs one.
        if given
            .components()
            .any(|part| matches!(part, std::path::Component::ParentDir))
        {
            return Err(outside());
        }
        let target = resolved(given);
        if self.roots.iter().any(|root| target.starts_with(root)) {
            Ok(())
        } else {
            Err(outside())
        }
    }

    /// How many jobs are still running.
    pub fn running(&mut self) -> usize {
        self.jobs.reap(&self.book);
        self.jobs.running.len()
    }

    /// Waits for every running job to end. A transport calls this before
    /// it exits, so an export begun on its last line still finishes.
    pub fn finish(&mut self) {
        self.jobs.finish();
    }

    /// Runs one request. The response is what the request is worth; a job
    /// it begins reports through the sink from then on.
    pub fn dispatch(&mut self, request: Request) -> Response {
        self.jobs.reap(&self.book);
        self.run(request).into()
    }

    /// Rust-only entry for the on-screen native editor. The same save/close
    /// transaction produces the existing reply and its actual written proof.
    /// Headless API callers and borrowed windows cannot mint this proof.
    pub fn dispatch_with_native_save(
        &mut self,
        request: Request,
    ) -> (Response, Option<concat_host::session::WrittenProjectSave>) {
        if self.session_holder != Holder::Window {
            return (self.dispatch(request), None);
        }
        self.jobs.reap(&self.book);
        let saved = match request {
            Request::ProjectSave { path, name } => self.save_with_receipt(&path, name.as_deref()),
            Request::ProjectClose { path, save } => self.close_with_receipt(&path, save),
            other => return (self.run(other).into(), None),
        };
        match saved {
            Ok(receipt) => (Ok(Reply::Done(Done {})).into(), receipt),
            Err(error) => (Err(error).into(), None),
        }
    }

    fn run(&mut self, request: Request) -> Result<Reply, ApiError> {
        let view = |view: EditorView| Ok(Reply::View(Box::new(view)));
        match request {
            Request::Version => Ok(Reply::Version(self.version())),
            Request::ProjectCreate {
                location,
                name,
                video,
            } => view(self.create(&location, &name, video.unwrap_or_default())?),
            Request::ProjectDuplicate { path, name } => {
                Ok(Reply::Project(self.duplicate(&path, &name)?))
            }
            Request::ProjectOpen { path } => view(self.open(&path)?),
            Request::ProjectClose { path, save } => {
                self.close(&path, save)?;
                Ok(Reply::Done(Done {}))
            }
            Request::ProjectList => Ok(Reply::Projects(self.recents())),
            Request::ProjectGet { path } => view(self.view_of(&path)?),
            Request::ProjectDocument { path } => Ok(Reply::Document(document_json(
                &self.session(&path)?.document(),
            ))),
            Request::ProjectSave { path, name } => {
                self.save(&path, name.as_deref())?;
                Ok(Reply::Done(Done {}))
            }
            Request::ProjectSetVideo { path, video } => view(self.set_video(&path, video)?),
            Request::EditApply { path, command } => view(self.apply(&path, *command)?),
            Request::EditApplyGuarded {
                path,
                expected_session,
                expected_revision,
                command,
            } => {
                self.writable(&path)?;
                let window = self.live(&path).ok_or_else(|| {
                    ApiError::new(
                        ErrorCode::Refused,
                        "guarded edits require the current native window",
                    )
                })?;
                view(window.apply_guarded(&path, expected_session, expected_revision, *command)?)
            }
            Request::EditUndo { path } => view(self.undo(&path)?),
            Request::EditRedo { path } => view(self.redo(&path)?),
            Request::MediaProbe { path } => {
                Ok(Reply::Media(media::probe(&path).map_err(ApiError::failed)?))
            }
            Request::MediaImport { path, file } => view(self.import(&path, &file)?),
            Request::CatalogueList { kind } => Ok(Reply::Packages(catalogue(kind.as_deref())?)),
            Request::TemplateList => Ok(Reply::Templates(templates::list(&self.dirs.config))),
            Request::ShapesList => Ok(Reply::Shapes(shape_cards())),
            Request::ClipsBounds { path } => Ok(Reply::Bounds(self.bounds(&path)?)),
            Request::ProjectCover {
                path,
                output,
                width,
                height,
            } => Ok(Reply::Written(self.cover(
                &path,
                &output,
                width.zip(height),
            )?)),
            Request::TemplateInstantiate {
                template,
                location,
                name,
                fills,
            } => view(self.instantiate(&template, &location, &name, fills)?),
            Request::TemplateSave { path, name, slots } => Ok(Reply::Template(
                self.save_template_with_slots(&path, &name, slots.as_deref())?,
            )),
            Request::ExportRun { path, spec } => Ok(Reply::Started(self.export(&path, &spec)?)),
            Request::CaptionsTranscribe {
                path,
                clip_id,
                model,
                language,
            } => Ok(Reply::Started(
                self.transcribe(&path, &clip_id, model, language)?,
            )),
            Request::CaptionsPlace {
                replacements,
                path,
                clip_id,
                segments,
                placement,
                size,
                auto_layout,
                style,
                layout,
            } => view(self.place_captions(
                &path,
                &clip_id,
                &segments,
                CaptionLayout {
                    replacements: &replacements,
                    placement: placement.as_deref(),
                    size: size.as_deref(),
                    style: style.as_deref(),
                    layout,
                },
                auto_layout,
            )?),
            Request::CaptionsStyles { language } => Ok(Reply::CaptionStyles(
                self.caption_styles(language.as_deref().unwrap_or("en")),
            )),
            Request::CaptionsImport {
                replacements,
                path,
                file,
                placement,
                size,
            } => view(self.import_captions(
                &path,
                &file,
                placement.as_deref(),
                size.as_deref(),
                &replacements,
            )?),
            Request::CaptionsList { path, lane_id } => Ok(Reply::Captions(
                self.list_captions(&path, lane_id.as_deref())?,
            )),
            Request::CaptionsEdit { path, edits } => Ok(Reply::CaptionsEdited(Box::new(
                self.edit_captions(&path, &edits)?,
            ))),
            Request::CaptionsCancel { job } => {
                self.cancel_transcription(&job)?;
                Ok(Reply::Done(Done {}))
            }
            Request::ModelsList => Ok(Reply::Models(self.models()?)),
            Request::MediaFilmstrip {
                file,
                from,
                to,
                count,
                height,
            } => Ok(Reply::Picture(filmstrip(
                &file, from, to, count, height, false,
            )?)),
            Request::MediaPeaks {
                path,
                file,
                stream,
                per_second,
            } => {
                let project = match path.as_deref() {
                    Some(path) => Some(self.session(path)?.path().to_owned()),
                    None => None,
                };
                Ok(Reply::Peaks(peaks(
                    &file,
                    stream,
                    project.as_deref(),
                    per_second,
                )?))
            }
            Request::ModelsDownload { kind, id } => {
                Ok(Reply::Started(self.download_model(&kind, id)?))
            }
            Request::ModelsDelete { kind, id } => {
                self.delete_model(&kind, &id)?;
                Ok(Reply::Done(Done {}))
            }
            Request::SpeechSpeak {
                path,
                text,
                model,
                voice,
                speed,
            } => Ok(Reply::Started(
                self.speak(&path, text, model, voice, speed)?,
            )),
            Request::SpeechCancel { job } => {
                self.cancel_reading(&job)?;
                Ok(Reply::Done(Done {}))
            }
            Request::ClipsFreeze {
                path,
                clip_id,
                time,
                duration,
            } => view(self.freeze(&path, &clip_id, time, duration)?),
            Request::ClipsReplace {
                path,
                clip_id,
                file,
                ripple,
            } => view(self.replace(&path, &clip_id, &file, ripple)?),
            Request::ClipsReverse { path, clip_id } => {
                Ok(Reply::Started(self.reverse(&path, &clip_id)?))
            }
            Request::ClipsUseReversed {
                path,
                clip_id,
                file,
                source_start,
                covered,
            } => view(self.use_reversed(&path, &clip_id, &file, source_start, covered)?),
            Request::ReverseCancel { job } => {
                self.cancel_reverse(&job)?;
                Ok(Reply::Done(Done {}))
            }
            Request::ExportCancel { job } => {
                self.cancel(&job)?;
                Ok(Reply::Done(Done {}))
            }
            Request::ExportStatus { job } => Ok(Reply::Job(self.job_status(&job)?)),
            Request::PreviewFrame {
                path,
                time,
                output,
                width,
                height,
            } => {
                let size = width.zip(height);
                match output {
                    Some(output) => Ok(Reply::Written(self.frame(&path, time, &output, size)?)),
                    None => Ok(Reply::Picture(self.picture(&path, time, size)?)),
                }
            }
        }
    }

    /// [`Request::Version`].
    pub fn version(&self) -> VersionInfo {
        VersionInfo {
            api_version: API_VERSION.to_owned(),
            concat: env!("CARGO_PKG_VERSION").to_owned(),
            dirs: Dirs::from(&self.dirs),
            capabilities: {
                let mut capabilities = self.capabilities.clone();
                if self.monitor.has_gpu() {
                    capabilities.push("gpu".to_owned());
                }
                capabilities
            },
        }
    }

    /// [`Request::ProjectCreate`]: the folder, its manifest, and a session
    /// on it, remembered in recents like a project the window made.
    pub fn create(
        &mut self,
        location: &str,
        name: &str,
        video: VideoSettings,
    ) -> Result<EditorView, ApiError> {
        self.writable(location)?;
        let frame = video.doc().map_err(ApiError::invalid)?;
        let info = projects::create(
            location,
            name,
            video.width,
            video.height,
            video.rate_num,
            video.rate_den,
            video.canvas_rgba().map_err(ApiError::invalid)?,
        )
        .map_err(ApiError::failed)?;
        let path = info.path.clone();
        let mut view = self.adopt(info)?;
        // The colour the timeline is output in is the document's, not the
        // manifest's.
        if frame.color != dm::ColorSpace::Sdr
            && let Some(sequence) = self.session(&path)?.showing()
        {
            view = self.apply_doc(&path, DocCommand::SetTimelineVideo { sequence, frame })?;
        }
        view.created_path = Some(path);
        Ok(view)
    }

    /// A complete saved copy with a fresh native identity, published without
    /// opening or saving either project. The source must be closed.
    pub fn duplicate(&mut self, path: &str, name: &str) -> Result<ProjectInfo, ApiError> {
        if self.open.holder(path).is_some() || self.sessions.contains_key(&key_of(path)) {
            return Err(ApiError::new(
                ErrorCode::Refused,
                "close the source project before duplicating it",
            ));
        }
        let source =
            std::fs::canonicalize(path).map_err(|error| ApiError::failed(error.to_string()))?;
        let parent = source
            .parent()
            .ok_or_else(|| ApiError::invalid("cannot copy a filesystem root"))?;
        let destination = parent.join(projects::folder_name(name));
        self.writable(&destination.to_string_lossy())?;
        let info = projects::duplicate(path, name).map_err(ApiError::failed)?;
        // Publication has succeeded. A recents-file failure must not delete
        // the complete copy or turn success into an ambiguous failed copy.
        let _ = projects::remember(&self.dirs.config, &info);
        Ok(info)
    }

    /// Native picker creation; not exposed as a Request or model command.
    /// Once published, a complete project is preserved even if adoption fails.
    pub fn create_native_from_media(
        &mut self,
        location: &str,
        name: &str,
        frame: concat_doc::model::Frame,
        match_media: bool,
        items: Vec<concat_doc::model::Media>,
    ) -> Result<(String, EditorView), ApiError> {
        if self.session_holder != Holder::Window || self.window.is_some() {
            return Err(ApiError::new(ErrorCode::Refused, "native picker required"));
        }
        self.writable(location)?;
        let prepared =
            concat_host::session::PreparedInitialProject::prepare(name, frame, match_media, items)
                .map_err(ApiError::failed)?;
        let info = prepared.publish(location).map_err(ApiError::failed)?;
        let path = info.path.clone();
        let _ = projects::remember(&self.dirs.config, &info);
        let view = self.adopt_with(info, |info| prepared.open(info))?;
        Ok((path, view))
    }

    /// [`Request::ProjectOpen`].
    pub fn open(&mut self, path: &str) -> Result<EditorView, ApiError> {
        let key = key_of(path);
        if let Some(session) = self.sessions.get(&key) {
            return Ok(view_of(session, None));
        }
        // The window's, lent: nothing to claim, the window keeps it.
        if let Some(window) = self.live(path) {
            return window.view(path);
        }
        let info = projects::open(path).map_err(ApiError::failed)?;
        self.adopt(info)
    }

    /// Opens a session on a project the host just described and puts it at
    /// the front of the recents list.
    fn adopt(&mut self, info: ProjectInfo) -> Result<EditorView, ApiError> {
        self.adopt_with(info, Session::open_info)
    }

    fn adopt_with(
        &mut self,
        info: ProjectInfo,
        open: impl FnOnce(&ProjectInfo) -> Result<Session, String>,
    ) -> Result<EditorView, ApiError> {
        if let Err(refusal) = self.open.claim(&info.path, self.session_holder) {
            // A window holding it is the case an agent meets: say how to
            // go through that window instead of around it.
            let how = match &refusal {
                Refusal::Elsewhere(owner) if owner.role == "window" => {
                    ". To work on it from an agent, turn on Settings > Automation in that window, with \"Let scripts edit the project that's open\", and run the agent with `concat --mcp window`"
                }
                Refusal::Elsewhere(_) => ". Close it there first",
                Refusal::Here(Holder::Window) if self.window.is_some() => {
                    ". To let a script edit it, turn on \"Let scripts edit the project that's open\" in Settings > Automation"
                }
                Refusal::Here(_) => "",
                Refusal::Unavailable(_) => {
                    ". Resolve the lock-file error before opening this project"
                }
            };
            return Err(ApiError::new(
                ErrorCode::Refused,
                format!("{} is {refusal}{how}", info.path),
            ));
        }
        let session = match open(&info) {
            Ok(session) => session,
            Err(error) => {
                self.open.release(&info.path);
                return Err(ApiError::failed(error));
            }
        };
        // Recents are a convenience for the launch screen; a machine whose
        // config folder cannot be written still edits.
        let _ = projects::remember(&self.dirs.config, &info);
        let view = view_of(&session, None);
        self.sessions.insert(key_of(&info.path), session);
        Ok(view)
    }

    /// Close an open project, with the original wire-compatible result.
    pub fn close(&mut self, path: &str, save: bool) -> Result<(), ApiError> {
        self.close_with_receipt(path, save).map(|_| ())
    }

    fn close_with_receipt(
        &mut self,
        path: &str,
        save: bool,
    ) -> Result<Option<concat_host::session::WrittenProjectSave>, ApiError> {
        if self.live(path).is_some() {
            return Err(ApiError::new(
                ErrorCode::Refused,
                format!(
                    "{path} is open in the window, which keeps it and saves it as it goes: leave it open, or close it there"
                ),
            ));
        }
        let receipt = if save {
            self.save_with_receipt(path, None)?
        } else {
            None
        };
        let closed = self
            .sessions
            .remove(&key_of(path))
            .map(drop)
            .ok_or_else(|| not_open(path));
        if closed.is_ok() {
            if save {
                // A history write failure must not turn a committed close into
                // a failed close (the session is no longer available).
                let _ = projects::refresh_recent(&self.dirs.config, path);
            }
            self.open.release(path);
        }
        closed.map(|()| receipt)
    }

    /// The graphics adapter `preview.frame` draws on, as its back end and
    /// its name, or None when it draws on the processor.
    pub fn adapter(&self) -> Option<(String, String)> {
        self.monitor.adapter()
    }

    /// [`Request::ProjectList`].
    pub fn recents(&self) -> Vec<ProjectInfo> {
        projects::list(&self.dirs.config)
    }

    /// [`Request::ProjectSave`].
    pub fn save(&mut self, path: &str, name: Option<&str>) -> Result<(), ApiError> {
        self.save_with_receipt(path, name).map(|_| ())
    }

    fn save_with_receipt(
        &mut self,
        path: &str,
        name: Option<&str>,
    ) -> Result<Option<concat_host::session::WrittenProjectSave>, ApiError> {
        self.writable(path)?;
        let renames = name.is_some_and(|name| !name.trim().is_empty());
        match self.live(path) {
            // A rename moves the window's title and its recents; that is
            // the window's to do.
            Some(_) if renames => Err(ApiError::new(
                ErrorCode::Refused,
                format!("{path} is open in the window: rename it there"),
            )),
            Some(window) => window.save(path).map(|()| None),
            None if self.session_holder == Holder::Window => self
                .session_mut(path)?
                .save_with_receipt(name)
                .map_err(ApiError::failed),
            None => self
                .session_mut(path)?
                .save(name)
                .map(|()| None)
                .map_err(ApiError::failed),
        }
    }

    /// [`Request::ProjectSetVideo`].
    pub fn set_video(&mut self, path: &str, video: VideoSettings) -> Result<EditorView, ApiError> {
        self.writable(path)?;
        match self.live(path) {
            Some(window) => window.set_video(path, video),
            None => {
                self.owned_writable(path)?;
                let frame = video.doc().map_err(ApiError::invalid)?;
                let sequence = self
                    .open_session(path)?
                    .document()
                    .view
                    .showing
                    .ok_or_else(|| refused("There is no timeline open".to_owned()))?;
                self.apply_doc(path, DocCommand::SetTimelineVideo { sequence, frame })
            }
        }
    }

    /// [`Request::EditApply`].
    pub fn apply(&mut self, path: &str, command: Command) -> Result<EditorView, ApiError> {
        self.writable(path)?;
        match self.live(path) {
            Some(window) => window.apply(path, command),
            None => {
                self.owned_writable(path)?;
                let document = self.open_session(path)?.document();
                let command = owned_command(&document, &command)?;
                self.apply_doc(path, command)
            }
        }
    }

    /// [`Request::EditUndo`].
    pub fn undo(&mut self, path: &str) -> Result<EditorView, ApiError> {
        self.writable(path)?;
        match self.live(path) {
            Some(window) => window.undo(path),
            None => {
                self.owned_writable(path)?;
                let session = self.session_mut(path)?;
                session.undo();
                Ok(view_of(session, None))
            }
        }
    }

    /// [`Request::EditRedo`].
    pub fn redo(&mut self, path: &str) -> Result<EditorView, ApiError> {
        self.writable(path)?;
        match self.live(path) {
            Some(window) => window.redo(path),
            None => {
                self.owned_writable(path)?;
                let session = self.session_mut(path)?;
                session.redo();
                Ok(view_of(session, None))
            }
        }
    }

    /// Applies one of the document's own commands.
    pub fn apply_doc(&mut self, path: &str, command: DocCommand) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        let session = self.session_mut(path)?;
        let change = session.apply(&command).map_err(refused)?;
        Ok(view_of(session, change.applied.created))
    }

    /// Probes `file` and adds it to the bin of the project at `path`.
    pub fn import(&mut self, path: &str, file: &str) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        let media = media::probe(file).map_err(ApiError::failed)?.to_new_media();
        self.apply_doc(path, DocCommand::AddMedia { media })
    }

    /// [`Request::TemplateInstantiate`].
    pub fn instantiate(
        &mut self,
        template: &str,
        location: &str,
        name: &str,
        fills: Vec<Fill>,
    ) -> Result<EditorView, ApiError> {
        self.writable(location)?;
        // Every file is probed before anything is made, so a bad path
        // refuses the whole request rather than leaving a folder behind.
        let fills = fills
            .into_iter()
            .map(|fill| {
                Ok(SlotFill {
                    media_id: fill.media_id.parse().map_err(|error| {
                        ApiError::invalid(format!("{:?} is no file's id: {error}", fill.media_id))
                    })?,
                    item: media::probe(&fill.file)
                        .map_err(ApiError::failed)?
                        .to_new_media(),
                })
            })
            .collect::<Result<Vec<SlotFill>, ApiError>>()?;
        let info =
            templates::instantiate(template, location, name, fills).map_err(ApiError::failed)?;
        let path = info.path.clone();
        let mut view = self.adopt(info)?;
        view.created_path = Some(path);
        Ok(view)
    }

    /// [`Request::TemplateSave`].
    pub fn save_template(
        &mut self,
        path: &str,
        name: &str,
    ) -> Result<concat_host::templates::TemplateInfo, ApiError> {
        self.save_template_with_slots(path, name, None)
    }

    /// Saves a reusable copy without changing the open project or its history.
    pub fn save_template_with_slots(
        &mut self,
        path: &str,
        name: &str,
        slots: Option<&[String]>,
    ) -> Result<concat_host::templates::TemplateInfo, ApiError> {
        let session = self.session(path)?;
        templates::save_with_slots(
            &self.dirs.config,
            &session.document(),
            &session.frame(),
            session.path(),
            name,
            slots,
        )
        .map_err(ApiError::failed)
    }

    /// [`Request::ExportRun`]: what the window's Export sheet does, in its
    /// order, on a thread of its own. Masks first, because the frame loop
    /// reads whatever is in the project's cache and draws the picture as
    /// shot where there is none; then the render, with the titles already
    /// painted here and rejoining the clip list as stills.
    pub fn export(&mut self, path: &str, spec: &ExportSpec) -> Result<Started, ApiError> {
        self.writable(&spec.output)?;
        let session = self.session(path)?;
        let document = session.document();
        if document.showing_end().display_seconds() <= 0.0 {
            return Err(ApiError::new(
                ErrorCode::Refused,
                "There is nothing on the timeline to export",
            ));
        }
        let frame = session.frame();
        let (width, height) = checked_size(
            spec.width.unwrap_or(frame.width.get()),
            spec.height.unwrap_or(frame.height.get()),
        )?;
        if let Some(crf) = spec.crf
            && crf > MAX_CRF
        {
            return Err(ApiError::invalid(format!("crf {crf} is over {MAX_CRF}")));
        }
        let rate_num = spec.rate_num.unwrap_or(i64::from(frame.rate.num()));
        let rate_den = spec.rate_den.unwrap_or(i64::from(frame.rate.den()));
        checked_rate(rate_num, rate_den)?;
        let hdr = frame.color != dm::ColorSpace::Sdr && spec.hdr.unwrap_or(true);
        let codec = match spec.codec.as_deref() {
            None if hdr => export::VideoCodec::Hevc,
            None => export::VideoCodec::H264,
            Some(name) => export::VideoCodec::parse(name).ok_or_else(|| {
                ApiError::invalid(format!(
                    "unknown codec {name:?}: h264, hevc, av1, prores-4444 or vp9-alpha"
                ))
            })?,
        };
        if hdr && codec == export::VideoCodec::H264 {
            return Err(ApiError::invalid(
                "H.264 does not carry HDR: hevc or av1, or hdr false for SDR".to_owned(),
            ));
        }
        let color_range = match spec.color_range.as_deref() {
            None => export::ColorRange::Limited,
            Some(name) => export::ColorRange::parse(name).ok_or_else(|| {
                ApiError::invalid(format!("unknown colour range {name:?}: limited or full"))
            })?,
        };
        let host_spec = export::ExportSpec {
            output: spec.output.clone(),
            crf: spec.crf.unwrap_or(DEFAULT_CRF),
            preset: spec
                .preset
                .clone()
                .unwrap_or_else(|| DEFAULT_PRESET.to_owned()),
            codec,
            ten_bit: spec.ten_bit.unwrap_or(false),
            rate_mode: export::RateMode::Vbr,
            bitrate_kbps: 0,
            color_range,
            hdr,
        };

        let project_path = session.path().to_owned();
        let project_dir = PathBuf::from(&project_path);
        let masks: Vec<(String, AnalyseRequest)> = Cutouts::requests(&document, &project_dir)
            .into_iter()
            .filter(|(_, request)| Cutouts::outstanding(request) != 0)
            .collect();
        let steadies: Vec<(String, StabilizeRequest)> =
            Stabilizers::requests(&document, &project_dir)
                .into_iter()
                .filter(|(_, request)| !Stabilizers::outstanding(request).is_empty())
                .collect();
        // In a worker where this program serves them, as the window's own
        // exports are: a crash there is an `export.failed` for the caller,
        // not this process gone (#762). The worker paints the titles.
        let render = match concat_host::export_apart::program() {
            Some(_) => Render::Apart(Box::new(
                concat_host::export_apart::Order::new(
                    &document,
                    project_dir.clone(),
                    &host_spec,
                    width,
                    height,
                    rate_num,
                    rate_den,
                )
                .with_dirs(&self.dirs),
            )),
            None => {
                let titles = self.title_clips(&session, width, height)?;
                let mut request = export::request_for(&document, &project_dir, &host_spec, titles);
                request.width = width;
                request.height = height;
                request.rate_num = rate_num;
                request.rate_den = rate_den;
                Render::Here(Box::new(request))
            }
        };

        let slot = self
            .exporter
            .begin()
            .map_err(|message| ApiError::new(ErrorCode::Busy, message))?;
        let started = Started {
            job: self.jobs.mint(),
            path: project_path,
            output: spec.output.clone(),
        };
        self.book.start(
            JobStatus::running(&started.job, &started.path, &started.output),
            slot.cancel_handle(),
        );
        let job = ExportJob {
            name: started.job.clone(),
            path: started.path.clone(),
            render,
            width,
            height,
            masks,
            cutouts: Arc::clone(&self.cutouts),
            steadies,
            stabilizers: Arc::clone(&self.stabilizers),
            events: Arc::clone(&self.events),
        };
        // On the scheduler's foreground lane, across the cores it grants:
        // the export takes its turn with whatever else in the process
        // computes, the window's jobs included when the API is the
        // window's own.
        use concat_host::jobs::sched::{End, Job, Lane};
        let ticket = concat_host::jobs::scheduler().submit_then(
            Job::infallible(Lane::Foreground, move |_| job.run(slot))
                .label("export")
                .wide(),
            died(&self.events, &started, |job, path, error| {
                Event::ExportFailed { job, path, error }
            }),
        );
        if let Some(End::Refused(why)) = ticket.end() {
            self.book.abandon(&started.job);
            return Err(ApiError::failed(format!(
                "could not start the export: {why:?}"
            )));
        }
        self.jobs.running.push((started.job.clone(), ticket));
        Ok(started)
    }

    /// [`Request::ExportCancel`].
    pub fn cancel(&mut self, job: &str) -> Result<(), ApiError> {
        self.jobs.reap(&self.book);
        if !self.jobs.running.iter().any(|(name, _)| name == job) {
            return Err(ApiError::new(
                ErrorCode::NotFound,
                format!("no job {job} is running"),
            ));
        }
        // Whichever phase it is in: the analysis ahead of the render, or
        // the render itself.
        self.cutouts.cancel();
        self.stabilizers.cancel();
        self.exporter.cancel();
        Ok(())
    }

    /// [`Request::ClipsBounds`]: each title's and shape's block as the
    /// painter left it at the timeline's own size, in fractions of it.
    fn bounds(&self, path: &str) -> Result<Vec<ClipBounds>, ApiError> {
        let session = self.session(path)?;
        let frame = session.frame();
        let (width, height) = checked_size(frame.width.get(), frame.height.get())?;
        let titles = self.titles.clips_live(&session.document(), width, height);
        Ok(Self::title_bounds(&titles, width, height))
    }

    fn title_bounds(titles: &[concat_host::TitleClip], width: u32, height: u32) -> Vec<ClipBounds> {
        let (w, h) = (f64::from(width), f64::from(height));
        titles
            .iter()
            // A caption drawn a word at a time is a painting a word, all
            // the one block: it is said once.
            .filter({
                let mut seen = std::collections::HashSet::new();
                move |title| seen.insert(title.clip_id)
            })
            .map(|title| ClipBounds {
                clip_id: title.clip_id.to_string(),
                width: f64::from(title.block.0) / w,
                height: f64::from(title.block.1) / h,
                offset_x: f64::from(title.offset.0) / w,
                offset_y: f64::from(title.offset.1) / h,
            })
            .collect()
    }

    /// The timeline's titles painted for a `width` × `height` frame, as
    /// the stills that stand in for them.
    fn title_clips(
        &self,
        session: &concat_host::session::SessionSnapshot,
        width: u32,
        height: u32,
    ) -> Result<Vec<ExportClip>, ApiError> {
        let cancel = std::sync::atomic::AtomicBool::new(false);
        let painted = self
            .titles
            .clips_for_export(&session.document(), width, height, &cancel)
            .map_err(|halt| halt_error(halt, "The export was cancelled"))?;
        Ok(painted.into_iter().map(|title| title.clip).collect())
    }

    /// [`Request::PreviewFrame`] with an output: the paused monitor's true
    /// frame, to a file.
    pub fn frame(
        &mut self,
        path: &str,
        time: f64,
        output: &str,
        size: Option<(u32, u32)>,
    ) -> Result<Written, ApiError> {
        self.writable(output)?;
        let (width, height, pixels) = self.pixels(path, time, size)?;
        write_png(Path::new(output), width, height, &pixels)?;
        Ok(Written {
            path: output.to_owned(),
            width,
            height,
        })
    }

    /// [`Request::ProjectCover`]: the cover, to a file.
    pub fn cover(
        &mut self,
        path: &str,
        output: &str,
        size: Option<(u32, u32)>,
    ) -> Result<Written, ApiError> {
        self.writable(output)?;
        let session = self.session(path)?;
        let frame = session.frame();
        let (width, height) = size.unwrap_or((frame.width.get(), frame.height.get()));
        let (width, height) = checked_size(width, height)?;
        let document = session.document();
        let length = document.showing_end().display_seconds();
        let pixels = match document.cover.clone() {
            Some(dm::Cover::Picture { media }) => {
                let file = document
                    .media
                    .get(media)
                    .map(|media| media.path.clone())
                    .ok_or_else(|| ApiError::failed("the cover's picture is not in the bin"))?;
                picture_cover(&file, width, height)?
            }
            Some(dm::Cover::Frame { into }) => {
                self.pixels(
                    path,
                    into.display_seconds().min(length),
                    Some((width, height)),
                )?
                .2
            }
            _ => {
                self.pixels(path, early_frame(length), Some((width, height)))?
                    .2
            }
        };
        write_png(Path::new(output), width, height, &pixels)?;
        Ok(Written {
            path: output.to_owned(),
            width,
            height,
        })
    }

    /// [`Request::PreviewFrame`] without one: the same frame, inline.
    pub fn picture(
        &mut self,
        path: &str,
        time: f64,
        size: Option<(u32, u32)>,
    ) -> Result<Picture, ApiError> {
        let (width, height, pixels) = self.pixels(path, time, size)?;
        let mut png = Vec::new();
        encode_png(&mut png, width, height, &pixels)
            .map_err(|error| ApiError::failed(format!("could not encode the frame: {error}")))?;
        Ok(Picture {
            width,
            height,
            png: base64::engine::general_purpose::STANDARD.encode(png),
        })
    }

    /// The composited RGBA frame at `time`.
    fn pixels(
        &mut self,
        path: &str,
        time: f64,
        size: Option<(u32, u32)>,
    ) -> Result<(u32, u32, Vec<u8>), ApiError> {
        let session = self.session(path)?;
        let settings = session.frame();
        let (width, height) = size.unwrap_or((settings.width.get(), settings.height.get()));
        let (width, height) = checked_size(width, height)?;
        let document = session.document();
        let mut clips = match document.view.showing {
            Some(sequence) => {
                concat_export::flatten::clips(&document, sequence, Some(Path::new(session.path())))
            }
            None => Vec::new(),
        };
        // Painted at the timeline's size in memory, whatever size this
        // frame is: the compositor scales them as it scales any picture.
        clips.extend(self.title_pictures_for(&session)?);
        let pixels = self
            .monitor
            .frame(
                Arc::new(clips),
                &settings,
                FrameSpec {
                    time,
                    width,
                    height,
                    moving: false,
                    color_space: concat_export::ColorSpace::of(&settings.color),
                    canvas: [
                        settings.canvas.r,
                        settings.canvas.g,
                        settings.canvas.b,
                        settings.canvas.a,
                    ],
                    nearest: false,
                },
            )
            .map_err(ApiError::failed)?;
        Ok((width, height, pixels))
    }

    /// The session to read `path` from: the API's own, or a copy of the
    /// window's when it lends it.
    fn session(&self, path: &str) -> Result<concat_host::session::SessionSnapshot, ApiError> {
        if let Some(window) = self.live(path) {
            return window.snapshot(path);
        }
        self.sessions
            .get(&key_of(path))
            .map(Session::snapshot)
            .ok_or_else(|| not_open(path))
    }

    /// Private phone bridge. Never expose local paths to the generation server.
    pub fn generation_snapshot(
        &self,
        path: &str,
        clip: Option<&str>,
    ) -> Result<serde_json::Value, ApiError> {
        let s = self.session(path)?;
        let mut snapshot = serde_json::json!({
            "project": s.project_identity(), "session": s.session_id(), "revision": s.revision(),
            "timeline": s.showing().ok_or_else(|| ApiError::invalid("尚未打开时间线"))?.to_string(),
        });
        if let Some(id) = clip {
            let doc = s.document();
            let f = facts(&doc, id)?;
            let duration = f.duration * f.speed;
            if !f.forward_linear
                || !duration.is_finite()
                || duration <= 0.0
                || !f.source_start.is_finite()
                || f.source_start < 0.0
            {
                return Err(ApiError::invalid("仅支持正向恒速音频"));
            }
            if duration > 1000.0 {
                return Err(ApiError::invalid("选段过长，请裁短至 1000 秒以内"));
            }
            let media = f.media.ok_or_else(|| ApiError::invalid("未选择音频"))?;
            let dm::Content::Media(cut) = &doc.items.get(f.id).unwrap().content else {
                return Err(ApiError::invalid("需要媒体片段"));
            };
            let input = Path::new(s.path()).join(media.path);
            let info = input
                .metadata()
                .map_err(|_| ApiError::invalid("找不到源文件"))?;
            snapshot["source"] = serde_json::json!({
                "clip": id, "media": cut.media.to_string(), "path": input, "bytes": info.len(),
                "modified": info.modified().ok().and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok()),
                "stream": f.stream, "start": f.source_start, "duration": duration, "speed": f.speed,
            });
            snapshot["at"] = serde_json::json!(f.start);
        }
        Ok(snapshot)
    }

    /// [`Request::ProjectGet`]: the window's own view of a project it
    /// lends, since a copy has no history to say what undo would do.
    fn view_of(&self, path: &str) -> Result<EditorView, ApiError> {
        match self.live(path) {
            Some(window) => window.view(path),
            None => Ok(view_of(self.open_session(path)?, None)),
        }
    }

    /// [`Request::CaptionsTranscribe`]: the clip's sound heard on the
    /// scheduler's background lane, its words coming back as an event.
    fn transcribe(
        &mut self,
        path: &str,
        clip_id: &str,
        model: String,
        language: Option<String>,
    ) -> Result<Started, ApiError> {
        self.owned_writable(path)?;
        let (request, project_path) = {
            let session = self.session(path)?;
            let clip = facts(&session.document(), clip_id)?;
            let media = clip
                .media
                .as_ref()
                .ok_or_else(|| ApiError::invalid(format!("clip {clip_id} has no file to hear")))?;
            if !clip.forward_linear || !clip.speed.is_finite() || clip.speed <= 0.0 {
                return Err(refused(
                    "Automatic captions require a forward linear audio interval".to_owned(),
                ));
            }
            let request = concat_speech::transcribe::TranscribeRequest {
                path: Path::new(session.path())
                    .join(&media.path)
                    .to_string_lossy()
                    .into_owned(),
                audio_stream: clip.stream,
                source_start: clip.source_start,
                window: clip.duration * clip.speed,
                language,
                model_id: model,
                speech: None,
            };
            (request, session.path().to_owned())
        };
        let started = Started {
            job: self.jobs.mint(),
            path: project_path.clone(),
            output: String::new(),
        };
        let job = started.job.clone();
        let clip_id = clip_id.to_owned();
        let transcriber = Arc::clone(&self.transcriber);
        let dirs = self.dirs.clone();
        let events = Arc::clone(&self.events);
        self.background(
            started,
            "transcription",
            move || {
                let said = {
                    let (job, path, events) =
                        (job.clone(), project_path.clone(), Arc::clone(&events));
                    move |stage: concat_speech::JobStage| {
                        let (stage, fraction) = match stage {
                            concat_speech::JobStage::Reading => ("reading", 0.0),
                            concat_speech::JobStage::Loading
                            | concat_speech::JobStage::Fetching { .. } => ("loading", 0.0),
                            concat_speech::JobStage::Working { done, .. } => ("hearing", done),
                        };
                        events(Event::CaptionsProgress {
                            job: job.clone(),
                            path: path.clone(),
                            stage: stage.to_owned(),
                            fraction,
                        });
                    }
                };
                match concat_footage::material::cached_window(&dirs, &request, &project_path)
                    .map(Ok)
                    .unwrap_or_else(|| transcriber.transcribe(&dirs, &request, said))
                {
                    Ok(segments) => Event::CaptionsDone {
                        job,
                        path: project_path,
                        clip_id,
                        segments: segments
                            .into_iter()
                            .map(|segment| CaptionSegment {
                                original_text: Some(segment.text.clone()),
                                start: segment.start,
                                end: segment.end,
                                text: segment.text,
                                words: (!segment.words.is_empty()).then(|| {
                                    segment
                                        .words
                                        .into_iter()
                                        .map(|word| CaptionWord {
                                            start: word.start,
                                            end: word.end,
                                            text: word.text,
                                            keyword: word.keyword,
                                        })
                                        .collect()
                                }),
                            })
                            .collect(),
                    },
                    Err(halt) => Event::CaptionsFailed {
                        job,
                        path: project_path,
                        error: halt_error(halt, "The transcription was cancelled"),
                    },
                }
            },
            |job, path, error| Event::CaptionsFailed { job, path, error },
        )
    }

    /// [`Request::CaptionsPlace`]: one title a caption, over the clip it
    /// was heard in, each with its words timed, in one undo step. The
    /// segments' words, where they have them, are laid into captions
    /// afresh in the style's layout, or the one asked for over it.
    fn place_captions(
        &mut self,
        path: &str,
        clip_id: &str,
        segments: &[CaptionSegment],
        layout: CaptionLayout<'_>,
        auto_layout: bool,
    ) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        use concat_host::captions::{Heard, HeardWord, heard_cues, place_captions};
        let (offset, font_size) = caption_look(layout.placement, layout.size)?;
        let style = match layout.style {
            None => concat_host::caption_styles::classic().clone(),
            Some(id) => concat_host::caption_styles::find(&self.dirs, id).ok_or_else(|| {
                ApiError::invalid(format!(
                    "unknown caption style {id:?}: captions.styles lists them"
                ))
            })?,
        };
        let split = style.layout.with(caption_layout_change(layout.layout)?);
        let base = style.title(font_size);
        let (start, speed, duration) = {
            let session = self.session(path)?;
            let clip = facts(&session.document(), clip_id)?;
            if auto_layout && (!clip.forward_linear || !clip.speed.is_finite() || clip.speed <= 0.0)
            {
                return Err(refused(
                    "Automatic captions require a forward linear audio interval".to_owned(),
                ));
            }
            (clip.start, clip.speed, clip.duration)
        };
        // `facts` has read the id: the captions are heard in that clip.
        let clip: Option<ItemId> = clip_id.parse().ok();
        let original = |s: &CaptionSegment| concat_speech::transcribe::Segment {
            start: s.start,
            end: s.end,
            text: s.text.clone(),
            words: s
                .words
                .as_deref()
                .map(|w| segment_words(s, w))
                .unwrap_or_default(),
        };
        let timed = |lines: Vec<concat_speech::transcribe::Segment>| {
            let heard: Vec<Heard> = lines
                .into_iter()
                .map(|segment| Heard {
                    start: segment.start,
                    end: segment.end,
                    text: segment.text,
                    words: segment
                        .words
                        .into_iter()
                        .map(|word| HeardWord {
                            start: word.start,
                            end: word.end,
                            text: word.text,
                            keyword: word.keyword,
                        })
                        .collect(),
                })
                .collect();
            heard_cues(&heard, clip, start, speed)
        };
        let cues = if auto_layout {
            let mut exact = concat_host::captions::auto_cues(
                segments
                    .iter()
                    .map(|segment| concat_host::captions::SpokenCaption {
                        start: segment.start,
                        end: segment.end,
                        text: &segment.text,
                        original_text: segment.original_text.as_deref(),
                    }),
                start,
                speed,
                duration,
            )
            .map_err(ApiError::invalid)?;
            for (cue, timed) in exact
                .iter_mut()
                .zip(timed(segments.iter().map(original).collect()))
            {
                cue.times = timed.times;
                cue.heard = clip;
            }
            let options = layout.layout.unwrap_or_default();
            subtitle_rules::prepare_auto(
                exact,
                options.hide_punctuation.unwrap_or(false),
                options.protect_numbers.unwrap_or(true),
                speed,
                layout.replacements,
            )?
        } else {
            // A word-based style can split one source or join several. Match
            // against each original segment once, never the regrouped text.
            let rules = subtitle_rules::Rules::new(layout.replacements)?;
            let mut out = Vec::new();
            let mut first = 0;
            for (i, segment) in segments.iter().enumerate() {
                if !rules.matches(segment.text.trim()) {
                    continue;
                }
                out.extend(timed(resplit(&segments[first..i], split)));
                for mut cue in timed(vec![original(segment)]) {
                    cue.original_text = segment.original_text.clone();
                    rules.apply_to(&mut cue);
                    out.push(cue);
                }
                first = i + 1;
            }
            out.extend(timed(resplit(&segments[first..], split)));
            out
        };
        if cues.is_empty() {
            return Err(ApiError::invalid("there are no words to place"));
        }
        let command = if auto_layout {
            let mut look = concat_host::captions::auto_caption_look((offset, font_size));
            if let Some(cap) = layout.layout.and_then(|options| options.chars_per_line) {
                look.title.caption_line_chars = Some(cap.clamp(6, 24));
            }
            {
                let session = self.session(path)?;
                let frame = session.frame();
                self.titles
                    .validate_auto_captions(
                        &session.document(),
                        &look,
                        &cues,
                        frame.width.get(),
                        frame.height.get(),
                    )
                    .map_err(ApiError::invalid)?;
            }
            DocCommand::PlaceCaptions {
                lane: None,
                look,
                cues,
            }
        } else {
            place_captions(cues, (offset, font_size * style.size), Some(&base))
                .ok_or_else(|| ApiError::invalid("there are no words to place"))?
        };
        self.apply_doc(path, command)
    }

    /// [`Request::CaptionsList`]: every caption of the timeline showing,
    /// or of one caption lane.
    fn list_captions(
        &self,
        path: &str,
        lane_id: Option<&str>,
    ) -> Result<Vec<CaptionInfo>, ApiError> {
        let document = self.session(path)?.document();
        let lane = lane_id.map(|id| lane_of(&document, id)).transpose()?;
        let Some(sequence) = document.view.showing else {
            return Ok(Vec::new());
        };
        let rows = concat_host::captions::caption_rows(&document, sequence, lane);
        Ok(rows
            .into_iter()
            .map(|row| CaptionInfo {
                id: row.id.to_string(),
                lane_id: row.lane.to_string(),
                start: row.start,
                end: row.end,
                text: row.text,
                words: row
                    .words
                    .into_iter()
                    .map(|word| CaptionWordInfo {
                        text: word.text,
                        start: word.start,
                        end: word.end,
                        keyword: word.keyword,
                    })
                    .collect(),
                heard_in: row.heard_in.map(|clip| clip.to_string()),
            })
            .collect())
    }

    /// [`Request::CaptionsEdit`]: the edits as one undo step.
    fn edit_captions(
        &mut self,
        path: &str,
        edits: &[CaptionEditOp],
    ) -> Result<CaptionsEdited, ApiError> {
        use concat_doc::commands::CaptionEdit as E;
        let document = self.session(path)?.document();
        let one = |id: &str| -> Result<ItemId, ApiError> {
            id.parse()
                .map_err(|_| ApiError::invalid(format!("no caption {id} on the timeline")))
        };
        let many = |ids: &[String]| ids.iter().map(|id| one(id)).collect::<Result<Vec<_>, _>>();
        let edits = edits
            .iter()
            .map(|edit| {
                Ok(match edit {
                    CaptionEditOp::SetText { id, text } => E::SetText {
                        item: one(id)?,
                        text: text.clone(),
                    },
                    CaptionEditOp::Split { id, at_word } => E::Split {
                        item: one(id)?,
                        at_word: *at_word,
                    },
                    CaptionEditOp::Merge { id } => E::Merge { item: one(id)? },
                    CaptionEditOp::Shift { ids, seconds } => E::Shift {
                        items: many(ids)?,
                        by: concat_doc::TickDur::from_display_seconds(*seconds)
                            .filter(|_| seconds.is_finite())
                            .ok_or_else(|| ApiError::invalid("a shift is a number of seconds"))?,
                    },
                    CaptionEditOp::SetKeyword { id, word, on } => E::SetKeyword {
                        item: one(id)?,
                        word: *word,
                        on: *on,
                    },
                    CaptionEditOp::Replace {
                        find,
                        with,
                        match_case,
                        whole_word,
                        lane_id,
                    } => E::Replace {
                        find: find.clone(),
                        with: with.clone(),
                        match_case: *match_case,
                        whole_word: *whole_word,
                        lane: lane_id
                            .as_deref()
                            .map(|id| lane_of(&document, id))
                            .transpose()?,
                    },
                    CaptionEditOp::Delete { ids } => E::Delete { items: many(ids)? },
                })
            })
            .collect::<Result<Vec<_>, ApiError>>()?;
        let session = self.session_mut(path)?;
        let change = session
            .apply(&DocCommand::EditCaptions { edits })
            .map_err(refused)?;
        Ok(CaptionsEdited {
            replaced: change.applied.count.unwrap_or(0),
            view: view_of(session, change.applied.created),
        })
    }

    /// [`Request::CaptionsImport`]: a SubRip file's cues as captions where
    /// the file times them, in one undo step.
    fn import_captions(
        &mut self,
        path: &str,
        file: &str,
        placement: Option<&str>,
        size: Option<&str>,
        replacements: &[(String, String)],
    ) -> Result<EditorView, ApiError> {
        let look = caption_look(placement, size)?;
        let bytes = std::fs::read(file)
            .map_err(|error| ApiError::invalid(format!("could not read the subtitles: {error}")))?;
        let cues = concat_host::srt::parse(&concat_host::srt::decode(&bytes));
        let mut cues = concat_host::srt::to_captions(cues);
        subtitle_rules::apply(&mut cues, replacements)?;
        let Some(command) = concat_host::captions::place_captions(cues, look, None) else {
            return Err(ApiError::invalid("there are no subtitles in the file"));
        };
        self.apply_doc(path, command)
    }

    fn models(&self) -> Result<ModelsInfo, ApiError> {
        let heard = concat_speech::Transcriber::status(&self.dirs).map_err(ApiError::failed)?;
        let read = concat_speech::Speech::status(&self.dirs).map_err(ApiError::failed)?;
        let family = |family: concat_speech::tts::Family| match family {
            concat_speech::tts::Family::NeuTts => "neutts".to_owned(),
            concat_speech::tts::Family::Chatterbox => "chatterbox".to_owned(),
            concat_speech::tts::Family::Kokoro => "kokoro".to_owned(),
            concat_speech::tts::Family::System => "system".to_owned(),
            concat_speech::tts::Family::Pocket => "pocket".to_owned(),
        };
        Ok(ModelsInfo {
            transcribers: heard
                .models
                .into_iter()
                .map(|model| ModelInfo {
                    id: model.id,
                    label: model.label,
                    blurb: model.blurb,
                    family: String::new(),
                    english_only: model.english_only,
                    size_bytes: model.size_bytes,
                    downloaded: model.downloaded,
                })
                .collect(),
            speech: read
                .models
                .into_iter()
                .map(|model| ModelInfo {
                    id: model.id,
                    label: model.label,
                    blurb: model.blurb,
                    family: family(model.family),
                    english_only: false,
                    size_bytes: model.size_bytes,
                    downloaded: model.downloaded,
                })
                .collect(),
            voices: read
                .voices
                .into_iter()
                .map(|voice| VoiceItem {
                    id: voice.id,
                    name: voice.name,
                    family: family(voice.family),
                })
                .collect(),
        })
    }

    /// Starts `work` on the scheduler's background lane as job `started`,
    /// its outcome the event `work` hands back, or the one `failed` makes
    /// of its name, its project and what went wrong if `work` panicked.
    fn background(
        &mut self,
        started: Started,
        label: &'static str,
        work: impl FnOnce() -> Event + Send + 'static,
        failed: impl FnOnce(String, String, ApiError) -> Event + Send + 'static,
    ) -> Result<Started, ApiError> {
        let cancel = Arc::new(std::sync::atomic::AtomicBool::new(false));
        self.book
            .start(JobStatus::running(&started.job, &started.path, ""), cancel);
        let events = Arc::clone(&self.events);
        use concat_host::jobs::sched::{End, Job, Lane};
        let ticket = concat_host::jobs::scheduler().submit_then(
            Job::infallible(Lane::Background, move |_| events(work())).label(label),
            died(&self.events, &started, failed),
        );
        if let Some(End::Refused(why)) = ticket.end() {
            self.book.abandon(&started.job);
            return Err(ApiError::failed(format!(
                "could not start the {label}: {why:?}"
            )));
        }
        self.jobs.running.push((started.job.clone(), ticket));
        Ok(started)
    }

    /// [`Request::ModelsDownload`].
    fn download_model(&mut self, kind: &str, id: String) -> Result<Started, ApiError> {
        let speech = match kind {
            "transcriber" => false,
            "speech" => true,
            other => {
                return Err(ApiError::invalid(format!(
                    "unknown kind {other:?}: transcriber or speech"
                )));
            }
        };
        let started = Started {
            job: self.jobs.mint(),
            path: String::new(),
            output: String::new(),
        };
        let job = started.job.clone();
        let dirs = self.dirs.clone();
        let events = Arc::clone(&self.events);
        let transcriber = Arc::clone(&self.transcriber);
        let reader = Arc::clone(&self.speech);
        let model = id.clone();
        self.background(
            started,
            "model download",
            move || {
                let progress = {
                    let (job, events) = (job.clone(), Arc::clone(&events));
                    move |step: concat_speech::DownloadProgress| {
                        events(Event::ModelsProgress {
                            job: job.clone(),
                            id: step.id,
                            received: step.received,
                            total: step.total,
                            unpacking: step.unpacking,
                        });
                    }
                };
                let outcome = if speech {
                    reader.download_model(&dirs, &id, progress)
                } else {
                    transcriber.download_model(&dirs, &id, progress)
                };
                match outcome {
                    Ok(()) => Event::ModelsDone { job, id },
                    Err(halt) => Event::ModelsFailed {
                        job,
                        id,
                        error: halt_error(halt, "The download was cancelled"),
                    },
                }
            },
            move |job, _, error| Event::ModelsFailed {
                job,
                id: model,
                error,
            },
        )
    }

    /// [`Request::ModelsDelete`].
    fn delete_model(&mut self, kind: &str, id: &str) -> Result<(), ApiError> {
        match kind {
            "transcriber" => self.transcriber.delete_model(&self.dirs, id),
            "speech" => self.speech.delete_model(&self.dirs, id),
            other => {
                return Err(ApiError::invalid(format!(
                    "unknown kind {other:?}: transcriber or speech"
                )));
            }
        }
        .map_err(ApiError::failed)
    }

    /// [`Request::SpeechSpeak`].
    fn speak(
        &mut self,
        path: &str,
        text: String,
        model: String,
        voice: i32,
        speed: Option<f32>,
    ) -> Result<Started, ApiError> {
        self.owned_writable(path)?;
        if text.trim().is_empty() {
            return Err(ApiError::invalid("there is no text to read"));
        }
        let project = self.session(path)?.path().to_owned();
        let request = concat_speech::tts::SpeakRequest {
            model_id: model,
            voice,
            reference: None,
            text,
            speed: speed.unwrap_or(1.0),
            project: project.clone(),
        };
        let started = Started {
            job: self.jobs.mint(),
            path: project.clone(),
            output: String::new(),
        };
        let job = started.job.clone();
        let dirs = self.dirs.clone();
        let events = Arc::clone(&self.events);
        let reader = Arc::clone(&self.speech);
        self.background(
            started,
            "reading",
            move || {
                let progress = {
                    let (job, path, events) = (job.clone(), project.clone(), Arc::clone(&events));
                    move |stage: concat_speech::JobStage| {
                        let (stage, fraction) = match stage {
                            concat_speech::JobStage::Reading
                            | concat_speech::JobStage::Loading
                            | concat_speech::JobStage::Fetching { .. } => ("loading", 0.0),
                            concat_speech::JobStage::Working { done, .. } => ("reading", done),
                        };
                        events(Event::SpeechProgress {
                            job: job.clone(),
                            path: path.clone(),
                            stage: stage.to_owned(),
                            fraction,
                        });
                    }
                };
                match reader.speak(&dirs, &request, progress) {
                    Ok(said) => Event::SpeechDone {
                        job,
                        path: project,
                        file: said.path,
                        duration: said.duration,
                    },
                    Err(halt) => Event::SpeechFailed {
                        job,
                        path: project,
                        error: halt_error(halt, "The reading was cancelled"),
                    },
                }
            },
            |job, path, error| Event::SpeechFailed { job, path, error },
        )
    }

    /// [`Request::SpeechCancel`].
    fn cancel_reading(&mut self, job: &str) -> Result<(), ApiError> {
        self.jobs.reap(&self.book);
        if !self.jobs.running.iter().any(|(name, _)| name == job) {
            return Err(ApiError::new(
                ErrorCode::NotFound,
                format!("no job {job} is running"),
            ));
        }
        self.speech.cancel();
        Ok(())
    }

    /// [`Request::ClipsFreeze`]: what the window's Freeze does - the still
    /// written through the same `concat_host::media::freeze_still`, then
    /// the command that splits and holds.
    fn freeze(
        &mut self,
        path: &str,
        clip_id: &str,
        time: f64,
        duration: Option<f64>,
    ) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        let (item, still) = {
            let session = self.session(path)?;
            let clip = facts(&session.document(), clip_id)?;
            let still = match clip.kind {
                Some(ClipKind::Image) => None,
                Some(ClipKind::Video) => {
                    if time <= clip.start || time >= clip.start + clip.duration {
                        return Err(ApiError::invalid(format!(
                            "{time} s is not inside clip {clip_id}"
                        )));
                    }
                    let media = clip.media.as_ref().ok_or_else(|| {
                        ApiError::invalid(format!("clip {clip_id} has no file to hold"))
                    })?;
                    let seconds = clip.source_start + (time - clip.start) * clip.speed;
                    let range = media.range.as_ref().and_then(concat_export::engine_range);
                    Some(
                        media::freeze_still(session.path(), &media.path, clip_id, seconds, range)
                            .map_err(ApiError::failed)?,
                    )
                }
                _ => {
                    return Err(ApiError::invalid(format!(
                        "clip {clip_id} is not a picture: only a video or an image holds"
                    )));
                }
            };
            (clip.id, still)
        };
        let at = concat_doc::Tick::from_display_seconds(time)
            .ok_or_else(|| ApiError::invalid("the time is out of range"))?;
        let len = concat_doc::Tick::from_display_seconds(duration.unwrap_or(1.0).max(0.0))
            .and_then(|end| concat_doc::TickLen::try_from(end.get()).ok());
        self.apply_doc(
            path,
            DocCommand::FreezeFrame {
                item,
                at,
                len,
                still,
            },
        )
    }

    /// [`Request::ClipsReplace`].
    fn replace(
        &mut self,
        path: &str,
        clip_id: &str,
        file: &str,
        ripple: bool,
    ) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        let doc = self.session(path)?.document();
        let clip = facts(&doc, clip_id)?;
        let item = clip.id;
        let current = doc
            .items
            .get(item)
            .ok_or_else(|| ApiError::invalid("missing clip"))?;
        let dm::Content::Media(cut) = &current.content else {
            return Err(ApiError::invalid("select a picture or sound clip"));
        };
        let automatic =
            current.name.is_empty() || clip.media.as_ref().is_some_and(|m| m.name == current.name);
        let first = cut.time.source_of(current.offset);
        let backwards = first > cut.time.source_of(current.offset + current.len);
        let span = clip.duration * clip.speed;
        let sound = matches!(clip.kind, Some(ClipKind::Audio));
        // Keep the imported video itself. Only a narration needs silence padding.
        let mut prepared = concat_host::replacement::prepare(
            std::path::Path::new(path),
            file,
            sound,
            if sound { span } else { 0.0 },
        )
        .map_err(ApiError::failed)?;
        let mut commands = Vec::new();
        let mut from = first;
        if let (Some(length), Some(start)) = (prepared.file.length, first) {
            let end = concat_doc::Tick::ZERO + length;
            if !sound {
                // A new shot can use the whole source, even when the old shot was split.
                from = Some(if backwards {
                    end
                } else {
                    concat_doc::Tick::ZERO
                });
                // Find the last usable timeline tick on the existing speed curve.
                let fits = |ticks| {
                    let at = current.offset + concat_doc::TickDur::new(ticks);
                    cut.time
                        .source_of(at)
                        .is_some_and(|t| (t - start).get().unsigned_abs() <= length.get() as u64)
                };
                if !fits(current.len.get()) {
                    let (mut low, mut high) = (0, current.len.get());
                    while high - low > 1 {
                        let mid = low + (high - low) / 2;
                        if fits(mid) {
                            low = mid;
                        } else {
                            high = mid;
                        }
                    }
                    commands.push(DocCommand::TrimClip {
                        item,
                        edge: concat_doc::commands::Edge::Tail,
                        delta: concat_doc::TickDur::new(low - current.len.get()),
                        ripple,
                    });
                }
            } else if clip.source_start + span > length.dur().display_seconds() {
                from = concat_doc::Tick::from_display_seconds(if backwards { span } else { 0.0 });
            }
        }
        commands.push(DocCommand::ReplaceClipMedia {
            item,
            file: prepared.file.clone(),
            enhanced: false,
            copy_start: concat_doc::TickDur::ZERO,
            source_start: from,
        });
        if automatic && current.name != prepared.file.name {
            commands.push(DocCommand::UpdateClip {
                item,
                patch: concat_doc::commands::ItemPatch {
                    name: Some(prepared.file.name.clone()),
                    ..Default::default()
                },
            });
        }
        let view = self.apply_doc(path, DocCommand::Batch { commands })?;
        prepared.keep();
        Ok(view)
    }

    /// [`Request::ClipsReverse`]: the span the clip shows of its file -
    /// its in-point, and its length at its rate - written backwards on the
    /// scheduler's background lane, as the window's Reverse does.
    fn reverse(&mut self, path: &str, clip_id: &str) -> Result<Started, ApiError> {
        self.owned_writable(path)?;
        if self.reversers.is_busy() {
            return Err(ApiError::failed("a reverse is already running"));
        }
        let (request, project_path) = {
            let session = self.session(path)?;
            let clip = facts(&session.document(), clip_id)?;
            let audio_only = match clip.kind {
                Some(ClipKind::Video) => false,
                Some(ClipKind::Audio) => true,
                _ => {
                    return Err(ApiError::invalid(format!(
                        "clip {clip_id} is neither video nor sound: nothing to reverse"
                    )));
                }
            };
            let media = clip.media.as_ref().ok_or_else(|| {
                ApiError::invalid(format!("clip {clip_id} has no file to reverse"))
            })?;
            let start = clip.source_start;
            let covered = clip.duration * clip.speed;
            let target = concat_host::reverse::target_for(
                Path::new(session.path()),
                &media.path,
                start,
                covered,
                audio_only,
            )
            .ok_or_else(|| ApiError::failed(format!("could not read {}", media.path)))?;
            let request = concat_host::ReverseRequest {
                media_path: media.path.clone(),
                audio_only,
                start,
                duration: covered,
                target,
            };
            (request, session.path().to_owned())
        };
        let started = Started {
            job: self.jobs.mint(),
            path: project_path.clone(),
            output: String::new(),
        };
        let job = started.job.clone();
        let clip_id = clip_id.to_owned();
        let events = Arc::clone(&self.events);
        let reversers = Arc::clone(&self.reversers);
        self.background(
            started,
            "reverse",
            move || {
                let mut last = -1.0f32;
                let mut progress = |fraction: f32| {
                    if fraction - last >= 0.01 {
                        last = fraction;
                        events(Event::ReverseProgress {
                            job: job.clone(),
                            path: project_path.clone(),
                            clip_id: clip_id.clone(),
                            fraction,
                        });
                    }
                };
                match reversers.reverse(&request, &mut progress) {
                    Ok(file) => Event::ReverseDone {
                        job,
                        path: project_path,
                        clip_id,
                        file: file.to_string_lossy().into_owned(),
                        source_start: request.start,
                        covered: request.duration,
                    },
                    Err(halt) => Event::ReverseFailed {
                        job,
                        path: project_path,
                        error: halt_error(halt, "The reverse was cancelled"),
                    },
                }
            },
            |job, path, error| Event::ReverseFailed { job, path, error },
        )
    }

    /// [`Request::ClipsUseReversed`]: the clip re-pointed at its reversed
    /// copy, unless it has moved on its file since the copy was asked for.
    fn use_reversed(
        &mut self,
        path: &str,
        clip_id: &str,
        file: &str,
        source_start: f64,
        covered: f64,
    ) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        let (clip_item, mut item) = {
            let session = self.session(path)?;
            let clip = facts(&session.document(), clip_id)?;
            if (clip.source_start - source_start).abs() > 1e-6
                || (clip.duration * clip.speed - covered).abs() > 1e-6
            {
                return Err(ApiError::invalid(format!(
                    "clip {clip_id} changed while it was being reversed: reverse it again"
                )));
            }
            let mut item = media::probe(file).map_err(ApiError::failed)?.to_new_media();
            if let Some(original) = &clip.media {
                item.name = format!("{} (reversed)", original.name);
            }
            (clip.id, item)
        };
        item.origin = Some(dm::MediaOrigin::Processed);
        self.apply_doc(
            path,
            DocCommand::ReplaceClipMedia {
                item: clip_item,
                file: item,
                enhanced: false,
                copy_start: concat_doc::TickDur::ZERO,
                source_start: Some(concat_doc::Tick::ZERO),
            },
        )
    }

    /// [`Request::ReverseCancel`].
    fn cancel_reverse(&mut self, job: &str) -> Result<(), ApiError> {
        self.jobs.reap(&self.book);
        if !self.jobs.running.iter().any(|(name, _)| name == job) {
            return Err(ApiError::new(
                ErrorCode::NotFound,
                format!("no job {job} is running"),
            ));
        }
        self.reversers.cancel();
        Ok(())
    }

    /// [`Request::CaptionsCancel`].
    fn cancel_transcription(&mut self, job: &str) -> Result<(), ApiError> {
        self.jobs.reap(&self.book);
        if !self.jobs.running.iter().any(|(name, _)| name == job) {
            return Err(ApiError::new(
                ErrorCode::NotFound,
                format!("no job {job} is running"),
            ));
        }
        self.transcriber.cancel();
        Ok(())
    }

    /// The open project at `path`, read-only: for an embedder that shows it
    /// as well as editing it through requests - the phone app's preview,
    /// which draws and plays the edit this API holds, so the two never open
    /// the folder twice. An error when it is not open here.
    pub fn open_session(&self, path: &str) -> Result<&Session, ApiError> {
        // Native embeds own these sessions. A borrowed window snapshot is
        // neither a durable borrow nor a second writable project.
        self.sessions
            .get(&key_of(path))
            .ok_or_else(|| not_open(path))
    }

    /// Read only a session actually owned by this native editor window. This
    /// is Rust-only glue; it is not a request and never opens a project.
    pub fn native_window_session(&self, path: &str) -> Result<&Session, ApiError> {
        if self.session_holder != Holder::Window || self.open.holder(path) != Some(Holder::Window) {
            return Err(ApiError::new(
                ErrorCode::Refused,
                "current native editor session required",
            ));
        }
        self.open_session(path)
    }

    /// Apply the already-authorized operation to the actual native editor.
    /// A trusted native caller must hold the exact live owner permit for this
    /// callback, with the current project selection and actual track locks.
    /// This method is deliberately absent from Request, UniFFI and the model
    /// tool schema. It cannot open, copy, or fall back to a headless session.
    pub fn apply_native_window_guarded(
        &mut self,
        path: &str,
        expected_session: u64,
        expected_revision: u64,
        command: DocCommand,
        locked_tracks: &std::collections::HashSet<String>,
        media: &concat_host::agent_media::ExactMediaChecks,
    ) -> Result<EditorView, ApiError> {
        self.owned_writable(path)?;
        let current = self.native_window_session(path)?;
        current
            .check_revision(expected_session, expected_revision)
            .map_err(refused)?;
        media
            .recheck(&current.document(), &command)
            .map_err(refused)?;
        let session = self.session_mut(path)?;
        let change = session
            .apply_guarded(&command, locked_tracks, expected_session, expected_revision)
            .map_err(refused)?;
        Ok(view_of(session, change.applied.created))
    }

    // New derived edits may create files before applying a command. Do not
    // grant them access to a borrowed window without an atomic guarded path.
    fn owned_writable(&self, path: &str) -> Result<(), ApiError> {
        let session = self.open_session(path)?;
        self.writable(session.path())
    }

    /// The open project's titles, captions and shapes as the pictures the
    /// compositor draws, for an embedder that shows the edit itself: each
    /// painted in memory at the timeline's own size - once, whatever size
    /// the preview is drawn at - and held in the process's reader pool
    /// under a name no file has, which any monitor of this process reads.
    /// Only the ones not painted yet are painted; an edit to one caption
    /// paints that one. Add them to [`Session::flattened_clips`], which
    /// leaves them out.
    pub fn title_pictures(&self, path: &str) -> Result<Vec<ExportClip>, ApiError> {
        let session = self.session(path)?;
        self.title_pictures_for(&session)
    }

    fn title_pictures_for(
        &self,
        session: &concat_host::session::SessionSnapshot,
    ) -> Result<Vec<ExportClip>, ApiError> {
        let frame = session.frame();
        let (width, height) = checked_size(frame.width.get(), frame.height.get())?;
        Ok(self.hold_titles(self.titles.clips_live(&session.document(), width, height)))
    }

    /// Build the committed phone picture and its effect targets together.
    /// Retain the same Arc the renderer receives, including painted titles.
    pub fn effect_preview(&self, path: &str) -> Result<EffectPreview, ApiError> {
        let session = self.open_session(path)?;
        let doc = session.document();
        let mut slots = BTreeMap::new();
        let mut clips = doc.view.showing.map_or_else(Vec::new, |sequence| {
            concat_export::flatten::indexed_clips(
                &doc,
                sequence,
                None,
                Some(Path::new(session.path())),
                |id, slot| {
                    slots.insert(id, slot);
                },
            )
        });
        let frame = session.frame();
        let (w, h) = checked_size(frame.width.get(), frame.height.get())?;
        let titles = self.titles.clips_live(&doc, w, h);
        for (index, title) in titles.iter().enumerate() {
            slots.insert(title.clip_id, clips.len() + index);
        }
        clips.extend(self.hold_titles(titles));
        Ok(EffectPreview {
            session: session.session_id(),
            revision: session.revision(),
            slots,
            clips: Arc::new(clips),
        })
    }

    /// Paint a phone text edit on a disposable document. No session change,
    /// undo entry, save or export can observe the unconfirmed text.
    /// During a size drag the command paints the gesture's reference size.
    /// Scale its cached picture and hit box together until the exact edit arrives.
    pub fn preview_titles(
        &self,
        path: &str,
        command: &Command,
        drag: Option<(Option<&str>, TextDrag)>,
    ) -> Result<(Vec<ExportClip>, Vec<ClipBounds>), ApiError> {
        let session = self.open_session(path)?;
        let frame = session.frame();
        let (width, height) = checked_size(frame.width.get(), frame.height.get())?;
        let document = session.document();
        let edit = wire::to_doc(&document, command).map_err(ApiError::invalid)?;
        let (draft, applied) = concat_doc::commands::made(&document, &edit)
            .map_err(|error| refused(error.to_string()))?;
        let target = match drag.as_ref() {
            Some((Some(id), _)) => Some(
                id.parse::<ItemId>()
                    .map_err(|_| ApiError::invalid("invalid text clip"))?,
            ),
            Some((None, _)) => applied.created.and_then(|id| id.typed()),
            None => None,
        };
        let mut titles = match (target, &drag) {
            (Some(id), Some((_, TextDrag::Repaint(w, h)))) => {
                self.titles
                    .clips_dragging(&draft, (width, height), id, (*w, *h))
            }
            _ => self.titles.clips_live(&draft, width, height),
        };
        let mut bounds = Self::title_bounds(&titles, width, height);
        if let (Some(target), Some((_, TextDrag::Resize(ratio)))) = (target, drag) {
            if !ratio.is_finite() || !(0.01..=40.0).contains(&ratio) {
                return Err(ApiError::invalid("invalid text preview scale".to_owned()));
            }
            for title in titles.iter_mut().filter(|title| title.clip_id == target) {
                title.clip.scale *= ratio;
            }
            let target = target.to_string();
            if let Some(b) = bounds.iter_mut().find(|b| b.clip_id == target) {
                b.width *= ratio;
                b.height *= ratio;
                b.offset_x *= ratio;
                b.offset_y *= ratio;
            }
        }
        Ok((self.hold_titles(titles), bounds))
    }

    /// Flatten an ephemeral slider edit with the same timing, effects and
    /// validation as a committed command, without entering session history.
    pub fn preview_clips(
        &self,
        path: &str,
        command: &Command,
        sound_only: bool,
    ) -> Result<Vec<ExportClip>, ApiError> {
        let session = self.open_session(path)?;
        let document = session.document();
        let edit = wire::to_doc(&document, command).map_err(ApiError::invalid)?;
        let (draft, _) = concat_doc::commands::made(&document, &edit)
            .map_err(|error| refused(error.to_string()))?;
        let Some(sequence) = draft.view.showing else {
            return Ok(Vec::new());
        };
        let mut clips =
            concat_export::flatten::clips(&draft, sequence, Some(Path::new(session.path())));
        if !sound_only {
            let frame = session.frame();
            let (w, h) = checked_size(frame.width.get(), frame.height.get())?;
            clips.extend(self.hold_titles(self.titles.clips_live(&draft, w, h)));
        }
        Ok(clips)
    }

    fn hold_titles(&self, titles: Vec<concat_host::TitleClip>) -> Vec<ExportClip> {
        titles
            .into_iter()
            .map(|title| {
                if let Some(held) = title.held {
                    self.monitor.hold_sparse(Path::new(&title.clip.path), held);
                }
                title.clip
            })
            .collect()
    }

    fn session_mut(&mut self, path: &str) -> Result<&mut Session, ApiError> {
        self.sessions
            .get_mut(&key_of(path))
            .ok_or_else(|| not_open(path))
    }
}

/// Render a timeline strip without borrowing an editor session. Native phone
/// previews can opt into the pixel-bounded sampler used for timeline glances.
pub fn filmstrip(
    file: &str,
    from: Option<f64>,
    to: Option<f64>,
    count: u32,
    height: u32,
    glance: bool,
) -> Result<Picture, ApiError> {
    let sample = if glance {
        media::filmstrip_glance
    } else {
        media::filmstrip_between
    };
    let strip = sample(
        file,
        from.unwrap_or(0.0),
        to.unwrap_or(f64::INFINITY),
        count,
        height,
    )
    .map_err(ApiError::failed)?;
    let mut png = Vec::new();
    encode_png(&mut png, strip.width(), strip.height(), strip.pixels())
        .map_err(|error| ApiError::failed(format!("could not encode the strip: {error}")))?;
    Ok(Picture {
        width: strip.width(),
        height: strip.height(),
        png: base64::engine::general_purpose::STANDARD.encode(png),
    })
}

/// [`Request::MediaPeaks`]: the file's outline, gathered down to
/// `per_second` slices a second. Native callers resolve the optional project
/// through the open session before releasing their editor lock.
pub fn peaks(
    file: &str,
    stream: Option<u32>,
    project: Option<&str>,
    per_second: Option<f32>,
) -> Result<PeaksInfo, ApiError> {
    let peaks = media::peaks(file, stream, project).map_err(ApiError::failed)?;
    Ok(gather_peaks(
        &peaks.min,
        &peaks.max,
        peaks.buckets_per_second,
        per_second.unwrap_or(20.0),
    ))
}

/// Slices of `own` a second gathered into `wanted` a second, each the
/// lowest and highest of the slices it covers. Never finer than `own`.
fn gather_peaks(min: &[f32], max: &[f32], own: f32, wanted: f32) -> PeaksInfo {
    let wanted = wanted.clamp(1.0, own.max(1.0));
    let step = (own / wanted).max(1.0) as f64;
    let total = min.len().min(max.len());
    let slices = ((total as f64) / step).ceil() as usize;
    let mut out_min = Vec::with_capacity(slices);
    let mut out_max = Vec::with_capacity(slices);
    for slice in 0..slices {
        let first = (slice as f64 * step) as usize;
        let last = (((slice + 1) as f64 * step) as usize)
            .min(total)
            .max(first + 1);
        let low = min[first..last].iter().copied().fold(0.0_f32, f32::min);
        let high = max[first..last].iter().copied().fold(0.0_f32, f32::max);
        out_min.push(low);
        out_max.push(high);
    }
    PeaksInfo {
        min: out_min,
        max: out_max,
        per_second: (own as f64 / step) as f32,
    }
}

/// What a job's end calls for: nothing, where the job said itself how it
/// went, and the event `failed` makes where it panicked and could not.
/// Without it whoever started the job waits for its last event for ever.
fn died(
    events: &EventSink,
    started: &Started,
    failed: impl FnOnce(String, String, ApiError) -> Event + Send + 'static,
) -> impl FnOnce(concat_host::jobs::sched::Outcome<(), std::convert::Infallible>) + Send + 'static {
    let events = Arc::clone(events);
    let (job, path) = (started.job.clone(), started.path.clone());
    move |outcome| {
        if let concat_host::jobs::sched::Outcome::Panicked(message) = outcome {
            let error = ApiError::failed(format!("It stopped unexpectedly: {message}"));
            events(failed(job, path, error));
        }
    }
}

/// A job's halt as the error its failed event carries.
fn halt_error(halt: Halt, cancelled: &str) -> ApiError {
    match halt {
        Halt::Cancelled => ApiError::new(ErrorCode::Cancelled, cancelled),
        Halt::Failed(message) => ApiError::failed(message),
    }
}

/// The jobs the API has begun, by name, with the scheduler's ticket for
/// each.
#[derive(Default)]
struct Jobs {
    minted: u64,
    running: Vec<(String, concat_host::jobs::sched::Ticket)>,
}

impl Jobs {
    /// The next name.
    fn mint(&mut self) -> String {
        self.minted += 1;
        format!("j{}", self.minted)
    }

    /// Forgets the jobs that have ended. One that ended without its last
    /// event - a panic in the render - is booked as failed.
    fn reap(&mut self, book: &job::Book) {
        self.running.retain(|(name, ticket)| {
            let ended = ticket.is_finished();
            if ended {
                book.abandon(name);
            }
            !ended
        });
    }

    /// Waits for the rest.
    fn finish(&mut self) {
        for (_, ticket) in self.running.drain(..) {
            while ticket.wait(std::time::Duration::from_secs(60)).is_none() {}
        }
    }
}

/// Where an export is drawn.
enum Render {
    /// In this process, from the request made here.
    Here(Box<ExportRequest>),
    /// In a worker of [`concat_host::export_apart::program`], from the
    /// order it makes its request from; in this process if none starts.
    Apart(Box<concat_host::export_apart::Order>),
}

/// An export in flight: everything its thread needs, owned.
struct ExportJob {
    name: String,
    path: String,
    render: Render,
    width: u32,
    height: u32,
    masks: Vec<(String, AnalyseRequest)>,
    cutouts: Arc<Cutouts>,
    steadies: Vec<(String, StabilizeRequest)>,
    stabilizers: Arc<Stabilizers>,
    events: EventSink,
}

impl ExportJob {
    /// The whole job, start to end, on the thread it is called from. The
    /// slot is held until this returns, so the next export waits its turn.
    fn run(self, slot: concat_host::jobs::Job) {
        let outcome = self
            .masks(&slot)
            .and_then(|()| self.steadies(&slot))
            .and_then(|()| self.draw(&slot));
        let event = match outcome {
            Ok(output) => Event::ExportDone {
                job: self.name.clone(),
                path: self.path.clone(),
                output,
                width: self.width,
                height: self.height,
            },
            // Which of the two it was is the job's own answer: the flag
            // may be raised a moment after a failure, and a failure's words
            // may say anything.
            Err(halt) => Event::ExportFailed {
                job: self.name.clone(),
                path: self.path.clone(),
                error: match halt {
                    Halt::Cancelled => {
                        ApiError::new(ErrorCode::Cancelled, "The export was cancelled")
                    }
                    Halt::Failed(message) => ApiError::failed(message),
                },
            },
        };
        (self.events)(event);
    }

    /// The render itself, where [`Render`] says.
    fn draw(&self, slot: &concat_host::jobs::Job) -> Result<String, Halt> {
        let mut progress = |progress: export::Progress| {
            (self.events)(Event::progress(&self.name, &self.path, progress));
        };
        let order = match &self.render {
            Render::Here(request) => {
                return export::run(request, slot.cancel_flag(), progress);
            }
            Render::Apart(order) => order,
        };
        // The idle preview decoders let go first, as the window's export
        // does: the chip has few decoder sessions, and the worker's own
        // decoders need them.
        concat_host::scheduler()
            .pool()
            .close_idle(std::time::Duration::ZERO);
        if let Some(program) = concat_host::export_apart::program()
            && let Some(result) =
                concat_host::export_apart::run(program, order, slot.cancel_flag(), &mut progress)
        {
            return result;
        }
        concat_host::export_apart::run_here(order, slot.cancel_flag(), &mut progress)
    }

    /// Runs every cutout analysis the timeline still needs, one after the
    /// other, so the render that follows cuts every clip it should.
    fn masks(&self, slot: &concat_host::jobs::Job) -> Result<(), Halt> {
        for (media_id, request) in &self.masks {
            if slot.cancelled() {
                return Err(Halt::Cancelled);
            }
            self.cutouts.analyse(request, &mut |progress| {
                let (fetching, fraction) = match progress {
                    cutout::Progress::Fetching { received, total } => {
                        (true, received as f32 / total.max(1) as f32)
                    }
                    cutout::Progress::Analysing(fraction) => (false, fraction),
                };
                (self.events)(Event::CutoutProgress {
                    job: self.name.clone(),
                    path: self.path.clone(),
                    media_id: media_id.clone(),
                    fetching,
                    fraction,
                });
            })?;
        }
        Ok(())
    }
}

impl ExportJob {
    /// Measures every stabilized clip's media the timeline still needs,
    /// one after the other, so the render that follows steadies every
    /// clip it should.
    fn steadies(&self, slot: &concat_host::jobs::Job) -> Result<(), Halt> {
        for (media_id, request) in &self.steadies {
            if slot.cancelled() {
                return Err(Halt::Cancelled);
            }
            self.stabilizers.analyse(request, &mut |fraction| {
                (self.events)(Event::StabilizeProgress {
                    job: self.name.clone(),
                    path: self.path.clone(),
                    media_id: media_id.clone(),
                    fraction,
                });
            })?;
        }
        Ok(())
    }
}

/// The frame a project is shown by when it names no cover: a quarter of
/// the way in, and never past two seconds, so a long edit is known by its
/// opening rather than by some middle.
fn early_frame(length: f64) -> f64 {
    (length * 0.25).clamp(0.0, 2.0)
}

/// A picture from disk as a `width` × `height` cover: fitted to fill it,
/// cut at the edges that spill, as a card crops.
fn picture_cover(file: &str, width: u32, height: u32) -> Result<Vec<u8>, ApiError> {
    let summary = media::probe(file).map_err(ApiError::failed)?;
    let video = summary
        .video
        .ok_or_else(|| ApiError::invalid(format!("{file} has no picture")))?;
    let aspect = f64::from(video.width.max(1)) / f64::from(video.height.max(1));
    // Decoded just wide enough that its height covers the frame's too.
    let across = (f64::from(height) * aspect).ceil().max(f64::from(width)) as u32;
    let still = media::still_at(file, 0.0, across).map_err(ApiError::failed)?;
    let (sw, sh) = (still.width(), still.height());
    let scale = (f64::from(sw) / f64::from(width)).min(f64::from(sh) / f64::from(height));
    let left = (f64::from(sw) - f64::from(width) * scale) / 2.0;
    let top = (f64::from(sh) - f64::from(height) * scale) / 2.0;
    let mut pixels = Vec::with_capacity(width as usize * height as usize * 4);
    for y in 0..height {
        let sy = ((top + (f64::from(y) + 0.5) * scale) as u32).min(sh - 1);
        for x in 0..width {
            let sx = ((left + (f64::from(x) + 0.5) * scale) as u32).min(sw - 1);
            pixels.extend_from_slice(&still.pixel(sx, sy).unwrap_or([0, 0, 0, 255]));
        }
    }
    Ok(pixels)
}

/// [`Request::ShapesList`]: every Stickers card with the look it places.
fn shape_cards() -> Vec<ShapeCard> {
    wire::shape_cards()
        .into_iter()
        .map(|(id, style)| ShapeCard { id, style })
        .collect()
}

/// The view a reply carries: the document as its file writes it, the
/// history's state, the settings, and the id an edit made.
/// A caption lane of the document, by its id.
fn lane_of(document: &Model, id: &str) -> Result<dm::LaneId, ApiError> {
    let no_lane = || ApiError::invalid(format!("no caption lane {id}"));
    let lane: dm::LaneId = id.parse().map_err(|_| no_lane())?;
    document
        .lanes
        .get(lane)
        .filter(|l| l.captions.is_some())
        .map(|_| lane)
        .ok_or_else(no_lane)
}

/// Snapshot a session for the editor, including the ID created by the last command if any.
pub fn view_of(session: &Session, created: Option<AnyId>) -> EditorView {
    let frame = session.frame();
    EditorView {
        created_path: None,
        session_id: session.session_id(),
        revision: session.revision(),
        project: document_json(&session.document()),
        can_undo: session.can_undo(),
        can_redo: session.can_redo(),
        settings: SettingsView {
            name: session.name().to_owned(),
            width: frame.width.get(),
            height: frame.height.get(),
            rate_num: i64::from(frame.rate.num()),
            rate_den: i64::from(frame.rate.den()),
        },
        created_id: created.map(|id| id.to_string()),
    }
}

/// Prepare one owned edit without committing any intermediate mutation.
fn owned_command(document: &Document<Model>, command: &Command) -> Result<DocCommand, ApiError> {
    fn visit(
        draft: &mut concat_doc::Draft<Model>,
        command: &Command,
        depth: usize,
        budget: &mut usize,
    ) -> Result<DocCommand, ApiError> {
        if depth > 16 || *budget == 0 {
            return Err(ApiError::invalid("Edit batch exceeds its limit"));
        }
        *budget -= 1;
        if let Command::Batch { commands } = command {
            let commands = commands
                .iter()
                .map(|c| visit(draft, c, depth + 1, budget))
                .collect::<Result<Vec<_>, _>>()?;
            return Ok(DocCommand::Batch { commands });
        }
        if let Command::SetCover {
            cover: Some(wire::Cover::Picture { path: file }),
        } = command
        {
            let present = draft.tables().media.iter().find(|(_, m)| m.path == *file);
            if let Some((_, m)) = present {
                if m.kind != dm::MediaKind::Image || m.placeholder {
                    return Err(ApiError::invalid("Cover must name a real still image"));
                }
            } else {
                let media = media::probe(file).map_err(ApiError::failed)?.to_new_media();
                if media.kind != dm::MediaKind::Image || media.placeholder {
                    return Err(ApiError::invalid("Cover must be a still image"));
                }
                let add = DocCommand::AddMedia { media };
                concat_doc::commands::apply(draft, &add).map_err(|e| refused(e.to_string()))?;
                let cover = wire::to_doc(draft.tables(), command).map_err(ApiError::invalid)?;
                concat_doc::commands::apply(draft, &cover).map_err(|e| refused(e.to_string()))?;
                return Ok(DocCommand::Batch {
                    commands: vec![add, cover],
                });
            }
        }
        let native = wire::to_doc(draft.tables(), command).map_err(ApiError::invalid)?;
        concat_doc::commands::apply(draft, &native).map_err(|e| refused(e.to_string()))?;
        Ok(native)
    }
    let mut draft = document.begin("Prepare owned edit", concat_doc::Origin(0));
    let mut budget = 1024;
    visit(&mut draft, command, 0, &mut budget)
}

/// A document as the JSON its file is.
fn document_json(document: &Document<Model>) -> serde_json::Value {
    serde_json::from_str(&concat_doc::file::write(document)).unwrap_or_default()
}

/// What a clip is, as a file's clip: video, sound or still.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum ClipKind {
    Video,
    Audio,
    Image,
}

/// A clip, in the seconds the API speaks.
struct Facts {
    id: ItemId,
    kind: Option<ClipKind>,
    media: Option<dm::Media>,
    stream: Option<u32>,
    start: f64,
    duration: f64,
    source_start: f64,
    speed: f64,
    forward_linear: bool,
}

/// How [`Request::CaptionsPlace`] lays its captions out, as asked.
struct CaptionLayout<'a> {
    replacements: &'a [(String, String)],
    placement: Option<&'a str>,
    size: Option<&'a str>,
    style: Option<&'a str>,
    layout: Option<message::CaptionLayoutChange>,
}

/// [`Request::CaptionsPlace`]'s layout, as the engine takes it over a
/// style's; a count out of reason is refused.
fn caption_layout_change(
    layout: Option<message::CaptionLayoutChange>,
) -> Result<concat_host::captions::LayoutChange, ApiError> {
    let layout = layout.unwrap_or_default();
    let check = |name: &str, value: Option<u32>, low: u32, high: u32| match value {
        Some(value) if !(low..=high).contains(&value) => Err(ApiError::invalid(format!(
            "layout.{name} is {value}: from {low} to {high}"
        ))),
        _ => Ok(value),
    };
    Ok(concat_host::captions::LayoutChange {
        chars_per_line: check("charsPerLine", layout.chars_per_line, 1, 200)?,
        lines: check("linesPerScreen", layout.lines_per_screen, 1, 6)?,
        words_per_line: check("wordsPerLine", layout.words_per_line, 0, 50)?,
    })
}

impl Api {
    /// [`Request::CaptionsStyles`]: every caption style at the medium
    /// size, built-in first, each with its card, in `language`.
    fn caption_styles(&self, language: &str) -> Vec<CaptionStyleInfo> {
        let size = concat_host::captions::CAPTION_SIZES[1];
        let path = |path: &std::path::Path| path.to_string_lossy().into_owned();
        concat_host::caption_styles::all(&self.dirs)
            .iter()
            .map(|style| {
                let sample = style
                    .sample(language)
                    .unwrap_or(concat_host::titles::CARD_LINE);
                // A card that cannot be painted is left out; the style
                // is still there to place.
                let card = self.titles.caption_card(style, sample).ok();
                let motion = style
                    .look
                    .word_looks
                    .as_ref()
                    .and_then(|looks| looks.motion.as_ref());
                CaptionStyleInfo {
                    id: style.id.clone(),
                    name: style.name(language).to_owned(),
                    name_key: style.name_key.clone(),
                    layout: message::CaptionLayoutInfo {
                        chars_per_line: style.layout.chars_per_line,
                        lines_per_screen: style.layout.lines,
                        words_per_line: style.layout.words_per_line,
                        max_seconds: style.layout.max_seconds,
                    },
                    look: wire::TextStyle::of(&style.title(size)),
                    sample: sample.to_owned(),
                    preview: card.as_ref().map(|card| path(&card.still)),
                    frames: card
                        .map(|card| {
                            card.frames
                                .iter()
                                .map(|frame| message::CaptionCardFrame {
                                    base: path(&frame.base),
                                    word: frame.word.as_deref().map(path),
                                    focus: frame.focus,
                                })
                                .collect()
                        })
                        .unwrap_or_default(),
                    motion: motion.and_then(|motion| match motion.kind {
                        concat_doc::model::WordMotionKind::Pop => Some("pop".to_owned()),
                        concat_doc::model::WordMotionKind::Bounce => Some("bounce".to_owned()),
                        concat_doc::model::WordMotionKind::Rise => Some("rise".to_owned()),
                        concat_doc::model::WordMotionKind::Fade => Some("fade".to_owned()),
                        concat_doc::model::WordMotionKind::Unknown(_) => None,
                    }),
                    motion_seconds: motion.map(|motion| motion.seconds),
                }
            })
            .collect()
    }
}

/// The segments as captions in `layout`: each run of segments with words
/// laid out afresh from the words, each without placed as it is. A
/// segment's words are its text's: a word corrected or added since it was
/// heard is timed between the words either side of it.
fn resplit(
    segments: &[CaptionSegment],
    split: concat_speech::words::Layout,
) -> Vec<concat_speech::transcribe::Segment> {
    use concat_speech::transcribe::Segment;
    use concat_speech::words::captions;
    let mut out = Vec::new();
    let mut words = Vec::new();
    for segment in segments {
        match segment.words.as_deref() {
            Some(heard) if !heard.is_empty() => words.extend(segment_words(segment, heard)),
            _ => {
                out.extend(captions(&std::mem::take(&mut words), split));
                out.push(Segment {
                    start: segment.start,
                    end: segment.end,
                    text: segment.text.clone(),
                    words: Vec::new(),
                });
            }
        }
    }
    out.extend(captions(&words, split));
    out
}

/// A segment's text as words timed by those heard: a word as it was heard
/// keeps its times, and the rest share out the time between the kept
/// words either side - the segment's ends, past the first or last - by
/// their length.
fn segment_words(
    segment: &CaptionSegment,
    heard: &[CaptionWord],
) -> Vec<concat_speech::words::Word> {
    use concat_doc::model::{TimedWord, join_words, realign_words, word_spans};
    let heard: Vec<&CaptionWord> = heard
        .iter()
        .filter(|word| {
            !word.text.trim().is_empty() && word.start.is_finite() && word.end.is_finite()
        })
        .collect();
    let (joined, spans) = join_words(heard.iter().map(|word| word.text.trim()));
    let timed: Vec<TimedWord> = heard
        .iter()
        .zip(spans)
        .map(|(word, (from, to))| TimedWord {
            start: word.start,
            end: word.end.max(word.start),
            from,
            to,
            keyword: word.keyword,
        })
        .collect();
    let kept = realign_words(&joined, &timed, &segment.text);
    let tokens = word_spans(&segment.text);
    // Each of the text's words with its times, where it kept them.
    let times: Vec<Option<(f64, f64)>> = tokens
        .iter()
        .map(|(_, from, _)| {
            kept.iter()
                .find(|word| word.from == *from)
                .map(|word| (word.start, word.end))
        })
        .collect();
    let mut out: Vec<concat_speech::words::Word> = Vec::with_capacity(tokens.len());
    let mut at = 0;
    while at < tokens.len() {
        if let Some((start, end)) = times[at] {
            let keyword = kept
                .iter()
                .find(|word| word.from == tokens[at].1)
                .is_some_and(|word| word.keyword);
            out.push(concat_speech::words::Word {
                start,
                end,
                text: tokens[at].0.clone(),
                confidence: 1.0,
                keyword,
            });
            at += 1;
            continue;
        }
        // A run of words without times, between the kept ones around it.
        let gap_end = (at..tokens.len())
            .find(|&next| times[next].is_some())
            .unwrap_or(tokens.len());
        let from = out.last().map_or(segment.start, |word| word.end);
        let to = times
            .get(gap_end)
            .copied()
            .flatten()
            .map_or(segment.end, |(start, _)| start)
            .max(from);
        let lengths: Vec<usize> = tokens[at..gap_end]
            .iter()
            .map(|(text, _, _)| text.chars().count())
            .collect();
        let total = lengths.iter().sum::<usize>().max(1) as f64;
        let mut start = from;
        for (token, length) in tokens[at..gap_end].iter().zip(lengths) {
            let end = start + (to - from) * length as f64 / total;
            out.push(concat_speech::words::Word {
                start,
                end,
                text: token.0.clone(),
                confidence: 0.0,
                keyword: false,
            });
            start = end;
        }
        at = gap_end;
    }
    out
}

/// [`Request::CaptionsPlace`] and [`Request::CaptionsImport`]'s look: where
/// the captions sit and how big they are, as the sheet names them.
fn caption_look(placement: Option<&str>, size: Option<&str>) -> Result<(f64, f64), ApiError> {
    use concat_host::captions::{CAPTION_OFFSETS, CAPTION_SIZES};
    let offset = match placement.unwrap_or("bottom") {
        "bottom" => CAPTION_OFFSETS[0],
        "middle" => CAPTION_OFFSETS[1],
        "top" => CAPTION_OFFSETS[2],
        other => {
            return Err(ApiError::invalid(format!(
                "unknown placement {other:?}: top, middle or bottom"
            )));
        }
    };
    let font_size = match size.unwrap_or("medium") {
        "small" => CAPTION_SIZES[0],
        "medium" => CAPTION_SIZES[1],
        "large" => CAPTION_SIZES[2],
        other => {
            return Err(ApiError::invalid(format!(
                "unknown size {other:?}: small, medium or large"
            )));
        }
    };
    Ok((offset, font_size))
}

/// The clip `clip_id` names, in seconds.
fn facts(document: &Model, clip_id: &str) -> Result<Facts, ApiError> {
    let no_clip = || ApiError::invalid(format!("no clip {clip_id} on the timeline"));
    let id: ItemId = clip_id.parse().map_err(|_| no_clip())?;
    let item = document.items.get(id).ok_or_else(no_clip)?;
    let lane = document.lanes.get(item.lane).ok_or_else(no_clip)?;
    if Some(lane.sequence) != document.view.showing {
        return Err(no_clip());
    }
    let start = item.start.display_seconds();
    let duration = concat_doc::TickDur::from(item.len).display_seconds();
    let (mut kind, mut media, mut stream, mut source_start, mut speed) =
        (None, None, None, 0.0, 1.0);
    let mut forward_linear = true;
    if let dm::Content::Media(cut) = &item.content {
        let file = document
            .media
            .get(cut.media)
            .map(|file| file.as_ref().clone());
        kind = file
            .as_ref()
            .and_then(|file| match (&file.kind, &cut.take) {
                (dm::MediaKind::Audio, _) | (_, dm::Take::Sound) => Some(ClipKind::Audio),
                (dm::MediaKind::Image, _) => Some(ClipKind::Image),
                (dm::MediaKind::Video, _) => Some(ClipKind::Video),
                _ => None,
            });
        media = file;
        stream = cut.stream;
        let from = cut
            .time
            .source_of(item.offset)
            .map_or(0.0, |t| t.display_seconds());
        let to = cut
            .time
            .source_of(item.offset + item.len)
            .map_or(from, |t| t.display_seconds());
        forward_linear = matches!(cut.time, dm::TimeMap::Linear { .. }) && to >= from;
        source_start = from.min(to);
        if duration > 0.0 {
            speed = ((to - from) / duration).abs();
        }
    }
    Ok(Facts {
        id,
        kind,
        media,
        stream,
        start,
        duration,
        source_start,
        speed,
        forward_linear,
    })
}

/// [`Request::CatalogueList`]: the built-in packages plus whatever
/// [`Catalogue::install`] added, in id order.
fn catalogue(kind: Option<&str>) -> Result<Vec<PackageInfo>, ApiError> {
    let kind = match kind {
        None => None,
        Some("effect") => Some(Kind::Effect),
        Some("filter") => Some(Kind::Filter),
        Some("audio") => Some(Kind::Audio),
        Some("transition") => Some(Kind::Transition),
        Some("generator") => Some(Kind::Generator),
        Some(other) => {
            return Err(ApiError::invalid(format!(
                "{other:?} is not a kind: effect, filter, audio, transition or generator"
            )));
        }
    };
    let mut packages: Vec<PackageInfo> = Catalogue::builtin()
        .packages()
        .filter(|package| kind.is_none_or(|kind| package.kind() == kind))
        .map(|package| {
            let meta = &package.manifest.effect;
            PackageInfo {
                id: meta.id.clone(),
                name: meta.name.clone(),
                kind: format!("{:?}", meta.kind).to_ascii_lowercase(),
                category: meta.category.clone(),
                description: meta.description.clone(),
                intensity: meta.intensity.clone(),
                params: package
                    .manifest
                    .params
                    .iter()
                    .map(|param| ParamInfo {
                        key: param.key.clone(),
                        label: param.label.clone(),
                        kind: format!("{:?}", param.kind).to_ascii_lowercase(),
                        min: param.min,
                        max: param.max,
                        default: param.default,
                        step: param.step,
                        unit: param.unit.clone(),
                        animate: param.animate,
                        values: param.values.clone(),
                        labels: param.labels.clone(),
                    })
                    .collect(),
            }
        })
        .collect();
    packages.sort_by(|left, right| left.id.cmp(&right.id));
    Ok(packages)
}

/// The key a project folder is held under: its canonical path where the
/// folder exists, so `.` and an absolute spelling of it are one session,
/// and the path as given where it does not yet.
impl Drop for Api {
    /// The register is shared with an embedder that outlives this API:
    /// what it held open is given back.
    fn drop(&mut self) {
        for key in self.sessions.keys() {
            self.open.release(key);
        }
    }
}

/// A frame size a caller may ask for, or why not.
fn checked_size(width: u32, height: u32) -> Result<(u32, u32), ApiError> {
    if width == 0 || height == 0 {
        return Err(ApiError::invalid("A frame needs a width and a height"));
    }
    if width > MAX_SIDE || height > MAX_SIDE {
        return Err(ApiError::invalid(format!(
            "{width}×{height} is over {MAX_SIDE} a side"
        )));
    }
    Ok((width, height))
}

/// A frame rate a caller may ask for, or why not.
fn checked_rate(num: i64, den: i64) -> Result<(), ApiError> {
    if num <= 0 || den <= 0 {
        return Err(ApiError::invalid(
            "A frame rate needs a positive numerator and denominator",
        ));
    }
    if num as f64 / den as f64 > MAX_RATE {
        return Err(ApiError::invalid(format!(
            "{num}/{den} is over {MAX_RATE} frames a second"
        )));
    }
    Ok(())
}

/// `path` with its symlinks resolved as far as it exists: the deepest
/// ancestor that is there, canonicalised, with the rest appended. A file
/// not written yet still says where it would land.
fn resolved(path: &Path) -> PathBuf {
    let mut existing = path;
    let mut rest: Vec<std::ffi::OsString> = Vec::new();
    loop {
        if let Ok(real) = existing.canonicalize() {
            let mut out = real;
            for part in rest.iter().rev() {
                out.push(part);
            }
            return out;
        }
        match (existing.parent(), existing.file_name()) {
            (Some(parent), Some(name)) if !parent.as_os_str().is_empty() => {
                rest.push(name.to_owned());
                existing = parent;
            }
            _ => return path.to_path_buf(),
        }
    }
}

fn key_of(path: &str) -> String {
    std::fs::canonicalize(path)
        .map(|canonical| canonical.to_string_lossy().into_owned())
        .unwrap_or_else(|_| path.to_owned())
}

fn not_open(path: &str) -> ApiError {
    ApiError::new(
        ErrorCode::NotOpen,
        format!("{path} is not open - open it first"),
    )
}

/// The edit layer's no, as the code that says so.
fn refused(message: String) -> ApiError {
    ApiError::new(ErrorCode::Refused, message)
}

/// Writes RGBA pixels as a PNG, creating the folder above the file.
fn write_png(output: &Path, width: u32, height: u32, pixels: &[u8]) -> Result<(), ApiError> {
    let could_not = |error: &dyn std::fmt::Display| {
        ApiError::failed(format!("could not write {}: {error}", output.display()))
    };
    if let Some(parent) = output.parent()
        && !parent.as_os_str().is_empty()
    {
        std::fs::create_dir_all(parent).map_err(|error| {
            ApiError::failed(format!("could not create {}: {error}", parent.display()))
        })?;
    }
    let file = std::fs::File::create(output).map_err(|error| could_not(&error))?;
    encode_png(std::io::BufWriter::new(file), width, height, pixels)
        .map_err(|error| could_not(&error))
}

/// Encodes RGBA pixels as a PNG into `sink`.
fn encode_png(
    sink: impl std::io::Write,
    width: u32,
    height: u32,
    pixels: &[u8],
) -> Result<(), png::EncodingError> {
    let mut encoder = png::Encoder::new(sink, width, height);
    encoder.set_color(png::ColorType::Rgba);
    encoder.set_depth(png::BitDepth::Eight);
    let mut writer = encoder.write_header()?;
    writer.write_image_data(pixels)?;
    writer.finish()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wire::{MediaKind, NewMedia};
    use serde_json::json;
    use std::sync::Mutex;
    use std::sync::atomic::{AtomicBool, Ordering};

    /// A job that panics still says how it ended, to whoever listens and
    /// to whoever asks later.
    #[test]
    fn a_job_that_panics_says_it_failed() {
        let (mut api, _scratch, events) = api();
        let started = Started {
            job: api.jobs.mint(),
            path: "/project".to_owned(),
            output: String::new(),
        };
        let job = started.job.clone();
        api.background(
            started,
            "reading",
            || panic!("the page was blank"),
            |job, path, error| Event::SpeechFailed { job, path, error },
        )
        .expect("started");
        api.finish();
        match events.lock().expect("events").last() {
            Some(Event::SpeechFailed {
                job: named,
                path,
                error,
            }) => {
                assert_eq!((named.as_str(), path.as_str()), (job.as_str(), "/project"));
                assert!(error.message.contains("the page was blank"), "{error:?}");
            }
            other => panic!("ended with {other:?}"),
        }
        assert_eq!(
            api.book.status(&job).expect("known").state,
            JobState::Failed
        );
    }

    /// The document of the open project at `path`.
    fn doc(api: &Api, path: &str) -> Document<Model> {
        api.open_session(path).expect("open").document()
    }

    /// The items of the timeline showing, in order of their starts.
    fn clips(api: &Api, path: &str) -> Vec<(ItemId, dm::Item)> {
        let document = doc(api, path);
        let mut out: Vec<(ItemId, dm::Item)> = document
            .items
            .iter()
            .map(|(id, item)| (id, item.as_ref().clone()))
            .collect();
        out.sort_by_key(|(_, item)| item.start);
        out
    }

    fn secs(t: concat_doc::Tick) -> f64 {
        t.display_seconds()
    }

    fn long(l: concat_doc::TickLen) -> f64 {
        concat_doc::TickDur::from(l).display_seconds()
    }

    /// An API whose config and data live in a scratch folder that goes
    /// away with the test, and whose events pile up where a test can read
    /// them.
    fn api() -> (Api, tempfile::TempDir, Arc<Mutex<Vec<Event>>>) {
        let scratch = tempfile::tempdir().expect("scratch");
        let dirs = AppDirs {
            config: scratch.path().join("config"),
            data: scratch.path().join("data"),
        };
        let events = Arc::new(Mutex::new(Vec::new()));
        let sink = Arc::clone(&events);
        let api = Api::with_dirs(
            dirs,
            Arc::new(move |event| sink.lock().expect("events").push(event)),
        );
        (api, scratch, events)
    }

    fn ok(response: Response) -> Reply {
        match response {
            Response::Result(reply) => reply,
            Response::Error(error) => panic!("refused: {error}"),
        }
    }

    fn err(response: Response) -> ApiError {
        match response {
            Response::Result(_) => panic!("worked, unexpectedly"),
            Response::Error(error) => error,
        }
    }

    fn view(reply: Reply) -> EditorView {
        match reply {
            Reply::View(view) => *view,
            _ => panic!("not a view"),
        }
    }

    fn still(path: &str) -> NewMedia {
        NewMedia {
            path: path.to_owned(),
            name: "still.png".to_owned(),
            duration: None,
            kind: MediaKind::Image,
            width: Some(640),
            height: Some(360),
            frame_rate: None,
            frame_rate_fraction: None,
            video_codec: None,
            audio_codec: None,
            has_audio: false,
            audio_tracks: Vec::new(),
            origin: None,
            color_space: Default::default(),
        }
    }

    /// A project named `name` under the scratch folder, open.
    fn project(api: &mut Api, scratch: &tempfile::TempDir, name: &str) -> String {
        let location = scratch.path().to_string_lossy().into_owned();
        ok(api.dispatch(Request::ProjectCreate {
            location: location.clone(),
            name: name.to_owned(),
            video: None,
        }));
        scratch.path().join(name).to_string_lossy().into_owned()
    }

    #[test]
    fn title_preview_paints_without_changing_the_document_or_history() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Draft");
        let add: Command = serde_json::from_value(json!({
            "op": "addTextClip", "start": 0.0, "above": true,
            "style": { "content": "Hello", "fontSize": 0.05 }
        }))
        .unwrap();
        let (new_pictures, new_bounds) = api.preview_titles(&path, &add, None).unwrap();
        let (zoomed, boxes) = api
            .preview_titles(&path, &add, Some((None, TextDrag::Resize(1.6))))
            .unwrap();
        assert_eq!(zoomed[0].path, new_pictures[0].path);
        assert_eq!(zoomed[0].scale, new_pictures[0].scale * 1.6);
        assert_eq!(boxes[0].width, new_bounds[0].width * 1.6);
        assert_eq!(new_bounds.len(), 1);
        assert!(clips(&api, &path).is_empty());
        api.apply(&path, add.clone()).unwrap();
        let original = api.bounds(&path).unwrap();
        let (mixed, _) = api
            .preview_titles(&path, &add, Some((None, TextDrag::Repaint(320, 180))))
            .unwrap();
        assert_eq!(mixed.len(), 2);
        assert!(mixed.iter().any(|clip| clip.path == new_pictures[0].path));
        assert_eq!(
            mixed
                .iter()
                .filter(|clip| clip.media_width == Some(320))
                .count(),
            1
        );
        let before = document_json(&doc(&api, &path));
        let edit: Command = serde_json::from_value(json!({
            "op": "updateClip", "clipId": original[0].clip_id,
            "patch": { "text": { "content": "Hello", "fontSize": 0.1, "color": "#ff375f" } }
        }))
        .unwrap();
        let (pictures, resized) = api.preview_titles(&path, &edit, None).unwrap();
        let repaint = Some((
            Some(original[0].clip_id.as_str()),
            TextDrag::Repaint(640, 360),
        ));
        let (fast, boxes) = api.preview_titles(&path, &edit, repaint).unwrap();
        assert_eq!(fast[0].media_height, Some(360));
        assert_ne!(fast[0].path, pictures[0].path);
        assert!((boxes[0].height - resized[0].height).abs() < 0.005);
        assert_eq!(
            api.preview_titles(&path, &edit, None).unwrap().0[0].path,
            pictures[0].path
        );
        let (small, boxes) = api
            .preview_titles(
                &path,
                &edit,
                Some((Some(&original[0].clip_id), TextDrag::Resize(0.5))),
            )
            .unwrap();
        assert_eq!(small[0].path, pictures[0].path);
        assert_eq!(small[0].scale, pictures[0].scale * 0.5);
        assert_eq!(boxes[0].height, resized[0].height * 0.5);
        assert!(resized[0].width > original[0].width);
        assert_ne!(pictures[0].path, api.title_pictures(&path).unwrap()[0].path);
        for opacity in [0.0, 0.25, 0.9] {
            let fade: Command = serde_json::from_value(json!({
                "op": "updateClip", "clipId": original[0].clip_id,
                "patch": { "text": { "content": "Hello", "fontSize": 0.1, "color": "#ff375f", "opacity": opacity } }
            })).unwrap();
            let (faded, bounds) = api.preview_titles(&path, &fade, None).unwrap();
            assert_eq!(faded[0].path, pictures[0].path, "reuse the painted glyphs");
            assert_eq!(faded[0].opacity, opacity);
            assert_eq!(bounds, resized);
        }
        assert_eq!(api.bounds(&path).unwrap(), original);
        assert_eq!(document_json(&doc(&api, &path)), before);
        api.apply(&path, edit).unwrap();
        assert_eq!(api.bounds(&path).unwrap(), resized);
        api.undo(&path).unwrap();
        assert_eq!(api.bounds(&path).unwrap(), original);
        api.undo(&path).unwrap();
        assert!(clips(&api, &path).is_empty());
    }

    #[test]
    fn owned_edit_is_atomic_and_enforces_write_roots() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Owned");
        let original = view(ok(api.dispatch(Request::ProjectGet { path: path.clone() })));
        let cover = Command::SetCover {
            cover: Some(wire::Cover::Picture {
                path: scratch
                    .path()
                    .join("missing.png")
                    .to_string_lossy()
                    .into_owned(),
            }),
        };
        let batch = Command::Batch {
            commands: vec![Command::AddTrack { bottom: false }, cover],
        };
        assert!(api.apply(&path, batch).is_err());
        let unchanged = view(ok(api.dispatch(Request::ProjectGet { path: path.clone() })));
        assert_eq!(unchanged.project, original.project);
        assert_eq!(unchanged.revision, original.revision);
        let allowed = scratch.path().join("allowed");
        std::fs::create_dir(&allowed).unwrap();
        api.restrict_writes_to(vec![allowed]);
        assert!(
            api.apply_doc(&path, DocCommand::AddTrack { bottom: false })
                .is_err()
        );
        assert_eq!(
            view(ok(api.dispatch(Request::ProjectGet { path }))).project,
            original.project
        );
    }

    /// Slices gather to the asked resolution, each keeping the extremes of
    /// what it covers, and never finer than the file's own.
    #[test]
    fn peaks_gather_to_the_resolution_asked() {
        let min = [-0.1, -0.5, -0.2, -0.9, -0.3];
        let max = [0.2, 0.1, 0.8, 0.3, 0.4];
        let gathered = gather_peaks(&min, &max, 100.0, 50.0);
        assert_eq!(gathered.per_second, 50.0);
        assert_eq!(gathered.min, vec![-0.5, -0.9, -0.3]);
        assert_eq!(gathered.max, vec![0.2, 0.8, 0.4]);
        let same = gather_peaks(&min, &max, 100.0, 400.0);
        assert_eq!(same.min.len(), 5, "never finer than the file's own");
    }

    #[test]
    fn version_names_what_the_build_serves() {
        let (mut api, _scratch, _events) = api();
        let base = api.version();
        assert_eq!(base.api_version, API_VERSION);
        assert_eq!(
            base.capabilities,
            ["events", "captions", "models", "speech"].map(str::to_owned)
        );
        assert!(!base.capabilities.iter().any(|name| name == "gpu"));

        api.add_capability("json-rpc");
        api.add_capability("json-rpc");
        api.add_capability("unix-socket");
        let served = serde_json::to_value(ok(api.dispatch(Request::Version))).expect("JSON");
        assert_eq!(
            served["capabilities"],
            json!([
                "events",
                "captions",
                "models",
                "speech",
                "json-rpc",
                "unix-socket"
            ]),
            "each name once, in the order added"
        );
    }

    #[test]
    fn a_request_parses_by_method_and_carries_a_command_verbatim() {
        let request: Request = serde_json::from_value(json!({
            "method": "edit.apply",
            "path": "/p",
            "command": { "op": "addTextClip", "start": 1.5 }
        }))
        .expect("parses");
        assert_eq!(
            request,
            Request::EditApply {
                path: "/p".to_owned(),
                command: Box::new(Command::AddTextClip {
                    above: false,
                    track_id: None,
                    start: 1.5,
                    style: None,
                    duration: None,
                    offset_y: None,
                }),
            }
        );
    }

    #[test]
    fn a_response_is_a_result_or_an_error_object() {
        let worked = serde_json::to_value(Response::Result(Reply::Done(Done {}))).expect("json");
        assert_eq!(worked, json!({ "result": {} }));
        let refused =
            serde_json::to_value(Response::Error(ApiError::new(ErrorCode::Refused, "no")))
                .expect("json");
        assert_eq!(
            refused,
            json!({ "error": { "code": "refused", "message": "no" } })
        );
    }

    #[test]
    fn creation_identifies_its_session_even_if_recents_cannot_be_written() {
        let (mut api, scratch, _) = api();
        std::fs::create_dir_all(scratch.path().join("config/recents.json")).unwrap();
        let created = view(ok(api.dispatch(Request::ProjectCreate {
            location: scratch.path().to_string_lossy().into_owned(),
            name: "No recents".to_owned(),
            video: None,
        })));
        assert!(api.recents().is_empty());
        let path = created.created_path.expect("published folder");
        assert!(projects::is_project(Path::new(&path)));
        assert_eq!(
            api.open_session(&path).unwrap().session_id(),
            created.session_id
        );
    }

    #[test]
    fn create_edit_save_and_reopen_round_trip() {
        let (mut api, scratch, _) = api();
        let location = scratch.path().join("projects");
        std::fs::create_dir_all(&location).expect("location");
        let location = location.to_string_lossy().into_owned();

        let created = view(ok(api.dispatch(Request::ProjectCreate {
            location: location.clone(),
            name: "Round trip".to_owned(),
            video: Some(VideoSettings {
                canvas: None,
                width: 1080,
                height: 1920,
                rate_num: 60,
                rate_den: 1,
                color_space: Default::default(),
            }),
        })));
        assert_eq!(created.settings.width, 1080);
        assert_eq!(created.settings.height, 1920);
        assert_eq!(created.settings.rate_num, 60);
        let path = format!("{location}/Round trip");
        assert!(projects::is_project(Path::new(&path)));

        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        let media_id = added.created_id.expect("minted");
        let placed = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id,
                start: 2.0,
            }),
        })));
        assert!(placed.can_undo);
        assert_eq!(clips(&api, &path).len(), 1);

        ok(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: true,
        }));
        assert_eq!(
            err(api.dispatch(Request::ProjectGet { path: path.clone() })),
            not_open(&path)
        );

        let reopened = view(ok(api.dispatch(Request::ProjectOpen { path: path.clone() })));
        let held = clips(&api, &path);
        assert_eq!(held.len(), 1);
        assert_eq!(secs(held[0].1.start), 2.0);
        assert!(!reopened.can_undo, "history does not survive a save");

        let recents = match ok(api.dispatch(Request::ProjectList)) {
            Reply::Projects(list) => list,
            _ => panic!("not a list"),
        };
        assert_eq!(recents.len(), 1);
        assert_eq!(recents[0].name, "Round trip");
    }

    /// A clip's mask over the wire, as a caller writes it: put on through
    /// `updateClip`'s patch, its numbers keyed through `setClipKey`, and
    /// read back in the project the reply carries (#239).
    #[test]
    fn effect_preview_reuses_only_the_current_clip_and_revision() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Effects");
        let added = api
            .apply(
                &path,
                Command::AddMedia {
                    item: still("/nowhere/image.png"),
                },
            )
            .unwrap();
        let media_id = added.created_id.unwrap();
        let command = |id: &str, value: f64| -> Command {
            serde_json::from_value(json!({
                "op": "updateClip", "clipId": id, "patch": { "videoEffects": [{
                    "id": "concat.mono", "params": { "strength": value }
                }]}
            }))
            .unwrap()
        };
        let mut ids = Vec::new();
        for start in [0.0, 12.0] {
            let added = api
                .apply(
                    &path,
                    Command::AddClipAtFirstFree {
                        media_id: media_id.clone(),
                        start,
                    },
                )
                .unwrap();
            let id = added.created_id.unwrap();
            api.apply(&path, command(&id, 0.5)).unwrap();
            ids.push(id);
        }
        let base = api.effect_preview(&path).unwrap();
        let session = api.open_session(&path).unwrap();
        for value in [0.1, 0.95, 0.35] {
            let edit = command(&ids[1], value);
            let fast = base.adjusting(session, &edit).unwrap();
            assert!(fast == api.preview_clips(&path, &edit, false).unwrap());
            assert_eq!(base.clips()[1].effects[0].params["strength"], 0.5);
        }
        let mut mixed = command(&ids[0], 0.4);
        if let Command::UpdateClip { patch, .. } = &mut mixed {
            patch.opacity = Some(0.8);
        }
        assert!(base.adjusting(session, &mixed).is_none());
        api.apply(&path, command(&ids[0], 0.2)).unwrap();
        let session = api.open_session(&path).unwrap();
        assert!(base.adjusting(session, &command(&ids[1], 0.4)).is_none());
    }

    #[test]
    fn slider_preview_gain_fades_and_speed_use_the_same_source() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Mix");
        let item = NewMedia {
            kind: MediaKind::Video,
            name: "sample.mp4".into(),
            duration: Some(8.0),
            has_audio: true,
            ..still("/nowhere/sample.mp4")
        };
        let added = api.apply(&path, Command::AddMedia { item }).unwrap();
        api.apply(
            &path,
            Command::AddClipAtFirstFree {
                media_id: added.created_id.unwrap(),
                start: 0.0,
            },
        )
        .unwrap();
        let id = clips(&api, &path)[0].0.to_string();
        let before = document_json(&doc(&api, &path));
        let gain: Command = serde_json::from_value(json!({
            "op": "updateClip", "clipId": id,
            "patch": { "volume": 0.25, "fadeIn": 1.0, "fadeOut": 2.0 }
        }))
        .unwrap();
        let draft = api.preview_clips(&path, &gain, true).unwrap();
        let mix = concat_host::playback::audible(&draft);
        assert_eq!(
            (mix[0].volume, mix[0].fade_in, mix[0].fade_out),
            (0.25, 1.0, 2.0)
        );
        let speed: Command = serde_json::from_value(json!({
            "op": "setClipSpeed", "clipId": id, "speed": 2.0, "ripple": true
        }))
        .unwrap();
        let video = api.preview_clips(&path, &speed, false).unwrap();
        assert_eq!(video[0].duration, 4.0);
        assert_eq!(document_json(&doc(&api, &path)), before);
    }

    #[test]
    fn slider_preview_matches_commit_without_intermediate_undo_steps() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Sliders");
        let added = api
            .apply(
                &path,
                Command::AddMedia {
                    item: still("/nowhere/image.png"),
                },
            )
            .unwrap();
        api.apply(
            &path,
            Command::AddClipAtFirstFree {
                media_id: added.created_id.unwrap(),
                start: 0.0,
            },
        )
        .unwrap();
        let id = clips(&api, &path)[0].0.to_string();
        let before = document_json(&doc(&api, &path));
        let edit = |opacity: f64| -> Command {
            serde_json::from_value(json!({
                "op": "updateClip", "clipId": id, "patch": { "opacity": opacity }
            }))
            .unwrap()
        };
        for value in [0.2, 0.4, 0.6, 0.8] {
            let draft = api.preview_clips(&path, &edit(value), false).unwrap();
            assert!((draft[0].opacity - value).abs() < 1e-6);
            assert_eq!(document_json(&doc(&api, &path)), before);
        }
        let last = api.preview_clips(&path, &edit(0.8), false).unwrap();
        api.apply(&path, edit(0.8)).unwrap();
        assert!(api.open_session(&path).unwrap().flattened_clips() == last);
        api.undo(&path).unwrap();
        assert_eq!(document_json(&doc(&api, &path)), before);
    }

    #[test]
    fn a_mask_is_set_and_keyed_through_the_api() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Masked");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        let placed = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 0.0,
            }),
        })));
        let _ = placed;
        let clip_id = clips(&api, &path)[0].0.to_string();
        let command = json!({ "op": "updateClip", "clipId": clip_id,
                "patch": { "masks": [{ "source": { "kind": "shape", "shape": "star" },
                                       "feather": 0.3, "invert": true }] } });
        let request: Request = serde_json::from_value(json!({
            "method": "edit.apply", "path": path, "command": command
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let mask_id = clips(&api, &path)[0]
            .1
            .masks
            .iter()
            .find_map(dm::Entry::known)
            .expect("a mask")
            .id
            .to_string();
        for (at, value) in [(0.0, 0.2), (1.0, 1.2)] {
            let request: Request = serde_json::from_value(json!({
                "method": "edit.apply", "path": path, "command": {
                    "op": "setMaskKey", "clipId": clip_id, "maskId": mask_id,
                    "number": "width", "at": at, "value": value }
            }))
            .expect("parses");
            ok(api.dispatch(request));
        }
        let (_, clip) = clips(&api, &path).remove(0);
        let mask = clip
            .masks
            .iter()
            .find_map(dm::Entry::known)
            .expect("a mask");
        let dm::MaskSource::Shape { shape, width, .. } = &mask.source else {
            panic!("a shape");
        };
        assert_eq!(*shape, dm::MaskShape::Star);
        assert!(mask.invert && (mask.feather.value - 0.3).abs() < 1e-12);
        let width = concat_export::flatten::value_at(&clip, width, 0.5);
        assert!((width - 0.7).abs() < 1e-9, "the key rides: {width}");
    }

    /// A SubRip file's subtitles go on the timeline where the file times
    /// them, in one undo step; a file with none is refused (#918).
    #[test]
    fn a_subtitles_file_is_placed_as_captions_where_it_times_them() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Subtitled");
        let file = scratch.path().join("words.srt");
        std::fs::write(
            &file,
            "1\n00:00:01,000 --> 00:00:02,500\nHello\n\n2\n00:00:04,000 --> 00:00:05,000\nAgain\n",
        )
        .unwrap();
        let request: Request = serde_json::from_value(json!({
            "method": "captions.import", "path": path, "file": file.to_string_lossy(),
            "placement": "bottom", "size": "large",
            "replacements":[["Hello","   "],["Again","二型🍬"],["🍬","不应再次替换"]]
        }))
        .expect("parses");
        ok(api.dispatch(request));
        for (_, item) in clips(&api, &path) {
            if let dm::Content::Title(t) = item.content {
                assert_eq!(
                    t.content,
                    if secs(item.start) < 2. {
                        "   "
                    } else {
                        "二型🍬"
                    }
                );
            }
        }
        let mut starts: Vec<f64> = clips(&api, &path)
            .into_iter()
            .filter(|(_, item)| matches!(item.content, dm::Content::Title(_)))
            .map(|(_, item)| secs(item.start))
            .collect();
        starts.sort_by(f64::total_cmp);
        assert_eq!(starts.len(), 2);
        assert!(
            (starts[0] - 1.0).abs() < 1e-9 && (starts[1] - 4.0).abs() < 1e-9,
            "{starts:?}"
        );
        let empty = scratch.path().join("empty.srt");
        std::fs::write(&empty, "not subtitles").unwrap();
        err(api.dispatch(Request::CaptionsImport {
            replacements: Vec::new(),
            path: path.clone(),
            file: empty.to_string_lossy().into_owned(),
            placement: None,
            size: None,
        }));
    }

    /// Heard words go on the timeline as one title each, where they were
    /// said over their clip, in one undo step; a request with no words, or
    /// for a clip that is not there, is refused.
    #[test]
    fn heard_words_are_placed_as_captions_over_their_clip() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Captioned");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        let placed = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 2.0,
            }),
        })));
        let _ = placed;
        let clip_id = clips(&api, &path)[0].0.to_string();
        let request: Request = serde_json::from_value(json!({
            "method": "captions.place", "path": path, "clipId": clip_id,
            "segments": [
                { "start": 0.0, "end": 1.5, "text": " Hello there " },
                { "start": 1.5, "end": 1.6, "text": "   " },
                { "start": 2.0, "end": 3.0, "text": "again" }
            ],
            "placement": "top"
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let titles: Vec<dm::Item> = clips(&api, &path)
            .into_iter()
            .map(|(_, item)| item)
            .filter(|item| matches!(item.content, dm::Content::Title(_)))
            .collect();
        assert_eq!(titles.len(), 2, "the silent stretch is left out");
        let first = titles
            .iter()
            .find(|clip| (secs(clip.start) - 2.0).abs() < 1e-9)
            .expect("the first caption where it was said");
        assert!((long(first.len) - 1.5).abs() < 1e-9);
        assert!(
            first.picture.offset_y.value < 0.0,
            "top is above the middle (offsets run down): {}",
            first.picture.offset_y.value
        );
        assert!(
            titles
                .iter()
                .all(|c| matches!(&c.content,dm::Content::Title(t) if t.caption_layout.is_none()))
        );
        // One undo takes every caption away.
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        assert!(
            clips(&api, &path)
                .iter()
                .all(|(_, clip)| !matches!(clip.content, dm::Content::Title(_)))
        );
        err(api.dispatch(Request::CaptionsPlace {
            replacements: Vec::new(),
            path: path.clone(),
            clip_id: clip_id.clone(),
            segments: Vec::new(),
            placement: None,
            size: None,
            auto_layout: false,
            style: None,
            layout: None,
        }));
        let request: Request = serde_json::from_value(json!({
            "method":"captions.place","path":path,"clipId":clip_id,
            "autoLayout":true,"segments":[{"start":0.0,"end":1.5,"text":"hello world","originalText":"hello, world."}]
        })).unwrap();
        let v = view(ok(api.dispatch(request)));
        let document = v.document().unwrap();
        let (_, caption) = document
            .items
            .iter()
            .find(|(_, c)| matches!(c.content, dm::Content::Title(_)))
            .unwrap();
        assert_eq!(
            caption.caption_source_text.as_deref(),
            Some("hello, world.")
        );
        let dm::Content::Title(text) = &caption.content else {
            panic!("a caption title")
        };
        assert_eq!(text.content, "hello world");
        assert_eq!(text.caption_layout, Some(dm::CaptionLayout::Bottom));
        let undone = view(ok(api.dispatch(Request::EditUndo { path: path.clone() })));
        assert!(
            undone
                .document()
                .unwrap()
                .items
                .iter()
                .all(|(_, c)| !matches!(c.content, dm::Content::Title(_)))
        );
        // The mobile review hides the leading dot. Recover it from the
        // original only when the display is still the unedited cleaned text.
        let request: Request = serde_json::from_value(json!({
            "method":"captions.place","path":path,"clipId":clip_id,
            "autoLayout":true,"layout":{"charsPerLine":10,"hidePunctuation":true,"protectNumbers":true},
            "segments":[{"start":0.0,"end":1.0,"text":"上涨6","originalText":"上涨6"},
                        {"start":1.0,"end":2.0,"text":"3% 比昨天多","originalText":".3%，比昨天多。"}]
        })).unwrap();
        let placed = view(ok(api.dispatch(request)));
        let doc = placed.document().unwrap();
        let mut parts = doc
            .items
            .iter()
            .filter_map(|(_, item)| match &item.content {
                dm::Content::Title(t) => Some((item.start, t)),
                _ => None,
            })
            .collect::<Vec<_>>();
        parts.sort_by_key(|p| p.0);
        assert_eq!(parts.len(), 2);
        assert_eq!(parts[0].1.content, "上涨6.3%");
        assert_eq!(parts[1].1.content, "比昨天多");
        assert_eq!(parts[0].1.caption_line_chars, Some(10));
        assert_eq!((parts[1].0 - parts[0].0).display_seconds(), 1.);
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        // Repairing a split unit must neither invent a new match nor
        // remove an original match. Replacements do not cascade.
        for (source, expected) in [
            ("公斤", ["重量300公斤", "左右"]),
            ("斤左右", ["重量300公", "替换"]),
        ] {
            let request = serde_json::from_value(json!({
                "method":"captions.place","path":path,"clipId":clip_id,
                "autoLayout":true,"layout":{"hidePunctuation":true,"protectNumbers":true},
                "segments":[{"start":0.0,"end":1.0,"text":"重量300公"},
                            {"start":1.0,"end":2.0,"text":"斤左右。"}],
                "replacements":[[source,"替换"],["替换","错误"]]
            }))
            .unwrap();
            let placed = view(ok(api.dispatch(request)));
            let doc = placed.document().unwrap();
            let mut lines = doc
                .items
                .iter()
                .filter_map(|(_, item)| match &item.content {
                    dm::Content::Title(t) => Some((item.start, t.content.as_str())),
                    _ => None,
                })
                .collect::<Vec<_>>();
            lines.sort_by_key(|item| item.0);
            assert_eq!(
                lines.iter().map(|item| item.1).collect::<Vec<_>>(),
                expected
            );
            ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        }
        // A literal phrase survives one-word layout. Regrouping two
        // different source segments must never create a new match.
        for (words_per_line, separate, value) in
            [(1, false, "🍬"), (1, false, "   "), (0, true, "wrong")]
        {
            let mut segments = vec![json!({"start":0.0,"end":1.0,"text":"bad word","words":[
                {"start":0.0,"end":0.4,"text":"bad"},{"start":0.4,"end":1.0,"text":"word"}
            ]})];
            if separate {
                segments = vec![
                    json!({"start":0.0,"end":0.4,"text":"bad","words":[{"start":0.0,"end":0.4,"text":"bad"}]}),
                    json!({"start":0.4,"end":1.0,"text":"word","words":[{"start":0.4,"end":1.0,"text":"word"}]}),
                ];
            }
            let request = serde_json::from_value(json!({
                "method":"captions.place","path":path,"clipId":clip_id,
                "layout":{"wordsPerLine":words_per_line,"linesPerScreen":1,"charsPerLine":32},
                "segments":segments, "replacements":[["bad word", value],["🍬","wrong"]]
            }))
            .unwrap();
            let placed = view(ok(api.dispatch(request)));
            let doc = placed.document().unwrap();
            let mut lines = doc
                .items
                .iter()
                .filter_map(|(_, item)| match &item.content {
                    dm::Content::Title(t) => Some((item.start, t.content.as_str())),
                    _ => None,
                })
                .collect::<Vec<_>>();
            lines.sort_by_key(|item| item.0);
            if separate {
                assert_eq!(
                    lines
                        .iter()
                        .map(|item| item.1)
                        .collect::<String>()
                        .replace(' ', ""),
                    "badword"
                );
            } else {
                assert_eq!(lines.len(), 1);
                assert_eq!(lines[0].1, value);
            }
            ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        }
        let long = "caption ".repeat(100);
        let request: Request = serde_json::from_value(json!({
            "method":"captions.place","path":path,"clipId":clip_id,
            "autoLayout":true,"segments":[{"start":0.0,"end":1.5,"text":long}]
        }))
        .unwrap();
        err(api.dispatch(request));
        err(api.dispatch(Request::CaptionsPlace {
            replacements: Vec::new(),
            path,
            clip_id: "no-such-clip".to_owned(),
            segments: vec![CaptionSegment {
                start: 0.0,
                end: 1.0,
                text: "hi".to_owned(),
                original_text: None,
                words: None,
            }],
            placement: None,
            size: None,
            auto_layout: false,
            style: None,
            layout: None,
        }));
    }

    /// The captions are listed with their words, their times and the clip
    /// they were heard in, and a list's edits are one undo step: new text
    /// keeping the words' times, a split where a word is said, a join, a
    /// move that leaves the clip, a keyword, a replace that counts, and a
    /// delete.
    #[test]
    fn captions_are_listed_and_edited_as_one_step() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Listed");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 2.0,
            }),
        }));
        let clip_id = clips(&api, &path)[0].0.to_string();
        let request: Request = serde_json::from_value(json!({
            "method": "captions.place", "path": path, "clipId": clip_id,
            "segments": [
                { "start": 0.0, "end": 1.5, "text": "the cat sat",
                  "words": [
                    { "start": 0.0, "end": 0.4, "text": "the" },
                    { "start": 0.5, "end": 0.9, "text": "cat" },
                    { "start": 1.0, "end": 1.4, "text": "sat" }
                  ] },
                { "start": 2.0, "end": 3.0, "text": "a cat",
                  "words": [
                    { "start": 2.0, "end": 2.4, "text": "a" },
                    { "start": 2.5, "end": 2.9, "text": "cat" }
                  ] }
            ],
            "layout": { "wordsPerLine": 3, "lines": 1 }
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let list = |api: &mut Api| -> Vec<CaptionInfo> {
            match ok(api.dispatch(Request::CaptionsList {
                path: path.clone(),
                lane_id: None,
            })) {
                Reply::Captions(list) => list,
                _ => panic!("not a list"),
            }
        };
        let before = list(&mut api);
        let texts: Vec<&str> = before.iter().map(|c| c.text.as_str()).collect();
        assert_eq!(texts, ["the cat sat", "a cat"]);
        assert!(
            before
                .iter()
                .all(|c| c.heard_in.as_deref() == Some(&clip_id))
        );
        assert_eq!(before[0].words[1].text, "cat");
        assert!((before[0].words[1].start.expect("timed") - 2.5).abs() < 1e-6);
        let edit = |api: &mut Api, edits: serde_json::Value| -> CaptionsEdited {
            let request: Request = serde_json::from_value(json!({
                "method": "captions.edit", "path": path, "edits": edits
            }))
            .expect("parses");
            match ok(api.dispatch(request)) {
                Reply::CaptionsEdited(edited) => *edited,
                _ => panic!("not an edit"),
            }
        };
        let (first, second) = (before[0].id.clone(), before[1].id.clone());
        let edited = edit(
            &mut api,
            json!([
                { "op": "replace", "find": "CAT", "with": "dog", "wholeWord": true },
                { "op": "setKeyword", "id": first, "word": 1, "on": true },
                { "op": "split", "id": first, "atWord": 1 }
            ]),
        );
        assert_eq!(edited.replaced, 2);
        let after = list(&mut api);
        let texts: Vec<&str> = after.iter().map(|c| c.text.as_str()).collect();
        assert_eq!(texts, ["the", "dog sat", "a dog"]);
        // The second part starts where its first word is said, the word
        // keeping its time and its mark, and both stay with the clip.
        assert!((after[1].start - 2.5).abs() < 1e-6, "{}", after[1].start);
        assert!((after[1].words[0].start.expect("timed") - 2.5).abs() < 1e-6);
        assert!(after[1].words[0].keyword);
        assert!(
            after
                .iter()
                .all(|c| c.heard_in.as_deref() == Some(&clip_id))
        );
        // One undo takes it all back.
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        assert_eq!(list(&mut api), before);
        edit(
            &mut api,
            json!([
                { "op": "setText", "id": first, "text": "the cats sat" },
                { "op": "merge", "id": first }
            ]),
        );
        let merged = list(&mut api);
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].text, "the cats sat a cat");
        assert!((merged[0].end - 4.9).abs() < 1e-6, "to the second's end");
        let times: Vec<Option<f64>> = merged[0].words.iter().map(|w| w.start).collect();
        assert_eq!(times.len(), 5);
        assert!(times.iter().all(Option::is_some), "{times:?}");
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        edit(
            &mut api,
            json!([
                { "op": "shift", "ids": [second], "seconds": 0.5 },
                { "op": "delete", "ids": [first] }
            ]),
        );
        let moved = list(&mut api);
        assert_eq!(moved.len(), 1);
        assert!((moved[0].start - 4.5).abs() < 1e-6);
        assert_eq!(moved[0].heard_in, None, "moved by hand");
        // Edits that cannot be made are refused, and change nothing.
        let request: Request = serde_json::from_value(json!({
            "method": "captions.edit", "path": path,
            "edits": [{ "op": "split", "id": second, "atWord": 0 }]
        }))
        .expect("parses");
        err(api.dispatch(request));
        assert_eq!(list(&mut api), moved);
    }

    /// Heard words are laid into captions afresh in the style's layout or
    /// the one asked for over it, each caption holding its words timed
    /// from its own start and the style's word looks; a word corrected
    /// since is timed between its neighbours. An unknown style or a layout
    /// out of reason is refused.
    #[test]
    fn heard_words_are_laid_out_and_styled_as_asked() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Worded");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 2.0,
            }),
        }));
        let clip_id = clips(&api, &path)[0].0.to_string();
        let segment = |text: &str| {
            json!({
                "start": 0.0, "end": 2.5, "text": text,
                "words": [
                    { "start": 0.0, "end": 0.5, "text": "one" },
                    { "start": 0.625, "end": 1.125, "text": "two", "keyword": true },
                    { "start": 1.25, "end": 1.75, "text": "three" },
                    { "start": 1.875, "end": 2.375, "text": "four" }
                ]
            })
        };
        let titles = |api: &Api| -> Vec<(f64, dm::Title)> {
            let mut titles: Vec<(f64, dm::Title)> = clips(api, &path)
                .into_iter()
                .filter_map(|(_, item)| match item.content {
                    dm::Content::Title(title) => Some((secs(item.start), title)),
                    _ => None,
                })
                .collect();
            titles.sort_by(|a, b| a.0.total_cmp(&b.0));
            titles
        };
        // A word at a time, asked for over the style's own layout.
        let request: Request = serde_json::from_value(json!({
            "method": "captions.place", "path": path, "clipId": clip_id,
            "segments": [segment("one two three four")],
            "style": "concat.highlight",
            "layout": { "wordsPerLine": 1 }
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let placed = titles(&api);
        let texts: Vec<&str> = placed.iter().map(|(_, t)| t.content.as_str()).collect();
        assert_eq!(texts, ["one", "two", "three", "four"]);
        assert!((placed[1].0 - 2.625).abs() < 1e-6, "where it was said");
        let (_, two) = &placed[1];
        assert_eq!(two.words.len(), 1);
        assert_eq!(
            (two.words[0].start, two.words[0].from, two.words[0].to),
            (0.0, 0, 3)
        );
        assert!(two.words[0].keyword, "the keyword is kept");
        assert_eq!(
            two.word_looks.as_ref().and_then(|looks| looks.spoken.color),
            Some(dm::Color::rgb(0xff, 0xd6, 0x0a))
        );
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));

        // Two lines a screen of twelve characters each: one screen.
        let request: Request = serde_json::from_value(json!({
            "method": "captions.place", "path": path, "clipId": clip_id,
            "segments": [segment("one two three four")],
            "layout": { "charsPerLine": 12, "linesPerScreen": 2 }
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let placed = titles(&api);
        assert_eq!(placed.len(), 1);
        assert_eq!(placed[0].1.content, "one two\nthree four");
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));

        // Classic, with a word corrected: one caption, its words timed.
        let request: Request = serde_json::from_value(json!({
            "method": "captions.place", "path": path, "clipId": clip_id,
            "segments": [segment("one two tree four")]
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let placed = titles(&api);
        assert_eq!(placed.len(), 1);
        let (at, caption) = &placed[0];
        assert!((at - 2.0).abs() < 1e-6);
        assert_eq!(caption.content, "one two tree four");
        let times: Vec<(f64, u32)> = caption.words.iter().map(|w| (w.start, w.from)).collect();
        assert_eq!(times, [(0.0, 0), (0.625, 4), (1.125, 8), (1.875, 13)]);
        assert!(caption.word_looks.is_none(), "classic has none");
        assert!(caption.stroke_width > 0.0, "classic is outlined");

        let layouts = [
            (Some("neon"), None),
            (
                None,
                Some(CaptionLayoutChange {
                    lines_per_screen: Some(40),
                    ..CaptionLayoutChange::default()
                }),
            ),
        ];
        for (style, layout) in layouts {
            err(api.dispatch(Request::CaptionsPlace {
                replacements: Vec::new(),
                auto_layout: false,
                path: path.clone(),
                clip_id: clip_id.clone(),
                segments: vec![CaptionSegment {
                    original_text: None,
                    start: 0.0,
                    end: 1.0,
                    text: "hi".to_owned(),
                    words: None,
                }],
                placement: None,
                size: None,
                style: style.map(str::to_owned),
                layout,
            }));
        }
    }

    /// The caption styles are data: an id, a name and its key, a layout,
    /// a look with its words' looks in it, and a card.
    #[test]
    fn the_caption_styles_are_listed_with_their_looks() {
        let (mut api, _scratch, _) = api();
        let request: Request =
            serde_json::from_value(json!({ "method": "captions.styles" })).expect("parses");
        let styles = serde_json::to_value(ok(api.dispatch(request))).expect("serialises");
        let styles = styles.as_array().expect("a list");
        let ids: Vec<&str> = styles.iter().filter_map(|s| s["id"].as_str()).collect();
        assert_eq!(
            ids,
            [
                "concat.classic",
                "concat.highlight",
                "concat.karaoke",
                "concat.pop",
                "concat.flash",
                "concat.box",
                "concat.subtle"
            ]
        );
        assert_eq!(styles[1]["name"], "Highlight");
        assert_eq!(styles[1]["nameKey"], "captionStyle.highlight");
        assert_eq!(styles[1]["look"]["wordLooks"]["spoken"]["color"], "#ffd60a");
        assert!(styles[0]["look"].get("wordLooks").is_none());
        assert_eq!(styles[3]["look"]["wordLooks"]["motion"]["kind"], "pop");
        assert_eq!(styles[3]["layout"]["wordsPerLine"], 3);
        assert_eq!(styles[3]["motion"], "pop");
        assert_eq!(styles[4]["layout"]["wordsPerLine"], 1);
        assert_eq!(styles[6]["layout"]["linesPerScreen"], 2);
        assert_eq!(styles[0]["look"]["content"], "");
        assert_eq!(styles[3]["sample"], "Every word\npops in");
        for style in styles {
            let preview = style["preview"].as_str().expect("a card");
            assert!(std::path::Path::new(preview).is_file(), "{preview}");
            let frames = style["frames"].as_array().expect("its line played");
            assert!(!frames.is_empty(), "{}", style["id"]);
            let moves = style.get("motion").is_some();
            for frame in frames {
                assert!(std::path::Path::new(frame["base"].as_str().unwrap()).is_file());
                assert_eq!(frame.get("word").is_some(), moves, "{}", style["id"]);
            }
        }
        // In the language asked for, a region or script after it or not.
        let request: Request =
            serde_json::from_value(json!({ "method": "captions.styles", "language": "fr-CA" }))
                .expect("parses");
        let french = serde_json::to_value(ok(api.dispatch(request))).expect("serialises");
        assert_eq!(french[3]["sample"], "Chaque mot\njaillit");
        let request: Request = serde_json::from_value(
            json!({ "method": "captions.styles", "language": "zh-Hant-TW" }),
        )
        .expect("parses");
        let chinese = serde_json::to_value(ok(api.dispatch(request))).expect("serialises");
        assert_eq!(chinese[3]["sample"], "每個詞\n跳出來");
    }

    #[test]
    fn replacing_a_shot_uses_the_real_source_and_ripples_in_one_edit() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Shots");
        let assets =
            std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../assets/quickcut");
        let video = assets.join("day.mp4").to_string_lossy().into_owned();
        let short = assets.join("shot-1.mp4").to_string_lossy().into_owned();
        let id = api.import(&path, &video).unwrap().created_id.unwrap();
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipsInSequence {
                media_ids: vec![id.clone(), id],
                start: 0.0,
                track_id: None,
                ripple: false,
            }),
        }));
        let before = clips(&api, &path);
        let item = before[0].0;
        let replace = |file: &str| Request::ClipsReplace {
            path: path.clone(),
            clip_id: item.to_string(),
            file: file.to_owned(),
            ripple: true,
        };
        ok(api.dispatch(replace(&short)));
        let cut = clips(&api, &path);
        assert_eq!(long(cut[0].1.len), 5.0);
        assert_eq!(secs(cut[1].1.start), 5.0);
        let media = facts(&doc(&api, &path), &item.to_string())
            .unwrap()
            .media
            .unwrap();
        assert_eq!(media.path, short);
        assert_eq!(long(media.length.unwrap()), 5.0);
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        assert_eq!(clips(&api, &path), before);
        ok(api.dispatch(Request::EditRedo { path: path.clone() }));
        ok(api.dispatch(replace(&video)));
        assert_eq!(long(clips(&api, &path)[0].1.len), 5.0);
        api.apply_doc(
            &path,
            DocCommand::TrimClip {
                item,
                edge: concat_doc::commands::Edge::Tail,
                delta: concat_doc::TickDur::from_display_seconds(15.0).unwrap(),
                ripple: true,
            },
        )
        .unwrap();
        let grown = clips(&api, &path);
        assert_eq!(long(grown[0].1.len), 8.0);
        assert_eq!(secs(grown[1].1.start), 8.0);

        // A shorter source may end inside a smooth speed segment.
        api.apply_doc(
            &path,
            DocCommand::SetClipSpeedCurve {
                item,
                curve: Some(vec![
                    dm::SpeedPoint {
                        at: 0.0,
                        speed: 1.0,
                        slope: None,
                    },
                    dm::SpeedPoint {
                        at: 1.0,
                        speed: 3.0,
                        slope: None,
                    },
                ]),
                ripple: true,
            },
        )
        .unwrap();
        ok(api.dispatch(replace(&short)));
        let after = doc(&api, &path);
        let curved = after.items.get(item).unwrap();
        let (_, high) = concat_doc::commands::window_limits(&after, curved);
        assert_eq!(high, curved.window_end());
        let mapped = facts(&after, &item.to_string()).unwrap();
        assert!((mapped.duration * mapped.speed - 5.0).abs() < 1e-7);
        let image = assets.join("cover-one.png");
        ok(api.dispatch(replace(image.to_str().unwrap())));
        let after = doc(&api, &path);
        let still = after.items.get(item).unwrap();
        assert_eq!(concat_doc::commands::window_limits(&after, still).1, None);
    }

    /// Freeze splits a picture and holds it in one undo step; reverse and
    /// replace refuse what they cannot do before touching anything.
    #[test]
    fn a_clip_is_frozen_and_reverse_and_replace_refuse_what_they_cannot_do() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Held");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        let placed = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 0.0,
            }),
        })));
        let _ = placed;
        let (clip_id, item) = clips(&api, &path).remove(0);
        let clip = facts(&doc(&api, &path), &clip_id.to_string()).expect("facts");
        let half = long(item.len) / 2.0;
        let request: Request = serde_json::from_value(json!({
            "method": "clips.freeze", "path": path, "clipId": clip_id.to_string(),
            "time": half, "duration": 2.0
        }))
        .expect("parses");
        ok(api.dispatch(request));
        let held = clips(&api, &path);
        assert_eq!(held.len(), 3, "the clip, the hold, the rest of the clip");
        let hold = held
            .iter()
            .find(|(_, held)| (secs(held.start) - half).abs() < 1e-9)
            .expect("a hold where the playhead was");
        assert!((long(hold.1.len) - 2.0).abs() < 1e-9);
        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        assert_eq!(clips(&api, &path).len(), 1, "one undo step");
        let clip_id = clip_id.to_string();

        let refused = err(api.dispatch(Request::ClipsReverse {
            path: path.clone(),
            clip_id: clip_id.clone(),
        }));
        assert!(refused.message.contains("nothing to reverse"), "{refused}");
        let moved = err(api.dispatch(Request::ClipsUseReversed {
            path: path.clone(),
            clip_id: clip_id.clone(),
            file: "/nowhere/reversed.mp4".to_owned(),
            source_start: clip.source_start + 1.0,
            covered: clip.duration * clip.speed,
        }));
        assert!(moved.message.contains("changed"), "{moved}");
        err(api.dispatch(Request::ClipsReplace {
            path: path.clone(),
            clip_id: clip_id.clone(),
            file: "/nowhere/else.mp4".to_owned(),
            ripple: false,
        }));
        err(api.dispatch(Request::ClipsFreeze {
            path,
            clip_id: "no-such-clip".to_owned(),
            time: 0.5,
            duration: None,
        }));
    }

    #[test]
    fn a_refusal_is_the_command_layers_sentence_with_its_code() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Refused");
        let document = doc(&api, &path);
        let showing = document.view.showing.expect("a timeline");
        let track_id = document
            .lanes
            .index()
            .of(showing)
            .next()
            .expect("a lane")
            .0
            .to_string();
        let refused = err(api.dispatch(Request::EditApply {
            path,
            command: Box::new(Command::AddClip {
                media_id: "m999".to_owned(),
                track_id,
                start: 0.0,
                ripple: false,
            }),
        }));
        assert_eq!(refused.code, ErrorCode::Refused);
        assert!(refused.message.contains("m999"), "{}", refused.message);
    }

    #[test]
    fn creating_over_a_project_is_refused() {
        let (mut api, scratch, _) = api();
        let location = scratch.path().to_string_lossy().into_owned();
        let create = || Request::ProjectCreate {
            location: location.clone(),
            name: "Twice".to_owned(),
            video: None,
        };
        ok(api.dispatch(create()));
        let again = err(api.dispatch(create()));
        assert_eq!(again.code, ErrorCode::Failed);
        assert!(again.message.contains("already exists"));
    }

    #[test]
    fn the_catalogue_lists_packages_with_their_knobs() {
        let packages = catalogue(Some("filter")).expect("kind");
        assert!(!packages.is_empty());
        assert!(packages.iter().all(|package| package.kind == "filter"));
        assert!(packages.windows(2).all(|pair| pair[0].id < pair[1].id));
        assert_eq!(
            catalogue(Some("look")).expect_err("not a kind").code,
            ErrorCode::Invalid
        );
        let all = catalogue(None).expect("all");
        assert!(all.len() > packages.len());
        assert!(all.iter().any(|package| !package.params.is_empty()));
    }

    #[test]
    fn a_method_on_a_closed_project_says_so() {
        let (mut api, _scratch, _) = api();
        let refused = err(api.dispatch(Request::EditUndo {
            path: "/never".to_owned(),
        }));
        assert_eq!(refused, not_open("/never"));
        assert_eq!(refused.code, ErrorCode::NotOpen);
    }

    #[test]
    fn undo_and_redo_step_the_history() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "History");
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddTextClip {
                above: false,
                track_id: None,
                start: 0.0,
                style: None,
                duration: Some(3.0),
                offset_y: None,
            }),
        }));
        let undone = view(ok(api.dispatch(Request::EditUndo { path: path.clone() })));
        assert!(clips(&api, &path).is_empty());
        assert!(undone.can_redo);
        ok(api.dispatch(Request::EditRedo { path: path.clone() }));
        assert_eq!(clips(&api, &path).len(), 1);
    }

    #[test]
    fn the_document_is_what_a_save_writes() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Doc");
        let document = match ok(api.dispatch(Request::ProjectDocument { path: path.clone() })) {
            Reply::Document(document) => document,
            _ => panic!("not a document"),
        };
        ok(api.dispatch(Request::ProjectSave {
            path: path.clone(),
            name: None,
        }));
        let saved = std::fs::read_to_string(concat_host::session::document_path(Path::new(&path)))
            .expect("saved");
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&saved).expect("JSON"),
            document
        );
    }

    #[test]
    fn an_empty_timeline_has_nothing_to_export_and_no_job_to_cancel() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Empty");
        let refused = err(api.dispatch(Request::ExportRun {
            path,
            spec: ExportSpec {
                output: scratch
                    .path()
                    .join("out.mp4")
                    .to_string_lossy()
                    .into_owned(),
                ..ExportSpec::default()
            },
        }));
        assert_eq!(refused.code, ErrorCode::Refused);
        let missing = err(api.dispatch(Request::ExportCancel {
            job: "j1".to_owned(),
        }));
        assert_eq!(missing.code, ErrorCode::NotFound);
        assert_eq!(api.running(), 0);
    }

    #[test]
    fn an_export_is_a_job_that_reports_how_it_ended() {
        let (mut api, scratch, events) = api();
        let path = project(&mut api, &scratch, "Job");
        // A still that does not exist: the job starts, since the timeline
        // has a clip, and fails in the render, which is an event.
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/still.png"),
            }),
        })));
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 0.0,
            }),
        }));
        let started = match ok(api.dispatch(Request::ExportRun {
            path: path.clone(),
            spec: ExportSpec {
                output: scratch
                    .path()
                    .join("out.mp4")
                    .to_string_lossy()
                    .into_owned(),
                ..ExportSpec::default()
            },
        })) {
            Reply::Started(started) => started,
            _ => panic!("not a job"),
        };
        assert_eq!(started.job, "j1");
        api.finish();
        let events = events.lock().expect("events");
        let last = events.last().expect("the job said how it ended");
        assert_eq!(last.job(), "j1");
        match last {
            Event::ExportFailed {
                path: at, error, ..
            } => {
                assert_eq!(at, &path);
                assert_eq!(error.code, ErrorCode::Failed);
            }
            other => panic!("ended with {other:?}"),
        }
        drop(events);
        assert_eq!(api.running(), 0);
        // Asked afterwards, by a caller who was not listening, the job
        // says the same.
        let status = match ok(api.dispatch(Request::ExportStatus {
            job: "j1".to_owned(),
        })) {
            Reply::Job(status) => status,
            _ => panic!("not a job's status"),
        };
        assert_eq!(status.state, JobState::Failed);
        assert_eq!(status.path, path);
        assert_eq!(
            status.error.map(|error| error.code),
            Some(ErrorCode::Failed)
        );
        let unknown = err(api.dispatch(Request::ExportStatus {
            job: "j9".to_owned(),
        }));
        assert_eq!(unknown.code, ErrorCode::NotFound);
        assert_eq!(api.stopper().cancel_all(), 0, "nothing left to stop");
    }

    #[test]
    fn an_export_that_fails_on_a_file_under_a_folder_named_cancelled_ends_as_failed() {
        let (mut api, scratch, events) = api();
        let path = project(&mut api, &scratch, "Word");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still("/nowhere/cancelled/still.png"),
            }),
        })));
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 0.0,
            }),
        }));
        ok(api.dispatch(Request::ExportRun {
            path,
            spec: ExportSpec {
                output: scratch
                    .path()
                    .join("out.mp4")
                    .to_string_lossy()
                    .into_owned(),
                ..ExportSpec::default()
            },
        }));
        api.finish();
        let events = events.lock().expect("events");
        match events.last().expect("the job said how it ended") {
            Event::ExportFailed { error, .. } => {
                assert_eq!(error.code, ErrorCode::Failed, "{error}");
                assert!(
                    error.message.contains("/nowhere/cancelled/still.png"),
                    "the failure names the file, folder and all: {error}"
                );
            }
            other => panic!("ended with {other:?}"),
        }
    }

    /// A spoken word's move, drawn: captions in a popping and a rising
    /// style over a plain grey picture, composited as the monitor and an
    /// export composite them, a moment apart from the word's start. The
    /// word moves at first and has settled once its move is over. With
    /// `CONCAT_FRAMES_OUT` set, every frame is written there as a PNG to
    /// be looked at.
    #[test]
    fn a_spoken_word_s_move_is_drawn_frame_by_frame() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Moving");
        let grey = scratch.path().join("grey.png");
        write_png(&grey, 640, 360, &[0x60, 0x60, 0x60, 0xff].repeat(640 * 360)).expect("grey");
        let added = view(ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddMedia {
                item: still(&grey.to_string_lossy()),
            }),
        })));
        ok(api.dispatch(Request::EditApply {
            path: path.clone(),
            command: Box::new(Command::AddClipAtFirstFree {
                media_id: added.created_id.expect("minted"),
                start: 0.0,
            }),
        }));
        let clip_id = clips(&api, &path)[0].0.to_string();
        let out = std::env::var_os("CONCAT_FRAMES_OUT").map(std::path::PathBuf::from);
        // "two" is said 1.5 s in.
        let said = 1.5;
        for (style, name) in [("concat.pop", "pop"), ("concat.box", "rise")] {
            let request: Request = serde_json::from_value(json!({
                "method": "captions.place", "path": path, "clipId": clip_id,
                "style": style,
                "segments": [{
                    "start": 0.5, "end": 3.3, "text": "one two three",
                    "words": [
                        { "start": 0.5, "end": 1.3, "text": "one" },
                        { "start": 1.5, "end": 2.3, "text": "two" },
                        { "start": 2.5, "end": 3.3, "text": "three" }
                    ]
                }]
            }))
            .expect("parses");
            ok(api.dispatch(request));
            let mut frames = Vec::new();
            for after in [0.0, 0.05, 0.10, 0.20, 0.40, 0.60] {
                let (width, height, pixels) = api
                    .pixels(&path, said + after, Some((640, 360)))
                    .expect("a frame");
                if let Some(out) = &out {
                    std::fs::create_dir_all(out).expect("the folder");
                    let file = out.join(format!("{name}-{:03}ms.png", (after * 1000.0) as u32));
                    write_png(&file, width, height, &pixels).expect("written");
                }
                frames.push(pixels);
            }
            assert_ne!(frames[0], frames[4], "{name}: the word moves");
            assert_eq!(frames[4], frames[5], "{name}: and has settled");
            ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        }
    }

    #[test]
    fn a_frame_comes_back_inline_when_no_output_is_named() {
        let (mut api, scratch, _) = api();
        let path = project(&mut api, &scratch, "Frame");
        let picture = match ok(api.dispatch(Request::PreviewFrame {
            path: path.clone(),
            time: 0.0,
            output: None,
            width: Some(16),
            height: Some(9),
        })) {
            Reply::Picture(picture) => picture,
            _ => panic!("not a picture"),
        };
        assert_eq!((picture.width, picture.height), (16, 9));
        let png = base64::engine::general_purpose::STANDARD
            .decode(picture.png)
            .expect("base64");
        let decoder = png::Decoder::new(std::io::Cursor::new(png));
        let reader = decoder.read_info().expect("a PNG");
        assert_eq!((reader.info().width, reader.info().height), (16, 9));

        let refused = err(api.dispatch(Request::PreviewFrame {
            path,
            time: 0.0,
            output: None,
            width: Some(0),
            height: Some(9),
        }));
        assert_eq!(refused.code, ErrorCode::Invalid);
    }

    #[test]
    fn writes_stay_under_the_roots() {
        let (mut api, scratch, _events) = api();
        let allowed = scratch.path().join("allowed");
        std::fs::create_dir_all(&allowed).expect("allowed");
        api.restrict_writes_to(vec![allowed.clone()]);
        let outside = scratch
            .path()
            .join("elsewhere")
            .to_string_lossy()
            .into_owned();
        let refused = err(api.dispatch(Request::ProjectCreate {
            location: outside.clone(),
            name: "Out".to_owned(),
            video: None,
        }));
        assert_eq!(refused.code, ErrorCode::Refused);
        assert!(!scratch.path().join("elsewhere").exists(), "nothing made");
        let inside = allowed.to_string_lossy().into_owned();
        ok(api.dispatch(Request::ProjectCreate {
            location: inside.clone(),
            name: "In".to_owned(),
            video: None,
        }));
        let path = format!("{inside}/In");
        for output in [
            format!("{inside}/../elsewhere/frame.png"),
            format!("{outside}/frame.png"),
        ] {
            let refused = err(api.dispatch(Request::PreviewFrame {
                path: path.clone(),
                time: 0.0,
                output: Some(output.clone()),
                width: None,
                height: None,
            }));
            assert_eq!(refused.code, ErrorCode::Refused, "{output}");
        }
        // Under the root, into a folder not there yet, is fine.
        let written = serde_json::to_value(ok(api.dispatch(Request::PreviewFrame {
            path,
            time: 0.0,
            output: Some(format!("{inside}/frames/first.png")),
            width: Some(16),
            height: Some(9),
        })))
        .expect("JSON");
        assert!(
            written["path"]
                .as_str()
                .is_some_and(|written| written.ends_with("first.png"))
        );
    }

    #[test]
    fn a_frame_over_8k_a_side_is_invalid() {
        let (mut api, scratch, _events) = api();
        let path = project(&mut api, &scratch, "Big");
        let refused = err(api.dispatch(Request::PreviewFrame {
            path,
            time: 0.0,
            output: None,
            width: Some(65_535),
            height: Some(65_535),
        }));
        assert_eq!(refused.code, ErrorCode::Invalid);
    }

    #[test]
    fn a_failed_os_lock_never_enters_either_open_project_register() {
        let scratch = tempfile::tempdir().expect("scratch");
        std::fs::create_dir(scratch.path().join(lock::FILE)).expect("unusable lock");
        let path = scratch.path().to_string_lossy().into_owned();
        for holder in [Holder::Window, Holder::Api] {
            let open = OpenProjects::default();
            assert!(matches!(
                open.claim(&path, holder),
                Err(Refusal::Unavailable(_))
            ));
            assert_eq!(open.holder(&path), None);
        }
        assert!(scratch.path().join(lock::FILE).is_dir());
    }

    #[test]
    fn an_unusable_lock_refuses_open_without_modifying_the_project() {
        let (mut api, scratch, _events) = api();
        let path = project(&mut api, &scratch, "Safe");
        ok(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: false,
        }));
        let manifest = concat_host::projects::manifest_path(Path::new(&path));
        let before = std::fs::read(&manifest).expect("manifest");
        std::fs::remove_file(Path::new(&path).join(lock::FILE))
            .expect("remove our released fixture lock");
        std::fs::create_dir(Path::new(&path).join(lock::FILE)).expect("unusable lock");
        let refused = err(api.dispatch(Request::ProjectOpen { path: path.clone() }));
        assert_eq!(refused.code, ErrorCode::Refused);
        assert!(refused.message.contains("project lock failed"));
        assert_eq!(api.open.holder(&path), None);
        assert_eq!(std::fs::read(&manifest).unwrap(), before);
    }

    #[test]
    fn a_project_the_window_holds_is_refused_and_the_other_way_round() {
        let (mut api, scratch, _events) = api();
        let path = project(&mut api, &scratch, "Mine");
        ok(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: false,
        }));
        let open = OpenProjects::default();
        api.share_open_projects(open.clone());
        open.claim(&path, Holder::Window)
            .expect("the window has it");
        let refused = err(api.dispatch(Request::ProjectOpen { path: path.clone() }));
        assert_eq!(refused.code, ErrorCode::Refused);
        open.release(&path);
        ok(api.dispatch(Request::ProjectOpen { path: path.clone() }));
        assert_eq!(open.holder(&path), Some(Holder::Api));
        assert_eq!(
            open.claim(&path, Holder::Window),
            Err(Refusal::Here(Holder::Api)),
            "and the window is refused in turn"
        );
        assert!(
            Path::new(&path).join(lock::FILE).exists(),
            "and every other process by the lock"
        );
        ok(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: false,
        }));
        assert_eq!(open.holder(&path), None, "closing gives it back");
        assert!(
            Path::new(&path).join(lock::FILE).is_file(),
            "the rendezvous file stays"
        );
        lock::ProjectLock::ensure_unheld(Path::new(&path)).expect("kernel lock released");
    }

    /// Two registers are two processes as far as the lock goes: an API
    /// that does not share the window's register - `concat --mcp` on its
    /// own - is kept off a folder the window has, and told the way in.
    #[test]
    fn a_project_another_process_holds_is_refused_with_the_way_in() {
        let (mut other, _other_scratch, _other_events) = api();
        let (mut api, scratch, _events) = api();
        let path = project(&mut api, &scratch, "Held");
        ok(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: false,
        }));
        let window = lock::ProjectLock::acquire(Path::new(&path), "window").expect("the window");
        let refused = err(api.dispatch(Request::ProjectOpen { path: path.clone() }));
        assert_eq!(refused.code, ErrorCode::Refused);
        assert!(
            refused.message.contains("a BK CUT window (process"),
            "{}",
            refused.message
        );
        assert!(
            refused.message.contains("concat --mcp window"),
            "{}",
            refused.message
        );
        drop(window);
        ok(api.dispatch(Request::ProjectOpen { path: path.clone() }));

        let refused = err(other.dispatch(Request::ProjectOpen { path: path.clone() }));
        assert!(
            refused.message.contains("another BK CUT process"),
            "{}",
            refused.message
        );
    }

    /// The window as the API sees it: a session it alone edits, and the
    /// switch on its Automation page.
    struct WindowStandIn {
        session: Mutex<Session>,
        live: AtomicBool,
    }

    impl WindowStandIn {
        /// Opens `path` as the window does, claiming it in `open`.
        fn open(path: &str, open: &OpenProjects, live: bool) -> Arc<WindowStandIn> {
            open.claim(path, Holder::Window).expect("the window has it");
            let info = projects::open(path).expect("a project");
            Arc::new(WindowStandIn {
                session: Mutex::new(Session::open_info(&info).expect("opens")),
                live: AtomicBool::new(live),
            })
        }

        fn session(&self) -> std::sync::MutexGuard<'_, Session> {
            self.session.lock().expect("session")
        }

        fn tracks(&self) -> usize {
            self.session().document().lanes.len()
        }

        /// Runs `body` on the window's session, as long as it is still the
        /// project asked about.
        fn with<T>(
            &self,
            path: &str,
            body: impl FnOnce(&mut Session) -> Result<T, ApiError>,
        ) -> Result<T, ApiError> {
            let mut session = self.session();
            if key_of(session.path()) != key_of(path) {
                return Err(not_open(path));
            }
            body(&mut session)
        }
    }

    impl WindowLink for WindowStandIn {
        fn live(&self) -> bool {
            self.live.load(Ordering::Relaxed)
        }
        fn view(&self, path: &str) -> Result<EditorView, ApiError> {
            self.with(path, |session| Ok(view_of(session, None)))
        }
        fn snapshot(&self, path: &str) -> Result<concat_host::session::SessionSnapshot, ApiError> {
            self.with(path, |session| Ok(session.snapshot()))
        }
        fn apply(&self, path: &str, command: Command) -> Result<EditorView, ApiError> {
            self.with(path, |session| {
                let command =
                    wire::to_doc(&session.document(), &command).map_err(ApiError::invalid)?;
                let change = session.apply(&command).map_err(refused)?;
                Ok(view_of(session, change.applied.created))
            })
        }
        fn set_video(&self, path: &str, video: VideoSettings) -> Result<EditorView, ApiError> {
            self.with(path, |session| {
                let sequence = session
                    .showing()
                    .ok_or_else(|| refused("No active timeline".to_owned()))?;
                let frame = video.doc().map_err(ApiError::invalid)?;
                let change = session
                    .apply(&DocCommand::SetTimelineVideo { sequence, frame })
                    .map_err(refused)?;
                Ok(view_of(session, change.applied.created))
            })
        }
        fn undo(&self, path: &str) -> Result<EditorView, ApiError> {
            self.with(path, |session| {
                session.undo();
                Ok(view_of(session, None))
            })
        }
        fn redo(&self, path: &str) -> Result<EditorView, ApiError> {
            self.with(path, |session| {
                session.redo();
                Ok(view_of(session, None))
            })
        }
        fn save(&self, path: &str) -> Result<(), ApiError> {
            self.with(path, |session| session.save(None).map_err(ApiError::failed))
        }
    }

    /// A project made through `api` and closed again, then opened by a
    /// window that shares its register with `api`, its switch `live`.
    fn handed_to_window(
        api: &mut Api,
        scratch: &tempfile::TempDir,
        name: &str,
        live: bool,
    ) -> (String, OpenProjects, Arc<WindowStandIn>) {
        let path = project(api, scratch, name);
        ok(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: false,
        }));
        let open = OpenProjects::default();
        api.share_open_projects(open.clone());
        let window = WindowStandIn::open(&path, &open, live);
        api.share_window(Arc::clone(&window) as Arc<dyn WindowLink>);
        (path, open, window)
    }

    fn add_track(path: &str) -> Request {
        Request::EditApply {
            path: path.to_owned(),
            command: Box::new(Command::AddTrack { bottom: false }),
        }
    }

    #[test]
    fn a_project_the_window_holds_is_refused_as_before_while_its_switch_is_off() {
        let (mut api, scratch, _events) = api();
        let (path, open, window) = handed_to_window(&mut api, &scratch, "Off", false);

        let refused = err(api.dispatch(Request::ProjectOpen { path: path.clone() }));
        assert_eq!(refused.code, ErrorCode::Refused);
        assert!(
            refused
                .message
                .contains("Let scripts edit the project that's open"),
            "and says where the switch is: {}",
            refused.message
        );
        let refused = err(api.dispatch(add_track(&path)));
        assert_eq!(refused.code, ErrorCode::NotOpen);
        assert!(
            !window.session().can_undo(),
            "the window's project untouched"
        );
        assert_eq!(open.holder(&path), Some(Holder::Window));
    }

    #[test]
    fn native_session_and_derived_edits_refuse_a_lent_window() {
        let (mut api, scratch, _events) = api();
        let (path, open, window) = handed_to_window(&mut api, &scratch, "OwnedOnly", true);
        let before = window.tracks();
        ok(api.dispatch(Request::ProjectOpen { path: path.clone() }));

        assert_eq!(
            api.open_session(&path).err().expect("owned only").code,
            ErrorCode::NotOpen
        );
        assert_eq!(
            api.owned_writable(&path).expect_err("owned only").code,
            ErrorCode::NotOpen
        );
        let nonexistent = scratch.path().join("never-created-media.mp4");
        let refused = api
            .replace(
                &path,
                "nonexistent-clip",
                nonexistent.to_str().unwrap(),
                false,
            )
            .expect_err("must reject before opening media");
        assert_eq!(refused.code, ErrorCode::NotOpen);
        assert_eq!(window.tracks(), before);
        assert!(!window.session().can_undo());
        assert_eq!(open.holder(&path), Some(Holder::Window));
        assert!(!nonexistent.exists());
    }

    #[test]
    fn edits_to_the_window_s_project_land_in_its_session_and_history() {
        let (mut api, scratch, _events) = api();
        let (path, open, window) = handed_to_window(&mut api, &scratch, "Edits", true);
        let before = window.tracks();

        let opened = view(ok(api.dispatch(Request::ProjectOpen { path: path.clone() })));
        assert_eq!(opened.document().unwrap().lanes.len(), before);
        assert_eq!(open.holder(&path), Some(Holder::Window), "nothing claimed");

        let edited = view(ok(api.dispatch(add_track(&path))));
        assert_eq!(window.tracks(), before + 1, "the edit is the window's");
        assert!(edited.can_undo, "and in its history");
        let got = view(ok(api.dispatch(Request::ProjectGet { path: path.clone() })));
        assert!(got.can_undo, "which a read sees too");

        ok(api.dispatch(Request::EditUndo { path: path.clone() }));
        assert_eq!(window.tracks(), before);
        ok(api.dispatch(Request::EditRedo { path: path.clone() }));
        assert_eq!(window.tracks(), before + 1);

        let video = VideoSettings {
            width: 1280,
            ..VideoSettings::default()
        };
        ok(api.dispatch(Request::ProjectSetVideo { path, video }));
        assert_eq!(window.session().frame().width.get(), 1280);
    }

    #[test]
    fn reads_and_renders_of_the_window_s_project_see_its_session() {
        let (mut api, scratch, _events) = api();
        let (path, _open, window) = handed_to_window(&mut api, &scratch, "Reads", true);
        ok(api.dispatch(add_track(&path)));

        let document = match ok(api.dispatch(Request::ProjectDocument { path: path.clone() })) {
            Reply::Document(document) => document,
            _ => panic!("not a document"),
        };
        assert_eq!(document, document_json(&window.session().document()));

        let picture = match ok(api.dispatch(Request::PreviewFrame {
            path: path.clone(),
            time: 0.0,
            output: None,
            width: Some(16),
            height: Some(9),
        })) {
            Reply::Picture(picture) => picture,
            _ => panic!("not a picture"),
        };
        assert_eq!((picture.width, picture.height), (16, 9));

        let output = scratch.path().join("out.mp4");
        let export = err(api.dispatch(Request::ExportRun {
            path,
            spec: ExportSpec {
                output: output.to_string_lossy().into_owned(),
                ..ExportSpec::default()
            },
        }));
        assert!(
            export.message.contains("nothing on the timeline"),
            "an export reads the window's project, not a missing one: {}",
            export.message
        );
    }

    #[test]
    fn the_window_saves_and_keeps_the_project_it_lends() {
        let (mut api, scratch, _events) = api();
        let (path, open, window) = handed_to_window(&mut api, &scratch, "Keeps", true);
        ok(api.dispatch(add_track(&path)));

        ok(api.dispatch(Request::ProjectSave {
            path: path.clone(),
            name: None,
        }));
        let bytes = std::fs::read(concat_host::session::document_path(Path::new(&path)))
            .expect("saved native document");
        let saved = concat_doc::file::read(&bytes).expect("read native document");
        assert!(saved.document.same_content(&window.session().document()));

        let renamed = err(api.dispatch(Request::ProjectSave {
            path: path.clone(),
            name: Some("Other".to_owned()),
        }));
        assert_eq!(renamed.code, ErrorCode::Refused, "a rename is the window's");

        let closed = err(api.dispatch(Request::ProjectClose {
            path: path.clone(),
            save: true,
        }));
        assert_eq!(closed.code, ErrorCode::Refused, "and so is a close");
        assert_eq!(open.holder(&path), Some(Holder::Window));
    }

    #[test]
    fn the_switch_is_read_at_every_call() {
        let (mut api, scratch, _events) = api();
        let (path, _open, window) = handed_to_window(&mut api, &scratch, "Switch", true);
        ok(api.dispatch(add_track(&path)));

        window.live.store(false, Ordering::Relaxed);
        let refused = err(api.dispatch(add_track(&path)));
        assert_eq!(refused.code, ErrorCode::NotOpen);

        window.live.store(true, Ordering::Relaxed);
        ok(api.dispatch(add_track(&path)));
    }

    #[test]
    fn a_window_that_has_moved_on_says_the_project_is_not_open() {
        let (mut api, scratch, _events) = api();
        let (path, open, _window) = handed_to_window(&mut api, &scratch, "First", true);
        let other = project(&mut api, &scratch, "Second");
        ok(api.dispatch(Request::ProjectClose {
            path: other.clone(),
            save: false,
        }));
        // The register still says the window has the first, but the
        // window's session is the second by the time the call lands.
        let moved = WindowStandIn::open(&other, &open, true);
        api.share_window(Arc::clone(&moved) as Arc<dyn WindowLink>);

        let refused = err(api.dispatch(add_track(&path)));
        assert_eq!(refused.code, ErrorCode::NotOpen);
        assert!(
            !moved.session().can_undo(),
            "and the edit did not land on the project the window has now"
        );
    }

    #[test]
    fn a_window_that_lends_its_project_says_so_in_the_version() {
        let (mut api, scratch, _events) = api();
        let live = || "project.live".to_owned();
        assert!(!api.version().capabilities.contains(&live()));
        handed_to_window(&mut api, &scratch, "Version", false);
        assert!(api.version().capabilities.contains(&live()));
    }
}
