// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah and Concat contributors

//! The launch screen's sheet: a new project's name, place, shape, size
//! and rate, the verb that opens one that already exists, and the project
//! grid's own two verbs.

use std::path::{Path, PathBuf};

use concat_host::projects;

use crate::i18n::{t, tf};
use crate::panes::import_progress::ImportJob;
use crate::platform;
use crate::studio::{
    ASPECTS, RATES, SIZES, Studio, custom_frame, custom_rate, fps_of, frame_size, home_folder,
};
use crate::ui::StartData;

/// Everything that can happen to the launch screen's sheet.
#[derive(Clone, Debug)]
pub enum StartMsg {
    /// Put up the sheet a new project is described on.
    Compose,
    /// New from files, including standalone audio and items outside Photos.
    ComposeFiles,
    CancelImport,
    Prepared {
        request: u64,
        epoch: u64,
        results: Vec<Result<concat_host::media::MediaSummary, String>>,
    },
    DraftReady {
        request: u64,
        epoch: u64,
        result: Result<projects::ProjectInfo, String>,
        imports: Vec<Result<concat_host::media::MediaSummary, String>>,
    },
    /// Take it down, keeping what was typed for next time.
    Dismiss,
    NameEdited(String),
    LocationEdited(String),
    /// The frame's shape: 16:9, 9:16, 1:1, 4:3.
    AspectChanged(i32),
    /// The frame's size, as the short edge: 720p, 1080p, 4K.
    SizeChanged(i32),
    RateChanged(i32),
    /// The custom frame's sides and rate, as typed.
    CustomWidth(f32),
    CustomHeight(f32),
    CustomFps(f32),
    /// What shows where no picture covers the frame, `[r, g, b, a]`.
    CanvasChanged([u8; 4]),
    DismissError,
    /// Pick where the project folder goes.
    Browse,
    /// The folder the picker answered with.
    FolderChosen(String),
    Create,
    /// Open a project that already exists, picked from disk.
    Open,
    /// The folder the Open picker answered with.
    OpenChosen(PathBuf),
    /// Make a project of a CapCut draft, picked from CapCut's drafts.
    ImportCapcut,
    /// The folder Import was answered with.
    CapcutChosen(PathBuf),
    OpenRecent(String),
    ForgetRecent(String),
    /// Show a project's folder in the file manager.
    RevealRecent(String),
    /// What the projects' search field holds now.
    SearchEdited(String),
    /// How the projects are ordered: [`SORT_RECENT`] or [`SORT_NAME`].
    Sort(i32),
    /// One of the learn-and-community cards, or the version line, by the
    /// name [`link`] knows it by.
    Link(String),
    /// Files or folders dropped on the launch screen: a project folder
    /// opens, and anything else starts a new project to go into.
    Dropped(Vec<PathBuf>),
}

/// The projects in the order they were last opened, newest first.
pub const SORT_RECENT: i32 = 0;
/// The projects by name, A to Z.
pub const SORT_NAME: i32 = 1;

/// The recents the grid shows: those whose name or folder holds every
/// word of the query, ignoring case, newest first or by name. A missing
/// folder is found and sorted like any other.
pub fn shown<'a>(
    recents: &'a [projects::Recent],
    query: &str,
    sort: i32,
) -> Vec<&'a projects::Recent> {
    let words: Vec<String> = query.split_whitespace().map(str::to_lowercase).collect();
    let mut shown: Vec<&projects::Recent> = recents
        .iter()
        .filter(|recent| {
            let name = recent.info.name.to_lowercase();
            let path = recent.info.path.to_lowercase();
            words
                .iter()
                .all(|word| name.contains(word.as_str()) || path.contains(word.as_str()))
        })
        .collect();
    if sort == SORT_NAME {
        shown.sort_by_cached_key(|recent| recent.info.name.to_lowercase());
    }
    shown
}

/// The official site, which the guides and the developer docs are pages of:
/// the same site as [`HOME`], under its own paths.
const SITE: &str = "https://concatapp.com";
/// Concat's home on the web: its library and its forum.
const HOME: &str = "https://concatapp.com/";
/// The repository: the code, the issues, the releases.
pub const REPOSITORY: &str = "https://github.com/beyondchenlin/Concat";

/// Where each of the launch screen's links goes, by the name the screen
/// sends. One table, so a moved page is one line here. Every address is a
/// page of the website's own content - src/content/guides in its
/// repository - or the repository's, and None for a name nobody sends.
/// "shortcuts" is not here: it opens Settings, not a page.
pub fn link(name: &str) -> Option<String> {
    Some(match name {
        "guides" => format!("{SITE}/guides/"),
        "report" => format!("{SITE}/guides/report-a-problem/"),
        "github" => REPOSITORY.to_owned(),
        // This development build must not claim an upstream release as
        // this product's change history or assume a published product tag.
        "news" => format!("{REPOSITORY}/releases"),
        // The gradient card: Concat's home on the web.
        "website" => HOME.to_owned(),
        // The invite the README carries.
        "discord" => "https://discord.gg/DVuPfpXfqP".to_owned(),
        // Product releases, including development builds with no published
        // matching tag. Upstream learning and licence links remain separate.
        "release-notes" => format!("{REPOSITORY}/releases"),
        _ => return None,
    })
}

