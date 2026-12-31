// SPDX-License-Identifier: AGPL-3.0-or-later
//! Subtitle segmentation after recognition, independent of the model backend.
//! Never distribute an utterance's duration evenly across its characters.
//! Every split starts at an observed token start; punctuation changes text
//! boundaries only, not the source clock.

#[derive(Clone, Debug, PartialEq)]
pub struct TimedUnit {
    pub text: String,
    pub start: f64,
    pub end: f64,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Cue {
    pub text: String,
    pub start: f64,
    pub end: f64,
    pub units: Vec<TimedUnit>,
}

const MAX_UNITS: usize = 20_000;
const TARGET_WIDTH: usize = 17;
const MAX_WIDTH: usize = 22;
const MAX_SECONDS: f64 = 5.5;

fn punctuation(c: char) -> bool {
    matches!(
        c,
        '，' | '。'
            | '！'
            | '？'
            | '、'
            | '；'
            | '：'
            | ','
            | '.'
            | '!'
            | '?'
            | ';'
            | ':'
            | '…'
            | '“'
            | '”'
            | '‘'
            | '’'
            | '"'
            | '\''
            | '（'
            | '）'
            | '('
            | ')'
            | '《'
            | '》'
            | '【'
            | '】'
    )
}

fn sentence_end(c: char) -> bool {
    matches!(c, '。' | '！' | '？' | '；' | '.' | '!' | '?' | ';')
}

fn soft_end(c: char) -> bool {
    matches!(c, '，' | '、' | '：' | ',' | ':')
}

fn same_char(a: char, b: char) -> bool {
    a == b || a.eq_ignore_ascii_case(&b)
}

fn width(s: &str) -> usize {
    // Two ASCII display cells count roughly as one Han character. Keep
    // English words whole, including a numeric value with its unit.
    let cells: usize = s.chars().map(|c| if c.is_ascii() { 1 } else { 2 }).sum();
    cells.div_ceil(2).max(1)
}

/// Map real Paraformer token starts into display units. The published
/// timestamped checkpoint returns starts, not token-end times. In that
/// case an interior end uses the next observed start, capped at the
/// speech-tail bound. The final end uses a bounded tail within the VAD
/// window. Do not describe those bounded ends as measured token ends.
/// BPE continuation pieces are joined before segmentation.
pub fn timed_units(
    raw: &str,
    tokens: &[String],
    starts: &[f32],
    durations: &[f32],
    window_start: f64,
    window_end: f64,
) -> Result<Vec<TimedUnit>, String> {
    if !window_start.is_finite() || !window_end.is_finite() || window_end <= window_start {
        return Err("invalid speech window".into());
    }
    if tokens.is_empty() && raw.trim().is_empty() {
        return Ok(Vec::new());
    }
    if tokens.len() != starts.len()
        || tokens.is_empty()
        || tokens.len() > MAX_UNITS
        || (!durations.is_empty() && durations.len() != tokens.len())
    {
        return Err("recognizer did not return one timestamp per token".into());
    }
    let length = window_end - window_start;
    let mut times = Vec::with_capacity(starts.len());
    for (i, t) in starts.iter().enumerate() {
        let t = f64::from(*t);
        if !t.is_finite() || t < -0.001 || t > length + 0.03 || (i > 0 && t < times[i - 1]) {
            return Err("nonmonotonic or out-of-window token timestamp".into());
        }
        times.push(t.clamp(0.0, length));
    }
    let raw_chars: Vec<char> = raw.chars().collect();
    let mut raw_at = 0usize;
    let mut units: Vec<TimedUnit> = Vec::new();
    let mut continuation = false;
    for (i, token) in tokens.iter().enumerate() {
        let token = token.trim();
        let next_continuation = token.ends_with("@@");
        let piece = token
            .strip_suffix("@@")
            .unwrap_or(token)
            .trim_start_matches('▁');
        if piece.is_empty() || piece.starts_with('<') && piece.ends_with('>') {
            return Err("unexpected empty or control token in transcript".into());
        }
        // Preserve the recognized spelling and inter-word spacing. Match
        // the actual raw text, not an invented token-to-character ratio.
        let before = raw_at;
        for expected in piece.chars() {
            if expected.is_whitespace() {
                continue;
            }
            while raw_at < raw_chars.len() && raw_chars[raw_at].is_whitespace() {
                raw_at += 1;
            }
            if raw_at >= raw_chars.len() || !same_char(raw_chars[raw_at], expected) {
                return Err("recognized text and timed tokens disagree".into());
            }
            raw_at += 1;
        }
        let text: String = raw_chars[before..raw_at].iter().collect();
        let start = window_start + times[i];
        let next = times.get(i + 1).copied().unwrap_or(length);
        let observed = durations.get(i).map(|x| f64::from(*x));
        if observed.is_some_and(|x| !x.is_finite() || x < 0.0) {
            return Err("invalid token duration".into());
        }
        let end = window_start
            + observed.map_or_else(
                || (times[i] + 0.50).min(next).min(length),
                |v| (times[i] + v).min(next).min(length),
            );
        let join = continuation
            || (units.last().is_some_and(|last| {
                last.text
                    .chars()
                    .last()
                    .is_some_and(|c| c.is_ascii_alphanumeric())
                    && text
                        .chars()
                        .next()
                        .is_some_and(|c| c.is_ascii_alphanumeric())
            }));
        if join {
            let last = units.last_mut().ok_or("orphan continuation token")?;
            last.text.push_str(&text);
            last.end = last.end.max(end);
        } else {
            units.push(TimedUnit { text, start, end });
        }
        continuation = next_continuation;
    }
    if continuation || raw_chars[raw_at..].iter().any(|c| !c.is_whitespace()) {
        return Err("incomplete timed transcript".into());
    }
    // A zero-duration subpiece must stay with adjacent speech. Combining
    // does not add a fabricated timestamp or drop any recognized content.
    let mut merged: Vec<TimedUnit> = Vec::new();
    for unit in units {
        if let Some(last) = merged.last_mut() {
            if last.end <= last.start || unit.end <= unit.start || unit.start <= last.start {
                last.text.push_str(&unit.text);
                last.end = last.end.max(unit.end);
                continue;
            }
        }
        merged.push(unit);
    }
    if merged.iter().any(|u| u.end <= u.start) {
        return Err("degenerate timed transcript".into());
    }
    Ok(merged)
}

/// Attach punctuation to existing tokens. Restoration may add punctuation
/// or whitespace and vary ASCII letter case, but must not add/drop/reorder
/// recognized lexical content. A mismatch returns an error so the caller
/// can keep the original timed words, rather than corrupt the timeline.
pub fn restore_punctuation(
    units: &[TimedUnit],
    punctuated: &str,
) -> Result<Vec<TimedUnit>, String> {
    if units.is_empty() {
        return Ok(Vec::new());
    }
    let chars: Vec<char> = punctuated.chars().collect();
    let mut out = units.to_vec();
    let mut at = 0;
    // Match every original non-whitespace character, including decimal
    // points, apostrophes and other punctuation already in the transcript.
    let original: Vec<(usize, char)> = units
        .iter()
        .enumerate()
        .flat_map(|(i, u)| {
            u.text
                .chars()
                .filter(|c| !c.is_whitespace())
                .map(move |c| (i, c))
        })
        .collect();
    if original.is_empty() {
        return Err("empty timed lexical unit".into());
    }
    let mut assigned = vec![String::new(); units.len()];
    let mut prior = None;
    for (j, &(idx, c)) in original.iter().enumerate() {
        let previous = j.checked_sub(1).and_then(|k| original.get(k)).copied();
        while at < chars.len() && !same_char(chars[at], c) {
            let added = chars[at];
            if !added.is_whitespace() && !punctuation(added) {
                return Err("punctuation changed recognized content".into());
            }
            if previous.is_some_and(|(prev, pc)| {
                prev == idx && pc.is_ascii_alphanumeric() && c.is_ascii_alphanumeric()
            }) {
                return Err("punctuation changed a recognized word or number".into());
            }
            let owner = if added.is_whitespace() {
                idx
            } else {
                prior.unwrap_or(idx)
            };
            assigned[owner].push(added);
            at += 1;
        }
        if at == chars.len() {
            return Err("punctuation dropped recognized content".into());
        }
        assigned[idx].push(chars[at]);
        at += 1;
        prior = Some(idx);
    }
    while at < chars.len() {
        if !punctuation(chars[at]) && !chars[at].is_whitespace() {
            return Err("punctuation changed recognized content".into());
        }
        assigned[prior.unwrap_or(0)].push(chars[at]);
        at += 1;
    }
    for i in 1..units.len() {
        let a = units[i - 1].text.trim_end().chars().last();
        let b = units[i].text.chars().next();
        if a.is_some_and(|c| c.is_ascii_alphanumeric())
            && b.is_some_and(|c| c.is_whitespace())
            && units[i]
                .text
                .trim_start()
                .chars()
                .next()
                .is_some_and(|c| c.is_ascii_alphanumeric())
            && assigned[i - 1]
                .chars()
                .last()
                .is_some_and(|c| c.is_ascii_alphanumeric())
            && assigned[i]
                .chars()
                .next()
                .is_some_and(|c| c.is_ascii_alphanumeric())
        {
            return Err("punctuation merged recognized words".into());
        }
    }
    for (u, text) in out.iter_mut().zip(assigned) {
        if text.trim().is_empty() {
            return Err("empty punctuation unit".into());
        }
        u.text = text;
    }
    Ok(out)
}

// Avoid obvious orphan grammatical particles and split numbers/units. The
// learned punctuation model supplies semantic boundaries; these checks are
// a secondary constraint, not a replacement for language understanding.
fn boundary_penalty(left: &str, right: &str) -> f64 {
    let l = left.trim_end().chars().last().unwrap_or(' ');
    let r = right.trim_start().chars().next().unwrap_or(' ');
    if sentence_end(l) {
        return -10.0;
    }
    if soft_end(l) {
        return -7.0;
    }
    let mut penalty = 4.0;
    if matches!(
        l,
        '的' | '地'
            | '得'
            | '把'
            | '被'
            | '很'
            | '最'
            | '不'
            | '没'
            | '在'
            | '与'
            | '和'
            | '或'
            | '从'
            | '第'
            | '之'
    ) {
        penalty += 10.0;
    }
    if matches!(
        r,
        '的' | '地'
            | '得'
            | '了'
            | '着'
            | '过'
            | '吗'
            | '呢'
            | '啊'
            | '吧'
            | '们'
            | '者'
            | '量'
            | '率'
    ) {
        penalty += 10.0;
    }
    if (l.is_ascii_digit()
        || matches!(
            l,
            '一' | '二'
                | '三'
                | '四'
                | '五'
                | '六'
                | '七'
                | '八'
                | '九'
                | '十'
                | '百'
                | '千'
                | '万'
                | '点'
        ))
        && (r.is_ascii_alphanumeric()
            || matches!(
                r,
                '个' | '次'
                    | '天'
                    | '年'
                    | '月'
                    | '日'
                    | '岁'
                    | '分'
                    | '秒'
                    | '克'
                    | '毫'
                    | '元'
                    | '点'
                    | '型'
                    | '倍'
                    | '万'
                    | '百'
                    | '千'
                    | '十'
                    | '一'
                    | '二'
                    | '三'
                    | '四'
                    | '五'
                    | '六'
                    | '七'
                    | '八'
                    | '九'
            ))
    {
        penalty += 50.0;
    }
    penalty
}

fn boundary_cost(units: &[TimedUnit], i: usize) -> f64 {
    if i >= units.len() {
        return 0.0;
    }
    let a = &units[i - 1];
    let b = &units[i];
    let gap = (b.start - a.end).max(0.0);
    boundary_penalty(&a.text, &b.text) - (gap * 12.0).min(12.0)
}

/// A bounded dynamic program favors sentence endings, then learned soft
/// punctuation, then observed gaps. Text and source-clock coverage cannot
/// disappear; the last short phrase may remain short instead of being
/// artificially stretched across silence.
pub fn segment(units: &[TimedUnit]) -> Result<Vec<Cue>, String> {
    if units.is_empty() {
        return Ok(Vec::new());
    }
    if units.len() > MAX_UNITS {
        return Err("too many timed units".into());
    }
    for (i, u) in units.iter().enumerate() {
        if u.text.trim().is_empty()
            || !u.start.is_finite()
            || !u.end.is_finite()
            || u.start < 0.0
            || u.end <= u.start
            || (i > 0 && u.start < units[i - 1].end - 0.000_001)
        {
            return Err("invalid or overlapping timed units".into());
        }
    }
    let n = units.len();
    let mut cost = vec![f64::INFINITY; n + 1];
    let mut next = vec![n; n];
    cost[n] = 0.0;
    for i in (0..n).rev() {
        let mut cells = 0usize;
        for j in i..n {
            cells += width(&units[j].text);
            let seconds = units[j].end - units[i].start;
            if j > i && (cells > MAX_WIDTH || seconds > MAX_SECONDS) {
                break;
            }
            if j > i && units[j].start - units[j - 1].end > 0.75 {
                break;
            }
            let short = if cells < 8 && j + 1 < n {
                (8 - cells) as f64 * 1.8
            } else {
                0.0
            };
            let target = (cells as f64 - TARGET_WIDTH as f64).abs() * 0.18;
            let fast = if seconds < 0.7 && j + 1 < n {
                (0.7 - seconds) * 5.0
            } else {
                0.0
            };
            let score = 2.5 + short + target + fast + boundary_cost(units, j + 1) + cost[j + 1];
            if score < cost[i] {
                cost[i] = score;
                next[i] = j + 1;
            }
        }
    }
    let mut result = Vec::new();
    let mut i = 0;
    while i < n {
        let mut j = next[i];
        if j <= i || j > n {
            return Err("subtitle segmentation made no progress".into());
        }
        // A very short final fragment after a comma is hard to read and
        // needlessly flashes. Merge only on the original token boundaries,
        // within the existing width/time limits and without crossing silence
        // or a complete sentence. Never discard a final word.
        if j < n && next[j] == n {
            let tail = units[j..n].iter().map(|u| width(&u.text)).sum::<usize>();
            let combined = units[i..n].iter().map(|u| width(&u.text)).sum::<usize>();
            let boundary = units[j - 1].text.trim_end().chars().last();
            if tail <= 3
                && combined <= MAX_WIDTH
                && units[n - 1].end - units[i].start <= MAX_SECONDS
                && boundary.is_some_and(|c| !sentence_end(c))
                && units[j..n]
                    .iter()
                    .enumerate()
                    .all(|(k, u)| u.start - units[j + k - 1].end <= 0.35)
            {
                j = n;
            }
        }
        let text = units[i..j]
            .iter()
            .map(|u| u.text.as_str())
            .collect::<String>();
        result.push(Cue {
            text: text.trim().to_owned(),
            start: units[i].start,
            end: units[j - 1].end,
            units: units[i..j].to_vec(),
        });
        i = j;
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn unit(text: &str, start: f64, end: f64) -> TimedUnit {
        TimedUnit {
            text: text.into(),
            start,
            end,
        }
    }
    fn chinese(s: &str) -> Vec<TimedUnit> {
        s.chars()
            .enumerate()
            .map(|(i, c)| unit(&c.to_string(), i as f64 * 0.25, (i + 1) as f64 * 0.25))
            .collect()
    }
    #[test]
    fn timed_tokens_preserve_bpe_and_source_offset() {
        let words = ["ye@@", "ster@@", "day", "是", "周", "一"].map(str::to_owned);
        let v = timed_units(
            "yesterday 是周一",
            &words,
            &[0.1, 0.3, 0.5, 0.9, 1.1, 1.3],
            &[],
            3.,
            5.,
        )
        .unwrap();
        assert_eq!(v[0].text, "yesterday");
        assert!((v[0].start - 3.1).abs() < 0.0001);
        assert_eq!(v.len(), 4);
        assert_eq!(
            v.iter().map(|u| u.text.as_str()).collect::<String>(),
            "yesterday 是周一"
        );
    }
    #[test]
    fn no_fake_times_or_dropped_tokens() {
        let a = ["你".into(), "好".into()];
        assert!(timed_units("你好", &a, &[], &[], 0., 2.).is_err());
        assert!(timed_units("你好", &a, &[0.8, 0.2], &[], 0., 2.).is_err());
        assert!(timed_units("你好", &a, &[f32::NAN, 0.2], &[], 0., 2.).is_err());
        assert!(timed_units("你好", &a, &[0.2, 3.0], &[], 0., 2.).is_err());
        assert!(timed_units("你坏", &a, &[0.2, 0.5], &[], 0., 2.).is_err());
    }
    #[test]
    fn restoration_only_inserts_punctuation() {
        let v = chinese("今天我们学习剪辑明天我们继续练习");
        let out = restore_punctuation(&v, "今天我们学习剪辑，明天我们继续练习。").unwrap();
        assert_eq!(
            out.iter().map(|u| u.text.as_str()).collect::<String>(),
            "今天我们学习剪辑，明天我们继续练习。"
        );
        assert_eq!(
            out.iter().map(|u| (u.start, u.end)).collect::<Vec<_>>(),
            v.iter().map(|u| (u.start, u.end)).collect::<Vec<_>>()
        );
        assert!(restore_punctuation(&v, "今天学习剪辑，明天继续练习。").is_err());
    }
    #[test]
    fn mixed_language_punctuation_alignment() {
        let v = vec![
            unit("hello", 0., 0.6),
            unit("你", 0.7, 0.9),
            unit("好", 0.9, 1.2),
            unit(" world", 1.5, 2.1),
        ];
        let r = restore_punctuation(&v, "Hello，你好，world。").unwrap();
        assert_eq!(
            r.iter().map(|u| u.text.as_str()).collect::<String>(),
            "Hello，你好，world。"
        );
        assert_eq!(r[0].text, "Hello，");
        assert_eq!(r[3].text, "world。");
    }
    #[test]
    fn original_decimal_and_ascii_word_are_preserved() {
        let v = vec![unit("3.14", 0., 0.8), unit("公里", 0.8, 1.4)];
        assert!(restore_punctuation(&v, "314公里。").is_err());
        assert!(restore_punctuation(&v, "3.14公里。").is_ok());
        let v = vec![unit("word", 0., 1.)];
        assert!(restore_punctuation(&v, "wo,rd").is_err());
    }
    #[test]
    fn sentence_ends_and_word_budget() {
        let v = chinese("今天我们学习剪辑明天我们继续练习这是一个字幕分段测试");
        let r = restore_punctuation(
            &v,
            "今天我们学习剪辑，明天我们继续练习。这是一个字幕分段测试。",
        )
        .unwrap();
        let cues = segment(&r).unwrap();
        assert!(cues.len() >= 3);
        assert!(cues.iter().all(|c| width(&c.text) <= MAX_WIDTH));
        assert_eq!(
            cues.iter().map(|c| c.text.as_str()).collect::<String>(),
            "今天我们学习剪辑，明天我们继续练习。这是一个字幕分段测试。"
        );
        assert_eq!(cues[0].start, 0.);
        assert_eq!(cues.last().unwrap().end, v.last().unwrap().end);
    }
    #[test]
    fn silence_not_filled() {
        let v = vec![unit("你好", 0.2, 0.8), unit("继续", 3.0, 3.5)];
        let cues = segment(&v).unwrap();
        assert_eq!(cues.len(), 2);
        assert_eq!(cues[0].end, 0.8);
        assert_eq!(cues[1].start, 3.);
    }
    #[test]
    fn long_latin_word_not_split() {
        let v = vec![
            unit("internationalization", 0., 1.1),
            unit("测试", 1.2, 1.8),
        ];
        let r = segment(&v).unwrap();
        assert!(r.iter().any(|c| c.text.contains("internationalization")));
    }
    #[test]
    fn brief_final_fragment_merges_without_dropping_words() {
        let v = chinese(
            "\u{5927}\u{5bb6}\u{5982}\u{679c}\u{5bf9}\u{6211}\u{7684}\u{7814}\u{7a76}\u{611f}\u{5174}\u{8da3}\u{5462}\u{4f60}",
        );
        let punctuated = "\u{5927}\u{5bb6}\u{5982}\u{679c}\u{5bf9}\u{6211}\u{7684}\u{7814}\u{7a76}\u{611f}\u{5174}\u{8da3}\u{5462}\u{ff0c}\u{4f60}\u{3002}";
        let units = restore_punctuation(&v, punctuated).unwrap();
        let cues = segment(&units).unwrap();
        assert_eq!(cues.len(), 1);
        assert_eq!(cues[0].text, punctuated);
        assert_eq!(cues[0].end, v.last().unwrap().end);
    }
    #[test]
    fn never_merge_tail_across_sentence_or_silence() {
        let v = vec![
            unit(
                "\u{4eca}\u{5929}\u{6211}\u{4eec}\u{5b66}\u{4e60}\u{526a}\u{8f91}\u{3002}",
                0.,
                2.,
            ),
            unit("\u{597d}\u{3002}", 3., 3.5),
        ];
        let cues = segment(&v).unwrap();
        assert_eq!(cues.len(), 2);
        assert_eq!(cues[1].start, 3.);
    }
    #[test]
    fn reject_bad_input() {
        assert!(segment(&[unit("你", 0.2, 0.1)]).is_err());
        assert!(segment(&[unit("你", 0.2, 0.8), unit("好", 0.4, 1.2)]).is_err());
        assert!(segment(&[unit("你", f64::NAN, 1.0)]).is_err());
        assert_eq!(segment(&[]).unwrap(), vec![]);
    }
}
