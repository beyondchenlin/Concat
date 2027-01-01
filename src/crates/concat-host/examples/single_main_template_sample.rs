// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 BK CAT contributors

//! Retained, generated-media fixture for the native exact-edit core.
//!
//! Run only from a reviewed, fetched fixed commit:
//! `cargo run --locked -p concat-host --example single_main_template_sample -- NEW_DIRECTORY`.
//! The directory must not exist. Partial artifacts remain on failure.
//! This exercises no paid model, window task/selected-script authorization,
//! device installation. It exercises native five-role template track creation.

use std::collections::HashSet;
use std::error::Error;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;

use concat_core::frame::Frame;
use concat_core::time::FrameRate;
use concat_doc::commands::{Command, SingleMainPlan};
use concat_doc::model::MediaKind;
use concat_host::agent_media::ExactMediaChecks;
use concat_host::dirs::AppDirs;
use concat_host::export::{self, ExportSpec};
use concat_host::titles::Titles;
use concat_host::{Session, media, projects};
use concat_media::{
    AudioDecoder, AudioOptions, DecodeOptions, Decoder, EncodeOptions, Encoder, FrameSink,
    FrameSource, SampleFormat, VideoCodec,
};
#[path = "support/native_sample.rs"]
mod native_sample;
use concat_doc::commands::{TemplateMedia, TemplateText};
use concat_doc::model::MediaId;
use native_sample::{Expected, import, lanes, verify_lane};
use native_sample::{at, len, title};

use serde_json::{Value, json};
use sha2::{Digest, Sha256};

type Result<T> = std::result::Result<T, Box<dyn Error>>;

const WIDTH: u32 = 320;
const HEIGHT: u32 = 180;
const FPS: u32 = 30;
const AUDIO_RATE: u32 = 48_000;
const SOURCE_SECONDS: u32 = 6;

fn range(
    media: MediaId,
    start: f64,
    source_start: f64,
    source_end: f64,
    volume: f64,
) -> TemplateMedia {
    TemplateMedia {
        media,
        start: at(start),
        source_start: at(source_start),
        source_end: at(source_end),
        volume,
    }
}
fn template_text(start: f64, duration: f64, text: &str, offset_y: f64) -> TemplateText {
    TemplateText {
        start: at(start),
        len: len(duration),
        title: title(text),
        offset_y,
    }
}

fn main() -> Result<()> {
    let mut args = std::env::args_os().skip(1);
    let requested = PathBuf::from(args.next().ok_or("请提供尚不存在的样例输出目录。")?);
    ensure(args.next().is_none(), "只接受一个新建输出目录参数。")?;
    utf8(&requested)?;
    // create_dir, not create_dir_all: no existing output tree, file or symlink
    // is adopted, emptied or overwritten. Its parent must already exist.
    fs::create_dir(&requested)?;
    let root = fs::canonicalize(requested)?;
    write_new(&root.join("README.txt"), b"Generated-media single-main-template QA. No user media or paid model. Native probe/guard/undo/redo/save/reopen/export/decode. Only a new directory is accepted; partial evidence is retained on failure. Native absolute media paths are not a relocation test.\n")?;
    match sample(&root) {
        Ok(result) => {
            write_json(&root.join("result.json"), &result)?;
            println!(
                "原生核心夹具验证通过；工程、素材、样片和结果保留于 {}",
                root.display()
            );
            Ok(())
        }
        Err(error) => {
            let result = json!({"ok":false,"fixtureOnly":true,"error":error.to_string()});
            if let Err(write_error) = write_json(&root.join("result.json"), &result) {
                eprintln!("记录失败结果时出错：{write_error}");
            }
            Err(error)
        }
    }
}

