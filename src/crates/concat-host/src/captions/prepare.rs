// SPDX-License-Identifier: AGPL-3.0-or-later
//! Recognition-only transformations. Project edits and imported cues never pass through here.
use super::{Cue, realign_words};

fn digit(c: char) -> bool {
    c.is_ascii_digit() || ('０'..='９').contains(&c)
}
fn point(c: char) -> bool {
    matches!(c, '.' | '．')
}
fn percent(c: char) -> bool {
    matches!(c, '%' | '％' | '‰')
}

fn clean(s: &str) -> String {
    let chars: Vec<_> = s.chars().collect();
    let mut out = String::new();
    let mut space = false;
    for (i, &ch) in chars.iter().enumerate() {
        let before = i.checked_sub(1).map(|j| chars[j]);
        let after = chars.get(i + 1).copied();
        let numeric = (before.is_some_and(digit) && after.is_some_and(digit))
            || (point(ch)
                && chars[..i]
                    .iter()
                    .rev()
                    .copied()
                    .find(|c| !c.is_whitespace())
                    .is_some_and(digit)
                && chars[i + 1..]
                    .iter()
                    .copied()
                    .find(|c| !c.is_whitespace())
                    .is_some_and(digit));
        let latin = |c: char| c.is_ascii_alphanumeric() || digit(c);
        let internal = before.is_some_and(latin) && after.is_some_and(latin);
        let grouping = matches!(ch, ',' | '，')
            && before.is_some_and(digit)
            && chars[i + 1..].iter().take_while(|c| digit(**c)).count() == 3;
        let keep = grouping
            || (numeric && "．.：:–—".contains(ch))
            || (internal && "'.’-".contains(ch))
            || (ch == '-' && after.is_some_and(digit));
        if ch.is_whitespace()
            || (!keep
                && "，。、；：？！,.;:?!…“”‘’\"'（）()【】[]《》〈〉「」『』—–-．｡﹐﹑﹒﹔﹕﹖﹗"
                    .contains(ch))
        {
            space = !out.is_empty();
            continue;
        }
        if space {
            out.push(' ')
        }
        space = false;
        out.push(ch);
    }
    out
}

use concat_text::quantity_continuation;

// Return only a supported continuation, never infer a sum or replace digits.
// A bare four-digit number followed by another amount may be a list or a year.
fn continuation(left: &str, right: &str, following: Option<&str>) -> Option<usize> {
    let mut l = left.trim_end();
    let mut r = right.trim_start();
    if let Some(n) = quantity_continuation(l, right, following) {
        return Some(n);
    }
    let comma = l.ends_with(',') || r.starts_with(',');
    if comma {
        if l.ends_with(',') {
            l = l.trim_end_matches(',')
        } else {
            r = r.strip_prefix(',')?
        }
        r = r.trim_start();
    }
    let end_point = l.ends_with(point);
    if end_point {
        l = l.strip_suffix(point)?.trim_end()
    }
    let digits = l.chars().rev().take_while(|&c| digit(c)).count();
    if digits == 0 {
        return None;
    }
    if !comma && !end_point && r.starts_with(percent) {
        return Some(right.len() - r.len() + r.chars().next()?.len_utf8());
    }
    let start_point = r.starts_with(point);
    if start_point && !end_point {
        r = r.strip_prefix(point)?.trim_start()
    }
    let count = r.chars().take_while(|&c| digit(c)).count();
    if count == 0 || (comma && (count != 3 || end_point || start_point)) {
        return None;
    }
    if !start_point && !end_point {
        let prefix = l.trim_end_matches(digit);
        if prefix.ends_with('第')
            || digits > 3
            || prefix.ends_with(point)
            || !(count == 3 || (count <= 2 && r.starts_with(['0', '０'])))
        {
            return None;
        }
    }
    r = r.trim_start_matches(digit);
    if !start_point && !end_point {
        // Keep a grouped amount and its optional decimal fraction together.
        while let Some(tail) = r.strip_prefix(',') {
            if tail.chars().take_while(|&c| digit(c)).count() != 3 {
                break;
            }
            r = tail.trim_start_matches(digit);
        }
        if let Some(fraction) = r.strip_prefix(point)
            && fraction.starts_with(digit)
        {
            r = fraction.trim_start_matches(digit);
        }
    }
    if let Some(rest) = r.trim_start().strip_prefix(percent) {
        r = rest;
    } else if let Some(n) = quantity_continuation("0", r, following) {
        r = &r[n..];
    }
    Some(right.len() - r.len())
}

