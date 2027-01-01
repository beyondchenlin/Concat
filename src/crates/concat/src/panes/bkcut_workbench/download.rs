// SPDX-License-Identifier: AGPL-3.0-or-later

//! Public work downloads. Each request has a fixed platform and purpose.
//! Never persist a signed CDN address or follow an unchecked redirect.

use super::MaterialRecord;
#[cfg(test)]
use super::short_id;
use concat_media::{DecodeOptions, Decoder, FrameSource};
use regex::Regex;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};
use url::Url;
thread_local! {static CANCEL:std::cell::RefCell<Arc<AtomicBool>>=std::cell::RefCell::default();}
pub(super) fn bind_cancel(flag: Arc<AtomicBool>) {
    CANCEL.with(|c| c.replace(flag));
}
fn check_cancel() -> Result<()> {
    if CANCEL.with(|c| c.borrow().load(Ordering::Acquire)) {
        Err(Cancelled)
    } else {
        Ok(())
    }
}

#[derive(Debug, PartialEq)]
pub(super) enum Failure {
    Cancelled,
    Network,
    #[cfg(target_os = "windows")]
    Runtime,
    Login,
    Gate,
    Wait(u64),
    Restricted,
    NoteUnavailable,
    Profile,
    PostUnavailable,
    Duplicate,
    Invalid,
    Unavailable,
    Storage,
    #[cfg(target_os = "windows")]
    Tools,
    Identity,
    Incomplete,
}
use Failure::*;
type Result<T> = std::result::Result<T, Failure>;
impl Failure {
    pub(super) fn message(&self) -> &'static str {
        match self {
            Wait(_) => "平台限流，请按提示时间重试",
            Restricted => "该作品当前不允许下载",
            NoteUnavailable => "小红书网页暂时无法查看该笔记，请重新分享完整链接或在平台窗口确认",
            Profile => "这是博主主页，请使用「平台窗口」收录作品",
            PostUnavailable => "Instagram 未展示这条作品，请在平台窗口确认链接和登录状态",
            Duplicate => "作品已收录，请从原条目下载",
            Login => "请在平台窗口登录后重试",
            #[cfg(target_os = "windows")]
            Runtime => "平台浏览器启动失败，请检查或修复 WebView2 运行时",
            Network => "网络或代理不可用，请检查系统代理与网络连接",
            Cancelled => "已取消下载",
            Gate => "平台要求登录、验证或稍后再试",
            Invalid => "原片未通过解码或完整性校验",
            Unavailable => "未取得可用的公开下载地址",
            #[cfg(target_os = "windows")]
            Tools => "下载工具安装或校验失败，请检查网络与磁盘空间后重试",
            Storage => "无法保存文件，请检查存储空间",
            Identity => "链接与作品编号不一致",
            Incomplete => "图集页面不完整",
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Page,
    Video,
    Image,
}
fn domain(host: &str, suffix: &str) -> bool {
    host == suffix || host.strip_suffix(suffix).is_some_and(|s| s.ends_with('.'))
}
fn https(url: &Url) -> bool {
    url.scheme() == "https"
        && url.port().is_none()
        && url.username().is_empty()
        && url.password().is_none()
        && url.domain().is_some()
}
fn allowed(site: &str, kind: Kind, url: &Url) -> bool {
    if !https(url) {
        return false;
    }
    let hosts: &[&str] = match (site, kind) {
        ("DY", Kind::Page) => &["douyin.com", "iesdouyin.com"],
        ("DY", Kind::Video) => &[
            "douyinvod.com",
            "zjcdn.com",
            "bytevcloudcdn.com",
            "bytecdn.cn",
            "amemv.com",
            "aweme.snssdk.com",
            "douyin.com",
        ],
        ("DY", Kind::Image) => &["douyinpic.com", "douyinstatic.com", "byteimg.com"],
        ("KS", Kind::Page) if url.domain() == Some("v.kuaishouapp.com") => return true,
        ("KS", Kind::Page) => &["kuaishou.com", "chenzhongtech.com", "gifshow.com"],
        ("KS", Kind::Video) => &[
            "kwaicdn.com",
            "yximgs.com",
            "kwimgs.com",
            "ndcimgs.com",
            "gifshow.com",
            "ksapisrv.com",
        ],
        ("KS", Kind::Image) => &["yximgs.com", "kwimgs.com", "kwaicdn.com"],
        ("XHS", Kind::Page) if matches!(url.domain(), Some("www.rednote.com" | "rednote.com")) => {
            return true;
        }
        ("XHS", Kind::Page) => &["xiaohongshu.com", "xhslink.com", "xhslink.cn"],
        ("XHS", _) => &["xhscdn.com", "rednotecdn.com"],
        ("IG", Kind::Page) => &["instagram.com", "instagr.am"],
        ("IG", _) => &["cdninstagram.com", "fbcdn.net"],
        _ => return false,
    };
    let host = url.domain().unwrap_or_default();
    hosts.iter().any(|s| domain(host, s))
        && (kind == Kind::Page
            || !url.as_str().to_ascii_lowercase().contains("/playwm")
                && !url.path().contains("/watermark/")
                && !url.query_pairs().any(|(k, v)| {
                    matches!(
                        k.to_ascii_lowercase().as_str(),
                        "wm" | "watermark" | "water_mark" | "is_watermark" | "with_watermark"
                    ) && (v == "1" || v.eq_ignore_ascii_case("true"))
                }))
}
fn delegated(site: &str, kind: Kind, from: &Url, status: u16, to: &Url) -> bool {
    if site != "DY"
        || kind != Kind::Video
        || status != 302
        || !https(to)
        || !from
            .domain()
            .unwrap_or_default()
            .ends_with(".douyinvod.com")
    {
        return false;
    }
    let host = to.domain().unwrap_or_default();
    (3..=5).contains(&host.split('.').count())
        && host.split('.').all(|s| {
            !s.is_empty()
                && s.len() <= 63
                && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
        && ["pkoplink.com", "ctydoh.cn", "jspcdn.cn", "sjxydc.com"]
            .iter()
            .any(|d| domain(host, d))
}

pub(super) fn work(site: &str, url: &Url) -> Result<Option<String>> {
    if !allowed(site, Kind::Page, url) {
        return Err(Identity);
    }
    let path = url.path();
    if site == "XHS" && (path == "/404" || path.starts_with("/404/")) {
        if url.query_pairs().any(|(k, v)| k == "error_msg" && gate(&v)) {
            return Err(Gate);
        }
        return Err(NoteUnavailable);
    }
    if path
        .split('/')
        .any(|s| matches!(s, "captcha" | "challenge"))
    {
        return Err(Gate);
    }
    if matches!(
        path.trim_start_matches("/accounts").split('/').nth(1),
        Some("login" | "signin" | "website-login")
    ) {
        return Err(Login);
    }
    let pattern = match site {
        "DY" => r"^/(?:share/)?(?:video|note|slides)/([0-9]{10,24})/?$",
        "KS" => r"^/(?:short-video|photo|fw/photo|fw/long-video|f)/([a-zA-Z0-9_-]{5,80})/?$",
        "XHS" if matches!(url.domain(), Some("www.rednote.com" | "rednote.com")) => {
            r"^/(?:[a-z]{2}(?:-[A-Za-z]{2,4})?/)?(?:explore|discovery/item)/([a-fA-F0-9]{24})/?$"
        }
        "XHS" => r"^/(?:explore|discovery/item|item|user/profile/[^/]+)/([a-fA-F0-9]{16,32})/?$",
        "IG" if path.starts_with("/share/") => return Ok(None),
        "IG" => r"^/(?:[^/]+/)?(?:reels?|p|tv)/([a-zA-Z0-9_-]{5,32})/?$",
        _ => return Err(Identity),
    };
    let mut id = Regex::new(pattern)
        .unwrap()
        .captures(path)
        .map(|c| c[1].to_string());
    if site == "DY" {
        for (_, v) in url.query_pairs().filter(|(k, _)| k == "modal_id") {
            if path.starts_with("/user/")
                && id.is_none()
                && (10..=24).contains(&v.len())
                && v.bytes().all(|b| b.is_ascii_digit())
            {
                id = Some(v.to_string());
            }
            if id.as_deref() != Some(v.as_ref()) {
                return Err(Identity);
            }
        }
    }
    Ok(id)
}

fn public_ip(ip: std::net::IpAddr) -> bool {
    use std::net::IpAddr::*;
    match ip.to_canonical() {
        V4(v) => {
            !v.is_private()
                && !v.is_loopback()
                && !v.is_link_local()
                && !v.is_documentation()
                && !matches!(
                    v.octets(),
                    [0 | 224..=255, ..]
                        | [100, 64..=127, ..]
                        | [192, 0, 0, ..]
                        | [192, 88, 99, ..]
                        | [198, 18..=19, ..]
                )
        }
        V6(v) => {
            matches!(v.segments()[0], 0x2000..=0x3fff)
                && !matches!(v.segments(), [0x2001, 0..=0x1ff | 0xdb8, ..] | [0x2002, ..])
        }
    }
}
fn retry_time(header: &str, now: u64) -> u64 {
    let date = chrono::DateTime::parse_from_rfc2822(header.trim())
        .ok()
        .map(|t| t.timestamp_millis().max(0) as u64);
    let delta = header
        .trim()
        .parse::<u64>()
        .ok()
        .map(|s| now.saturating_add(s.saturating_mul(1000)));
    date.or(delta)
        .unwrap_or_else(|| now.saturating_add(60000))
        .max(now.saturating_add(1000))
}
#[cfg(any(test, target_os = "windows"))]
pub(super) mod capture;
mod dash;
mod network;
#[cfg(target_os = "windows")]
pub(super) mod tier3;
#[cfg(target_os = "windows")]
mod tools;
#[cfg(test)]
use network::local_proxy;
fn request(
    site: &str,
    kind: Kind,
    url: Url,
    referer: &str,
    expected: Option<&str>,
    resume: Option<(u64, &str)>,
) -> Result<(Url, ureq::Response)> {
    request_until(site, kind, url, referer, expected, resume, Purpose::Normal)
}

#[derive(PartialEq, Clone, Copy)]
enum Purpose {
    Normal,
    Identify,
    SyntheticOrigin,
}
impl Purpose {
    fn fallback(self, status: u16) -> bool {
        self == Self::SyntheticOrigin && matches!(status, 401 | 403 | 404)
    }
}
fn request_until(
    site: &str,
    kind: Kind,
    mut url: Url,
    referer: &str,
    expected: Option<&str>,
    resume: Option<(u64, &str)>,
    purpose: Purpose,
) -> Result<(Url, ureq::Response)> {
    let mut edge = false;
    let mut bound = expected.map(str::to_owned);
    for _ in 0..=6 {
        let trusted = edge || allowed(site, kind, &url);
        if !trusted {
            #[cfg(test)]
            eprintln!("download redirect outside approved hosts");
            return Err(Unavailable);
        }
        if kind == Kind::Page
            && let Some(id) = work(site, &url)?
        {
            if bound.as_ref().is_some_and(|k| k != &id) {
                return Err(Identity);
            }
            bound = Some(id);
        }
        check_cancel()?;
        let mut req = network::agent(&url,trusted)?
            .get(url.as_str())
            .set("Accept-Encoding", "identity")
            .set("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/129.0.0.0 Mobile Safari/537.36");
        if kind != Kind::Page {
            req = req.set("Referer", referer)
        }
        if let Some((offset, tag)) = resume {
            req = req
                .set("Range", &format!("bytes={offset}-"))
                .set("If-Range", tag);
        }
        let reply = network::call(req)?;
        check_cancel()?;
        let status = reply.status();
        if purpose.fallback(status) {
            return Err(Unavailable);
        }
        #[cfg(test)]
        eprintln!("download status={status} delegated={edge}");
        if status != 200
            && let Some(value) = reply.header("Retry-After")
        {
            return Err(Wait(retry_time(value, super::now_ms())));
        }
        if status == 429 {
            return Err(Wait(super::now_ms() + 60_000));
        }
        if status == 403 && kind != Kind::Page {
            let mut buf = Vec::new();
            let _ = network::body(reply).take(8192).read_to_end(&mut buf);
            let text = String::from_utf8_lossy(&buf);
            return Err(if gate(&text) || text.contains("SlowDown") {
                Gate
            } else {
                Restricted
            });
        }
        if kind == Kind::Page && matches!(status, 404 | 410) {
            return Err(PostUnavailable);
        }
        if kind == Kind::Page && matches!(status, 401 | 403) {
            let mut body = vec![];
            let _ = network::body(reply).take(8192).read_to_end(&mut body);
            return Err(if verification(&String::from_utf8_lossy(&body)) {
                Gate
            } else {
                Login
            });
        }
        if matches!(status, 401 | 403 | 451) {
            return Err(Gate);
        }
        if resume.is_some() {
            if status == 206 {
                return Ok((url, reply));
            }
            // Never append a full replacement file, a redirect, or a 416 body.
            return Err(Invalid);
        }
        if status == 200 {
            if kind == Kind::Page && work(site, &url)? != bound {
                return Err(Identity);
            }
            return Ok((url, reply));
        }
        if edge || !matches!(status, 301 | 302 | 303 | 307 | 308) {
            if kind != Kind::Page && !matches!(status, 404 | 408 | 410 | 500 | 502 | 503 | 504) {
                return Err(Restricted);
            }
            let mut buf = Vec::new();
            let _ = network::body(reply).take(8192).read_to_end(&mut buf);
            if gate(&String::from_utf8_lossy(&buf)) {
                return Err(Gate);
            }
            return Err(Unavailable);
        }
        let next = url
            .join(reply.header("Location").ok_or(Unavailable)?)
            .map_err(|_| Unavailable)?;
        // Metadata-only short link lookup ends at the first verified note redirect.
        if kind == Kind::Page
            && site == "XHS"
            && xhs_short(url.as_str())
            && profile(site, &next).is_some()
        {
            return Err(Profile);
        }
        if purpose == Purpose::Identify && work(site, &next)?.is_some() {
            return Ok((next, reply));
        }
        edge = delegated(site, kind, &url, status, &next);
        url = next;
    }
    Err(Unavailable)
}

fn number(v: &Value, keys: &[&str]) -> u64 {
    keys.iter()
        .find_map(|k| v[*k].as_u64().or_else(|| v[*k].as_str()?.parse().ok()))
        .unwrap_or(0)
        .min(1_000_000_000)
}
fn field(v: &Value, keys: &[&str]) -> String {
    keys.iter()
        .find_map(|k| match &v[*k] {
            Value::String(s) if !s.is_empty() => Some(s.clone()),
            Value::Number(n) => Some(n.to_string()),
            _ => None,
        })
        .unwrap_or_default()
}
#[derive(Clone, Copy, Default)]
struct Quality {
    w: u64,
    h: u64,
    rate: u64,
    hint: u64,
}
#[derive(Clone)]
struct Route {
    audio: Option<Url>,
    dash_rank: u8,
    synthetic_origin: bool,
    photo_url: bool,
    url: Url,
    quality: Quality,
    direct: bool,
    origin: Option<String>,
}

impl Route {
    fn priority(&self, site: &str) -> (u64, u64, u64) {
        let q = self.quality;
        (
            if site != "DY" {
                0
            } else if q.w.min(q.h) > 0 {
                q.w.min(q.h)
            } else {
                q.hint
            },
            q.w * q.h,
            q.rate,
        )
    }
}
fn excluded(v: &Value) -> bool {
    [
        "is_watermark",
        "isWatermark",
        "is_audio",
        "hidden",
        "mute",
        "watermark",
        "hasWatermark",
        "has_watermark",
    ]
    .iter()
    .any(|k| matches!(&v[*k], Value::Bool(true)) || v[*k] == 1 || v[*k] == "1" || v[*k] == "true")
        || field(v, &["mimeType", "contentType", "type"])
            .to_ascii_lowercase()
            .starts_with("audio")
}
fn quality(label: &str) -> u64 {
    static Q: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    Q.get_or_init(|| {
        Regex::new(
            r"(?i)(?:^|[^0-9])(2160|1440|1080|960|720|576|540|480|360|270|240)p(?:$|[^a-z0-9])",
        )
        .unwrap()
    })
    .captures(label)
    .and_then(|m| m[1].parse().ok())
    .unwrap_or(0)
}
#[derive(Clone)]
struct Part {
    kind: Kind,
    routes: Vec<Route>,
}
impl Part {
    fn new(kind: Kind) -> Self {
        Self {
            kind,
            routes: vec![],
        }
    }
    fn insert(&mut self, site: &str, mut route: Route) {
        if let Some(old) = self.routes.iter_mut().find(|r| r.url == route.url) {
            if route.dash_rank > old.dash_rank {
                old.audio = route.audio.clone();
                old.dash_rank = route.dash_rank;
            }
            old.direct |= route.direct;
            old.synthetic_origin |= route.synthetic_origin;
            old.photo_url |= route.photo_url;
            if old.priority(site) < route.priority(site) {
                old.quality = route.quality;
            }
            return;
        }
        if self.routes.len() < 96 {
            self.routes.push(route);
            return;
        }
        if site != "DY" || self.kind != Kind::Video {
            return;
        }
        let count = self.routes.iter().filter(|r| r.direct).count();
        if let Some(last) = self
            .routes
            .iter_mut()
            .filter(|r| !r.direct || count != 1 || route.direct)
            .min_by_key(|r| r.priority(site))
            && ((route.direct && count == 0) || route.priority(site) > last.priority(site))
        {
            std::mem::swap(last, &mut route);
        }
    }
    fn gather(&mut self, site: &str, v: &Value, q: Quality, direct: bool, depth: u8) {
        if depth > 12 {
            return;
        }
        match v {
            Value::String(s) if s.len() <= 16000 => {
                let raw = s.trim();
                let normalized = if raw.starts_with("//") {
                    format!("https:{raw}")
                } else {
                    raw.to_owned()
                };
                if let Ok(mut url) = Url::parse(&normalized) {
                    if url.scheme() == "http" && url.port().is_none() {
                        let _ = url.set_scheme("https");
                    }
                    // The share page advertises a public playback ID on the share endpoint.
                    // Match the Android route only on the official host and keep the query intact.
                    if site == "DY"
                        && self.kind == Kind::Video
                        && https(&url)
                        && url.domain() == Some("aweme.snssdk.com")
                        && url.path().trim_end_matches('/') == "/aweme/v1/playwm"
                        && url.query_pairs().filter(|(k, _)| k == "video_id").count() == 1
                    {
                        url.set_path("/aweme/v1/play/");
                    }
                    if allowed(site, self.kind, &url) {
                        let mut quality_info = q;
                        if site == "DY" && url.domain() == Some("aweme.snssdk.com") {
                            let ratios: Vec<_> = url
                                .query_pairs()
                                .filter(|(key, _)| key == "ratio")
                                .collect();
                            if let [(_, ratio)] = ratios.as_slice() {
                                let n = quality(ratio);
                                if n != 0 {
                                    quality_info.hint = n;
                                }
                            }
                        }
                        self.insert(
                            site,
                            Route {
                                audio: None,
                                dash_rank: 0,
                                synthetic_origin: false,
                                photo_url: false,
                                origin: None,
                                url,
                                quality: quality_info,
                                direct,
                            },
                        );
                    }
                }
            }
            Value::Array(items) => {
                for item in items.iter().take(128) {
                    self.gather(site, item, q, direct, depth + 1)
                }
            }
            Value::Object(_) => {
                if excluded(v) {
                    return;
                }
                let mut rank = q;
                let w = number(v, &["width", "Width", "videoWidth", "config_width"]);
                let h = number(v, &["height", "Height", "videoHeight", "config_height"]);
                // At the root Douyin declares the dimensions of the work. Its direct playback
                // request can still be 720p. Only trust a size attached to a rendition.
                if w > 0 && h > 0 && !(site == "DY" && self.kind == Kind::Video && depth == 0) {
                    rank.w = w;
                    rank.h = h;
                }
                rank.rate = rank.rate.max(number(
                    v,
                    &[
                        "bit_rate",
                        "bitrate",
                        "bitRate",
                        "avgBitrate",
                        "Bitrate",
                        "BitRate",
                        "videoBitrate",
                    ],
                ));
                if let Some(hint) = [
                    "gear_name",
                    "gearName",
                    "GearName",
                    "ratio",
                    "url_key",
                    "urlKey",
                    "UrlKey",
                    "qualityType",
                    "qualityLabel",
                ]
                .iter()
                .filter_map(|k| v[*k].as_str())
                .map(quality)
                .find(|n| *n > 0)
                {
                    rank.hint = hint;
                }
                let fields: &[&str] = if self.kind == Kind::Image {
                    &[
                        "originImage",
                        "origin_image",
                        "displayImage",
                        "display_image",
                        "urls",
                        "imageUrls",
                        "urlDefault",
                        "url_default",
                        "url_list",
                        "urlList",
                        "url",
                        "src",
                        "display_url",
                        "infoList",
                        "info_list",
                        "url_pre",
                        "thumbnail_src",
                        "urlPre",
                    ]
                } else {
                    &[
                        "play_addr",
                        "PlayAddr",
                        "play_addr_bytevc1",
                        "playAddrBytevc1",
                        "bitrateInfo",
                        "bit_rate_list",
                        "UrlList",
                        "playAddr",
                        "play_addr_h264",
                        "play_addr_265",
                        "playAddrH264",
                        "playAddr265",
                        "bit_rate",
                        "bitRate",
                        "bitRateList",
                        "url_list",
                        "urlList",
                        "url",
                        "masterUrl",
                        "master_url",
                        "backup_urls",
                        "backup_url",
                        "backupUrls",
                        "backupUrl",
                        "mainUrl",
                        "playUrl",
                        "representation",
                        "adaptationSet",
                        "h264",
                        "h265",
                        "json",
                        "hevc",
                        "av1",
                        "src",
                    ]
                };
                for k in fields {
                    if let Some(child) = v.get(k) {
                        if *k == "adaptationSet" && dash::adaptation(site, child, self) {
                            continue;
                        }
                        if *k == "json" && child.is_string() {
                            self.gather(site, &unpack(child), rank, direct, depth + 1);
                            continue;
                        }
                        self.gather(
                            site,
                            child,
                            rank,
                            direct
                                && !matches!(
                                    *k,
                                    "bit_rate"
                                        | "bitRate"
                                        | "bitRateList"
                                        | "bitrateInfo"
                                        | "bit_rate_list"
                                        | "play_addr_h264"
                                        | "play_addr_bytevc1"
                                        | "playAddrBytevc1"
                                        | "playAddrH264"
                                ),
                            depth + 1,
                        );
                    }
                }
            }
            _ => {}
        }
    }
    fn sort(&mut self, site: &str) {
        if site == "DY" && self.kind == Kind::Video {
            self.routes.sort_by_key(|r| {
                std::cmp::Reverse((
                    r.synthetic_origin,
                    r.photo_url,
                    r.dash_rank,
                    r.priority(site),
                ))
            });
            let mut playback = None;
            for r in &mut self.routes {
                if r.url.domain() != Some("aweme.snssdk.com")
                    || r.url.path().trim_end_matches('/') != "/aweme/v1/play"
                {
                    continue;
                }
                let args: Vec<_> = r.url.query_pairs().collect();
                let ids: Vec<_> = args.iter().filter(|(k, _)| k == "video_id").collect();
                if let [(_, id)] = ids.as_slice()
                    && (8..=128).contains(&id.len())
                    && id
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
                {
                    playback.get_or_insert(id.to_string());
                }
            }
            if let Some(id) = playback {
                for line in ["0", "1"] {
                    let url=Url::parse(&format!("https://aweme.snssdk.com/aweme/v1/play/?video_id={id}&ratio=1080p&line={line}")).unwrap();
                    if !self.routes.iter().any(|r| {
                        ["video_id", "ratio", "line"].iter().all(|k| {
                            r.url.domain() == url.domain()
                                && r.url.query_pairs().find(|(n, _)| n == *k)
                                    == url.query_pairs().find(|(n, _)| n == *k)
                        })
                    }) {
                        self.routes.push(Route {
                            audio: None,
                            dash_rank: 0,
                            synthetic_origin: false,
                            photo_url: false,
                            origin: None,
                            url,
                            quality: Quality {
                                hint: 1080,
                                ..Default::default()
                            },
                            direct: false,
                        })
                    }
                }
            }
        }
        self.routes.sort_by_key(|r| {
            std::cmp::Reverse((
                r.synthetic_origin,
                r.photo_url,
                r.dash_rank,
                r.priority(site),
            ))
        });
        if self.kind == Kind::Image {
            self.routes.truncate(8)
        } else if site == "KS" && self.routes.len() > 4 {
            let direct = self.routes[4..].iter().find(|r| r.direct).cloned();
            self.routes.truncate(4);
            self.routes.extend(direct);
        }
    }
}

fn unpack(v: &Value) -> Value {
    v.as_str()
        .filter(|s| s.len() < 1_000_000)
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or(Value::Null)
}
fn origin_url(key: &str) -> Option<Url> {
    let key = key.trim_start_matches('/');
    if key.is_empty()
        || key.len() > 2048
        || key.contains("..")
        || !key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"/_-.".contains(&b))
        || key.split('/').any(|s| s == "." || s.is_empty())
    {
        return None;
    }
    let url = Url::parse(&format!("https://sns-video-bd.xhscdn.com/{key}")).ok()?;
    allowed("XHS", Kind::Video, &url).then_some(url)
}
fn variants(site: &str, v: &Value, part: &mut Part) {
    if excluded(v) {
        return;
    }
    if let Some(xml) = v["video_dash_manifest"]
        .as_str()
        .or_else(|| v["dash_info"]["video_dash_manifest"].as_str())
    {
        dash::mpd(site, xml, part);
    }
    let fields: &[&str] = match site {
        "DY" => &["video"],
        "KS" => &[
            "mainMvUrls",
            "mainMvUrl",
            "photoUrl",
            "photoH265Url",
            "srcUrl",
            "playUrl",
        ],
        "IG" => &["video_versions", "video_url", "videoUrl"],
        _ => &[],
    };
    for name in fields {
        if *name == "photoUrl" {
            let mut photo = Part::new(Kind::Video);
            photo.gather(site, &v[*name], Quality::default(), true, 0);
            for mut r in photo.routes {
                r.photo_url = true;
                part.insert(site, r)
            }
        } else {
            part.gather(site, &v[*name], Quality::default(), true, 0)
        }
    }
    if site == "XHS" {
        let video = &v["video"];
        if let Some(url) = [
            &video["consumer"]["originVideoKey"],
            &video["originVideoKey"],
            &video["consumer"]["origin_video_key"],
            &v["originVideoKey"],
        ]
        .into_iter()
        .find_map(|v| v.as_str().and_then(origin_url))
        {
            part.insert(
                site,
                Route {
                    url,
                    audio: None,
                    dash_rank: 0,
                    synthetic_origin: true,
                    photo_url: false,
                    direct: true,
                    quality: Quality::default(),
                    origin: None,
                },
            );
        }
        part.gather(
            site,
            &v["video"]["media"]["stream"],
            Quality::default(),
            false,
            0,
        )
    }
    if site == "KS" {
        let raw = v
            .get("manifest")
            .filter(|m| !m.is_null())
            .unwrap_or(&v["videoResource"]);
        let manifest = unpack(raw);
        part.gather(
            site,
            if manifest.is_null() { raw } else { &manifest },
            Quality::default(),
            false,
            0,
        )
    }
}
struct Scan<'a> {
    site: &'a str,
    id: &'a str,
    forwarded: bool,
    remaining: usize,
    expected: usize,
    xhs_video: bool,
    album: Vec<Part>,
    video: Part,
}
impl Scan<'_> {
    fn inspect(&mut self, v: &Value, parent: Option<&Value>) -> Result<()> {
        let site = self.site;
        let mut count = [
            "image_count",
            "imageCount",
            "carousel_media_count",
            "pageCount",
        ]
        .iter()
        .map(|k| number(v, &[k]))
        .max()
        .unwrap_or_default();
        let xhs_kind = v["type"].as_str().unwrap_or("");
        if site == "XHS" && xhs_kind.eq_ignore_ascii_case("video") {
            self.xhs_video = true;
        }
        let mut rows = None;
        let params = v.get("ext_params").unwrap_or(&v["extParams"]);
        let ext = unpack(params);
        let mut hosts = None;
        let ext = if ext.is_null() { params } else { &ext };
        let raw = if ext.get("atlas").is_some() {
            &ext["atlas"]
        } else {
            v.get("atlas")
                .or_else(|| parent.and_then(|p| p.get("atlas")))
                .unwrap_or(&Value::Null)
        };
        let decoded = unpack(raw);
        let atlas = if decoded.is_null() { raw } else { &decoded };
        let atlas = atlas
            .get("atlasInfo")
            .or_else(|| v.get("atlasInfo"))
            .unwrap_or(atlas);
        let inner = unpack(atlas);
        let atlas = if inner.is_null() { atlas } else { &inner };
        match site {
            "IG" => {
                let children = &v["edge_sidecar_to_children"];
                count = count.max(number(children, &["count"]));
                rows = v["carousel_media"]
                    .as_array()
                    .or_else(|| children["edges"].as_array());
                if v["media_type"] == 8
                    || v["__typename"]
                        .as_str()
                        .is_some_and(|s| s.ends_with("GraphSidecar"))
                {
                    count = count.max(2);
                } else if rows.is_none()
                    && (v["is_video"] == false
                        || v["media_type"] == 1
                        || v["__typename"] == "GraphImage")
                {
                    count = count.max(1);
                }
            }
            "KS" => {
                count = count.max(number(atlas, &["count", "photoCount"]));
                rows = atlas.as_array().or_else(|| {
                    ["list", "images", "photoList", "atlas"]
                        .iter()
                        .find_map(|k| atlas[*k].as_array())
                });
                hosts = [atlas, ext].into_iter().find_map(|a| {
                    ["cdn", "cdnList", "cdn_list"]
                        .iter()
                        .find_map(|k| a[*k].as_array())
                });
                if v["photoType"] == "ATLAS" || v["photoType"] == "VERTICAL_ATLAS" {
                    count = count.max(atlas["size"].as_array().map_or(0, |a| a.len() as u64));
                    count = count.max(1);
                    rows = rows
                        .or_else(|| v["atlasList"].as_array())
                        .or_else(|| v["images"].as_array())
                        .or_else(|| v["photoList"].as_array())
                }
                if v["photoType"] == "SINGLE_PICTURE" || v["singlePicture"] == true {
                    count = count.max(1);
                }
            }
            "DY" => {
                rows = v["images"]
                    .as_array()
                    .or_else(|| v["imageList"].as_array())
                    .or_else(|| v["imagePostInfo"]["images"].as_array())
                    .or_else(|| v["image_post_info"]["images"].as_array())
            }
            "XHS"
                if !xhs_kind.eq_ignore_ascii_case("video")
                    && (v["video"].as_object().is_none_or(|m| m.is_empty())
                        || xhs_kind.eq_ignore_ascii_case("normal")) =>
            {
                rows = v["imageList"]
                    .as_array()
                    .or_else(|| v["image_list"].as_array())
            }
            _ => count = 0,
        }
        if count > 100 || rows.is_some_and(|r| r.len() > 100) {
            return Err(Incomplete);
        }
        let entries: &[Value] = match rows {
            Some(list) => list,
            None if count == 1 && matches!(site, "IG" | "KS") => std::slice::from_ref(v),
            _ => &[],
        };
        self.expected = self.expected.max(count as usize).max(entries.len());
        if !entries.is_empty() && entries.len() == self.expected {
            let mut parts = Vec::new();
            for item in entries {
                let item = item.get("node").unwrap_or(item);
                let video = site == "IG"
                    && (item["is_video"] == true
                        || item["media_type"] == 2
                        || item["__typename"] == "GraphVideo"
                        || !item["video_versions"].is_null()
                        || item["video_url"].is_string()
                        || item["videoUrl"].is_string());
                let mut page = Part::new(if video { Kind::Video } else { Kind::Image });
                if video {
                    variants(site, item, &mut page)
                } else {
                    if site == "IG" {
                        page.gather(
                            site,
                            &item["image_versions2"]["candidates"],
                            Quality::default(),
                            false,
                            0,
                        );
                        page.gather(
                            site,
                            &item["display_resources"],
                            Quality::default(),
                            false,
                            0,
                        );
                    }
                    if site == "XHS" {
                        for k in ["urlDefault", "url_default"] {
                            page.gather(site, &item[k], Quality::default(), false, 0);
                        }
                        if let Some(full) = item["infoList"]
                            .as_array()
                            .or_else(|| item["info_list"].as_array())
                            .and_then(|a| {
                                a.iter().find(|v| {
                                    v["imageScene"] == "WB_DFT" || v["image_scene"] == "WB_DFT"
                                })
                            })
                        {
                            page.gather(site, full, Quality::default(), false, 0);
                        }
                    }
                    if site == "KS" {
                        page.gather(site, &item["cdnList"], Quality::default(), false, 0);
                        page.gather(site, &item["cdn"], Quality::default(), false, 0);
                        page.gather(site, &item["imageUrls"], Quality::default(), false, 0);
                        page.gather(site, &item["coverUrls"], Quality::default(), false, 0);
                        page.gather(site, &item["webpCoverUrls"], Quality::default(), false, 0);
                        let path = item
                            .as_str()
                            .or_else(|| item["path"].as_str())
                            .or_else(|| item["url"].as_str())
                            .or_else(|| item["src"].as_str())
                            .unwrap_or("");
                        if !path.is_empty() && !path.contains(':') && !path.starts_with("//") {
                            for server in hosts.into_iter().flatten().take(8) {
                                let host = server
                                    .as_str()
                                    .or_else(|| server["cdn"].as_str())
                                    .or_else(|| server["host"].as_str())
                                    .unwrap_or("");
                                if host
                                    .bytes()
                                    .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-')
                                {
                                    let value = Value::String(format!(
                                        "https://{host}/{}",
                                        path.trim_start_matches('/')
                                    ));
                                    page.gather(site, &value, Quality::default(), false, 0);
                                }
                            }
                        }
                    }
                    page.gather(site, item, Quality::default(), false, 0)
                }
                page.sort(site);
                parts.push(page);
            }
            if parts.iter().all(|p| !p.routes.is_empty()) {
                self.album = parts;
            }
        }
        variants(site, v, &mut self.video);
        Ok(())
    }
    fn walk(&mut self, v: &Value, depth: u32, parent: Option<&Value>) -> Result<()> {
        if depth > 40 || self.remaining == 0 {
            return Ok(());
        }
        self.remaining -= 1;
        if let Some(map) = v.as_object() {
            let keys: &[&str] = match self.site {
                "DY" => &["aweme_id", "awemeId", "id"],
                "KS" => &["photoId", "photo_id", "id"],
                "XHS" => &["noteId", "note_id", "id"],
                _ => &["shortcode", "code", "id"],
            };
            let forwarded = self.forwarded && self.site == "KS" && {
                let raw = field(v, &["photoId"]);
                let query = v["share_info"].as_str().unwrap_or("");
                let ids: Vec<_> = url::form_urlencoded::parse(query.as_bytes())
                    .filter(|(k, _)| k == "photoId")
                    .collect();
                (10..=24).contains(&raw.len())
                    && raw.bytes().all(|b| b.is_ascii_digit())
                    && ["mainMvUrls", "photoType", "ext_params"]
                        .iter()
                        .any(|k| v.get(k).is_some())
                    && query.len() <= 4096
                    && ids.len() == 1
                    && ids[0].1 == self.id
            };
            if self.site == "XHS"
                && let Some(note) = v["noteDetailMap"][self.id]
                    .get("note")
                    .or_else(|| v["noteDetailMap"][self.id].get("noteData"))
                    .filter(|n| n.is_object())
            {
                let child = field(note, keys);
                if !child.is_empty() && child != self.id {
                    return Err(Identity);
                }
                if child.is_empty() {
                    self.inspect(note, None)?;
                }
            }
            if field(v, keys) == self.id || forwarded {
                self.inspect(v, parent)?;
                if self.site == "XHS"
                    && let Some(card) = v.get("note_card").or_else(|| v.get("noteCard"))
                {
                    let child = field(card, keys);
                    if child.is_empty() || child == self.id {
                        self.inspect(card, None)?;
                    }
                }
            }
            for (key, value) in map {
                self.walk(value, depth + 1, (key == "photo").then_some(v))?
            }
        } else if let Some(list) = v.as_array() {
            for value in list {
                self.walk(value, depth + 1, None)?
            }
        }
        Ok(())
    }
}
fn verification(body: &str) -> bool {
    let lower = body.to_lowercase();
    [
        "captcha",
        "challenge_required",
        "too many requests",
        "操作频繁",
        "访问受限",
        "验证后继续",
        "请输入验证码",
        "人机验证",
        "安全验证",
        "请完成验证",
        "访问过于频繁",
    ]
    .iter()
    .any(|v| lower.contains(v))
}
fn gate(body: &str) -> bool {
    let lower = body.to_lowercase();
    [
        "captcha",
        "challenge_required",
        "login_required",
        "sign in to continue",
        "log in to continue",
        "too many requests",
        "操作频繁",
        "访问受限",
        "验证后继续",
        "请输入验证码",
        "登录后才能",
        "人机验证",
        "安全验证",
        "请完成验证",
        "请先登录",
        "访问过于频繁",
    ]
    .iter()
    .any(|s| lower.contains(s))
}