/// The sheet on the launch screen.
pub struct StartPane {
    /// The sheet is up. Down again once the project it describes opens,
    /// and not before: a create that fails keeps the form, and its notice,
    /// on screen.
    pub composing: bool,
    pub name: String,
    /// Whether `name` is the person's: typed into the field, and not
    /// blank or a name of the sheet's own. A name the sheet made up moves
    /// on whenever the sheet comes up - past the folders already there,
    /// and into the language chosen since - whatever language it was made
    /// in; the person's is kept as typed.
    typed: bool,
    pub location: String,
    /// Index into [`ASPECTS`].
    pub aspect: usize,
    /// Index into [`SIZES`], or one past its end for a custom frame.
    pub size: usize,
    /// Index into [`RATES`], or one past its end for a custom rate.
    pub rate: usize,
    /// The custom frame, even on both sides; seeded from the preset that
    /// was picked when Custom was, so the fields start from a real frame.
    pub custom_size: (u32, u32),
    /// The custom rate, as an exact fraction.
    pub custom_rate: (i64, i64),
    /// What shows where no picture covers the frame (#456): black, as
    /// every project before it had.
    pub canvas: [u8; 4],
    pub busy: bool,
    request: u64,
    import_job: Option<ImportJob>,
    pub error: String,
    /// The projects' search, as typed; empty shows them all.
    pub query: String,
    /// [`SORT_RECENT`] or [`SORT_NAME`].
    pub sort: i32,
    /// Media dropped on the launch screen, waiting for the project the
    /// sheet is about to make: imported into it once it opens, and let go
    /// if the sheet is put down instead.
    pub dropped: Vec<PathBuf>,
}

impl Default for StartPane {
    fn default() -> Self {
        Self {
            composing: false,
            name: untitled_word(),
            typed: false,
            location: default_location(),
            aspect: 0,
            // 1080p, not the first of the three. The size everything else
            // in the app assumes, and the one a phone and a desk agree on.
            size: 1,
            rate: 3,
            custom_size: (1920, 1080),
            custom_rate: (30, 1),
            canvas: [0, 0, 0, 255],
            busy: false,
            request: 0,
            import_job: None,
            error: String::new(),
            query: String::new(),
            sort: SORT_RECENT,
            dropped: Vec::new(),
        }
    }
}

/// Puts the folder the last project went in into the sheet's Location in
/// place of `default`, once a thread of its own has found it is still a
/// folder. Looking can take the system's network time-out - tens of
/// seconds for a mapped drive whose share is offline - so the launch never
/// waits on it: until the answer, and when the folder is gone or the look
/// never comes back, the sheet offers the default. A Location typed or
/// chosen meanwhile is left as it is.
pub fn offer_remembered_folder(prefs: &crate::prefs::Preferences, default: &str) {
    if prefs.last_project_location.is_none() {
        return;
    }
    let prefs = prefs.clone();
    let default = default.to_owned();
    let looked = std::thread::Builder::new()
        .name("project folder".to_owned())
        .spawn(move || {
            let Some(folder) = prefs.project_folder().map(str::to_owned) else {
                log::info!(
                    "start: the folder the last project went in is not there now; new projects go in the default"
                );
                return;
            };
            crate::host::on_ui(move |studio, _, _| {
                if studio.start.location == default && !studio.start.busy {
                    studio.start.location = folder;
                }
            });
        });
    if let Err(error) = looked {
        log::warn!(
            "start: wanted to look for the folder the last project went in and could not start a thread to ({error}); new projects go in the default"
        );
    }
}

/// Where a new project goes unless told otherwise; see [`location_on`].
fn default_location() -> String {
    if concat_host::dirs::AppDirs::is_isolated_build()
        && let Some(root) = std::env::var_os("BK_CUT_SYNC_TEST_ROOT")
        && let Some(parent) = std::path::Path::new(&root).parent()
    {
        return parent.join("Projects").to_string_lossy().into_owned();
    }
    location_on(dirs::document_dir(), home_folder)
}

/// Use the Documents directory named by the OS, including redirections.
/// Merely choosing a default never moves any existing project.
fn location_on(documents: Option<PathBuf>, home: impl Fn(&str) -> String) -> String {
    documents
        .map(|folder| {
            folder
                .join("BK CUT")
                .join("Projects")
                .to_string_lossy()
                .into_owned()
        })
        .unwrap_or_else(|| home("Documents/BK CUT/Projects"))
}

/// What a project is called before anyone names it, in the interface's
/// language: the sheet's suggestion, numbered when taken, and the
/// window's name for the project before one opens.
pub fn untitled_word() -> String {
    t("common.untitledProject")
}

