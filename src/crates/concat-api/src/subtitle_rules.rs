// SPDX-License-Identifier: AGPL-3.0-or-later
//! Literal substitutions on finished subtitle text only. Do not run on raw
//! transcripts, regular titles, or on each redraw of an existing project.
use super::ApiError;
use concat_doc::commands::Cue;
use std::collections::BTreeMap;

#[derive(Default)]
pub(super) struct Rules<'a>(BTreeMap<char, Vec<(&'a str, &'a str)>>);
impl<'a> Rules<'a> {
    pub(super) fn new(pairs: &'a [(String, String)]) -> Result<Self, ApiError> {
        let mut rules = Self::default();
        for (source, replacement) in pairs {
            if source.trim().is_empty()
                || replacement.is_empty()
                || source.contains(['\n', '\r'])
                || replacement.contains(['\n', '\r'])
            {
                return Err(ApiError::invalid(
                    "Each subtitle rule needs a literal source and a replacement on one line",
                ));
            }
            let first = source.chars().next().unwrap();
            rules
                .0
                .entry(first)
                .or_default()
                .push((source, replacement));
        }
        for group in rules.0.values_mut() {
            group.sort_unstable_by_key(|(word, _)| (std::cmp::Reverse(word.len()), *word));
            if group.windows(2).any(|p| p[0].0 == p[1].0) {
                return Err(ApiError::invalid("Duplicate subtitle rule"));
            }
        }
        Ok(rules)
    }

    pub(super) fn matches(&self, input: &str) -> bool {
        !self.0.is_empty()
            && input.char_indices().any(|(at, c)| {
                self.0.get(&c).is_some_and(|group| {
                    group
                        .iter()
                        .any(|(source, _)| input[at..].starts_with(source))
                })
            })
    }

    fn substitute(&self, mut input: &str) -> (String, Vec<u32>) {
        // Every boundary is in Unicode scalars, including astral emoji.
        // Known match offsets avoid guessing times by re-matching repeated words.
        let mut offsets = vec![0];
        let mut out = String::with_capacity(input.len());
        while let Some(c) = input.chars().next() {
            if let Some(&(source, value)) = self
                .0
                .get(&c)
                .and_then(|group| group.iter().find(|(source, _)| input.starts_with(source)))
            {
                let start = *offsets.last().unwrap() as u64;
                let count = source.chars().count() as u64;
                let width = value.chars().count() as u64;
                offsets.extend((1..=count).map(|k| (start + k * width / count) as u32));
                out.push_str(value);
                input = &input[source.len()..];
            } else {
                offsets.push(offsets.last().unwrap() + 1);
                out.push(c);
                input = &input[c.len_utf8()..];
            }
        }
        (out, offsets)
    }

    #[cfg(test)]
    fn replace(&self, input: &str) -> String {
        self.substitute(input).0
    }

    pub(super) fn apply_to(&self, cue: &mut Cue) {
        let (display, offsets) = self.substitute(&cue.words);
        if display == cue.words {
            return;
        }
        cue.times.retain_mut(|word| {
            let Some(&from) = offsets.get(word.from as usize) else {
                return false;
            };
            let Some(&to) = offsets.get(word.to as usize) else {
                return false;
            };
            word.from = from;
            word.to = to;
            from < to
        });
        let before = std::mem::replace(&mut cue.words, display);
        cue.original_text.get_or_insert(before);
    }
}

pub(super) fn apply(cues: &mut [Cue], pairs: &[(String, String)]) -> Result<(), ApiError> {
    if pairs.is_empty() {
        return Ok(());
    }
    let rules = Rules::new(pairs)?;
    for cue in cues {
        if rules.matches(&cue.words) {
            rules.apply_to(cue);
        }
    }
    Ok(())
}

/// Match each display cue once, before a numeric continuation can move text
/// across its edges. A matching cue is a barrier for repairs on both sides.
pub(super) fn prepare_auto(
    cues: Vec<Cue>,
    hide: bool,
    protect: bool,
    speed: f64,
    pairs: &[(String, String)],
) -> Result<Vec<Cue>, ApiError> {
    use concat_host::captions::prepare_auto_captions;
    if pairs.is_empty() || !protect {
        let mut prepared = prepare_auto_captions(cues, hide, protect, speed);
        apply(&mut prepared, pairs)?;
        return Ok(prepared);
    }
    let rules = Rules::new(pairs)?;
    let mut out = Vec::with_capacity(cues.len());
    let mut pending = Vec::new();
    for cue in cues {
        // Retain uncleaned punctuation (including an isolated decimal
        // point) in unmatched runs until the host has seen the neighbours.
        let display = prepare_auto_captions(vec![cue.clone()], hide, false, speed).pop();
        if let Some(mut display) = display
            && rules.matches(&display.words)
        {
            out.extend(prepare_auto_captions(
                std::mem::take(&mut pending),
                hide,
                true,
                speed,
            ));
            rules.apply_to(&mut display);
            out.push(display);
        } else {
            pending.push(cue);
        }
    }
    out.extend(prepare_auto_captions(pending, hide, true, speed));
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn caption_rules_are_literal_leftmost_longest_and_never_cascade() {
        let pairs = [
            ("糖", "🍬"),
            ("干细胞", "干某包"),
            ("干某包", "   "),
            ("二型糖", "二型🍭"),
            ("a.*", "$1="),
            ("a b", "👩‍⚕️"),
        ]
        .map(|(k, v)| (k.to_owned(), v.to_owned()));
        let rules = Rules::new(&pairs).unwrap();
        assert_eq!(rules.replace("干细胞干细胞干某包"), "干某包干某包   ");
        assert_eq!(rules.replace("干细 胞 二型糖和糖"), "干细 胞 二型🍭和🍬");
        assert_eq!(rules.replace("a.*ABC a b a  b"), "$1=ABC 👩‍⚕️ a  b");
        assert_eq!(rules.replace("干某包"), "   ");
        assert_eq!(rules.replace("甲干某包乙"), "甲   乙");
        assert_eq!(rules.replace("干细"), "干细");
        assert_eq!(rules.replace("胞"), "胞");
        assert!(Rules::new(&[("糖".into(), "x".into()), ("糖".into(), "y".into())]).is_err());
    }
}
