// SPDX-License-Identifier: AGPL-3.0-or-later
//! TransNetV2 scores the middle 50 frames of each 100-frame RGB window.
use super::*;
use concat_media::{DecodeOptions, Decoder, FrameSource};
use ort::{session::Session, value::Tensor};
use sha2::{Digest, Sha256};
use std::{fs, io::Read, time::Duration};

const URL: &str = "https://www.modelscope.cn/xiaoxiaolyc/transnetv2-onnx/resolve/b891848a0e6d93a3c477c31963581f355e1b09f2/transnetv2.onnx";
const HASH: &str = "336870e6f49bf6aaefacbc1277dcc03ef20dda4ce6377b28df92f26d7a1645b2";
const LENGTH: usize = 31248056;
const FRAME: usize = 48 * 27 * 3;

fn valid(bytes: &[u8]) -> bool {
    bytes.len() == LENGTH && format!("{:x}", Sha256::digest(bytes)) == HASH
}

fn model(dirs: &AppDirs, job: &Job, progress: &impl Fn(f32)) -> Result<Vec<u8>, String> {
    use concat_host::net;
    let dir = dirs.data.join("material-models");
    let file = dir.join("transnetv2.onnx");
    if fs::metadata(&file).is_ok_and(|m| m.len() == LENGTH as u64)
        && let Ok(bytes) = fs::read(&file)
        && valid(&bytes)
    {
        return Ok(bytes);
    }
    fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let mut reader = net::get(
        URL,
        Duration::from_secs(18),
        Duration::from_secs(45),
        net::Trust::System,
        &|r| r,
    )
    .map_err(|e| format!("模型下载失败，{}。可重试或使用快速分镜", e.cause.describe()))?
    .into_reader();
    let mut buf = [0; 65536];
    let mut bytes = Vec::with_capacity(LENGTH);
    while bytes.len() <= LENGTH {
        job.check_cancel()?;
        let n = reader
            .read(&mut buf)
            .map_err(|e| format!("模型下载中断，{e}"))?;
        if n == 0 {
            break;
        }
        bytes.extend_from_slice(&buf[..n]);
        progress(0.2 * bytes.len() as f32 / LENGTH as f32);
    }
    if !valid(&bytes) {
        return Err("TransNetV2 模型校验失败，请重试".into());
    }
    job.check_cancel()?;
    let temp = file.with_extension(format!("{}.part", std::process::id()));
    if let Err(e) = fs::write(&temp, &bytes).and_then(|_| fs::rename(&temp, &file)) {
        let _ = fs::remove_file(temp);
        return Err(format!("无法保存模型，{e}"));
    }
    Ok(bytes)
}

#[derive(Serialize, Deserialize)]
pub(super) struct Bounds(pub Vec<i64>);
impl Fact for Bounds {
    const KIND: &'static str = "transnetv2";
    const VERSION: u32 = 2;
}

// Compare the outer frames of a model transition, including across windows.
// A foreground object can jump while most of the background stays in place.
// Use RGB here so a genuine change of colour with similar luma still counts.
fn same_background(before: &[u8], after: &[u8]) -> bool {
    let still = before
        .chunks_exact(3)
        .zip(after.chunks_exact(3))
        .filter(|(a, b)| (0..3).all(|c| a[c].abs_diff(b[c]) <= 10))
        .count();
    still * 5 >= (FRAME / 3) * 3
}

pub(super) fn find(
    job: &Job,
    dirs: &AppDirs,
    path: &Path,
    duration: i64,
    progress: &impl Fn(f32),
) -> Result<Bounds, String> {
    concat_vision::runtime::ready()?;
    let fail = |e: &dyn std::fmt::Display| format!("TransNetV2 运行失败，{e}");
    let mut session = Session::builder()
        .map_err(|e| fail(&e))?
        .with_intra_threads(3)
        .map_err(|e| fail(&e))?
        .with_inter_threads(1)
        .map_err(|e| fail(&e))?
        .commit_from_memory(&model(dirs, job, progress)?)
        .map_err(|e| fail(&e))?;
    let opts = DecodeOptions::default()
        .in_software()
        .threaded(2)
        .scaled_to(48, 27);
    let mut reader = Decoder::open(path, &opts).map_err(|e| fail(&e))?;
    let mut rgb = vec![0u8; 100 * FRAME];
    let mut stamps = [0i64; 100];
    let mut used = 25;
    let mut before = None;
    let mut cuts = vec![];
    let mut eof = false;
    loop {
        job.check_cancel()?;
        while used < 100 && !eof {
            job.check_cancel()?;
            let Some(frame) = reader.next_frame().map_err(|e| fail(&e))? else {
                eof = true;
                break;
            };
            if frame.pixels().len() != 48 * 27 * 4 {
                return Err("模型输入图像尺寸异常".into());
            }
            let time = reader.position().ok_or("无法读取画面时间戳")?.as_f64();
            stamps[used] = millis(time).max(0);
            for (out, p) in rgb[used * FRAME..(used + 1) * FRAME]
                .chunks_exact_mut(3)
                .zip(frame.pixels().chunks_exact(4))
            {
                out.copy_from_slice(&p[..3]);
            }
            if used == 25 {
                for i in 0..25 {
                    rgb.copy_within(25 * FRAME..26 * FRAME, i * FRAME);
                }
            }
            used += 1;
        }
        if used <= 25 {
            break;
        }
        for i in used..100 {
            rgb.copy_within((used - 1) * FRAME..used * FRAME, i * FRAME);
        }
        let tensor =
            Tensor::from_array(([1usize, 100, 27, 48, 3], rgb.clone())).map_err(|e| fail(&e))?;
        let output = session
            .run(ort::inputs!["input"=>tensor])
            .map_err(|e| fail(&e))?;
        let (_, logits) = output
            .get("single_frame_pred")
            .ok_or("模型输出缺失")?
            .try_extract_tensor::<f32>()
            .map_err(|e| fail(&e))?;
        if logits.len() != 100 || logits.iter().any(|x| !x.is_finite()) {
            return Err("模型返回无效边界".into());
        }
        let stop = used.min(75);
        for i in 25..stop {
            let picture = |n: usize| &rgb[n * FRAME..(n + 1) * FRAME];
            if logits[i] > 0. {
                before.get_or_insert_with(|| picture(i - 2).to_vec());
            } else if let Some(left) = before.take()
                && !same_background(&left, picture(i + 2))
            {
                cuts.push(stamps[i]);
            }
        }
        progress(0.2 + 0.8 * (stamps[stop - 1] as f32 / duration as f32).clamp(0., 1.));
        if used <= 75 {
            break;
        }
        rgb.copy_within(50 * FRAME..used * FRAME, 0);
        stamps.copy_within(50..used, 0);
        used -= 50;
    }
    if used == 25 {
        return Err("未解码到视频画面".into());
    }
    Ok(Bounds(cuts))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn foreground_motion_and_full_frame_changes() {
        let mut left = vec![150; FRAME];
        let mut right = left.clone();
        left[..FRAME / 6].fill(30);
        right[FRAME / 2..FRAME / 2 + FRAME / 6].fill(30);
        assert!(same_background(&left, &right));
        assert!(!same_background(&left, &[20; FRAME]));
        assert!(!same_background(&left, &[210, 120, 150].repeat(FRAME / 3)));
    }
}