/// Whether `name` is one this sheet made up rather than one somebody
/// typed: "Untitled project", or that with a number after it.
fn is_untitled(name: &str) -> bool {
    let name = name.trim();
    let word = untitled_word();
    name.is_empty()
        || name == word
        || name
            .strip_prefix(word.as_str())
            .and_then(|rest| rest.strip_prefix(' '))
            .is_some_and(|number| number.parse::<u32>().is_ok_and(|n| n >= 2))
}

/// The first of "Untitled project", "Untitled project 2", ... whose folder
/// is not `taken`. A second new project in the same place used to be
/// refused as "already exists" until it was renamed by hand.
/// https://github.com/jub0t/Concat/issues/151
fn first_free_untitled(taken: impl Fn(&str) -> bool) -> String {
    let word = untitled_word();
    std::iter::once(word.clone())
        .chain((2u32..).map(|count| format!("{word} {count}")))
        .find(|name| !taken(&projects::folder_name(name)))
        .expect("the numbers do not run out")
}

/// A late successful creation is an unused candidate, never a reason to
/// replace the project explicitly chosen while its directory was being made.
fn remember_unopened(info: projects::ProjectInfo) {
    crate::host::spawn(
        move || projects::drafts::remember_unopened(&info),
        |studio, _, _, result| {
            if let Err(error) = result {
                studio.notify(&error, true);
            }
        },
    );
}

