// SPDX-License-Identifier: AGPL-3.0-or-later

//! Windows desktop BK CUT Workbench (Option A): Quick Cut (4 transparent text styles,
//! batch `人设.txt` copy packs with pin/favorite/sort, reusable BGM library with
//! pin/favorite/sort/volume/fade-out, saved Quick Cut setups) and Material Library
//! (4-platform HTTPS allowlist, 40-column WorkTable CSV import/export, local media & study drafts).
//!
//! All real projects are created through `concat_api::Api` so Windows and Android produce
//! bit-for-bit compatible native Concat project folders.

use std::cell::RefCell;
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use concat_api::{Api, AppDirs, Request, Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use slint::{ComponentHandle, ModelRc, SharedString, VecModel};

use crate::ui::{
    App, BkCutWorkbench, WorkbenchBgmItem, WorkbenchCopyItem, WorkbenchMaterialItem,
    WorkbenchProfileItem,
};

/// Exact 40-column WorkTable headers matching Android `MaterialWorkTable.COLUMNS`.
pub const WORKTABLE_COLUMNS: [&str; 40] = [
    "标题",
    "博主",
    "播放量",
    "点赞",
    "评论",
    "收藏",
    "分享",
    "平台",
    "发布日期",
    "主页排序",
    "下载状态",
    "作品编号",
    "作品链接",
    "博主主页",
    "博主编号",
    "粉丝",
    "关注",
    "博主获赞",
    "博主作品数",
    "认证",
    "话题",
    "音乐",
    "音乐作者",
    "作品描述",
    "画面宽",
    "画面高",
    "时长毫秒",
    "文件字节",
    "码率",
    "帧率",
    "格式",
    "封面",
    "音频",
    "采集时间",
    "下载时间",
    "下载耗时毫秒",
    "SHA256",
    "作品类型",
    "图片数",
    "总页数",
];

/// Exact 40-column WorkTable JSON keys aligned 1:1 with [`WORKTABLE_COLUMNS`].
pub const WORKTABLE_KEYS: [&str; 40] = [
    "title",
    "author",
    "views",
    "likes",
    "comments",
    "favorites",
    "shares",
    "site",
    "published",
    "rank",
    "state",
    "id",
    "url",
    "profile",
    "authorId",
    "followers",
    "following",
    "totalLikes",
    "workCount",
    "verified",
    "tags",
    "music",
    "musician",
    "description",
    "width",
    "height",
    "duration",
    "bytes",
    "bitrate",
    "fps",
    "mime",
    "cover",
    "audio",
    "observed",
    "time",
    "elapsed",
    "sha256",
    "mediaType",
    "imageCount",
    "pageCount",
];

/// One reusable BGM entry persisted across sessions.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct BgmTrack {
    /// Stable short id.
    pub id: String,
    /// Display title.
    pub name: String,
    /// Local audio path.
    pub path: String,
    /// Origin tag ("本地导入" / "素材库音频").
    #[serde(default = "default_bgm_source")]
    pub source_label: String,
    /// Whether pinned to top.
    #[serde(default)]
    pub pinned: bool,
    /// Whether starred as favorite.
    #[serde(default)]
    pub favorite: bool,
    /// Manual ordering inside pin group.
    #[serde(default)]
    pub sort_order: i32,
    /// Creation timestamp in ms.
    #[serde(default)]
    pub created_at: u64,
    /// Default gain (0.05..=1.0), defaults to 0.25 for talking-head clarity.
    #[serde(default = "default_bgm_volume")]
    pub default_volume: f64,
    /// Default fade-out in seconds (0.0 disables fade).
    #[serde(default = "default_bgm_fade")]
    pub fade_out_sec: f64,
}

fn default_bgm_source() -> String {
    "本地导入".to_string()
}
fn default_bgm_volume() -> f64 {
    0.25
}
fn default_bgm_fade() -> f64 {
    1.5
}

/// One reusable copy pack (e.g. imported `人设.txt`).
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct CopyPack {
    /// Stable short id.
    pub id: String,
    /// Pack filename or title.
    pub name: String,
    /// Split copy lines.
    pub lines: Vec<String>,
    /// Whether pinned to top.
    #[serde(default)]
    pub pinned: bool,
    /// Whether starred as favorite.
    #[serde(default)]
    pub favorite: bool,
    /// Manual ordering inside pin group.
    #[serde(default)]
    pub sort_order: i32,
    /// Creation timestamp in ms.
    #[serde(default)]
    pub created_at: u64,
}

/// One saved Quick Cut setup (strictly distinct from native Concat Templates).
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct QuickCutProfile {
    /// Stable short id.
    pub id: String,
    /// User-chosen name.
    pub name: String,
    /// Aspect index (0=9:16, 1=16:9, 2=3:4, 3=1:1).
    pub aspect: i32,
    /// Preset index (0..=3).
    pub preset: i32,
    /// Wrap mode (0..=3).
    pub wrap: i32,
    /// Normalized horizontal offset (-0.42..=0.42).
    pub offset_x: f64,
    /// Normalized vertical offset (-0.42..=0.42).
    pub offset_y: f64,
    /// Optional active BGM track id.
    pub bgm_id: Option<String>,
    /// Beat-sync enabled.
    pub beat_sync: bool,
    /// Whether pinned to top.
    #[serde(default)]
    pub pinned: bool,
    /// Creation timestamp in ms.
    #[serde(default)]
    pub created_at: u64,
}

/// One material entry in the desktop 40-column WorkTable.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct MaterialRecord {
    /// Deduplication key (`DY-...`, `KS-...`, `XHS-...`, `IG-...`, or `LOCAL-...`).
    pub key: String,
    /// Platform code (`DY`, `KS`, `XHS`, `IG`, `LOCAL`).
    pub site_code: String,
    /// Local media path if present on disk.
    #[serde(default)]
    pub local_path: String,
    /// Whether starred as favorite.
    #[serde(default)]
    pub favorite: bool,
    /// Private study draft (excluded from external CSV exports).
    #[serde(default)]
    pub study_draft: String,
    /// 40-column metadata map.
    #[serde(default)]
    pub fields: BTreeMap<String, String>,
    /// Last updated timestamp in ms.
    #[serde(default)]
    pub updated_at: u64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
struct PersistedWorkbench {
    #[serde(default)]
    bgm_tracks: Vec<BgmTrack>,
    #[serde(default)]
    copy_packs: Vec<CopyPack>,
    #[serde(default)]
    profiles: Vec<QuickCutProfile>,
    #[serde(default)]
    materials: Vec<MaterialRecord>,
    #[serde(default)]
    last_aspect: i32,
    #[serde(default)]
    last_preset: i32,
    #[serde(default)]
    last_wrap: i32,
    #[serde(default = "default_true")]
    last_beat_sync: bool,
    #[serde(default)]
    last_bgm_id: Option<String>,
}

fn default_true() -> bool {
    true
}

