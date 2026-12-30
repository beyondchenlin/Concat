// SPDX-License-Identifier: AGPL-3.0-or-later
//! Prepare a real source long enough for the existing clip, off the UI thread.
//! Never inflate bin metadata or change other clips' time maps.
use crate::media;
use concat_core::time::Rational;
use concat_doc::model::{Media, MediaKind};
use concat_media::{audio, join};
use std::path::{Path, PathBuf};

/// A source ready for a replacement. Dropping an uncommitted conversion removes it.
pub struct Prepared {
    /// Original file or a verified duration-matched copy.
    pub file: Media,
    pending: Option<PathBuf>,
}

impl Prepared {
    /// The document now references this file, including across undo/redo.
    pub fn keep(&mut self) {
        self.pending = None;
    }
}

impl Drop for Prepared {
    fn drop(&mut self) {
        if let Some(path) = &self.pending {
            let _ = std::fs::remove_file(path);
        }
    }
}

/// Prepare one replacement without changing any existing source.
pub fn prepare(project: &Path, path: &str, sound: bool, span: f64) -> Result<Prepared, String> {
    let file = media::probe(path)?.to_new_media();
    if !matches!(
        (&file.kind, sound),
        (MediaKind::Audio, true) | (MediaKind::Video | MediaKind::Image, false)
    ) {
        return Err("请选择匹配的素材类型".into());
    }
    let mut result = Prepared {
        file,
        pending: None,
    };
    let Some(length) = result.file.length.map(|len| len.dur().display_seconds()) else {
        return Ok(result);
    };
    if result.file.kind == MediaKind::Image || length >= span {
        return Ok(result);
    }

    let folder = project.join("replacements");
    std::fs::create_dir_all(&folder).map_err(|e| e.to_string())?;
    let mut bytes = [0; 16];
    getrandom::fill(&mut bytes).map_err(|e| e.to_string())?;
    let key = format!("{:032x}", u128::from_le_bytes(bytes));
    let ext = if sound { "wav" } else { "mp4" };
    let target = folder.join(format!("{key}.{ext}"));
    result.pending = Some(target.clone());
    let video = folder.join(format!("{key}-picture.mp4"));
    let audio = folder.join(format!("{key}-sound.m4a"));
    let make = || -> Result<(), String> {
        if sound {
            // A short narration plays once at the intended pitch, then silence.
            return mix(path, length, 1, span, &target);
        }
        let count = (span / length).ceil() as usize;
        // join_video opens one decoder input per part. Bound open handles.
        if count > 128 {
            return Err("视频太短，请选择时长更接近原片段的视频".into());
        }
        let parts = (0..count)
            .map(|i| join::Part {
                path: path.into(),
                start: Rational::new((i as f64 * length * 1_000_000.0).round() as i64, 1_000_000),
            })
            .collect::<Vec<_>>();
        let with_audio = result.file.has_sound;
        join::join_video(&parts, if with_audio { &video } else { &target })
            .map_err(|e| e.to_string())?;
        if with_audio {
            mix(path, length, count, span, &audio)?;
            audio::mux(&video, &audio, &target).map_err(|e| e.to_string())?;
        }
        Ok(())
    };
    let made = make();
    let _ = std::fs::remove_file(video);
    let _ = std::fs::remove_file(audio);
    made.map_err(|e| format!("无法补足替换素材的时长，请换一个文件。{e}"))?;
    let mut fitted = media::probe(&target.to_string_lossy())?.to_new_media();
    if fitted.kind != result.file.kind
        || fitted
            .length
            .is_none_or(|l| l.dur().display_seconds() + 0.001 < span)
    {
        return Err("替换素材时长不足，请换一个文件".into());
    }
    fitted.name = result.file.name.clone();
    result.file = fitted;
    Ok(result)
}

fn mix(path: &str, length: f64, count: usize, span: f64, out: &Path) -> Result<(), String> {
    let clips = (0..count)
        .map(|i| audio::AudioClip {
            path: path.into(),
            stream: None,
            start: i as f64 * length,
            duration: length,
            source_start: 0.0,
            speed: 1.0,
            tempo: Vec::new(),
            preserve_pitch: true,
            volume: 1.0,
            volume_curve: Default::default(),
            fade_in: 0.0,
            fade_out: 0.0,
            filter_chain: String::new(),
        })
        .collect::<Vec<_>>();
    audio::mix_to_file(&clips, span, out).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn short_files_cover_the_cut_and_abandoned_outputs_are_discarded() {
        let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../assets/quickcut");
        let mut id = [0; 8];
        getrandom::fill(&mut id).unwrap();
        let dir = std::env::temp_dir().join(format!("replace-test-{}", u64::from_le_bytes(id)));
        for (name, sound) in [("voice.m4a", true), ("day.mp4", false)] {
            let input = assets.join(name);
            let path = input.to_str().unwrap();
            assert!(prepare(&dir, path, !sound, 10.0).is_err());
            let original = prepare(&dir, path, sound, 1.0).unwrap();
            assert!(original.pending.is_none());
            let fitted = prepare(&dir, path, sound, 10.0).unwrap();
            let output = fitted.pending.clone().unwrap();
            assert!(output.exists());
            assert_eq!(fitted.file.name, name);
            assert!(fitted.file.length.unwrap().dur().display_seconds() >= 10.0);
            drop(fitted);
            assert!(!output.exists());
            assert!(input.exists());
        }
        std::fs::remove_dir(dir.join("replacements")).unwrap();
        std::fs::remove_dir(dir).unwrap();
    }
}
