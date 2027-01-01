// SPDX-License-Identifier: AGPL-3.0-or-later
//! Local timestamped recognition for Android and Windows.
//! All model files are pinned and checked before loading; never upload audio.
use crate::caption_segmentation::{TimedUnit, restore_punctuation, segment, timed_units};
use crate::transcribe::{ModelStatus, Segment, TranscribeRequest};
use crate::{DownloadProgress, JobStage, fetch_model};
use concat_core::Halt;
use concat_host::{AppDirs, models};
use concat_media::{AudioDecoder, AudioOptions, SampleFormat};
use serde::Deserialize;
use std::path::{Path, PathBuf};
use std::sync::{
    OnceLock,
    atomic::{AtomicBool, Ordering},
};

/// Identifier of the timed Chinese Paraformer model.
pub const ID: &str = "paraformer-zh-timed-int8";
/// Identifier of the quantised SenseVoice Small model.
pub const SENSE: &str = "sensevoice-small-int8";
const RATE: usize = 16_000;
const BLOCK: usize = 24 * RATE;
struct Asset {
    name: &'static str,
    bytes: u64,
    digest: &'static str,
    url: &'static str,
}
const ASSETS: &[Asset] = &[
    Asset {
        name: "paraformer.int8.onnx",
        bytes: 243371218,
        digest: "f36a0433bcf096bd6d6f11b80a3ac8bed110bdca632fe0d731df8d1a84475945",
        url: "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14/resolve/def027084691107096b5ebba69785756d63de6c5/model.int8.onnx",
    },
    Asset {
        name: "paraformer.tokens.txt",
        bytes: 75756,
        digest: "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
        url: "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14/resolve/def027084691107096b5ebba69785756d63de6c5/tokens.txt",
    },
    Asset {
        name: "punctuation.int8.onnx",
        bytes: 75519198,
        digest: "65a3fb9f5ad7bfb96bf69e0dc4481df97f6ee60513c1d94ce981ba6effd524b1",
        url: "https://huggingface.co/lorneluo/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8/resolve/fc2be466e3c11927b306a31cdee23c9c38da44cc/model.int8.onnx",
    },
];
const SENSE_ASSETS: &[Asset] = &[
    Asset {
        name: "sensevoice.int8.onnx",
        bytes: 239233841,
        digest: "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
        url: "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/model.int8.onnx",
    },
    Asset {
        name: "sensevoice.tokens.txt",
        bytes: 315894,
        digest: "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
        url: "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/tokens.txt",
    },
];

/// Whether this module handles the specified model ID.
pub fn supports(id: &str) -> bool {
    matches!(id, ID | SENSE)
}

fn assets(id: &str) -> &'static [Asset] {
    if id == SENSE { SENSE_ASSETS } else { ASSETS }
}

