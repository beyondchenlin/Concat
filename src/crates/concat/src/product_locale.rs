// SPDX-License-Identifier: AGPL-3.0-or-later

//! Product-owned translation delta. The upstream locale files remain upstream-owned.
//! A changed upstream value is a review failure, never an implicit override.
//! The embedded asset has no user data, paths, credentials or permission semantics.

use serde::{
    Deserialize, Deserializer,
    de::{MapAccess, Visitor},
};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::sync::OnceLock;
use std::{fmt, marker::PhantomData};

type Strings = HashMap<String, String>;

/// Unlike serde's default map reader, reject duplicate JSON keys instead of
/// letting a later value silently replace an earlier security-sensitive value.
fn unique_map<'de, D, V>(deserializer: D) -> Result<BTreeMap<String, V>, D::Error>
where
    D: Deserializer<'de>,
    V: Deserialize<'de>,
{
    struct Unique<V>(PhantomData<V>);
    impl<'de, V: Deserialize<'de>> Visitor<'de> for Unique<V> {
        type Value = BTreeMap<String, V>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("an object with unique keys")
        }
        fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Self::Value, M::Error> {
            let mut out = BTreeMap::new();
            while let Some((key, value)) = map.next_entry::<String, V>()? {
                if out.insert(key.clone(), value).is_some() {
                    return Err(serde::de::Error::custom(format!(
                        "duplicate locale key: {key}"
                    )));
                }
            }
            Ok(out)
        }
    }
    deserializer.deserialize_map(Unique(PhantomData))
}

