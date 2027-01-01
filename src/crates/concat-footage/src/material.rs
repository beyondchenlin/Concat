// SPDX-License-Identifier: AGPL-3.0-or-later
//! Project-independent material analysis shared by the native library views.
mod transnet;
use crate::{
    shots::Shots,
    store::{Fact, Key, Store},
};
use concat_host::AppDirs;
use concat_speech::transcribe::{Segment, TranscribeRequest, Transcriber};
use serde::{Deserialize, Serialize};
use std::{
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
};

#[derive(Serialize, Deserialize, Default)]
struct Heard {
    lines: Vec<Segment>,
}
impl Fact for Heard {
    const KIND: &'static str = "material-speech";
    const VERSION: u32 = 1;
}
#[derive(Serialize, Deserialize, Default)]
struct Changes {
    replacements: std::collections::BTreeMap<usize, String>,
}
impl Fact for Changes {
    const KIND: &'static str = "material-edits";
    const VERSION: u32 = 1;
}
/// Half-open interval in source milliseconds.
#[derive(Clone, Serialize, Deserialize, Debug, PartialEq)]
pub struct Span {
    /// Inclusive start in the original file.
    pub start: i64,
    /// Exclusive end.
    pub end: i64,
    /// Corrected line or overlapping dialogue.
    pub text: String,
}
/// A snapshot bound to a particular source and recognizer.
#[derive(Clone, Serialize, Default)]
pub struct Study {
    /// Content key. A replacement invalidates pending edits.
    pub stamp: String,
    /// Selected recognizer identifier.
    pub model: String,
    /// Models already present in the application's model directory.
    pub models: Vec<String>,
    /// True for a cached result, including silence.
    pub heard: bool,
    /// Source-relative caption segments.
    pub lines: Vec<Span>,
    /// Source-relative cuts in chronological order.
    pub shots: Vec<Span>,
    /// Original video width.
    pub width: u32,
    /// Original video height.
    pub height: u32,
}
/// Request from one of the two native library views.
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Request {
    /// read, speech, shots, or fix.
    pub action: String,
    /// Use the separately cached model-based shot boundaries.
    pub advanced: bool,
    /// User-selected local file.
    pub path: String,
    /// Previously observed content key.
    pub stamp: String,
    /// Work ID for private corrections.
    pub work: String,
    /// Model, empty for the preferred installed model.
    pub model: String,
    /// Caption index for fix.
    pub index: usize,
    /// Replacement for fix.
    pub text: String,
}
/// A single cancellable analysis. Never shared with editor caption jobs.
#[derive(Default)]
pub struct Job {
    stop: AtomicBool,
    speech: Transcriber,
}
fn millis(t: f64) -> i64 {
    (t * 1000.).round() as i64
}
fn intervals(cuts: &[i64], duration: i64, lines: &[Span]) -> Vec<Span> {
    let mut start = 0;
    let mut out = Vec::new();
    let mut cursor = 0;
    for end in cuts
        .iter()
        .copied()
        .filter(|t| *t >= 17 && *t <= duration - 17)
        .chain([duration])
    {
        if end - start < 17 {
            continue;
        }
        while cursor < lines.len() && lines[cursor].end <= start {
            cursor += 1;
        }
        let text = lines[cursor..]
            .iter()
            .take_while(|s| s.start < end)
            .filter(|s| s.end > start)
            .map(|s| s.text.as_str())
            .collect::<Vec<_>>()
            .join(" ");
        out.push(Span { start, end, text });
        start = end;
    }
    out
}
fn failed(err: concat_core::Halt) -> String {
    err.failure().unwrap_or("已取消分析").to_owned()
}
impl Job {
    /// Stop this job without altering existing results.
    pub fn cancel(&self) {
        self.stop.store(true, Ordering::Release);
        self.speech.cancel();
    }
    fn check(&self, path: &Path, key: &Key) -> Result<(), String> {
        if self.stop.load(Ordering::Acquire) {
            return Err("已取消分析".into());
        }
        if &Key::of(path)? != key {
            return Err("原片已变化，请重新分析".into());
        }
        Ok(())
    }
    /// Execute off the UI thread. Existing analysis never requires a network request.
    pub fn run(
        &self,
        dirs: &AppDirs,
        req: &Request,
        progress: impl Fn(f32) + Send + Sync + 'static,
    ) -> Result<Study, String> {
        let path = Path::new(&req.path);
        if !path.is_absolute() || !path.is_file() {
            return Err("请先下载或导入原片".into());
        }
        let key = Key::of(path)?;
        if (!req.stamp.is_empty() && req.stamp != key.fingerprint())
            || (req.action == "fix" && req.stamp.is_empty())
        {
            return Err("原片已变化，请重新打开".into());
        }
        let info = concat_media::probe(path).map_err(|_| "无法读取原片")?;
        let seconds = info
            .duration
            .map(|d| d.as_f64())
            .filter(|d| d.is_finite() && *d > 0.)
            .ok_or("无法读取原片时长")?;
        // Exact media edits reject even a sub-millisecond overrun at EOF.
        let duration = (seconds * 1000.).floor() as i64;
        let store = Store::open(dirs);
        let mut models: Vec<_> = Transcriber::status(dirs)
            .map(|s| {
                s.models
                    .into_iter()
                    .filter(|m| m.downloaded)
                    .map(|m| m.id)
                    .collect()
            })
            .unwrap_or_default();
        models.sort_by_key(|m| match m.as_str() {
            "paraformer-zh-timed-int8" => 0,
            "small" => 1,
            "base" => 2,
            "tiny" => 3,
            _ => 4,
        });
        let model = if req.model.is_empty() {
            models.first().cloned().unwrap_or_default()
        } else {
            req.model.clone()
        };
        if model.len() > 80
            || !model
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
        {
            return Err("模型名无效".into());
        }
        let mut heard = store.get::<Heard>(&key, &model);
        let fast_cuts = |shots: Shots| {
            shots
                .shots
                .iter()
                .skip(1)
                .map(|s| millis(s.from))
                .collect::<Vec<_>>()
        };
        let mut shots = if req.advanced {
            store.get::<transnet::Bounds>(&key, "model").map(|v| v.0)
        } else {
            store.get::<Shots>(&key, "0").map(fast_cuts)
        };
        let scope = format!("{}-{:x}", model, stable_id(&req.work));
        let mut edits = store.get::<Changes>(&key, &scope).unwrap_or_default();
        self.check(path, &key)?;
        match req.action.as_str() {
            "speech" if heard.is_none() => {
                if info.audio.is_none() {
                    return Err("原片没有音轨".into());
                }
                if !models.contains(&model) {
                    return Err("请先在设置中下载字幕识别模型".into());
                }
                let request = TranscribeRequest {
                    path: req.path.clone(),
                    audio_stream: None,
                    source_start: 0.,
                    window: seconds,
                    model_id: model.clone(),
                    language: if model == "paraformer-zh-timed-int8" {
                        Some("zh".into())
                    } else {
                        None
                    },
                    speech: None,
                };
                let lines = self
                    .speech
                    .transcribe(dirs, &request, move |s| {
                        if let concat_speech::JobStage::Working { done, .. } = s {
                            progress(done)
                        }
                    })
                    .map_err(failed)?;
                self.check(path, &key)?;
                let result = Heard { lines };
                store.save(&key, &model, &result)?;
                let mut catalog = store.get::<Catalog>(&key, "all").unwrap_or_default();
                if !catalog.0.contains(&model) {
                    catalog.0.push(model.clone());
                    store.put(&key, "all", &catalog);
                }
                heard = Some(result);
            }
            "shots" if shots.is_none() => {
                if info.video.is_none() {
                    return Err("镜头分割需要视频原片".into());
                }
                if req.advanced {
                    let bounds = transnet::find(self, dirs, path, duration, &progress)?;
                    self.check(path, &key)?;
                    store.save(&key, "model", &bounds)?;
                    shots = Some(bounds.0);
                } else {
                    let found =
                        Shots::find(path, 2, &self.stop, &mut |v| progress(v)).map_err(failed)?;
                    self.check(path, &key)?;
                    if found.shots.is_empty() {
                        return Err("未解码到画面".into());
                    }
                    if duration < 17 {
                        return Err("视频短于可剪辑的最小长度".into());
                    }
                    store.save(&key, "0", &found)?;
                    shots = Some(fast_cuts(found));
                }
            }
            "fix" => {
                if req.text.trim().is_empty()
                    || req.text.len() > 8192
                    || heard
                        .as_ref()
                        .and_then(|h| h.lines.get(req.index))
                        .is_none()
                {
                    return Err("当前段落无效或为空".into());
                }
                edits
                    .replacements
                    .insert(req.index, req.text.trim().to_string());
                store.save(&key, &scope, &edits)?;
            }
            "read" | "speech" | "shots" => {}
            _ => return Err("未知素材操作".into()),
        }
        self.check(path, &key)?;
        let mut lines = Vec::new();
        if let Some(h) = &heard {
            for (i, s) in h.lines.iter().enumerate() {
                let start = millis(s.start).max(0);
                let end = millis(s.end).min(duration);
                if start >= end {
                    return Err("口播时间超出原片范围".into());
                }
                lines.push(Span {
                    start,
                    end,
                    text: edits.replacements.get(&i).unwrap_or(&s.text).clone(),
                });
            }
        }
        let spans = shots
            .map(|s| intervals(&s, duration, &lines))
            .unwrap_or_default();
        let (width, height) = info.video.map(|v| (v.width, v.height)).unwrap_or_default();
        Ok(Study {
            stamp: key.fingerprint().into(),
            model,
            models,
            heard: heard.is_some(),
            lines,
            shots: spans,
            width,
            height,
        })
    }
}
fn stable_id(work: &str) -> u64 {
    work.bytes().fold(14695981039346656037u64, |n, c| {
        (n ^ u64::from(c)).wrapping_mul(1099511628211)
    })
}

