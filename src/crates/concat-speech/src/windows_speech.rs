// SPDX-License-Identifier: AGPL-3.0-or-later
//! Per-job subprocesses keep the two native runtimes out of the editor's DLL namespace.
use crate::JobStage;
use crate::chinese_transcribe::{self as asr, Backend, Punctuation, Recognition, Recognizer};
use crate::tts::{Family, VoiceInfo};
use concat_core::Halt;
use concat_host::models;
use std::io::{Read, Write};
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{
    OnceLock,
    atomic::{AtomicBool, Ordering},
};

// Stable mobile voice ids. The prefix is the desktop language and gender code.
const VOICES: &[(i32, &str)] = &[
    (6000, "zf_小林"),
    (6001, "zm_阿伟"),
    (6002, "zm_阿俊"),
    (6100, "zf_温柔淑女"),
    (6101, "zm_悬疑解说"),
    (6102, "zm_深夜播客"),
    (6103, "zf_TVB女声"),
    (6104, "zm_译制片男"),
    (6105, "zf_黑猫侦探社咪仔"),
    (6106, "zf_春日部姐姐"),
    (6107, "zm_开朗弟弟"),
    (6108, "zm_擎苍"),
    (6109, "zf_佩奇猪"),
    (6110, "zf_直率英子"),
    (6111, "zm_四郎"),
    (6112, "zm_儒雅青年"),
    (6113, "zm_熊二"),
    (6114, "zf_樱桃丸子"),
    (6115, "zm_奶气萌娃"),
    (6116, "zf_婆婆"),
    (6117, "zm_霸气青叔"),
    (6118, "zm_磁性解说男声"),
    (6119, "zm_鲁班七号"),
    (6120, "zf_娇喘女声"),
    (6121, "zf_林潇"),
    (6122, "zf_玲玲姐姐"),
    (6123, "zm_庄周"),
    (6124, "zm_猪八戒"),
    (6125, "zf_感冒电音姐姐"),
    (6126, "zf_谄媚女声"),
    (6127, "zf_女雷神"),
    (6128, "zf_武则天"),
    (6129, "zf_顾姐"),
    (6130, "zm_广告解说"),
    (6131, "zf_甜心小美"),
    (6132, "zm_广州德哥"),
    (6133, "zm_京腔侃爷"),
    (6134, "zf_邻居阿姨"),
    (6135, "zm_优柔公子"),
    (6136, "zm_儒雅男友"),
    (6137, "zm_俊朗男友"),
    (6138, "zm_渊博小叔"),
    (6139, "zm_少年梓辛"),
    (6140, "zm_双节棍小哥"),
    (6141, "zf_妹坨洁儿"),
    (6142, "zf_魅力女友"),
    (6143, "zf_柔美女友"),
    (6144, "zf_撒娇学妹"),
];

pub(crate) fn voice(id: i32) -> Option<&'static str> {
    VOICES.iter().find(|v| v.0 == id).map(|v| v.1)
}
pub(crate) fn voices() -> Vec<VoiceInfo> {
    VOICES
        .iter()
        .map(|&(id, name)| VoiceInfo {
            id,
            name: name.into(),
            language: Some("zh".into()),
            family: Family::NeuTts,
            avatar: None,
        })
        .collect()
}
fn root() -> Result<PathBuf, String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    Ok(exe
        .parent()
        .ok_or("missing application folder")?
        .join("speech"))
}
pub(crate) fn neu_ready() -> bool {
    root().is_ok_and(|p| {
        [
            "bk-speech.exe",
            "neutts.dll",
            "neutts/index.json",
            "neutts/neutts-backbone-q8_0.gguf",
            "neutts/neutts-decoder-q8_0.gguf",
        ]
        .iter()
        .all(|n| p.join(n).is_file())
    })
}
fn verify_neu(dir: &Path) -> Result<(), String> {
    static OK: OnceLock<()> = OnceLock::new();
    if OK.get().is_some() {
        return Ok(());
    }
    models::verify(
        &dir.join("index.json"),
        "b5fd9b9b41cf5f594cf30217a65b7aa759f5b084f4cbf26ce322eec8718c7073",
    )?;
    let index = std::fs::read(dir.join("index.json")).map_err(|e| e.to_string())?;
    let hashes: std::collections::BTreeMap<String, String> =
        serde_json::from_slice(&index).map_err(|e| e.to_string())?;
    if hashes.len() != 106 {
        return Err("Incomplete NeuTTS package".into());
    }
    for (name, digest) in hashes {
        if !Path::new(&name)
            .components()
            .all(|c| matches!(c, std::path::Component::Normal(_)))
        {
            return Err("Invalid NeuTTS index".into());
        }
        models::verify(&dir.join(name), &digest)?;
    }
    let _ = OK.set(());
    Ok(())
}

