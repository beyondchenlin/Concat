// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 BK CAT contributors

//! Real-file evidence for reviewed native edits. The proof binds the exact
//! normalized command and immutable document, not just a list of paths.
//! The final owner/session/revision/track-lock gate is still mandatory.

use std::collections::{BTreeMap, HashSet};
use std::fs::File;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::SystemTime;

use concat_doc::commands::{self, Command, ExactMediaKind, GuardScope};
use concat_doc::model::{Media, MediaId, Model};
use concat_doc::{Document, Origin, TICKS_PER_SECOND, Tick};

/// Native-only evidence. No default/empty constructor, serialization or clone:
/// every instance must have passed the actual reviewed command preflight.
pub struct ExactMediaChecks {
    document: Document<Model>,
    command: Command,
    files: Vec<CheckedFile>,
}

struct Request {
    media: MediaId,
    item: Arc<Media>,
    kind: ExactMediaKind,
    source_end: Tick,
}

struct CheckedFile {
    media: MediaId,
    item: Arc<Media>,
    canonical: PathBuf,
    file: File,
    stamp: Stamp,
}

#[derive(PartialEq, Eq)]
struct Stamp {
    identity: FileIdentity,
    size: u64,
    modified: SystemTime,
}

#[cfg(unix)]
type FileIdentity = (u64, u64);
#[cfg(windows)]
type FileIdentity = (u64, [u8; 16]);
#[cfg(not(any(unix, windows)))]
type FileIdentity = ();

impl ExactMediaChecks {
    /// Preflight the actual typed plan on a disposable native draft, then
    /// probe every required source outside the editor and owner gate. No
    /// live document, file metadata, import or history is modified here.
    pub fn probe(
        document: &Document<Model>,
        command: &Command,
        check_active: impl Fn() -> Result<(), String>,
    ) -> Result<Self, String> {
        check_active()?;
        let sequence = document.view.showing.ok_or("No current native timeline.")?;
        commands::run_guarded(
            document,
            command,
            &GuardScope {
                revision: document.revision(),
                sequence,
                locked_lanes: &HashSet::new(),
            },
            Origin(0),
        )
        .map_err(|error| error.to_string())?;
        let mut requests = BTreeMap::new();
        collect(document.tables(), command, &mut requests)?;
        let mut files = Vec::with_capacity(requests.len());
        for request in requests.into_values() {
            check_active()?;
            let file = CheckedFile::open(request.media, request.item)?;
            let probed = crate::media::probe(&file.item.path)
                .map_err(|_| "无法读取实际素材，精确剪辑已停止。".to_owned())?;
            check_active()?;
            file.recheck_file()?;
            use crate::media::FileKind;
            if !matches!(
                (request.kind, probed.kind),
                (ExactMediaKind::Video, FileKind::Video) | (ExactMediaKind::Audio, FileKind::Audio)
            ) || (request.kind == ExactMediaKind::Video && probed.video.is_none())
                || (request.kind == ExactMediaKind::Audio && probed.audio.is_none())
            {
                return Err("实际素材类型与剪辑计划不一致，请重新导入后生成计划。".into());
            }
            // The very same native mapper as import: do not invent duration
            // from decoder cadence or use a display-rounded rate.
            let length = probed
                .to_new_media()
                .length
                .ok_or("实际素材时长无法确认，未使用默认时长执行剪辑。")?;
            let imported = file
                .item
                .length
                .ok_or("已导入素材没有有效时长，请重新导入。")?;
            if request.source_end.get() > length.get() {
                return Err("剪辑计划的源结束时间超出实际素材时长，未修改工程。".into());
            }
            // Preserve the prior one-microsecond tolerance in the native
            // integer timebase; it does not permit a source interval overrun.
            if length.get().abs_diff(imported.get()) > (TICKS_PER_SECOND / 1_000_000) as u64 {
                return Err("素材时长已变化，请重新导入并重新生成剪辑计划。".into());
            }
            files.push(file);
        }
        check_active()?;
        Ok(Self {
            document: document.clone(),
            command: command.clone(),
            files,
        })
    }

    /// Recheck the exact native snapshot, command and real file objects.
    /// This is a metadata/identity gate only, never a second slow decode.
    /// It must run immediately before applying the same normalized command.
    pub fn recheck(&self, document: &Document<Model>, command: &Command) -> Result<(), String> {
        if self.command != *command
            || self.document.revision() != document.revision()
            || self.document.mint() != document.mint()
            || !self.document.same_content(document)
        {
            return Err("剪辑计划或工程版本已变化，请重新核验。".into());
        }
        for file in &self.files {
            if document.media.get(file.media) != Some(&file.item) {
                return Err("计划引用的素材已变更，请读取当前工程后重新生成计划。".into());
            }
            file.recheck_file()?;
        }
        Ok(())
    }
}