/// Local-only line planning for mobile review. Each input is display text,
/// original text and whether it immediately follows the previous cue.
/// Protect both sides of a pending numeric repair from model edits.
pub fn caption_review_plan(
    cues: &[(String, String, bool)],
    cap: usize,
) -> Vec<(Vec<usize>, Vec<usize>, bool)> {
    let mut plans: Vec<_> = cues
        .iter()
        .map(|(text, _, _)| {
            let (cuts, forbidden) = concat_text::caption_line_plan(text, cap);
            (cuts, forbidden, false)
        })
        .collect();
    for i in 1..cues.len() {
        if !cues[i].2 {
            continue;
        }
        let left = cues[i - 1].1.trim();
        let right = cues[i].1.trim();
        let following = cues.get(i + 1).filter(|c| c.2).map(|c| c.1.trim());
        let isolated = matches!(right, "." | "．")
            && left.ends_with(digit)
            && following.is_some_and(|s| s.starts_with(digit));
        let moved = continuation(left, right, following);
        if moved.is_none() && !isolated {
            continue;
        }
        plans[i - 1].2 = true;
        plans[i].2 = true;
        if let Some(after) = following
            && (isolated
                || (moved == Some(right.len())
                    && continuation(&format!("{left}{right}"), after, None).is_some()))
        {
            plans[i + 1].2 = true;
        }
    }
    plans
}

// Keep the raw candidate separate from the review draft. A round trip through
// punctuation restoration would otherwise discard unchanged word timings.
struct Pending {
    cue: Cue,
    candidate: String,
    automatic: bool,
}

impl Pending {
    fn new(cue: Cue, hide: bool) -> Self {
        let raw = cue.original_text.as_deref().unwrap_or(&cue.words).trim();
        let automatic = raw == cue.words || (hide && clean(raw) == cue.words);
        let candidate = if automatic {
            raw.to_owned()
        } else {
            cue.words.clone()
        };
        Self {
            cue,
            candidate,
            automatic,
        }
    }

    fn finish(mut self, hide: bool) -> Option<Cue> {
        let display = if hide && self.automatic {
            clean(&self.candidate)
        } else {
            self.candidate
        };
        if display.trim().is_empty() {
            return None;
        }
        if self.cue.words != display {
            self.cue.times = realign_words(&self.cue.words, &self.cue.times, &display);
            self.cue.words = display;
        }
        Some(self.cue)
    }

    fn adjacent(&self, next: &Self, speed: f64) -> bool {
        let gap = (next.cue.start - (self.cue.start + self.cue.len)).display_seconds() * speed;
        self.automatic
            && next.automatic
            && self.cue.heard == next.cue.heard
            && (0.0..=0.12).contains(&gap)
    }

    fn absorb(&mut self, next: &mut Self, following: Option<&Self>, speed: f64) -> bool {
        // A pause, a different audio source or a manual correction is a hard boundary.
        if !self.adjacent(next, speed) {
            return false;
        }
        let following = following
            .filter(|after| next.adjacent(after, speed))
            .map(|after| after.candidate.as_str());
        let n = if matches!(next.candidate.as_str(), "." | "．")
            && self.candidate.ends_with(digit)
            && following.is_some_and(|after| after.starts_with(digit))
        {
            next.candidate.len()
        } else if let Some(n) = continuation(&self.candidate, &next.candidate, following) {
            n
        } else {
            return false;
        };
        let (fragment, tail) = next.candidate.split_at(n);
        let rest = tail.trim_start();
        let all = rest.is_empty() || clean(rest).is_empty();
        self.candidate
            .extend(fragment.chars().filter(|c| !c.is_whitespace()));
        if all {
            self.candidate.push_str(rest);
            self.cue.len = (next.cue.start + next.cue.len - self.cue.start)
                .to_len()
                .expect("validated consecutive cues");
            if let Some(source) = &mut self.cue.original_text {
                source.push_str(next.cue.original_text.as_deref().unwrap_or(&next.cue.words));
            }
        } else {
            next.candidate = rest.to_owned();
        }
        all
    }
}