/// Catalog entry from the local material store. Only its active records are searched.
#[derive(Deserialize, Clone)]
pub struct Source {
    /// Stable work key.
    pub key: String,
    /// Original path.
    pub path: String,
    /// Name shown by the library.
    pub title: String,
}
/// A corrected, source-relative search match.
#[derive(Serialize, Clone)]
pub struct Hit {
    /// Stable work key.
    pub key: String,
    /// Display title.
    pub title: String,
    /// Recognition model whose saved transcript matched.
    pub model: String,
    /// Matching segment.
    pub line: Span,
}

#[derive(Default, Serialize, Deserialize)]
struct Catalog(Vec<String>);
impl Fact for Catalog {
    const KIND: &'static str = "material-models";
    const VERSION: u32 = 1;
}

/// Matches saved lines including corrections, never requesting recognition.
pub fn search(dirs: &AppDirs, sources: &[Source], query: &str) -> Vec<Hit> {
    let needle = query.trim().to_lowercase();
    if needle.is_empty() {
        return Vec::new();
    }
    let store = Store::open(dirs);
    let mut result = Vec::new();
    let installed = Transcriber::status(dirs)
        .map(|s| s.models.into_iter().map(|m| m.id).collect::<Vec<_>>())
        .unwrap_or_default();
    for source in sources {
        let Ok(key) = Key::of(Path::new(&source.path)) else {
            continue;
        };
        let mut models = store.get::<Catalog>(&key, "all").unwrap_or_default().0;
        models.extend(installed.iter().cloned());
        models.sort();
        models.dedup();
        for model in models {
            let Some(h) = store.get::<Heard>(&key, &model) else {
                continue;
            };
            let edits = corrections(&store, &key, &model, &source.key);
            for (i, line) in h.lines.into_iter().enumerate() {
                let text = edits.replacements.get(&i).cloned().unwrap_or(line.text);
                if text.to_lowercase().contains(&needle) {
                    result.push(Hit {
                        key: source.key.clone(),
                        title: source.title.clone(),
                        model: model.clone(),
                        line: Span {
                            start: millis(line.start),
                            end: millis(line.end),
                            text,
                        },
                    });
                }
            }
        }
    }
    result
}

