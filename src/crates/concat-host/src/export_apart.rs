// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! An export in a process of its own: the [`concat_worker::Job`] the window
//! hands every export to on a desktop.
//!
//! An export runs the most code Concat does not own: the graphics driver
//! under every frame it draws, FFmpeg's decoders and the chip's encoder. In
//! the window's process, any of them crashing took the editor with it, and
//! Direct3D 12 gives a process one device per adapter, so the export losing
//! its device was the preview losing its own (#824, #868). In a worker it
//! has a device of its own; a worker that dies in the graphics driver, or
//! hangs, costs the export one try, drawn again on the CPU
//! ([`concat_worker::Policy::default`]); one that dies anywhere else fails
//! the export there and then, saying how (#762). The window goes on
//! answering throughout.

use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::sync::atomic::AtomicBool;
use std::time::Duration;

use concat_core::Halt;
use concat_worker::{Context, Event, Policy};
use serde::{Deserialize, Serialize};

use crate::export::{ColorRange, ExportSpec, Progress, RateMode, VideoCodec};

/// The export job, as the worker table names it.
pub struct Export;

/// The parent's active profile, captured with its edit. A scheduled profile
/// switch must not make a later worker use another profile's effects or cache.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct SourceDirs {
    config: PathBuf,
    data: PathBuf,
}

impl SourceDirs {
    fn checked(&self, base: &crate::dirs::AppDirs) -> Result<crate::dirs::AppDirs, String> {
        if !self.config.is_absolute() || !self.data.is_absolute() {
            return Err("export profile paths must be absolute".into());
        }
        if self.config == base.config && self.data == base.data {
            return Ok(base.clone());
        }
        // Only the installation's original profile or one complete imported
        // profile is allowed. Never accept arbitrary paths from a job payload,
        // mixed config/data profiles, or traversal beneath the dedicated root.
        let root = self.config.parent().ok_or("missing export profile root")?;
        let name = root
            .file_name()
            .and_then(|part| part.to_str())
            .ok_or("invalid export profile identity")?;
        let expected = base
            .config
            .join(crate::profile_activation::PROFILES)
            .join(name);
        if self.config != expected.join("config") || self.data != expected.join("data") {
            return Err("export profile does not match an installation-owned profile".into());
        }
        // This also validates the receipt and refuses symlinks/reparse points.
        // It deliberately does not resolve the latest scheduled selection.
        crate::profile_activation::profile_dirs(base, name)
    }
}

/// Everything an export needs from the window.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Order {
    /// Directories actually used by the parent when it captured the edit.
    /// Missing fields in an older job are rejected before rendering.
    #[serde(default)]
    source_dirs: Option<SourceDirs>,
    /// A copy of the edit as it is now, saved or not, as its file's text.
    pub project: String,
    /// The project's folder, which its media's paths are relative to.
    pub project_dir: PathBuf,
    /// The file to write.
    pub output: String,
    /// See [`ExportSpec`].
    pub crf: u8,
    /// See [`ExportSpec`].
    pub preset: String,
    /// [`VideoCodec::name`].
    pub codec: String,
    /// See [`ExportSpec`].
    pub ten_bit: bool,
    /// [`RateMode::name`].
    pub rate_mode: String,
    /// See [`ExportSpec`].
    pub bitrate_kbps: u32,
    /// [`ColorRange::name`].
    pub color_range: String,
    /// See [`ExportSpec`].
    pub hdr: bool,
    /// The export's frame.
    pub width: u32,
    /// The export's frame.
    pub height: u32,
    /// The export's rate.
    pub rate_num: i64,
    /// The export's rate.
    pub rate_den: i64,
    /// The parent's effective decode device, captured when the job is
    /// created. The worker has no inherited process-local preference.
    /// None preserves software decoding; older orders also used software.
    #[serde(default)]
    pub decode_device: Option<String>,
    /// What the window's encoder probe found: each encoder, and whether it
    /// opened. The worker opens none the probe found does not.
    #[serde(default)]
    pub encoders: Vec<(String, bool)>,
    /// The ids of the packages the window's catalogue holds from its
    /// folders, the user's and the library's - the ones it loaded and
    /// whose shaders passed its trial. The worker loads the same folders
    /// and keeps these alone: a worker that loaded none exported the edit
    /// without every such effect and look the preview showed, and said
    /// nothing.
    pub packages: Vec<String>,
}