impl StartPane {
    /// Applies one message. The studio is the rest of the window; while
    /// this runs the studio's copy of the pane is a blank it must not read.
    pub fn update(&mut self, msg: StartMsg, studio: &mut Studio) {
        match msg {
            StartMsg::Compose => self.compose_draft(studio, false),
            StartMsg::ComposeFiles => self.compose_draft(studio, true),
            StartMsg::CancelImport => {
                if self.import_job.is_some() {
                    self.retire_request();
                    self.dropped.clear();
                    studio.notify(&t("import.cancelled"), false);
                }
            }
            StartMsg::Prepared {
                request,
                epoch,
                results,
            } => {
                if request != self.request {
                    return;
                }
                self.busy = false;
                if epoch != crate::host::project_epoch() {
                    return;
                }
                if results.iter().any(Result::is_ok) {
                    if let Some(job) = self.import_job.take() {
                        job.finish();
                    }
                    self.begin_draft(studio, results);
                } else if !results.is_empty() {
                    if let Some(job) = self.import_job.take() {
                        job.finish();
                    }
                    let errors = results
                        .into_iter()
                        .filter_map(Result::err)
                        .map(|error| crate::host::probe_error(&error))
                        .collect::<Vec<_>>();
                    studio.notify(&errors.join("\n"), true);
                } else if let Some(job) = self.import_job.take() {
                    job.finish();
                }
            }
            StartMsg::DraftReady {
                request,
                epoch,
                result,
                imports,
            } => {
                if request != self.request {
                    if let Ok(info) = result {
                        remember_unopened(info);
                    }
                    return;
                }
                self.busy = false;
                if epoch != crate::host::project_epoch() {
                    if let Ok(info) = result {
                        remember_unopened(info);
                    }
                    return;
                }
                if let Some(job) = self.import_job.take() {
                    job.finish();
                }
                match result.and_then(|info| {
                    let path = info.path.clone();
                    match studio.open_project(info.clone()) {
                        Ok(()) => Ok(path),
                        Err(error) => {
                            remember_unopened(info);
                            Err(error)
                        }
                    }
                }) {
                    Ok(path) => {
                        self.composing = false;
                        self.error.clear();
                        studio.prefs.last_project_location = Some(self.location.clone());
                        studio.prefs.empty_draft_path = Some(path);
                        studio.prefs.save(&studio.host.dirs);
                        if !imports.is_empty() {
                            studio.handle(crate::panes::Msg::Media(
                                crate::panes::media_bin::MediaMsg::InitialImported(imports),
                            ));
                        }
                        let dropped = std::mem::take(&mut self.dropped);
                        if !dropped.is_empty() {
                            studio.handle(crate::panes::Msg::Media(
                                crate::panes::media_bin::MediaMsg::Import(dropped),
                            ));
                        }
                    }
                    Err(error) => {
                        self.error = error.clone();
                        // The new-project defaults remain editable in Settings.
                        // A failed create must not expose the retired setup form.
                        self.composing = false;
                        studio.notify(&error, true);
                    }
                }
            }
            StartMsg::Dismiss => {
                self.retire_request();
                self.composing = false;
                // The notice belongs to the attempt it reported on, not to
                // the next time the sheet comes up; and so do the files
                // dropped to start it.
                self.error.clear();
                self.dropped.clear();
            }
            StartMsg::NameEdited(name) => self.name_edited(name),
            StartMsg::LocationEdited(path) => self.location = path,
            StartMsg::AspectChanged(index) => {
                self.aspect = (index.max(0) as usize).min(ASPECTS.len() - 1);
            }
            StartMsg::SizeChanged(index) => {
                let index = (index.max(0) as usize).min(SIZES.len());
                if index == SIZES.len() && !self.custom_frame() {
                    self.custom_size = self.frame();
                }
                self.size = index;
            }
            StartMsg::RateChanged(index) => {
                let index = (index.max(0) as usize).min(RATES.len());
                if index == RATES.len() && !self.custom_rate_on() {
                    self.custom_rate = self.rate();
                }
                self.rate = index;
            }
            StartMsg::CustomWidth(width) => {
                self.custom_size = custom_frame(width, self.custom_size.1 as f32);
            }
            StartMsg::CustomHeight(height) => {
                self.custom_size = custom_frame(self.custom_size.0 as f32, height);
            }
            StartMsg::CustomFps(fps) => self.custom_rate = custom_rate(f64::from(fps)),
            StartMsg::CanvasChanged(canvas) => self.canvas = canvas,
            StartMsg::DismissError => self.error.clear(),
            // The picker runs with the studio unborrowed and answers as a
            // message of its own; see `host::after_dialog`.
            StartMsg::Browse => {
                let title = t("start.whereShouldProjectFolder");
                let current = self.location.clone();
                crate::host::after_dialog(
                    move || platform::pick_folder(&title, &current),
                    |studio, _, _, folder| {
                        studio.handle(crate::panes::Msg::Start(StartMsg::FolderChosen(
                            folder.to_string_lossy().into_owned(),
                        )));
                    },
                );
            }
            StartMsg::FolderChosen(folder) => self.location = folder,
            StartMsg::Create => self.begin_draft(studio, Vec::new()),
            StartMsg::Open => self.open(),
            StartMsg::OpenChosen(folder) => {
                self.retire_request();
                self.dropped.clear();
                Self::open_chosen(&folder, &self.location, studio);
            }
            // Anything but a draft says it is not one, rather than that it is
            // no Concat project.
            StartMsg::CapcutChosen(folder) => {
                Self::import_capcut(&folder, &self.location, studio);
            }
            StartMsg::ImportCapcut => {
                let title = t("start.importCapcut");
                let drafts = concat_host::capcut::drafts_folder()
                    .map(|folder| folder.to_string_lossy().into_owned())
                    .unwrap_or_default();
                crate::host::after_dialog(
                    move || platform::pick_folder(&title, &drafts),
                    |studio, _, _, folder| {
                        studio.handle(crate::panes::Msg::Start(StartMsg::CapcutChosen(folder)));
                    },
                );
            }
            // Both of the grid's verbs report through the toast, as Open
            // does: the sheet is down while a card is pressed, and a notice
            // inside it would go unseen.
            StartMsg::OpenRecent(path) => {
                self.retire_request();
                self.dropped.clear();
                // A folder that has gone says so in words, not as the
                // manifest file it could not read.
                if !projects::is_project(Path::new(&path)) {
                    studio.notify(&tf("start.folderMissing", &[&path]), true);
                    studio.recents = projects::recents(&studio.host.dirs.config);
                    return;
                }
                if let Err(error) = studio.open_project_at(&path) {
                    studio.notify(&error, true);
                }
            }
            StartMsg::ForgetRecent(path) => {
                if let Err(error) = projects::forget(&studio.host.dirs.config, &path) {
                    studio.notify(&error, true);
                }
                studio.recents = projects::recents(&studio.host.dirs.config);
            }
            StartMsg::RevealRecent(path) => {
                if let Err(error) = platform::reveal(&path) {
                    studio.notify(&error, true);
                }
            }
            StartMsg::SearchEdited(query) => self.query = query,
            StartMsg::Sort(sort) => {
                self.sort = if sort == SORT_NAME {
                    SORT_NAME
                } else {
                    SORT_RECENT
                };
            }
            StartMsg::Link(name) => {
                if name == "shortcuts" {
                    use crate::panes::settings::{SHORTCUTS_PAGE, SettingsMsg};
                    studio.handle(crate::panes::Msg::Settings(SettingsMsg::Open));
                    studio.handle(crate::panes::Msg::Settings(SettingsMsg::PageChanged(
                        SHORTCUTS_PAGE,
                    )));
                    return;
                }
                let Some(url) = link(&name) else {
                    log::warn!(
                        "start: the launch screen asked for a link called {name:?}, which there is none of; nothing opened"
                    );
                    return;
                };
                if let Err(error) = platform::open_link(&url) {
                    studio.notify(&tf("start.couldNotOpenLink", &[&url, &error]), true);
                }
            }
            StartMsg::Dropped(paths) => self.dropped_on(paths, studio),
        }
    }

    /// The name field as the person left it: only they edit it. Emptied,
    /// or left as one of the sheet's own names, it is the sheet's to
    /// suggest again.
    fn name_edited(&mut self, name: String) {
        self.typed = !is_untitled(&name);
        self.name = name;
    }

