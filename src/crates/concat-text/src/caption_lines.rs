// SPDX-License-Identifier: AGPL-3.0-or-later
//! Soft wraps are byte ranges in the original paragraph. Never rewrite word or run offsets.
use std::ops::Range;

use icu_segmenter::{WordSegmenter, options::WordBreakInvariantOptions};

fn digit(c: char) -> bool {
    c.is_ascii_digit() || ('０'..='９').contains(&c)
}
fn quantity(c: char) -> bool {
    digit(c) || "零〇一二两三四五六七八九十百千万亿".contains(c)
}

// Only quantities need a hard constraint. General vocabulary is segmented
// by ICU below. Group metric prefixes and bases once for both callers.
fn units() -> &'static [String] {
    static UNITS: std::sync::LazyLock<Vec<String>> = std::sync::LazyLock::new(|| {
        let mut list: Vec<String> = [
            "平方公里",
            "平方千米",
            "平方米",
            "平方厘米",
            "平方毫米",
            "立方米",
            "立方厘米",
            "立方毫米",
            "千瓦时",
            "摄氏度",
            "华氏度",
            "个百分点",
            "人民币",
            "美元",
            "欧元",
            "万元",
            "亿元",
            "元",
            "℃",
            "℉",
            "公斤",
            "公里",
            "公分",
            "公顷",
            "公吨",
            "海里",
            "英里",
            "英尺",
            "英寸",
            "小时",
            "分钟",
            "秒钟",
            "毫安时",
            "千焦",
            "千卡",
            "英镑",
            "日元",
            "港元",
            "加元",
        ]
        .into_iter()
        .map(str::to_owned)
        .collect();
        for (prefixes, bases) in [
            ("千厘毫微纳", "米"),
            ("千毫微纳", "克"),
            ("毫微纳", "升秒"),
            ("千兆吉毫微", "瓦伏安赫"),
            ("千兆吉", "帕"),
        ] {
            for p in prefixes.chars() {
                list.extend(bases.chars().map(|b| format!("{p}{b}")));
            }
        }
        list
    });
    &UNITS
}

/// Number plus unit, possibly interrupted at any internal character of the
/// unit. Returns bytes to move from the right, never inferred digits.
pub fn quantity_continuation(left: &str, right: &str, following: Option<&str>) -> Option<usize> {
    let left = left.trim_end();
    let r = right.trim_start();
    if r.is_empty() || !left.chars().rev().take(5).any(quantity) {
        return None;
    }
    let mut longest = 0;
    for unit in units() {
        for (at, _) in unit.char_indices() {
            let (prefix, tail) = unit.split_at(at);
            let Some(amount) = left.strip_suffix(prefix) else {
                continue;
            };
            let amount = amount.trim_end();
            if !amount.ends_with(quantity) || (unit == "元" && !amount.ends_with(digit)) {
                continue;
            }
            if r.starts_with(tail) {
                longest = longest.max(tail.len());
            } else if let Some(suffix) = tail.strip_prefix(r)
                && following.is_some_and(|s| s.trim_start().starts_with(suffix))
            {
                longest = longest.max(r.len());
            }
        }
    }
    (longest > 0).then_some(right.len() - r.len() + longest)
}

fn numeric_boundary(left: &str, right: &str) -> bool {
    let joiner = |c: char| matches!(c, '.' | '．' | ':' | '：' | ',' | '-' | '–' | '/');
    let mut l = left.chars().rev();
    let mut r = right.chars();
    let (Some(a), Some(b)) = (l.next(), r.next()) else {
        return false;
    };
    if matches!((a, b), ('公', '斤' | '里') | ('万' | '亿', '元'))
        || quantity_continuation(left, right, None).is_some()
    {
        return true;
    }
    (digit(a)
        && (matches!(
            b,
            '%' | '％'
                | '‰'
                | '℃'
                | '°'
                | '元'
                | '岁'
                | '年'
                | '月'
                | '日'
                | '秒'
                | '克'
                | '米'
                | '斤'
                | '升'
                | '吨'
        ) || digit(b)
            || (joiner(b) && r.find(|c| !c.is_whitespace()).is_some_and(digit))))
        || (digit(b)
            && (matches!(a, '￥' | '¥' | '$' | '€' | '£' | '+')
                || (joiner(a) && l.find(|c| !c.is_whitespace()).is_some_and(digit))))
}