fn corrections(store: &Store, key: &Key, model: &str, work: &str) -> Changes {
    store
        .get::<Changes>(key, &format!("{}-{:x}", model, stable_id(work)))
        .unwrap_or_default()
}

#[derive(Serialize, Deserialize)]
struct Binding {
    work: String,
}
impl Fact for Binding {
    const KIND: &'static str = "material-project";
    const VERSION: u32 = 1;
}

/// Bind corrections to a project, without changing another work's captions.
pub fn bind(dirs: &AppDirs, path: &Path, work: &str, project: &str) -> Result<(), String> {
    Store::open(dirs).save(
        &Key::of(path)?,
        &stable_id(project).to_string(),
        &Binding {
            work: work.to_owned(),
        },
    )
}

/// The editor may reuse a complete transcript only for an equivalent request.
/// Keep the source-relative timing in the cache. The editor expects clip-local times.
pub fn cached_window(
    dirs: &AppDirs,
    req: &TranscribeRequest,
    project: &str,
) -> Option<Vec<Segment>> {
    let model = &req.model_id;
    let lang = req.language.as_deref().unwrap_or_default();
    let compatible = matches!(lang, "" | "auto")
        || (lang == "zh" && model == "paraformer-zh-timed-int8")
        || (lang == "en" && concat_speech::transcribe::english_only(model));
    if !compatible {
        return None;
    }
    let path = Path::new(&req.path);
    let key = Key::of(path).ok()?;
    let store = Store::open(dirs);
    let h = store.get::<Heard>(&key, model)?;
    if let Some(index) = req.audio_stream
        && concat_media::probe(path).ok()?.audio?.index != index
    {
        return None;
    }
    let edits = store
        .get::<Binding>(&key, &stable_id(project).to_string())
        .map(|b| corrections(&store, &key, model, &b.work))
        .unwrap_or_default();
    let from = req.source_start;
    let to = from + req.window;
    let mut out = Vec::new();
    for (i, mut line) in h.lines.into_iter().enumerate() {
        if line.start >= to || line.end <= from {
            continue;
        }
        let clipped = line.start < from || line.end > to;
        line.start = (line.start - from).max(0.);
        line.end = (line.end - from).min(req.window);
        if let Some(text) = edits.replacements.get(&i) {
            line.text = text.clone();
            // Replacement text has no trustworthy per-word alignment.
            line.words.clear();
        } else {
            let timed = !line.words.is_empty();
            line.words.retain_mut(|w| {
                if w.end <= from || w.start >= to {
                    return false;
                }
                w.start = (w.start - from).max(0.);
                w.end = (w.end - from).min(req.window);
                w.end > w.start
            });
            if clipped && timed {
                if line.words.is_empty() {
                    continue;
                }
                let sep = if line.text.contains(' ') { " " } else { "" };
                line.text = line
                    .words
                    .iter()
                    .map(|w| w.text.trim())
                    .collect::<Vec<_>>()
                    .join(sep);
            }
        }
        out.push(line);
    }
    Some(out)
}