/// Result of sniffing and decoding an imported file (`人设.txt`, PNG, or binary).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CopyParseResult {
    /// Decoded copy lines + detected encoding label.
    TextPack {
        /// Parsed lines.
        lines: Vec<String>,
        /// Charset name (`UTF-8` or `GBK`).
        charset: &'static str,
    },
    /// Image magic bytes detected (must route to visual overlay preserving alpha).
    ImageMedia(&'static str),
    /// Non-text binary file safely rejected.
    BinaryRejected(&'static str),
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn short_id(prefix: &str) -> String {
    let t = now_ms();
    let mut bytes = [0u8; 4];
    let _ = getrandom::fill(&mut bytes);
    let r = u32::from_le_bytes(bytes);
    format!("{prefix}-{t:x}-{r:08x}")
}

/// Pure deterministic ordering for BGM tracks (pinned on top, manual sort within group).
pub fn normalize_bgms(mut list: Vec<BgmTrack>) -> Vec<BgmTrack> {
    let mut pinned: Vec<BgmTrack> = list.iter().filter(|t| t.pinned).cloned().collect();
    let mut normal: Vec<BgmTrack> = list.drain(..).filter(|t| !t.pinned).collect();
    pinned.sort_by(|a, b| a.sort_order.cmp(&b.sort_order).then(b.created_at.cmp(&a.created_at)));
    normal.sort_by(|a, b| a.sort_order.cmp(&b.sort_order).then(b.created_at.cmp(&a.created_at)));
    for (i, t) in pinned.iter_mut().enumerate() {
        t.sort_order = i as i32;
    }
    for (i, t) in normal.iter_mut().enumerate() {
        t.sort_order = i as i32;
    }
    pinned.extend(normal);
    pinned
}

/// Toggles pin state for a BGM track; newly pinned tracks jump to index 0.
pub fn toggle_bgm_pin(list: Vec<BgmTrack>, id: &str) -> Vec<BgmTrack> {
    let updated = list
        .into_iter()
        .map(|mut t| {
            if t.id == id {
                t.pinned = !t.pinned;
                t.sort_order = -1;
            }
            t
        })
        .collect();
    normalize_bgms(updated)
}

/// Moves a BGM track up (`delta < 0`) or down (`delta > 0`) strictly inside its pin group.
pub fn move_bgm(list: Vec<BgmTrack>, id: &str, delta: i32) -> Vec<BgmTrack> {
    if delta == 0 {
        return normalize_bgms(list);
    }
    let norm = normalize_bgms(list);
    let Some(target_pinned) = norm.iter().find(|t| t.id == id).map(|t| t.pinned) else {
        return norm;
    };
    let mut group: Vec<BgmTrack> = norm.iter().filter(|t| t.pinned == target_pinned).cloned().collect();
    let other: Vec<BgmTrack> = norm.into_iter().filter(|t| t.pinned != target_pinned).collect();
    let Some(idx) = group.iter().position(|t| t.id == id) else {
        return other;
    };
    let dst = (idx as isize + delta as isize).clamp(0, group.len().saturating_sub(1) as isize) as usize;
    if idx != dst {
        let item = group.remove(idx);
        group.insert(dst, item);
    }
    for (i, t) in group.iter_mut().enumerate() {
        t.sort_order = i as i32;
    }
    let combined = if target_pinned {
        group.into_iter().chain(other).collect()
    } else {
        other.into_iter().chain(group).collect()
    };
    normalize_bgms(combined)
}

/// Pure deterministic ordering for Copy Packs (pinned on top, manual sort within group).
pub fn normalize_copies(mut list: Vec<CopyPack>) -> Vec<CopyPack> {
    let mut pinned: Vec<CopyPack> = list.iter().filter(|p| p.pinned).cloned().collect();
    let mut normal: Vec<CopyPack> = list.drain(..).filter(|p| !p.pinned).collect();
    pinned.sort_by(|a, b| a.sort_order.cmp(&b.sort_order).then(b.created_at.cmp(&a.created_at)));
    normal.sort_by(|a, b| a.sort_order.cmp(&b.sort_order).then(b.created_at.cmp(&a.created_at)));
    for (i, p) in pinned.iter_mut().enumerate() {
        p.sort_order = i as i32;
    }
    for (i, p) in normal.iter_mut().enumerate() {
        p.sort_order = i as i32;
    }
    pinned.extend(normal);
    pinned
}

/// Toggles pin state for a Copy Pack.
pub fn toggle_copy_pin(list: Vec<CopyPack>, id: &str) -> Vec<CopyPack> {
    let updated = list
        .into_iter()
        .map(|mut p| {
            if p.id == id {
                p.pinned = !p.pinned;
                p.sort_order = -1;
            }
            p
        })
        .collect();
    normalize_copies(updated)
}

/// Moves a Copy Pack up or down strictly inside its pin group.
pub fn move_copy(list: Vec<CopyPack>, id: &str, delta: i32) -> Vec<CopyPack> {
    if delta == 0 {
        return normalize_copies(list);
    }
    let norm = normalize_copies(list);
    let Some(target_pinned) = norm.iter().find(|p| p.id == id).map(|p| p.pinned) else {
        return norm;
    };
    let mut group: Vec<CopyPack> = norm.iter().filter(|p| p.pinned == target_pinned).cloned().collect();
    let other: Vec<CopyPack> = norm.into_iter().filter(|p| p.pinned != target_pinned).collect();
    let Some(idx) = group.iter().position(|p| p.id == id) else {
        return other;
    };
    let dst = (idx as isize + delta as isize).clamp(0, group.len().saturating_sub(1) as isize) as usize;
    if idx != dst {
        let item = group.remove(idx);
        group.insert(dst, item);
    }
    for (i, p) in group.iter_mut().enumerate() {
        p.sort_order = i as i32;
    }
    let combined = if target_pinned {
        group.into_iter().chain(other).collect()
    } else {
        other.into_iter().chain(group).collect()
    };
    normalize_copies(combined)
}

/// Formats Chinese/English text preventing forbidden punctuation at line starts (禁则处理).
pub fn format_quickcut_text(raw: &str, wrap_mode: i32) -> String {
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let text = normalized.trim();
    if text.is_empty() || wrap_mode == 3 {
        return text.to_string();
    }
    match wrap_mode {
        1 => format_by_punctuation(text, 12),
        2 => wrap_prevent_line_start(text, 20),
        _ => wrap_prevent_line_start(text, 24),
    }
}

fn is_forbidden_line_start(ch: char) -> bool {
    matches!(
        ch,
        '，' | '。' | '！' | '？' | '；' | '：' | '、' | '）' | '】' | '》' | '」' | '』' | '”' | '’' | '…' | '—' | '·'
            | ',' | '.' | '!' | '?' | ';' | ':' | ')' | ']' | '}'
    )
}

fn is_split_punctuation(ch: char) -> bool {
    matches!(ch, '，' | '。' | '！' | '？' | '；' | ',' | '.' | '!' | '?' | ';')
}

fn format_by_punctuation(text: &str, max_chars: usize) -> String {
    let mut lines: Vec<String> = Vec::new();
    for para in text.split('\n') {
        let trimmed = para.trim();
        if trimmed.is_empty() {
            continue;
        }
        let mut cur = String::new();
        for ch in trimmed.chars() {
            cur.push(ch);
            if is_split_punctuation(ch) && cur.chars().count() >= 4 {
                lines.push(cur.trim().to_string());
                cur.clear();
            }
        }
        if !cur.trim().is_empty() {
            let tail = cur.trim().to_string();
            if tail.chars().count() <= 3 && !lines.is_empty() {
                if let Some(last) = lines.last_mut() {
                    last.push_str(&tail);
                }
            } else {
                lines.push(tail);
            }
        }
    }
    lines
        .into_iter()
        .map(|l| wrap_prevent_line_start(&l, max_chars * 2))
        .collect::<Vec<_>>()
        .join("\n")
}

/// Wraps text while ensuring no forbidden punctuation character starts a new line.
pub fn wrap_prevent_line_start(text: &str, max_units: usize) -> String {
    let mut out = Vec::new();
    for para in text.split('\n') {
        if para.is_empty() {
            out.push(String::new());
            continue;
        }
        let mut line = String::new();
        let mut units = 0usize;
        for ch in para.chars() {
            let w = if (ch as u32) > 127 { 2 } else { 1 };
            if units + w > max_units && !line.is_empty() {
                if is_forbidden_line_start(ch) {
                    line.push(ch);
                    out.push(std::mem::take(&mut line));
                    units = 0;
                    continue;
                } else {
                    out.push(std::mem::take(&mut line));
                    units = 0;
                }
            }
            line.push(ch);
            units += w;
        }
        if !line.is_empty() {
            out.push(line);
        }
    }
    out.join("\n")
}

/// Sniffs magic bytes and decodes UTF-8 / GBK `人设.txt` files without garbling PNG/binary files.
pub fn parse_copy_bytes(bytes: &[u8]) -> CopyParseResult {
    if bytes.is_empty() {
        return CopyParseResult::BinaryRejected("文件为空");
    }
    if bytes.len() >= 8 && &bytes[..4] == b"\x89PNG" {
        return CopyParseResult::ImageMedia("png");
    }
    if bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return CopyParseResult::ImageMedia("jpeg");
    }
    if bytes.len() >= 6 && (&bytes[..6] == b"GIF87a" || &bytes[..6] == b"GIF89a") {
        return CopyParseResult::ImageMedia("gif");
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return CopyParseResult::ImageMedia("webp");
    }
    if bytes.len() >= 4 && (&bytes[..2] == b"PK" || &bytes[..4] == b"%PDF") {
        return CopyParseResult::BinaryRejected("不支持将压缩包或 PDF 当作文本解析");
    }
    if bytes.len() >= 8 && &bytes[4..8] == b"ftyp" {
        return CopyParseResult::BinaryRejected("不支持将视频文件当作文本解析");
    }
    if bytes.iter().take(8192).any(|&b| b == 0) {
        return CopyParseResult::BinaryRejected("检测到二进制控制字节，已拒绝按文本解析");
    }

    let (decoded, charset) = if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        match std::str::from_utf8(&bytes[3..]) {
            Ok(s) => (s.to_string(), "UTF-8"),
            Err(_) => return CopyParseResult::BinaryRejected("UTF-8 文件损坏"),
        }
    } else if let Ok(s) = std::str::from_utf8(bytes) {
        (s.to_string(), "UTF-8")
    } else if let Some(s) = decode_gbk(bytes) {
        (s, "GBK")
    } else {
        return CopyParseResult::BinaryRejected("无法按 UTF-8 或 GBK 解码该文件");
    };

    let lines = split_copy_lines(&decoded);
    if lines.is_empty() {
        return CopyParseResult::BinaryRejected("未在文本中读取到有效文案");
    }
    CopyParseResult::TextPack { lines, charset }
}

#[cfg(target_os = "windows")]
fn decode_gbk(bytes: &[u8]) -> Option<String> {
    // Native Windows CP936 (GBK) conversion via kernel32 MultiByteToWideChar — zero extra crates.
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn MultiByteToWideChar(
            code_page: u32,
            flags: u32,
            multi_byte_str: *const u8,
            cb_multi_byte: i32,
            wide_char_str: *mut u16,
            cch_wide_char: i32,
        ) -> i32;
    }
    const CP_GBK: u32 = 936;
    const MB_ERR_INVALID_CHARS: u32 = 0x0000_0008;
    let len = i32::try_from(bytes.len()).ok()?;
    let needed = unsafe {
        MultiByteToWideChar(CP_GBK, MB_ERR_INVALID_CHARS, bytes.as_ptr(), len, std::ptr::null_mut(), 0)
    };
    if needed <= 0 {
        return None;
    }
    let mut buf = vec![0u16; needed as usize];
    let written = unsafe {
        MultiByteToWideChar(CP_GBK, MB_ERR_INVALID_CHARS, bytes.as_ptr(), len, buf.as_mut_ptr(), needed)
    };
    if written <= 0 {
        return None;
    }
    String::from_utf16(&buf[..written as usize]).ok()
}

#[cfg(not(target_os = "windows"))]
fn decode_gbk(_bytes: &[u8]) -> Option<String> {
    None
}