fn page_metadata(site: &str, id: &str, public: &str, page: &Url) -> Result<(bool, Option<String>)> {
    let tag = Regex::new(r"(?is)<(?:link|meta)\b[^>]+>").unwrap();
    let attribute = Regex::new(r#"(?is)\s([a-z:]+)\s*=\s*(?:"([^"]*)"|'([^']*)')"#).unwrap();
    let mut confirmed = false;
    let mut ambiguous = false;
    let mut media = None;
    for node in tag
        .find_iter(public)
        .filter(|m| m.len() <= 20_000)
        .take(512)
    {
        let values: std::collections::BTreeMap<_, _> = attribute
            .captures_iter(node.as_str())
            .filter_map(|a| {
                let value = a
                    .get(2)
                    .or_else(|| a.get(3))?
                    .as_str()
                    .replace("&amp;", "&");
                Some((a[1].to_ascii_lowercase(), value))
            })
            .collect();
        let property = values
            .get("property")
            .map(|s| s.to_ascii_lowercase())
            .unwrap_or_default();
        let candidate = if values
            .get("rel")
            .is_some_and(|s| s.eq_ignore_ascii_case("canonical"))
        {
            values.get("href")
        } else if property == "og:url" {
            values.get("content")
        } else {
            None
        };
        if let Some(value) = candidate {
            let url = page.join(value).map_err(|_| Identity)?;
            if work(site, &url)?.as_deref() != Some(id) {
                return Err(Identity);
            }
            confirmed = true;
        }
        if matches!(
            property.as_str(),
            "og:video" | "og:video:url" | "og:video:secure_url"
        ) && let Some(link) = values.get("content")
        {
            if media.as_ref().is_some_and(|old| old != link) {
                ambiguous = true;
            }
            media = Some(link.clone());
        }
    }
    Ok((
        confirmed,
        if confirmed && !ambiguous && site != "DY" {
            media
        } else {
            None
        },
    ))
}

pub(super) fn canonical(site: &str, id: &str, album: bool) -> Option<String> {
    let link = match site {
        "DY" if album => format!("https://www.douyin.com/note/{id}"),
        "DY" => format!("https://www.douyin.com/video/{id}"),
        "KS" => format!("https://www.kuaishou.com/short-video/{id}"),
        "IG" => format!("https://www.instagram.com/p/{id}/"),
        "XHS" => format!("https://www.xiaohongshu.com/explore/{id}"),
        _ => return None,
    };
    (work(site, &Url::parse(&link).ok()?).ok()?.as_deref() == Some(id)).then_some(link)
}

#[cfg(test)]
fn parse(site: &str, id: &str, html: &str) -> Result<Vec<Part>> {
    parse_page(site, id, html, "")
}
// The XHS state assignment can include non-JSON values (e.g. new Map())
// outside the note. Read only the JSON map, never evaluate the page script.
fn note_map(data: &str) -> Option<Value> {
    let strings = Regex::new(r#""(?:\\.|[^"\\])*""#).unwrap();
    for token in strings.find_iter(data) {
        if token.as_str() != r#""noteDetailMap""# {
            continue;
        }
        let Some(rest) = data[token.end()..].trim_start().strip_prefix(':') else {
            continue;
        };
        let map = serde_json::Deserializer::from_str(rest)
            .into_iter::<Value>()
            .next()?
            .ok()?;
        return map
            .is_object()
            .then(|| serde_json::json!({"noteDetailMap":map}));
    }
    None
}

#[cfg(test)]
fn parse_page(site: &str, id: &str, html: &str, path: &str) -> Result<Vec<Part>> {
    let host = match site {
        "DY" => "www.douyin.com",
        "IG" => "www.instagram.com",
        "XHS" => "www.xiaohongshu.com",
        _ => "www.kuaishou.com",
    };
    parse_work_page(
        site,
        id,
        html,
        &Url::parse(&format!("https://{host}{path}")).unwrap(),
    )
}

fn parse_work_page(site: &str, id: &str, html: &str, page: &Url) -> Result<Vec<Part>> {
    let path = page.path();
    if site == "IG"
        && html.contains(r#""pageID":"httpErrorPage""#)
        && html.contains("PolarisErrorRoot")
    {
        return Err(PostUnavailable);
    }
    let mut scan = Scan {
        site,
        id,
        forwarded: path.starts_with("/fw/photo/") || path.starts_with("/fw/long-video/"),
        remaining: 40000,
        expected: 0,
        xhs_video: false,
        album: vec![],
        video: Part::new(Kind::Video),
    };
    let tags = Regex::new(r"(?is)<script\b([^>]*)>(.*?)</script\s*>").unwrap();
    let public = tags.replace_all(html, " ");
    if (public.len() < 4096 && gate(&public))
        || Regex::new(r"(?is)<title[^>]*>(.*?)</title>")
            .unwrap()
            .captures(&public)
            .is_some_and(|c| gate(&c[1]))
    {
        return Err(if verification(&public) { Gate } else { Login });
    }
    if Regex::new(r#"(?is)<iframe\b[^>]*src=[^>]*captcha|<input\b[^>]*type\s*=\s*["']?password\b|<title[^>]*>\s*(?:登录|log ?in|sign ?in)(?:\s*[-|·].*)?</title>"#).unwrap().is_match(&public){return Err(if verification(&public){Gate}else{Login});}
    let (confirmed, declared) = page_metadata(site, id, &public, page)?;
    let mut linked = None;
    let undefined = Regex::new(r":\s*undefined\s*([,}])").unwrap();
    for c in tags.captures_iter(html).take(512) {
        let mut raw = c[2].trim().to_string();
        if c[1].contains("RENDER_DATA") && raw.starts_with('%') {
            raw = percent_encoding::percent_decode_str(&raw)
                .decode_utf8_lossy()
                .into_owned()
        }
        let Some(start) = raw.find(['{', '[']) else {
            continue;
        };
        if start > 160
            || (start != 0
                && ![
                    "ROUTER_DATA",
                    "INIT_STATE",
                    "INITIAL_STATE",
                    "__SETUP_SERVER_STATE__",
                    "APOLLO_STATE",
                    "_sharedData",
                ]
                .iter()
                .any(|f| raw[..start].contains(f)))
        {
            continue;
        }
        let data = &raw[start..];
        // A page can append more JS after a JSON assignment. Never evaluate that JS.
        let decode = |s: &str| {
            serde_json::Deserializer::from_str(s)
                .into_iter::<Value>()
                .next()
                .and_then(|v| v.ok())
        };
        if let Some(value) = decode(data).or_else(|| {
            let clean = undefined.replace_all(data, ":null$1");
            decode(&clean).or_else(|| {
                (site == "XHS" && raw[..start].contains("INITIAL_STATE"))
                    .then(|| note_map(&clean))
                    .flatten()
            })
        }) {
            if confirmed
                && site == "IG"
                && path.contains("/p/")
                && c[1].contains("application/ld+json")
                && value["@type"] == "ImageObject"
            {
                let main = &value["mainEntityOfPage"];
                let owner = if main.is_object() {
                    field(main, &["@id", "url"])
                } else {
                    field(&value, &["mainEntityOfPage", "url", "@id"])
                };
                if Url::parse(&owner)
                    .ok()
                    .and_then(|u| work(site, &u).ok().flatten())
                    .as_deref()
                    == Some(id)
                {
                    let mut part = Part::new(Kind::Image);
                    part.gather(site, &value["contentUrl"], Quality::default(), false, 0);
                    if !part.routes.is_empty() {
                        linked = Some(part);
                    }
                }
            }
            scan.walk(&value, 0, None)?
        }
        if scan.remaining == 0 {
            break;
        }
    }
    // A summary may contain only the poster of a video from the same note.
    if scan.xhs_video && scan.expected == 1 {
        scan.expected = 0;
    }
    if scan.expected > 0 {
        return if scan.album.len() == scan.expected {
            Ok(scan.album)
        } else {
            Err(Incomplete)
        };
    }
    if scan.video.routes.is_empty() {
        if let Some(image) = linked {
            return Ok(vec![image]);
        }
        if let Some(source) = declared {
            scan.video
                .gather(site, &Value::String(source), Quality::default(), true, 0);
        }
        if scan.video.routes.is_empty() {
            return Err(Unavailable);
        }
    }
    scan.video.sort(site);
    Ok(vec![scan.video])
}

const MAX: u64 = 512 * 1024 * 1024;
struct Verified {
    ext: &'static str,
    w: u32,
    h: u32,
    ms: u64,
    bytes: u64,
}
#[cfg(any(test, target_os = "windows"))]
pub(super) fn validate_blob(path: &Path, kind: &str, ext: &str, bytes: u64) -> bool {
    let mut head = [0; 16];
    if fs::File::open(path)
        .and_then(|mut f| f.read_exact(&mut head))
        .is_err()
    {
        return false;
    }
    if kind == "audio" {
        let magic = match ext {
            "m4a" => &head[4..8] == b"ftyp",
            "wav" => head.starts_with(b"RIFF") && &head[8..12] == b"WAVE",
            "flac" => head.starts_with(b"fLaC"),
            "mp3" => head.starts_with(b"ID3") || head[0] == 255 && head[1] & 224 == 224,
            "aac" => head[0] == 255 && head[1] & 246 == 240,
            _ => false,
        };
        return magic
            && concat_media::probe(path)
                .is_ok_and(|p| p.audio.is_some() && p.video.is_none() && p.duration.is_some())
            && concat_media::AudioDecoder::open(path, &Default::default())
                .and_then(|mut dec| dec.next_frame())
                .is_ok_and(|frame| frame.is_some());
    }
    verify(
        path,
        if kind == "video" {
            Kind::Video
        } else {
            Kind::Image
        },
        &head,
        bytes,
    )
    .is_ok_and(|v| v.ext == ext || ext == "jpeg" && v.ext == "jpg")
}
fn verify(path: &Path, kind: Kind, header: &[u8], bytes: u64) -> Result<Verified> {
    if kind == Kind::Image {
        let ext = match image::guess_format(header).map_err(|_| Invalid)? {
            image::ImageFormat::Png => "png",
            image::ImageFormat::Jpeg => "jpg",
            image::ImageFormat::WebP => "webp",
            _ => return Err(Invalid),
        };
        let mut reader = image::ImageReader::open(path)
            .map_err(|_| Storage)?
            .with_guessed_format()
            .map_err(|_| Invalid)?;
        let mut limits = image::Limits::default();
        limits.max_alloc = Some(192 * 1024 * 1024);
        limits.max_image_width = Some(16384);
        limits.max_image_height = Some(16384);
        reader.limits(limits);
        let img = reader.decode().map_err(|_| Invalid)?;
        if img.width() <= 1 || img.height() <= 1 {
            return Err(Invalid);
        }
        return Ok(Verified {
            ext,
            w: img.width(),
            h: img.height(),
            ms: 0,
            bytes,
        });
    }
    let ext = if header.get(4..8) == Some(b"ftyp") {
        "mp4"
    } else if header.starts_with(&[0x1a, 0x45, 0xdf, 0xa3]) {
        "webm"
    } else {
        return Err(Invalid);
    };
    let info = concat_media::probe(path).map_err(|_| Invalid)?;
    let v = info.video.ok_or(Invalid)?;
    let ms = (info.duration.ok_or(Invalid)?.as_f64() * 1000.).round() as u64;
    if ms == 0 || v.width == 0 || v.height == 0 {
        return Err(Invalid);
    }
    let opts = DecodeOptions::default().scaled_to(256, 256);
    let mut decoder = Decoder::open(path, &opts).map_err(|_| Invalid)?;
    decoder.next_frame().map_err(|_| Invalid)?.ok_or(Invalid)?;
    Ok(Verified {
        ext,
        w: v.width,
        h: v.height,
        ms,
        bytes,
    })
}
#[cfg(test)]
fn save_stream(
    reader: impl Read,
    path: &Path,
    kind: Kind,
    expected: Option<u64>,
    cap: u64,
) -> Result<Verified> {
    stream_progress(
        Box::new(reader),
        path,
        kind,
        expected,
        cap,
        &mut |_, _| {},
        &mut |_, _| Ok(None),
    )
}

#[cfg(windows)]
fn space(path: &Path, remaining: u64) -> Result<()> {
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetDiskFreeSpaceExW(
            dir: *const u16,
            available: *mut u64,
            total: *mut u64,
            free: *mut u64,
        ) -> i32;
    }
    let dir: Vec<_> = path
        .parent()
        .ok_or(Storage)?
        .as_os_str()
        .encode_wide()
        .chain([0])
        .collect();
    let mut available = 0;
    // SAFETY: NUL-terminated directory, live output buffer, unused optional outputs are null.
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            dir.as_ptr(),
            &mut available,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    if ok == 0 || available < remaining.saturating_add(128 * 1024 * 1024) {
        return Err(Storage);
    }
    Ok(())
}
#[cfg(not(windows))]
fn space(_: &Path, _: u64) -> Result<()> {
    Ok(())
}

fn valid_range(response: &ureq::Response, start: u64, total: u64, tag: &str) -> bool {
    response.status() == 206
        && start < total
        && tag.starts_with('"')
        && tag.ends_with('"')
        && response.header("ETag") == Some(tag)
        && response.header("Content-Range")
            == Some(format!("bytes {start}-{}/{total}", total - 1).as_str())
        && response
            .header("Content-Length")
            .and_then(|v| v.parse::<u64>().ok())
            == Some(total - start)
}
type ContinueStream<'a> = dyn FnMut(u64, u64) -> Result<Option<Box<dyn Read>>> + 'a;
fn stream_progress(
    mut reader: Box<dyn Read + '_>,
    path: &Path,
    kind: Kind,
    expected: Option<u64>,
    cap: u64,
    progress: &mut dyn FnMut(u64, Option<u64>),
    resume: &mut ContinueStream<'_>,
) -> Result<Verified> {
    if expected.is_some_and(|n| n > cap) {
        return Err(Invalid);
    }
    space(path, expected.unwrap_or(0))?;
    let mut file = fs::File::create_new(path).map_err(|_| Storage)?;
    let mut header = Vec::new();
    let mut buf = vec![0u8; 65536];
    let mut size = 0;
    let mut retries = 0;
    loop {
        check_cancel()?;
        let n = match reader.read(&mut buf) {
            Ok(n) if n > 0 => n,
            outcome => {
                if std::str::from_utf8(&header).is_ok_and(gate) {
                    return Err(Gate);
                }
                if retries < 2
                    && size > 0
                    && let Some(total) = expected
                    && size < total
                    && let Some(next) = resume(size, total)?
                {
                    reader = next;
                    retries += 1;
                    continue;
                }
                if outcome.is_err() {
                    return Err(Unavailable);
                }
                break;
            }
        };
        if expected.is_none() && size % (4 * 1024 * 1024) < n as u64 {
            space(path, n as u64)?;
        }
        size += n as u64;
        if size > cap || expected.is_some_and(|n| size > n) {
            return Err(Invalid);
        }
        header.extend_from_slice(&buf[..n.min(8192 - header.len())]);
        file.write_all(&buf[..n]).map_err(|_| Storage)?;
        progress(size, expected);
    }
    if size == 0 || expected.is_some_and(|n| n != size) {
        return Err(Invalid);
    }
    if std::str::from_utf8(&header).is_ok_and(gate) {
        return Err(Gate);
    }
    file.sync_all().map_err(|_| Storage)?;
    drop(file);
    verify(path, kind, &header, size)
}

pub(super) struct Batch {
    pub id: String,
    pub paths: Vec<String>,
    pub bytes: u64,
    pub width: u32,
    pub height: u32,
    pub ms: u64,
    dir: PathBuf,
    committed: bool,
}
impl Drop for Batch {
    fn drop(&mut self) {
        if self.committed {
            return;
        }
        for path in &self.paths {
            let _ = fs::remove_file(path);
        }
        let _ = fs::remove_file(self.dir.join("cover.jpg"));
        let _ = fs::remove_file(self.dir.join("ready.json"));
        for file in ["transfer.part", "video.part", "audio.part", "mux.part"] {
            let _ = fs::remove_file(self.dir.join(file));
        }
        if self
            .dir
            .file_name()
            .and_then(|n| n.to_str())
            .is_some_and(|name| name.starts_with(".pending-original-"))
            && let Ok(entries) = fs::read_dir(&self.dir)
        {
            for entry in entries.flatten() {
                let _ = fs::remove_file(entry.path());
            }
        }
        let _ = fs::remove_dir(&self.dir);
    }
}
impl Batch {
    pub(super) fn cover(&self) -> Option<String> {
        let src = self.paths.first()?;
        if self.width == 0 || self.height == 0 {
            return None;
        }
        let scale = 512.0 / f64::from(self.width.max(self.height));
        let w = (self.width as f64 * scale).round().max(2.) as u32;
        let h = (self.height as f64 * scale).round().max(2.) as u32;
        let mut decoder = Decoder::open(src, &DecodeOptions::default().scaled_to(w, h)).ok()?;
        let frame = decoder.next_frame().ok()??;
        let rgba =
            image::RgbaImage::from_raw(frame.width(), frame.height(), frame.pixels().to_vec())?;
        let output = self.dir.join("cover.jpg");
        let file = fs::File::create_new(&output).ok()?;
        if image::codecs::jpeg::JpegEncoder::new_with_quality(file, 85)
            .encode_image(&image::DynamicImage::ImageRgba8(rgba).to_rgb8())
            .is_err()
        {
            let _ = fs::remove_file(output);
            return None;
        }
        Some(output.to_string_lossy().to_string())
    }
    pub(super) fn retain_for_recovery(&mut self) {
        self.committed = true;
    }
    pub fn keep(&mut self) {
        self.committed = true;
        let _ = fs::remove_file(self.dir.join("ready.json"));
    }
    fn publish(&mut self, target: &Path) -> Result<()> {
        fs::rename(&self.dir, target).map_err(|_| Storage)?;
        self.dir = target.to_owned();
        for file in &mut self.paths {
            *file = target
                .join(Path::new(file).file_name().ok_or(Invalid)?)
                .to_string_lossy()
                .into_owned();
        }
        Ok(())
    }
    fn seal(&self, key: &str) -> Result<()> {
        let mut pages = Vec::new();
        for file in &self.paths {
            let path = Path::new(file);
            pages.push((
                path.extension()
                    .and_then(|s| s.to_str())
                    .ok_or(Invalid)?
                    .to_string(),
                digest(path)?,
            ));
        }
        let receipt = Receipt {
            key: key.to_owned(),
            id: self.id.clone(),
            bytes: self.bytes,
            width: self.width,
            height: self.height,
            ms: self.ms,
            pages,
        };
        let mut out = fs::File::create_new(self.dir.join("ready.json")).map_err(|_| Storage)?;
        serde_json::to_writer(&mut out, &receipt).map_err(|_| Storage)?;
        out.sync_all().map_err(|_| Storage)
    }
}
#[derive(serde::Serialize, serde::Deserialize)]
struct Receipt {
    key: String,
    id: String,
    bytes: u64,
    width: u32,
    height: u32,
    ms: u64,
    pages: Vec<(String, String)>,
}
fn digest(path: &Path) -> Result<String> {
    let mut h = Sha256::new();
    std::io::copy(
        &mut fs::File::open(path).map_err(|_| Storage)?.take(MAX + 1),
        &mut h,
    )
    .map_err(|_| Storage)?;
    Ok(format!("{:x}", h.finalize()))
}
fn folders(root: &Path, ticket: &str) -> Result<(PathBuf, PathBuf)> {
    if !ticket.starts_with("original-")
        || ticket.len() > 80
        || !ticket
            .bytes()
            .all(|b| b == b'-' || b.is_ascii_alphanumeric())
    {
        return Err(Identity);
    }
    Ok((root.join(format!(".pending-{ticket}")), root.join(ticket)))
}
// Only the ticket in the active queue may be recovered. No paths come from JSON.
pub(super) fn recover(root: &Path, ticket: &str, key: &str) -> Option<Batch> {
    let (temp, target) = folders(root, ticket).ok()?;
    let dir = if target.exists() {
        target.clone()
    } else {
        temp
    };
    if !fs::symlink_metadata(&dir).ok()?.is_dir() {
        return None;
    }
    let ready = dir.join("ready.json");
    if dir != target && !ready.exists() {
        // A pre-lease process might still be writing these pages. There is
        // no proof of abandonment. Leave the staging ticket untouched.
        return None;
    }
    let meta = fs::symlink_metadata(&ready).ok()?;
    if !meta.is_file() || meta.len() > 32768 {
        return None;
    }
    let receipt: Receipt = serde_json::from_slice(&fs::read(ready).ok()?).ok()?;
    let (site, id) = key.split_once('-')?;
    if receipt.key != key
        || (!id.starts_with("url:") && receipt.id != id)
        || !(1..=100).contains(&receipt.pages.len())
    {
        return None;
    }
    canonical(site, &receipt.id, false)?;
    let mut paths = Vec::new();
    let mut bytes = 0u64;
    for (i, (ext, hash)) in receipt.pages.iter().enumerate() {
        if !matches!(ext.as_str(), "mp4" | "webm" | "png" | "jpg" | "webp") {
            return None;
        }
        let path = dir.join(format!("{:03}.{ext}", i + 1));
        let meta = fs::symlink_metadata(&path).ok()?;
        bytes = bytes.checked_add(meta.len())?;
        if !meta.is_file() || meta.len() == 0 || bytes > MAX || digest(&path).ok()? != *hash {
            return None;
        }
        paths.push(path.to_string_lossy().into_owned());
    }
    if bytes != receipt.bytes {
        return None;
    }
    let mut batch = Batch {
        id: receipt.id,
        paths,
        bytes,
        width: receipt.width,
        height: receipt.height,
        ms: receipt.ms,
        dir,
        committed: true,
    };
    if batch.dir != target {
        batch.publish(&target).ok()?;
    }
    Some(batch)
}
fn fetch_part(
    site: &str,
    part: &Part,
    referer: &str,
    path: &Path,
    limit: u64,
    progress: &mut dyn FnMut(u64, Option<u64>),
) -> Result<Verified> {
    let mut last = Unavailable;
    for route in &part.routes {
        let referer = route.origin.as_deref().unwrap_or(referer);
        #[cfg(test)]
        eprintln!(
            "download route hint={} declared={}x{} direct={}",
            route.quality.hint, route.quality.w, route.quality.h, route.direct
        );
        let attempt = (|| {
            if let Some(audio) = &route.audio {
                return dash::fetch(site, route, audio, referer, path, limit, progress);
            }
            let purpose = if route.synthetic_origin {
                Purpose::SyntheticOrigin
            } else {
                Purpose::Normal
            };
            let (endpoint, response) = request_until(
                site,
                part.kind,
                route.url.clone(),
                referer,
                None,
                None,
                purpose,
            )?;
            let validator = response
                .header("ETag")
                .filter(|t| {
                    t.starts_with('"') && t.ends_with('"') && t.len() <= 256 && t.is_ascii()
                })
                .map(str::to_owned);
            let mut resume = |offset: u64, total: u64| -> Result<Option<Box<dyn Read>>> {
                let Some(tag) = validator.as_deref() else {
                    return Ok(None);
                };
                if !allowed(site, part.kind, &endpoint) {
                    return Ok(None);
                }
                let (_, response) = request_until(
                    site,
                    part.kind,
                    endpoint.clone(),
                    referer,
                    None,
                    Some((offset, tag)),
                    purpose,
                )?;
                if !valid_range(&response, offset, total, tag) {
                    return Err(Invalid);
                }
                Ok(Some(network::body(response)))
            };
            let size = response
                .header("Content-Length")
                .and_then(|s| s.parse().ok());
            let cap = if part.kind == Kind::Image {
                limit.min(48 * 1024 * 1024)
            } else {
                limit
            };
            stream_progress(
                network::body(response),
                path,
                part.kind,
                size,
                cap,
                progress,
                &mut resume,
            )
        })();
        match attempt {
            Ok(info) => return Ok(info),
            Err(e @ (Unavailable | Invalid)) => {
                if path.exists() {
                    fs::remove_file(path).map_err(|_| Storage)?;
                }
                last = e;
            }
            Err(e) => return Err(e),
        }
    }
    Err(last)
}
pub(super) fn xhs_short(link: &str) -> bool {
    Url::parse(link).is_ok_and(|u| {
        https(&u)
            && matches!(
                u.domain(),
                Some("xhslink.cn" | "xhslink.com" | "www.xhslink.com" | "www.xhslink.cn")
            )
            && Regex::new(r"^/(?:[a-z]/)?[A-Za-z0-9_-]{3,80}/?$")
                .unwrap()
                .is_match(u.path())
    })
}
pub(super) fn page_head(key: &str, link: &str) -> Result<(String, String, Option<String>)> {
    let (site, id) = key.split_once('-').ok_or(Identity)?;
    if cfg!(target_os = "windows") && site == "IG" {
        return Err(Unavailable);
    }
    let url = Url::parse(link).map_err(|_| Identity)?;
    let expected = (!id.starts_with("url:")).then_some(id);
    let identify = site == "XHS" && expected.is_none() && xhs_short(link);
    let (page, response) = request_until(
        site,
        Kind::Page,
        url,
        "",
        expected,
        None,
        if identify {
            Purpose::Identify
        } else {
            Purpose::Normal
        },
    )?;
    let id = work(site, &page)?.ok_or(Identity)?;
    let mut buf = Vec::new();
    if response.status() == 200 {
        network::body(response)
            .take(384 * 1024)
            .read_to_end(&mut buf)
            .map_err(|_| Unavailable)?;
    }
    let fetch = internal_fetch_link(site, page.as_str()).filter(|s| s.contains('?'));
    Ok((id, String::from_utf8_lossy(&buf).into_owned(), fetch))
}

pub(super) fn page_allowed(site: &str, link: &str) -> bool {
    Url::parse(link).is_ok_and(|u| allowed(site, Kind::Page, &u))
}
pub(super) fn profile(site: &str, url: &Url) -> Option<String> {
    if !allowed(site, Kind::Page, url) || work(site, url).ok()?.is_some() {
        return None;
    }
    let pattern = match site {
        "DY" => r"^/(?:share/)?user/([^/]+)/?$",
        "KS" => r"^/(?:profile|user|fw/user)/([^/]+)/?$",
        "XHS" => r"^/(?:[a-z]{2}(?:-[A-Za-z]{2,4})?/)?user/profile/([^/]+)/?$",
        "IG" if !matches!(
            url.path().trim_matches('/'),
            "accounts" | "explore" | "direct" | "reels" | "share" | "stories" | "login"
        ) =>
        {
            r"^/([a-zA-Z0-9_.]{1,30})/?$"
        }
        _ => return None,
    };
    Some(Regex::new(pattern).ok()?.captures(url.path())?[1].to_owned())
}
pub(super) fn page_id(site: &str, raw: &str) -> Option<String> {
    work(site, &Url::parse(raw).ok()?).ok().flatten()
}
pub(super) fn internal_fetch_link(site: &str, raw: &str) -> Option<String> {
    let public = public_link(site, raw)?;
    if site != "XHS" || raw.len() > 8192 {
        return Some(public);
    }
    let original = Url::parse(raw).ok()?;
    let mut out = Url::parse(&public).ok()?;
    for (name, max) in [("xsec_token", 1024), ("xsec_source", 64)] {
        let mut pairs = original.query_pairs().filter(|(k, _)| k == name);
        if let Some((_, value)) = pairs.next()
            && pairs.next().is_none()
            && !value.is_empty()
            && value.len() <= max
            && value.bytes().all(|b| {
                b.is_ascii_alphanumeric()
                    || b"_-".contains(&b)
                    || (name == "xsec_token" && b".=+/".contains(&b))
            })
        {
            out.query_pairs_mut().append_pair(name, &value);
        }
    }
    Some(out.into())
}

pub(super) fn ks_cover(html: &str, id: &str) -> Option<String> {
    fn find(v: &Value, id: &str) -> Option<String> {
        match v {
            Value::Object(m) => {
                if field(v, &["photoId", "photo_id", "id"]) == id
                    && let Some(raw) = v["coverUrl"].as_str()
                {
                    let mut url = Url::parse(raw).ok()?;
                    if allowed("KS", Kind::Image, &url) {
                        url.set_query(None);
                        url.set_fragment(None);
                        return Some(url.into());
                    }
                }
                m.values().find_map(|child| find(child, id))
            }
            Value::Array(a) => a.iter().find_map(|child| find(child, id)),
            _ => None,
        }
    }
    let tags = Regex::new(r"(?is)<script\b[^>]*>").ok()?;
    std::iter::once(html)
        .chain(tags.find_iter(html).map(|m| &html[m.end()..]))
        .take(128)
        .find_map(|s| {
            let s = s.trim_start();
            let start = s.get(..s.len().min(160)).unwrap_or(s).find(['{', '['])?;
            if start > 160 {
                return None;
            }
            let v = serde_json::Deserializer::from_str(&s[start..])
                .into_iter::<Value>()
                .next()?
                .ok()?;
            find(&v, id)
        })
}

pub(super) fn public_link(site: &str, raw: &str) -> Option<String> {
    let mut url = Url::parse(raw).ok()?;
    if !allowed(site, Kind::Page, &url) {
        return None;
    }
    let id = work(site, &url).ok()?;
    url.set_fragment(None);
    url.set_query(None);
    if let Some(id) = id
        && work(site, &url).ok()?.as_deref() != Some(&id)
    {
        return canonical(site, &id, false);
    }
    Some(url.into())
}
#[cfg(test)]
pub(super) fn browser_source(
    site: &str,
    id: &str,
    current: &str,
    data: &Value,
    player: bool,
) -> Result<Source> {
    captured_source(site, id, current, data, player, None)
}
#[cfg(any(test, target_os = "windows"))]
pub(super) fn captured_source(
    site: &str,
    id: &str,
    current: &str,
    data: &Value,
    player: bool,
    capture: Option<&capture::Capture>,
) -> Result<Source> {
    let captured = || capture.ok_or(Unavailable)?.parts(id, current);
    let page = Url::parse(current).map_err(|_| Identity)?;
    if work(site, &page)?.as_deref() != Some(id) || data["page"] != current {
        return Err(Identity);
    }
    if data["gate"] == true {
        return Err(Gate);
    }
    let canonical = data["canonical"].as_str().unwrap_or("");
    if !canonical.is_empty() && page_id(site, canonical).as_deref() != Some(id) {
        return Err(Identity);
    }
    let html = data["html"].as_str().unwrap_or("");
    if html.len() > 6 * 1024 * 1024 {
        return Err(Invalid);
    }
    let parts = if player {
        let owner = data["owner"].as_str().unwrap_or("");
        let src = data["source"].as_str().ok_or(Unavailable)?;
        if page.path().contains("/note/")
            || page.path().contains("/slides/")
            || (if owner.is_empty() {
                !src.starts_with("blob:") && (canonical.is_empty() || data["declared"] != src)
            } else {
                owner != id
            })
        {
            return Err(Identity);
        }
        let parsed = match parse_work_page(site, id, html, &page) {
            Ok(parts) if parts.len() != 1 || parts[0].kind != Kind::Video => {
                return Err(Incomplete);
            }
            Err(e) if e != Unavailable => return Err(e),
            other => other,
        };
        if src.starts_with("blob:") {
            let parts = match captured() {
                Err(Unavailable) => parsed?,
                other => other?,
            };
            if parts.len() != 1 || parts[0].kind != Kind::Video {
                return Err(Incomplete);
            }
            parts
        } else {
            let url = Url::parse(src).map_err(|_| Invalid)?;
            if src.len() > 16000 || !allowed(site, Kind::Video, &url) {
                return Err(Invalid);
            }
            vec![Part {
                kind: Kind::Video,
                routes: vec![Route {
                    audio: None,
                    dash_rank: 0,
                    synthetic_origin: false,
                    photo_url: false,
                    origin: None,
                    url,
                    direct: true,
                    quality: Quality::default(),
                }],
            }]
        }
    } else {
        match parse_work_page(site, id, html, &page) {
            Err(Unavailable) => captured()?,
            result => result?,
        }
    };
    Ok(Source {
        id: id.to_owned(),
        compare: site == "DY"
            && !player
            && page.domain() == Some("www.douyin.com")
            && page.path().contains("/video/")
            && parts.len() == 1
            && parts[0].kind == Kind::Video,
        page,
        parts,
    })
}
pub(super) struct Source {
    compare: bool,
    id: String,
    page: Url,
    parts: Vec<Part>,
}
fn resolve(record: &MaterialRecord, root: &Path) -> Result<Source> {
    let result = anonymous(record, root);
    #[cfg(target_os = "windows")]
    if record.site_code != "IG" && matches!(result, Err(Unavailable | Login)) {
        return match (result, browser(record, root)) {
            (Err(Login), Err(Unavailable)) => Err(Login),
            (_, result) => result,
        };
    }
    result
}
#[cfg(target_os = "windows")]
fn browser(record: &MaterialRecord, root: &Path) -> Result<Source> {
    let link = record.fields.get("url").ok_or(Identity)?;
    super::material_browser::resolve(
        &record.site_code,
        link,
        root.with_file_name("platform-window"),
        CANCEL.with(|c| c.borrow().clone()),
    )
}
fn anonymous(record: &MaterialRecord, _root: &Path) -> Result<Source> {
    let site = record.site_code.as_str();
    let link = record.fields.get("url").ok_or(Unavailable)?;
    let mut url = Url::parse(link).map_err(|_| Identity)?;
    let expected = record
        .key
        .strip_prefix(&format!("{site}-"))
        .ok_or(Identity)?;
    let expected = (!expected.starts_with("url:")).then_some(expected);
    let known = work(site, &url)?;
    if let (Some(a), Some(b)) = (known.as_deref(), expected)
        && a != b
    {
        return Err(Identity);
    }
    #[cfg(target_os = "windows")]
    if site == "IG" {
        if known.is_none() && !url.path().starts_with("/share/") {
            return Err(Identity);
        }
        return browser(record, _root);
    }
    if site == "DY"
        && let Some(id) = known
    {
        let name = if url.path().contains("/note/") || url.path().contains("/slides/") {
            "slides"
        } else {
            "video"
        };
        url = Url::parse(&format!("https://www.iesdouyin.com/share/{name}/{id}/"))
            .map_err(|_| Identity)?;
    }
    let (page, response) = request(site, Kind::Page, url, "", expected, None)?;
    let id = work(site, &page)?.ok_or(Identity)?;
    let mut html = String::new();
    network::body(response)
        .take(6 * 1024 * 1024 + 1)
        .read_to_string(&mut html)
        .map_err(|_| Network)?;
    if html.len() > 6 * 1024 * 1024 {
        return Err(Invalid);
    }
    let parts = parse_work_page(site, &id, &html, &page)?;
    Ok(Source {
        id,
        page,
        parts,
        compare: false,
    })
}
pub(super) fn transfer(
    record: &MaterialRecord,
    root: &Path,
    ticket: &str,
    prepared: Option<Source>,
    existing: &std::collections::HashSet<String>,
    mut report: impl FnMut(String),
) -> Result<Batch> {
    let site = record.site_code.as_str();
    let Source {
        id,
        page,
        mut parts,
        compare,
    } = match prepared {
        Some(source) => source,
        None => match resolve(record, root) {
            #[cfg(target_os = "windows")]
            Err(Unavailable) => return tier3::transfer(record, root, ticket, &mut report),
            result => result?,
        },
    };
    let canonical = format!("{site}-{id}");
    if work(site, &page)?.as_deref() != Some(&id)
        || (record.key != canonical && !record.key.starts_with(&format!("{site}-url:")))
    {
        return Err(Identity);
    }
    if canonical != record.key && existing.contains(&canonical) {
        return Err(Duplicate);
    }
    if compare {
        // Supplement a user-confirmed desktop detail with the same public share page.
        // An unavailable optional page must not erase the visible rendition.
        let mut same_work = record.clone();
        same_work.key = canonical.clone();
        same_work.fields.insert("url".into(), page.to_string());
        match anonymous(&same_work, root) {
            Ok(mut share)
                if share.id == id
                    && share.parts.len() == 1
                    && share.parts[0].kind == Kind::Video =>
            {
                let origin = format!("https://{}/", share.page.domain().ok_or(Identity)?);
                for mut route in share.parts.remove(0).routes {
                    route.origin = Some(origin.clone());
                    parts[0].insert(site, route);
                }
                parts[0].sort(site);
            }
            Ok(_) => return Err(Identity),
            Err(Unavailable | Invalid) => {}
            Err(e) => return Err(e),
        }
    }
    let referer = format!("https://{}/", page.domain().ok_or(Identity)?);
    let (dir, target) = folders(root, ticket)?;
    fs::create_dir_all(root).map_err(|_| Storage)?;
    fs::create_dir(&dir).map_err(|_| Storage)?;
    let mut batch = Batch {
        id,
        paths: vec![],
        bytes: 0,
        width: 0,
        height: 0,
        ms: 0,
        dir,
        committed: false,
    };
    let temp = batch.dir.join("transfer.part");
    for (i, part) in parts.iter().enumerate() {
        let mut last = None;
        let info = fetch_part(
            site,
            part,
            &referer,
            &temp,
            MAX - batch.bytes,
            &mut |n, total| {
                let percent = total.filter(|t| *t > 0).map(|t| n * 100 / t);
                let bucket = percent.map(|p| p / 5).unwrap_or(n / 1_048_576);
                if last != Some(bucket) {
                    let progress = percent.map(|p| format!(" · {p}%")).unwrap_or_default();
                    report(format!(
                        "{site} · 第 {} / {} 页 · {:.1} MB{progress}",
                        i + 1,
                        parts.len(),
                        (batch.bytes + n) as f64 / 1048576.
                    ));
                    last = Some(bucket);
                }
            },
        )?;
        let path = batch.dir.join(format!("{:03}.{}", i + 1, info.ext));
        fs::rename(&temp, &path).map_err(|_| Storage)?;
        batch.paths.push(path.to_string_lossy().into_owned());
        batch.bytes += info.bytes;
        if i == 0 {
            batch.width = info.w;
            batch.height = info.h;
            batch.ms = info.ms
        }
    }
    check_cancel()?;
    batch.seal(&record.key)?;
    batch.publish(&target)?;
    Ok(batch)
}

pub(super) fn douyin_id(link: &str) -> std::result::Result<Option<String>, String> {
    let url = Url::parse(link).map_err(|_| "无效的作品链接".to_owned())?;
    work("DY", &url).map_err(|e| e.message().to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    const ID: &str = "7312345678901234567";
    fn html(v: Value) -> String {
        format!("<script>{v}</script>")
    }

    #[test]
    fn douyin_routes_remain_scoped_and_preserve_signatures() {
        let clip = "https://v.douyinvod.com/movie?sig=a%2Fb+c";
        let page = html(json!([
            {"aweme_id":"another","video":{"play_addr":{"url_list":["https://v.douyinvod.com/other"]}}},
            {"aweme_id":ID,"video":{"play_addr":{"url_list":[clip]},"bit_rate":[
                {"width":1920,"height":1080,"play_addr":{"url_list":["https://v.douyinvod.com/hd"]}}
            ]}}
        ]));
        let parts = parse("DY", ID, &page).unwrap();
        assert_eq!(parts[0].routes.len(), 2);
        assert_eq!(parts[0].routes[0].url.path(), "/hd");
        assert_eq!(parts[0].routes[1].url.as_str(), clip);
    }
    #[test]
    fn public_share_playback_keeps_query_and_original_line() {
        let page = html(
            json!({"aweme_id":ID,"video":{"width":1080,"height":1920,"play_addr":{"url_list":[
                "https://aweme.snssdk.com/aweme/v1/playwm/?video_id=abcdefgh&ratio=720p&line=0&sig=x%2By"
            ]}}}),
        );
        let parts = parse("DY", ID, &page).unwrap();
        let routes = &parts[0].routes;
        assert_eq!(routes.len(), 3);
        assert!(routes[0].url.as_str().contains("ratio=1080p"));
        assert_eq!(
            routes[2].url.as_str(),
            "https://aweme.snssdk.com/aweme/v1/play/?video_id=abcdefgh&ratio=720p&line=0&sig=x%2By"
        );
    }

    #[test]
    fn encoded_script_only_supplements_one_missing_line() {
        let data=json!({"aweme_id":ID,"video":{"play_addr":{"url_list":["https://aweme.snssdk.com/aweme/v1/play/?video_id=abcdefgh&ratio=1080p&line=0&sig=original"]}}}).to_string();
        let input = format!(
            "<script id='RENDER_DATA'>{}</script>",
            percent_encoding::utf8_percent_encode(&data, percent_encoding::NON_ALPHANUMERIC)
        );
        let parts = parse("DY", ID, &input).unwrap();
        assert_eq!(parts[0].routes.len(), 2);
        assert!(parts[0].routes[1].url.as_str().ends_with("line=1"));
    }
    #[test]
    fn rejects_profile_conflicts_and_unbound_media() {
        assert_eq!(
            douyin_id(&format!("https://www.douyin.com/user/name?modal_id={ID}"))
                .unwrap()
                .unwrap(),
            ID
        );
        assert!(
            douyin_id(&format!(
                "https://www.douyin.com/video/{ID}?modal_id=7777777777"
            ))
            .is_err()
        );
        assert!(matches!(
            parse("IG", "abcde", "<title>请完成验证</title>"),
            Err(Gate)
        ));
        assert_eq!(
            work(
                "IG",
                &Url::parse("https://www.instagram.com/share/reel/abcde/").unwrap()
            )
            .unwrap(),
            None
        );
        assert!(matches!(
            parse(
                "IG",
                "abcde",
                &html(json!({"shortcode":"other","video_url":"https://v.cdninstagram.com/x"}))
            ),
            Err(Unavailable)
        ));
    }
    #[test]
    fn metadata_needs_a_matching_canonical_work() {
        let url = r#"<link href="https://www.instagram.com/p/abcde/" rel="canonical">"#;
        let media = r#"<meta property="og:video" content="https://a.cdninstagram.com/clip?one=1&amp;two=2">"#;
        assert!(parse("IG", "abcde", media).is_err());
        assert!(matches!(
            parse("IG", "other", &format!("{url}{media}")),
            Err(Identity)
        ));
        let parts = parse("IG", "abcde", &format!("{url}{media}")).unwrap();
        assert_eq!(parts[0].routes[0].url.query(), Some("one=1&two=2"));
        assert!(canonical("DY", "../other", false).is_none());
        assert!(canonical("DY", ID, true).unwrap().contains("/note/"));
    }

    #[test]
    fn restrict_delegation_to_final_video_hop() {
        let from = Url::parse("https://v.douyinvod.com/v").unwrap();
        let to = Url::parse("https://a.b.c.jspcdn.cn/v").unwrap();
        assert!(delegated("DY", Kind::Video, &from, 302, &to));
        assert!(!delegated("DY", Kind::Image, &from, 302, &to));
        assert!(!delegated("DY", Kind::Video, &from, 301, &to));
        assert!(!allowed("DY", Kind::Video, &to));
        assert!(!allowed(
            "DY",
            Kind::Video,
            &Url::parse("https://x.douyinvod.com:8000/x").unwrap()
        ));
    }
    #[test]
    fn album_preserves_order_and_never_stitches_incomplete_snapshots() {
        let wrap =
            |images: Value| html(json!({"noteId":"abcde","imageCount":2,"imageList":images}));
        let a = json!({"urlDefault":"https://a.xhscdn.com/1","urlPre":"https://b.xhscdn.com/1"});
        let b = json!({"urlDefault":"https://a.xhscdn.com/2"});
        let two = wrap(json!([a])) + &wrap(json!([b]));
        assert!(matches!(parse("XHS", "abcde", &two), Err(Incomplete)));
        let parts = parse("XHS", "abcde", &wrap(json!([b, a]))).unwrap();
        assert_eq!(parts[0].routes[0].url.path(), "/2");
        assert_eq!(parts[1].routes.len(), 2);
    }
    #[test]
    fn note_map_with_non_json_siblings_keeps_only_the_requested_note() {
        let page = r#"<script>window.__INITIAL_STATE__={"store":new Map(),"note":{"other":undefined,"noteDetailMap":{"abcde":{"note":{"type":"normal","imageList":[{"urlDefault":"https://a.xhscdn.com/a"}]}}}}};</script>"#;
        let parts = parse("XHS", "abcde", page).unwrap();
        assert_eq!(parts[0].routes[0].url.path(), "/a");
        assert!(matches!(parse("XHS", "other", page), Err(Unavailable)));
        let wrong = page.replace(r#""type":"normal""#, r#""noteId":"other","type":"normal""#);
        assert!(matches!(parse("XHS", "abcde", &wrong), Err(Identity)));
        assert!(note_map(r#"{"description":"\"noteDetailMap\":{}","map":new Map()}"#).is_none());
    }
    #[test]
    fn explicit_unavailable_pages_and_captcha_do_not_produce_sources() {
        for (path, err) in [
            ("404/sec_bad", NoteUnavailable),
            ("website-login/captcha", Gate),
            ("404?error_msg=captcha", Gate),
        ] {
            let url = Url::parse(&format!("https://www.xiaohongshu.com/{path}")).unwrap();
            assert_eq!(work("XHS", &url), Err(err));
        }
        assert!(matches!(
            parse(
                "IG",
                "abcde",
                r#"<script>{"pageID":"httpErrorPage","root":"PolarisErrorRoot"}</script>"#
            ),
            Err(PostUnavailable)
        ));
    }
    #[test]
    fn proxy_requires_explicit_localhost_and_respects_exclusions() {
        let proxy = "http://localhost:1234";
        assert_eq!(
            local_proxy("x.fbcdn.net", "socks5://localhost:1234", "")
                .unwrap()
                .scheme,
            "socks5"
        );
        assert_eq!(
            local_proxy("x.fbcdn.net", proxy, "example.org")
                .unwrap()
                .addr
                .to_string(),
            "127.0.0.1:1234"
        );
        for value in [
            "*",
            "fbcdn.net",
            ".fbcdn.net",
            "*.fbcdn.net:443",
            "X.FBCDN.NET",
        ] {
            assert!(local_proxy("x.fbcdn.net", proxy, value).is_none());
        }
        for value in [
            "http://example.org:234",
            "http://localhost:1234/a",
            "http://a@127.0.0.1",
            "socks5://192.168.1.1:1234",
        ] {
            assert!(local_proxy("x.fbcdn.net", value, "").is_none());
        }
    }
    #[test]
    fn rednote_pages_and_media_stay_scoped() {
        let id = "1234567890abcdef12345678";
        let link = format!("https://www.rednote.com/zh/discovery/item/{id}");
        assert_eq!(page_id("XHS", &link).as_deref(), Some(id));
        assert!(!page_allowed(
            "XHS",
            &link.replace("www.rednote.com", "www.rednote.com.test")
        ));
        assert!(!page_allowed(
            "XHS",
            &link.replace("www.rednote.com", "a.rednotecdn.com")
        ));
        let page = html(json!({"noteData":{"data":{"noteData":{
            "noteId":id,"type":"video","imageList":[{"url":"https://a.rednotecdn.com/cover"}],
            "video":{"media":{"stream":{"h264":[{"masterUrl":"https://a.rednotecdn.com/movie"}]}}}
        }}}}));
        let source =
            browser_source("XHS", id, &link, &json!({"page":link,"html":page}), false).unwrap();
        assert_eq!(source.parts.len(), 1);
        assert!(source.parts[0].kind == Kind::Video);
        assert_eq!(source.parts[0].routes[0].url.path(), "/movie");
        let data = json!({"page":link,"html":page,"source":"blob:movie","owner":id});
        let playing = browser_source("XHS", id, &link, &data, true).unwrap();
        assert_eq!(playing.parts[0].routes[0].url.path(), "/movie");
    }
    #[test]
    fn xhs_cover_cannot_mask_video_even_across_state_scripts() {
        let id = "1234567890abcdef12345678";
        let cover = html(json!({"noteId":id,"imageList":[{"url":"https://a.xhscdn.com/cover"}]}));
        let video = json!({"noteId":id,"type":"VIDEO","video":{"media":{"stream":{"h264":[{"masterUrl":"https://v.xhscdn.com/video"}]}}}});
        let detail = format!("<script>window.__SETUP_SERVER_STATE__={video}</script>");
        for page in [format!("{cover}{detail}"), format!("{detail}{cover}")] {
            let parts = parse("XHS", id, &page).unwrap();
            assert_eq!(parts.len(), 1);
            assert!(parts[0].kind == Kind::Video);
        }
        let missing = html(json!({"noteId":id,"type":"video"}));
        assert!(matches!(
            parse("XHS", id, &format!("{cover}{missing}")),
            Err(Unavailable)
        ));
    }
    #[test]
    fn missing_children_cannot_be_replaced_by_a_cover() {
        let ig = html(
            json!({"shortcode":"abcde","__typename":"GraphSidecar","is_video":false,"display_url":"https://a.cdninstagram.com/cover"}),
        );
        assert!(matches!(parse("IG", "abcde", &ig), Err(Incomplete)));
        let note = html(
            json!({"noteId":"abcde","image_count":0,"imageCount":3,"imageList":[{"url":"https://a.xhscdn.com/a"}]}),
        );
        assert!(matches!(parse("XHS", "abcde", &note), Err(Incomplete)));
    }
    #[test]
    fn relative_canonical_still_requires_same_note() {
        let id = "1234567890abcdef12345678";
        let link = format!("https://www.xiaohongshu.com/discovery/item/{id}");
        let html = format!(
            r#"<link rel="canonical" href="/explore/{id}"><meta property="og:video" content="https://v.xhscdn.com/movie">"#
        );
        let page = Url::parse(&link).unwrap();
        assert!(parse_work_page("XHS", id, &html, &page).is_ok());
        assert!(matches!(
            parse_work_page(
                "XHS",
                id,
                &html.replace("/explore/", "//evil.example/explore/"),
                &page
            ),
            Err(Identity)
        ));
    }
    #[test]
    fn vertical_atlas_checks_declared_sizes() {
        let page = html(
            json!({"photoId":"abcde","photoType":"VERTICAL_ATLAS","atlas":{"size":[{},{}],"cdn":["a.yximgs.com"],"list":["a.jpg"]}}),
        );
        assert!(matches!(parse("KS", "abcde", &page), Err(Incomplete)));
    }
    #[test]
    fn instagram_mixed_album_and_kuaishou_atlas() {
        let ig = html(json!({"shortcode":"abcde","carousel_media":[
            {"is_video":true,"video_url":"https://a.cdninstagram.com/movie"},
            {"display_url":"https://a.cdninstagram.com/image"}]}));
        let parts = parse("IG", "abcde", &ig).unwrap();
        assert!(parts[0].kind == Kind::Video && parts[1].kind == Kind::Image);
        let ks = html(
            json!({"photoId":"abcde","atlas":{"cdn":["a.yximgs.com","b.yximgs.com"],"list":["a.jpg","a.jpg"]}}),
        );
        let parts = parse("KS", "abcde", &ks).unwrap();
        assert_eq!(parts.len(), 2);
        assert_eq!(parts[0].routes.len(), 2);
    }
    #[test]
    fn kuaishou_retains_direct_after_manifest_variants() {
        let variants: Vec<_> = (1..=6)
            .map(|i| json!({"width":i*100,"height":200,"url":format!("https://a.kwaicdn.com/{i}")}))
            .collect();
        let ks = html(
            json!({"photoId":"abcde","manifest":{"adaptationSet":[{"representation":variants}]},"mainMvUrls":[{"url":"https://a.kwaicdn.com/direct"}]}),
        );
        let part = parse("KS", "abcde", &ks).unwrap();
        assert_eq!(part[0].routes.len(), 5);
        assert_eq!(part[0].routes[4].url.path(), "/direct");
    }
    #[test]
    fn stream_validation_detects_truncation_and_decodes_png() {
        let mut png = std::io::Cursor::new(vec![]);
        image::RgbImage::new(45, 34)
            .write_to(&mut png, image::ImageFormat::Png)
            .unwrap();
        let data = png.into_inner();
        let path = std::env::temp_dir().join(short_id("bkcut-image"));
        assert!(matches!(
            save_stream(&data[..], &path, Kind::Image, Some(900), MAX),
            Err(Invalid)
        ));
        fs::remove_file(&path).unwrap();
        let info = save_stream(&data[..], &path, Kind::Image, None, MAX).unwrap();
        assert_eq!((info.w, info.h), (45, 34));
        fs::remove_file(path).unwrap();
    }
    #[test]
    fn reject_placeholder_image() {
        let mut png = std::io::Cursor::new(vec![]);
        image::RgbImage::new(1, 1)
            .write_to(&mut png, image::ImageFormat::Png)
            .unwrap();
        let path = std::env::temp_dir().join(short_id("pixel"));
        assert!(matches!(
            save_stream(&png.into_inner()[..], &path, Kind::Image, None, MAX),
            Err(Invalid)
        ));
        fs::remove_file(path).unwrap();
    }
    #[test]
    fn interrupted_ticket_never_touches_unrelated_files() {
        let root = std::env::temp_dir().join(short_id("interrupt"));
        let ticket = short_id("original");
        let (temp, _) = folders(&root, &ticket).unwrap();
        fs::create_dir_all(&temp).unwrap();
        for name in ["transfer.part", "001.png", "user.jpg"] {
            fs::write(temp.join(name), b"abc").unwrap();
        }
        assert!(recover(&root, &ticket, "DY-url:test").is_none());
        assert!(temp.join("transfer.part").exists() && temp.join("001.png").exists());
        assert!(temp.join("user.jpg").exists());
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn recovery_checks_each_page_before_or_after_rename() {
        for renamed in [false, true] {
            let root = std::env::temp_dir().join(short_id("ready"));
            let ticket = short_id("original");
            let (temp, target) = folders(&root, &ticket).unwrap();
            fs::create_dir_all(&temp).unwrap();
            let mut batch = Batch {
                id: "abcde".into(),
                paths: Vec::new(),
                bytes: 6,
                width: 30,
                height: 60,
                ms: 0,
                dir: temp,
                committed: true,
            };
            for i in 1..=2 {
                let file = batch.dir.join(format!("{i:03}.png"));
                fs::write(&file, b"abc").unwrap();
                batch.paths.push(file.to_string_lossy().into_owned());
            }
            batch.seal("KS-abcde").unwrap();
            if renamed {
                batch.publish(&target).unwrap();
            }
            assert!(recover(&root, &ticket, "KS-other").is_none());
            fs::write(&batch.paths[1], b"abd").unwrap();
            assert!(recover(&root, &ticket, "KS-abcde").is_none());
            fs::write(&batch.paths[1], b"abc").unwrap();
            let mut recovered = recover(&root, &ticket, "KS-abcde").unwrap();
            assert_eq!(recovered.paths.len(), 2);
            assert_eq!(recovered.dir, target);
            recovered.keep();
            assert!(!target.join("ready.json").exists());
            fs::remove_dir_all(root).unwrap();
        }
        assert!(folders(Path::new("."), "original-../escape").is_err());
    }
    #[test]
    fn xhs_feed_uses_only_named_card_and_backup() {
        let page = html(
            json!({"id":"abcde","note_card":{"video":{"media":{"stream":{"av1":[{
                "master_url":"http://a.xhscdn.com/1","backup_urls":["//a.xhscdn.com/2"]
            }]}}}}}),
        );
        let parts = parse("XHS", "abcde", &page).unwrap();
        assert_eq!(parts[0].routes[1].url.as_str(), "https://a.xhscdn.com/2");
        assert!(
            parse(
                "XHS",
                "abcde",
                &page.replace("\"note_card\":{", "\"note_card\":{\"id\":\"other\",")
            )
            .is_err()
        );
    }
    #[test]
    fn separate_private_fetch_and_share_urls() {
        let base = "https://www.xiaohongshu.com/explore/1234567890abcdef";
        for suffix in [
            "?xsec_token=a%0Ab",
            "?xsec_token=x&xsec_token=y",
            "?xsec_source=x@evil",
            "?other=x#abc",
        ] {
            assert_eq!(
                internal_fetch_link("XHS", &format!("{base}{suffix}")).unwrap(),
                base
            );
        }
        let raw = format!("{base}?xsec_token=abc%3D&xsec_source=pc&key=extra#foo");
        assert_eq!(public_link("XHS", &raw).unwrap(), base);
        assert_eq!(
            internal_fetch_link("XHS", &raw).unwrap(),
            format!("{base}?xsec_token=abc%3D&xsec_source=pc")
        );
        assert_eq!(
            internal_fetch_link("IG", "https://www.instagram.com/p/abcdef?xsec_token=test")
                .unwrap(),
            "https://www.instagram.com/p/abcdef"
        );
    }
    #[test]
    fn xhs_origin_priority_and_safe_fallback() {
        let page = html(
            json!({"noteId":"abcde","video":{"consumer":{"originVideoKey":"/a/b_1.mp4"},"media":{"stream":{"h264":[{"width":1080,"height":1920,"url":"https://a.xhscdn.com/hd"}]}}}}),
        );
        let parts = parse("XHS", "abcde", &page).unwrap();
        let routes = &parts[0].routes;
        assert_eq!(
            routes[0].url.as_str(),
            "https://sns-video-bd.xhscdn.com/a/b_1.mp4"
        );
        assert!(routes[0].synthetic_origin && !routes[1].synthetic_origin);
        for bad in ["", "/", "..", "a/../b", "a?b", "a#b", "a@b", "a\nb", "%2e"] {
            assert!(origin_url(bad).is_none())
        }
        for code in [401, 403, 404, 429, 451] {
            assert_eq!(Purpose::SyntheticOrigin.fallback(code), code <= 404);
            assert!(!Purpose::Normal.fallback(code))
        }
    }
    #[test]
    fn ks_long_video_and_null_manifest() {
        let raw = "https://www.kuaishou.com/fw/long-video/abcde";
        assert_eq!(page_id("KS", raw).as_deref(), Some("abcde"));
        let data = json!({"photoId":"abcde","coverUrl":"https://a.yximgs.com/c.jpg?s=x","photoUrl":"https://a.kwaicdn.com/photo","manifest":null,"videoResource":{"json":{"hevc":[{"width":1920,"height":1080,"url":"https://a.kwaicdn.com/h"}]}}});
        let page = html(data);
        let parts = parse("KS", "abcde", &page).unwrap();
        assert_eq!(
            parts[0]
                .routes
                .iter()
                .map(|r| r.url.path())
                .collect::<Vec<_>>(),
            ["/photo", "/h"]
        );
        assert_eq!(
            ks_cover(
                r#"{"photoId":"abcde","coverUrl":"https://a.yximgs.com/c.jpg?s=x"}"#,
                "abcde"
            )
            .as_deref(),
            Some("https://a.yximgs.com/c.jpg")
        );
    }
    #[test]
    fn ks_forward_and_nested_atlas_require_ownership() {
        let page = html(
            json!({"photoId":"123456789012","share_info":"photoId=abcde","mainMvUrls":["https://a.kwaicdn.com/a"]}),
        );
        assert!(parse("KS", "abcde", &page).is_err());
        assert!(parse_page("KS", "abcde", &page, "/fw/photo/abcde").is_ok());
        assert!(parse_page("KS", "abcde", &page, "/fw/long-video/abcde").is_ok());
        assert!(
            parse_page(
                "KS",
                "abcde",
                &page.replace("photoId=abcde", "photoId=abcde&photoId=other"),
                "/fw/photo/abcde"
            )
            .is_err()
        );
        let page = html(
            json!({"photo":{"id":"abcde"},"atlas":{"cdnList":[{"host":"a.yximgs.com"}],"list":[{"path":"a.jpg"}]}}),
        );
        assert_eq!(
            parse("KS", "abcde", &page).unwrap()[0].routes[0].url.path(),
            "/a.jpg"
        );
        let page = html(
            json!({"photoId":"abcde","photoH265Url":"https://a.kwaicdn.com/a","videoResource":{"adaptationSet":[{"representation":[{"backup_url":"https://a.kwaicdn.com/b"}]}]}}),
        );
        assert_eq!(parse("KS", "abcde", &page).unwrap()[0].routes.len(), 2);
    }
    #[test]
    fn quality_and_exclusions_survive_late_scripts() {
        let mut links = vec![];
        for i in 0..96 {
            links.push(format!("https://a.douyinvod.com/{i}"));
        }
        let page = html(json!({"awemeId":ID,"video":{"playAddr":{"urlList":links}}}))
            + &html(json!({"aweme_id":ID,"video":{"bitrateInfo":[
                {"GearName":"hd_1080P","PlayAddr":{"UrlList":["https://a.douyinvod.com/hd"]}},
                {"has_watermark":1,"url":"https://a.douyinvod.com/rejected"},
                {"mimeType":"audio/mp4","url":"https://a.douyinvod.com/rejected"}
            ]}}));
        let parts = parse("DY", ID, &page).unwrap();
        assert_eq!(parts[0].routes.len(), 96);
        assert_eq!(parts[0].routes[0].url.path(), "/hd");
        assert!(parts[0].routes.iter().all(|r| r.url.path() != "/rejected"));
    }
    #[test]
    fn ig_linked_image_requires_confirmed_owner() {
        let page = r#"<link rel="canonical" href="https://www.instagram.com/p/abcde/"><script type="application/ld+json">{"@type":"ImageObject","mainEntityOfPage":{"@id":"https://www.instagram.com/p/abcde/"},"contentUrl":"https://a.cdninstagram.com/1"}</script>"#;
        assert!(parse_page("IG", "abcde", page, "/p/abcde/").unwrap()[0].kind == Kind::Image);
        assert!(
            parse_page(
                "IG",
                "abcde",
                &page.replace("/abcde/", "/other/"),
                "/p/abcde/"
            )
            .is_err()
        );
    }
    #[test]
    fn player_requires_same_page_and_explicit_binding() {
        let page = canonical("DY", ID, false).unwrap();
        let mut data = json!({"page":page,"source":"https://a.douyinvod.com/clip","owner":ID});
        assert!(browser_source("DY", ID, &page, &data, true).is_ok());
        data["owner"] = json!("other");
        assert!(matches!(
            browser_source("DY", ID, &page, &data, true),
            Err(Identity)
        ));
        data["owner"] = json!("");
        data["canonical"] = json!(page);
        data["declared"] = data["source"].clone();
        assert!(browser_source("DY", ID, &page, &data, true).is_ok());
        data["gate"] = json!(true);
        assert!(matches!(
            browser_source("DY", ID, &page, &data, true),
            Err(Gate)
        ));
    }
    #[test]
    fn cancellation_removes_all_dash_tracks() {
        let dir = std::env::temp_dir().join(short_id("cancel-test"));
        fs::create_dir(&dir).unwrap();
        let batch = Batch {
            id: "test".into(),
            paths: vec![],
            bytes: 0,
            width: 0,
            height: 0,
            ms: 0,
            dir: dir.clone(),
            committed: false,
        };
        for name in ["video.part", "audio.part", "mux.part"] {
            fs::write(dir.join(name), b"x").unwrap()
        }
        bind_cancel(Arc::new(AtomicBool::new(true)));
        assert!(matches!(
            save_stream(
                &b"test"[..],
                &dir.join("transfer.part"),
                Kind::Video,
                None,
                MAX
            ),
            Err(Cancelled)
        ));
        bind_cancel(Arc::default());
        drop(batch);
        assert!(!dir.exists());
        assert!(matches!(
            parse("IG", "abcde", "<title>请先登录</title>"),
            Err(Login)
        ));
        assert!(matches!(
            parse("IG", "abcde", "<title>请先登录 captcha</title>"),
            Err(Gate)
        ));
    }
    #[test]
    fn delays_and_public_addresses() {
        assert_eq!(retry_time("123", 100), 123100);
        assert_eq!(retry_time("Thu, 01 Jan 1970 00:03:00 GMT", 0), 180000);
        assert_eq!(retry_time("bad", 0), 60000);
        for host in [
            "127.0.0.1",
            "192.168.1.1",
            "::1",
            "::ffff:10.0.0.2",
            "198.18.0.1",
            "169.254.169.254",
            "2001:db8::1",
        ] {
            assert!(!public_ip(host.parse().unwrap()));
        }
        assert!(public_ip("8.8.8.8".parse().unwrap()));
        for host in [
            "198.18.0.1",
            "198.19.255.255",
            "127.0.0.1",
            "10.1.0.1",
            "169.254.0.1",
            "172.16.1.1",
            "192.168.1.1",
            "::1",
            "fc00::1",
            "fe80::1",
        ] {
            let ip = host.parse().unwrap();
            assert!(!network::routable(ip, true, || false));
            assert!(!network::routable(ip, false, || true));
            assert_eq!(
                network::routable(ip, true, || true),
                host.starts_with("198.")
            );
        }
    }

    #[test]
    fn interrupted_stream_only_appends_verified_range() {
        let response:ureq::Response="HTTP/1.1 206 Partial Content\r\nETag: \"v1\"\r\nContent-Length: 42\r\nContent-Range: bytes 58-99/100\r\n\r\n".parse().unwrap();
        assert!(valid_range(&response, 58, 100, "\"v1\""));
        assert!(!valid_range(&response, 59, 100, "\"v1\""));
        assert!(!valid_range(&response, 58, 100, "\"v2\""));
        let mut png = std::io::Cursor::new(vec![]);
        image::RgbImage::new(21, 33)
            .write_to(&mut png, image::ImageFormat::Png)
            .unwrap();
        let bytes = png.into_inner();
        let path = std::env::temp_dir().join(short_id("range"));
        let mut calls = 0;
        let info = stream_progress(
            Box::new(&bytes[..20]),
            &path,
            Kind::Image,
            Some(bytes.len() as u64),
            MAX,
            &mut |_, _| {},
            &mut |start, total| {
                calls += 1;
                assert_eq!((start, total), (20, bytes.len() as u64));
                Ok(Some(Box::new(std::io::Cursor::new(bytes[20..].to_vec()))))
            },
        )
        .unwrap();
        assert_eq!((info.w, info.h, calls), (21, 33, 1));
        assert_eq!(fs::read(&path).unwrap(), bytes);
        fs::remove_file(path).unwrap();
    }
    #[test]
    fn decode_supplied_test_clip() {
        let Some(path) = std::env::var_os("BK_CUT_DOWNLOAD_TEST_CLIP") else {
            return;
        };
        let data = fs::read(path).unwrap();
        let path = std::env::temp_dir().join(short_id("bkcut-movie"));
        let info = save_stream(&data[..], &path, Kind::Video, None, MAX).unwrap();
        assert_eq!((info.w, info.h), (320, 180));
        assert!(info.ms > 0);
        fs::remove_file(path).unwrap();
    }
}
