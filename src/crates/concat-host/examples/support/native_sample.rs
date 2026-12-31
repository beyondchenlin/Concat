// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shared fixture assertions on the actual native model. This is not a
//! second project representation or production editing entry.
use concat_doc::commands::{Command, ExactMediaKind, TemplateMedia, TemplateText};
use concat_doc::model::{Content, LaneId, Media, MediaId, MediaKind, Model, Title};
use concat_doc::{Document, Tick, TickLen};
use concat_host::Session;
use serde_json::{Value, json};
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
pub fn at(s: f64) -> Tick {
    Tick::from_display_seconds(s).expect("finite exact fixture time")
}
pub fn len(s: f64) -> TickLen {
    TickLen::new(at(s).get()).expect("positive fixture duration")
}
pub fn ensure(ok: bool, message: &str) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(message.to_owned().into())
    }
}
pub fn import(session: &mut Session, media: Media) -> Result<MediaId> {
    session
        .apply(&Command::AddMedia { media })?
        .applied
        .created
        .and_then(|id| id.typed())
        .ok_or_else(|| "Imported fixture has no typed media id".into())
}
pub fn lanes(doc: &Document<Model>) -> Vec<LaneId> {
    doc.view
        .showing
        .map(|id| doc.lanes.index().of(id).map(|(id, _)| id).collect())
        .unwrap_or_default()
}
pub fn exact(
    media: MediaId,
    lane: LaneId,
    kind: ExactMediaKind,
    start: f64,
    source_start: f64,
    source_end: f64,
) -> Command {
    Command::AddMediaClipExact {
        media,
        lane,
        kind,
        start: at(start),
        source_start: at(source_start),
        source_end: at(source_end),
    }
}
pub fn title(text: &str) -> Title {
    Title {
        content: text.to_owned(),
        font_size: 0.14,
        shadow: false,
        ..Title::default()
    }
}
pub fn caption(lane: LaneId, start: f64, text: &str) -> Command {
    Command::AddTextClip {
        lane: Some(lane),
        above: false,
        start: at(start),
        len: Some(len(1.5)),
        title: Some(title(text)),
        offset_y: None,
    }
}
pub fn range(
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
pub fn template_text(start: f64, duration: f64, text: &str, offset_y: f64) -> TemplateText {
    TemplateText {
        start: at(start),
        len: len(duration),
        title: title(text),
        offset_y,
    }
}
pub enum Expected<'a> {
    Media(MediaId, MediaKind, f64, f64, f64, f64),
    Text(&'a str, f64, f64, Option<f64>),
}
pub fn verify_lane(doc: &Document<Model>, lane: LaneId, expected: &[Expected<'_>]) -> Result<()> {
    let actual: Vec<_> = doc
        .items
        .index()
        .on_lane(lane)
        .map(|(id, _, _)| doc.items.get(id).expect("indexed item"))
        .collect();
    ensure(
        actual.len() == expected.len(),
        "Unexpected number of clips on fixture lane",
    )?;
    for (item, wanted) in actual.into_iter().zip(expected) {
        match wanted {
            Expected::Media(id, kind, start, source_start, duration, volume) => {
                let Content::Media(cut) = &item.content else {
                    return Err("Expected real media clip".into());
                };
                ensure(
                    doc.media.get(*id).is_some_and(|m| m.kind == *kind)
                        && cut.media == *id
                        && item.lane == lane
                        && item.start == at(*start)
                        && item.len == len(*duration)
                        && cut.time.source_at(item.offset) == Some(at(*source_start))
                        && cut.time.source_at(item.offset + item.len)
                            == Some(at(*source_start + *duration))
                        && item.sound.volume.value == *volume,
                    "Native media type, source interval, placement or gain differs",
                )?;
            }
            Expected::Text(text, start, duration, offset) => {
                let Content::Title(actual) = &item.content else {
                    return Err("Expected independent editable title".into());
                };
                ensure(
                    item.lane == lane
                        && item.start == at(*start)
                        && item.len == len(*duration)
                        && *actual == title(text)
                        && offset.is_none_or(|v| item.picture.offset_y.value == v),
                    "Native title words, style, timing or position differs",
                )?;
            }
        }
    }
    Ok(())
}
/// Diagnostic JSON rendered directly from the typed command tested below.
/// It is not a second writable model or a live tool authorization.
pub fn plan_evidence(plan: &Command) -> Value {
    fn style(t: &Title) -> Value {
        json!({"content":t.content,"fontSize":t.font_size,"shadow":t.shadow})
    }
    fn media(v: &TemplateMedia) -> Value {
        json!({"mediaId":v.media.to_string(),"start":v.start.display_seconds(),"sourceStart":v.source_start.display_seconds(),"sourceEnd":v.source_end.display_seconds(),"volume":v.volume})
    }
    fn text(v: &TemplateText) -> Value {
        json!({"start":v.start.display_seconds(),"duration":v.len.dur().display_seconds(),"style":style(&v.title),"offsetY":v.offset_y})
    }
    match plan {
        Command::Batch { commands } => {
            json!({"op":"batch","commands":commands.iter().map(plan_evidence).collect::<Vec<_>>()})
        }
        Command::AddMediaClipExact {
            media,
            lane,
            kind,
            start,
            source_start,
            source_end,
        } => {
            json!({"op":"addMediaClipExact","mediaId":media.to_string(),"trackId":lane.to_string(),"kind":match kind{ExactMediaKind::Video=>"video",ExactMediaKind::Audio=>"audio"},"start":start.display_seconds(),"sourceStart":source_start.display_seconds(),"sourceEnd":source_end.display_seconds()})
        }
        Command::AddTextClip {
            lane: Some(lane),
            above,
            start,
            len: Some(len),
            title: Some(title),
            offset_y,
        } => {
            json!({"op":"addTextClip","trackId":lane.to_string(),"above":above,"start":start.display_seconds(),"duration":len.dur().display_seconds(),"style":style(title),"offsetY":offset_y})
        }
        Command::ApplySingleMainTemplate { plan } => {
            json!({"op":"applySingleMainTemplate","plan":{"start":plan.start.display_seconds(),"videos":plan.videos.iter().map(media).collect::<Vec<_>>(),"subtitles":plan.subtitles.iter().map(text).collect::<Vec<_>>(),"overlays":plan.overlays.iter().map(text).collect::<Vec<_>>(),"music":plan.music.iter().map(media).collect::<Vec<_>>(),"voice":plan.voice.iter().map(media).collect::<Vec<_>>()}})
        }
        _ => panic!("unexpected native fixture command"),
    }
}