fn strip_numbered_prefix(line: &str) -> Option<&str> {
    let trimmed = line.trim_start();
    let rest = if let Some(after_open) = trimmed.strip_prefix('(').or_else(|| trimmed.strip_prefix('（')) {
        let digits = after_open.chars().take_while(|c| c.is_ascii_digit()).count();
        if digits == 0 || digits > 3 {
            return None;
        }
        let after_digits = &after_open[digits..];
        after_digits
            .strip_prefix(')')
            .or_else(|| after_digits.strip_prefix('）'))?
    } else {
        let digits = trimmed.chars().take_while(|c| c.is_ascii_digit()).count();
        if digits == 0 || digits > 3 {
            return None;
        }
        let after_digits = &trimmed[digits..];
        after_digits
            .strip_prefix('.')
            .or_else(|| after_digits.strip_prefix('、'))
            .or_else(|| after_digits.strip_prefix(')'))
            .or_else(|| after_digits.strip_prefix('）'))?
    };
    Some(rest.trim())
}

/// Splits multi-item copy packs by numbered prefix, blank-line paragraphs, or individual lines.
pub fn split_copy_lines(raw: &str) -> Vec<String> {
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let trimmed = normalized.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let raw_lines: Vec<&str> = trimmed.split('\n').collect();
    let numbered_count = raw_lines.iter().filter(|l| strip_numbered_prefix(l).is_some()).count();
    if numbered_count >= 2 {
        let mut items = Vec::new();
        let mut cur = String::new();
        for l in raw_lines {
            if let Some(body) = strip_numbered_prefix(l) {
                if !cur.trim().is_empty() {
                    items.push(cur.trim().to_string());
                    cur.clear();
                }
                cur.push_str(body);
            } else if !l.trim().is_empty() {
                if !cur.is_empty() {
                    cur.push('\n');
                }
                cur.push_str(l.trim());
            }
        }
        if !cur.trim().is_empty() {
            items.push(cur.trim().to_string());
        }
        return items;
    }
    if trimmed.contains("\n\n") {
        let blocks: Vec<String> = trimmed
            .split("\n\n")
            .map(|b| b.trim().to_string())
            .filter(|b| !b.is_empty())
            .collect();
        if blocks.len() >= 2 {
            return blocks;
        }
    }
    raw_lines
        .into_iter()
        .map(|l| l.trim().to_string())
        .filter(|l| !l.is_empty())
        .collect()
}

/// Validates and parses a 4-platform share link (strict HTTPS allowlist for DY/KS/XHS/IG).
pub fn parse_material_link(raw: &str) -> Result<(String, String, String, String), String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 8192 {
        return Err("请粘贴一条作品链接".to_string());
    }
    let start = trimmed
        .find("https://")
        .or_else(|| trimmed.find("http://"))
        .ok_or_else(|| "未在粘贴内容中找到链接".to_string())?;
    let token: String = trimmed[start..]
        .chars()
        .take_while(|c| !c.is_whitespace())
        .collect();
    let url = token
        .trim_end_matches(|c| matches!(c, '.' | ',' | '!' | ')' | '）' | '。' | '，'))
        .replacen("http://", "https://", 1);
    if !url.starts_with("https://") {
        return Err("仅支持 HTTPS 平台链接".to_string());
    }
    let after_scheme = &url["https://".len()..];
    let authority = after_scheme.split('/').next().unwrap_or("");
    if authority.contains('@') {
        return Err("链接包含不安全的认证字段".to_string());
    }
    let host = authority.split(':').next().unwrap_or("").to_ascii_lowercase();
    let path_and_query = after_scheme.strip_prefix(authority).unwrap_or("");
    let path = path_and_query.split('?').next().unwrap_or("");

    let host_matches = |domains: &[&str]| {
        domains
            .iter()
            .any(|d| host == *d || host.ends_with(&format!(".{d}")))
    };

    let (site_code, site_label, work_id) = if host_matches(&["douyin.com", "iesdouyin.com"]) {
        let id = extract_segment_after(path, &["video", "note", "slides"])
            .unwrap_or_else(|| short_id("dy"));
        ("DY", "抖音", id)
    } else if host_matches(&["kuaishou.com", "chenzhongtech.com", "gifshow.com"]) {
        let id = extract_segment_after(path, &["short-video", "photo", "fw"])
            .unwrap_or_else(|| short_id("ks"));
        ("KS", "快手", id)
    } else if host_matches(&["xiaohongshu.com", "xhslink.com"]) {
        let id = extract_segment_after(path, &["explore", "item"])
            .unwrap_or_else(|| short_id("xhs"));
        ("XHS", "小红书", id)
    } else if host_matches(&["instagram.com", "instagr.am"]) {
        let id = extract_segment_after(path, &["reel", "reels", "p", "tv"])
            .unwrap_or_else(|| short_id("ig"));
        ("IG", "Instagram", id)
    } else {
        return Err("仅支持抖音、快手、小红书和 Instagram 链接".to_string());
    };

    Ok((site_code.to_string(), site_label.to_string(), work_id, url))
}

fn extract_segment_after(path: &str, markers: &[&str]) -> Option<String> {
    let segs: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
    for (i, seg) in segs.iter().enumerate() {
        if markers.iter().any(|m| seg.eq_ignore_ascii_case(m)) {
            if let Some(next) = segs.get(i + 1) {
                if !next.is_empty() && next.len() <= 64 {
                    return Some((*next).to_string());
                }
            }
        }
    }
    None
}

/// Escapes a CSV cell with Excel long-ID protection and formula-injection protection.
pub fn format_csv_cell(raw: &str, protect_long_id: bool) -> String {
    let mut v = raw.to_string();
    if protect_long_id && v.len() >= 12 && v.bytes().all(|b| b.is_ascii_digit()) {
        v.insert(0, '\t');
    } else if v.starts_with(['=', '+', '-', '@']) {
        v.insert(0, '\'');
    }
    if v.contains([',', '"', '\n', '\r']) {
        format!("\"{}\"", v.replace('"', "\"\""))
    } else {
        v
    }
}

/// Encodes materials to the exact 40-column UTF-8 BOM CSV format shared with Android BK CUT.
pub fn encode_worktable_csv(records: &[MaterialRecord]) -> Vec<u8> {
    let mut out = String::new();
    out.push('\u{FEFF}');
    out.push_str(
        &WORKTABLE_COLUMNS
            .iter()
            .map(|c| format_csv_cell(c, false))
            .collect::<Vec<_>>()
            .join(","),
    );
    out.push_str("\r\n");
    for rec in records {
        let row = WORKTABLE_KEYS
            .iter()
            .map(|k| {
                let val = rec.fields.get(*k).map(String::as_str).unwrap_or("");
                let long_id = matches!(*k, "id" | "authorId");
                format_csv_cell(val, long_id)
            })
            .collect::<Vec<_>>()
            .join(",");
        out.push_str(&row);
        out.push_str("\r\n");
    }
    out.into_bytes()
}

/// Parses a 40-column WorkTable CSV exported by either Windows or Android BK CUT.
pub fn parse_worktable_csv(raw_text: &str) -> Result<Vec<MaterialRecord>, String> {
    let text = raw_text.trim_start_matches('\u{FEFF}');
    let rows = parse_csv_records(text);
    if rows.is_empty() {
        return Err("CSV 文件为空".to_string());
    }
    let mut col_map: Vec<(usize, &'static str)> = Vec::new();
    for (idx, h) in rows[0].iter().enumerate() {
        let header = h.trim();
        if let Some(pos) = WORKTABLE_COLUMNS.iter().position(|c| *c == header) {
            col_map.push((idx, WORKTABLE_KEYS[pos]));
        } else if let Some(pos) = WORKTABLE_KEYS.iter().position(|k| *k == header) {
            col_map.push((idx, WORKTABLE_KEYS[pos]));
        }
    }
    if col_map.is_empty() {
        return Err("未识别到 BK CUT 作品表列头".to_string());
    }
    let mut out = Vec::new();
    for row in rows.iter().skip(1).take(5000) {
        if row.iter().all(|c| c.trim().is_empty()) {
            continue;
        }
        let mut fields = BTreeMap::new();
        for &(col, key) in &col_map {
            let mut val = row.get(col).map(|s| s.trim()).unwrap_or("").trim_start_matches('\t').to_string();
            if val.len() >= 2 && val.starts_with('\'') && matches!(val.as_bytes()[1], b'=' | b'+' | b'-' | b'@') {
                val.remove(0);
            }
            if !val.is_empty() {
                fields.insert(key.to_string(), val);
            }
        }
        let site_code = match fields.get("site").map(String::as_str).unwrap_or("") {
            "抖音" | "DY" | "dy" => "DY",
            "快手" | "KS" | "ks" => "KS",
            "小红书" | "XHS" | "xhs" => "XHS",
            "Instagram" | "IG" | "ig" => "IG",
            _ => {
                if let Some(url) = fields.get("url") {
                    match parse_material_link(url) {
                        Ok((code, _, _, _)) => match code.as_str() {
                            "DY" => "DY",
                            "KS" => "KS",
                            "XHS" => "XHS",
                            _ => "IG",
                        },
                        Err(_) => "LOCAL",
                    }
                } else {
                    "LOCAL"
                }
            }
        };
        let id = fields
            .get("id")
            .cloned()
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| short_id("csv"));
        let key = format!("{site_code}-{id}");
        out.push(MaterialRecord {
            key,
            site_code: site_code.to_string(),
            local_path: String::new(),
            favorite: false,
            study_draft: String::new(),
            fields,
            updated_at: now_ms(),
        });
    }
    Ok(out)
}