// Framed, bounded messages. No user text on command lines or disk.
struct Worker(Child);
impl Drop for Worker {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}
impl Worker {
    fn open(dir: &Path, mode: &str, arg: usize) -> Result<Self, String> {
        Command::new(root()?.join("bk-speech.exe"))
            .current_dir(dir)
            .arg(mode)
            .arg(arg.to_string())
            .creation_flags(0x08000000)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map(Self)
            .map_err(|e| format!("{mode}: {e}"))
    }
    fn exchange(&mut self, data: &[u8]) -> Result<Vec<u8>, String> {
        let pipe = self.0.stdin.as_mut().ok_or("speech input closed")?;
        let len = u32::try_from(data.len()).map_err(|_| "input too long")?;
        pipe.write_all(&len.to_le_bytes())
            .and_then(|_| pipe.write_all(data))
            .map_err(|e| e.to_string())?;
        let pipe = self.0.stdout.as_mut().ok_or("speech output closed")?;
        let mut header = [0; 4];
        pipe.read_exact(&mut header)
            .map_err(|_| "Speech engine stopped. Check model files and CPU support.")?;
        let n = u32::from_le_bytes(header) as usize;
        if n == 0 || n > 4_000_000 {
            return Err("Invalid or truncated speech result. Try a shorter sentence.".into());
        }
        let mut out = vec![0; n];
        pipe.read_exact(&mut out).map_err(|e| e.to_string())?;
        Ok(out)
    }
}
pub(crate) fn synthesize(
    voice: i32,
    parts: Vec<&str>,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(JobStage),
) -> Result<Vec<f32>, Halt> {
    let dir = root()?.join("neutts");
    verify_neu(&dir)?;
    let mut worker = Worker::open(&dir, "neu", voice as usize)?;
    let mut out = Vec::new();
    let count = parts.len() as f32;
    for (i, part) in parts.into_iter().enumerate() {
        if cancel.load(Ordering::Relaxed) {
            return Err(Halt::Cancelled);
        }
        progress(JobStage::Working {
            done: i as f32 / count,
            next: (i + 1) as f32 / count,
        });
        let data = worker.exchange(part.as_bytes())?;
        if cancel.load(Ordering::Relaxed) {
            return Err(Halt::Cancelled);
        }
        if data.len() % 4 != 0 {
            return Err("Invalid audio".into());
        }
        for frame in data.chunks_exact(4) {
            let sample = f32::from_le_bytes(frame.try_into().unwrap());
            if !sample.is_finite() {
                return Err("Invalid audio sample".into());
            }
            out.push(sample);
        }
    }
    if out.is_empty() {
        return Err("No audio generated".into());
    }
    Ok(out)
}

struct Windows;
pub(crate) fn sense_ready() -> bool {
    static INIT: OnceLock<bool> = OnceLock::new();
    *INIT.get_or_init(|| asr::install(Box::new(Windows))) && asr::available()
}
impl Backend for Windows {
    fn available(&self) -> bool {
        root().is_ok_and(|p| {
            ["bk-speech.exe", "sherpa-onnx-c-api.dll", "onnxruntime.dll"]
                .iter()
                .all(|n| p.join(n).is_file())
        })
    }
    fn recognizer(
        &self,
        model: &Path,
        _tokens: &Path,
        threads: usize,
    ) -> Result<Box<dyn Recognizer>, String> {
        if !model.ends_with("sensevoice.int8.onnx") {
            return Err("Unsupported recognizer".into());
        }
        Ok(Box::new(Worker::open(
            model.parent().ok_or("missing model folder")?,
            "sense",
            threads,
        )?))
    }
    fn punctuation(&self, _: &Path, _: usize) -> Result<Box<dyn Punctuation>, String> {
        Err("SenseVoice uses its own punctuation".into())
    }
}
impl Recognizer for Worker {
    fn recognize(&mut self, samples: &[f32]) -> Result<Recognition, String> {
        let pcm: Vec<u8> = samples.iter().flat_map(|v| v.to_le_bytes()).collect();
        let json = self.exchange(&pcm)?;
        serde_json::from_slice(&json).map_err(|e| format!("SenseVoice: {e}"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn packaged_voice_ids_are_unique_and_match_mobile() {
        let ids: Vec<_> = voices().into_iter().map(|v| v.id).collect();
        assert_eq!(ids, (6000..6003).chain(6100..6145).collect::<Vec<_>>());
        for id in ids {
            assert_eq!(crate::tts::voice_family(id), Some(Family::NeuTts));
            assert!(!voice(id).unwrap().contains(['/', '\\']));
        }
        assert_eq!(voice(6145), None);
        assert_eq!(crate::tts::family_of(crate::tts::NEU_ID), Family::NeuTts);
    }
}