impl Job {
    fn check_cancel(&self) -> Result<(), String> {
        if self.stop.load(Ordering::Acquire) {
            return Err("已取消分析".into());
        }
        Ok(())
    }

    /// Write one validated H.264 video. Publish only after the muxer has finished.
    pub fn export_clip(
        &self,
        req: &Request,
        study: &Study,
        index: usize,
        folder: &Path,
        order: usize,
        progress: impl Fn(f32),
    ) -> Result<String, String> {
        use concat_export::{ClipKind, ExportClip, ExportRequest, Reporter};
        use std::fs;
        let source = Path::new(&req.path);
        let key = Key::of(source)?;
        self.check_cancel()?;
        if key.fingerprint() != study.stamp {
            return Err("原片已变化，请重新分析".into());
        }
        let span = study.shots.get(index).ok_or("镜头不存在")?;
        let info = concat_media::probe(source).map_err(|_| "无法读取原片")?;
        let v = info.video.ok_or("需要视频文件")?;
        let fps = v.frame_rate.fps();
        let duration = (span.end - span.start) as f64 / 1000.;
        let mut clip = ExportClip::blank(ClipKind::Video, 0., duration, 0);
        clip.path = req.path.clone();
        clip.source_start = span.start as f64 / 1000.;
        clip.has_audio = Some(info.audio.is_some());
        clip.media_width = Some(v.width);
        clip.media_height = Some(v.height);
        fs::create_dir_all(folder).map_err(|e| e.to_string())?;
        let label = format!("{order:04}-shot-{:04}-{}", index + 1, span.start);
        let final_path = folder.join(format!("{label}.mp4"));
        let scratch = folder.join(format!(".{label}-{}.partial.mp4", std::process::id()));
        if final_path.exists() || scratch.exists() {
            return Err("同名文件已存在，请更换输出目录".into());
        }
        let mut render:ExportRequest=serde_json::from_value(serde_json::json!({
            "output":scratch, "width":v.width.next_multiple_of(2),"height":v.height.next_multiple_of(2),
            "rateNum":fps.numerator(),"rateDen":fps.denominator(),"crf":19,"preset":"veryfast","clips":[]
        })).map_err(|e|e.to_string())?;
        render.clips.push(clip);
        let run = (|| {
            concat_export::render(
                &render,
                Reporter {
                    cancel: &self.stop,
                    progress: &mut |n, total, _| {
                        if total > 0 {
                            progress(n as f32 / total as f32);
                        }
                    },
                },
            )
            .map_err(failed)?;
            self.check(source, &key)?;
            let check = concat_media::probe(&scratch).map_err(|_| "无法校验导出文件")?;
            if check.video.is_none()
                || (info.audio.is_some() && check.audio.is_none())
                || check
                    .duration
                    .is_none_or(|d| (d.as_f64() - duration).abs() > (2. / fps.as_f64()).max(0.15))
            {
                return Err("导出文件音画或时长不符".to_owned());
            }
            fs::rename(&scratch, &final_path).map_err(|e| e.to_string())?;
            Ok(final_path.to_string_lossy().into_owned())
        })();
        if run.is_err() {
            let _ = fs::remove_file(scratch);
        }
        run
    }
}