// Dictionary boundaries are preferences. The line count, hard constraints
// and measured width still win. Repeated filler has no semantic boundary.
fn word_costs(text: &str, balanced: bool) -> Vec<usize> {
    let mut costs = vec![0; text.len() + 1];
    if !balanced || !text.chars().any(|c| ('\u{3400}'..='\u{9fff}').contains(&c)) {
        return costs;
    }
    let segmenter = WordSegmenter::new_auto(WordBreakInvariantOptions::default());
    let mut start = 0;
    for end in segmenter.segment_str(text) {
        let token = &text[start..end];
        if let Some(first) = token.chars().next()
            && token.chars().any(|c| c != first)
        {
            for (at, _) in token.char_indices().skip(1) {
                costs[start + at] = 13;
            }
        }
        start = end;
    }
    costs
}

/// The local draft before font measurement. Positions are UTF-16 indices
/// for the Android editor. Only the short boundary windows leave the device.
pub fn caption_line_plan(text: &str, limit: usize) -> (Vec<usize>, Vec<usize>) {
    if text.chars().take(257).count() > 256 {
        return (vec![], vec![]);
    }
    let mut positions = vec![0; text.len() + 1];
    let mut utf16 = 0;
    let mut protected = Vec::new();
    for (i, c) in text.char_indices() {
        positions[i] = utf16;
        if i > 0 && numeric_boundary(text[..i].trim_end(), text[i..].trim_start()) {
            protected.push(utf16);
        }
        utf16 += c.len_utf16();
    }
    let rows = wrap(text, limit.clamp(6, 24), true, |_| true).unwrap_or_default();
    let cuts = rows
        .iter()
        .skip(1)
        .map(|row| positions[row.start])
        .collect();
    (cuts, protected)
}

