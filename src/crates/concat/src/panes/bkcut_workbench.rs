// SPDX-License-Identifier: AGPL-3.0-or-later

//! Windows desktop BK CUT Workbench (Option A): Quick Cut (4 transparent text styles,
//! batch `人设.txt` copy packs with pin/favorite/sort, reusable BGM library with
//! pin/favorite/sort/volume/fade-out, saved Quick Cut setups) and Material Library
//! (4-platform HTTPS allowlist, 40-column WorkTable CSV import/export, local media & study drafts).
//!
//! All real projects are created through `concat_api::Api` so Windows and Android produce
//! bit-for-bit compatible native Concat project folders.

#[cfg(any(test, target_os = "windows"))]
pub(crate) mod bridge;
mod download;
mod fetch_links;
#[cfg(target_os = "windows")]
mod material_browser;
mod storage;
mod sync_meta;
#[cfg(target_os = "windows")]
mod win_guard;
#[cfg(not(any(test, target_os = "windows")))]
mod bridge {
    pub(super) fn leased(_: &std::path::Path) -> bool {
        false
    }
    pub(super) fn refresh(_: &std::path::Path, _: &super::PersistedWorkbench) {}
}

use std::cell::RefCell;
use std::collections::BTreeMap;
use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

mod analysis;
mod catalog;
pub(crate) mod cloud_library;
mod material_tools;
mod quick;
mod tasks;

// Read the saved document after the ordinary editor releases it, including
// changes to the display name and frame size made through Project Settings.
pub(crate) fn refresh_quick_card(path: String) {
    crate::host::on_ui(move |_, app, _| {
        DESKTOP_WB_STATE.with(|slot| {
            let slot = slot.borrow();
            let Some(state) = slot.as_ref() else { return };
            let mut state = state.borrow_mut();
            if !state
                .persisted
                .quick_projects
                .iter()
                .any(|row| quick::same_project(&row.path, &path))
            {
                return;
            }
            if state.persisted.quick_action(&path, "save").is_ok() {
                if let Err(e) = state.save() {
                    app.global::<BkCutWorkbench>()
                        .set_status_notice(e.to_string().into());
                }
                state.publish(app);
            }
        });
    });
}
use concat_api::{Api, AppDirs, Reply, Request, Response};
pub(crate) use quick::fonts as install_quick_fonts;
pub(crate) use quick::picker_file_available;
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
#[serde(deny_unknown_fields)]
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
#[serde(deny_unknown_fields)]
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
#[serde(deny_unknown_fields)]
pub struct QuickCutProfile {
    /// Stable short id.
    pub id: String,
    /// User-chosen name.
    pub name: String,
    /// Aspect index (0=9:16, 1=16:9, 2=3:4, 3=1:1, 4=Custom).
    pub aspect: i32,
    /// Custom width when `aspect == 4`.
    #[serde(default = "default_custom_w")]
    pub custom_w: u32,
    /// Custom height when `aspect == 4`.
    #[serde(default = "default_custom_h")]
    pub custom_h: u32,
    /// Preset index (0..=3).
    pub preset: i32,
    /// Wrap mode (0..=3).
    pub wrap: i32,
    /// Font size share of frame height.
    #[serde(default = "default_font_size")]
    pub font_size: f64,
    /// Line height multiplier.
    #[serde(default = "default_line_height")]
    pub line_height: f64,
    /// Alignment (0=left, 1=center, 2=right).
    #[serde(default = "default_align")]
    pub align: i32,
    /// Stroke width share.
    #[serde(default = "default_stroke_width")]
    pub stroke_width: f64,
    /// Drop shadow enabled.
    #[serde(default = "default_true")]
    pub shadow: bool,
    /// Plate/card background enabled.
    #[serde(default)]
    pub plate_enabled: bool,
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

fn default_custom_w() -> u32 {
    1080
}
fn default_custom_h() -> u32 {
    1920
}
fn default_font_size() -> f64 {
    0.068
}
fn default_line_height() -> f64 {
    1.28
}
fn default_align() -> i32 {
    1
}
fn default_stroke_width() -> f64 {
    0.011
}

/// Complete Quick Cut typography & canvas parameters passed into project generation.
#[derive(Clone, Debug)]
pub struct QuickCutStyleParams {
    /// Preset index (0=White Stroke, 1=Warm Yellow, 2=Frosted Card, 3=Art Frame).
    pub preset: i32,
    /// Wrap mode (0=Auto, 1=Punctuation, 2=Fixed, 3=Manual).
    pub wrap_mode: i32,
    /// Cap height share of frame height (`0.025..=0.22`).
    pub font_size: f64,
    /// Line height multiplier (`0.8..=2.5`).
    pub line_height: f64,
    /// Alignment (`0=left`, `1=center`, `2=right`).
    pub align: i32,
    /// Outline stroke thickness (`0.0..=0.04`).
    pub stroke_width: f64,
    /// Drop shadow enabled.
    pub shadow: bool,
    /// Card/plate background enabled (false => 100% transparent).
    pub plate_enabled: bool,
    /// Normalized horizontal offset (`-0.42..=0.42`).
    pub offset_x: f64,
    /// Normalized vertical offset (`-0.42..=0.42`).
    pub offset_y: f64,
}

impl QuickCutStyleParams {
    /// Default parameters for one of the 4 built-in transparent text presets.
    pub fn for_preset(preset: i32) -> Self {
        match preset {
            1 => Self {
                preset: 1,
                wrap_mode: 1,
                font_size: 0.072,
                line_height: 1.28,
                align: 1,
                stroke_width: 0.015,
                shadow: true,
                plate_enabled: false,
                offset_x: 0.0,
                offset_y: 0.24,
            },
            2 => Self {
                preset: 2,
                wrap_mode: 0,
                font_size: 0.060,
                line_height: 1.28,
                align: 1,
                stroke_width: 0.0,
                shadow: false,
                plate_enabled: true,
                offset_x: 0.0,
                offset_y: 0.24,
            },
            3 => Self {
                preset: 3,
                wrap_mode: 1,
                font_size: 0.062,
                line_height: 1.32,
                align: 1,
                stroke_width: 0.004,
                shadow: false,
                plate_enabled: true,
                offset_x: 0.0,
                offset_y: 0.24,
            },
            _ => Self {
                preset: 0,
                wrap_mode: 0,
                font_size: 0.068,
                line_height: 1.28,
                align: 1,
                stroke_width: 0.011,
                shadow: true,
                plate_enabled: false,
                offset_x: 0.0,
                offset_y: 0.24,
            },
        }
    }
}

/// One material entry in the desktop 40-column WorkTable.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MaterialRecord {
    /// Deduplication key (`DY-...`, `KS-...`, `XHS-...`, `IG-...`, or `LOCAL-...`).
    pub key: String,
    /// Platform code (`DY`, `KS`, `XHS`, `IG`, `LOCAL`).
    pub site_code: String,
    /// Local media path if present on disk.
    #[serde(default)]
    pub local_path: String,
    /// Remaining files of an ordered multi-page work, excluded from exported lists.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub album_tail: Vec<String>,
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
#[serde(deny_unknown_fields)]
struct PersistedWorkbench {
    #[serde(default)]
    schema_version: u32,
    #[serde(default)]
    minimum_writer: u32,
    #[serde(default)]
    quick_projects: Vec<quick::Entry>,
    #[serde(default)]
    quick_initialized: bool,
    #[serde(default)]
    quick_seven_initialized: bool,
    #[serde(default)]
    quick_names_updated: bool,
    bgm_tracks: Vec<BgmTrack>,
    copy_packs: Vec<CopyPack>,
    profiles: Vec<QuickCutProfile>,
    materials: Vec<MaterialRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    trash: Vec<MaterialRecord>,
    #[serde(default, skip_serializing_if = "std::collections::BTreeSet::is_empty")]
    catalog_cleanup: std::collections::BTreeSet<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    download_queue: Vec<String>,
    #[serde(default)]
    tasks: tasks::Book,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    download_ticket: Option<String>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    download_holds: BTreeMap<String, u64>,
    #[serde(default, skip_serializing_if = "std::collections::BTreeSet::is_empty")]
    download_failed: std::collections::BTreeSet<String>,
    #[serde(default)]
    last_aspect: i32,
    #[serde(default = "default_custom_w")]
    last_custom_w: u32,
    #[serde(default = "default_custom_h")]
    last_custom_h: u32,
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
    pinned.sort_by(|a, b| {
        a.sort_order
            .cmp(&b.sort_order)
            .then(b.created_at.cmp(&a.created_at))
    });
    normal.sort_by(|a, b| {
        a.sort_order
            .cmp(&b.sort_order)
            .then(b.created_at.cmp(&a.created_at))
    });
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
    let mut group: Vec<BgmTrack> = norm
        .iter()
        .filter(|t| t.pinned == target_pinned)
        .cloned()
        .collect();
    let other: Vec<BgmTrack> = norm
        .into_iter()
        .filter(|t| t.pinned != target_pinned)
        .collect();
    let Some(idx) = group.iter().position(|t| t.id == id) else {
        return other;
    };
    let dst =
        (idx as isize + delta as isize).clamp(0, group.len().saturating_sub(1) as isize) as usize;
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
    pinned.sort_by(|a, b| {
        a.sort_order
            .cmp(&b.sort_order)
            .then(b.created_at.cmp(&a.created_at))
    });
    normal.sort_by(|a, b| {
        a.sort_order
            .cmp(&b.sort_order)
            .then(b.created_at.cmp(&a.created_at))
    });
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
    let mut group: Vec<CopyPack> = norm
        .iter()
        .filter(|p| p.pinned == target_pinned)
        .cloned()
        .collect();
    let other: Vec<CopyPack> = norm
        .into_iter()
        .filter(|p| p.pinned != target_pinned)
        .collect();
    let Some(idx) = group.iter().position(|p| p.id == id) else {
        return other;
    };
    let dst =
        (idx as isize + delta as isize).clamp(0, group.len().saturating_sub(1) as isize) as usize;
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
        '，' | '。'
            | '！'
            | '？'
            | '；'
            | '：'
            | '、'
            | '）'
            | '】'
            | '》'
            | '」'
            | '』'
            | '”'
            | '’'
            | '…'
            | '—'
            | '·'
            | ','
            | '.'
            | '!'
            | '?'
            | ';'
            | ':'
            | ')'
            | ']'
            | '}'
    )
}

fn is_split_punctuation(ch: char) -> bool {
    matches!(
        ch,
        '，' | '。' | '！' | '？' | '；' | ',' | '.' | '!' | '?' | ';'
    )
}