fn parse_csv_records(text: &str) -> Vec<Vec<String>> {
    let mut records = Vec::new();
    let mut cur = Vec::new();
    let mut cell = String::new();
    let mut in_quotes = false;
    let chars: Vec<char> = text.chars().collect();
    let mut i = 0usize;
    while i < chars.len() {
        let ch = chars[i];
        if in_quotes {
            if ch == '"' {
                if i + 1 < chars.len() && chars[i + 1] == '"' {
                    cell.push('"');
                    i += 1;
                } else {
                    in_quotes = false;
                }
            } else {
                cell.push(ch);
            }
        } else {
            match ch {
                '"' => in_quotes = true,
                ',' => cur.push(std::mem::take(&mut cell)),
                '\r' => {
                    if i + 1 < chars.len() && chars[i + 1] == '\n' {
                        i += 1;
                    }
                    cur.push(std::mem::take(&mut cell));
                    records.push(std::mem::take(&mut cur));
                }
                '\n' => {
                    cur.push(std::mem::take(&mut cell));
                    records.push(std::mem::take(&mut cur));
                }
                _ => cell.push(ch),
            }
        }
        i += 1;
    }
    if !cell.is_empty() || !cur.is_empty() {
        cur.push(cell);
        records.push(cur);
    }
    records
}

fn preset_text_style_json(preset: i32, formatted: &str) -> Value {
    match preset {
        1 => json!({
            "content": formatted,
            "fontFamily": "Hanken Grotesk",
            "fontSize": 0.072,
            "fontWeight": 800.0,
            "color": "#FFE169",
            "opacity": 1.0,
            "align": "center",
            "lineHeight": 1.28,
            "tracking": 0.0,
            "maxWidth": 0.86,
            "strokeColor": "#141418",
            "strokeWidth": 0.015,
            "shadow": true,
            "background": "",
            "backgroundPaddingX": 0.0,
            "backgroundPaddingY": 0.0,
            "backgroundRadius": 0.0
        }),
        2 => json!({
            "content": formatted,
            "fontFamily": "Hanken Grotesk",
            "fontSize": 0.060,
            "fontWeight": 600.0,
            "color": "#F5F5F7",
            "opacity": 1.0,
            "align": "center",
            "lineHeight": 1.28,
            "tracking": 0.0,
            "maxWidth": 0.86,
            "strokeColor": "#000000",
            "strokeWidth": 0.0,
            "shadow": false,
            "background": "#181B22BF",
            "backgroundPaddingX": 0.042,
            "backgroundPaddingY": 0.024,
            "backgroundRadius": 0.022
        }),
        3 => json!({
            "content": formatted,
            "fontFamily": "serif",
            "fontSize": 0.062,
            "fontWeight": 500.0,
            "color": "#FAF7F0",
            "opacity": 1.0,
            "align": "center",
            "lineHeight": 1.32,
            "tracking": 0.0,
            "maxWidth": 0.86,
            "strokeColor": "#18181B",
            "strokeWidth": 0.004,
            "shadow": false,
            "background": "#14161A80",
            "backgroundPaddingX": 0.048,
            "backgroundPaddingY": 0.026,
            "backgroundRadius": 0.008
        }),
        _ => json!({
            "content": formatted,
            "fontFamily": "Hanken Grotesk",
            "fontSize": 0.068,
            "fontWeight": 700.0,
            "color": "#FFFFFF",
            "opacity": 1.0,
            "align": "center",
            "lineHeight": 1.28,
            "tracking": 0.0,
            "maxWidth": 0.86,
            "strokeColor": "#000000",
            "strokeWidth": 0.011,
            "shadow": true,
            "background": "",
            "backgroundPaddingX": 0.0,
            "backgroundPaddingY": 0.0,
            "backgroundRadius": 0.0
        }),
    }
}

fn aspect_dimensions(aspect: i32) -> (u32, u32) {
    match aspect {
        1 => (1920, 1080),
        2 => (1080, 1440),
        3 => (1080, 1080),
        _ => (1080, 1920),
    }
}

fn dispatch_json(api: &mut Api, body: Value) -> Result<Value, String> {
    let req: Request = serde_json::from_value(body).map_err(|e| format!("构造引擎命令失败: {e}"))?;
    match api.dispatch(req) {
        Response::Result(result) => serde_json::to_value(result).map_err(|e| e.to_string()),
        Response::Error(error) => Err(error.message),
    }
}

/// Builds a 100% real, editable BK CUT native project on Windows using the shared `concat_api::Api`.
pub fn build_desktop_quickcut_project(
    dirs: AppDirs,
    projects_dir: &Path,
    project_name: &str,
    aspect: i32,
    preset: i32,
    wrap_mode: i32,
    offset_x: f64,
    offset_y: f64,
    media_paths: &[String],
    bgm_path: Option<&str>,
    bgm_volume: f64,
    bgm_fade_out: f64,
    beat_sync: bool,
    copy_line: &str,
) -> Result<String, String> {
    fs::create_dir_all(projects_dir).map_err(|e| format!("无法创建工程目录: {e}"))?;
    let (w, h) = aspect_dimensions(aspect);
    let mut api = Api::with_dirs(dirs, Arc::new(|_| {}));

    let created = dispatch_json(
        &mut api,
        json!({
            "method": "project.create",
            "location": projects_dir.to_string_lossy(),
            "name": project_name,
            "video": { "width": w, "height": h, "rateNum": 30, "rateDen": 1 }
        }),
    )?;
    let path = created
        .get("path")
        .and_then(Value::as_str)
        .ok_or_else(|| "引擎未返回工程路径".to_string())?
        .to_string();

    let mut duration_sec = if beat_sync { 6.0 } else { 5.0 };
    let mut imported_ids = Vec::new();
    for file in media_paths {
        if !Path::new(file).is_file() {
            continue;
        }
        let imported = dispatch_json(
            &mut api,
            json!({ "method": "media.import", "path": path, "file": file }),
        )?;
        if let Some(cid) = imported.get("createdId").and_then(Value::as_str) {
            imported_ids.push(cid.to_string());
        }
    }
    if !imported_ids.is_empty() {
        let added = dispatch_json(
            &mut api,
            json!({
                "method": "edit.apply",
                "path": path,
                "command": {
                    "op": "addClipsInSequence",
                    "mediaIds": imported_ids,
                    "start": 0.0,
                    "trackId": Value::Null,
                    "ripple": false
                }
            }),
        )?;
        if let Some(d) = added.get("duration").and_then(Value::as_f64) {
            if d > 0.5 {
                duration_sec = d;
            }
        }
    }

    if let Some(bgm) = bgm_path.filter(|p| !p.is_empty() && Path::new(p).is_file()) {
        let imp = dispatch_json(
            &mut api,
            json!({ "method": "media.import", "path": path, "file": bgm }),
        )?;
        if let Some(bgm_id) = imp.get("createdId").and_then(Value::as_str) {
            if beat_sync {
                let _ = dispatch_json(
                    &mut api,
                    json!({
                        "method": "edit.apply",
                        "path": path,
                        "command": { "op": "setMediaBeats", "mediaId": bgm_id, "marks": "every" }
                    }),
                );
            }
            let lane = dispatch_json(
                &mut api,
                json!({
                    "method": "edit.apply",
                    "path": path,
                    "command": { "op": "addTrack", "bottom": true }
                }),
            )?;
            if let Some(track_id) = lane.get("createdId").and_then(Value::as_str) {
                let bgm_clip = dispatch_json(
                    &mut api,
                    json!({
                        "method": "edit.apply",
                        "path": path,
                        "command": {
                            "op": "addClip",
                            "mediaId": bgm_id,
                            "trackId": track_id,
                            "start": 0.0,
                            "ripple": false
                        }
                    }),
                )?;
                if let Some(d) = bgm_clip.get("duration").and_then(Value::as_f64) {
                    if d > 0.5 && imported_ids.is_empty() {
                        duration_sec = d.min(180.0);
                    }
                }
                if let Some(clip_id) = bgm_clip.get("createdId").and_then(Value::as_str) {
                    let mut patch = serde_json::Map::new();
                    patch.insert("volume".to_string(), json!(bgm_volume.clamp(0.05, 1.0)));
                    if bgm_fade_out > 0.0 {
                        patch.insert("fadeIn".to_string(), json!(0.3));
                        patch.insert("fadeOut".to_string(), json!(bgm_fade_out.clamp(0.0, 5.0)));
                    }
                    let _ = dispatch_json(
                        &mut api,
                        json!({
                            "method": "edit.apply",
                            "path": path,
                            "command": { "op": "updateClip", "clipId": clip_id, "patch": Value::Object(patch) }
                        }),
                    );
                }
            }
        }
    }

    let formatted = format_quickcut_text(copy_line, wrap_mode);
    if !formatted.is_empty() {
        let style_json = preset_text_style_json(preset, &formatted);
        let added_txt = dispatch_json(
            &mut api,
            json!({
                "method": "edit.apply",
                "path": path,
                "command": {
                    "op": "addTextClip",
                    "trackId": Value::Null,
                    "above": true,
                    "start": 0.0,
                    "duration": duration_sec,
                    "style": style_json
                }
            }),
        )?;
        if let Some(clip_id) = added_txt.get("createdId").and_then(Value::as_str) {
            let _ = dispatch_json(
                &mut api,
                json!({
                    "method": "edit.apply",
                    "path": path,
                    "command": {
                        "op": "setClipTransform",
                        "clipId": clip_id,
                        "scale": 1.0,
                        "offsetX": offset_x.clamp(-0.42, 0.42),
                        "offsetY": offset_y.clamp(-0.42, 0.42),
                        "rotation": 0.0
                    }
                }),
            );
        }
    }

    let _ = dispatch_json(&mut api, json!({ "method": "project.close", "path": path, "save": true }));
    Ok(path)
}