/// Repair adjacent recognition fragments once, after validating all source intervals.
/// The source text stays attached to its original interval. Only when a whole
/// continuation is consumed do we join the two intervals at their original edges.
pub fn prepare_auto_captions(cues: Vec<Cue>, hide: bool, protect: bool, speed: f64) -> Vec<Cue> {
    let mut result = Vec::with_capacity(cues.len());
    let mut pending: Option<Pending> = None;
    let mut inputs = cues
        .into_iter()
        .map(|cue| Pending::new(cue, hide))
        .peekable();
    while let Some(mut current) = inputs.next() {
        if protect
            && let Some(previous) = pending.as_mut()
            && previous.absorb(&mut current, inputs.peek(), speed)
        {
            continue;
        }
        if let Some(previous) = pending.replace(current) {
            result.extend(previous.finish(hide));
        }
    }
    result.extend(pending.and_then(|last| last.finish(hide)));
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::captions::{SpokenCaption, auto_cues};
    fn cues(parts: &[&str], gap: f64) -> Vec<Cue> {
        auto_cues(
            parts.iter().enumerate().map(|(i, text)| SpokenCaption {
                text,
                original_text: Some(text),
                start: i as f64 * (1. + gap),
                end: i as f64 * (1. + gap) + 1.,
            }),
            0.,
            1.,
            30.,
        )
        .unwrap()
    }
    #[test]
    fn percentages_and_amounts_move_only_the_fragment() {
        for (a, b, want) in [
            ("涨了6", ".3%比去年高", "涨了6.3%"),
            ("涨了6.", "3%比去年高", "涨了6.3%"),
            ("涨了６", "．３％比去年高", "涨了６．３％"),
            ("涨了6.3", "%比去年高", "涨了6.3%"),
            ("收入6", "500比去年高", "收入6500"),
            ("重量6", ".3 公斤比去年高", "重量6.3公斤"),
            ("重量6", "500 公斤比去年高", "重量6500公斤"),
            ("重量三百公", "斤比去年高", "重量三百公斤"),
            ("重量三百", "公斤比去年高", "重量三百公斤"),
            ("喝了500毫", "升比去年高", "喝了500毫升"),
            ("喝了500", "毫升比去年高", "喝了500毫升"),
            ("面积90平", "方米比去年高", "面积90平方米"),
            ("面积90平方", "米比去年高", "面积90平方米"),
            ("气温三十摄氏", "度比去年高", "气温三十摄氏度"),
            ("重量3", "500微克比去年高", "重量3500微克"),
            ("电量20千", "瓦时比去年高", "电量20千瓦时"),
            ("同比涨2个", "百分点比去年高", "同比涨2个百分点"),
            ("重量300公", "斤比去年高", "重量300公斤"),
            ("重量300", "公斤比去年高", "重量300公斤"),
            ("里程300 公", "里比去年高", "里程300 公里"),
            ("收入6,", "500比去年高", "收入6,500"),
            ("收入6", "500元比去年高", "收入6500元"),
            ("收入6", ",500,000.75元比去年高", "收入6,500,000.75元"),
            ("收入6", ",500,000比去年高", "收入6,500,000"),
            ("收入6", ",500比去年高", "收入6,500"),
            ("收入650", "0比去年高", "收入6500"),
            ("收入65", "00比去年高", "收入6500"),
        ] {
            let raw = cues(&[a, b], 0.);
            let output = prepare_auto_captions(raw.clone(), true, true, 1.);
            assert_eq!(output[0].words, want);
            assert_eq!(output[1].words, "比去年高");
            for (x, y) in output.iter().zip(raw) {
                assert_eq!(
                    (x.start, x.len, &x.original_text),
                    (y.start, y.len, &y.original_text)
                )
            }
        }
    }
    #[test]
    fn full_continuation_uses_real_outer_edges() {
        let out = prepare_auto_captions(cues(&["上涨6", ".3", "%", "还会涨"], 0.), true, true, 1.);
        assert_eq!(out.len(), 2);
        assert_eq!(out[0].words, "上涨6.3%");
        assert_eq!(out[0].original_text.as_deref(), Some("上涨6.3%"));
        assert_eq!(out[0].start + out[0].len, out[1].start);
        assert_eq!(out[1].start.display_seconds(), 3.);
        for (left, right) in [("增长6", ".3%！"), ("300公", "斤。")] {
            let raw = cues(&[left, right], 0.);
            let kept = prepare_auto_captions(raw.clone(), false, true, 1.);
            assert_eq!(kept.len(), 1);
            assert_eq!(kept[0].words, format!("{left}{right}"));
            assert_eq!(kept[0].start + kept[0].len, raw[1].start + raw[1].len);
        }
        let separate_point =
            prepare_auto_captions(cues(&["增长6", ".", "3%", "还会涨"], 0.), true, true, 1.);
        assert_eq!(separate_point.len(), 2);
        assert_eq!(separate_point[0].words, "增长6.3%");
        assert_eq!(separate_point[1].start.display_seconds(), 3.);
    }
    #[test]
    fn caption_unit_can_cross_three_intervals() {
        for (middle, want) in [
            ("500公", "重量6500公斤"),
            (".3 公", "重量6.3公斤"),
            ("公", "重量6公斤"),
        ] {
            let raw = cues(&["重量6", middle, "斤左右"], 0.);
            let out = prepare_auto_captions(raw.clone(), true, true, 1.);
            assert_eq!(out.len(), 2);
            assert_eq!(out[0].words, want);
            assert_eq!(out[1].words, "左右");
            assert_eq!(out[0].start, raw[0].start);
            assert_eq!(out[0].start + out[0].len, raw[1].start + raw[1].len);
            assert_eq!((out[1].start, out[1].len), (raw[2].start, raw[2].len));
        }
        let raw = cues(&["重量6", "公", "司开会"], 0.);
        assert_eq!(prepare_auto_captions(raw.clone(), true, true, 1.), raw);
    }

    #[test]
    fn caption_review_uses_render_cuts_and_reserves_only_quantity_repairs() {
        let input = [
            "每天喝500毫",
            "升左右",
            "今天去看大熊猫真有用",
            "吃药5毫克之后再吃东西",
        ]
        .map(|s| (s.to_owned(), s.to_owned(), true));
        let plan = caption_review_plan(&input, 7);
        assert!(plan[0].2 && plan[1].2);
        assert_eq!(plan[2].0, vec![4]);
        assert!(!plan[2].2 && !plan[3].2);
        assert!(plan[3].1.contains(&3) && plan[3].1.contains(&4));
        let three = ["面积90", "平", "方米左右"].map(|s| (s.to_owned(), s.to_owned(), true));
        assert!(caption_review_plan(&three, 10).iter().all(|p| p.2));
    }

    #[test]
    fn no_guessing_or_rewriting_user_edits() {
        for (a, b, gap) in [
            ("6000", "500元", 0.),
            ("6", "500元", 0.5),
            ("2026", "100人", 0.),
            ("6。", "500元", 0.),
            ("6", "7人", 0.),
            ("第6", "500元", 0.),
            ("6.3", "500元", 0.),
        ] {
            let raw = cues(&[a, b], gap);
            assert_eq!(prepare_auto_captions(raw.clone(), false, true, 1.), raw)
        }
        let mut raw = cues(&["6", ".3%大家好"], 0.);
        assert_eq!(prepare_auto_captions(raw.clone(), false, false, 1.), raw);
        raw[0].words = "改成了，7".into();
        assert_eq!(
            prepare_auto_captions(raw, true, true, 1.)[0].words,
            "改成了，7"
        );
        assert_eq!(
            clean("增长6 . 3 %，重量300 公斤！"),
            "增长6 . 3 % 重量300 公斤"
        );
        assert_eq!(
            clean("今天，增长6.3%，收入6,500元！12:30，-2℃。"),
            "今天 增长6.3% 收入6,500元 12:30 -2℃"
        );
    }
}