fn sample(root: &Path) -> Result<Value> {
    let info = projects::create(
        utf8(root)?,
        "single_main_template_project",
        WIDTH,
        HEIGHT,
        i64::from(FPS),
        1,
        [0, 0, 0, 255],
    )?;
    let mut session = Session::open_info(&info)?;
    // Keep generated sources with the project, preserving native absolute-path
    // persistence. Relocation to another computer is not proved by this run.
    let sources = Path::new(&info.path).join("sources");
    fs::create_dir(&sources)?;
    let picture = sources.join("generated-colour-clock.mp4");
    let sound = sources.join("generated-tone-clock.wav");
    make_picture(&picture)?;
    make_sound(&sound, 1000.0)?;
    let voice = sources.join("generated-voice-clock.wav");
    make_sound(&voice, 1700.0)?;
    let video_probe = media::probe(utf8(&picture)?)?;
    let audio_probe = media::probe(utf8(&sound)?)?;
    let voice_probe = media::probe(utf8(&voice)?)?;
    ensure(
        voice_probe.audio.is_some() && voice_probe.video.is_none(),
        "Voice fixture stream mismatch",
    )?;
    ensure(
        video_probe.video.is_some() && video_probe.audio.is_none(),
        "视频夹具流类型错误。",
    )?;
    ensure(
        audio_probe.audio.is_some() && audio_probe.video.is_none(),
        "音频夹具流类型错误。",
    )?;
    for duration in [
        video_probe.duration,
        audio_probe.duration,
        voice_probe.duration,
    ] {
        ensure(
            duration.is_some_and(|value| (value - f64::from(SOURCE_SECONDS)).abs() < 1e-6),
            "夹具真实时长不符。",
        )?;
    }
    eprintln!("两份自产素材已完成真实探测，时长均为六秒。");
    let video_id = import(&mut session, video_probe.to_new_media())?;
    let audio_id = import(&mut session, audio_probe.to_new_media())?;
    let voice_id = import(&mut session, voice_probe.to_new_media())?;
    let old_tracks = lanes(&session.document());
    let plan = Command::ApplySingleMainTemplate {
        plan: SingleMainPlan {
            start: native_sample::at(0.0),
            videos: vec![
                range(video_id, 0.0, 0.5, 2.0, 1.0),
                range(video_id, 1.5, 3.0, 4.5, 1.0),
            ],
            subtitles: vec![
                template_text(0.0, 1.5, "PLAN A", 0.20),
                template_text(1.5, 1.5, "PLAN B", 0.20),
            ],
            overlays: vec![template_text(0.0, 3.0, "OVERLAY", -0.25)],
            music: vec![range(audio_id, 0.0, 1.0, 4.0, 0.5)],
            voice: vec![range(voice_id, 0.0, 1.0, 4.0, 0.25)],
        },
    };
    write_json(
        &root.join("plan.json"),
        &native_sample::plan_evidence(&plan),
    )?;
    let before = session.document();
    let opening_session = session.session_id();
    let opening_revision = session.revision();
    let proof = ExactMediaChecks::probe(&before, &plan, || Ok(()))?;
    proof.recheck(&session.document(), &plan)?;
    session.apply_guarded(&plan, &HashSet::new(), opening_session, opening_revision)?;
    ensure(
        session.revision() == opening_revision + 1,
        "批次不是一次工程版本变化。",
    )?;
    let after = session.document();
    let all_tracks = lanes(&after);
    ensure(
        all_tracks.len() == old_tracks.len() + 5
            && all_tracks[..old_tracks.len()] == old_tracks[..],
        "Template must append exactly five role tracks",
    )?;
    for id in &old_tracks {
        ensure(
            after.lanes.get(*id) == before.lanes.get(*id),
            "Existing lane changed",
        )?;
    }
    let tracks = &all_tracks[old_tracks.len()..];
    ensure(after.items.len() == 7, "Template clip count mismatch")?;
    verify_lane(
        &after,
        tracks[0],
        &[Expected::Media(
            audio_id,
            MediaKind::Audio,
            0.0,
            1.0,
            3.0,
            0.5,
        )],
    )?;
    verify_lane(
        &after,
        tracks[1],
        &[Expected::Media(
            voice_id,
            MediaKind::Audio,
            0.0,
            1.0,
            3.0,
            0.25,
        )],
    )?;
    verify_lane(
        &after,
        tracks[2],
        &[
            Expected::Media(video_id, MediaKind::Video, 0.0, 0.5, 1.5, 1.0),
            Expected::Media(video_id, MediaKind::Video, 1.5, 3.0, 1.5, 1.0),
        ],
    )?;
    verify_lane(
        &after,
        tracks[3],
        &[
            Expected::Text("PLAN A", 0.0, 1.5, Some(0.20)),
            Expected::Text("PLAN B", 1.5, 1.5, Some(0.20)),
        ],
    )?;
    verify_lane(
        &after,
        tracks[4],
        &[Expected::Text("OVERLAY", 0.0, 3.0, Some(-0.25))],
    )?;
    session
        .undo()
        .ok_or("The full guarded edit must be undoable")?;
    ensure(
        session.document().same_content(&before),
        "一次撤销没有撤回整批计划。",
    )?;
    session
        .redo()
        .ok_or("The full guarded edit must be redoable")?;
    ensure(
        session.document().same_content(&after),
        "一次重做没有恢复整批计划。",
    )?;
    let receipt = session
        .save_with_receipt(None)?
        .ok_or("Native fixture save was superseded")?;
    receipt.verify_current_pair()?;
    let identity = session.project_identity().to_owned();
    let path = session.path().to_owned();
    drop(proof);
    drop(receipt);
    drop(session);
    let mut reopened = Session::open_info(&projects::open(&path)?)?;
    ensure(
        reopened.document().same_content(&after),
        "保存重开后的工程内容不一致。",
    )?;
    ensure(
        reopened.project_identity() == identity,
        "保存重开后的持久工程身份变化。",
    )?;
    ensure(
        reopened.session_id() != opening_session,
        "重新打开没有生成新的会话身份。",
    )?;
    let stale_error = reopened
        .apply_guarded(&plan, &HashSet::new(), opening_session, opening_revision)
        .err()
        .ok_or("重新打开后仍接受旧会话计划。")?;
    ensure(
        reopened.document().same_content(&after),
        "拒绝旧会话后工程被修改。",
    )?;
    let titles = Titles::new(&AppDirs::under(&root.join("app-state"))).clips_for_export(
        &reopened.document(),
        WIDTH,
        HEIGHT,
        &AtomicBool::new(false),
    )?;
    ensure(
        titles.len() == 3,
        "All three editable titles must be rendered",
    )?;
    let output = root.join("single-main-template-sample.mp4");
    let spec = ExportSpec {
        output: utf8(&output)?.to_owned(),
        crf: 18,
        preset: "ultrafast".into(),
        codec: VideoCodec::H264,
        ..ExportSpec::default()
    };
    let request = export::request(
        &reopened,
        &spec,
        titles.into_iter().map(|title| title.clip).collect(),
    );
    let written = export::run(&request, &AtomicBool::new(false), |_| {})?;
    ensure(Path::new(&written) == output, "导出返回了其他文件。")?;
    eprintln!("原生导出已实际返回文件，开始解码核验：{written}");
    let decoded = inspect_output(root, &output)?;
    let mut files = Vec::new();
    let manifest = projects::manifest_path(Path::new(&path));
    let native_document = Path::new(&path).join("project.concat");
    for file in [
        &picture,
        &sound,
        &voice,
        &output,
        &manifest,
        &native_document,
    ] {
        let bytes = fs::read(file)?;
        files.push(json!({"path":file,"bytes":bytes.len(),"sha256":format!("{:x}",Sha256::digest(&bytes))}));
    }
    Ok(json!({
        "ok":true,"fixtureOnly":true,"projectPath":path,"projectId":identity,
        "openingSessionId":opening_session,"openingRevision":opening_revision,
        "reopenedSessionId":reopened.session_id(),"trackPreparation":"ApplySingleMainTemplate appends five native role tracks",
        "sourcePathScope":"native absolute paths on this host; cross-computer relocation not verified",
        "tracks":{"music":tracks[0].to_string(),"voice":tracks[1].to_string(),"video":tracks[2].to_string(),"subtitles":tracks[3].to_string(),"overlay":tracks[4].to_string()},
        "clipCount":after.items.len(),"singleUndoRestoredBefore":true,"singleRedoRestoredAfter":true,
        "nativeSaveReopenEqual":true,"staleSessionRefusal":stale_error,
        "videoSourceProbe":video_probe,"audioSourceProbe":audio_probe,"voiceSourceProbe":voice_probe,"decoded":decoded,"files":files,
        "excluded":["paid model call","native window task authorization","selected script binding","device acceptance"]
    }))
}