/// Recognition output for one block of audio.
#[derive(Deserialize)]
pub struct Recognition {
    /// Recognised text before punctuation restoration.
    pub text: String,
    /// Tokens in recognition order.
    pub tokens: Vec<String>,
    /// Token times in seconds relative to the start of the block.
    pub timestamps: Vec<f32>,
}
/// A loaded recogniser owned by a transcription job.
pub trait Recognizer {
    /// Recognise one block of mono 16 kHz audio.
    fn recognize(&mut self, samples: &[f32]) -> Result<Recognition, String>;
}
/// Punctuation restoration for recognised text.
pub trait Punctuation {
    /// Return the text with sentence punctuation restored.
    fn restore(&mut self, text: &str) -> Result<String, String>;
}
/// Native inference provider for local speech models.
pub trait Backend: Send + Sync {
    /// Whether the native runtime can be used.
    fn available(&self) -> bool;
    /// Load a recogniser and its vocabulary with the requested thread budget.
    fn recognizer(
        &self,
        model: &Path,
        tokens: &Path,
        threads: usize,
    ) -> Result<Box<dyn Recognizer>, String>;
    /// Load the punctuation model for this job.
    fn punctuation(&self, model: &Path, threads: usize) -> Result<Box<dyn Punctuation>, String>;
}
static BACKEND: OnceLock<Box<dyn Backend>> = OnceLock::new();
/// Register a backend once and report whether this call installed it.
pub fn install(backend: Box<dyn Backend>) -> bool {
    BACKEND.set(backend).is_ok()
}
/// Check runtime availability after backend registration.
pub fn available() -> bool {
    // An early query before registration must not cache a permanent failure.
    static READY: OnceLock<bool> = OnceLock::new();
    BACKEND
        .get()
        .is_some_and(|backend| *READY.get_or_init(|| backend.available()))
}
fn root(whisper_dir: &Path, id: &str) -> PathBuf {
    whisper_dir.join(if id == SENSE { SENSE } else { ID })
}
fn correct_size(p: &Path, a: &Asset) -> bool {
    std::fs::metadata(p).is_ok_and(|m| m.is_file() && m.len() == a.bytes)
}
fn valid(p: &Path, a: &Asset) -> bool {
    correct_size(p, a) && models::verify(p, a.digest).is_ok()
}
fn total(id: &str) -> u64 {
    assets(id).iter().map(|a| a.bytes).sum()
}
/// Describe the local installation of a supported speech model.
pub fn status(dir: &Path, id: &str) -> ModelStatus {
    let root = root(dir, id);
    ModelStatus {
        id: id.into(),
        label: if id == SENSE {
            "SenseVoice Small"
        } else {
            "Paraformer + CT-Transformer"
        }
        .into(),
        blurb: if id == SENSE {
            "Offline multilingual recognition (experimental)"
        } else {
            "Chinese/English, offline, timed words and semantic punctuation."
        }
        .into(),
        english_only: false,
        size_bytes: total(id),
        downloaded: root.join("verified-v1").is_file()
            && assets(id)
                .iter()
                .all(|a| correct_size(&root.join(a.name), a)),
    }
}
fn check_cancel(cancel: &AtomicBool) -> Result<(), Halt> {
    if cancel.load(Ordering::Relaxed) {
        Err(Halt::Cancelled)
    } else {
        Ok(())
    }
}
/// Download and verify the model assets, reporting progress to the caller.
pub fn download(
    id: &str,
    dir: &Path,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(DownloadProgress),
) -> Result<(), Halt> {
    if !available() {
        return Err("local Chinese speech runtime unavailable".into());
    }
    let root = root(dir, id);
    std::fs::create_dir_all(&root).map_err(|e| e.to_string())?;
    let receipt = root.join("verified-v1");
    if receipt.exists() {
        std::fs::remove_file(&receipt).map_err(|e| e.to_string())?;
    }
    let mut completed = 0;
    for a in assets(id) {
        check_cancel(cancel)?;
        let destination = root.join(a.name);
        if !valid(&destination, a) {
            if destination.exists() {
                std::fs::remove_file(&destination).map_err(|e| e.to_string())?;
            }
            let partial = root.join(format!("{}.part", a.name));
            let mut report = |p: DownloadProgress| {
                progress(DownloadProgress {
                    id: id.into(),
                    received: completed + p.received.min(a.bytes),
                    total: total(id),
                    unpacking: p.unpacking,
                    done: false,
                })
            };
            fetch_model(
                a.name,
                a.url,
                &partial,
                id,
                a.bytes,
                a.digest,
                cancel,
                &mut report,
            )?;
            check_cancel(cancel)?;
            if !valid(&partial, a) {
                return Err(format!("invalid downloaded model {}", a.name).into());
            }
            std::fs::rename(&partial, &destination).map_err(|e| e.to_string())?;
        }
        completed += a.bytes;
        progress(DownloadProgress {
            id: id.into(),
            received: completed,
            total: total(id),
            unpacking: false,
            done: false,
        });
    }
    check_cancel(cancel)?;
    let part = root.join("verified-v1.part");
    std::fs::write(&part, id).map_err(|e| e.to_string())?;
    std::fs::rename(&part, &receipt).map_err(|e| e.to_string())?;
    progress(DownloadProgress {
        id: id.into(),
        received: total(id),
        total: total(id),
        unpacking: false,
        done: true,
    });
    Ok(())
}
/// Remove only the selected model's known files and verification receipt.
pub fn delete(dir: &Path, id: &str) -> Result<(), String> {
    let root = root(dir, id);
    // Remove only this model's known files; leave any unrelated user data.
    let paths = std::iter::once("verified-v1".to_owned())
        .chain(std::iter::once("verified-v1.part".to_owned()))
        .chain(
            assets(id)
                .iter()
                .flat_map(|a| [a.name.to_owned(), format!("{}.part", a.name)]),
        );
    for name in paths {
        match std::fs::remove_file(root.join(name)) {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.to_string()),
        }
    }
    Ok(())
}
/// Pad detected speech without ever duplicating or concatenating audio spans.
fn windows(len: usize, spans: Option<Vec<(f64, f64)>>) -> Vec<(usize, usize)> {
    let Some(spans) = spans else {
        return vec![(0, len)];
    };
    let mut out: Vec<(usize, usize)> = Vec::new();
    for (a, b) in spans {
        if !a.is_finite() || !b.is_finite() || b <= a {
            continue;
        }
        let start = (((a - 0.20).max(0.0) * RATE as f64).floor() as usize).min(len);
        let end = (((b + 0.30) * RATE as f64).ceil() as usize).min(len);
        if start >= end {
            continue;
        }
        if let Some(last) = out.last_mut()
            && start <= last.1
        {
            last.1 = last.1.max(end);
            continue;
        }
        out.push((start, end));
    }
    out
}
/// Transcribe a source into timed segments using the registered backend.
pub fn run(
    dirs: &AppDirs,
    model_dir: &Path,
    request: &TranscribeRequest,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(JobStage),
) -> Result<Vec<Segment>, Halt> {
    let backend = BACKEND
        .get()
        .filter(|_| available())
        .ok_or("local Chinese speech runtime unavailable".to_owned())?;
    if !request.window.is_finite()
        || request.window <= 0.0
        || !request.source_start.is_finite()
        || request.source_start < 0.0
    {
        return Err("invalid audio window".into());
    }
    if !matches!(
        request.language.as_deref(),
        None | Some("") | Some("auto") | Some("zh") | Some("en")
    ) {
        return Err("this model supports Chinese and English; select a multilingual Whisper model for other languages".into());
    }
    let id = request.model_id.as_str();
    let root = root(model_dir, id);
    progress(JobStage::Loading);
    for a in assets(id) {
        check_cancel(cancel)?;
        if !valid(&root.join(a.name), a) {
            let _ = std::fs::remove_file(root.join("verified-v1"));
            return Err(format!(
                "missing or damaged Chinese caption model: {}; download again",
                a.name
            )
            .into());
        }
    }
    crate::transcribe::cpu_backend()?;
    let threads = std::thread::available_parallelism()
        .map(|n| n.get().saturating_sub(2).clamp(1, 4))
        .unwrap_or(2);
    check_cancel(cancel)?;
    let mut recognizer = backend.recognizer(
        &root.join(assets(id)[0].name),
        &root.join(assets(id)[1].name),
        threads,
    )?;
    progress(JobStage::Reading);
    let mut decoder = AudioDecoder::open(
        &request.path,
        &AudioOptions {
            start: Some(request.source_start),
            duration: Some(request.window),
            filters: Vec::new(),
            rate: RATE as u32,
            channels: 1,
            format: SampleFormat::F32,
            stream: request.audio_stream.map(|n| n as usize),
            stretch: None,
        },
    )
    .map_err(|e| e.to_string())?;
    let limit = (request.window * RATE as f64).ceil() as usize;
    let mut buffer = Vec::<f32>::with_capacity(BLOCK);
    let mut consumed = 0usize;
    let mut phrases: Vec<Vec<TimedUnit>> = Vec::new();
    let mut count = 0usize;
    let mut eof = false;
    while consumed < limit {
        check_cancel(cancel)?;
        while buffer.len() < BLOCK && !eof {
            check_cancel(cancel)?;
            match decoder.next_f32().map_err(|e| e.to_string())? {
                Some(frame) => buffer.extend(frame),
                None => eof = true,
            }
        }
        let n = buffer.len().min(BLOCK).min(limit - consumed);
        if n == 0 {
            break;
        }
        // For a full block prefer a quiet boundary in its last four seconds.
        // No samples are discarded or overlapped.
        let spans = crate::transcribe::speech_spans(dirs, &buffer[..n], threads);
        let cut = if n == BLOCK && consumed + n < limit {
            spans
                .as_ref()
                .and_then(|s| {
                    s.iter()
                        .map(|&(_, e)| e)
                        .rfind(|e| e.is_finite() && *e >= 20.0 && *e <= 23.4)
                })
                .map(|e| ((e + 0.25) * RATE as f64) as usize)
                .unwrap_or(n)
                .min(n)
        } else {
            n
        };
        for (a, b) in windows(cut, spans) {
            check_cancel(cancel)?;
            let speech = recognizer.recognize(&buffer[a..b])?;
            check_cancel(cancel)?;
            let units = timed_units(
                &speech.text,
                &speech.tokens,
                &speech.timestamps,
                &[],
                (consumed + a) as f64 / RATE as f64,
                (consumed + b) as f64 / RATE as f64,
            )?;
            count = count.saturating_add(units.len());
            if count > 400_000 {
                return Err("caption job is too long; transcribe shorter clips".into());
            }
            if !units.is_empty() {
                phrases.push(units);
            }
        }
        buffer.drain(..cut);
        consumed += cut;
        let done = (consumed as f64 / limit as f64 * 0.90).min(0.90) as f32;
        progress(JobStage::Working {
            done,
            next: (done + 0.90 * BLOCK as f32 / limit as f32).min(0.90),
        });
    }
    drop(recognizer);
    if consumed == 0 {
        return Err("nothing to transcribe: the clip has no audio".into());
    }
    if phrases.is_empty() {
        return Ok(Vec::new());
    }
    check_cancel(cancel)?;
    let mut punc = assets(id)
        .get(2)
        .map(|a| backend.punctuation(&root.join(a.name), threads))
        .transpose()?;
    let mut results = Vec::new();
    let length = phrases.len();
    for (i, units) in phrases.into_iter().enumerate() {
        check_cancel(cancel)?;
        let text: String = units.iter().map(|u| u.text.as_str()).collect();
        let units = if let Some(punc) = &mut punc {
            let restored = punc.restore(&text)?;
            check_cancel(cancel)?;
            restore_punctuation(&units, &restored)?
        } else {
            units
        };
        for cue in segment(&units)? {
            results.push(cue_segment(cue));
        }
        let done = 0.90 + 0.10 * (i + 1) as f32 / length as f32;
        progress(JobStage::Working {
            done,
            next: (done + 0.10 / length as f32).min(1.0),
        });
    }
    Ok(results)
}