struct DesktopWorkbenchState {
    store_file: PathBuf,
    bgm_dir: PathBuf,
    persisted: PersistedWorkbench,
    selected_media: Vec<String>,
    active_pack_id: Option<String>,
    active_bgm_id: Option<String>,
    selected_mat_key: String,
    site_filter: String,
    offset_x: f64,
    offset_y: f64,
    copy_text: String,
    batch_mode: bool,
}

impl DesktopWorkbenchState {
    fn load(data_dir: &Path) -> Self {
        let root = data_dir.join("bkcut-workbench");
        let bgm_dir = root.join("bgm");
        let _ = fs::create_dir_all(&bgm_dir);
        let store_file = root.join("workbench.json");
        let mut persisted: PersistedWorkbench = fs::read_to_string(&store_file)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        persisted.bgm_tracks = normalize_bgms(persisted.bgm_tracks);
        persisted.copy_packs = normalize_copies(persisted.copy_packs);
        let active_bgm_id = persisted
            .last_bgm_id
            .clone()
            .filter(|id| persisted.bgm_tracks.iter().any(|t| t.id == *id));
        Self {
            store_file,
            bgm_dir,
            persisted,
            selected_media: Vec::new(),
            active_pack_id: None,
            active_bgm_id,
            selected_mat_key: String::new(),
            site_filter: String::new(),
            offset_x: 0.0,
            offset_y: 0.24,
            copy_text: "小店门头改造，这三个坑别踩！".to_string(),
            batch_mode: false,
        }
    }

    fn save(&self) {
        if let Some(parent) = self.store_file.parent() {
            let _ = fs::create_dir_all(parent);
        }
        if let Ok(text) = serde_json::to_string_pretty(&self.persisted) {
            let _ = fs::write(&self.store_file, text);
        }
    }

    fn publish(&self, app: &App) {
        let wb = app.global::<BkCutWorkbench>();
        wb.set_qc_aspect(self.persisted.last_aspect);
        wb.set_qc_preset(self.persisted.last_preset);
        wb.set_qc_wrap(self.persisted.last_wrap);
        wb.set_qc_beat_sync(self.persisted.last_beat_sync);
        wb.set_qc_batch_mode(self.batch_mode);
        wb.set_qc_offset_x(self.offset_x as f32);
        wb.set_qc_offset_y(self.offset_y as f32);
        wb.set_qc_copy_text(SharedString::from(&self.copy_text));
        wb.set_qc_formatted_preview(SharedString::from(format_quickcut_text(
            &self.copy_text,
            self.persisted.last_wrap,
        )));
        wb.set_qc_media_count(self.selected_media.len() as i32);
        wb.set_qc_media_summary(SharedString::from(if self.selected_media.is_empty() {
            "未选（纯透明文字）".to_string()
        } else {
            format!("已选 {} 个素材", self.selected_media.len())
        }));
        let active_pack_lines = self
            .active_pack_id
            .as_ref()
            .and_then(|id| self.persisted.copy_packs.iter().find(|p| p.id == *id))
            .map(|p| p.lines.len() as i32)
            .unwrap_or(0);
        wb.set_qc_active_pack_lines(active_pack_lines);
        let active_bgm_name = self
            .active_bgm_id
            .as_ref()
            .and_then(|id| self.persisted.bgm_tracks.iter().find(|t| t.id == *id))
            .map(|t| t.name.clone())
            .unwrap_or_else(|| "未选".to_string());
        wb.set_qc_active_bgm_name(SharedString::from(active_bgm_name));

        let bgm_items: Vec<WorkbenchBgmItem> = self
            .persisted
            .bgm_tracks
            .iter()
            .map(|t| WorkbenchBgmItem {
                id: SharedString::from(&t.id),
                name: SharedString::from(&t.name),
                path: SharedString::from(&t.path),
                source_label: SharedString::from(&t.source_label),
                pinned: t.pinned,
                favorite: t.favorite,
                active: self.active_bgm_id.as_deref() == Some(t.id.as_str()),
                volume_label: SharedString::from(format!("音量 {}%", (t.default_volume * 100.0).round() as i32)),
                fade_label: SharedString::from(if t.fade_out_sec > 0.0 {
                    format!("淡出 {:.1}s", t.fade_out_sec)
                } else {
                    "无淡出".to_string()
                }),
            })
            .collect();
        wb.set_bgm_tracks(ModelRc::new(VecModel::from(bgm_items)));

        let copy_items: Vec<WorkbenchCopyItem> = self
            .persisted
            .copy_packs
            .iter()
            .map(|p| WorkbenchCopyItem {
                id: SharedString::from(&p.id),
                name: SharedString::from(&p.name),
                preview: SharedString::from(p.lines.first().cloned().unwrap_or_default()),
                line_count: p.lines.len() as i32,
                pinned: p.pinned,
                favorite: p.favorite,
                active: self.active_pack_id.as_deref() == Some(p.id.as_str()),
            })
            .collect();
        wb.set_copy_packs(ModelRc::new(VecModel::from(copy_items)));

        let prof_items: Vec<WorkbenchProfileItem> = self
            .persisted
            .profiles
            .iter()
            .map(|p| {
                let ratio = match p.aspect {
                    1 => "16:9",
                    2 => "3:4",
                    3 => "1:1",
                    _ => "9:16",
                };
                WorkbenchProfileItem {
                    id: SharedString::from(&p.id),
                    name: SharedString::from(&p.name),
                    summary: SharedString::from(format!(
                        "{ratio}{}",
                        if p.beat_sync { " · 踩点" } else { "" }
                    )),
                    pinned: p.pinned,
                }
            })
            .collect();
        wb.set_profiles(ModelRc::new(VecModel::from(prof_items)));

        // Materials
        wb.set_mat_site_filter(SharedString::from(&self.site_filter));
        wb.set_mat_total_count(self.persisted.materials.len() as i32);
        let filtered_mats: Vec<WorkbenchMaterialItem> = self
            .persisted
            .materials
            .iter()
            .filter(|m| {
                if self.site_filter.is_empty() {
                    true
                } else if self.site_filter == "AUDIO" {
                    m.site_code == "LOCAL" || m.fields.get("mediaType").is_some_and(|v| v.contains("音频"))
                } else {
                    m.site_code == self.site_filter
                }
            })
            .map(|m| WorkbenchMaterialItem {
                key: SharedString::from(&m.key),
                title: SharedString::from(m.fields.get("title").cloned().unwrap_or_else(|| m.key.clone())),
                author: SharedString::from(m.fields.get("author").cloned().unwrap_or_else(|| "本机素材".to_string())),
                site_code: SharedString::from(&m.site_code),
                site_label: SharedString::from(m.fields.get("site").cloned().unwrap_or_else(|| m.site_code.clone())),
                url: SharedString::from(m.fields.get("url").cloned().unwrap_or_default()),
                local_path: SharedString::from(&m.local_path),
                media_type: SharedString::from(m.fields.get("mediaType").cloned().unwrap_or_else(|| "视频".to_string())),
                state_label: SharedString::from(if !m.local_path.is_empty() && Path::new(&m.local_path).is_file() {
                    "已落盘".to_string()
                } else {
                    m.fields.get("state").cloned().unwrap_or_else(|| "仅清单".to_string())
                }),
                likes_label: SharedString::from(m.fields.get("likes").cloned().unwrap_or_default()),
                favorite: m.favorite,
                study_draft: SharedString::from(&m.study_draft),
                has_local: !m.local_path.is_empty() && Path::new(&m.local_path).is_file(),
            })
            .collect();
        wb.set_materials(ModelRc::new(VecModel::from(filtered_mats)));

        if let Some(sel) = self.persisted.materials.iter().find(|m| m.key == self.selected_mat_key) {
            wb.set_mat_selected_key(SharedString::from(&sel.key));
            wb.set_mat_selected_title(SharedString::from(
                sel.fields.get("title").cloned().unwrap_or_else(|| sel.key.clone()),
            ));
            wb.set_mat_selected_meta(SharedString::from(format!(
                "{} · {} · {}",
                sel.fields.get("site").cloned().unwrap_or_else(|| sel.site_code.clone()),
                sel.fields.get("author").cloned().unwrap_or_else(|| "未知博主".to_string()),
                sel.fields.get("url").cloned().unwrap_or_else(|| sel.local_path.clone()),
            )));
            wb.set_mat_selected_draft(SharedString::from(&sel.study_draft));
        } else {
            wb.set_mat_selected_key(SharedString::default());
            wb.set_mat_selected_title(SharedString::default());
            wb.set_mat_selected_meta(SharedString::default());
            wb.set_mat_selected_draft(SharedString::default());
        }
    }
}