fn colour(second: u32) -> [u8; 4] {
    [30 + 35 * second as u8, 60, 180, 255]
}

fn make_picture(path: &Path) -> Result<()> {
    let options = EncodeOptions {
        preset: "ultrafast".into(),
        hardware: false,
        software_only: true,
        threads: 2,
        crf: 16,
        ..EncodeOptions::default()
    };
    let mut encoder = Encoder::create(path, WIDTH, HEIGHT, FrameRate::THIRTY, &options)?;
    let mut frame = Frame::black(WIDTH, HEIGHT);
    for index in 0..SOURCE_SECONDS * FPS {
        frame.fill(colour(index / FPS));
        encoder.write_frame(&frame)?;
    }
    encoder.finish()?;
    Ok(())
}

fn make_sound(path: &Path, frequency: f64) -> Result<()> {
    let samples = SOURCE_SECONDS * AUDIO_RATE;
    let data_len = samples * 4;
    let mut bytes = Vec::with_capacity((44 + data_len) as usize);
    bytes.extend_from_slice(b"RIFF");
    bytes.extend_from_slice(&(36 + data_len).to_le_bytes());
    bytes.extend_from_slice(b"WAVEfmt ");
    bytes.extend_from_slice(&16u32.to_le_bytes());
    bytes.extend_from_slice(&1u16.to_le_bytes());
    bytes.extend_from_slice(&2u16.to_le_bytes());
    bytes.extend_from_slice(&AUDIO_RATE.to_le_bytes());
    bytes.extend_from_slice(&(AUDIO_RATE * 4).to_le_bytes());
    bytes.extend_from_slice(&4u16.to_le_bytes());
    bytes.extend_from_slice(&16u16.to_le_bytes());
    bytes.extend_from_slice(b"data");
    bytes.extend_from_slice(&data_len.to_le_bytes());
    for index in 0..samples {
        let at = f64::from(index) / f64::from(AUDIO_RATE);
        let value = if (index / AUDIO_RATE) % 2 == 1 {
            (0.4 * (std::f64::consts::TAU * frequency * at).sin() * f64::from(i16::MAX)) as i16
        } else {
            0
        };
        bytes.extend_from_slice(&value.to_le_bytes());
        bytes.extend_from_slice(&value.to_le_bytes());
    }
    write_new(path, &bytes)
}