/// An export's progress on the wire: [`Progress`] with its stage as text.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Step {
    /// Frames done.
    pub frame: i64,
    /// Frames in all.
    pub total: i64,
    /// [`Progress::stage`].
    pub stage: String,
}

impl Step {
    /// The progress as the window knows it: a stage it has no words for is
    /// "rendering".
    fn progress(&self) -> Progress {
        Progress {
            frame: self.frame,
            total: self.total,
            stage: STAGES
                .into_iter()
                .find(|known| *known == self.stage)
                .unwrap_or("rendering"),
        }
    }
}

/// Every stage the window says in its own words.
const STAGES: [&str; 4] = [
    "rendering",
    concat_export::RENDERING_IN_SOFTWARE,
    "mixing audio",
    "muxing",
];

impl Order {
    /// The order for an export the window would run as `spec` on a copy of
    /// `project`, at its own frame and rate.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        project: &concat_doc::Document<concat_doc::model::Model>,
        project_dir: PathBuf,
        spec: &ExportSpec,
        width: u32,
        height: u32,
        rate_num: i64,
        rate_den: i64,
    ) -> Order {
        Order {
            source_dirs: None,
            project: concat_doc::file::write(project),
            project_dir,
            output: spec.output.clone(),
            crf: spec.crf,
            preset: spec.preset.clone(),
            codec: spec.codec.name().to_owned(),
            ten_bit: spec.ten_bit,
            rate_mode: spec.rate_mode.name().to_owned(),
            bitrate_kbps: spec.bitrate_kbps,
            color_range: spec.color_range.name().to_owned(),
            hdr: spec.hdr,
            width,
            height,
            rate_num,
            rate_den,
            decode_device: concat_media::hardware::hardware_device()
                .map(|device| device.name().to_owned()),
            encoders: concat_media::encode::known_encoders(),
            packages: concat_effects::Catalogue::builtin()
                .packages()
                .filter(|package| package.folder.is_some())
                .map(|package| package.id().to_owned())
                .collect(),
        }
    }

    /// Bind the parent's actual directories, including any imported profile.
    /// The worker checks their installation-owned structure before using them.
    pub fn with_dirs(mut self, dirs: &crate::dirs::AppDirs) -> Self {
        self.source_dirs = Some(SourceDirs {
            config: dirs.config.clone(),
            data: dirs.data.clone(),
        });
        self
    }

    fn requested_dirs_at(
        &self,
        base: &crate::dirs::AppDirs,
    ) -> Result<crate::dirs::AppDirs, String> {
        self.source_dirs
            .as_ref()
            .ok_or_else(|| "export job is missing its source profile".to_owned())?
            .checked(base)
    }

    fn requested_dirs(&self) -> Result<crate::dirs::AppDirs, String> {
        // locate_base keeps the isolated-build marker/root checks. Reading the
        // current selection here would defeat the captured parent directories.
        self.requested_dirs_at(&crate::dirs::AppDirs::locate_base()?)
    }

    /// Read the captured device name; reject an invalid job value.
    fn requested_decode_device(&self) -> Result<Option<concat_media::HwDevice>, String> {
        let Some(name) = self.decode_device.as_deref() else {
            return Ok(None);
        };
        concat_media::HwDevice::ALL
            .into_iter()
            .find(|device| device.name() == name)
            .map(Some)
            .ok_or_else(|| format!("unknown export decode device {name:?}"))
    }

    /// The edit, read back.
    fn document(&self) -> Result<concat_doc::Document<concat_doc::model::Model>, String> {
        let opened = concat_doc::file::read(self.project.as_bytes())
            .map_err(|error| format!("the edit did not read back: {error}"))?;
        // The parent writes a canonical native snapshot. The worker must
        // not silently repair, discard or reinterpret a captured edit.
        if concat_doc::file::write(&opened.document) != self.project {
            return Err("The captured export document did not round-trip exactly.".into());
        }
        Ok(opened.document)
    }

    /// The spec the window started from, read back.
    fn spec(&self) -> Result<ExportSpec, String> {
        Ok(ExportSpec {
            output: self.output.clone(),
            crf: self.crf,
            preset: self.preset.clone(),
            codec: VideoCodec::parse(&self.codec)
                .ok_or_else(|| format!("unknown codec {:?}", self.codec))?,
            ten_bit: self.ten_bit,
            rate_mode: RateMode::ALL
                .into_iter()
                .find(|mode| mode.name() == self.rate_mode)
                .ok_or_else(|| format!("unknown rate mode {:?}", self.rate_mode))?,
            bitrate_kbps: self.bitrate_kbps,
            color_range: ColorRange::parse(&self.color_range)
                .ok_or_else(|| format!("unknown colour range {:?}", self.color_range))?,
            hdr: self.hdr,
        })
    }
}