pub(super) fn wrap(
    text: &str,
    limit: usize,
    balanced: bool,
    mut fits: impl FnMut(Range<usize>) -> bool,
) -> Option<Vec<Range<usize>>> {
    if text.chars().take(257).count() > 256 {
        return None;
    }
    let start = text.len() - text.trim_start().len();
    let end = text.trim_end().len();
    if start >= end {
        return Some(std::iter::once(0..0).collect());
    }
    // (end of previous row, beginning of next row, visible characters so far).
    let mut cuts = vec![(start, start, 0usize)];
    let mut count = 0;
    let mut last = start;
    for (i, _) in unicode_linebreak::linebreaks(text) {
        if i <= start || i >= end {
            continue;
        }
        let a = text[..i].trim_end().len();
        let b = text.len() - text[i..].trim_start().len();
        if a <= last || b >= end || numeric_boundary(&text[..a], &text[b..]) {
            continue;
        }
        count += text[last..a].chars().filter(|c| !c.is_whitespace()).count();
        cuts.push((a, b, count));
        last = b;
    }
    count += text[last..end]
        .chars()
        .filter(|c| !c.is_whitespace())
        .count();
    cuts.push((end, end, count));
    if count <= limit && fits(start..end) {
        return Some(std::iter::once(start..end).collect());
    }
    let costs = word_costs(text, balanced);
    // Try the exact distribution before searching. Ordinary Chinese paragraphs
    // need just one measurement per row, even while dragging the size control.
    if count > limit {
        let rows = count.div_ceil(limit);
        let mut from = 0;
        let mut ideal = Vec::with_capacity(rows);
        for row in 0..rows {
            let target = if balanced {
                count / rows + usize::from(row >= rows - count % rows)
            } else {
                limit.min(count - cuts[from].2)
            };
            let Ok(to) = cuts.binary_search_by_key(&(cuts[from].2 + target), |cut| cut.2) else {
                break;
            };
            let line = cuts[from].1..cuts[to].0;
            if costs[line.end] != 0 || !fits(line.clone()) {
                break;
            }
            ideal.push(line);
            from = to;
        }
        if ideal.len() == rows {
            return Some(ideal);
        }
    }
    // The fewest legal rows first. Minimizing sum of squares gives equal rows;
    // among ties, shorter rows go first. One indivisible token may exceed the
    // character budget, but never the measured safe width.
    let mut best = vec![None; cuts.len()];
    best[cuts.len() - 1] = Some((0usize, 0usize, 0usize, 0usize));
    for i in (0..cuts.len() - 1).rev() {
        for j in i + 1..cuts.len() {
            let n = cuts[j].2 - cuts[i].2;
            if n > limit && j > i + 1 {
                break;
            }
            let Some((rows, cost, ..)) = best[j] else {
                continue;
            };
            let rank = (
                rows + 1,
                if balanced {
                    cost + n * n + costs[cuts[j].0]
                } else {
                    0
                },
                if balanced { n } else { usize::MAX - n },
                j,
            );
            if best[i].is_none_or(|prev| rank < prev) && fits(cuts[i].1..cuts[j].0) {
                best[i] = Some(rank);
            }
        }
    }
    let mut lines = Vec::new();
    let mut i = 0;
    while i + 1 < cuts.len() {
        let j = best[i]?.3;
        lines.push(cuts[i].1..cuts[j].0);
        i = j;
    }
    Some(lines)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn split(text: &str, limit: usize) -> Vec<&str> {
        wrap(text, limit, true, |_| true)
            .unwrap()
            .into_iter()
            .map(|r| &text[r])
            .collect()
    }
    #[test]
    fn chinese_balances_every_remainder() {
        for cap in 6..=24 {
            for n in 1usize..=80 {
                let text = "字".repeat(n);
                let parts = split(&text, cap);
                let rows = n.div_ceil(cap);
                assert_eq!(parts.len(), rows);
                assert_eq!(parts.concat(), text);
                for (i, line) in parts.iter().enumerate() {
                    assert_eq!(
                        line.chars().count(),
                        n / rows + usize::from(i >= rows - n % rows)
                    );
                }
            }
        }
    }
    #[test]
    fn spaces_are_measured_but_not_counted() {
        let text = "  今天 我们 走进　古城 看看百年前的街道 ";
        assert_eq!(
            split(text, 12),
            ["今天 我们 走进　古城", "看看百年前的街道"]
        );
        assert_eq!(split("今天 我们走进古城看看百年前的街道", 10).len(), 2);
        assert_eq!(
            split("今天带你走进古城看看一百年前的街道", 12),
            ["今天带你走进古城", "看看一百年前的街道"]
        );
        assert_eq!(split("今天 我们 走进 古城", 8).len(), 1);
        let rows = wrap(text, 12, true, |r| text[r].chars().count() <= 8).unwrap();
        assert_eq!(rows.len(), 3);
        let filled = wrap("今天带你走进古城看看百年前的街道", 12, false, |_| true).unwrap();
        assert_eq!(filled, [0..36, 36..48]);
    }
    #[test]
    fn caption_dictionary_avoids_midword_cuts_without_adding_rows() {
        for term in [
            "大熊猫",
            "糖尿病",
            "胰岛素",
            "胆固醇",
            "高血压",
            "牛奶",
            "街道",
        ] {
            let sentence = format!("今天去看{term}真有用");
            let rows = split(&sentence, 7);
            assert_eq!(rows.len(), 2);
            assert!(rows.iter().any(|row| row.contains(term)), "{term} {rows:?}");
            assert_eq!(rows.concat(), sentence);
        }
        let sentence = "今天去看大熊猫真有用";
        let (offsets, _) = caption_line_plan(sentence, 7);
        assert_eq!(offsets, vec![4]);
        assert_eq!(split("今天去看大熊猫真有用", 5).len(), 2);
        let s = "🍬今天去看大熊猫真的非常有意思呀";
        let (cuts, _) = caption_line_plan(s, 6);
        let rows = split(s, 6);
        assert_eq!(cuts.len(), 2);
        assert_eq!(cuts[0], rows[0].encode_utf16().count());
        assert_eq!(cuts[1], rows[..2].concat().encode_utf16().count());
    }

    #[test]
    fn numeric_tokens_stay_together() {
        assert!(
            split("今天有三百公斤苹果在这里", 7)
                .iter()
                .any(|line| line.contains("公斤"))
        );
        for token in [
            "6.3%",
            "６．３％",
            "6500",
            "6,500",
            "12:30",
            "2026-01-02",
            "6.3 %",
            "6 . 3 %",
            "6500元",
            "500毫升",
            "50微克",
            "90平方米",
            "36摄氏度",
            "3立方厘米",
            "10千瓦时",
            "5分钟",
            "2个百分点",
            "300公斤",
            "300 公斤",
            "30万元",
            "6公里",
            "￥6500",
            "3.5℃",
            "OpenAI",
        ] {
            let s = format!("今年的增长达到{token}已经超过了预期");
            for cap in 6..=14 {
                let parts = split(&s, cap);
                assert!(parts.iter().any(|x| x.contains(token)), "{cap} {parts:?}");
            }
        }
    }
}