pub(crate) fn unique_object(text: &str) -> Result<BTreeMap<String, serde_json::Value>, String> {
    let mut parser = serde_json::Deserializer::from_str(text);
    let value = unique_map(&mut parser).map_err(|error| error.to_string())?;
    parser.end().map_err(|error| error.to_string())?;
    Ok(value)
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct Replacement {
    from: String,
    to: String,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct Delta {
    #[serde(deserialize_with = "unique_map")]
    added: BTreeMap<String, String>,
    #[serde(deserialize_with = "unique_map")]
    overrides: BTreeMap<String, Replacement>,
    #[serde(deserialize_with = "unique_map")]
    removed: BTreeMap<String, String>,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct ProductLocales {
    schema: u32,
    #[serde(deserialize_with = "unique_map")]
    locales: BTreeMap<String, Delta>,
    protected_keys: BTreeSet<String>,
}

/// A canonical numeric placeholder inventory, including repeated occurrences.
/// Matches the editor's single-pass fill syntax; arbitrary braces remain literal.
fn placeholders(text: &str) -> BTreeMap<&str, usize> {
    let mut found = BTreeMap::new();
    let mut rest = text;
    while let Some(open) = rest.find('{') {
        let suffix = &rest[open + 1..];
        let count = suffix.bytes().take_while(u8::is_ascii_digit).count();
        if count != 0
            && (count == 1 || !suffix.starts_with('0'))
            && suffix.as_bytes().get(count) == Some(&b'}')
        {
            *found.entry(&suffix[..count]).or_default() += 1;
            rest = &suffix[count + 1..];
        } else {
            rest = suffix;
        }
    }
    found
}

impl ProductLocales {
    pub(crate) fn parse(text: &str) -> Result<Self, String> {
        let layer: Self = serde_json::from_str(text).map_err(|e| e.to_string())?;
        if layer.schema != 1 || !layer.locales.contains_key("en") {
            return Err("unsupported product locale schema or missing English".into());
        }
        for (code, delta) in &layer.locales {
            let mut keys = BTreeSet::new();
            for key in delta
                .added
                .keys()
                .chain(delta.overrides.keys())
                .chain(delta.removed.keys())
            {
                if key == "_" || !keys.insert(key) {
                    return Err(format!("{code}: invalid or repeated layer key {key}"));
                }
            }
            for (key, edit) in &delta.overrides {
                if placeholders(&edit.from) != placeholders(&edit.to) {
                    return Err(format!("{code}: changed placeholders: {key}"));
                }
            }
        }
        Ok(layer)
    }

    /// Reconstruct one target language. Untranslated product keys use English
    /// at lookup time, not an English overlay on the upstream target language.
    /// All preconditions are checked before returning a new catalogue.
    pub(crate) fn apply(&self, code: &str, mut source: Strings) -> Result<Strings, String> {
        let Some(delta) = self.locales.get(code) else {
            return Ok(source);
        };
        for key in delta.added.keys() {
            if source.contains_key(key) {
                return Err(format!(
                    "{code}: new product key collides with upstream: {key}"
                ));
            }
        }
        for (key, edit) in &delta.overrides {
            if source.get(key) != Some(&edit.from) {
                return Err(format!("{code}: upstream override requires review: {key}"));
            }
        }
        for (key, old) in &delta.removed {
            if source.get(key) != Some(old) {
                return Err(format!("{code}: upstream removal requires review: {key}"));
            }
        }
        for (key, text) in &delta.added {
            source.insert(key.clone(), text.clone());
        }
        for (key, edit) in &delta.overrides {
            source.insert(key.clone(), edit.to.clone());
        }
        for key in delta.removed.keys() {
            source.remove(key);
        }
        Ok(source)
    }

    /// Preserve legitimate user-language files while refusing changes to
    /// product/attribution keys and malformed substitutions. Exact known
    /// brand keys cannot be changed even to a different invented brand.
    pub(crate) fn permits_user_value(&self, key: &str, value: &str, english: &Strings) -> bool {
        if self.protected_keys.contains(key) || contains_legacy_brand(value) {
            return false;
        }
        english
            .get(key)
            .is_some_and(|original| placeholders(original) == placeholders(value))
    }
}

/// Match historical display names without rewriting user data or interpolated args.
/// Word boundaries are ASCII because scripts such as Chinese can adjoin
/// an English brand directly. Ordinary words like "concatenate" are not brands.
fn contains_legacy_brand(value: &str) -> bool {
    let lower = value.to_ascii_lowercase();
    let bytes = lower.as_bytes();
    ["concat", "bk-cat", "bk cat", "bkcat"].iter().any(|name| {
        lower.match_indices(name).any(|(start, found)| {
            (start == 0 || !bytes[start - 1].is_ascii_alphanumeric())
                && bytes
                    .get(start + found.len())
                    .is_none_or(|b| !b.is_ascii_alphanumeric())
        })
    })
}

pub(crate) fn embedded() -> &'static ProductLocales {
    static LAYER: OnceLock<ProductLocales> = OnceLock::new();
    LAYER.get_or_init(|| {
        ProductLocales::parse(include_str!("../product-locales/overlay.json"))
            .expect("embedded product locale layer must pass its build gate")
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> ProductLocales {
        ProductLocales::parse(
            r#"{
          "schema":1,
          "locales":{"en":{"added":{"agent.chat":"Chat {0}"},
            "overrides":{"start.welcome":{"from":"Welcome to Concat","to":"Welcome to BK CUT"}},
            "removed":{"start.old":"Old"}}},
          "protected_keys":["start.welcome"]
        }"#,
        )
        .unwrap()
    }

    fn source() -> Strings {
        HashMap::from([
            ("start.welcome".into(), "Welcome to Concat".into()),
            ("start.old".into(), "Old".into()),
            ("common.keep".into(), "Keep".into()),
        ])
    }

    #[test]
    fn reconstructs_and_does_not_override_another_language() {
        let layer = fixture();
        let base = source();
        let result = layer.apply("en", base.clone()).unwrap();
        assert_eq!(result["start.welcome"], "Welcome to BK CUT");
        assert_eq!(result["agent.chat"], "Chat {0}");
        assert_eq!(result["common.keep"], "Keep");
        assert!(!result.contains_key("start.old"));
        assert_eq!(layer.apply("hu", base.clone()).unwrap(), base);
    }

    #[test]
    fn new_collision_and_changed_override_or_removal_fail_closed() {
        let layer = fixture();
        let mut changed = source();
        changed.insert("agent.chat".into(), "Upstream chat".into());
        assert!(layer.apply("en", changed).is_err());
        let mut changed = source();
        changed.insert("start.welcome".into(), "New upstream welcome".into());
        assert!(layer.apply("en", changed).is_err());
        let mut changed = source();
        changed.remove("start.old");
        assert!(layer.apply("en", changed).is_err());
    }

    #[test]
    fn user_translation_preserves_brands_and_placeholder_contracts() {
        let layer = fixture();
        let english = layer.apply("en", source()).unwrap();
        assert!(!layer.permits_user_value("start.welcome", "Welcome to Other", &english));
        assert!(!layer.permits_user_value("common.keep", "BK CAT", &english));
        assert!(!layer.permits_user_value("common.keep", "Concat", &english));
        assert!(!layer.permits_user_value("agent.chat", "Talk {1}", &english));
        assert!(!layer.permits_user_value("agent.chat", "Talk {0} {0}", &english));
        assert!(!layer.permits_user_value("unknown.key", "Other", &english));
        assert!(layer.permits_user_value("agent.chat", "Talk {0}", &english));
        assert!(layer.permits_user_value("common.keep", "Garder", &english));
        assert!(layer.permits_user_value("common.keep", "Concatenate", &english));
        assert!(!layer.permits_user_value("common.keep", "使用Concat剪辑", &english));
        assert!(!layer.permits_user_value("common.keep", "BK-CAT", &english));
    }

    #[test]
    fn duplicate_json_keys_are_rejected() {
        assert!(unique_object(r#"{"common.keep":"first","common.keep":"second"}"#).is_err());
        assert!(unique_object(r#"{"common.keep":"first"} trailing"#).is_err());
        assert!(ProductLocales::parse(r#"{"schema":1,"locales":{"en":{"added":{"x":"first","x":"second"},"overrides":{},"removed":{}}},"protected_keys":[]}"#).is_err());
    }

    #[test]
    fn rejects_bad_schema_and_overlapping_layer_keys() {
        assert!(ProductLocales::parse(r#"{"schema":2,"locales":{},"protected_keys":[]}"#).is_err());
        assert!(ProductLocales::parse(r#"{"schema":1,"locales":{"en":{"added":{"x":"x"},"overrides":{"x":{"from":"old","to":"new"}},"removed":{}}},"protected_keys":[]}"#).is_err());
    }
}