    /// Puts the sheet up. A name somebody typed is kept for next time; one
    /// the sheet made up is made again, in the language the interface is
    /// in now, past the folders already in the location: the one made at
    /// start-up, or before the language last changed, is no longer right.
    fn compose(&mut self) {
        self.composing = true;
        if !self.typed {
            self.name = self.free_untitled();
        }
    }

    /// An explicit project folder opens. Media starts a persistent desktop
    /// draft, or goes through the same validation as an accepted phone
    /// selection before a phone draft can be created.
    fn dropped_on(&mut self, paths: Vec<PathBuf>, studio: &mut Studio) {
        // An explicit project always wins over a pending automatic draft.
        if let Some(folder) = paths
            .iter()
            .find(|path| projects::is_project(path) || concat_host::capcut::is_draft(path))
        {
            self.retire_request();
            self.dropped.clear();
            self.composing = false;
            Self::open_chosen(folder, &self.location, studio);
            return;
        }
        let media: Vec<PathBuf> = paths.into_iter().filter(|path| path.exists()).collect();
        if media.is_empty() {
            studio.notify(&t("start.dropNothingToOpen"), true);
            return;
        }
        // Paths already supplied by the platform must not open another
        // picker. Phone drops use the same request and validation path as
        // an accepted selection, including cancellation and epoch checks.
        // A second desktop drop during a pending draft joins the queued import.
        for path in media {
            if !self.dropped.contains(&path) {
                self.dropped.push(path);
            }
        }
        if !self.busy && !self.composing {
            self.update(StartMsg::Compose, studio);
        }
    }

    pub(crate) fn retire_imports(&mut self) {
        self.retire_request();
        self.dropped.clear();
        self.composing = false;
    }

    fn retire_request(&mut self) {
        if let Some(job) = self.import_job.take() {
            job.cancel();
        }
        self.request = self.request.wrapping_add(1);
        self.busy = false;
    }

    /// The normal entry: a desk enters a persistent draft; a phone first
    /// selects and validates sources without creating a project.
    fn compose_draft(&mut self, studio: &mut Studio, _files: bool) {
        if self.busy {
            return;
        }
        self.error.clear();
        if studio
            .session
            .as_ref()
            .is_some_and(|session| session.is_unused_draft())
            && !studio.script.has_user_work()
            && !agent_has_user_work()
        {
            studio.on_start = false;
            let dropped = std::mem::take(&mut self.dropped);
            if !dropped.is_empty() {
                studio.handle(crate::panes::Msg::Media(
                    crate::panes::media_bin::MediaMsg::Import(dropped),
                ));
            }
            return;
        }
        if studio.session.is_none()
            && let Some(path) = studio.prefs.empty_draft_path.clone()
            && projects::drafts::reusable(&path)
        {
            match studio.open_project_at(&path) {
                Ok(()) => {
                    self.composing = false;
                    let dropped = std::mem::take(&mut self.dropped);
                    if !dropped.is_empty() {
                        studio.handle(crate::panes::Msg::Media(
                            crate::panes::media_bin::MediaMsg::Import(dropped),
                        ));
                    }
                    return;
                }
                Err(error) => {
                    studio.notify(&error, true);
                    return;
                }
            }
        }
        self.location = effective_location(studio);
        self.begin_draft(studio, Vec::new());
    }

    fn begin_draft(
        &mut self,
        studio: &mut Studio,
        imports: Vec<Result<concat_host::media::MediaSummary, String>>,
    ) {
        if self.busy {
            return;
        }
        if self.location.trim().is_empty() {
            self.location = effective_location(studio);
        }
        self.busy = true;
        self.composing = false;
        self.request = self.request.wrapping_add(1);
        let request = self.request;
        let epoch = crate::host::project_epoch();
        let location = self.location.clone();
        let defaults = studio.prefs.new_project_defaults.clone();
        let base = format!("{} {}", untitled_word(), local_stamp());
        crate::host::spawn(
            move || {
                if let Some(info) = projects::drafts::take_unopened(
                    &location,
                    defaults.frame(),
                    defaults.match_media,
                )? {
                    return Ok(info);
                }
                let mut number = 1_u64;
                let name = loop {
                    let candidate = if number == 1 {
                        base.clone()
                    } else {
                        format!("{base} {number}")
                    };
                    if !Path::new(&location)
                        .join(projects::folder_name(&candidate))
                        .exists()
                    {
                        break candidate;
                    }
                    number += 1;
                };
                projects::create_draft(&location, &name, defaults.frame(), defaults.match_media)
            },
            move |studio, _, _, result| {
                studio.handle(crate::panes::Msg::Start(StartMsg::DraftReady {
                    request,
                    epoch,
                    result,
                    imports,
                }));
            },
        );
    }

