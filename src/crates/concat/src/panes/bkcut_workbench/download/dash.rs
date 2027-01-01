// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;

#[derive(Default)]
struct Tracks {
    video: Vec<(Url, Quality, u8)>,
    audio: Vec<(Url, u64, bool)>,
    expects_audio: bool,
}
impl Tracks {
    fn add(&mut self, site: &str, codec: &str, mime: &str, raw: &str, q: Quality) {
        let codec = codec.to_ascii_lowercase();
        let codec = codec.split('.').next().unwrap_or("");
        let audio = matches!(codec, "opus" | "mp4a" | "aac")
            || (codec.is_empty() && matches!(mime, "audio/mp4" | "audio/webm"));
        self.expects_audio |= audio || mime.starts_with("audio");
        if raw.len() > 16000 || self.video.len() + self.audio.len() >= 256 {
            return;
        }
        let Ok(url) = Url::parse(raw) else { return };
        if !allowed(site, Kind::Video, &url) {
            return;
        }
        if audio {
            self.audio.push((
                url,
                q.rate,
                codec == "opus" || (codec.is_empty() && mime == "audio/webm"),
            ));
            return;
        }
        let priority = match codec {
            "avc1" | "h264" | "avc" => 3,
            "hev1" | "hvc1" | "hevc" | "av01" | "av1" => 2,
            "vp09" | "vp9" => 1,
            _ => return,
        };
        self.video.push((url, q, priority))
    }
    fn insert(self, site: &str, part: &mut Part) {
        for (url, quality, rank) in self.video {
            let audio = self
                .audio
                .iter()
                .filter(|a| a.2 == (rank == 1))
                .max_by_key(|a| a.1)
                .map(|a| a.0.clone());
            if self.expects_audio && audio.is_none() {
                continue;
            }
            part.insert(
                site,
                Route {
                    url,
                    audio,
                    dash_rank: rank,
                    quality,
                    synthetic_origin: false,
                    photo_url: false,
                    direct: false,
                    origin: None,
                },
            )
        }
    }
}
pub(super) fn mpd(site: &str, raw: &str, part: &mut Part) {
    if raw.len() > 4 * 1024 * 1024 {
        return;
    }
    let Ok(doc) = roxmltree::Document::parse(raw) else {
        return;
    };
    if !doc.root_element().has_tag_name("MPD")
        || doc.descendants().any(|n| {
            n.has_tag_name("ContentProtection")
                || n.has_tag_name("SegmentTemplate")
                || n.has_tag_name("SegmentList")
        })
    {
        return;
    }
    let mut tracks = Tracks::default();
    for rep in doc
        .descendants()
        .filter(|n| n.has_tag_name("Representation"))
        .take(256)
    {
        let attr = |key: &str| {
            rep.attribute(key)
                .or_else(|| rep.parent()?.attribute(key))
                .unwrap_or_default()
        };
        let n = |key| attr(key).parse::<u32>().unwrap_or_default() as u64;
        let url = rep
            .children()
            .find(|n| n.has_tag_name("BaseURL"))
            .and_then(|n| n.text())
            .unwrap_or_default()
            .trim();
        tracks.add(
            site,
            attr("codecs"),
            attr("mimeType"),
            url,
            Quality {
                w: n("width"),
                h: n("height"),
                rate: n("bandwidth"),
                hint: 0,
            },
        );
    }
    tracks.insert(site, part)
}
pub(super) fn adaptation(site: &str, sets: &Value, part: &mut Part) -> bool {
    let Some(sets) = sets.as_array() else {
        return false;
    };
    let mut tracks = Tracks::default();
    for set in sets.iter().take(64) {
        for rep in set["representation"]
            .as_array()
            .into_iter()
            .flatten()
            .take(128)
        {
            let inherited = |keys: &[&str]| {
                let v = field(rep, keys);
                if v.is_empty() { field(set, keys) } else { v }
            };
            let codec = inherited(&["codecs", "codec", "codecType", "videoCodec"]);
            let mime = inherited(&["mimeType", "contentType", "type"]);
            if excluded(rep) && !mime.starts_with("audio") {
                continue;
            }
            let url = field(
                rep,
                &[
                    "url",
                    "baseUrl",
                    "baseURL",
                    "masterUrl",
                    "mainUrl",
                    "playUrl",
                ],
            );
            tracks.add(
                site,
                &codec,
                &mime,
                &url,
                Quality {
                    w: number(rep, &["width"]),
                    h: number(rep, &["height"]),
                    rate: number(rep, &["bandwidth", "bitrate", "avgBitrate"]),
                    hint: 0,
                },
            );
        }
    }
    if tracks.video.is_empty() && !tracks.expects_audio {
        return false;
    }
    tracks.insert(site, part);
    true
}
pub(super) fn fetch(
    site: &str,
    route: &Route,
    audio: &Url,
    referer: &str,
    path: &Path,
    limit: u64,
    progress: &mut dyn FnMut(u64, Option<u64>),
) -> Result<Verified> {
    let video = path.with_file_name("video.part");
    let sound = path.with_file_name("audio.part");
    let mux = path.with_file_name("mux.part");
    let result = (|| {
        let mut used = 0;
        for (url, file) in [(&route.url, &video), (audio, &sound)] {
            check_cancel()?;
            let (_, r) = request(site, Kind::Video, url.clone(), referer, None, None)?;
            let length = r
                .header("Content-Length")
                .and_then(|s| s.parse::<u64>().ok());
            if length.is_some_and(|n| n > limit - used) {
                return Err(Invalid);
            }
            space(file, length.unwrap_or_default())?;
            let mut input = network::body(r);
            let mut output = fs::File::create_new(file).map_err(|_| Storage)?;
            let mut buf = vec![0; 65536];
            let before = used;
            let mut header = Vec::new();
            loop {
                check_cancel()?;
                let n = input.read(&mut buf).map_err(|_| Unavailable)?;
                if n == 0 {
                    break;
                }
                if header.len() < 12 {
                    header.extend_from_slice(&buf[..n.min(12 - header.len())]);
                }
                if header.len() == 12 && used - before < 12 {
                    // Refuse playlists and other indirect formats before opening the demuxer.
                    if header.get(4..8) != Some(b"ftyp")
                        && !header.starts_with(&[0x1a, 0x45, 0xdf, 0xa3])
                    {
                        return Err(Invalid);
                    }
                }
                used += n as u64;
                if used > limit {
                    return Err(Invalid);
                }
                output.write_all(&buf[..n]).map_err(|_| Storage)?;
                progress(used, None);
            }
            if header.len() != 12 || length.is_some_and(|n| n != used - before) {
                return Err(Invalid);
            }
        }
        check_cancel()?;
        space(&mux, used)?;
        concat_media::audio::mux_dash(&video, Some(&sound), &mux).map_err(|_| Invalid)?;
        check_cancel()?;
        let info = verified_file(&mux, limit)?;
        fs::rename(&mux, path).map_err(|_| Storage)?;
        Ok(info)
    })();
    for file in [video, sound, mux] {
        let _ = fs::remove_file(file);
    }
    result
}
pub(super) fn verified_file(path: &Path, limit: u64) -> Result<Verified> {
    let mut f = fs::File::open(path).map_err(|_| Storage)?;
    let bytes = f.metadata().map_err(|_| Storage)?.len();
    if bytes > limit {
        return Err(Invalid);
    }
    let mut header = [0; 12];
    f.read_exact(&mut header).map_err(|_| Invalid)?;
    verify(path, Kind::Video, &header, bytes)
}
#[test]
fn offline_manifest_and_json_pairing() {
    let xml = include_str!("../../../../../concat-media/fixtures/dash/manifest.mpd");
    let mut part = Part::new(Kind::Video);
    mpd("IG", xml, &mut part);
    part.sort("IG");
    assert_eq!(part.routes.len(), 2);
    for (route, ext) in part.routes.iter().zip(["mp4", "webm"]) {
        assert_eq!(route.url.path(), format!("/video.{ext}"));
        assert_eq!(
            route.audio.as_ref().unwrap().path(),
            format!("/audio.{ext}")
        );
    }
    let mut ks = Part::new(Kind::Video);
    assert!(adaptation(
        "KS",
        &serde_json::json!([
            {"codecs":"avc1","representation":[{"url":"https://a.kwaicdn.com/video"}]},
            {"mimeType":"audio/mp4","representation":[{"url":"https://a.kwaicdn.com/audio"}]}
        ]),
        &mut ks
    ));
    assert_eq!(ks.routes[0].audio.as_ref().unwrap().path(), "/audio");
}