/// Wires the Windows Desktop BK CUT Workbench global (`BkCutWorkbench`) into the live Slint `App`.
pub fn wire(
    app: &App,
    dirs: AppDirs,
    open_project: Arc<dyn Fn(&str, bool) -> Result<(), String> + Send + Sync>,
) {
    let state = Rc::new(RefCell::new(DesktopWorkbenchState::load(&dirs.data)));
    state.borrow().publish(app);

    let wb = app.global::<BkCutWorkbench>();

    macro_rules! bind_simple {
        ($cb:ident, |$st:ident $(, $arg:ident : $ty:ty)*| $body:block) => {{
            let state = Rc::clone(&state);
            let weak = app.as_weak();
            wb.$cb(move |$($arg: $ty),*| {
                let mut $st = state.borrow_mut();
                $body
                $st.save();
                if let Some(a) = weak.upgrade() {
                    $st.publish(&a);
                }
            });
        }};
    }

    bind_simple!(on_qc_set_aspect, |st, idx: i32| {
        st.persisted.last_aspect = idx.clamp(0, 3);
    });
    bind_simple!(on_qc_set_preset, |st, idx: i32| {
        st.persisted.last_preset = idx.clamp(0, 3);
    });
    bind_simple!(on_qc_set_wrap, |st, idx: i32| {
        st.persisted.last_wrap = idx.clamp(0, 3);
    });
    bind_simple!(on_qc_copy_edited, |st, text: SharedString| {
        st.copy_text = text.to_string();
    });
    bind_simple!(on_qc_offset_changed, |st, x: f32, y: f32| {
        st.offset_x = (x as f64).clamp(-0.42, 0.42);
        st.offset_y = (y as f64).clamp(-0.42, 0.42);
    });
    bind_simple!(on_qc_clear_media, |st| {
        st.selected_media.clear();
    });
    bind_simple!(on_qc_toggle_beat_sync, |st| {
        st.persisted.last_beat_sync = !st.persisted.last_beat_sync;
    });
    bind_simple!(on_qc_toggle_batch_mode, |st| {
        st.batch_mode = !st.batch_mode;
    });
    bind_simple!(on_qc_select_copy_pack, |st, id: SharedString| {
        if let Some(p) = st.persisted.copy_packs.iter().find(|p| p.id == id.as_str()).cloned() {
            st.active_pack_id = Some(p.id);
            if let Some(first) = p.lines.first() {
                st.copy_text = first.clone();
            }
        }
    });
    bind_simple!(on_qc_pin_copy_pack, |st, id: SharedString| {
        st.persisted.copy_packs = toggle_copy_pin(std::mem::take(&mut st.persisted.copy_packs), id.as_str());
    });
    bind_simple!(on_qc_fav_copy_pack, |st, id: SharedString| {
        for p in &mut st.persisted.copy_packs {
            if p.id == id.as_str() {
                p.favorite = !p.favorite;
            }
        }
    });
    bind_simple!(on_qc_move_copy_pack, |st, id: SharedString, delta: i32| {
        st.persisted.copy_packs = move_copy(std::mem::take(&mut st.persisted.copy_packs), id.as_str(), delta);
    });
    bind_simple!(on_qc_delete_copy_pack, |st, id: SharedString| {
        st.persisted.copy_packs.retain(|p| p.id != id.as_str());
        if st.active_pack_id.as_deref() == Some(id.as_str()) {
            st.active_pack_id = None;
        }
    });

    // BGM Library actions
    bind_simple!(on_qc_select_bgm, |st, id: SharedString| {
        st.active_bgm_id = Some(id.to_string());
        st.persisted.last_bgm_id = Some(id.to_string());
    });
    bind_simple!(on_qc_clear_bgm, |st| {
        st.active_bgm_id = None;
        st.persisted.last_bgm_id = None;
    });
    bind_simple!(on_qc_pin_bgm, |st, id: SharedString| {
        st.persisted.bgm_tracks = toggle_bgm_pin(std::mem::take(&mut st.persisted.bgm_tracks), id.as_str());
    });
    bind_simple!(on_qc_fav_bgm, |st, id: SharedString| {
        for t in &mut st.persisted.bgm_tracks {
            if t.id == id.as_str() {
                t.favorite = !t.favorite;
            }
        }
    });
    bind_simple!(on_qc_move_bgm, |st, id: SharedString, delta: i32| {
        st.persisted.bgm_tracks = move_bgm(std::mem::take(&mut st.persisted.bgm_tracks), id.as_str(), delta);
    });
    bind_simple!(on_qc_cycle_bgm_volume, |st, id: SharedString| {
        let steps = [0.20, 0.40, 0.70, 1.00];
        for t in &mut st.persisted.bgm_tracks {
            if t.id == id.as_str() {
                t.default_volume = steps
                    .iter()
                    .copied()
                    .find(|&v| v > t.default_volume + 0.05)
                    .unwrap_or(steps[0]);
            }
        }
    });
    bind_simple!(on_qc_toggle_bgm_fade, |st, id: SharedString| {
        for t in &mut st.persisted.bgm_tracks {
            if t.id == id.as_str() {
                t.fade_out_sec = if t.fade_out_sec > 0.0 { 0.0 } else { 1.5 };
            }
        }
    });
    bind_simple!(on_qc_delete_bgm, |st, id: SharedString| {
        if let Some(pos) = st.persisted.bgm_tracks.iter().position(|t| t.id == id.as_str()) {
            let removed = st.persisted.bgm_tracks.remove(pos);
            if Path::new(&removed.path).starts_with(&st.bgm_dir) {
                let _ = fs::remove_file(&removed.path);
            }
        }
        if st.active_bgm_id.as_deref() == Some(id.as_str()) {
            st.active_bgm_id = None;
            st.persisted.last_bgm_id = None;
        }
    });

    // Quick Cut Saved Setups
    bind_simple!(on_qc_save_profile, |st, raw_name: SharedString| {
        let name = if raw_name.trim().is_empty() {
            format!("常用配置 {}", st.persisted.profiles.len() + 1)
        } else {
            raw_name.trim().to_string()
        };
        let prof = QuickCutProfile {
            id: short_id("prof"),
            name,
            aspect: st.persisted.last_aspect,
            preset: st.persisted.last_preset,
            wrap: st.persisted.last_wrap,
            offset_x: st.offset_x,
            offset_y: st.offset_y,
            bgm_id: st.active_bgm_id.clone(),
            beat_sync: st.persisted.last_beat_sync,
            pinned: false,
            created_at: now_ms(),
        };
        st.persisted.profiles.insert(0, prof);
        st.persisted.profiles.truncate(20);
    });
    bind_simple!(on_qc_apply_profile, |st, id: SharedString| {
        if let Some(p) = st.persisted.profiles.iter().find(|p| p.id == id.as_str()).cloned() {
            st.persisted.last_aspect = p.aspect;
            st.persisted.last_preset = p.preset;
            st.persisted.last_wrap = p.wrap;
            st.offset_x = p.offset_x;
            st.offset_y = p.offset_y;
            st.active_bgm_id = p.bgm_id.clone();
            st.persisted.last_bgm_id = p.bgm_id;
            st.persisted.last_beat_sync = p.beat_sync;
        }
    });
    bind_simple!(on_qc_pin_profile, |st, id: SharedString| {
        for p in &mut st.persisted.profiles {
            if p.id == id.as_str() {
                p.pinned = !p.pinned;
            }
        }
        st.persisted
            .profiles
            .sort_by(|a, b| b.pinned.cmp(&a.pinned).then(b.created_at.cmp(&a.created_at)));
    });
    bind_simple!(on_qc_delete_profile, |st, id: SharedString| {
        st.persisted.profiles.retain(|p| p.id != id.as_str());
    });

    // File pickers (media, copy .txt, BGM audio)
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_qc_pick_media(move || {
            let files = rfd::FileDialog::new()
                .add_filter("视频与图片", &["mp4", "mov", "mkv", "webm", "png", "jpg", "jpeg", "webp"])
                .pick_files();
            if let Some(list) = files {
                let mut st = state.borrow_mut();
                for f in list {
                    let s = f.to_string_lossy().into_owned();
                    if !st.selected_media.contains(&s) {
                        st.selected_media.push(s);
                    }
                }
                if let Some(a) = weak.upgrade() {
                    st.publish(&a);
                }
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_qc_import_copy_txt(move || {
            let Some(file) = rfd::FileDialog::new()
                .add_filter("文案或图片", &["txt", "md", "srt", "png", "jpg", "webp"])
                .pick_file()
            else {
                return;
            };
            let name = file
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("文案.txt")
                .to_string();
            let bytes = match fs::read(&file) {
                Ok(b) => b,
                Err(e) => {
                    if let Some(a) = weak.upgrade() {
                        a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(format!("读取失败: {e}")));
                    }
                    return;
                }
            };
            let mut st = state.borrow_mut();
            let notice = match parse_copy_bytes(&bytes) {
                CopyParseResult::TextPack { lines, charset } => {
                    let count = lines.len();
                    let first = lines[0].clone();
                    let pack = CopyPack {
                        id: short_id("cp"),
                        name: name.clone(),
                        lines,
                        pinned: false,
                        favorite: false,
                        sort_order: -1,
                        created_at: now_ms(),
                    };
                    st.active_pack_id = Some(pack.id.clone());
                    st.copy_text = first;
                    st.persisted.copy_packs.retain(|p| p.name != name);
                    st.persisted.copy_packs.insert(0, pack);
                    st.persisted.copy_packs = normalize_copies(std::mem::take(&mut st.persisted.copy_packs));
                    st.save();
                    format!("已导入 {name}（{count} 条 · {charset}）")
                }
                CopyParseResult::ImageMedia(kind) => {
                    let s = file.to_string_lossy().into_owned();
                    if !st.selected_media.contains(&s) {
                        st.selected_media.push(s);
                    }
                    format!("已识别为 {kind} 图片，已自动加入透明叠加素材（未按文本乱码解析）")
                }
                CopyParseResult::BinaryRejected(reason) => format!("已拦截非文本文件：{reason}"),
            };
            if let Some(a) = weak.upgrade() {
                st.publish(&a);
                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_qc_import_bgm(move || {
            let Some(file) = rfd::FileDialog::new()
                .add_filter("音频文件", &["mp3", "m4a", "wav", "flac", "aac", "ogg"])
                .pick_file()
            else {
                return;
            };
            let mut st = state.borrow_mut();
            let display = file
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("BGM")
                .to_string();
            let ext = file.extension().and_then(|s| s.to_str()).unwrap_or("m4a");
            let dest = st.bgm_dir.join(format!("{}-{}.{ext}", now_ms(), display.replace(['\\', '/', ':', '*', '?', '"', '<', '>', '|'], "_")));
            if fs::copy(&file, &dest).is_ok() {
                let id = short_id("bgm");
                let track = BgmTrack {
                    id: id.clone(),
                    name: display.clone(),
                    path: dest.to_string_lossy().into_owned(),
                    source_label: "本地导入".to_string(),
                    pinned: false,
                    favorite: false,
                    sort_order: -1,
                    created_at: now_ms(),
                    default_volume: 0.25,
                    fade_out_sec: 1.5,
                };
                st.persisted.bgm_tracks.insert(0, track);
                st.persisted.bgm_tracks = normalize_bgms(std::mem::take(&mut st.persisted.bgm_tracks));
                st.active_bgm_id = Some(id.clone());
                st.persisted.last_bgm_id = Some(id);
                st.save();
                if let Some(a) = weak.upgrade() {
                    st.publish(&a);
                    a.global::<BkCutWorkbench>()
                        .set_status_notice(SharedString::from(format!("已导入常用 BGM：{display}")));
                }
            }
        });
    }

    // Generate real native project (single or batch) and open in Editor!
    {
        let state = Rc::clone(&state);
        let dirs_qc = dirs.clone();
        let open_qc = Arc::clone(&open_project);
        let weak = app.as_weak();
        wb.on_qc_generate(move |open_assistant: bool| {
            let st = state.borrow();
            let dirs = dirs_qc.clone();
            let projects_dir = dirs::document_dir()
                .map(|d| d.join("BK CUT").join("Projects"))
                .unwrap_or_else(|| dirs.data.join("Projects"));
            let aspect = st.persisted.last_aspect;
            let preset = st.persisted.last_preset;
            let wrap = st.persisted.last_wrap;
            let offset_x = st.offset_x;
            let offset_y = st.offset_y;
            let media = st.selected_media.clone();
            let beat_sync = st.persisted.last_beat_sync;
            let active_bgm = st
                .active_bgm_id
                .as_ref()
                .and_then(|id| st.persisted.bgm_tracks.iter().find(|t| t.id == *id))
                .cloned();
            let bgm_path = active_bgm.as_ref().map(|b| b.path.clone());
            let bgm_vol = active_bgm.as_ref().map(|b| b.default_volume).unwrap_or(0.25);
            let bgm_fade = active_bgm.as_ref().map(|b| b.fade_out_sec).unwrap_or(1.5);
            let copy_line = st.copy_text.clone();
            let batch_lines: Option<Vec<String>> = if st.batch_mode && !open_assistant {
                st.active_pack_id
                    .as_ref()
                    .and_then(|id| st.persisted.copy_packs.iter().find(|p| p.id == *id))
                    .filter(|p| p.lines.len() > 1)
                    .map(|p| p.lines.clone())
            } else {
                None
            };
            drop(st);

            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>().set_busy(true);
                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from("正在生成真实时间轴工程…"));
            }

            let weak_done = weak.clone();
            let open_done = Arc::clone(&open_qc);
            std::thread::spawn(move || {
                let stamp = now_ms() % 100_000;
                let res: Result<(Vec<String>, bool), String> = (|| {
                    if let Some(lines) = batch_lines {
                        let mut created = Vec::new();
                        for (idx, line) in lines.iter().enumerate() {
                            let slice: Vec<String> = if media.is_empty() {
                                Vec::new()
                            } else {
                                (0..media.len()).map(|k| media[(idx + k) % media.len()].clone()).collect()
                            };
                            let name = format!("快剪批量-{}-{stamp}", idx + 1);
                            let p = build_desktop_quickcut_project(
                                dirs.clone(),
                                &projects_dir,
                                &name,
                                aspect,
                                preset,
                                wrap,
                                offset_x,
                                offset_y,
                                &slice,
                                bgm_path.as_deref(),
                                bgm_vol,
                                bgm_fade,
                                beat_sync,
                                line,
                            )?;
                            created.push(p);
                        }
                        Ok((created, true))
                    } else {
                        let name = format!("快剪-{stamp}");
                        let p = build_desktop_quickcut_project(
                            dirs,
                            &projects_dir,
                            &name,
                            aspect,
                            preset,
                            wrap,
                            offset_x,
                            offset_y,
                            &media,
                            bgm_path.as_deref(),
                            bgm_vol,
                            bgm_fade,
                            beat_sync,
                            &copy_line,
                        )?;
                        Ok((vec![p], false))
                    }
                })();

                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(a) = weak_done.upgrade() {
                        a.global::<BkCutWorkbench>().set_busy(false);
                        match res {
                            Ok((paths, is_batch)) => {
                                if is_batch {
                                    a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(format!(
                                        "已批量生成 {} 个真实工程，切换到「项目」即可打开",
                                        paths.len()
                                    )));
                                    a.global::<BkCutWorkbench>().set_active_section(0);
                                } else if let Some(first) = paths.first() {
                                    if let Err(err) = open_done(first, open_assistant) {
                                        a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(err));
                                    }
                                }
                            }
                            Err(err) => {
                                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(err));
                            }
                        }
                    }
                });
            });
        });
    }

    // ── Material Library callbacks ──
    bind_simple!(on_mat_set_filter, |st, code: SharedString| {
        st.site_filter = code.to_string();
    });
    bind_simple!(on_mat_select, |st, key: SharedString| {
        st.selected_mat_key = key.to_string();
    });
    bind_simple!(on_mat_toggle_fav, |st, key: SharedString| {
        for m in &mut st.persisted.materials {
            if m.key == key.as_str() {
                m.favorite = !m.favorite;
            }
        }
    });
    bind_simple!(on_mat_save_draft, |st, key: SharedString, draft: SharedString| {
        for m in &mut st.persisted.materials {
            if m.key == key.as_str() {
                m.study_draft = draft.to_string();
                m.updated_at = now_ms();
            }
        }
    });
    bind_simple!(on_mat_delete, |st, key: SharedString| {
        st.persisted.materials.retain(|m| m.key != key.as_str());
        if st.selected_mat_key == key.as_str() {
            st.selected_mat_key.clear();
        }
    });

    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_submit_link(move |raw: SharedString| {
            let mut st = state.borrow_mut();
            let notice = match parse_material_link(raw.as_str()) {
                Ok((code, label, id, url)) => {
                    let key = format!("{code}-{id}");
                    if !st.persisted.materials.iter().any(|m| m.key == key) {
                        let mut fields = BTreeMap::new();
                        fields.insert("title".to_string(), format!("{label}作品 {id}"));
                        fields.insert("author".to_string(), "待补拉".to_string());
                        fields.insert("site".to_string(), label.clone());
                        fields.insert("id".to_string(), id);
                        fields.insert("url".to_string(), url);
                        fields.insert("state".to_string(), "已收录链接".to_string());
                        fields.insert("mediaType".to_string(), "视频".to_string());
                        fields.insert("observed".to_string(), now_ms().to_string());
                        st.persisted.materials.insert(
                            0,
                            MaterialRecord {
                                key: key.clone(),
                                site_code: code,
                                local_path: String::new(),
                                favorite: false,
                                study_draft: String::new(),
                                fields,
                                updated_at: now_ms(),
                            },
                        );
                    }
                    st.selected_mat_key = key;
                    st.save();
                    format!("已收录 {label} 链接至 40 列作品表")
                }
                Err(msg) => msg,
            };
            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>().set_mat_link_input(SharedString::default());
                st.publish(&a);
                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_import_local(move || {
            let Some(files) = rfd::FileDialog::new()
                .add_filter("媒体素材", &["mp4", "mov", "mkv", "webm", "m4a", "mp3", "wav", "png", "jpg", "webp"])
                .pick_files()
            else {
                return;
            };
            let mut st = state.borrow_mut();
            let mut added = 0usize;
            for f in files {
                let path = f.to_string_lossy().into_owned();
                if st.persisted.materials.iter().any(|m| m.local_path == path) {
                    continue;
                }
                let title = f.file_stem().and_then(|s| s.to_str()).unwrap_or("本地素材").to_string();
                let ext = f.extension().and_then(|s| s.to_str()).unwrap_or("").to_ascii_lowercase();
                let media_type = match ext.as_str() {
                    "m4a" | "mp3" | "wav" | "flac" | "aac" => "音频",
                    "png" | "jpg" | "jpeg" | "webp" => "图片",
                    _ => "视频",
                };
                let id = short_id("loc");
                let key = format!("LOCAL-{id}");
                let mut fields = BTreeMap::new();
                fields.insert("title".to_string(), title);
                fields.insert("author".to_string(), "本机导入".to_string());
                fields.insert("site".to_string(), "本地".to_string());
                fields.insert("id".to_string(), id);
                fields.insert("state".to_string(), "已下载".to_string());
                fields.insert("mediaType".to_string(), media_type.to_string());
                if let Ok(meta) = fs::metadata(&f) {
                    fields.insert("bytes".to_string(), meta.len().to_string());
                }
                st.persisted.materials.insert(
                    0,
                    MaterialRecord {
                        key: key.clone(),
                        site_code: "LOCAL".to_string(),
                        local_path: path,
                        favorite: false,
                        study_draft: String::new(),
                        fields,
                        updated_at: now_ms(),
                    },
                );
                st.selected_mat_key = key;
                added += 1;
            }
            st.save();
            if let Some(a) = weak.upgrade() {
                st.publish(&a);
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from(format!("已导入 {added} 条本地素材")));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_import_csv(move || {
            let Some(file) = rfd::FileDialog::new().add_filter("BK CUT 作品表 CSV", &["csv"]).pick_file() else {
                return;
            };
            let notice = match fs::read_to_string(&file).map_err(|e| e.to_string()).and_then(|t| parse_worktable_csv(&t)) {
                Ok(records) => {
                    let mut st = state.borrow_mut();
                    let mut added = 0usize;
                    for rec in records {
                        if !st.persisted.materials.iter().any(|m| m.key == rec.key) {
                            st.persisted.materials.push(rec);
                            added += 1;
                        }
                    }
                    st.save();
                    if let Some(a) = weak.upgrade() {
                        st.publish(&a);
                    }
                    format!("已合并导入 {added} 条作品记录（兼容 Android 导出表）")
                }
                Err(e) => format!("导入失败：{e}"),
            };
            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_export_csv(move || {
            let default_name = format!("BK-CUT-作品表-{}.csv", now_ms() % 1_000_000);
            let Some(dest) = rfd::FileDialog::new()
                .set_file_name(&default_name)
                .add_filter("CSV 表格", &["csv"])
                .save_file()
            else {
                return;
            };
            let bytes = encode_worktable_csv(&state.borrow().persisted.materials);
            let notice = match fs::write(&dest, bytes) {
                Ok(()) => {
                    let _ = opener::reveal(&dest);
                    format!("已导出 40 列作品表至 {}", dest.to_string_lossy())
                }
                Err(e) => format!("导出失败：{e}"),
            };
            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_send_quickcut(move |key: SharedString| {
            let mut st = state.borrow_mut();
            if let Some(item) = st.persisted.materials.iter().find(|m| m.key == key.as_str()).cloned() {
                if !item.local_path.is_empty() && Path::new(&item.local_path).is_file() {
                    if !st.selected_media.contains(&item.local_path) {
                        st.selected_media.push(item.local_path);
                    }
                }
                if !item.study_draft.trim().is_empty() {
                    st.copy_text = item.study_draft;
                } else if let Some(t) = item.fields.get("title") {
                    st.copy_text = t.clone();
                }
                if let Some(a) = weak.upgrade() {
                    st.publish(&a);
                    a.global::<BkCutWorkbench>().set_active_section(1);
                }
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_save_audio_to_bgm(move |key: SharedString| {
            let mut st = state.borrow_mut();
            let notice = if let Some(item) = st.persisted.materials.iter().find(|m| m.key == key.as_str()).cloned() {
                if !item.local_path.is_empty() && Path::new(&item.local_path).is_file() {
                    let title = item.fields.get("title").cloned().unwrap_or_else(|| item.key.clone());
                    let id = short_id("bgm");
                    let track = BgmTrack {
                        id: id.clone(),
                        name: title.clone(),
                        path: item.local_path,
                        source_label: "素材库音频".to_string(),
                        pinned: false,
                        favorite: false,
                        sort_order: -1,
                        created_at: now_ms(),
                        default_volume: 0.25,
                        fade_out_sec: 1.5,
                    };
                    st.persisted.bgm_tracks.insert(0, track);
                    st.persisted.bgm_tracks = normalize_bgms(std::mem::take(&mut st.persisted.bgm_tracks));
                    st.active_bgm_id = Some(id.clone());
                    st.persisted.last_bgm_id = Some(id);
                    st.save();
                    format!("已将「{title}」存入常用 BGM")
                } else {
                    "当前条目暂无本地音频文件".to_string()
                }
            } else {
                "未找到所选素材".to_string()
            };
            if let Some(a) = weak.upgrade() {
                st.publish(&a);
                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        wb.on_mat_reveal(move |key: SharedString| {
            let st = state.borrow();
            if let Some(item) = st.persisted.materials.iter().find(|m| m.key == key.as_str()) {
                if !item.local_path.is_empty() && Path::new(&item.local_path).exists() {
                    let _ = opener::reveal(&item.local_path);
                } else {
                    let _ = opener::reveal(&st.store_file);
                }
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let dirs_mat = dirs.clone();
        let open_mat = Arc::clone(&open_project);
        let weak = app.as_weak();
        wb.on_mat_one_tap_edit(move |key: SharedString| {
            let item = state
                .borrow()
                .persisted
                .materials
                .iter()
                .find(|m| m.key == key.as_str())
                .cloned();
            let Some(item) = item else { return };
            let dirs = dirs_mat.clone();
            let projects_dir = dirs::document_dir()
                .map(|d| d.join("BK CUT").join("Projects"))
                .unwrap_or_else(|| dirs.data.join("Projects"));
            let media = if !item.local_path.is_empty() && Path::new(&item.local_path).is_file() {
                vec![item.local_path]
            } else {
                Vec::new()
            };
            let title = format!("素材剪辑-{}", now_ms() % 100_000);
            let copy = item.study_draft;
            let weak_done = weak.clone();
            let open_done = Arc::clone(&open_mat);
            std::thread::spawn(move || {
                let res = build_desktop_quickcut_project(
                    dirs,
                    &projects_dir,
                    &title,
                    0,
                    0,
                    0,
                    0.0,
                    0.24,
                    &media,
                    None,
                    0.25,
                    1.5,
                    false,
                    &copy,
                );
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(a) = weak_done.upgrade() {
                        match res {
                            Ok(path) => {
                                if let Err(err) = open_done(&path, false) {
                                    a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(err));
                                }
                            }
                            Err(err) => {
                                a.global::<BkCutWorkbench>().set_status_notice(SharedString::from(err));
                            }
                        }
                    }
                });
            });
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn copy_parser_handles_utf8_png_and_binary() {
        let numbered = "\u{FEFF}1. 第一条开场\n2、第二条观点\n3) 第三条结尾\n";
        let CopyParseResult::TextPack { lines, charset } = parse_copy_bytes(numbered.as_bytes()) else {
            panic!("expected TextPack");
        };
        assert_eq!(charset, "UTF-8");
        assert_eq!(lines, vec!["第一条开场", "第二条观点", "第三条结尾"]);

        let png = [0x89u8, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
        assert_eq!(parse_copy_bytes(&png), CopyParseResult::ImageMedia("png"));
        assert!(matches!(parse_copy_bytes(b"PK\x03\x04\x00\x00"), CopyParseResult::BinaryRejected(_)));
        assert!(matches!(parse_copy_bytes(b"ab\x00cd"), CopyParseResult::BinaryRejected(_)));
    }

    #[test]
    fn wrap_never_starts_line_with_forbidden_punctuation() {
        let sample = "每天拍一条短视频，其实最重要的不是设备多贵，而是持续输出！记住这句话。";
        let out = wrap_prevent_line_start(sample, 16);
        for line in out.lines() {
            let first = line.chars().next().expect("non-empty line");
            assert!(!is_forbidden_line_start(first), "line started with forbidden char: {line}");
        }
    }

    #[test]
    fn bgm_and_copy_pin_and_reorder_stay_in_group() {
        let tracks = vec![
            BgmTrack {
                id: "a".into(),
                name: "A".into(),
                path: "/a".into(),
                source_label: "本地".into(),
                pinned: false,
                favorite: false,
                sort_order: 0,
                created_at: 1,
                default_volume: 0.25,
                fade_out_sec: 1.5,
            },
            BgmTrack {
                id: "b".into(),
                name: "B".into(),
                path: "/b".into(),
                source_label: "本地".into(),
                pinned: false,
                favorite: true,
                sort_order: 1,
                created_at: 2,
                default_volume: 0.25,
                fade_out_sec: 1.5,
            },
            BgmTrack {
                id: "c".into(),
                name: "C".into(),
                path: "/c".into(),
                source_label: "本地".into(),
                pinned: false,
                favorite: false,
                sort_order: 2,
                created_at: 3,
                default_volume: 0.25,
                fade_out_sec: 1.5,
            },
        ];
        let t1 = toggle_bgm_pin(tracks, "c");
        assert_eq!(t1[0].id, "c");
        let t2 = toggle_bgm_pin(t1, "b");
        assert_eq!(t2[0].id, "b");
        assert_eq!(t2[1].id, "c");
        let t3 = move_bgm(t2, "b", 1);
        assert_eq!(t3[0].id, "c");
        assert_eq!(t3[1].id, "b");
        let t4 = move_bgm(t3, "a", -1);
        assert_eq!(t4[2].id, "a");
    }

    #[test]
    fn worktable_csv_roundtrip_and_formula_defense() {
        assert_eq!(WORKTABLE_COLUMNS.len(), 40);
        assert_eq!(WORKTABLE_KEYS.len(), 40);
        let mut fields = BTreeMap::new();
        fields.insert("title".into(), "=cmd|' /C calc'!A0".into());
        fields.insert("site".into(), "抖音".into());
        fields.insert("id".into(), "7312345678901234567".into());
        fields.insert("url".into(), "https://www.douyin.com/video/7312345678901234567".into());
        let rec = MaterialRecord {
            key: "DY-7312345678901234567".into(),
            site_code: "DY".into(),
            local_path: String::new(),
            favorite: false,
            study_draft: "private".into(),
            fields,
            updated_at: 1,
        };
        let csv_bytes = encode_worktable_csv(&[rec]);
        let csv_str = String::from_utf8(csv_bytes).unwrap();
        assert!(csv_str.contains("'=cmd"));
        assert!(csv_str.contains("\t7312345678901234567"));
        assert!(!csv_str.contains("private"));
        let parsed = parse_worktable_csv(&csv_str).unwrap();
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].key, "DY-7312345678901234567");
        assert_eq!(parsed[0].fields.get("title").map(String::as_str), Some("=cmd|' /C calc'!A0"));
    }

    #[test]
    fn material_link_enforces_four_platform_allowlist() {
        let (code, _, id, _) = parse_material_link("复制 https://www.douyin.com/video/7312345678901234567").unwrap();
        assert_eq!(code, "DY");
        assert_eq!(id, "7312345678901234567");
        assert!(parse_material_link("https://evil.example/video/123").is_err());
        assert!(parse_material_link("https://user:pass@www.douyin.com/video/123").is_err());
    }
}