impl concat_worker::Job for Export {
    const NAME: &'static str = "export";
    type Request = Order;
    type Progress = Step;
    type Output = String;

    /// The export as the window would run it in its own process: the
    /// titles painted at the export's frame, the edit flattened, and the
    /// render on a device this process opens.
    fn run(order: Order, context: &Context<Step>) -> Result<String, Halt> {
        let dirs = order.requested_dirs().map_err(Halt::Failed)?;
        // For the runs that prove how a worker's death is taken. Set to
        // `elsewhere`, every worker dies as a crash outside the driver
        // does - the heap's own check, an abort - with no crash line, and
        // the export fails at once, its caller told (#762). Set to anything
        // else, the first worker dies as a crash in the driver kills it -
        // the crash handler's line naming the driver's module, then the
        // abort - and the second, drawing on the CPU, is let live.
        let abort = std::env::var("CONCAT_TEST_EXPORT_WORKER_ABORT").ok();
        if abort.as_deref() == Some("elsewhere") {
            log::warn!("export: CONCAT_TEST_EXPORT_WORKER_ABORT=elsewhere; this worker aborts");
            std::process::abort();
        }
        if abort.is_some() && !std::env::var("CONCAT_GPU").is_ok_and(|gpu| gpu == "software") {
            log::warn!("export: CONCAT_TEST_EXPORT_WORKER_ABORT is set; this worker aborts");
            eprintln!(
                "FATAL [main] crash: 0xC0000005 EXCEPTION_ACCESS_VIOLATION, reading 0x0, \
                 in nvwgf2umx.dll+0x0 (CONCAT_TEST_EXPORT_WORKER_ABORT)"
            );
            std::process::abort();
        }
        // Restore the parent's choice in this isolated worker before any
        // decoder opens. The hardware module still honours the explicit
        // software override, including the retry after a driver crash.
        let device = order.requested_decode_device().map_err(Halt::Failed)?;
        concat_media::hardware::set_hardware_device(device);
        log::info!(
            "export: worker decode preference {}",
            concat_media::hardware::hardware_device()
                .map(|device| device.label())
                .unwrap_or("software")
        );
        // For #917's test: a worker with this many lines to say before it
        // draws - more than any pipe holds - relayed into the log of a
        // process whose standard error nobody reads.
        if let Some(lines) = std::env::var("CONCAT_TEST_EXPORT_WORKER_CHATTER")
            .ok()
            .and_then(|count| count.parse::<u32>().ok())
        {
            for line in 1..=lines {
                log::info!(
                    "export: CONCAT_TEST_EXPORT_WORKER_CHATTER line {line} of {lines},                      a line long enough that a few hundred of them fill a pipe"
                );
            }
        }
        for (encoder, opened) in &order.encoders {
            concat_media::encode::assume_encoder(encoder, *opened);
        }
        install_packages(
            &concat_effects::Sources {
                own: &dirs.effects(),
                library: &crate::packs::effects(&dirs),
                carried: Some(&crate::carried::folder(&order.project_dir)),
                recalled: &crate::packs::recalled(&dirs),
            },
            &order.packages,
        );
        render(
            &order,
            &dirs,
            context.cancel_flag(),
            &mut |progress: Progress| {
                context.progress(&Step {
                    frame: progress.frame,
                    total: progress.total,
                    stage: progress.stage.to_owned(),
                });
            },
        )
    }

    /// Every frame drawn says so; the sound's mix and the mux say so only
    /// as they begin, and on a long film and a slow CPU take minutes.
    fn quiet(last: Option<&Step>) -> Duration {
        match last.map(|step| step.stage.as_str()) {
            Some("mixing audio" | "muxing") => Duration::from_secs(30 * 60),
            _ => Duration::from_secs(5 * 60),
        }
    }
}