fn inspect_output(root: &Path, path: &Path) -> Result<Value> {
    let probe = media::probe(utf8(path)?)?;
    ensure(
        probe.video.is_some() && probe.audio.is_some(),
        "导出样片缺少音视频流。",
    )?;
    let mut decoder = Decoder::open(path, &DecodeOptions::default())?;
    let mut frames = Vec::new();
    while let Some(frame) = decoder.next_frame()? {
        ensure(
            frame.width() == WIDTH && frame.height() == HEIGHT,
            "导出分辨率不符。",
        )?;
        frames.push(frame);
        ensure(frames.len() <= 90, "导出超过计划的三秒时间线。")?;
    }
    ensure(frames.len() == 90, "导出帧数不符，应为九十帧。")?;
    let mut colour_checks = Vec::new();
    for (index, source_second) in [(6, 0), (30, 1), (51, 3), (81, 4)] {
        let pixel = frames[index].pixel(5, 5).ok_or("解码像素不存在。")?;
        let expected = colour(source_second);
        ensure(
            pixel[..3]
                .iter()
                .zip(&expected[..3])
                .all(|(actual, expected)| actual.abs_diff(*expected) <= 18),
            "解码画面与精确源区间不一致。",
        )?;
        colour_checks
            .push(json!({"frame":index,"expectedSourceSecond":source_second,"actualRgba":pixel}));
    }
    let mut masks = Vec::new();
    for (index, name) in [(6, "caption-a.jpg"), (51, "caption-b.jpg")] {
        let mask: Vec<bool> = frames[index]
            .pixels()
            .chunks_exact(4)
            .map(|pixel| pixel[..3].iter().all(|value| *value > 225))
            .collect();
        ensure(
            mask.iter().filter(|white| **white).count() > 20,
            "字幕没有出现在实际导出画面。",
        )?;
        let upper = mask[..(WIDTH * HEIGHT / 2) as usize]
            .iter()
            .filter(|v| **v)
            .count();
        let lower = mask[(WIDTH * HEIGHT / 2) as usize..]
            .iter()
            .filter(|v| **v)
            .count();
        ensure(
            upper > 20 && lower > 20,
            "Overlay or subtitle missing from decoded placement",
        )?;
        masks.push(mask);
        write_new(&root.join(name), &concat_media::jpeg(&frames[index], 2)?)?;
    }
    ensure(masks[0] != masks[1], "两段不同字幕的实际画面没有变化。")?;
    let options = AudioOptions {
        rate: AUDIO_RATE,
        channels: 2,
        format: SampleFormat::F32,
        ..AudioOptions::default()
    };
    let audio = AudioDecoder::open(path, &options)?.collect_f32()?;
    let seconds = audio.len() as f64 / 2.0 / f64::from(AUDIO_RATE);
    ensure((seconds - 3.0).abs() < 0.05, "导出声音长度与时间线不符。")?;
    let mut sound_checks = Vec::new();
    for (at, tone) in [(0.25, true), (1.25, false), (2.25, true)] {
        let from = (at * f64::from(AUDIO_RATE)) as usize * 2;
        let window = audio
            .get(from..from + AUDIO_RATE as usize / 10 * 2)
            .ok_or("声音核验区间不存在。")?;
        let rms = (window
            .iter()
            .map(|sample| f64::from(*sample).powi(2))
            .sum::<f64>()
            / window.len() as f64)
            .sqrt();
        ensure(
            if tone {
                rms > 0.12 && rms < 0.20
            } else {
                rms < 0.02
            },
            "导出声音与精确源起点不一致。",
        )?;
        let mut frequencies = Vec::new();
        for (hz, expected) in [(1000.0, 0.20), (1700.0, 0.10)] {
            let mut re = 0.0;
            let mut im = 0.0;
            for (i, pair) in window.chunks_exact(2).enumerate() {
                let phase = std::f64::consts::TAU * hz * i as f64 / f64::from(AUDIO_RATE);
                re += f64::from(pair[0]) * phase.cos();
                im += f64::from(pair[0]) * phase.sin();
            }
            let amplitude = 2.0 * re.hypot(im) / (window.len() / 2) as f64;
            ensure(
                if tone {
                    (amplitude - expected).abs() < 0.035
                } else {
                    amplitude < 0.02
                },
                "Independent music/voice frequency or gain mismatch",
            )?;
            frequencies.push(json!({"hz":hz,"expectedAmplitude":if tone {expected} else {0.0},"amplitude":amplitude}));
        }
        sound_checks.push(json!({"at":at,"expectedTone":tone,"rms":rms,"frequencies":frequencies}));
    }
    Ok(
        json!({"probe":probe,"frames":frames.len(),"audioSeconds":seconds,"colourChecks":colour_checks,"soundChecks":sound_checks,"twoCaptionPicturesObserved":true,"separateOverlayAndSubtitleObserved":true}),
    )
}

fn ensure(condition: bool, message: &str) -> Result<()> {
    if condition {
        Ok(())
    } else {
        Err(message.to_owned().into())
    }
}

fn utf8(path: &Path) -> Result<&str> {
    path.to_str()
        .ok_or_else(|| "原生项目路径必须为有效文字。".into())
}

fn write_new(path: &Path, bytes: &[u8]) -> Result<()> {
    let mut file = OpenOptions::new().write(true).create_new(true).open(path)?;
    file.write_all(bytes)?;
    file.sync_all()?;
    Ok(())
}

fn write_json(path: &Path, value: &Value) -> Result<()> {
    write_new(path, &serde_json::to_vec_pretty(value)?)
}