fn format_by_punctuation(text: &str, max_chars: usize) -> String {
    let mut lines: Vec<String> = Vec::new();
    for para in text.split('\n') {
        let trimmed = para.trim();
        if trimmed.is_empty() {
            lines.push(String::new());
            continue;
        }
        let first_line = lines.len();
        let mut cur = String::new();
        let mut chars = trimmed.chars().peekable();
        while let Some(ch) = chars.next() {
            cur.push(ch);
            if is_split_punctuation(ch)
                && cur.chars().count() >= 4
                && !chars
                    .peek()
                    .is_some_and(|&next| is_forbidden_line_start(next))
            {
                lines.push(cur.trim().to_string());
                cur.clear();
            }
        }
        if !cur.trim().is_empty() {
            let tail = cur.trim().to_string();
            if tail.chars().count() <= 3 && lines.len() > first_line {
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
            if units + w > max_units && !line.is_empty() && !is_forbidden_line_start(ch) {
                out.push(std::mem::take(&mut line));
                units = 0;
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

const MAX_IMPORT_BYTES: u64 = 8 * 1024 * 1024;

fn read_import(mut input: impl Read, allow_image: bool) -> Result<Vec<u8>, String> {
    let mut bytes = Vec::new();
    if allow_image {
        input
            .by_ref()
            .take(12)
            .read_to_end(&mut bytes)
            .map_err(|e| e.to_string())?;
        if matches!(parse_copy_bytes(&bytes), CopyParseResult::ImageMedia(_)) {
            return Ok(bytes);
        }
    }
    input
        .take(MAX_IMPORT_BYTES + 1 - bytes.len() as u64)
        .read_to_end(&mut bytes)
        .map_err(|e| e.to_string())?;
    if bytes.len() as u64 > MAX_IMPORT_BYTES {
        return Err("导入文件超过 8 MiB 上限".into());
    }
    Ok(bytes)
}

/// Sniffs magic bytes and decodes UTF-8 / GBK `人设.txt` files without garbling PNG/binary files.
pub fn parse_copy_bytes(bytes: &[u8]) -> CopyParseResult {
    parse_copy_input(bytes, false)
}

pub(crate) fn parse_copy_input(bytes: &[u8], whole: bool) -> CopyParseResult {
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
    if bytes.starts_with(b"PK\x03\x04")
        || bytes.starts_with(b"PK\x05\x06")
        || bytes.starts_with(b"PK\x07\x08")
        || bytes.starts_with(b"%PDF")
    {
        return CopyParseResult::BinaryRejected("不支持将压缩包或 PDF 当作文本解析");
    }
    if bytes.len() >= 8 && bytes[0] == 0 && &bytes[4..8] == b"ftyp" {
        return CopyParseResult::BinaryRejected("不支持将视频文件当作文本解析");
    }
    if bytes.contains(&0) {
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

    let lines = if whole && !decoded.trim().is_empty() {
        vec![decoded.replace("\r\n", "\n").replace('\r', "\n")]
    } else {
        split_copy_lines(&decoded)
    };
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
        MultiByteToWideChar(
            CP_GBK,
            MB_ERR_INVALID_CHARS,
            bytes.as_ptr(),
            len,
            std::ptr::null_mut(),
            0,
        )
    };
    if needed <= 0 {
        return None;
    }
    let mut buf = vec![0u16; needed as usize];
    let written = unsafe {
        MultiByteToWideChar(
            CP_GBK,
            MB_ERR_INVALID_CHARS,
            bytes.as_ptr(),
            len,
            buf.as_mut_ptr(),
            needed,
        )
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
    let rest = if let Some(after_open) = trimmed
        .strip_prefix('(')
        .or_else(|| trimmed.strip_prefix('（'))
    {
        let digits = after_open
            .chars()
            .take_while(|c| c.is_ascii_digit())
            .count();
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
    let numbered_count = raw_lines
        .iter()
        .filter(|l| strip_numbered_prefix(l).is_some())
        .count();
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
    let text = trimmed.replace("：//", "://");
    let start = regex::Regex::new(r"(?i)https?://")
        .unwrap()
        .find(&text)
        .ok_or_else(|| "未在粘贴内容中找到链接".to_string())?
        .end();
    let token = text[start..].split_whitespace().next().unwrap_or("");
    let token = token.trim_end_matches(['.', ',', '!', ')', '）', '。', '，', ']', '】']);
    let mut url = format!("https://{token}");
    if let Some((host, _)) = token.split_once('/')
        && matches!(
            host.to_ascii_lowercase().as_str(),
            "xhslink.com" | "xhslink.cn" | "www.xhslink.com" | "www.xhslink.cn"
        )
        && let Some(end) = url.find(|c: char| !c.is_ascii())
    {
        url.truncate(end);
    }
    let after_scheme = &url["https://".len()..];
    let authority = after_scheme.split('/').next().unwrap_or("");
    if authority.contains('@')
        || authority
            .split_once(':')
            .is_some_and(|(_, port)| port != "443")
    {
        return Err("链接包含不安全的认证字段".to_string());
    }
    let host = authority
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    let host_matches = |domains: &[&str]| {
        domains
            .iter()
            .any(|d| host == *d || host.ends_with(&format!(".{d}")))
    };

    // Short links have no canonical work ID until resolved. Keep their local key
    // stable across imports without passing it off as a platform ID on Android.
    let link_id = || {
        use sha2::{Digest, Sha256};
        let digest = Sha256::digest(url.split('#').next().unwrap_or("").as_bytes());
        format!("url:{digest:x}")
    };
    let (site_code, site_label, work_id) = if host_matches(&["douyin.com", "iesdouyin.com"]) {
        let id = download::douyin_id(&url)?.unwrap_or_else(link_id);
        ("DY", "抖音", id)
    } else if host_matches(&["kuaishou.com", "chenzhongtech.com", "gifshow.com"])
        || host == "v.kuaishouapp.com"
    {
        let id = download::page_id("KS", &url).unwrap_or_else(link_id);
        ("KS", "快手", id)
    } else if matches!(host.as_str(), "rednote.com" | "www.rednote.com")
        || host_matches(&["xiaohongshu.com", "xhslink.com", "xhslink.cn"])
    {
        let id = download::page_id("XHS", &url).unwrap_or_else(link_id);
        ("XHS", "小红书", id)
    } else if host_matches(&["instagram.com", "instagr.am"]) {
        let id = download::page_id("IG", &url).unwrap_or_else(link_id);
        ("IG", "Instagram", id)
    } else {
        return Err("仅支持抖音、快手、小红书和 Instagram 链接".to_string());
    };

    Ok((site_code.to_string(), site_label.to_string(), work_id, url))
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
                let val = match *k {
                    "description" => rec
                        .fields
                        .get("description")
                        .or_else(|| rec.fields.get("desc")),
                    "audio" => None, // device-local, as in Android's shared table
                    _ => rec.fields.get(*k),
                }
                .map(String::as_str)
                .unwrap_or("");
                if matches!(*k, "url" | "profile") && rec.site_code != "LOCAL" {
                    return format_csv_cell(
                        &download::public_link(&rec.site_code, val).unwrap_or_default(),
                        false,
                    );
                }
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
    let rows = parse_csv_records(text)?;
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
        } else if let Some(k) = catalog::intake::column(header) {
            col_map.push((idx, k));
        }
    }
    let has = |key: &str| col_map.iter().any(|(_, k)| *k == key);
    if !(has("url") || (has("site") && has("id"))) {
        return Err("CSV 至少需要作品链接，或平台和作品编号".to_string());
    }
    let mut out = Vec::new();
    for (index, row) in rows.iter().enumerate().skip(1) {
        if row.iter().all(|c| c.trim().is_empty()) {
            continue;
        }
        let mut fields = BTreeMap::new();
        for &(col, key) in &col_map {
            let mut val = row
                .get(col)
                .map(|s| s.trim())
                .unwrap_or("")
                .trim_start_matches('\t')
                .to_string();
            if val.strip_prefix('\'').is_some_and(|raw| {
                raw.starts_with(['=', '+', '-', '@', '＝', '＋', '－', '＠'])
                    || raw.len() >= 15 && raw.bytes().all(|b| b.is_ascii_digit())
            }) {
                val.remove(0);
            }
            if !val.is_empty() {
                fields.insert(key.to_string(), val);
            }
        }
        let link = fields
            .get("url")
            .and_then(|url| parse_material_link(url).ok());
        let site_code = match fields.get("site").map(String::as_str).unwrap_or("") {
            "抖音" | "DY" | "dy" => "DY",
            "快手" | "KS" | "ks" => "KS",
            "小红书" | "XHS" | "xhs" => "XHS",
            "Instagram" | "Ins" | "IG" | "ig" => "IG",
            _ => link.as_ref().map_or("LOCAL", |(code, ..)| code.as_str()),
        };
        let id = fields
            .get("id")
            .cloned()
            .filter(|s| !s.is_empty() && !s.to_ascii_lowercase().contains("e+"))
            .or_else(|| {
                link.as_ref()
                    .filter(|(code, ..)| code == site_code)
                    .map(|(_, _, id, _)| id.clone())
            })
            .ok_or_else(|| format!("第 {} 条记录没有有效作品编号或链接", index + 1))?;
        fields.insert("id".into(), id.clone());
        if !fields.contains_key("url") {
            let album = matches!(
                fields.get("mediaType").map(String::as_str),
                Some("图集" | "单图" | "图文")
            );
            if let Some(link) = download::canonical(site_code, &id, album) {
                fields.insert("url".into(), link);
            }
        }
        if let Some((_, label, ..)) = &link {
            fields.entry("site".into()).or_insert_with(|| label.clone());
        }
        let key = format!("{site_code}-{id}");
        out.push(MaterialRecord {
            key,
            site_code: site_code.to_string(),
            local_path: String::new(),
            album_tail: Vec::new(),
            favorite: false,
            study_draft: String::new(),
            fields,
            updated_at: now_ms(),
        });
    }
    Ok(out)
}

fn parse_csv_records(text: &str) -> Result<Vec<Vec<String>>, String> {
    let mut records = Vec::new();
    let mut cur = Vec::new();
    let mut cell = String::new();
    let mut in_quotes = false;
    let chars: Vec<char> = text.chars().collect();
    let mut i = 0usize;
    while i < chars.len() {
        if records.len() > 5000 || cur.len() >= 256 {
            return Err("CSV 超过 5000 条作品或 256 列".into());
        }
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
    if in_quotes {
        return Err("CSV 引号未闭合".into());
    }
    if !cell.is_empty() || !cur.is_empty() {
        cur.push(cell);
        records.push(cur);
    }
    Ok(records)
}

fn preset_text_style_json(style: &QuickCutStyleParams, formatted: &str) -> Value {
    let (
        font_family,
        font_weight,
        color,
        stroke_color,
        plate_bg,
        pad_x,
        pad_y,
        radius,
        plate_edge,
        edge_w,
    ) = match style.preset {
        1 => (
            "Hanken Grotesk",
            800.0,
            "#FFE169",
            "#141418",
            "#181B22BF",
            0.042,
            0.024,
            0.022,
            None,
            0.0,
        ),
        2 => (
            "Hanken Grotesk",
            600.0,
            "#F5F5F7",
            "#000000",
            "#181B22BF",
            0.042,
            0.024,
            0.022,
            Some("#FFFFFF38"),
            0.018,
        ),
        3 => (
            "serif",
            500.0,
            "#FAF7F0",
            "#18181B",
            "#14161A80",
            0.048,
            0.026,
            0.008,
            Some("#FAF7F0CC"),
            0.025,
        ),
        _ => (
            "Hanken Grotesk",
            700.0,
            "#FFFFFF",
            "#000000",
            "#181B22BF",
            0.042,
            0.024,
            0.022,
            None,
            0.0,
        ),
    };
    let align_str = match style.align {
        0 => "left",
        2 => "right",
        _ => "center",
    };
    let mut obj = serde_json::Map::new();
    obj.insert("content".into(), json!(formatted));
    obj.insert("fontFamily".into(), json!(font_family));
    obj.insert("fontSize".into(), json!(style.font_size.clamp(0.025, 0.22)));
    obj.insert("fontWeight".into(), json!(font_weight));
    obj.insert("color".into(), json!(color));
    obj.insert("opacity".into(), json!(1.0));
    obj.insert("align".into(), json!(align_str));
    obj.insert(
        "lineHeight".into(),
        json!(style.line_height.clamp(0.8, 2.5)),
    );
    obj.insert("tracking".into(), json!(0.0));
    obj.insert("maxWidth".into(), json!(0.86));
    obj.insert("strokeColor".into(), json!(stroke_color));
    obj.insert(
        "strokeWidth".into(),
        json!(style.stroke_width.clamp(0.0, 0.04)),
    );
    obj.insert("shadow".into(), json!(style.shadow));
    if style.plate_enabled {
        obj.insert("background".into(), json!(plate_bg));
        obj.insert("backgroundPaddingX".into(), json!(pad_x));
        obj.insert("backgroundPaddingY".into(), json!(pad_y));
        obj.insert("backgroundRadius".into(), json!(radius));
        if let Some(edge_hex) = plate_edge {
            obj.insert(
                "finish".into(),
                json!({
                    "plate": {
                        "edge": edge_hex,
                        "edgeWidth": edge_w
                    }
                }),
            );
        }
    } else {
        obj.insert("background".into(), json!(""));
        obj.insert("backgroundPaddingX".into(), json!(0.0));
        obj.insert("backgroundPaddingY".into(), json!(0.0));
        obj.insert("backgroundRadius".into(), json!(0.0));
    }
    Value::Object(obj)
}

fn aspect_dimensions(aspect: i32, custom_w: u32, custom_h: u32) -> (u32, u32) {
    match aspect {
        1 => (1920, 1080),
        2 => (1080, 1440),
        3 => (1080, 1080),
        4 => (custom_w.clamp(360, 3840), custom_h.clamp(360, 3840)),
        _ => (1080, 1920),
    }
}

/// Resolves the project output root, strictly honoring isolated sync test runs.
pub fn resolve_projects_dir(dirs: &AppDirs) -> PathBuf {
    if let Ok(sync_root) = std::env::var("BK_CUT_SYNC_TEST_ROOT") {
        let p = Path::new(sync_root.trim());
        if !sync_root.trim().is_empty() {
            return p.parent().unwrap_or(p).join("Projects");
        }
    }
    dirs::document_dir()
        .map(|d| d.join("BK CUT").join("Projects"))
        .unwrap_or_else(|| dirs.data.join("Projects"))
}

fn dispatch_reply(api: &mut Api, body: Value) -> Result<Reply, String> {
    let req: Request =
        serde_json::from_value(body).map_err(|e| format!("构造引擎命令失败: {e}"))?;
    match api.dispatch(req) {
        Response::Result(result) => Ok(result),
        Response::Error(error) => Err(error.message),
    }
}

fn dispatch_json(api: &mut Api, body: Value) -> Result<Value, String> {
    let reply = dispatch_reply(api, body)?;
    serde_json::to_value(reply).map_err(|e| e.to_string())
}

fn dispatch_view(api: &mut Api, body: Value) -> Result<concat_api::EditorView, String> {
    match dispatch_reply(api, body)? {
        Reply::View(view) => Ok(*view),
        other => Err(format!(
            "预期返回工程视图，但收到 {:?}",
            serde_json::to_value(other).ok()
        )),
    }
}

/// Computes the real timeline duration (in seconds) from an `EditorView`'s native document.
fn view_duration_sec(view: &concat_api::EditorView) -> Option<f64> {
    let doc = view.document().ok()?;
    let max_sec = doc
        .items
        .iter()
        .filter_map(|(_, item)| item.end())
        .map(|t| t.display_seconds())
        .fold(0.0_f64, f64::max);
    if max_sec > 0.0 { Some(max_sec) } else { None }
}

/// Builds a 100% real, editable BK CUT native project on Windows using the shared `concat_api::Api`.
pub fn build_desktop_quickcut_project(
    dirs: AppDirs,
    projects_dir: &Path,
    project_name: &str,
    aspect: i32,
    custom_w: u32,
    custom_h: u32,
    style: &QuickCutStyleParams,
    media_paths: &[String],
    bgm_path: Option<&str>,
    bgm_volume: f64,
    bgm_fade_out: f64,
    beat_sync: bool,
    copy_line: &str,
) -> Result<String, String> {
    fs::create_dir_all(projects_dir).map_err(|e| format!("无法创建工程目录: {e}"))?;
    let (w, h) = aspect_dimensions(aspect, custom_w, custom_h);
    let mut api = Api::with_dirs(dirs, Arc::new(|_| {}));

    for file in media_paths
        .iter()
        .map(String::as_str)
        .chain(bgm_path.filter(|p| !p.is_empty()))
    {
        if !Path::new(file).is_file() {
            return Err(format!("找不到选中的素材：{file}"));
        }
    }
    let created = dispatch_view(
        &mut api,
        json!({
            "method": "project.create",
            "location": projects_dir.to_string_lossy(),
            "name": project_name,
            "video": { "width": w, "height": h, "rateNum": 30, "rateDen": 1 }
        }),
    )?;
    let path = created
        .created_path
        .ok_or_else(|| "引擎未返回工程路径".to_string())?;

    let mut duration_sec = if beat_sync { 6.0 } else { 5.0 };
    let mut imported_ids = Vec::new();
    for file in media_paths {
        let imported = dispatch_view(
            &mut api,
            json!({ "method": "media.import", "path": path, "file": file }),
        )?;
        if let Some(cid) = imported.created_id {
            imported_ids.push(cid);
        }
    }
    if !imported_ids.is_empty() {
        let added = dispatch_view(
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
        if let Some(d) = view_duration_sec(&added)
            && d > 0.0
        {
            duration_sec = d;
        }
    }

    if let Some(bgm) = bgm_path.filter(|p| !p.is_empty()) {
        let imp = dispatch_view(
            &mut api,
            json!({ "method": "media.import", "path": path, "file": bgm }),
        )?;
        if let Some(bgm_id) = imp.created_id {
            if beat_sync {
                let _ = dispatch_view(
                    &mut api,
                    json!({
                        "method": "edit.apply",
                        "path": path,
                        "command": { "op": "setMediaBeats", "mediaId": bgm_id, "marks": "every" }
                    }),
                );
            }
            let lane = dispatch_view(
                &mut api,
                json!({
                    "method": "edit.apply",
                    "path": path,
                    "command": { "op": "addTrack", "bottom": true }
                }),
            )?;
            if let Some(track_id) = lane.created_id {
                let bgm_clip = dispatch_view(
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
                if let Some(d) = view_duration_sec(&bgm_clip)
                    && imported_ids.is_empty()
                {
                    duration_sec = d;
                }
                if let Some(clip_id) = bgm_clip.created_id {
                    let mut patch = serde_json::Map::new();
                    patch.insert("volume".to_string(), json!(bgm_volume.clamp(0.05, 1.0)));
                    // If a video container is used as BGM audio source, hide its video frames so only sound plays.
                    let ext = Path::new(bgm)
                        .extension()
                        .and_then(|s| s.to_str())
                        .unwrap_or("")
                        .to_ascii_lowercase();
                    if matches!(ext.as_str(), "mp4" | "mov" | "mkv" | "webm") {
                        patch.insert("opacity".to_string(), json!(0.0));
                    }
                    if bgm_fade_out > 0.0 {
                        patch.insert("fadeIn".to_string(), json!(0.3));
                        patch.insert("fadeOut".to_string(), json!(bgm_fade_out.clamp(0.0, 5.0)));
                    }
                    dispatch_view(
                        &mut api,
                        json!({
                            "method": "edit.apply",
                            "path": path,
                            "command": { "op": "updateClip", "clipId": clip_id, "patch": Value::Object(patch) }
                        }),
                    )?;
                }
            }
        }
    }

    quick_text(&mut api, &path, style, copy_line, duration_sec)?;
    dispatch_json(
        &mut api,
        json!({ "method": "project.close", "path": path, "save": true }),
    )?;
    Ok(path)
}

fn quick_text(
    api: &mut Api,
    path: &str,
    style: &QuickCutStyleParams,
    copy_line: &str,
    duration_sec: f64,
) -> Result<(), String> {
    let formatted = format_quickcut_text(copy_line, style.wrap_mode);
    insert_text(api, path, style, &formatted, None, 0.0, duration_sec)
}

fn insert_text(
    api: &mut Api,
    path: &str,
    style: &QuickCutStyleParams,
    formatted: &str,
    track: Option<&str>,
    start: f64,
    duration_sec: f64,
) -> Result<(), String> {
    if !formatted.is_empty() {
        let style_json = preset_text_style_json(style, formatted);
        let added_txt = dispatch_view(
            api,
            json!({
                "method": "edit.apply",
                "path": path,
                "command": {
                    "op": "addTextClip",
                    "trackId": track,
                    "above": true,
                    "start": start,
                    "duration": duration_sec,
                    "style": style_json
                }
            }),
        )?;
        if let Some(clip_id) = added_txt.created_id {
            dispatch_view(
                api,
                json!({
                    "method": "edit.apply",
                    "path": path,
                    "command": {
                        "op": "setClipTransform",
                        "clipId": clip_id,
                        "scale": 1.0,
                        "offsetX": style.offset_x.clamp(-0.42, 0.42),
                        "offsetY": style.offset_y.clamp(-0.42, 0.42),
                        "rotation": 0.0
                    }
                }),
            )?;
        }
    }

    Ok(())
}

#[cfg(target_os = "windows")]
mod win_media {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;

    #[link(name = "winmm")]
    unsafe extern "system" {
        fn mciSendStringW(
            command: *const u16,
            return_string: *mut u16,
            return_length: u32,
            callback: *mut core::ffi::c_void,
        ) -> u32;
    }

    fn send_mci(cmd: &str) -> bool {
        let wide: Vec<u16> = OsStr::new(cmd)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        unsafe { mciSendStringW(wide.as_ptr(), std::ptr::null_mut(), 0, std::ptr::null_mut()) == 0 }
    }

    pub fn stop_bgm() {
        let _ = send_mci("close bkcut_bgm");
    }

    #[link(name = "winmm")]
    unsafe extern "system" {
        fn PlaySoundW(data: *const u8, module: *mut core::ffi::c_void, flags: u32) -> i32;
    }

    pub fn listen(wav: &[u8]) -> bool {
        // SND_MEMORY | SND_NODEFAULT. Synchronous on the decoder worker, so
        // the buffer stays alive until playback completes or is stopped.
        unsafe { PlaySoundW(wav.as_ptr(), std::ptr::null_mut(), 0x0004 | 0x0002) != 0 }
    }
    pub fn stop_listen() {
        unsafe {
            PlaySoundW(std::ptr::null(), std::ptr::null_mut(), 0);
        }
    }
    pub fn play_bgm(path: &str) -> bool {
        stop_bgm();
        let escaped = path.replace('"', "");
        if send_mci(&format!(
            "open \"{escaped}\" type mpegvideo alias bkcut_bgm"
        )) {
            send_mci("play bkcut_bgm")
        } else if send_mci(&format!("open \"{escaped}\" alias bkcut_bgm")) {
            send_mci("play bkcut_bgm")
        } else {
            false
        }
    }
}

#[cfg(not(target_os = "windows"))]
mod win_media {
    pub fn stop_bgm() {}
    pub fn listen(_: &[u8]) -> bool {
        false
    }
    pub fn stop_listen() {}
    pub fn play_bgm(_path: &str) -> bool {
        false
    }
}

/// Extracts `<title>` and `og:title` / `og:description` from a fetched HTML snippet.
fn extract_html_meta(html: &str) -> (Option<String>, Option<String>) {
    let lower = html.to_ascii_lowercase();
    let find_meta = |prop: &str| -> Option<String> {
        let needle = prop.to_ascii_lowercase();
        let pos = lower.find(&needle)?;
        let tag_start = lower[..pos].rfind('<')?;
        let tag_end = html[pos..].find('>')? + pos;
        let tag = &html[tag_start..=tag_end];
        let tag_l = tag.to_ascii_lowercase();
        let cpos = tag_l.find("content=")?;
        let after = &tag[cpos + "content=".len()..];
        let quote = after.chars().next()?;
        if quote != '"' && quote != '\'' {
            return None;
        }
        let body = &after[1..];
        let end = body.find(quote)?;
        let val = body[..end]
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()
            .to_string();
        if val.is_empty() { None } else { Some(val) }
    };
    let og_title = find_meta("og:title").or_else(|| {
        let s = lower.find("<title")?;
        let gt = html[s..].find('>')? + s + 1;
        let e = lower[gt..].find("</title>")? + gt;
        let t = html[gt..e].trim().to_string();
        if t.is_empty() { None } else { Some(t) }
    });
    let og_desc = find_meta("og:description").or_else(|| find_meta("name=\"description\""));
    (og_title, og_desc)
}

// Download on explicit selection. A batch owns a snapshot of keys, never the current filter.
#[derive(Default)]
struct DownloadQueue {
    filter: tasks::Filter,
    pending: std::collections::VecDeque<String>,
    streak: BTreeMap<String, usize>,
    prepared: BTreeMap<String, download::Source>,
    links: fetch_links::Links,
    remote_links: fetch_links::Links,
    cancel: Arc<std::sync::atomic::AtomicBool>,
    current: Option<String>,
    paused: bool,
    complete: usize,
    failed: usize,
}

impl MaterialRecord {
    fn matches_filter(&self, filter: &str) -> bool {
        match filter {
            "" => true,
            "AUDIO" => {
                self.site_code == "LOCAL"
                    || self
                        .fields
                        .get("mediaType")
                        .is_some_and(|v| v.contains("音频"))
            }
            site => self.site_code == site,
        }
    }

    fn paths(&self) -> Vec<String> {
        let mut files = vec![self.local_path.clone()];
        files.extend(self.album_tail.iter().cloned());
        files
    }

    fn available(&self) -> bool {
        if self.local_path.is_empty() {
            return false;
        }
        let mut total = 0u64;
        let sizes = self
            .fields
            .get("albumSizes")
            .map(|v| v.split(',').collect::<Vec<_>>());
        if sizes
            .as_ref()
            .is_some_and(|v| v.len() != self.album_tail.len() + 1)
        {
            return false;
        }
        for (i, path) in self.paths().iter().enumerate() {
            let Ok(meta) = fs::metadata(path) else {
                return false;
            };
            if sizes
                .as_ref()
                .is_some_and(|v| v[i].parse::<u64>().ok() != Some(meta.len()))
            {
                return false;
            }
            if !meta.is_file() || meta.len() == 0 {
                return false;
            }
            total = total.saturating_add(meta.len());
        }
        self.site_code == "LOCAL"
            || self
                .fields
                .get("bytes")
                .and_then(|s| s.parse::<u64>().ok())
                .is_none_or(|expected| expected == 0 || expected == total)
    }

    fn set_download(&mut self, result: &download::Batch) {
        self.fields.remove("noMedia");
        self.fields.remove("offline");
        if self.fields.get("review").is_some_and(|s| s == "1") {
            self.fields.remove("review");
        }
        self.local_path = result.paths[0].clone();
        self.album_tail = result.paths[1..].to_vec();
        if self.album_tail.is_empty() {
            self.fields.remove("albumSizes");
        } else {
            let sizes = result
                .paths
                .iter()
                .map(|p| fs::metadata(p).map_or(0, |m| m.len()).to_string())
                .collect::<Vec<_>>()
                .join(",");
            self.fields.insert("albumSizes".into(), sizes);
        }
        self.key = format!("{}-{}", self.site_code, result.id);
        self.updated_at = now_ms();
        let video = result.paths.len() == 1 && result.ms > 0;
        let kind = if video {
            "视频"
        } else if result.paths.len() > 1 {
            "图集"
        } else {
            "单图"
        };
        // Retain working localized RedNote and Instagram Reel permalinks on recovery.
        let permalink = self
            .fields
            .get("url")
            .filter(|_| matches!(self.site_code.as_str(), "XHS" | "IG"))
            .and_then(|link| download::public_link(&self.site_code, link))
            .filter(|link| {
                download::page_id(&self.site_code, link).as_ref() == Some(&result.id)
                    || self.site_code == "XHS" && download::xhs_short(link)
            });
        if let Some(url) =
            permalink.or_else(|| download::canonical(&self.site_code, &result.id, !video))
        {
            self.fields.insert("url".into(), url);
        }
        for (name, value) in [
            ("id", result.id.clone()),
            ("state", "已下载".to_owned()),
            ("mediaType", kind.to_owned()),
            ("bytes", result.bytes.to_string()),
            ("width", result.width.to_string()),
            ("height", result.height.to_string()),
            ("duration", result.ms.to_string()),
            (
                "pageCount",
                if video {
                    "0".to_owned()
                } else {
                    result.paths.len().to_string()
                },
            ),
        ] {
            self.fields.insert(name.into(), value);
        }
    }
}

fn share_links(raw: &str) -> Vec<(String, String, String, String)> {
    if raw.len() > 65536 {
        return vec![];
    }
    let text = raw
        .replace(['\u{200b}', '\u{feff}'], "")
        .replace("：//", "://")
        .replace("\\/", "/")
        .replace("&amp;", "&");
    let mut seen = std::collections::HashSet::new();
    regex::Regex::new(r#"(?i)https?://[^\s<>"'，。！；【】（）]+"#)
        .unwrap()
        .find_iter(&text)
        .filter_map(|m| parse_material_link(m.as_str()).ok())
        .filter(|(site, _, id, link)| {
            download::page_allowed(site, link) && seen.insert((site.clone(), id.clone()))
        })
        .take(50)
        .collect()
}
fn add_link(
    st: &mut DesktopWorkbenchState,
    (code, label, id, url): (String, String, String, String),
    title: String,
) -> String {
    let key = format!("{code}-{id}");
    if st.persisted.trash.iter().any(|m| m.key == key) {
        return key;
    }
    let public = download::public_link(&code, &url).unwrap_or_default();
    if public != url {
        st.downloads.links.insert(key.clone(), url);
    } else if matches!(code.as_str(), "XHS" | "IG")
        && st
            .downloads
            .links
            .get(&key)
            .is_some_and(|old| download::public_link(&code, old).as_ref() != Some(&public))
    {
        st.downloads.links.remove(&key);
    }
    if let Some(item) = st.persisted.materials.iter_mut().find(|m| m.key == key) {
        // Allow a freshly shared link to repair a previously failed entry.
        if matches!(code.as_str(), "XHS" | "IG")
            && download::page_id(&code, &public).as_ref() == Some(&id)
        {
            item.fields.insert("url".into(), public);
        }
    } else {
        let kind = if public.contains("/note/") || public.contains("/slides/") {
            "图集"
        } else {
            "视频"
        };
        let fields = BTreeMap::from([
            (
                "title".into(),
                if title.is_empty() {
                    format!("{label}作品 {id}")
                } else {
                    title
                },
            ),
            ("author".into(), "未识别博主".into()),
            ("site".into(), label),
            ("id".into(), id),
            ("url".into(), public),
            ("state".into(), "已收录链接".into()),
            ("mediaType".into(), kind.into()),
            ("observed".into(), now_ms().to_string()),
        ]);
        st.persisted.materials.insert(
            0,
            MaterialRecord {
                key: key.clone(),
                site_code: code,
                local_path: String::new(),
                album_tail: Vec::new(),
                favorite: false,
                study_draft: String::new(),
                fields,
                updated_at: now_ms(),
            },
        );
    }
    st.selected_mat_key = key.clone();
    key
}

// Use the same merge for background identification, completed downloads and crash recovery.
fn identify_record(rows: &mut Vec<MaterialRecord>, index: usize, id: &str) -> usize {
    let canonical = format!("{}-{id}", rows[index].site_code);
    if rows[index].key == canonical {
        return index;
    }
    if let Some(other) = rows.iter().position(|row| row.key == canonical) {
        let alias = rows.remove(index);
        let other = if index < other { other - 1 } else { other };
        let row = &mut rows[other];
        catalog::intake::combine(row, &alias);
        row.favorite |= alias.favorite;
        if !alias.study_draft.is_empty() && alias.study_draft != row.study_draft {
            if !row.study_draft.is_empty() {
                row.study_draft.push_str("\n\n");
            }
            row.study_draft.push_str(&alias.study_draft);
        }
        if !row.available()
            && let Some(link) = alias.fields.get("url")
            && let Some(public) = download::public_link(&row.site_code, link)
        {
            row.fields.insert("url".into(), public);
        }
        return other;
    }
    rows[index].key = canonical;
    rows[index].fields.insert("id".into(), id.into());
    index
}

fn migrate_selection(app: &App, st: &mut DesktopWorkbenchState, old: &str, new: &str) {
    if st.selected_mat_key == old {
        let wb = app.global::<BkCutWorkbench>();
        if wb.get_mat_selected_key().as_str() == old && !wb.get_mat_selected_draft().is_empty() {
            wb.set_mat_selected_key(new.into());
        }
        st.selected_mat_key = new.into();
    }
}

fn enqueue(app: &App, st: &mut DesktopWorkbenchState, key: &str, retry: bool) {
    if st.load_error.is_some() {
        return;
    }
    if !retry && key.is_empty() && !st.downloads.pending.is_empty() {
        st.downloads.paused = !st.downloads.paused;
        for k in &st.downloads.pending {
            st.persisted.tasks.change(
                k,
                if st.downloads.paused {
                    "已暂停"
                } else {
                    "排队中"
                },
                "",
            );
        }
        if st.save().is_err() {
            st.downloads.paused = !st.downloads.paused;
            for k in &st.downloads.pending {
                st.persisted.tasks.change(
                    k,
                    if st.downloads.paused {
                        "已暂停"
                    } else {
                        "排队中"
                    },
                    "",
                );
            }
            app.global::<BkCutWorkbench>()
                .set_status_notice("无法保存队列".into());
            return;
        }
        st.publish(app);
        pump_downloads(app, st);
        return;
    }
    if st.downloads.current.is_none() && st.downloads.pending.is_empty() {
        st.downloads.streak.clear();
        st.downloads.complete = 0;
        st.downloads.failed = 0;
    }
    let keys: Vec<_> = st
        .persisted
        .materials
        .iter()
        .filter(|m| {
            let scope = if key.is_empty() {
                st.site_filter.is_empty() || st.site_filter == m.site_code
            } else {
                m.key == key
            };
            scope
                && (!key.is_empty()
                    || (!m.fields.contains_key("noMedia") && !m.fields.contains_key("offline")))
                && (!retry || st.persisted.download_failed.contains(&m.key))
                && (!key.is_empty() || !st.persisted.tasks.held(&m.key))
                && st
                    .persisted
                    .download_holds
                    .get(&m.site_code)
                    .is_none_or(|n| *n <= now_ms())
                && m.site_code != "LOCAL"
                && m.fields.get("state").map(String::as_str)
                    != Some(download::Failure::Profile.message())
                && !m.available()
                && m.fields.contains_key("url")
                && st.downloads.current.as_ref() != Some(&m.key)
                && !st.downloads.pending.contains(&m.key)
        })
        .map(|m| m.key.clone())
        .collect();
    if keys.is_empty() {
        let notice = st
            .persisted
            .download_holds
            .iter()
            .find(|(site, until)| {
                **until > now_ms()
                    && (key.starts_with(&format!("{site}-"))
                        || key.is_empty()
                            && (st.site_filter.is_empty() || &st.site_filter == *site))
            })
            .map(|(site, until)| {
                format!(
                    "{site} 平台限流，{} 秒后可重试",
                    until.saturating_sub(now_ms()).div_ceil(1000)
                )
            })
            .unwrap_or_else(|| "当前范围没有待下载的作品链接".into());
        app.global::<BkCutWorkbench>()
            .set_status_notice(notice.into());
        return;
    }
    if (retry || !key.is_empty()) && st.downloads.paused && !st.downloads.pending.is_empty() {
        app.global::<BkCutWorkbench>()
            .set_status_notice("请先继续已暂停的批次".into());
        return;
    }
    st.downloads.paused = false;
    let previous = st.downloads.pending.len();
    let prior = st.persisted.tasks.clone();
    st.persisted.tasks.queue(&keys);
    st.downloads.pending.extend(keys);
    if st.save().is_err() {
        st.persisted.tasks = prior;
        st.downloads.pending.truncate(previous);
        app.global::<BkCutWorkbench>()
            .set_status_notice("无法保存下载队列".into());
        return;
    }
    st.publish(app);
    pump_downloads(app, st);
}

fn record_failure(
    st: &mut DesktopWorkbenchState,
    site: &str,
    idx: usize,
    error: download::Failure,
) {
    use download::Failure::*;
    let item = &mut st.persisted.materials[idx];
    item.fields.insert("state".into(), error.message().into());
    st.persisted
        .tasks
        .change(&item.key, "失败", error.message());
    st.persisted.download_failed.insert(item.key.clone());
    st.downloads.failed += 1;
    let streak = st.downloads.streak.entry(site.to_owned()).or_default();
    if !matches!(error, Duplicate | Identity | Profile) {
        *streak += 1;
    }
    if let Wait(until) = error {
        let deadline = st
            .persisted
            .download_holds
            .entry(site.to_owned())
            .or_default();
        *deadline = (*deadline).max(until);
    }
    if error == Storage {
        for k in &st.downloads.pending {
            st.persisted.tasks.change(k, "已暂停", "存储空间不足");
        }
        st.downloads.paused = true;
        return;
    }
    if !matches!(error, Login | Gate | Wait(_)) && *streak < 3 {
        return;
    }
    let mut keep = std::collections::VecDeque::new();
    while let Some(key) = st.downloads.pending.pop_front() {
        if key.split_once('-').is_some_and(|(s, _)| s == site) {
            if let Some(row) = st.persisted.materials.iter_mut().find(|m| m.key == key) {
                let label = if matches!(error, Login | Gate | Wait(_)) {
                    "平台暂停，等待重试"
                } else {
                    "连续失败，暂停本平台"
                };
                row.fields.insert("state".into(), label.into());
                st.persisted.tasks.change(&key, "批次暂停", label);
                st.persisted.download_failed.insert(key.clone());
                st.downloads.prepared.remove(&key);
            }
        } else {
            keep.push_back(key);
        }
    }
    st.downloads.pending = keep;
}

fn pump_downloads(app: &App, st: &mut DesktopWorkbenchState) {
    if st.downloads.current.is_some() {
        return;
    }
    while !st.downloads.paused {
        let Some(key) = st.downloads.pending.pop_front() else {
            break;
        };
        let Some(mut item) = st
            .persisted
            .materials
            .iter()
            .find(|m| m.key == key && !m.available())
            .cloned()
        else {
            st.persisted.tasks.forget(&key);
            continue;
        };
        if st
            .persisted
            .download_holds
            .get(&item.site_code)
            .is_some_and(|until| *until > now_ms())
        {
            st.persisted.tasks.change(&key, "失败", "平台限流");
            st.persisted.download_failed.insert(key.clone());
            st.downloads.prepared.remove(&key);
            continue;
        }
        if let Some(raw) = st
            .downloads
            .remote_links
            .remove(&key)
            .or_else(|| st.downloads.links.get(&key).cloned())
        {
            item.fields.insert("url".into(), raw.clone());
        }
        let existing = st
            .persisted
            .materials
            .iter()
            .filter(|m| m.site_code == item.site_code && m.available())
            .map(|m| m.key.clone())
            .collect();
        let ticket = short_id("original");
        st.persisted.download_ticket = Some(ticket.clone());
        st.persisted.tasks.change(&key, "下载中", "");
        st.downloads.current = Some(key.clone());
        let weak = app.as_weak();
        let root = st.bgm_dir.with_file_name("materials");
        if st.save().is_err() {
            st.persisted.download_ticket = None;
            st.downloads.paused = true;
            st.persisted.tasks.change(&key, "已暂停", "无法保存队列");
            st.downloads.pending.push_front(key);
            st.downloads.current = None;
            st.publish(app);
            app.global::<BkCutWorkbench>()
                .set_status_notice("无法写入下载队列，已暂停".into());
            return;
        }
        let prepared = st.downloads.prepared.remove(&key);
        st.publish(app);
        app.global::<BkCutWorkbench>().set_status_notice(
            format!(
                "正在下载 · {} · 后续 {} 条",
                item.site_code,
                st.downloads.pending.len()
            )
            .into(),
        );
        let writer = st.writer.clone();
        st.downloads.cancel = Arc::default();
        let cancel = st.downloads.cancel.clone();
        std::thread::spawn(move || {
            download::bind_cancel(cancel.clone());
            let fetched = download::transfer(&item, &root, &ticket, prepared, &existing, |text| {
                let target = weak.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(app) = target.upgrade() {
                        app.global::<BkCutWorkbench>().set_mat_progress(text.into());
                    }
                });
            });
            let cover = fetched.as_ref().ok().and_then(|batch| batch.cover());
            let _ = slint::invoke_from_event_loop(move || {
                let _writer = writer;
                let Some(app) = weak.upgrade() else { return };
                DESKTOP_WB_STATE.with(|slot| {
                    let Some(rc) = slot.borrow().clone() else {
                        return;
                    };
                    let mut st = rc.borrow_mut();
                    if st.downloads.current.as_ref() != Some(&key)
                        || st.persisted.download_ticket.as_ref() != Some(&ticket)
                    {
                        return;
                    }
                    app.global::<BkCutWorkbench>()
                        .set_mat_progress(SharedString::default());
                    let fetched = if cancel.load(std::sync::atomic::Ordering::Acquire) {
                        Err(download::Failure::Cancelled)
                    } else {
                        fetched
                    };
                    st.downloads.current = None;
                    st.persisted.download_ticket = None;
                    if let Some(idx) = st
                        .persisted
                        .materials
                        .iter()
                        .position(|m| m.key == key && !m.available())
                    {
                        let previous = st.persisted.materials[idx].clone();
                        let prior_tasks = st.persisted.tasks.clone();
                        let prior_failures = st.persisted.download_failed.clone();
                        let prior_pending = st.downloads.pending.clone();
                        let mut before_merge = None;
                        let mut keep = None;
                        match fetched {
                            Ok(batch) => {
                                let canonical = format!("{}-{}", item.site_code, batch.id);
                                if canonical != key
                                    && st
                                        .persisted
                                        .materials
                                        .iter()
                                        .any(|m| m.key == canonical && m.available())
                                {
                                    record_failure(
                                        &mut st,
                                        &item.site_code,
                                        idx,
                                        download::Failure::Duplicate,
                                    );
                                } else {
                                    if canonical != key
                                        && st.persisted.materials.iter().any(|m| m.key == canonical)
                                    {
                                        before_merge = Some(st.persisted.materials.clone());
                                    }
                                    let target = identify_record(
                                        &mut st.persisted.materials,
                                        idx,
                                        &batch.id,
                                    );
                                    st.persisted.materials[target].set_download(&batch);
                                    if let Some(path) = cover {
                                        st.persisted.materials[target]
                                            .fields
                                            .insert("coverPath".into(), path);
                                    }
                                    st.persisted.tasks.change(&key, "已完成", "");
                                    st.persisted.tasks.forget(&canonical);
                                    st.persisted.download_failed.remove(&key);
                                    st.persisted.download_failed.remove(&canonical);
                                    st.downloads.pending.retain(|k| k != &canonical);
                                    st.downloads.prepared.remove(&canonical);
                                    st.downloads.links.remove(&canonical);
                                    st.downloads.streak.remove(&item.site_code);
                                    st.downloads.links.remove(&key);
                                    migrate_selection(&app, &mut st, &key, &canonical);
                                    keep = Some(batch);
                                    st.downloads.complete += 1;
                                }
                            }
                            Err(download::Failure::Cancelled) => {
                                st.persisted.tasks.change(&key, "已取消", "");
                                st.downloads.links.remove(&key);
                            }
                            Err(error) => record_failure(&mut st, &item.site_code, idx, error),
                        }
                        if st.save().is_err() {
                            if let Some(rows) = before_merge {
                                st.persisted.materials = rows;
                            } else {
                                st.persisted.materials[idx] = previous;
                            }
                            st.selected_mat_key = key.clone();
                            st.persisted.tasks = prior_tasks;
                            st.persisted.download_failed = prior_failures;
                            st.downloads.pending = prior_pending;
                            st.persisted.tasks.change(&key, "已暂停", "无法保存索引");
                            st.downloads.pending.push_front(key);
                            st.downloads.paused = true;
                            if let Some(batch) = &mut keep {
                                st.persisted.download_ticket = Some(ticket);
                                batch.retain_for_recovery();
                                st.load_error =
                                    Some("素材索引写入失败，重启后将核对已下载文件".into());
                            }
                            st.publish(&app);
                            app.global::<BkCutWorkbench>()
                                .set_status_notice("无法写入素材索引，已停止下载".into());
                            return;
                        }
                        if let Some(mut batch) = keep {
                            batch.keep();
                        }
                    }
                    pump_downloads(&app, &mut st);
                });
            });
        });
        return;
    }
    if st.save().is_err() {
        app.global::<BkCutWorkbench>()
            .set_status_notice("无法保存下载队列".into());
        return;
    }
    let queue = &st.downloads;
    let label = if queue.paused && !queue.pending.is_empty() {
        "已暂停"
    } else {
        "已结束"
    };
    let message = format!(
        "下载{label} · 已保存 {} 条 · 失败 {} 条 · 待重试 {} 条",
        queue.complete,
        queue.failed,
        st.persisted.download_failed.len()
    );
    st.publish(app);
    app.global::<BkCutWorkbench>()
        .set_status_notice(message.into());
}

struct DesktopWorkbenchState {
    writer: Option<std::sync::Arc<fs::File>>,
    downloads: DownloadQueue,
    store_file: PathBuf,
    revision: std::cell::Cell<[u8; 32]>,
    load_error: Option<String>,
    bgm_dir: PathBuf,
    persisted: PersistedWorkbench,
    selected_media: Vec<String>,
    active_pack_id: Option<String>,
    active_bgm_id: Option<String>,
    playing_bgm_id: Option<String>,
    bgm_fav_only: bool,
    copy_fav_only: bool,
    selected_mat_key: String,
    site_filter: String,
    style: QuickCutStyleParams,
    copy_text: String,
    batch_mode: bool,
}

impl DesktopWorkbenchState {
    fn capture_draft(&mut self, app: &App) -> bool {
        let wb = app.global::<BkCutWorkbench>();
        let key = wb.get_mat_selected_key();
        let draft = wb.get_mat_selected_draft();
        if !key.is_empty()
            && let Some(row) = self
                .persisted
                .materials
                .iter_mut()
                .find(|m| m.key == key.as_str())
            && row.study_draft != draft.as_str()
        {
            row.study_draft = draft.to_string();
            row.updated_at = now_ms();
            return true;
        }
        false
    }

    #[cfg(test)]
    fn load(data_dir: &Path) -> Self {
        // Detached snapshots let tests exercise stale writes after a lease ends.
        let writer = std::sync::Arc::new(storage::writer(data_dir).unwrap());
        let mut state = Self::load_locked(data_dir, writer);
        state.writer = None;
        state
    }

    fn load_locked(data_dir: &Path, writer: std::sync::Arc<fs::File>) -> Self {
        let root = data_dir.join("bkcut-workbench");
        let bgm_dir = root.join("bgm");
        let _ = fs::create_dir_all(&bgm_dir);
        let store_file = root.join("index/workbench.json");
        let (mut persisted, revision, load_error) = match storage::open(&root, &writer) {
            Ok((data, revision)) => (data, revision, None),
            Err(e) => (
                PersistedWorkbench::default(),
                [0; 32],
                Some(format!("工作台数据读取失败，已保留原文件：{e}")),
            ),
        };
        if persisted.last_custom_w < 360 {
            persisted.last_custom_w = 1080;
        }
        if persisted.last_custom_h < 360 {
            persisted.last_custom_h = 1920;
        }
        persisted.bgm_tracks = normalize_bgms(persisted.bgm_tracks);
        persisted.copy_packs = normalize_copies(persisted.copy_packs);
        let active_bgm_id = persisted
            .last_bgm_id
            .clone()
            .filter(|id| persisted.bgm_tracks.iter().any(|t| t.id == *id));
        let mut style = QuickCutStyleParams::for_preset(persisted.last_preset);
        style.wrap_mode = persisted.last_wrap.clamp(0, 3);
        let mut queued = std::mem::take(&mut persisted.download_queue);
        let mut recovered = None;
        if let Some(ticket) = persisted.download_ticket.take()
            && let Some(key) = queued.first().cloned()
            && let Some(idx) = persisted
                .materials
                .iter()
                .position(|m| m.key == key && !m.available())
            && let Some(batch) = download::recover(&root.join("materials"), &ticket, &key)
        {
            let canonical = format!("{}-{}", persisted.materials[idx].site_code, batch.id);
            if canonical == key
                || !persisted
                    .materials
                    .iter()
                    .any(|m| m.key == canonical && m.available())
            {
                let target = identify_record(&mut persisted.materials, idx, &batch.id);
                persisted.materials[target].set_download(&batch);
                persisted.download_failed.remove(&key);
                persisted.download_failed.remove(&canonical);
                queued.retain(|entry| entry != &key && entry != &canonical);
                persisted.tasks.change(&key, "已恢复", "已核对原片");
                persisted.tasks.forget(&canonical);
                recovered = Some(batch);
            }
        }
        persisted.tasks.restore(&queued, &persisted.download_failed);
        let paused = !queued.is_empty();
        let state = Self {
            writer: Some(writer),
            downloads: DownloadQueue {
                links: if load_error.is_none() {
                    fetch_links::Links::load(&store_file, &persisted.materials)
                } else {
                    Default::default()
                },
                pending: queued.into(),
                paused,
                ..Default::default()
            },
            store_file,
            revision: std::cell::Cell::new(revision),
            load_error,
            bgm_dir,
            persisted,
            selected_media: Vec::new(),
            active_pack_id: None,
            active_bgm_id,
            playing_bgm_id: None,
            bgm_fav_only: false,
            copy_fav_only: false,
            selected_mat_key: String::new(),
            site_filter: String::new(),
            style,
            copy_text: "小店门头改造，这三个坑别踩！".to_string(),
            batch_mode: false,
        };
        if let Some(mut batch) = recovered
            && state.save().is_ok()
        {
            batch.keep();
        }
        state
    }

    fn save(&self) -> std::io::Result<()> {
        self.save_synced(None)
    }
    fn save_synced(&self, meta: Option<&sync_meta::Meta>) -> std::io::Result<()> {
        if let Some(error) = &self.load_error {
            return Err(std::io::Error::other(error.clone()));
        }
        let mut snapshot = self.persisted.clone();
        for m in snapshot.materials.iter_mut().chain(&mut snapshot.trash) {
            for key in ["url", "profile"] {
                if m.site_code != "LOCAL"
                    && let Some(link) = m.fields.get_mut(key)
                    && link.contains(['?', '#'])
                {
                    *link = download::public_link(&m.site_code, link).unwrap_or_default();
                }
            }
        }
        snapshot.download_queue = self
            .downloads
            .current
            .iter()
            .chain(self.downloads.pending.iter())
            .cloned()
            .collect();
        let revision = storage::save(
            &self.store_file,
            self.revision.get(),
            &snapshot,
            self.writer.as_deref(),
            meta,
        )?;
        self.revision.set(revision);
        bridge::refresh(&self.store_file, &snapshot);
        self.downloads
            .links
            .save(&self.store_file, &snapshot.materials);
        Ok(())
    }

    fn publish(&self, app: &App) {
        tasks::render(app, self);
        app.global::<BkCutWorkbench>()
            .set_active_download(self.downloads.current.as_deref().unwrap_or("").into());
        let wb = app.global::<BkCutWorkbench>();
        wb.set_quick_projects(ModelRc::new(VecModel::from(
            self.persisted
                .quick_projects
                .iter()
                .map(|e| {
                    let label = if e.width == 0 {
                        e.name.clone()
                    } else {
                        format!("{}   ·   {} × {}", e.name, e.width, e.height)
                    };
                    crate::ui::QuickEntry {
                        path: e.path.as_str().into(),
                        name: label.into(),
                        pinned: e.pinned,
                        favorite: e.favorite,
                        missing: !concat_host::projects::is_project(Path::new(&e.path)),
                    }
                })
                .collect::<Vec<_>>(),
        )));
        self.publish_quick(app);
        self.publish_materials(app);
    }

    fn publish_quick(&self, app: &App) {
        let wb = app.global::<BkCutWorkbench>();
        wb.set_qc_aspect(self.persisted.last_aspect);
        wb.set_qc_custom_w(self.persisted.last_custom_w as i32);
        wb.set_qc_custom_h(self.persisted.last_custom_h as i32);
        wb.set_qc_preset(self.style.preset);
        wb.set_qc_wrap(self.style.wrap_mode);
        wb.set_qc_font_size(self.style.font_size as f32);
        wb.set_qc_line_height(self.style.line_height as f32);
        wb.set_qc_align(self.style.align);
        wb.set_qc_stroke_width(self.style.stroke_width as f32);
        wb.set_qc_shadow(self.style.shadow);
        wb.set_qc_plate_enabled(self.style.plate_enabled);
        wb.set_qc_beat_sync(self.persisted.last_beat_sync);
        wb.set_qc_batch_mode(self.batch_mode);
        wb.set_qc_offset_x(self.style.offset_x as f32);
        wb.set_qc_offset_y(self.style.offset_y as f32);
        wb.set_qc_copy_text(SharedString::from(&self.copy_text));
        wb.set_qc_formatted_preview(SharedString::from(format_quickcut_text(
            &self.copy_text,
            self.style.wrap_mode,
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
        wb.set_qc_bgm_fav_only(self.bgm_fav_only);
        wb.set_qc_copy_fav_only(self.copy_fav_only);

        let bgm_items: Vec<WorkbenchBgmItem> = self
            .persisted
            .bgm_tracks
            .iter()
            .filter(|t| !self.bgm_fav_only || t.favorite)
            .map(|t| WorkbenchBgmItem {
                id: SharedString::from(&t.id),
                name: SharedString::from(&t.name),
                path: SharedString::from(&t.path),
                source_label: SharedString::from(&t.source_label),
                pinned: t.pinned,
                favorite: t.favorite,
                active: self.active_bgm_id.as_deref() == Some(t.id.as_str()),
                playing: self.playing_bgm_id.as_deref() == Some(t.id.as_str()),
                volume_label: SharedString::from(format!(
                    "音量 {}%",
                    (t.default_volume * 100.0).round() as i32
                )),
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
            .filter(|p| !self.copy_fav_only || p.favorite)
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
                    1 => "16:9".to_string(),
                    2 => "3:4".to_string(),
                    3 => "1:1".to_string(),
                    4 => format!("{}×{}", p.custom_w, p.custom_h),
                    _ => "9:16".to_string(),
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
    }

    fn publish_materials(&self, app: &App) {
        let wb = app.global::<BkCutWorkbench>();
        let pending: std::collections::HashSet<_> = self.downloads.pending.iter().collect();
        wb.set_mat_has_browser(cfg!(target_os = "windows"));
        wb.set_mat_can_retry(self.persisted.materials.iter().any(|m| {
            self.persisted.download_failed.contains(&m.key)
                && (self.site_filter.is_empty() || self.site_filter == m.site_code)
                && !m.available()
        }));
        wb.set_mat_batch_label(
            if self.downloads.pending.is_empty() {
                "补下载"
            } else if self.downloads.paused {
                "继续下载"
            } else {
                "暂停本批"
            }
            .into(),
        );
        wb.set_mat_site_filter(SharedString::from(&self.site_filter));
        wb.set_mat_total_count(self.persisted.materials.len() as i32);
        let filtered_mats: Vec<WorkbenchMaterialItem> = self
            .persisted
            .materials
            .iter()
            .filter(|m| m.matches_filter(&self.site_filter))
            .map(|m| {
                let available = m.available();
                WorkbenchMaterialItem {
                    key: SharedString::from(&m.key),
                    title: SharedString::from(
                        m.fields
                            .get("title")
                            .cloned()
                            .unwrap_or_else(|| m.key.clone()),
                    ),
                    author: SharedString::from(
                        m.fields
                            .get("author")
                            .cloned()
                            .unwrap_or_else(|| "本机素材".to_string()),
                    ),
                    site_code: SharedString::from(&m.site_code),
                    site_label: SharedString::from(
                        m.fields
                            .get("site")
                            .cloned()
                            .unwrap_or_else(|| m.site_code.clone()),
                    ),
                    url: SharedString::from(m.fields.get("url").cloned().unwrap_or_default()),
                    local_path: SharedString::from(&m.local_path),
                    media_type: SharedString::from(
                        m.fields
                            .get("mediaType")
                            .cloned()
                            .unwrap_or_else(|| "视频".to_string()),
                    ),
                    state_label: SharedString::from(
                        if self.downloads.current.as_ref() == Some(&m.key) {
                            "正在下载".to_string()
                        } else if pending.contains(&m.key) {
                            if self.downloads.paused {
                                "已暂停"
                            } else {
                                "排队中"
                            }
                            .to_string()
                        } else if available {
                            "已落盘".to_string()
                        } else if let Some(deadline) = self
                            .persisted
                            .download_holds
                            .get(&m.site_code)
                            .filter(|n| **n > now_ms())
                        {
                            format!(
                                "平台限流 · {} 秒后可重试",
                                (*deadline - now_ms().min(*deadline)).div_ceil(1000)
                            )
                        } else if !m.local_path.is_empty() {
                            "本地文件缺失或不完整".to_string()
                        } else {
                            m.fields
                                .get("state")
                                .cloned()
                                .unwrap_or_else(|| "仅清单".to_string())
                        },
                    ),
                    likes_label: SharedString::from(
                        m.fields.get("likes").cloned().unwrap_or_default(),
                    ),
                    favorite: m.favorite,
                    study_draft: SharedString::from(&m.study_draft),
                    has_local: available,
                }
            })
            .collect();
        wb.set_materials(ModelRc::new(VecModel::from(filtered_mats)));

        if let Some(sel) = self
            .persisted
            .materials
            .iter()
            .find(|m| m.key == self.selected_mat_key && m.matches_filter(&self.site_filter))
        {
            if wb.get_mat_selected_key().as_str() != sel.key {
                wb.set_mat_selected_draft(SharedString::from(&sel.study_draft));
            }
            material_tools::select(app, Some(sel));
            analysis::select(
                app,
                &sel.key,
                if sel.album_tail.is_empty() && sel.available() {
                    &sel.local_path
                } else {
                    ""
                },
            );
            wb.set_mat_selected_key(SharedString::from(&sel.key));
            wb.set_mat_selected_title(SharedString::from(
                sel.fields
                    .get("title")
                    .cloned()
                    .unwrap_or_else(|| sel.key.clone()),
            ));
            wb.set_mat_selected_meta(SharedString::from(format!(
                "{} · {} · {}",
                sel.fields
                    .get("site")
                    .cloned()
                    .unwrap_or_else(|| sel.site_code.clone()),
                sel.fields
                    .get("author")
                    .cloned()
                    .unwrap_or_else(|| "未知博主".to_string()),
                sel.fields
                    .get("url")
                    .cloned()
                    .unwrap_or_else(|| sel.local_path.clone()),
            )));
        } else {
            material_tools::select(app, None);
            analysis::select(app, "", "");
            wb.set_mat_selected_key(SharedString::default());
            wb.set_mat_selected_title(SharedString::default());
            wb.set_mat_selected_meta(SharedString::default());
            wb.set_mat_selected_draft(SharedString::default());
        }
    }
}

thread_local! {
    static DESKTOP_WB_STATE: RefCell<Option<Rc<RefCell<DesktopWorkbenchState>>>> = const { RefCell::new(None) };
}

/// Read-only sources for the project picker. Never edit workbench data here.
pub(crate) fn copy_sources() -> Vec<(&'static str, String, String)> {
    DESKTOP_WB_STATE.with(|slot| {
        let state = slot.borrow();
        let Some(st) = state.as_ref().and_then(|v| v.try_borrow().ok()) else {
            return Vec::new();
        };
        let mut rows = Vec::new();
        for pack in &st.persisted.copy_packs {
            for line in &pack.lines {
                rows.push(("文案包", line.clone(), pack.id.clone()));
            }
        }
        for m in &st.persisted.materials {
            let caption = m
                .fields
                .get("caption")
                .filter(|v| !v.trim().is_empty())
                .or_else(|| m.fields.get("title"));
            for text in std::iter::once(&m.study_draft).chain(caption) {
                if !text.trim().is_empty() {
                    rows.push(("素材", text.clone(), m.key.clone()));
                }
            }
        }
        rows
    })
}

type OpenProject = Arc<dyn Fn(&str, bool) -> Result<(), String> + Send + Sync>;

/// Wires the Windows Desktop BK CUT Workbench global (`BkCutWorkbench`) into the live Slint `App`.
pub fn wire(
    app: &App,
    dirs: AppDirs,
    open_project: OpenProject,
    refresh_recents: Arc<dyn Fn() + Send + Sync>,
) {
    let writer = match storage::writer(&dirs.data) {
        Ok(file) => std::sync::Arc::new(file),
        Err(error) => {
            app.global::<BkCutWorkbench>()
                .set_status_notice(error.to_string().into());
            return;
        }
    };
    #[cfg(target_os = "windows")]
    download::tier3::cleanup(&dirs.data, &writer);
    let loaded = DesktopWorkbenchState::load_locked(&dirs.data, writer);
    let state = Rc::new(RefCell::new(loaded));
    if let Some(error) = &state.borrow().load_error {
        // Even registering the quick-project and catalog handlers can run recovery.
        app.global::<BkCutWorkbench>()
            .set_status_notice(error.as_str().into());
        DESKTOP_WB_STATE.with(|slot| *slot.borrow_mut() = None);
        return;
    }
    DESKTOP_WB_STATE.with(|slot| *slot.borrow_mut() = Some(Rc::clone(&state)));
    #[cfg(target_os = "windows")]
    match bridge::start(app, &dirs, &state.borrow()) {
        Ok(()) => crate::phone_service(false),
        Err(e) => log::warn!("手机协同控制面不可用 {e}"),
    }
    tasks::wire(app, state.clone());
    catalog::wire(app, dirs.clone(), state.clone());
    material_tools::wire(
        app,
        dirs.clone(),
        state.clone(),
        open_project.clone(),
        refresh_recents.clone(),
    );
    analysis::wire(
        app,
        dirs.clone(),
        open_project.clone(),
        refresh_recents.clone(),
    );
    quick::wire(
        app,
        &dirs,
        &state,
        Arc::clone(&open_project),
        Arc::clone(&refresh_recents),
    );
    state.borrow().publish(app);

    let wb = app.global::<BkCutWorkbench>();

    macro_rules! save_or_report {
        ($st:ident, $weak:ident) => {
            if let Err(error) = $st.save() {
                if let Some(a) = $weak.upgrade() {
                    $st.publish(&a);
                    a.global::<BkCutWorkbench>()
                        .set_status_notice(SharedString::from(format!(
                            "工作台更改未保存：{error}"
                        )));
                }
                return;
            }
        };
    }

    // View-only callbacks must not serialize and fsync the whole library.
    macro_rules! bind_simple {
        ($cb:ident, $($rest:tt)*) => { bind_simple!(@bind true, $cb, $($rest)*); };
        (@view $cb:ident, $($rest:tt)*) => { bind_simple!(@bind false, $cb, $($rest)*); };
        (@bind $persist:literal, $cb:ident, |$st:ident $(, $arg:ident : $ty:ty)*| $body:block) => {{
            let state = Rc::clone(&state);
            let weak = app.as_weak();
            wb.$cb(move |$($arg: $ty),*| {
                let mut $st = state.borrow_mut();
                $body
                if $persist { save_or_report!($st, weak); }
                if let Some(a) = weak.upgrade() {
                    if $persist { $st.publish(&a); } else { $st.publish_quick(&a); }
                }
            });
        }};
    }

    bind_simple!(on_qc_set_aspect, |st, idx: i32| {
        st.persisted.last_aspect = idx.clamp(0, 4);
    });
    bind_simple!(on_qc_set_custom_size, |st, w: i32, h: i32| {
        st.persisted.last_aspect = 4;
        st.persisted.last_custom_w = (w.max(360) as u32).clamp(360, 3840);
        st.persisted.last_custom_h = (h.max(360) as u32).clamp(360, 3840);
    });
    bind_simple!(on_qc_set_preset, |st, idx: i32| {
        let p = idx.clamp(0, 3);
        let ox = st.style.offset_x;
        let oy = st.style.offset_y;
        st.style = QuickCutStyleParams::for_preset(p);
        st.style.offset_x = ox;
        st.style.offset_y = oy;
        st.persisted.last_preset = p;
        st.persisted.last_wrap = st.style.wrap_mode;
    });
    bind_simple!(on_qc_set_wrap, |st, idx: i32| {
        let w = idx.clamp(0, 3);
        st.style.wrap_mode = w;
        st.persisted.last_wrap = w;
    });
    bind_simple!(@view on_qc_nudge_font_size, |st, delta: f32| {
        st.style.font_size = (st.style.font_size + delta as f64).clamp(0.03, 0.16);
    });
    bind_simple!(@view on_qc_nudge_line_height, |st, delta: f32| {
        st.style.line_height = (st.style.line_height + delta as f64).clamp(0.9, 2.0);
    });
    bind_simple!(@view on_qc_set_align, |st, align: i32| {
        st.style.align = align.clamp(0, 2);
    });
    bind_simple!(@view on_qc_nudge_stroke, |st, delta: f32| {
        st.style.stroke_width = (st.style.stroke_width + delta as f64).clamp(0.0, 0.035);
    });
    bind_simple!(@view on_qc_toggle_shadow, |st| {
        st.style.shadow = !st.style.shadow;
    });
    bind_simple!(@view on_qc_toggle_plate, |st| {
        st.style.plate_enabled = !st.style.plate_enabled;
    });
    bind_simple!(@view on_qc_copy_edited, |st, text: SharedString| {
        st.copy_text = text.to_string();
    });
    bind_simple!(@view on_qc_offset_changed, |st, x: f32, y: f32| {
        st.style.offset_x = (x as f64).clamp(-0.42, 0.42);
        st.style.offset_y = (y as f64).clamp(-0.42, 0.42);
    });
    bind_simple!(@view on_qc_set_copy_fav_only, |st, fav_only: bool| {
        st.copy_fav_only = fav_only;
    });
    bind_simple!(@view on_qc_set_bgm_fav_only, |st, fav_only: bool| {
        st.bgm_fav_only = fav_only;
    });
    bind_simple!(@view on_qc_clear_media, |st| {
        st.selected_media.clear();
    });
    bind_simple!(on_qc_toggle_beat_sync, |st| {
        st.persisted.last_beat_sync = !st.persisted.last_beat_sync;
    });
    bind_simple!(@view on_qc_toggle_batch_mode, |st| {
        st.batch_mode = !st.batch_mode;
    });
    bind_simple!(@view on_qc_select_copy_pack, |st, id: SharedString| {
        if let Some(p) = st.persisted.copy_packs.iter().find(|p| p.id == id.as_str()).cloned() {
            st.active_pack_id = Some(p.id);
            if let Some(first) = p.lines.first() {
                st.copy_text = first.clone();
            }
        }
    });
    bind_simple!(on_qc_pin_copy_pack, |st, id: SharedString| {
        st.persisted.copy_packs =
            toggle_copy_pin(std::mem::take(&mut st.persisted.copy_packs), id.as_str());
    });
    bind_simple!(on_qc_fav_copy_pack, |st, id: SharedString| {
        for p in &mut st.persisted.copy_packs {
            if p.id == id.as_str() {
                p.favorite = !p.favorite;
            }
        }
    });
    bind_simple!(on_qc_move_copy_pack, |st, id: SharedString, delta: i32| {
        st.persisted.copy_packs = move_copy(
            std::mem::take(&mut st.persisted.copy_packs),
            id.as_str(),
            delta,
        );
    });
    bind_simple!(on_qc_delete_copy_pack, |st, id: SharedString| {
        st.persisted.copy_packs.retain(|p| p.id != id.as_str());
        if st.active_pack_id.as_deref() == Some(id.as_str()) {
            st.active_pack_id = None;
        }
    });

    // BGM Library actions + native local preview playback
    bind_simple!(@view on_qc_preview_bgm, |st, id: SharedString| {
        if st.playing_bgm_id.as_deref() == Some(id.as_str()) {
            win_media::stop_bgm();
            st.playing_bgm_id = None;
        } else if let Some(track) = st.persisted.bgm_tracks.iter().find(|t| t.id == id.as_str()).cloned() {
            if win_media::play_bgm(&track.path) {
                st.playing_bgm_id = Some(track.id);
            } else {
                st.playing_bgm_id = None;
            }
        }
    });
    bind_simple!(on_qc_select_bgm, |st, id: SharedString| {
        st.active_bgm_id = Some(id.to_string());
        st.persisted.last_bgm_id = Some(id.to_string());
    });
    bind_simple!(on_qc_clear_bgm, |st| {
        win_media::stop_bgm();
        st.playing_bgm_id = None;
        st.active_bgm_id = None;
        st.persisted.last_bgm_id = None;
    });
    bind_simple!(on_qc_pin_bgm, |st, id: SharedString| {
        st.persisted.bgm_tracks =
            toggle_bgm_pin(std::mem::take(&mut st.persisted.bgm_tracks), id.as_str());
    });
    bind_simple!(on_qc_fav_bgm, |st, id: SharedString| {
        for t in &mut st.persisted.bgm_tracks {
            if t.id == id.as_str() {
                t.favorite = !t.favorite;
            }
        }
    });
    bind_simple!(on_qc_move_bgm, |st, id: SharedString, delta: i32| {
        st.persisted.bgm_tracks = move_bgm(
            std::mem::take(&mut st.persisted.bgm_tracks),
            id.as_str(),
            delta,
        );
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
        if st.playing_bgm_id.as_deref() == Some(id.as_str()) {
            win_media::stop_bgm();
            st.playing_bgm_id = None;
        }
        if let Some(pos) = st
            .persisted
            .bgm_tracks
            .iter()
            .position(|t| t.id == id.as_str())
        {
            // Existing projects and undo history can point at the managed
            // file directly. Removing a library entry must preserve its bytes.
            st.persisted.bgm_tracks.remove(pos);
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
            custom_w: st.persisted.last_custom_w,
            custom_h: st.persisted.last_custom_h,
            preset: st.style.preset,
            wrap: st.style.wrap_mode,
            font_size: st.style.font_size,
            line_height: st.style.line_height,
            align: st.style.align,
            stroke_width: st.style.stroke_width,
            shadow: st.style.shadow,
            plate_enabled: st.style.plate_enabled,
            offset_x: st.style.offset_x,
            offset_y: st.style.offset_y,
            bgm_id: st.active_bgm_id.clone(),
            beat_sync: st.persisted.last_beat_sync,
            pinned: false,
            created_at: now_ms(),
        };
        st.persisted.profiles.insert(0, prof);
        st.persisted.profiles.truncate(20);
    });
    bind_simple!(on_qc_apply_profile, |st, id: SharedString| {
        if let Some(p) = st
            .persisted
            .profiles
            .iter()
            .find(|p| p.id == id.as_str())
            .cloned()
        {
            st.persisted.last_aspect = p.aspect;
            st.persisted.last_custom_w = p.custom_w.clamp(360, 3840);
            st.persisted.last_custom_h = p.custom_h.clamp(360, 3840);
            st.persisted.last_preset = p.preset;
            st.persisted.last_wrap = p.wrap;
            st.style = QuickCutStyleParams {
                preset: p.preset,
                wrap_mode: p.wrap,
                font_size: p.font_size,
                line_height: p.line_height,
                align: p.align,
                stroke_width: p.stroke_width,
                shadow: p.shadow,
                plate_enabled: p.plate_enabled,
                offset_x: p.offset_x,
                offset_y: p.offset_y,
            };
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
        st.persisted.profiles.sort_by(|a, b| {
            b.pinned
                .cmp(&a.pinned)
                .then(b.created_at.cmp(&a.created_at))
        });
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
                .add_filter(
                    "视频与图片",
                    &["mp4", "mov", "mkv", "webm", "png", "jpg", "jpeg", "webp"],
                )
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
            let bytes = match fs::File::open(&file)
                .map_err(|e| e.to_string())
                .and_then(|f| read_import(f, true))
            {
                Ok(b) => b,
                Err(e) => {
                    if let Some(a) = weak.upgrade() {
                        a.global::<BkCutWorkbench>()
                            .set_status_notice(SharedString::from(format!("读取失败: {e}")));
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
                    st.persisted
                        .copy_packs
                        .retain(|p| p.name != name || p.id.starts_with("cloud-copy-"));
                    st.persisted.copy_packs.insert(0, pack);
                    st.persisted.copy_packs =
                        normalize_copies(std::mem::take(&mut st.persisted.copy_packs));
                    save_or_report!(st, weak);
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
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from(notice));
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
            let dest = st.bgm_dir.join(format!("{}.{ext}", short_id("bgm")));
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
                st.persisted.bgm_tracks =
                    normalize_bgms(std::mem::take(&mut st.persisted.bgm_tracks));
                st.active_bgm_id = Some(id.clone());
                st.persisted.last_bgm_id = Some(id);
                save_or_report!(st, weak);
                if let Some(a) = weak.upgrade() {
                    st.publish(&a);
                    a.global::<BkCutWorkbench>()
                        .set_status_notice(SharedString::from(format!(
                            "已导入常用 BGM：{display}"
                        )));
                }
            }
        });
    }

    // Generate real native project (single or batch) and open in Editor!
    {
        let state = Rc::clone(&state);
        let dirs_qc = dirs.clone();
        let open_qc = Arc::clone(&open_project);
        let refresh_qc = Arc::clone(&refresh_recents);
        let weak = app.as_weak();
        wb.on_qc_generate(move |open_assistant: bool| {
            win_media::stop_bgm();
            let mut st = state.borrow_mut();
            st.playing_bgm_id = None;
            let dirs = dirs_qc.clone();
            let projects_dir = resolve_projects_dir(&dirs);
            let aspect = st.persisted.last_aspect;
            let custom_w = st.persisted.last_custom_w;
            let custom_h = st.persisted.last_custom_h;
            let style = st.style.clone();
            let media = st.selected_media.clone();
            let beat_sync = st.persisted.last_beat_sync;
            let active_bgm = st
                .active_bgm_id
                .as_ref()
                .and_then(|id| st.persisted.bgm_tracks.iter().find(|t| t.id == *id))
                .cloned();
            let bgm_path = active_bgm.as_ref().map(|b| b.path.clone());
            let bgm_vol = active_bgm
                .as_ref()
                .map(|b| b.default_volume)
                .unwrap_or(0.25);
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
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from("正在生成真实时间轴工程…"));
            }

            let weak_done = weak.clone();
            let open_done = Arc::clone(&open_qc);
            let refresh_done = Arc::clone(&refresh_qc);
            std::thread::spawn(move || {
                let stamp = short_id("qc");
                let res: Result<(Vec<String>, bool), String> = (|| {
                    if let Some(lines) = batch_lines {
                        let mut created = Vec::new();
                        for (idx, line) in lines.iter().enumerate() {
                            let slice: Vec<String> = if media.is_empty() {
                                Vec::new()
                            } else {
                                (0..media.len())
                                    .map(|k| media[(idx + k) % media.len()].clone())
                                    .collect()
                            };
                            let name = format!("快剪批量-{}-{stamp}", idx + 1);
                            let p = build_desktop_quickcut_project(
                                dirs.clone(),
                                &projects_dir,
                                &name,
                                aspect,
                                custom_w,
                                custom_h,
                                &style,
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
                            custom_w,
                            custom_h,
                            &style,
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
                                refresh_done();
                                if is_batch {
                                    a.global::<BkCutWorkbench>().set_status_notice(
                                        SharedString::from(format!(
                                            "已批量生成 {} 个真实工程，列表已刷新",
                                            paths.len()
                                        )),
                                    );
                                    a.global::<BkCutWorkbench>().set_active_section(0);
                                } else if let Some(first) = paths.first()
                                    && let Err(err) = open_done(first, open_assistant)
                                {
                                    a.global::<BkCutWorkbench>()
                                        .set_status_notice(SharedString::from(err));
                                }
                            }
                            Err(err) => {
                                a.global::<BkCutWorkbench>()
                                    .set_status_notice(SharedString::from(err));
                            }
                        }
                    }
                });
            });
        });
    }

    // ── Material Library callbacks ──
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        let select =
            Rc::new(
                move |key: Option<SharedString>, filter: Option<SharedString>| {
                    let Some(a) = weak.upgrade() else { return };
                    let mut st = state.borrow_mut();
                    st.capture_draft(&a);
                    if let Some(filter) = filter {
                        st.site_filter = filter.to_string();
                        if !st.persisted.materials.iter().any(|m| {
                            m.key == st.selected_mat_key && m.matches_filter(&st.site_filter)
                        }) {
                            st.selected_mat_key.clear();
                        }
                    }
                    if let Some(key) = key {
                        st.selected_mat_key = key.to_string();
                    }
                    save_or_report!(st, weak);
                    st.publish(&a);
                },
            );
        let set_filter = Rc::clone(&select);
        wb.on_mat_set_filter(move |code| set_filter(None, Some(code)));
        wb.on_mat_select(move |key| select(Some(key), None));
    }
    bind_simple!(on_mat_toggle_fav, |st, key: SharedString| {
        for m in &mut st.persisted.materials {
            if m.key == key.as_str() {
                m.favorite = !m.favorite;
            }
        }
    });
    bind_simple!(
        on_mat_save_draft,
        |st, key: SharedString, draft: SharedString| {
            for m in &mut st.persisted.materials {
                if m.key == key.as_str() {
                    m.study_draft = draft.to_string();
                    m.updated_at = now_ms();
                }
            }
        }
    );
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_download(move |key: SharedString| {
            let Some(app) = weak.upgrade() else { return };
            let mut st = state.borrow_mut();
            enqueue(&app, &mut st, key.as_str(), false);
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_retry(move || {
            if let Some(app) = weak.upgrade() {
                enqueue(&app, &mut state.borrow_mut(), "", true);
            }
        });
    }
    #[cfg(target_os = "windows")]
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        let account_weak = weak.clone();
        let platform_dir = state.borrow().bgm_dir.with_file_name("platform-window");
        let account_generation = Arc::new(std::sync::atomic::AtomicU64::new(0));
        wb.on_platform_account(move |site, op| {
            use std::sync::atomic::Ordering;
            let Some(app) = account_weak.upgrade() else {
                return;
            };
            let wb = app.global::<BkCutWorkbench>();
            let Some(domain) = material_browser::home(site.as_str()) else {
                return;
            };
            if op == "open" {
                wb.invoke_mat_browser(format!("https://www.{domain}/").into());
                return;
            }
            let file = if op == "import" {
                let Some(path) = rfd::FileDialog::new()
                    .set_title("导入本站 Cookie 文本")
                    .pick_file()
                else {
                    return;
                };
                Some(path)
            } else {
                None
            };
            let clear = op == "clear";
            let install = op == "tools";
            wb.set_account_status(
                if install {
                    "正在安装并校验备用下载工具…"
                } else {
                    "正在读取平台账号…"
                }
                .into(),
            );
            let root = platform_dir.clone();
            let weak = account_weak.clone();
            let site = site.to_string();
            let generation = account_generation.clone();
            let ticket = generation.fetch_add(1, Ordering::SeqCst) + 1;
            std::thread::spawn(move || {
                let result = (|| {
                    if install {
                        return Some(download::tier3::prepare(root.parent()?.parent()?));
                    }
                    let data = if let Some(file) = file {
                        let mut data = String::new();
                        fs::File::open(file)
                            .ok()?
                            .take(524289)
                            .read_to_string(&mut data)
                            .ok()?;
                        if data.len() > 524288 {
                            return None;
                        }
                        Some(data)
                    } else {
                        None
                    };
                    Some(material_browser::manage(&site, root, clear, data))
                })()
                .unwrap_or("Cookie 文本不可用或超过 512 KiB");
                let _ = slint::invoke_from_event_loop(move || {
                    if generation.load(Ordering::SeqCst) == ticket
                        && let Some(app) = weak.upgrade()
                    {
                        app.global::<BkCutWorkbench>()
                            .set_account_status(result.into());
                    }
                });
            });
        });
        wb.on_mat_browser(move |raw: SharedString| {
            let Some(app) = weak.upgrade() else { return };
            let st = state.borrow();
            let link = if raw.trim().is_empty() {
                st.downloads
                    .links
                    .get(&st.selected_mat_key)
                    .or_else(|| {
                        st.persisted
                            .materials
                            .iter()
                            .find(|m| m.key == st.selected_mat_key)?
                            .fields
                            .get("url")
                    })
                    .cloned()
                    .unwrap_or_default()
            } else {
                raw.to_string()
            };
            let Some((site, _, id, raw_link)) = share_links(&link).into_iter().next() else {
                app.global::<BkCutWorkbench>()
                    .set_status_notice("请粘贴一个平台链接，或先选中作品".into());
                return;
            };
            let Some(mut link) = download::internal_fetch_link(&site, &raw_link) else {
                return;
            };
            if st
                .persisted
                .download_holds
                .get(&site)
                .is_some_and(|n| *n > now_ms())
            {
                app.global::<BkCutWorkbench>()
                    .set_status_notice("平台限流，请在等待时间结束后再试".into());
                return;
            }
            if site == "DY"
                && let Some(public) = download::canonical(
                    &site,
                    &id,
                    link.contains("/note/") || link.contains("/slides/"),
                )
            {
                link = public;
            }
            let initial = format!("{site}-{id}");
            let folder = st.bgm_dir.with_file_name("platform-window");
            let weak = weak.clone();
            std::thread::spawn(move || {
                let failed=weak.clone();
                let result = material_browser::open(site, link, folder, move |selection| {
                    let weak = weak.clone();
                    let initial = initial.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        let Some(app) = weak.upgrade() else { return };
                        DESKTOP_WB_STATE.with(|slot| {
                            let Some(rc) = slot.borrow().clone() else {
                                return;
                            };
                            let mut st = rc.borrow_mut();
                            let before = st.persisted.materials.len();
                            let mut target = None;
                            let source_batch = selection.batch.clone();
                            let site = initial.split('-').next().unwrap_or("");
                            if let Some((count, reason)) = selection.scan {
                                st.persisted.tasks.profile(
                                    site,
                                    count,
                                    &source_batch,
                                    Some(reason),
                                );
                                if st.save().is_err() {
                                    app.global::<BkCutWorkbench>()
                                        .set_status_notice("探测记录保存失败".into());
                                }
                                st.publish(&app);
                                return;
                            }
                            let mut chosen = vec![];
                            let previous = st.persisted.clone();
                            let capture_count = if selection.source.is_none() {
                                selection.links.len()
                            } else {
                                0
                            };
                            for (rank, (url, title)) in
                                selection.links.into_iter().enumerate().rev()
                            {
                                if let Ok(input) = parse_material_link(&url) {
                                    if selection.source.is_some()
                                        && initial.contains("-url:")
                                        && st.persisted.materials.iter().any(|m| m.key == initial)
                                        && !st
                                            .persisted
                                            .materials
                                            .iter()
                                            .any(|m| m.key == format!("{}-{}", input.0, input.2))
                                    {
                                        target = Some(initial.clone());
                                    } else {
                                        let key = add_link(&mut st, input, title);
                                        if let Some(row) =
                                            st.persisted.materials.iter_mut().find(|m| m.key == key)
                                        {
                                            if selection.source.is_none() {
                                                let order = selection
                                                    .ranks
                                                    .get(rank)
                                                    .copied()
                                                    .unwrap_or(rank + 1);
                                                catalog::intake::mark(row, &source_batch, order);
                                                if selection.download && !row.available() {
                                                    chosen.push((key.clone(), order));
                                                }
                                            }
                                        }
                                        target = Some(key);
                                    }
                                }
                            }
                            if capture_count > 0 {
                                st.persisted.tasks.profile(
                                    site,
                                    capture_count,
                                    &source_batch,
                                    None,
                                );
                            }
                            let queue_len = st.downloads.pending.len();
                            chosen.reverse();
                            let (keys, ranks): (Vec<_>, Vec<_>) = chosen
                                .into_iter()
                                .filter(|(k, _)| {
                                    st.downloads.current.as_ref() != Some(k)
                                        && !st.downloads.pending.contains(k)
                                        && !st.persisted.tasks.held(k)
                                })
                                .unzip();
                            let count = keys.len();
                            st.persisted
                                .tasks
                                .queue_ranked(&keys, &source_batch, &ranks);
                            st.downloads.pending.extend(keys);
                            if st.save().is_err() {
                                st.persisted = previous;
                                st.downloads.pending.truncate(queue_len);
                                app.global::<BkCutWorkbench>()
                                    .set_status_notice("无法写入素材清单".into());
                                return;
                            }
                            st.publish(&app);
                            if selection.download {
                                if queue_len == 0 && st.downloads.current.is_none() {
                                    st.downloads.streak.clear();
                                }
                                pump_downloads(&app, &mut st);
                                app.global::<BkCutWorkbench>().set_status_notice(
                                    format!("已收录所选作品 · 新增 {count} 个下载任务").into(),
                                );
                            } else if let (Some(key), Some(source)) = (target, selection.source) {
                                st.downloads.prepared.insert(key.clone(), source);
                                enqueue(&app, &mut st, &key, false);
                                if !st.downloads.pending.contains(&key) {
                                    st.downloads.prepared.remove(&key);
                                }
                            } else {
                                app.global::<BkCutWorkbench>().set_status_notice(
                                    format!(
                                        "新增 {} 条主页作品，可按平台补下载",
                                        st.persisted.materials.len() - before
                                    )
                                    .into(),
                                );
                            }
                        });
                    });
                });
                if result.is_err() {
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(app) = failed.upgrade() {
                            app.global::<BkCutWorkbench>().set_status_notice(
                                "请安装或更新 Microsoft Edge WebView2 Evergreen 运行时（developer.microsoft.com/microsoft-edge/webview2）".into(),
                            );
                        }
                    });
                }
            });
        });
    }
    {
        let weak = app.as_weak();
        wb.on_mat_delete(move |key| {
            if let Some(app) = weak.upgrade() {
                app.global::<BkCutWorkbench>()
                    .invoke_catalog("delete".into(), key);
            }
        });
    }

    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_submit_link(move |raw: SharedString| {
            let mut st = state.borrow_mut();
            let mut bg_fetch: Option<(String, String)> = None;
            let inputs = share_links(raw.as_str());
            let count = inputs.len();
            if count == 0 {
                if let Some(app) = weak.upgrade() {
                    app.global::<BkCutWorkbench>()
                        .set_status_notice("未识别支持的作品链接".into());
                }
                return;
            }
            let before = st.persisted.materials.len();
            let source_batch = format!("粘贴-{}", now_ms());
            let captured_site = inputs
                .first()
                .map(|input| input.0.clone())
                .unwrap_or_default();
            for (rank, input) in inputs.into_iter().enumerate().rev() {
                if url::Url::parse(&input.3)
                    .ok()
                    .is_some_and(|u| download::profile(&input.0, &u).is_some())
                {
                    if count == 1 {
                        if let Some(app) = weak.upgrade() {
                            app.global::<BkCutWorkbench>()
                                .set_status_notice("博主主页请使用「平台窗口」收录作品".into());
                        }
                        return;
                    }
                    continue;
                }
                let raw = download::internal_fetch_link(&input.0, &input.3).unwrap_or_default();
                let held = st
                    .persisted
                    .download_holds
                    .get(&input.0)
                    .is_some_and(|n| *n > now_ms());
                let key = add_link(&mut st, input, String::new());
                if let Some(row) = st.persisted.materials.iter_mut().find(|m| m.key == key) {
                    catalog::intake::mark(row, &source_batch, rank + 1);
                }
                if count == 1 && !held && before < st.persisted.materials.len() {
                    bg_fetch = Some((key, raw));
                }
            }
            let added = st.persisted.materials.len() - before;
            st.persisted
                .tasks
                .capture(&captured_site, added, "分享链接");
            save_or_report!(st, weak);
            let notice = format!(
                "识别 {count} 条链接，新增 {} 条作品",
                st.persisted.materials.len() - before
            );
            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>()
                    .set_mat_link_input(SharedString::default());
                st.publish(&a);
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from(notice));
            }
            drop(st);

            if let Some((fetch_key, fetch_url)) = bg_fetch {
                let weak_meta = weak.clone();
                std::thread::spawn(move || {
                    let head =
                        download::page_head(&fetch_key, &fetch_url).map(|(id, html, fetch)| {
                            let cover = if fetch_key.starts_with("KS-") {
                                download::ks_cover(&html, &id)
                            } else {
                                None
                            };
                            (
                                id,
                                fetch,
                                (!html.is_empty()).then(|| (extract_html_meta(&html), cover)),
                            )
                        });
                    let _ = slint::invoke_from_event_loop(move || {
                        DESKTOP_WB_STATE.with(|slot| {
                            if let Some(rc) = slot.borrow().as_ref() {
                                let mut st = rc.borrow_mut();
                                let mut fetch_key = fetch_key;
                                let fetched = match head {
                                    Ok(data) => Some(data),
                                    Err(
                                        error @ (download::Failure::Wait(_)
                                        | download::Failure::Gate
                                        | download::Failure::Profile),
                                    ) => {
                                        if let Some(idx) = st
                                            .persisted
                                            .materials
                                            .iter()
                                            .position(|m| m.key == fetch_key && !m.available())
                                        {
                                            let site =
                                                st.persisted.materials[idx].site_code.clone();
                                            if error == download::Failure::Profile {
                                                st.downloads.pending.retain(|k| k != &fetch_key);
                                                st.persisted.materials[idx]
                                                    .fields
                                                    .insert("state".into(), error.message().into());
                                            } else {
                                                record_failure(&mut st, &site, idx, error);
                                            }
                                            save_or_report!(st, weak_meta);
                                            if let Some(a) = weak_meta.upgrade() {
                                                st.publish(&a);
                                            }
                                        }
                                        return;
                                    }
                                    Err(_) => None,
                                };
                                if let Some((id, fetch, _)) = &fetched
                                    && fetch_key.contains("-url:")
                                    && st.downloads.current.as_ref() != Some(&fetch_key)
                                    && !st.downloads.pending.contains(&fetch_key)
                                    && !st.persisted.download_failed.contains(&fetch_key)
                                    && let Some((site, _)) = fetch_key.split_once('-')
                                    && let Some(index) = st
                                        .persisted
                                        .materials
                                        .iter()
                                        .position(|m| m.key == fetch_key)
                                {
                                    let canonical = format!("{site}-{id}");
                                    let target =
                                        identify_record(&mut st.persisted.materials, index, id);
                                    if let Some(app) = weak_meta.upgrade() {
                                        migrate_selection(&app, &mut st, &fetch_key, &canonical);
                                    }
                                    let prior = st.downloads.links.remove(&fetch_key);
                                    if let Some(raw) = fetch.clone().or(prior) {
                                        st.downloads.links.insert(canonical.clone(), raw);
                                    } else if !st.persisted.materials[target].available() {
                                        st.downloads.links.remove(&canonical);
                                    }
                                    fetch_key = canonical;
                                    save_or_report!(st, weak_meta);
                                    if let Some(a) = weak_meta.upgrade() {
                                        st.publish(&a);
                                    }
                                }
                                if let Some(rec) = st
                                    .persisted
                                    .materials
                                    .iter_mut()
                                    .find(|m| m.key == fetch_key && !m.available())
                                {
                                    if let Some((_, _, Some(((og_title, og_desc), cover)))) =
                                        fetched
                                    {
                                        if let Some(url) = cover {
                                            rec.fields.insert("cover".into(), url);
                                        }
                                        if let Some(t) = og_title {
                                            rec.fields.insert(
                                                "title".to_string(),
                                                t.chars().take(120).collect(),
                                            );
                                        }
                                        if let Some(d) = og_desc {
                                            rec.fields.insert(
                                                "description".to_string(),
                                                d.chars().take(400).collect(),
                                            );
                                        }

                                        if rec
                                            .fields
                                            .get("state")
                                            .is_some_and(|state| state == "已收录链接")
                                        {
                                            rec.fields.insert(
                                                "state".to_string(),
                                                "已抓元数据".to_string(),
                                            );
                                        }
                                    } else if rec.fields.get("author").map(String::as_str)
                                        == Some("解析中…")
                                    {
                                        rec.fields
                                            .insert("author".to_string(), "仅清单".to_string());
                                    }
                                    rec.updated_at = now_ms();
                                    save_or_report!(st, weak_meta);
                                    if let Some(a) = weak_meta.upgrade() {
                                        st.publish(&a);
                                    }
                                }
                            }
                        });
                    });
                });
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_import_local(move || {
            let Some(files) = rfd::FileDialog::new()
                .add_filter(
                    "媒体素材",
                    &[
                        "mp4", "mov", "mkv", "webm", "m4a", "mp3", "wav", "png", "jpg", "webp",
                    ],
                )
                .pick_files()
            else {
                return;
            };
            let mut st = state.borrow_mut();
            let mut added = 0usize;
            for f in files {
                let path = f.to_string_lossy().into_owned();
                if st
                    .persisted
                    .materials
                    .iter()
                    .chain(&st.persisted.trash)
                    .any(|m| m.local_path == path)
                {
                    continue;
                }
                let title = f
                    .file_stem()
                    .and_then(|s| s.to_str())
                    .unwrap_or("本地素材")
                    .to_string();
                let ext = f
                    .extension()
                    .and_then(|s| s.to_str())
                    .unwrap_or("")
                    .to_ascii_lowercase();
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
                        album_tail: Vec::new(),
                        favorite: false,
                        study_draft: String::new(),
                        fields,
                        updated_at: now_ms(),
                    },
                );
                st.selected_mat_key = key;
                added += 1;
            }
            save_or_report!(st, weak);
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
            let Some(file) = rfd::FileDialog::new()
                .add_filter("BK CUT 作品表 CSV", &["csv"])
                .pick_file()
            else {
                return;
            };
            let notice = match fs::File::open(&file)
                .map_err(|e| e.to_string())
                .and_then(|f| read_import(f, false))
                .and_then(|b| String::from_utf8(b).map_err(|e| e.to_string()))
                .and_then(|t| parse_worktable_csv(&t))
            {
                Ok(records) => {
                    let mut st = state.borrow_mut();
                    let mut added = 0usize;
                    for mut rec in records {
                        if let Some(link) = rec.fields.get_mut("url")
                            && let Some(public) = download::public_link(&rec.site_code, link)
                            && public != *link
                        {
                            st.downloads
                                .links
                                .insert(rec.key.clone(), std::mem::replace(link, public));
                        }
                        if !st
                            .persisted
                            .materials
                            .iter()
                            .chain(&st.persisted.trash)
                            .any(|m| m.key == rec.key)
                        {
                            st.persisted.materials.push(rec);
                            added += 1;
                        }
                    }
                    save_or_report!(st, weak);
                    if let Some(a) = weak.upgrade() {
                        st.publish(&a);
                    }
                    format!("已合并导入 {added} 条作品记录（兼容 Android 导出表）")
                }
                Err(e) => format!("导入失败：{e}"),
            };
            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from(notice));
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
            let (bytes, count) = {
                let st = state.borrow();
                let rows: Vec<_> = st
                    .persisted
                    .materials
                    .iter()
                    .filter(|m| m.matches_filter(&st.site_filter))
                    .cloned()
                    .collect();
                (encode_worktable_csv(&rows), rows.len())
            };
            let notice = match fs::write(&dest, bytes) {
                Ok(()) => {
                    let _ = opener::reveal(&dest);
                    format!("已导出 {count} 条作品到 {}", dest.to_string_lossy())
                }
                Err(e) => format!("导出失败：{e}"),
            };
            if let Some(a) = weak.upgrade() {
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        let weak = app.as_weak();
        wb.on_mat_send_quickcut(move |key: SharedString| {
            let mut st = state.borrow_mut();
            if let Some(a) = weak.upgrade()
                && st.capture_draft(&a)
            {
                save_or_report!(st, weak);
            }
            if let Some(item) = st
                .persisted
                .materials
                .iter()
                .find(|m| m.key == key.as_str())
                .cloned()
            {
                if !item.available() {
                    if let Some(a) = weak.upgrade() {
                        a.global::<BkCutWorkbench>()
                            .set_status_notice("请先下载完整素材再送快剪".into());
                    }
                    return;
                }
                for path in material_tools::selected(&item) {
                    if !st.selected_media.contains(&path) {
                        st.selected_media.push(path);
                    }
                }
                if !item.study_draft.trim().is_empty() {
                    st.copy_text = item.study_draft;
                } else if let Some(t) = item.fields.get("title") {
                    st.copy_text = t.clone();
                }
                if let Some(a) = weak.upgrade() {
                    st.publish(&a);
                    a.global::<BkCutWorkbench>().set_composing(true);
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
            let notice = if let Some(item) = st
                .persisted
                .materials
                .iter()
                .find(|m| m.key == key.as_str())
                .cloned()
            {
                if quick::usable_audio(Path::new(&item.local_path)) {
                    let title = item
                        .fields
                        .get("title")
                        .cloned()
                        .unwrap_or_else(|| item.key.clone());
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
                    st.persisted.bgm_tracks =
                        normalize_bgms(std::mem::take(&mut st.persisted.bgm_tracks));
                    st.active_bgm_id = Some(id.clone());
                    st.persisted.last_bgm_id = Some(id);
                    save_or_report!(st, weak);
                    format!("已将「{title}」存入常用 BGM")
                } else {
                    "当前条目暂无本地音频文件".to_string()
                }
            } else {
                "未找到所选素材".to_string()
            };
            if let Some(a) = weak.upgrade() {
                st.publish(&a);
                a.global::<BkCutWorkbench>()
                    .set_status_notice(SharedString::from(notice));
            }
        });
    }
    {
        let state = Rc::clone(&state);
        wb.on_mat_reveal(move |key: SharedString| {
            let st = state.borrow();
            if let Some(item) = st
                .persisted
                .materials
                .iter()
                .find(|m| m.key == key.as_str())
            {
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
        let refresh_mat = Arc::clone(&refresh_recents);
        let weak = app.as_weak();
        wb.on_mat_one_tap_edit(move |key: SharedString| {
            if let Some(a) = weak.upgrade() {
                let mut st = state.borrow_mut();
                if st.capture_draft(&a) {
                    save_or_report!(st, weak);
                }
            }
            let item = state
                .borrow()
                .persisted
                .materials
                .iter()
                .find(|m| m.key == key.as_str())
                .cloned();
            let Some(item) = item else { return };
            let dirs = dirs_mat.clone();
            let projects_dir = resolve_projects_dir(&dirs);
            if !item.available() {
                if let Some(a) = weak.upgrade() {
                    a.global::<BkCutWorkbench>()
                        .set_status_notice("请先下载完整素材再创建剪辑工程".into());
                }
                return;
            }
            let media = material_tools::selected(&item);
            let title = format!("素材剪辑-{}", now_ms() % 100_000);
            let copy = item.study_draft;
            let weak_done = weak.clone();
            let open_done = Arc::clone(&open_mat);
            let refresh_done = Arc::clone(&refresh_mat);
            std::thread::spawn(move || {
                let style = QuickCutStyleParams::for_preset(0);
                let res = build_desktop_quickcut_project(
                    dirs,
                    &projects_dir,
                    &title,
                    0,
                    1080,
                    1920,
                    &style,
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
                                refresh_done();
                                if let Err(err) = open_done(&path, false) {
                                    a.global::<BkCutWorkbench>()
                                        .set_status_notice(SharedString::from(err));
                                }
                            }
                            Err(err) => {
                                a.global::<BkCutWorkbench>()
                                    .set_status_notice(SharedString::from(err));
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
        let CopyParseResult::TextPack { lines, charset } = parse_copy_bytes(numbered.as_bytes())
        else {
            panic!("expected TextPack");
        };
        assert_eq!(charset, "UTF-8");
        assert_eq!(lines, vec!["第一条开场", "第二条观点", "第三条结尾"]);

        let png = [0x89u8, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
        assert_eq!(parse_copy_bytes(&png), CopyParseResult::ImageMedia("png"));
        assert!(matches!(
            parse_copy_bytes(b"PK\x03\x04\x00\x00"),
            CopyParseResult::BinaryRejected(_)
        ));
        assert!(matches!(
            parse_copy_bytes(b"ab\x00cd"),
            CopyParseResult::BinaryRejected(_)
        ));
    }

    #[test]
    fn wrapping_preserves_punctuation_clusters_and_manual_breaks() {
        assert_eq!(
            wrap_prevent_line_start("晴日漫游！？下一站", 8),
            "晴日漫游！？\n下一站"
        );
        assert_eq!(
            format_by_punctuation("晴日漫游。\n出发", 12),
            "晴日漫游。\n出发"
        );
        assert_eq!(
            format_by_punctuation("晴日漫游！？今天继续出发", 12),
            "晴日漫游！？\n今天继续出发"
        );
    }

    #[test]
    fn wrap_never_starts_line_with_forbidden_punctuation() {
        let sample = "每天拍一条短视频，其实最重要的不是设备多贵，而是持续输出！记住这句话。";
        let out = wrap_prevent_line_start(sample, 16);
        for line in out.lines() {
            let first = line.chars().next().expect("non-empty line");
            assert!(
                !is_forbidden_line_start(first),
                "line started with forbidden char: {line}"
            );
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
        fields.insert(
            "url".into(),
            "https://www.douyin.com/video/7312345678901234567".into(),
        );
        let rec = MaterialRecord {
            key: "DY-7312345678901234567".into(),
            site_code: "DY".into(),
            local_path: String::new(),
            album_tail: Vec::new(),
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
        assert_eq!(
            parsed[0].fields.get("title").map(String::as_str),
            Some("=cmd|' /C calc'!A0")
        );
    }

    #[test]
    fn worktable_recovers_ids_from_shared_links() {
        let rows = parse_worktable_csv(
            "作品链接\nhttps://www.kuaishou.com/fw/photo/abc123?from=share\nhttps://www.kuaishou.com/fw/photo/def456#part",
        ).unwrap();
        assert_eq!(rows[0].key, "KS-abc123");
        assert_eq!(rows[1].key, "KS-def456");
        let csv = String::from_utf8(encode_worktable_csv(&rows)).unwrap();
        let reopened = parse_worktable_csv(&csv).unwrap();
        assert_eq!(reopened[0].key, rows[0].key);
        assert_eq!(reopened[1].fields["site"], "快手");
        assert_eq!(
            parse_worktable_csv("平台,作品编号\nIns,abc123").unwrap()[0].key,
            "IG-abc123"
        );
        assert!(parse_worktable_csv("标题\n无作品编号").is_err());
        assert!(parse_worktable_csv("平台,作品编号\n抖音,7.31E+18").is_err());
        assert!(parse_worktable_csv("作品链接\n\"https://v.douyin.com/abc").is_err());
        let short = "作品链接\nhttps://v.douyin.com/abc/";
        assert_eq!(
            parse_worktable_csv(short).unwrap()[0].key,
            parse_worktable_csv(short).unwrap()[0].key
        );
    }

    #[test]
    fn workbench_bounds_text_import_and_routes_images_by_header() {
        assert!(read_import(std::io::repeat(b'x'), false).is_err());
        assert!(read_import(std::io::repeat(b'x'), true).is_err());
        let png = b"\x89PNG\r\n\x1a\nextra data";
        assert_eq!(read_import(&png[..], true).unwrap().len(), 12);
        assert_eq!(read_import(&b"short"[..], true).unwrap(), b"short");
    }

    #[test]
    fn interrupted_downloads_wait_for_user_and_check_all_pages() {
        let root = std::env::temp_dir().join(short_id("download-queue"));
        let mut state = DesktopWorkbenchState::load(&root);
        state.downloads.current = Some("DY-123".into());
        state.downloads.pending.push_back("KS-abcd".into());
        state.save().unwrap();
        let loaded = DesktopWorkbenchState::load(&root);
        assert!(loaded.downloads.current.is_none() && loaded.downloads.paused);
        assert_eq!(loaded.downloads.pending.len(), 2);
        let mut record = parse_worktable_csv("平台,作品编号\nIns,abc123")
            .unwrap()
            .remove(0);
        record.local_path = loaded.store_file.to_string_lossy().into_owned();
        assert!(record.available());
        record.album_tail.push("missing-page".into());
        assert!(!record.available());
        let first = root.join("first");
        let second = root.join("second");
        fs::write(&first, b"abcd").unwrap();
        fs::write(&second, b"ab").unwrap();
        record.local_path = first.to_string_lossy().into_owned();
        record.album_tail = vec![second.to_string_lossy().into_owned()];
        record.fields.insert("bytes".into(), "6".into());
        record.fields.insert("albumSizes".into(), "4,2".into());
        assert!(record.available());
        fs::write(&first, b"abc").unwrap();
        fs::write(&second, b"abc").unwrap();
        assert!(!record.available());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn android_csv_protected_id_and_platform_scope() {
        let records =
            parse_worktable_csv("平台,作品编号\n抖音,'7312345678901234567\n快手,abcde").unwrap();
        assert_eq!(records[0].key, "DY-7312345678901234567");
        assert_eq!(
            records[0].fields["url"],
            "https://www.douyin.com/video/7312345678901234567"
        );
        let visible: Vec<_> = records
            .into_iter()
            .filter(|m| m.matches_filter("KS"))
            .collect();
        let csv = String::from_utf8(encode_worktable_csv(&visible)).unwrap();
        assert!(csv.contains("abcde") && !csv.contains("7312345678901234567"));
    }

    #[test]
    fn platform_share_hosts_and_work_ids() {
        assert_eq!(
            parse_material_link("https://www.kuaishou.com/fw/long-video/long_123")
                .unwrap()
                .2,
            "long_123"
        );
        let links = share_links(
            "https://v.kuaishouapp.com/abcde https://xhslink.cn/o/abcde https://www.instagram.com/demo/reel/abcde/ https://xhslink.cn.example/o/abcde https://a.kuaishouapp.com/abcde",
        );
        assert_eq!(links.len(), 3);
        assert_eq!(links[0].0, "KS");
        assert_eq!(links[1].0, "XHS");
        assert!(links[0].2.starts_with("url:") && links[1].2.starts_with("url:"));
        assert_eq!(links[2].2, "abcde");
    }

    #[test]
    fn mainland_short_link_repairs_existing_note_without_losing_user_edits() {
        let root = std::env::temp_dir().join(short_id("repair"));
        let mut state = DesktopWorkbenchState::load(&root);
        let id = "1234567890abcdef12345678";
        let note = format!("https://www.xiaohongshu.com/explore/{id}");
        add_link(
            &mut state,
            parse_material_link(&note).unwrap(),
            String::new(),
        );
        state.persisted.materials[0].favorite = true;
        state.persisted.materials[0].study_draft = "已保存的学习稿".into();
        let link = share_links("HTTPS：//xhslink.cn/o/AbC123复制后打开【小红书】")
            .pop()
            .unwrap();
        assert_eq!(link.3, "https://xhslink.cn/o/AbC123");
        add_link(&mut state, link, String::new());
        let target = identify_record(&mut state.persisted.materials, 0, id);
        let row = &state.persisted.materials[target];
        assert_eq!(state.persisted.materials.len(), 1);
        assert!(row.favorite);
        assert_eq!(row.study_draft, "已保存的学习稿");
        assert_eq!(row.fields["url"], "https://xhslink.cn/o/AbC123");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn mixed_share_text_deduplicates_and_keeps_signatures_out_of_disk() {
        let root = std::env::temp_dir().join(short_id("links"));
        let mut state = DesktopWorkbenchState::load(&root);
        let links = share_links(
            "作品 https：//v.douyin.com/sample/，https://v.douyin.com/sample/ https://www.xiaohongshu.com/explore/1234567890abcdef?xsec_token=secret",
        );
        assert_eq!(links.len(), 2);
        for link in links {
            add_link(&mut state, link, String::new());
        }
        let row = state
            .persisted
            .materials
            .iter_mut()
            .find(|m| m.site_code == "XHS")
            .unwrap();
        row.fields.insert(
            "profile".into(),
            "https://www.xiaohongshu.com/user/profile/xyz?xsec_token=secret".into(),
        );
        assert!(
            state
                .downloads
                .links
                .get("XHS-1234567890abcdef")
                .is_some_and(|v| v.contains("secret"))
        );
        state.save().unwrap();
        assert!(
            !fs::read_to_string(&state.store_file)
                .unwrap()
                .contains("secret")
        );
        assert!(
            !String::from_utf8(encode_worktable_csv(&state.persisted.materials))
                .unwrap()
                .contains("secret")
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn download_hold_is_scoped_durable_and_retryable() {
        let root = std::env::temp_dir().join(short_id("holds"));
        let mut state = DesktopWorkbenchState::load(&root);
        state.persisted.materials =
            parse_worktable_csv("平台,作品编号\n快手,abcde\n快手,defgh\nIns,abcde").unwrap();
        state
            .downloads
            .pending
            .extend(["KS-defgh".into(), "IG-abcde".into()]);
        let deadline = now_ms() + 90000;
        record_failure(&mut state, "KS", 0, download::Failure::Wait(deadline));
        state.save().unwrap();
        let loaded = DesktopWorkbenchState::load(&root);
        assert_eq!(loaded.downloads.pending.len(), 1);
        assert_eq!(loaded.downloads.pending[0], "IG-abcde");
        assert_eq!(loaded.persisted.download_failed.len(), 2);
        assert_eq!(loaded.persisted.download_holds["KS"], deadline);
        assert!(loaded.downloads.paused);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn three_consecutive_failures_pause_only_that_site() {
        let root = std::env::temp_dir().join(short_id("streak"));
        let mut state = DesktopWorkbenchState::load(&root);
        state.persisted.materials =
            parse_worktable_csv("平台,作品编号\nIns,abcde\nIns,abcdf\nIns,abcdg\nIns,abcdh")
                .unwrap();
        state.downloads.pending.push_back("IG-abcdh".into());
        for idx in 0..3 {
            assert_eq!(state.downloads.pending.len(), 1);
            record_failure(&mut state, "IG", idx, download::Failure::Unavailable);
        }
        assert!(state.downloads.pending.is_empty());
        assert_eq!(state.persisted.download_failed.len(), 4);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    #[ignore = "explicit public sample only"]
    fn public_work_survives_index_interruption() {
        let root = std::env::temp_dir().join(short_id("bkcut-public"));
        let mut state = DesktopWorkbenchState::load(&root);
        let input = std::env::var("BK_CUT_PUBLIC_TEST_LINK").unwrap();
        let expected = std::env::var("BK_CUT_PUBLIC_TEST_ID").unwrap();
        let link = share_links(&input).into_iter().next().unwrap();
        let key = add_link(&mut state, link, String::new());
        if std::env::var_os("BK_CUT_PUBLIC_TEST_IDENTIFY").is_some() {
            let (id, html, _) =
                download::page_head(&key, &state.persisted.materials[0].fields["url"]).unwrap();
            assert_eq!(id, expected);
            assert!(html.is_empty());
            identify_record(&mut state.persisted.materials, 0, &id);
        }
        let key = state.persisted.materials[0].key.clone();
        let ticket = short_id("original");
        state.downloads.current = Some(key);
        state.persisted.download_ticket = Some(ticket.clone());
        state.save().unwrap();
        let mut record = state.persisted.materials[0].clone();
        if let Some(raw) = state.downloads.links.get(&record.key) {
            record.fields.insert("url".into(), raw.clone());
        }
        let permalink = record.fields["url"].clone();
        let mut reports = 0;
        let mut batch = download::transfer(
            &record,
            &state.bgm_dir.with_file_name("materials"),
            &ticket,
            None,
            &Default::default(),
            |_| reports += 1,
        )
        .unwrap();
        assert!(reports > 0);
        assert_eq!(batch.id, expected);
        eprintln!(
            "verified {}x{} {} ms {} bytes {} files",
            batch.width,
            batch.height,
            batch.ms,
            batch.bytes,
            batch.paths.len()
        );
        if let Ok(expected) = std::env::var("BK_CUT_PUBLIC_TEST_PAGES") {
            assert_eq!(batch.paths.len(), expected.parse::<usize>().unwrap());
        }
        if let Ok(kind) = std::env::var("BK_CUT_PUBLIC_TEST_KIND") {
            assert_eq!(
                if batch.ms > 0 && batch.paths.len() == 1 {
                    "video"
                } else {
                    "album"
                },
                kind
            );
        }
        batch.retain_for_recovery();
        drop(state);
        let recovered = DesktopWorkbenchState::load(&root);
        assert!(recovered.downloads.pending.is_empty());
        assert_eq!(recovered.persisted.materials[0].paths(), batch.paths);
        if matches!(record.site_code.as_str(), "XHS" | "IG")
            && (download::page_id(&record.site_code, &permalink).is_some()
                || download::xhs_short(&permalink))
        {
            assert_eq!(
                recovered.persisted.materials[0].fields["url"],
                download::public_link(&record.site_code, &permalink).unwrap()
            );
        }
        assert!(recovered.persisted.materials[0].available());
        assert!(DesktopWorkbenchState::load(&root).persisted.materials[0].available());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn material_link_enforces_four_platform_allowlist() {
        let (code, _, id, _) =
            parse_material_link("复制 https://www.douyin.com/video/7312345678901234567").unwrap();
        assert_eq!(code, "DY");
        assert_eq!(id, "7312345678901234567");
        assert!(parse_material_link("https://evil.example/video/123").is_err());
        assert!(parse_material_link("https://user:pass@www.douyin.com/video/123").is_err());
    }

    #[test]
    fn workbench_replaces_saved_state_and_preserves_unreadable_data() {
        let root = std::env::temp_dir().join(short_id("bkcut-store"));
        let mut state = DesktopWorkbenchState::load(&root);
        state.save().unwrap();
        state.persisted.last_custom_w = 1440;
        state.save().unwrap();
        assert_eq!(
            DesktopWorkbenchState::load(&root).persisted.last_custom_w,
            1440
        );
        fs::write(&state.store_file, b"{broken").unwrap();
        assert!(DesktopWorkbenchState::load(&root).save().is_err());
        assert_eq!(fs::read(&state.store_file).unwrap(), b"{broken");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn build_desktop_quickcut_project_creates_real_editable_project() {
        let root = std::env::temp_dir().join(format!("bkcut-wb-e2e-{}", short_id("t")));
        let cfg = root.join("config");
        let data = root.join("data");
        let projects = root.join("projects");
        let _ = fs::create_dir_all(&cfg);
        let _ = fs::create_dir_all(&data);
        let dirs = AppDirs { config: cfg, data };
        let missing = root.join("missing.mp4").to_string_lossy().into_owned();
        let failed = build_desktop_quickcut_project(
            dirs.clone(),
            &projects,
            "Missing",
            0,
            1080,
            1920,
            &QuickCutStyleParams::for_preset(0),
            &[missing],
            None,
            0.25,
            1.5,
            false,
            "文案",
        );
        assert!(failed.is_err());
        assert!(!projects.join("Missing").exists());
        fs::create_dir_all(dirs.config.join("recents.json")).unwrap();

        // Test 1: Pure transparent White Stroke preset (preset 0) with custom offset
        let mut s0 = QuickCutStyleParams::for_preset(0);
        s0.offset_x = 0.12;
        s0.offset_y = -0.18;
        let path0 = build_desktop_quickcut_project(
            dirs.clone(),
            &projects,
            "DesktopTransparentTest",
            0,
            1080,
            1920,
            &s0,
            &[],
            None,
            0.25,
            1.5,
            true,
            "每天拍一条短视频，别纠结设备！",
        )
        .expect("preset 0 project creation must succeed");
        assert!(
            Path::new(&path0).is_dir(),
            "project folder must exist on disk"
        );

        // Reopen with real Api and verify frame, transparent text background, and transform
        let mut api = Api::with_dirs(dirs.clone(), Arc::new(|_| {}));
        let opened = dispatch_view(&mut api, json!({ "method": "project.open", "path": path0 }))
            .expect("reopen created project");
        assert_eq!(opened.settings.width, 1080);
        assert_eq!(opened.settings.height, 1920);
        let dur =
            view_duration_sec(&opened).expect("text clip must give positive timeline duration");
        assert!(dur >= 5.9, "expected >= 6.0s beatSync duration, got {dur}");
        let doc = opened.document().expect("valid native document");
        let (title_item, title) = doc
            .items
            .iter()
            .find_map(|(_, it)| match &it.content {
                concat_doc::model::Content::Title(t) => Some((it, t)),
                _ => None,
            })
            .expect("must contain transparent text clip");
        assert!(
            title.plate.is_none(),
            "preset 0 must be 100% pure transparent (no plate)"
        );
        assert!((title_item.picture.offset_x.value - 0.12).abs() < 1e-4);
        assert!((title_item.picture.offset_y.value + 0.18).abs() < 1e-4);
        let _ = dispatch_json(
            &mut api,
            json!({ "method": "project.close", "path": path0, "save": false }),
        );

        // Test 2: Art Frame preset (preset 3) with native finish.plate hairline border & custom 3:4 aspect
        let s3 = QuickCutStyleParams::for_preset(3);
        let path3 = build_desktop_quickcut_project(
            dirs.clone(),
            &projects,
            "DesktopArtFrameTest",
            2,
            1080,
            1440,
            &s3,
            &[],
            None,
            0.25,
            1.5,
            false,
            "文艺楷体细线画框测试。",
        )
        .expect("preset 3 project creation must succeed");
        let opened3 = dispatch_view(&mut api, json!({ "method": "project.open", "path": path3 }))
            .expect("reopen art frame project");
        assert_eq!(opened3.settings.width, 1080);
        assert_eq!(opened3.settings.height, 1440);
        let doc3 = opened3.document().expect("valid art frame document");
        let title3 = doc3
            .items
            .iter()
            .find_map(|(_, it)| match &it.content {
                concat_doc::model::Content::Title(t) => Some(t),
                _ => None,
            })
            .expect("must contain art frame title");
        assert!(
            title3.plate.is_some(),
            "art frame has light translucent plate"
        );
        assert!(
            title3
                .finish
                .as_ref()
                .and_then(|f| f.plate.as_ref())
                .and_then(|p| p.edge)
                .is_some(),
            "art frame must carry native hairline plate edge finish"
        );
        let _ = dispatch_json(
            &mut api,
            json!({ "method": "project.close", "path": path3, "save": false }),
        );

        // Test 3: HTML metadata extractor
        let (t, d) = extract_html_meta(
            r#"<html><head><title>Fallback</title><meta property="og:title" content="门店改造 &amp; 避坑"><meta property="og:description" content="三条实测经验"></head></html>"#,
        );
        assert_eq!(t.as_deref(), Some("门店改造 & 避坑"));
        assert_eq!(d.as_deref(), Some("三条实测经验"));

        let _ = fs::remove_dir_all(&root);
    }
}