/// The export `order` asks for, drawn in this process: its titles painted
/// at the export's frame, the edit flattened, and the render on a device
/// this process opens.
fn render(
    order: &Order,
    dirs: &crate::dirs::AppDirs,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(Progress),
) -> Result<String, Halt> {
    let spec = order.spec().map_err(Halt::Failed)?;
    let document = order.document().map_err(Halt::Failed)?;
    let titles = crate::titles::Titles::new(dirs);
    let titles = titles.clips_for_export(&document, order.width, order.height, cancel)?;
    let titles = titles.into_iter().map(|title| title.clip).collect();
    let mut request = crate::export::request_for(&document, &order.project_dir, &spec, titles);
    request.width = order.width;
    request.height = order.height;
    request.rate_num = order.rate_num;
    request.rate_den = order.rate_den;
    crate::export::run_on(&request, None, cancel, progress)
}

/// Loads the packages of `sources` - the user's, the library's, the
/// project's copies - that the window holds, `kept`, and leaves out the
/// rest: one the window refused - a shader that failed its trial there -
/// is not drawn here either. What the library has recalled is left out as
/// the window leaves it out, built-ins included, so the worker runs the
/// install whenever there is a recall, even with nothing kept.
fn install_packages(sources: &concat_effects::Sources<'_>, kept: &[String]) {
    if kept.is_empty() && sources.recalled.is_empty() {
        return;
    }
    let refused = concat_effects::Catalogue::install_with(sources, &mut |package| {
        if kept.iter().any(|id| id == package.id()) {
            Ok(())
        } else {
            Err("the window left it out".to_owned())
        }
    });
    let loaded = concat_effects::Catalogue::builtin()
        .packages()
        .filter(|package| package.folder.is_some())
        .count();
    log::info!(
        "export: {loaded} of the window's {} packages from its folders loaded",
        kept.len()
    );
    for error in refused.all() {
        log::warn!("export: a package was not loaded: {error}");
    }
}

/// The program this process runs export workers of, once its `main` has
/// said it serves them: see [`serve_from`].
static PROGRAM: OnceLock<PathBuf> = OnceLock::new();

/// Says that `program` - this process's own executable - serves [`Export`]
/// workers, so every export started here, the API's as well as the
/// window's, runs in one and a crash in it costs the export, not the
/// process: before, an API export that crashed took the CLI or the window
/// with it, and its caller heard no `export.failed`, only the process
/// gone (#762). A program that never says so - a test binary - exports in
/// its own process.
pub fn serve_from(program: PathBuf) {
    let _ = PROGRAM.set(program);
}

/// The program [`serve_from`] named, unless `CONCAT_EXPORT_IN_PROCESS` is
/// set, which keeps every export in this process for a debugger.
pub fn program() -> Option<&'static Path> {
    if std::env::var_os("CONCAT_EXPORT_IN_PROCESS").is_some() {
        return None;
    }
    PROGRAM.get().map(PathBuf::as_path)
}

/// `order` drawn in this process, on the calling thread: for where no
/// worker could be started. The process's own encoders and packages are
/// already what the order names.
pub fn run_here(
    order: &Order,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(Progress),
) -> Result<String, Halt> {
    let dirs = order.requested_dirs().map_err(Halt::Failed)?;
    render(order, &dirs, cancel, progress)
}

/// Only the retry after a graphics-driver death turns off hardware
/// decoding; the original attempt keeps the captured parent preference.
fn export_worker_policy() -> Policy {
    let mut policy = Policy::default();
    for attempt in policy.tries.iter_mut().skip(1) {
        attempt.env.push(("CONCAT_HARDWARE_DECODE", "0"));
    }
    policy
}

