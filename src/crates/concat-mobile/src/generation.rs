// SPDX-License-Identifier: AGPL-3.0-or-later
//! Only a project and a clip are accepted. Neither filesystem endpoint is caller supplied.
use super::{Api, Mutex, Value};
use concat_media::{AudioDecoder, AudioOptions, SampleFormat};
use std::io::{Seek, Write};

fn valid_id(id: &str) -> bool {
    id.len() == 36
        && id.bytes().enumerate().all(|(i, b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => b.is_ascii_hexdigit(),
        })
}

/// The input directory holds only transient, never imported WAVs. Clean it
/// before this process can start an extraction, even if no project reopens.
pub(super) fn clean_inputs(data: &std::path::Path) {
    static START: std::sync::Once = std::sync::Once::new();
    START.call_once(|| {
        let dir = data.join("generation-input");
        if dir.is_symlink() {
            return;
        }
        let Ok(entries) = std::fs::read_dir(dir) else {
            return;
        };
        for file in entries.flatten() {
            if file
                .file_name()
                .to_str()
                .and_then(|s| s.strip_suffix(".wav"))
                .is_some_and(valid_id)
                && file.file_type().is_ok_and(|t| t.is_file())
            {
                let _ = std::fs::remove_file(file.path());
            }
        }
    });
}

pub(super) fn snapshot(api: &Mutex<Api>, request: &Value) -> Result<Value, String> {
    let project = request["path"].as_str().ok_or("请先打开工程")?;
    let clip = request["clip"].as_str();
    let (mut snapshot, folder) = {
        let api = api.lock().map_err(|_| "工程不可用")?;
        let snapshot = api
            .generation_snapshot(project, clip)
            .map_err(|e| e.message)?;
        (snapshot, api.dirs().data.join("generation-input"))
    };
    let Some(id) = request["extract"].as_str() else {
        return Ok(snapshot);
    };
    if clip.is_none() || !valid_id(id) || folder.is_symlink() {
        return Err("无效音频任务".into());
    }
    std::fs::create_dir_all(&folder).map_err(|_| "无法创建暂存目录")?;
    let file = folder.join(format!("{id}.wav"));
    if request["cancel"] == true {
        let _ = std::fs::remove_file(&file);
        return Ok(Value::Null);
    }
    let mut out = std::fs::File::create_new(&file).map_err(|_| "无法暂存选段")?;
    let source = &snapshot["source"];
    let duration = source["duration"].as_f64().ok_or("无效时长")?;
    let mut write = || -> Result<(), String> {
        let path = source["path"].as_str().ok_or("缺少音频")?;
        // Playback may fall back to the first track. Never do that for an upload.
        if let Some(selected) = source["stream"].as_u64() {
            let info = concat_media::probe(path).map_err(|_| "无法读取音轨列表")?;
            if !info
                .audio_streams
                .iter()
                .any(|s| u64::from(s.index) == selected)
            {
                return Err("所选音轨已不存在，请重新选择".into());
            }
        }
        let mut decoder = AudioDecoder::open(
            path,
            &AudioOptions {
                start: source["start"].as_f64(),
                duration: Some(duration),
                rate: 16000,
                channels: 1,
                format: SampleFormat::I16,
                stream: source["stream"].as_u64().map(|s| s as usize),
                ..Default::default()
            },
        )
        .map_err(|_| "无法打开所选音轨")?;
        let mut writer = std::io::BufWriter::new(&mut out);
        let full = |_| "音频暂存失败，请检查存储空间".to_string();
        writer.write_all(&[0; 44]).map_err(full)?;
        let mut size = 0u32;
        let max = (duration * 16000.).round() as u32 * 2;
        while let Some(frame) = decoder.next_i16().map_err(|_| "音频解码失败")? {
            if !file.exists() {
                return Err("已取消".into());
            }
            for sample in frame.into_iter().take(((max - size) / 2) as usize) {
                writer.write_all(&sample.to_le_bytes()).map_err(full)?;
                size += 2;
            }
            if size == max {
                break;
            }
        }
        if size == 0 || max - size > 3200 {
            return Err("所选音轨不完整".into());
        }
        writer.rewind().map_err(full)?;
        writer
            .write_all(
                &[
                    b"RIFF".as_slice(),
                    &(36 + size).to_le_bytes(),
                    b"WAVEfmt ",
                    &16u32.to_le_bytes(),
                    &1u16.to_le_bytes(),
                    &1u16.to_le_bytes(),
                    &16000u32.to_le_bytes(),
                    &32000u32.to_le_bytes(),
                    &2u16.to_le_bytes(),
                    &16u16.to_le_bytes(),
                    b"data",
                    &size.to_le_bytes(),
                ]
                .concat(),
            )
            .map_err(full)?;
        writer.flush().map_err(full)
    };
    if let Err(e) = write() {
        let _ = std::fs::remove_file(file);
        return Err(e);
    }
    snapshot["wave"] = serde_json::json!(file);
    Ok(snapshot)
}