    /// Opens a project folder that already exists.
    ///
    /// The folder is checked before it is read, so picking the wrong one
    /// says which folder and what was wrong with it rather than reporting a
    /// missing file by its path — which is what `projects::open` has to say
    /// about a folder that was never a project in the first place.
    ///
    /// This is also what File › Open project does, from the menu bar of a
    /// window that already has a project in it. That is why it reports
    /// through the toast rather than through the sheet's notice: the sheet
    /// is down when this is pressed, and half the presses of this never see
    /// the launch screen at all.
    ///
    /// The picker runs with the studio unborrowed, as Browse's does, and
    /// the folder comes back as [`StartMsg::OpenChosen`]; see
    /// `host::after_dialog`.
    fn open(&self) {
        let title = t("start.openAProject");
        let current = self.location.clone();
        crate::host::after_dialog(
            move || platform::pick_folder(&title, &current),
            |studio, _, _, folder| {
                studio.handle(crate::panes::Msg::Start(StartMsg::OpenChosen(folder)));
            },
        );
    }

    /// The folder Open was answered with: checked, then opened. A CapCut
    /// draft is made a project of first, under `location` - where a new
    /// project goes - and the draft itself is left as it was (#477).
    fn open_chosen(folder: &Path, location: &str, studio: &mut Studio) {
        let path = folder.to_string_lossy().into_owned();
        if !projects::is_project(folder) && concat_host::capcut::is_draft(folder) {
            Self::import_capcut(folder, location, studio);
            return;
        }
        if !projects::is_project(folder) {
            studio.notify(&tf("start.notConcatProjectFolder", &[&path]), true);
            return;
        }
        if let Err(error) = studio.open_project_at(&path) {
            studio.notify(&error, true);
        }
    }

    /// Makes a project of the CapCut draft in `folder` and opens it, saying
    /// how much of it came across: what did not is named in the log.
    fn import_capcut(folder: &Path, location: &str, studio: &mut Studio) {
        let imported = concat_host::capcut::import(folder, location);
        match imported {
            Ok(import) => {
                let left = import.notes.len();
                if let Err(error) = studio.open_project(import.project) {
                    studio.notify(&error, true);
                    return;
                }
                let said = if left == 0 {
                    t("start.capcutImported")
                } else {
                    tf("start.capcutImportedSome", &[&left])
                };
                studio.notify(&said, false);
            }
            Err(error) => {
                log::error!(
                    "project: making a project of the draft {} failed: {error}; nothing was made",
                    folder.display()
                );
                studio.notify(&tf("start.capcutImportFailed", &[&error]), true);
            }
        }
    }

    /// The first untitled name with no folder of that name where the sheet
    /// says the project goes. Any folder counts, not only a project: a new
    /// project is not made inside something that is already there.
    fn free_untitled(&self) -> String {
        let location = self.location.trim();
        if location.is_empty() {
            return untitled_word();
        }
        first_free_untitled(|folder| Path::new(location).join(folder).exists())
    }

    /// Whether the frame is typed rather than picked.
    fn custom_frame(&self) -> bool {
        self.size >= SIZES.len()
    }

    /// Whether the rate is typed rather than picked.
    fn custom_rate_on(&self) -> bool {
        self.rate >= RATES.len()
    }

    /// The frame the sheet describes: the typed one, or the shape at the
    /// size.
    fn frame(&self) -> (u32, u32) {
        if self.custom_frame() {
            self.custom_size
        } else {
            frame_size(self.aspect, self.size)
        }
    }

    /// The rate the sheet describes, as an exact fraction.
    fn rate(&self) -> (i64, i64) {
        if self.custom_rate_on() {
            self.custom_rate
        } else {
            let (_, num, den) = RATES[self.rate];
            (num, den)
        }
    }

    /// The sheet as Slint shows it.
    pub fn data(&self) -> StartData {
        let (width, height) = self.frame();
        let (num, den) = self.rate();
        StartData {
            composing: self.composing,
            name: self.name.as_str().into(),
            location: self.location.as_str().into(),
            aspect: self.aspect as i32,
            size: self.size as i32,
            rate: self.rate as i32,
            size_readout: format!("{width} x {height}").into(),
            canvas: slint::Color::from_argb_u8(
                self.canvas[3],
                self.canvas[0],
                self.canvas[1],
                self.canvas[2],
            ),
            custom_width: width as f32,
            custom_height: height as f32,
            custom_fps: fps_of(num, den) as f32,
            frame_aspect: width as f32 / height.max(1) as f32,
            rate_readout: format!("{num}/{den} fps").into(),
            rate_options: slint::ModelRc::from(std::rc::Rc::new(slint::VecModel::from(
                RATES
                    .iter()
                    .map(|(label, _, _)| slint::SharedString::from(format!("{label} fps")))
                    .chain(std::iter::once(t("common.custom").into()))
                    .collect::<Vec<_>>(),
            ))),
            busy: self.busy,
            error: self.error.as_str().into(),
            dropped: self.dropped.len() as i32,
            query: self.query.as_str().into(),
            sort: self.sort,
        }
    }
}

/// Mobile roots remain the installed application's existing persistent mapping.
pub(crate) fn effective_location(studio: &Studio) -> String {
    studio
        .prefs
        .new_project_defaults
        .location
        .clone()
        .or_else(|| studio.prefs.project_folder().map(str::to_owned))
        .unwrap_or_else(default_location)
}