// The native guard above proves the operation surface and all interval
// bounds first. This exhaustive walk is only the actual source evidence
// extraction; never collect caller-supplied paths or invent a source.
fn collect(
    model: &Model,
    command: &Command,
    requests: &mut BTreeMap<MediaId, Request>,
) -> Result<(), String> {
    fn source(
        model: &Model,
        requests: &mut BTreeMap<MediaId, Request>,
        media: MediaId,
        kind: ExactMediaKind,
        source_end: Tick,
    ) -> Result<(), String> {
        let item = model
            .media
            .get(media)
            .cloned()
            .ok_or("计划引用的素材已不存在。")?;
        if let Some(previous) = requests.get_mut(&media) {
            if previous.kind != kind {
                return Err("计划引用的素材类型不一致。".into());
            }
            previous.source_end = previous.source_end.max(source_end);
        } else {
            requests.insert(
                media,
                Request {
                    media,
                    item,
                    kind,
                    source_end,
                },
            );
        }
        Ok(())
    }
    match command {
        Command::ApplySingleMainTemplate { plan } => {
            for m in &plan.videos {
                source(
                    model,
                    requests,
                    m.media,
                    ExactMediaKind::Video,
                    m.source_end,
                )?;
            }
            for m in plan.music.iter().chain(&plan.voice) {
                source(
                    model,
                    requests,
                    m.media,
                    ExactMediaKind::Audio,
                    m.source_end,
                )?;
            }
        }
        Command::Batch { commands } => {
            for command in commands {
                collect(model, command, requests)?;
            }
        }
        Command::AddMediaClipExact {
            media,
            kind,
            source_end,
            ..
        } => source(model, requests, *media, *kind, *source_end)?,
        Command::AddTextClip { .. }
        | Command::MoveClips { .. }
        | Command::UpdateClip { .. }
        | Command::RemoveClips { ripple: false, .. } => {}
        _ => return Err("未审核的剪辑操作不能读取素材。".into()),
    }
    Ok(())
}

impl CheckedFile {
    fn open(media: MediaId, item: Arc<Media>) -> Result<Self, String> {
        let path = Path::new(&item.path);
        if !path.is_absolute() {
            return Err("精确剪辑只使用已导入的本地绝对路径素材。".into());
        }
        let canonical = std::fs::canonicalize(path)
            .map_err(|_| "素材文件已缺失或不可读，请重新定位素材。".to_owned())?;
        let file =
            File::open(&canonical).map_err(|_| "素材文件不可读，精确剪辑已停止。".to_owned())?;
        let stamp = Stamp::read(&file)?;
        let checked = Self {
            media,
            item,
            canonical,
            file,
            stamp,
        };
        checked.recheck_file()?;
        Ok(checked)
    }

    fn recheck_file(&self) -> Result<(), String> {
        let changed = || "素材文件在规划或检查期间被替换或修改，未提交剪辑。".to_owned();
        let canonical = std::fs::canonicalize(&self.item.path).map_err(|_| changed())?;
        if canonical != self.canonical || Stamp::read(&self.file)? != self.stamp {
            return Err(changed());
        }
        let named = File::open(&canonical).map_err(|_| changed())?;
        if Stamp::read(&named)? != self.stamp {
            return Err(changed());
        }
        Ok(())
    }
}

impl Stamp {
    fn read(file: &File) -> Result<Self, String> {
        let metadata = file
            .metadata()
            .map_err(|_| "无法核对素材文件属性。".to_owned())?;
        if !metadata.is_file() {
            return Err("精确剪辑只接受普通素材文件。".into());
        }
        Ok(Self {
            identity: identity(file).map_err(|_| "无法核对素材文件对象。".to_owned())?,
            size: metadata.len(),
            modified: metadata
                .modified()
                .map_err(|_| "无法核对素材修改时间。".to_owned())?,
        })
    }
}

#[cfg(unix)]
fn identity(file: &File) -> std::io::Result<FileIdentity> {
    use std::os::unix::fs::MetadataExt;
    let metadata = file.metadata()?;
    Ok((metadata.dev(), metadata.ino()))
}

#[cfg(windows)]
fn identity(file: &File) -> std::io::Result<FileIdentity> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{
        FILE_ID_INFO, FileIdInfo, GetFileInformationByHandleEx,
    };
    let mut info = FILE_ID_INFO::default();
    // SAFETY: the live File owns this handle. info is aligned writable storage
    // with the exact FILE_ID_INFO size selected by FileIdInfo; no pointer escapes.
    let ok = unsafe {
        GetFileInformationByHandleEx(
            file.as_raw_handle(),
            FileIdInfo,
            (&mut info as *mut FILE_ID_INFO).cast(),
            std::mem::size_of::<FILE_ID_INFO>() as u32,
        )
    };
    if ok == 0 {
        return Err(std::io::Error::last_os_error());
    }
    Ok((info.VolumeSerialNumber, info.FileId.Identifier))
}

#[cfg(not(any(unix, windows)))]
fn identity(_file: &File) -> std::io::Result<FileIdentity> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "当前平台不能核对素材对象",
    ))
}

#[cfg(test)]
mod tests;