/// The window's side: runs `order` in a worker of `program`, then once
/// more drawing on the CPU if that worker died in the graphics driver, and
/// hands back how it went. `None` when no worker could be started at all, and the window
/// renders in its own process, as before.
pub fn run(
    program: &Path,
    order: &Order,
    cancel: &AtomicBool,
    mut progress: impl FnMut(Progress),
) -> Option<Result<String, Halt>> {
    concat_worker::run::<Export>(program, order, &export_worker_policy(), cancel, |event| {
        match event {
            Event::Progress(step) => progress(step.progress()),
            // Said as the in-process export says its own fall to the CPU.
            Event::Retrying { .. } => progress(Progress {
                frame: 0,
                total: 0,
                stage: concat_export::RENDERING_IN_SOFTWARE,
            }),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn profile_order(dirs: &crate::dirs::AppDirs) -> Order {
        let spec = ExportSpec {
            output: "out.mp4".into(),
            crf: 18,
            preset: "veryfast".into(),
            codec: VideoCodec::H264,
            ten_bit: false,
            rate_mode: RateMode::Vbr,
            bitrate_kbps: 0,
            color_range: ColorRange::Limited,
            hdr: false,
        };
        Order::new(
            &concat_doc::Document::new(),
            PathBuf::from("."),
            &spec,
            1280,
            720,
            30,
            1,
        )
        .with_dirs(dirs)
    }

    fn imported_profile(base: &crate::dirs::AppDirs, name: &str) -> crate::dirs::AppDirs {
        let root = base
            .config
            .join(crate::profile_activation::PROFILES)
            .join(name);
        std::fs::create_dir_all(root.join("config")).unwrap();
        std::fs::create_dir_all(root.join("data")).unwrap();
        std::fs::write(root.join(".bkcut-profile-v1.json"), br#"{"schema_version":1,"session_recovery_required":true,"automation_reauthorization_required":true,"project_locations_preserved":true}"#).unwrap();
        crate::profile_activation::profile_dirs(base, name).unwrap()
    }

    #[test]
    fn export_keeps_parent_directories_after_scheduling_a_new_profile() {
        let temp = tempfile::tempdir().unwrap();
        let base = crate::dirs::AppDirs::under(temp.path());
        let next = imported_profile(&base, "next");
        let parent = profile_order(&base);
        // A newly launched worker now sees a different scheduled profile.
        crate::profile_activation::activate(&base, "next").unwrap();
        assert_eq!(
            crate::profile_activation::locate(base.clone())
                .unwrap()
                .config,
            next.config
        );
        let wire = serde_json::to_vec(&parent).unwrap();
        let worker: Order = serde_json::from_slice(&wire).unwrap();
        // Worker and in-process fallback both use requested_dirs_at, not locate.
        for order in [&parent, &worker] {
            let actual = order.requested_dirs_at(&base).unwrap();
            assert_eq!(actual.config, base.config);
            assert_eq!(actual.data, base.data);
            assert_eq!(actual.effects(), base.effects());
        }
    }

    #[test]
    fn export_keeps_an_imported_profile_after_scheduling_rollback() {
        let temp = tempfile::tempdir().unwrap();
        let base = crate::dirs::AppDirs::under(temp.path());
        let imported = imported_profile(&base, "current");
        crate::profile_activation::activate(&base, "current").unwrap();
        let parent = profile_order(&imported);
        crate::profile_activation::rollback(&base).unwrap();
        assert_eq!(
            crate::profile_activation::locate(base.clone())
                .unwrap()
                .config,
            base.config
        );
        let worker: Order = serde_json::from_value(serde_json::to_value(&parent).unwrap()).unwrap();
        let actual = worker.requested_dirs_at(&base).unwrap();
        assert_eq!(actual.config, imported.config);
        assert_eq!(actual.data, imported.data);
    }

    #[test]
    fn an_order_without_captured_directories_is_refused() {
        let temp = tempfile::tempdir().unwrap();
        let base = crate::dirs::AppDirs::under(temp.path());
        let mut wire = serde_json::to_value(profile_order(&base)).unwrap();
        wire.as_object_mut().unwrap().remove("source_dirs");
        let older: Order = serde_json::from_value(wire).unwrap();
        assert!(older.requested_dirs_at(&base).is_err());
    }

    #[test]
    fn export_refuses_mixed_arbitrary_relative_and_traversing_directories() {
        let temp = tempfile::tempdir().unwrap();
        let base = crate::dirs::AppDirs::under(temp.path());
        let first = imported_profile(&base, "first");
        let second = imported_profile(&base, "second");
        let other = tempfile::tempdir().unwrap();
        let invalid = [
            SourceDirs {
                config: first.config.clone(),
                data: second.data.clone(),
            },
            SourceDirs {
                config: base.config.clone(),
                data: first.data.clone(),
            },
            SourceDirs {
                config: other.path().to_owned(),
                data: other.path().to_owned(),
            },
            SourceDirs {
                config: PathBuf::from("config"),
                data: PathBuf::from("data"),
            },
            SourceDirs {
                config: base
                    .config
                    .join(crate::profile_activation::PROFILES)
                    .join("first/../second/config"),
                data: second.data,
            },
        ];
        for dirs in invalid {
            assert!(dirs.checked(&base).is_err(), "refuse {dirs:?}");
        }
    }

    #[test]
    fn export_revalidates_the_captured_imported_profile_receipt() {
        let temp = tempfile::tempdir().unwrap();
        let base = crate::dirs::AppDirs::under(temp.path());
        let imported = imported_profile(&base, "current");
        let order = profile_order(&imported);
        std::fs::write(
            imported
                .config
                .parent()
                .unwrap()
                .join(".bkcut-profile-v1.json"),
            b"{}",
        )
        .unwrap();
        assert!(order.requested_dirs_at(&base).is_err());
    }

    /// A package folder in `dir` named `id`: the built-in Mono, renamed.
    fn imported(dir: &Path, id: &str) {
        let from =
            Path::new(env!("CARGO_MANIFEST_DIR")).join("../concat-effects/packages/concat.mono");
        let to = dir.join(id);
        std::fs::create_dir_all(&to).expect("package folder");
        for name in ["effect.toml", "effect.wgsl", "fixtures.toml"] {
            let text = std::fs::read_to_string(from.join(name)).expect("built-in Mono");
            std::fs::write(to.join(name), text.replace("concat.mono", id)).expect("written");
        }
    }

    /// The worker draws what the window holds: the imported packages it
    /// kept, beside the built-ins, and not one it left out.
    #[test]
    fn the_worker_loads_the_imported_packages_the_window_kept() {
        let dir = tempfile::tempdir().expect("temp dir");
        imported(dir.path(), "user.kept");
        imported(dir.path(), "user.refused");
        install_packages(
            &concat_effects::Sources {
                own: dir.path(),
                library: &dir.path().join("no-library"),
                carried: None,
                recalled: &[],
            },
            &["user.kept".to_owned()],
        );
        let catalogue = concat_effects::Catalogue::builtin();
        let has = |id: &str| catalogue.packages().any(|package| package.id() == id);
        assert!(has("user.kept"), "the kept package is drawn");
        assert!(!has("user.refused"), "the one the window left out is not");
        assert!(has("concat.mono"), "the built-ins stay");
    }

    /// An order carries the ids of the imported packages the window holds,
    /// and no built-in's.
    #[test]
    fn an_order_names_only_imported_packages() {
        let spec = ExportSpec {
            output: "out.mp4".into(),
            crf: 18,
            preset: "veryfast".into(),
            codec: VideoCodec::H264,
            ten_bit: false,
            rate_mode: RateMode::ALL[0],
            bitrate_kbps: 0,
            color_range: ColorRange::parse("limited").expect("a range"),
            hdr: false,
        };
        let order = Order::new(
            &concat_doc::Document::new(),
            PathBuf::from("."),
            &spec,
            1920,
            1080,
            30,
            1,
        );
        assert!(
            order.packages.iter().all(|id| !id.starts_with("concat.")),
            "built-ins are the worker's own: {:?}",
            order.packages
        );
    }

    #[test]
    fn a_step_reads_back_as_the_window_knows_it() {
        let step = Step {
            frame: 120,
            total: 900,
            stage: "mixing audio".into(),
        };
        assert_eq!(step.progress().stage, "mixing audio");
        let other = Step {
            stage: "tuning the flux".into(),
            ..step
        };
        assert_eq!(other.progress().stage, "rendering");
    }

    #[test]
    fn an_order_reads_back_as_the_spec_it_was_made_from() {
        let spec = ExportSpec {
            output: "out.mp4".into(),
            crf: 18,
            preset: "veryfast".into(),
            codec: VideoCodec::Hevc,
            ten_bit: true,
            rate_mode: RateMode::Average,
            bitrate_kbps: 12_000,
            color_range: ColorRange::Full,
            hdr: true,
        };
        let order = Order::new(
            &concat_doc::Document::new(),
            PathBuf::from("project"),
            &spec,
            1920,
            1080,
            30,
            1,
        );
        let line = serde_json::to_string(&order).expect("an order writes");
        assert!(!line.contains('\n'), "one line");
        let back: Order = serde_json::from_str(&line).expect("an order reads");
        let again = back.spec().expect("the spec reads");
        assert_eq!(again.codec, VideoCodec::Hevc);
        assert_eq!(again.rate_mode, RateMode::Average);
        assert_eq!(again.color_range, ColorRange::Full);
        assert_eq!(
            (again.crf, again.bitrate_kbps, again.hdr),
            (18, 12_000, true)
        );
        assert_eq!(
            (back.width, back.height, back.rate_num, back.rate_den),
            (1920, 1080, 30, 1)
        );
    }

    #[test]
    fn export_decode_preference_round_trips_and_missing_is_software() {
        let spec = ExportSpec {
            output: "out.mp4".into(),
            crf: 18,
            preset: "veryfast".into(),
            codec: VideoCodec::Hevc,
            ten_bit: false,
            rate_mode: RateMode::ALL[0],
            bitrate_kbps: 0,
            color_range: ColorRange::Limited,
            hdr: false,
        };
        let mut order = Order::new(
            &concat_doc::Document::new(),
            PathBuf::from("."),
            &spec,
            1280,
            720,
            60,
            1,
        );
        for device in concat_media::HwDevice::ALL {
            order.decode_device = Some(device.name().to_owned());
            let back: Order =
                serde_json::from_str(&serde_json::to_string(&order).unwrap()).unwrap();
            assert_eq!(back.requested_decode_device().unwrap(), Some(device));
        }
        order.decode_device = None;
        let mut wire = serde_json::to_value(&order).unwrap();
        assert_eq!(order.requested_decode_device().unwrap(), None);
        wire.as_object_mut().unwrap().remove("decode_device");
        let older: Order = serde_json::from_value(wire).unwrap();
        assert_eq!(older.requested_decode_device().unwrap(), None);
        order.decode_device = Some("unknown-driver".into());
        assert!(order.requested_decode_device().is_err());
    }

    #[test]
    fn export_retry_disables_hardware_decode_only_in_retry_process() {
        let policy = export_worker_policy();
        assert_eq!(policy.tries.len(), 2);
        assert!(policy.tries[0].env.is_empty());
        assert_eq!(
            policy.tries[1].env,
            vec![("CONCAT_GPU", "software"), ("CONCAT_HARDWARE_DECODE", "0")]
        );
        let base = Policy::default();
        assert_eq!(policy.stop_grace, base.stop_grace);
        assert_eq!(base.tries[1].env, vec![("CONCAT_GPU", "software")]);
    }

    #[test]
    fn mixing_and_muxing_may_be_quiet_for_longer() {
        use concat_worker::Job as _;
        let at = |stage: &str| Step {
            frame: 0,
            total: 1,
            stage: stage.into(),
        };
        assert!(Export::quiet(Some(&at("muxing"))) > Export::quiet(Some(&at("rendering"))));
        assert_eq!(Export::quiet(None), Export::quiet(Some(&at("rendering"))));
    }
    #[test]
    fn native_worker_payload_is_an_exact_immutable_snapshot() {
        let root = tempfile::tempdir().unwrap();
        let dirs = crate::dirs::AppDirs::under(root.path());
        let mut order = profile_order(&dirs);
        let doc = concat_doc::Document::<concat_doc::model::Model>::new();
        let (doc, _) =
            concat_doc::commands::made(&doc, &concat_doc::commands::Command::AddTimeline).unwrap();
        order.project = concat_doc::file::write(&doc);
        let wire = serde_json::to_value(&order).unwrap();
        let restored: Order = serde_json::from_value(wire.clone()).unwrap();
        assert!(restored.document().unwrap().same_content(&doc));
        let (edited, _) = concat_doc::commands::made(
            &doc,
            &concat_doc::commands::Command::AddTrack { bottom: false },
        )
        .unwrap();
        assert!(!restored.document().unwrap().same_content(&edited));
        let mut broken = restored.clone();
        broken.project.truncate(broken.project.len() / 2);
        assert!(broken.document().is_err());
        let mut old = wire;
        old["project"] = serde_json::json!({"timelines":[]});
        assert!(serde_json::from_value::<Order>(old).is_err());
    }
}