/// Convert the already timed Chinese cue without inventing confidence.
fn cue_segment(cue: crate::caption_segmentation::Cue) -> Segment {
    let words = cue
        .units
        .into_iter()
        .map(|unit| crate::words::Word {
            start: unit.start,
            end: unit.end,
            text: unit.text,
            confidence: 0.0,
            keyword: false,
        })
        .collect();
    Segment {
        text: cue.text,
        start: cue.start,
        end: cue.end,
        words,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn timed_units_survive_the_new_segment_wire_format() {
        let tokens = ["你".to_owned(), "好".to_owned()];
        let units = timed_units("你好", &tokens, &[0.2, 0.6], &[], 2.0, 3.0).unwrap();
        let punct = restore_punctuation(&units, "你好。").unwrap();
        let cues = segment(&punct).unwrap();
        let output: Vec<_> = cues.into_iter().map(cue_segment).collect();
        assert_eq!(output.len(), 1);
        assert_eq!(output[0].text, "你好。");
        assert_eq!(output[0].words.len(), 2);
        assert_eq!(output[0].words[0].start, units[0].start);
        assert_eq!(output[0].words[1].end, units[1].end);
        let json = serde_json::to_string(&output).unwrap();
        let decoded: Vec<Segment> = serde_json::from_str(&json).unwrap();
        assert_eq!(decoded[0].words, output[0].words);
    }

    #[test]
    fn spans_do_not_overlap_or_cross_cut() {
        assert_eq!(
            windows(16000, Some(vec![(0.1, 0.4), (0.5, 0.95), (1.2, 1.4)])),
            vec![(0, 16000)]
        );
        assert!(windows(16000, Some(vec![])).is_empty());
        assert_eq!(windows(16000, None), vec![(0, 16000)]);
    }
    #[test]
    fn assets_are_complete() {
        assert_eq!(total(ID), 318966172);
        assert_eq!(total(SENSE), 239549735);
        assert!(
            ASSETS
                .iter()
                .all(|a| a.digest.len() == 64 && a.url.starts_with("https://"))
        );
    }
}