fn agent_has_user_work() -> bool {
    let mut has_work = false;
    crate::host::Shell::with(|shell, _| {
        has_work = shell
            .agent_pane
            .try_borrow()
            .map_or(true, |pane| pane.has_user_work());
    });
    has_work
}

fn local_stamp() -> String {
    #[cfg(windows)]
    {
        #[link(name = "kernel32")]
        unsafe extern "system" {
            fn GetLocalTime(value: *mut [u16; 8]);
        }
        let mut value = [0_u16; 8];
        // SYSTEMTIME is eight consecutive WORD values owned by this call.
        unsafe {
            GetLocalTime(&mut value);
        }
        return format!(
            "{:04}{:02}{:02}-{:02}{:02}{:02}",
            value[0], value[1], value[3], value[4], value[5], value[6]
        );
    }
    #[cfg(any(target_os = "android", target_os = "linux", target_os = "macos"))]
    {
        let seconds = unsafe { libc::time(std::ptr::null_mut()) };
        let mut value = std::mem::MaybeUninit::<libc::tm>::uninit();
        if !unsafe { libc::localtime_r(&seconds, value.as_mut_ptr()) }.is_null() {
            let value = unsafe { value.assume_init() };
            return format!(
                "{:04}{:02}{:02}-{:02}{:02}{:02}",
                value.tm_year + 1900,
                value.tm_mon + 1,
                value.tm_mday,
                value.tm_hour,
                value.tm_min,
                value.tm_sec
            );
        }
    }
    #[allow(unreachable_code)]
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|time| time.as_secs().to_string())
        .unwrap_or_else(|_| "0".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn new_projects_use_the_system_documents_directory_or_product_default() {
        let home = |name: &str| format!("/home/{name}");
        assert_eq!(
            PathBuf::from(location_on(Some(PathBuf::from("/documents")), home)),
            Path::new("/documents").join("BK CUT").join("Projects")
        );
        assert_eq!(location_on(None, home), "/home/Documents/BK CUT/Projects");
    }

    /// The next untitled name skips every folder already there, and starts
    /// over at the plain name once that is free again.
    #[test]
    fn a_second_untitled_project_gets_a_name_of_its_own() {
        // The names are the interface's words: English, held so, while
        // another test may be choosing a language.
        let _english = crate::i18n::language_lock();
        assert_eq!(first_free_untitled(|_| false), "Untitled project");
        let taken = ["Untitled project", "Untitled project 2"];
        assert_eq!(
            first_free_untitled(|folder| taken.contains(&folder)),
            "Untitled project 3"
        );
        let taken = ["Untitled project 2"];
        assert_eq!(
            first_free_untitled(|folder| taken.contains(&folder)),
            "Untitled project"
        );
    }

    /// The search finds by every word, in the name or the folder, and the
    /// sort by name ignores case; the list's own order is the recent one.
    #[test]
    fn the_projects_search_and_sort() {
        let recent = |name: &str, path: &str| projects::Recent {
            info: projects::ProjectInfo {
                canvas: [0, 0, 0, 255],
                path: path.into(),
                name: name.into(),
                width: 1920,
                height: 1080,
                rate_num: 30,
                rate_den: 1,
                opened_at: 0,
            },
            present: true,
            edited_at: None,
        };
        let list = [
            recent("beach vlog", "/v/summer/beach"),
            recent("Podcast 12", "/v/pods/12"),
            recent("Apple ad", "/v/clients/apple"),
        ];
        let names = |shown: Vec<&projects::Recent>| -> Vec<String> {
            shown
                .iter()
                .map(|recent| recent.info.name.clone())
                .collect()
        };
        assert_eq!(
            names(shown(&list, "", SORT_RECENT)),
            ["beach vlog", "Podcast 12", "Apple ad"]
        );
        assert_eq!(
            names(shown(&list, "", SORT_NAME)),
            ["Apple ad", "beach vlog", "Podcast 12"]
        );
        assert_eq!(names(shown(&list, "SUMMER", SORT_RECENT)), ["beach vlog"]);
        assert_eq!(names(shown(&list, "pod 12", SORT_RECENT)), ["Podcast 12"]);
        assert!(shown(&list, "nothing", SORT_RECENT).is_empty());
    }

    /// Every link the launch screen sends goes somewhere, and the release
    /// notes point to the product history, including unpublished dev builds.
    #[test]
    fn every_link_has_an_address() {
        for name in [
            "guides",
            "report",
            "github",
            "discord",
            "website",
            "news",
            "release-notes",
        ] {
            assert!(
                link(name).is_some_and(|url| url.starts_with("https://")),
                "{name}"
            );
        }
        assert_eq!(
            link("release-notes").unwrap(),
            format!("{REPOSITORY}/releases")
        );
        assert_eq!(link("news"), link("release-notes"));
        assert_eq!(link("nowhere"), None);
    }

    /// Only a name the sheet made up is replaced; a typed one is kept.
    #[test]
    fn only_a_made_up_name_moves_on() {
        let _english = crate::i18n::language_lock();
        for name in [
            "",
            "  ",
            "Untitled project",
            "Untitled project 2",
            "Untitled project 41",
        ] {
            assert!(is_untitled(name), "{name:?}");
        }
        for name in [
            "My film",
            "Untitled project 1",
            "Untitled project two",
            "Untitled projects",
            "Untitled project 2 final",
        ] {
            assert!(!is_untitled(name), "{name:?}");
        }
    }

    /// Composing again after a project was made in the same place offers
    /// the next free name, not the one that would be refused.
    #[test]
    fn compose_offers_a_name_that_is_free_in_the_location() {
        let _english = crate::i18n::language_lock();
        let root = std::env::temp_dir().join(format!("concat-untitled-{}", std::process::id()));
        std::fs::create_dir_all(root.join("Untitled project")).unwrap();
        let pane = StartPane {
            location: root.to_string_lossy().into_owned(),
            ..StartPane::default()
        };
        assert_eq!(pane.free_untitled(), "Untitled project 2");
        let _ = std::fs::remove_dir_all(&root);
    }

    /// The language chosen for the interface, for as long as the value
    /// lives, in a scratch config folder; English again after, whatever
    /// happens in between.
    struct Chosen {
        dirs: concat_host::AppDirs,
        root: PathBuf,
        _held: std::sync::MutexGuard<'static, ()>,
    }

    impl Chosen {
        fn language(code: &str, tag: &str) -> Chosen {
            let held = crate::i18n::language_lock();
            let root =
                std::env::temp_dir().join(format!("concat-start-{tag}-{}", std::process::id()));
            let dirs = concat_host::AppDirs::under(&root);
            crate::i18n::select(code, &dirs);
            Chosen {
                dirs,
                root,
                _held: held,
            }
        }
    }

    impl Drop for Chosen {
        fn drop(&mut self) {
            crate::i18n::select(crate::i18n::ENGLISH, &self.dirs);
            let _ = std::fs::remove_dir_all(&self.root);
        }
    }

    /// In another language the sheet suggests that language's word, then
    /// it numbered, past a folder of the word already in the location.
    #[test]
    fn the_suggested_name_is_in_the_chosen_language() {
        let chosen = Chosen::language("de", "de");
        let word = untitled_word();
        assert_eq!(word, "Unbenanntes Projekt");
        assert_eq!(first_free_untitled(|_| false), word);
        assert_eq!(
            first_free_untitled(|folder| folder == word),
            format!("{word} 2")
        );
        let location = chosen.root.join("projects");
        std::fs::create_dir_all(location.join(&word)).unwrap();
        let pane = StartPane {
            location: location.to_string_lossy().into_owned(),
            ..StartPane::default()
        };
        assert_eq!(pane.name, word);
        assert_eq!(pane.free_untitled(), format!("{word} 2"));
        let nowhere = StartPane {
            location: String::new(),
            ..StartPane::default()
        };
        assert_eq!(nowhere.free_untitled(), word);
    }

    /// A name the sheet made up in one language is still the sheet's in
    /// another: the sheet coming up again makes it afresh, in the language
    /// chosen since and past the folders there. A sheet made before the
    /// language was chosen - at start-up - does the same, so its first
    /// suggestion is never left in English.
    #[test]
    fn a_made_up_name_follows_the_language() {
        let chosen = Chosen::language(crate::i18n::ENGLISH, "follow");
        let location = chosen.root.join("projects");
        std::fs::create_dir_all(location.join("Untitled project")).unwrap();
        let mut pane = StartPane {
            location: location.to_string_lossy().into_owned(),
            ..StartPane::default()
        };
        pane.compose();
        assert_eq!(pane.name, "Untitled project 2");

        crate::i18n::select("pt-BR", &chosen.dirs);
        let word = untitled_word();
        assert_eq!(word, "Projeto sem título");
        std::fs::create_dir_all(location.join(&word)).unwrap();
        pane.compose();
        assert_eq!(pane.name, format!("{word} 2"));
    }

    /// What the person types is kept, whatever the language; blank, or
    /// left as one of the sheet's own names, it is the sheet's again.
    #[test]
    fn a_typed_name_is_kept_and_a_cleared_one_is_suggested_again() {
        let chosen = Chosen::language("fr", "typed");
        let mut pane = StartPane {
            location: chosen.root.join("projects").to_string_lossy().into_owned(),
            ..StartPane::default()
        };
        pane.name_edited("Untitled project".to_owned());
        pane.compose();
        assert_eq!(pane.name, "Untitled project", "typed, in another language");
        pane.name_edited("  ".to_owned());
        pane.compose();
        assert_eq!(pane.name, untitled_word());
        pane.name_edited(format!("{} 3", untitled_word()));
        pane.compose();
        assert_eq!(pane.name, untitled_word());
    }
}