/// Inspect the workbench's project directory, recents and pinned quick projects.
/// Keep a file if a saved document or a recovery copy still names it.
pub fn references(root: &Path, known: &[String], files: &[String]) -> Result<Vec<String>, String> {
    use std::{collections::BTreeSet, fs, path::PathBuf};
    if files.is_empty() {
        return Ok(Vec::new());
    }
    let normal = |p: &Path| {
        let p = fs::canonicalize(p).unwrap_or_else(|_| p.to_path_buf());
        if cfg!(windows) {
            p.to_string_lossy().to_lowercase()
        } else {
            p.to_string_lossy().into_owned()
        }
    };
    let wanted: BTreeSet<_> = files.iter().map(|p| normal(Path::new(p))).collect();
    let mut folders: BTreeSet<PathBuf> = known.iter().map(PathBuf::from).collect();
    if root.is_dir() {
        for entry in fs::read_dir(root).map_err(|_| "无法检查工程目录")? {
            let entry = entry.map_err(|_| "无法检查工程目录")?;
            if entry.file_type().map_err(|_| "无法读取工程信息")?.is_dir() {
                folders.insert(entry.path());
            }
        }
    }
    let mut found = Vec::new();
    for folder in folders {
        let name = folder.file_name().unwrap_or_default().to_string_lossy();
        for filename in [
            "project.concat",
            "project.opened.concat",
            "project.concat.prev",
        ] {
            let file = folder.join(filename);
            let bytes = match fs::read(file) {
                Ok(b) => b,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                _ => return Err(format!("无法检查工程 {name}，已保留素材")),
            };
            let doc: serde_json::Value = serde_json::from_slice(&bytes)
                .map_err(|_| format!("无法读取工程 {name}，已保留素材"))?;
            if doc["media"].as_object().is_some_and(|media| {
                media
                    .values()
                    .filter_map(|m| m["path"].as_str())
                    .any(|p| wanted.contains(&normal(&folder.join(p))))
            }) {
                found.push(name.into_owned());
                break;
            }
        }
    }
    Ok(found)
}
