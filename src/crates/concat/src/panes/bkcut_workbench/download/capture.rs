// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use std::collections::BTreeMap;

#[derive(Default)]
pub(crate) struct Capture {
    page: String,
    pub nav_gen: u64,
    pub bound: Option<String>,
    parts: Option<Vec<Part>>,
    progressive: BTreeMap<Url, u64>,
    tokens: BTreeMap<String, String>,
}
pub(crate) fn api(site: &str, raw: &str) -> bool {
    let Ok(url) = Url::parse(raw) else {
        return false;
    };
    if !allowed(site, Kind::Page, &url) {
        return false;
    }
    let path = url.path().trim_end_matches('/');
    match site {
        "DY" => path.ends_with("/aweme/detail") || path.ends_with("/aweme/post"),
        "XHS" => path.ends_with("/sns/web/v1/feed") || path.ends_with("/sns/web/v1/user_posted"),
        "IG" => {
            matches!(path, "/graphql/query" | "/api/graphql") || path.starts_with("/api/v1/media/")
        }
        "KS" => path == "/graphql",
        _ => false,
    }
}
impl Capture {
    pub fn navigate(&mut self, site: &str, page: &str) {
        if self.page != page {
            *self = Self {
                page: page.into(),
                bound: page_id(site, page),
                nav_gen: self.nav_gen.wrapping_add(1),
                ..Default::default()
            };
        }
    }
    pub fn video(&mut self, site: &str, raw: &str, status: i32, mime: &str, size: &str) {
        if self.bound.is_none()
            || self.progressive.len() >= 32
            || !matches!(status, 200 | 206)
            || !mime.to_ascii_lowercase().starts_with("video/")
            || raw.len() > 16000
        {
            return;
        }
        let Ok(url) = Url::parse(raw) else { return };
        if !allowed(site, Kind::Video, &url)
            || url
                .query_pairs()
                .any(|(k, _)| matches!(k.to_ascii_lowercase().as_str(), "bytestart" | "byteend"))
            || url.path().to_ascii_lowercase().ends_with(".m4a")
        {
            return;
        }
        let bytes = if status == 206 {
            let Some((range, total)) = size.strip_prefix("bytes ").and_then(|s| s.split_once('/'))
            else {
                return;
            };
            let Some((a, b)) = range.split_once('-') else {
                return;
            };
            let (Ok(a), Ok(b), Ok(n)) = (a.parse::<u64>(), b.parse::<u64>(), total.parse::<u64>())
            else {
                return;
            };
            if a > b || b >= n {
                return;
            }
            n
        } else {
            size.parse().unwrap_or_default()
        };
        if bytes <= MAX {
            self.progressive.insert(url, bytes);
        }
    }
    pub fn json(&mut self, site: &str, generation: u64, data: &[u8]) {
        if generation != self.nav_gen || data.len() > 4 * 1024 * 1024 {
            return;
        }
        let Ok(value) = serde_json::from_slice::<Value>(data) else {
            return;
        };
        if site == "XHS" {
            let mut stack = vec![&value];
            while let Some(node) = stack.pop() {
                if self.tokens.len() >= 500 {
                    break;
                }
                if let Some(m) = node.as_object() {
                    let id = field(node, &["noteId", "note_id", "id"]);
                    let token = field(node, &["xsec_token", "xsecToken"]);
                    if !token.is_empty()
                        && let Some(link) = canonical(site, &id, false)
                        && let Ok(mut url) = Url::parse(&link)
                    {
                        url.query_pairs_mut().append_pair("xsec_token", &token);
                        if let Some(url) =
                            internal_fetch_link(site, url.as_str()).filter(|s| s.contains('?'))
                        {
                            self.tokens.insert(id, url);
                        }
                    }
                    stack.extend(m.values());
                } else if let Some(a) = node.as_array() {
                    stack.extend(a)
                }
            }
        }
        let Some(id) = self.bound.as_deref() else {
            return;
        };
        let mut scan = Scan {
            site,
            id,
            forwarded: self.page.contains("/fw/"),
            remaining: 40000,
            expected: 0,
            xhs_video: false,
            album: vec![],
            video: Part::new(Kind::Video),
        };
        if scan.walk(&value, 0, None).is_err() {
            return;
        }
        if scan.expected > 0 && !(scan.xhs_video && scan.expected == 1) {
            if scan.album.len() == scan.expected {
                self.parts = Some(scan.album)
            }
        } else if !scan.video.routes.is_empty() {
            scan.video.sort(site);
            self.parts = Some(vec![scan.video]);
        }
    }
    pub fn link(&self, site: &str, url: &str) -> Option<String> {
        if site != "XHS" {
            return None;
        }
        self.tokens.get(&page_id(site, url)?).cloned()
    }
    pub(super) fn parts(&self, id: &str, current: &str) -> Result<Vec<Part>> {
        if current != self.page || self.bound.as_deref() != Some(id) {
            return Err(Identity);
        }
        if let Some(parts) = &self.parts {
            return Ok(parts.clone());
        }
        if self.progressive.len() != 1 {
            return Err(Unavailable);
        }
        let url = self
            .progressive
            .first_key_value()
            .ok_or(Unavailable)?
            .0
            .clone();
        Ok(vec![Part {
            kind: Kind::Video,
            routes: vec![Route {
                url,
                audio: None,
                dash_rank: 0,
                origin: None,
                photo_url: false,
                synthetic_origin: false,
                direct: true,
                quality: Quality::default(),
            }],
        }])
    }
}
#[test]
fn browser_source_spa_generation_and_partial_responses() {
    let mut c = Capture::default();
    let first = "https://www.instagram.com/p/abcde/";
    let second = "https://www.instagram.com/p/xyz12/";
    c.navigate("IG", first);
    let generation = c.nav_gen;
    c.video(
        "IG",
        "https://a.cdninstagram.com/first",
        206,
        "video/mp4",
        "bytes 0-500/1000",
    );
    let data = serde_json::json!({"page":first,"source":"blob:https://www.instagram.com/test"});
    assert!(captured_source("IG", "abcde", first, &data, true, Some(&c)).is_ok());
    c.navigate("IG", second);
    let body = br#"{"shortcode":"xyz12","video_url":"https://a.cdninstagram.com/new"}"#;
    c.json("IG", generation, body);
    c.video(
        "IG",
        "https://a.cdninstagram.com/dash?byteend=10",
        206,
        "video/mp4",
        "bytes 0-10/100",
    );
    assert!(c.parts("xyz12", second).is_err());
    c.json("IG", c.nav_gen, body);
    assert_eq!(
        c.parts("xyz12", second).unwrap()[0].routes[0].url.path(),
        "/new"
    );
    c.navigate("IG", "https://www.instagram.com/owner/");
    assert!(c.bound.is_none());
    assert!(!api("IG", "https://evil.org/graphql/query"));
    assert!(api("IG", "https://www.instagram.com/graphql/query/?a=1"));
}
#[test]
fn xhs_card_token_is_bound_to_note() {
    let mut c = Capture::default();
    c.navigate("XHS", "https://www.xiaohongshu.com/user/profile/owner");
    c.json(
        "XHS",
        c.nav_gen,
        br#"{"notes":[{"note_id":"0123456789abcdef","xsec_token":"abc="}]}"#,
    );
    assert!(
        c.link(
            "XHS",
            "https://www.xiaohongshu.com/explore/0123456789abcdef"
        )
        .unwrap()
        .contains("xsec_token=abc%3D")
    );
    assert!(
        c.link(
            "XHS",
            "https://www.xiaohongshu.com/explore/1123456789abcdef"
        )
        .is_none()
    );
}
