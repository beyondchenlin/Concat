// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah and Concat contributors

//! The interface's words in other languages.
//!
//! A locale is one JSON file of keys to words - `"export.tenBitColour":
//! "10-Bit-Farbe"` - and a `_` entry naming the language in its own words.
//! A key is dotted lowerCamelCase: the area of the interface the string
//! belongs to (`common` for one used all over), then a name for it. Every
//! string a person reads passes through [`t`] here or `I18n.t` in the
//! `.slint` tree by its key. `en.json` holds the English for every key and
//! sits under whatever language is chosen, so a string with no translation
//! yet reads in English rather than as a key, and adding a language is
//! adding a file.
//!
//! Only the app's own interface is translated. Effects, filters,
//! transitions and text presets are data: a package's words are the
//! English its manifest carries, shipped or not, and no locale lists them,
//! so the locales stay the size of the interface.
//!
//! Two places hold locales. The ones the app ships live in `locales/` next
//! to this crate's `src/` and are compiled in. Anyone can add or correct a
//! language without a build by dropping `<code>.json` into the `locales`
//! folder of the app's config directory; a file there with a shipped
//! locale's code lays its entries over the shipped ones, so a correction
//! is a file of the lines that change.
//!
//! One lookup is a hash-map read behind a read lock, and the active
//! catalogue is swapped whole, so changing language is one write and every
//! string reads it on its next evaluation. A file from before keys, keyed
//! by the English itself, still loads: each English line is read as the
//! key `en.json` gives it.

use std::collections::{HashMap, HashSet};
use std::fmt::Display;
use std::sync::{Arc, OnceLock, RwLock};

use concat_host::AppDirs;

#[path = "product_locale.rs"]
mod product_locale;

/// A language the interface can be in.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Language {
    /// The locale's code, and the name of its file: "de", "pt-BR", ...
    pub code: String,
    /// The language's name for itself, as Settings lists it: whoever is
    /// stranded in a language they cannot read must still recognise their
    /// own.
    pub name: String,
}

/// The base inventory and missing-entry fallback language.
pub const ENGLISH: &str = "en";

/// Used only when the user has never explicitly selected a language.
pub const DEFAULT_LOCALE: &str = "zh-Hans";

pub fn startup_locale(saved: Option<&str>) -> &str {
    saved
        .filter(|value| !value.trim().is_empty())
        .unwrap_or(DEFAULT_LOCALE)
}

/// App status codes are stable data; historical or diagnostic text is preserved.
pub(crate) fn task_status(value: &str) -> String {
    match value {
        "agent.runningChat" => t("agent.runningChat"),
        "agent.runningWriting" => t("agent.runningWriting"),
        "agent.runningEdit" => t("agent.runningEdit"),
        "agent.receiving" => t("agent.receiving"),
        "agent.sendNeedsRecovery" => t("agent.sendNeedsRecovery"),
        _ => value.to_owned(),
    }
}

/// The locales the app ships, as `(code, file)`. `en.json` is the
/// inventory - every key, with its English - which is what a translator
/// starts a new file from, and what every language falls back to.
pub(crate) const BUILT_IN: [(&str, &str); 27] = [
    ("en", include_str!("../locales/en.json")),
    ("ar", include_str!("../locales/ar.json")),
    ("az", include_str!("../locales/az.json")),
    ("bn", include_str!("../locales/bn.json")),
    ("de", include_str!("../locales/de.json")),
    ("es", include_str!("../locales/es.json")),
    ("fa", include_str!("../locales/fa.json")),
    ("fr", include_str!("../locales/fr.json")),
    ("he", include_str!("../locales/he.json")),
    ("hi", include_str!("../locales/hi.json")),
    ("hr", include_str!("../locales/hr.json")),
    ("hu", include_str!("../locales/hu.json")),
    ("id", include_str!("../locales/id.json")),
    ("it", include_str!("../locales/it.json")),
    ("ja", include_str!("../locales/ja.json")),
    ("ko", include_str!("../locales/ko.json")),
    ("nl", include_str!("../locales/nl.json")),
    ("pl", include_str!("../locales/pl.json")),
    ("pt-BR", include_str!("../locales/pt-BR.json")),
    ("ru", include_str!("../locales/ru.json")),
    ("th", include_str!("../locales/th.json")),
    ("tr", include_str!("../locales/tr.json")),
    ("uk", include_str!("../locales/uk.json")),
    ("ur", include_str!("../locales/ur.json")),
    ("vi", include_str!("../locales/vi.json")),
    ("zh-Hans", include_str!("../locales/zh-Hans.json")),
    ("zh-TW", include_str!("../locales/zh-TW.json")),
];

/// One language's strings.
struct Catalog {
    code: String,
    strings: HashMap<String, String>,
}

fn active() -> &'static RwLock<Option<Arc<Catalog>>> {
    static ACTIVE: OnceLock<RwLock<Option<Arc<Catalog>>>> = OnceLock::new();
    ACTIVE.get_or_init(|| RwLock::new(None))
}

/// The English for every key, read once: what a key no locale translates
/// reads as, and - turned round - how a file keyed by the English is read.
struct English {
    by_key: HashMap<String, String>,
    by_text: HashMap<String, String>,
}

fn english() -> &'static English {
    static ENGLISH_STRINGS: OnceLock<English> = OnceLock::new();
    ENGLISH_STRINGS.get_or_init(|| {
        let by_key = effective_builtin(ENGLISH, BUILT_IN[0].1).1;
        // Legacy files may use English text rather than stable keys. Never
        // choose a random key when several strings have the same English.
        let mut by_text = HashMap::new();
        let mut ambiguous = HashSet::new();
        for (key, text) in &by_key {
            if by_text.insert(text.clone(), key.clone()).is_some() {
                ambiguous.insert(text.clone());
            }
        }
        for text in ambiguous {
            by_text.remove(&text);
        }
        English { by_key, by_text }
    })
}

/// A locale's lines keyed as the app asks for them: a line keyed by the
/// English itself, as every file was before keys, moved to the key
/// the effective English catalogue gives that English. Ambiguous legacy
/// aliases, unknown keys and invalid user overrides are not applied.
fn keyed(strings: HashMap<String, String>) -> HashMap<String, String> {
    let english = english();
    let mut result = HashMap::new();
    // Legacy aliases first, exact stable keys last (deterministic precedence).
    for (key, value) in &strings {
        if !english.by_key.contains_key(key)
            && let Some(real) = english.by_text.get(key)
        {
            result.insert(real.clone(), value.clone());
        }
    }
    for (key, value) in strings {
        if english.by_key.contains_key(&key) {
            result.insert(key, value);
        }
    }
    result.retain(|key, value| {
        product_locale::embedded().permits_user_value(key, value, &english.by_key)
    });
    result
}

pub(crate) fn effective_builtin(code: &str, text: &str) -> (String, HashMap<String, String>) {
    let (name, strings) = parse(text).expect("embedded upstream locale must be valid");
    let strings = product_locale::embedded()
        .apply(code, strings)
        .unwrap_or_else(|error| panic!("embedded product locale gate failed: {error}"));
    (name, strings)
}

// A custom locale name is a single filename component, not a path.
// Preserve normal BCP47 and legacy names, refuse device names/path traversal.
fn safe_locale_code(code: &str) -> bool {
    if code.is_empty()
        || code == "."
        || code == ".."
        || code.ends_with(['.', ' '])
        || code.chars().any(|c| {
            c.is_control() || c == char::from(92) || c == char::from(34) || "/:*?<>|".contains(c)
        })
    {
        return false;
    }
    let stem = code.split('.').next().unwrap_or("").to_ascii_uppercase();
    !matches!(
        stem.as_str(),
        "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
    ) && !((stem.starts_with("COM") || stem.starts_with("LPT"))
        && stem.len() == 4
        && matches!(stem.as_bytes()[3], b'1'..=b'9'))
}

/// Where a machine's own locales live.
pub fn user_dir(dirs: &AppDirs) -> std::path::PathBuf {
    dirs.config.join("locales")
}

/// Every language on offer: English, then the shipped locales, then any
/// the machine adds, each once, by code. A machine's file for a shipped
/// code renames it if its `_` entry says so.
pub fn languages(dirs: &AppDirs) -> Vec<Language> {
    let mut out: Vec<Language> = vec![Language {
        code: ENGLISH.to_owned(),
        name: "English".to_owned(),
    }];
    for (code, text) in BUILT_IN {
        if code == ENGLISH {
            continue;
        }
        if let Some((name, _)) = parse(text) {
            out.push(Language {
                code: code.to_owned(),
                name,
            });
        }
    }
    let mut added: Vec<Language> = Vec::new();
    if let Ok(entries) = std::fs::read_dir(user_dir(dirs)) {
        for entry in entries.flatten() {
            let path = entry.path();
            let Some(code) = path
                .file_name()
                .and_then(|name| name.to_str())
                .and_then(|name| name.strip_suffix(".json"))
                .filter(|code| safe_locale_code(code))
            else {
                continue;
            };
            let Some((name, _)) = std::fs::read_to_string(&path)
                .ok()
                .and_then(|text| parse(&text))
            else {
                continue;
            };
            match out.iter_mut().find(|held| held.code == code) {
                Some(held) => {
                    if !name.is_empty() {
                        held.name = name;
                    }
                }
                None => added.push(Language {
                    code: code.to_owned(),
                    name: if name.is_empty() {
                        code.to_owned()
                    } else {
                        name
                    },
                }),
            }
        }
    }
    added.sort_by(|a, b| a.code.cmp(&b.code));
    out.extend(added);
    out
}

/// Makes `code` the interface's language: the shipped locale of that code,
/// with the machine's own file of the same code laid over it. English, or
/// a code nothing answers to, is `en.json`.
pub fn select(code: &str, dirs: &AppDirs) {
    let mut strings: HashMap<String, String> = HashMap::new();
    if code != ENGLISH
        && let Some((_, built_in)) = BUILT_IN
            .iter()
            .find(|(held, _)| *held == code)
            .map(|(_, text)| effective_builtin(code, text))
    {
        strings = built_in;
    }
    if safe_locale_code(code)
        && let Some((_, own)) = std::fs::read_to_string(user_dir(dirs).join(format!("{code}.json")))
            .ok()
            .and_then(|text| parse(&text))
    {
        strings.extend(keyed(own));
    }
    let catalog = (!strings.is_empty() || code != ENGLISH).then(|| {
        Arc::new(Catalog {
            code: code.to_owned(),
            strings,
        })
    });
    if let Ok(mut slot) = active().write() {
        *slot = catalog;
    }
}

/// Bind the same translation callbacks on the production window and native UI tests.
pub(crate) fn install(app: &crate::ui::App) {
    use slint::ComponentHandle;
    let words = app.global::<crate::ui::I18n>();
    words.on_lookup(|_, key| t(&key).into());
    words.on_lookup1(|_, key, a| tf(&key, &[&a]).into());
    words.on_lookup2(|_, key, a, b| tf(&key, &[&a, &b]).into());
    words.on_lookup_upper(|_, key| t(&key).to_uppercase().into());
    words.set_lang(current().into());
}

/// Stable language identities; names are the language's own spelling.
pub fn language_choices() -> &'static [(String, String)] {
    static CHOICES: OnceLock<Vec<(String, String)>> = OnceLock::new();
    CHOICES.get_or_init(|| {
        BUILT_IN
            .iter()
            .filter_map(|(code, text)| parse(text).map(|(name, _)| ((*code).to_owned(), name)))
            .collect()
    })
}

pub fn language_choice_index(code: &str) -> i32 {
    language_choices()
        .iter()
        .position(|(value, _)| value == code)
        .map_or(0, |index| (index + 1) as i32)
}

pub fn language_choice_code(index: i32) -> Option<String> {
    usize::try_from(index - 1)
        .ok()
        .and_then(|index| language_choices().get(index))
        .map(|(code, _)| code.clone())
}

pub fn language_choice_labels() -> Vec<slint::SharedString> {
    std::iter::once(t("language.followInterface").into())
        .chain(
            language_choices()
                .iter()
                .map(|(_, name)| name.as_str().into()),
        )
        .collect()
}

/// The code of the language the interface is in.
pub fn current() -> String {
    active()
        .read()
        .ok()
        .and_then(|slot| slot.as_ref().map(|catalog| catalog.code.clone()))
        .unwrap_or_else(|| ENGLISH.to_owned())
}

/// `key` in the interface's language: its translation, else its English,
/// else - a key nothing lists - the key itself.
pub fn t(key: &str) -> String {
    translated(key)
        .or_else(|| english().by_key.get(key).cloned())
        .unwrap_or_else(|| key.to_owned())
}

/// The active language's line for `key`, if it has one.
fn translated(key: &str) -> Option<String> {
    active()
        .read()
        .ok()
        .and_then(|slot| slot.as_ref()?.strings.get(key).cloned())
}

/// [`t`], with `{0}`, `{1}`, ... replaced by `args` in order.
pub fn tf(key: &str, args: &[&dyn Display]) -> String {
    fill(&t(key), args)
}

/// Replace placeholders in the original template only. Arguments may contain
/// literal braces, other placeholder spellings or user-controlled text; none
/// of their contents may be interpreted by a later interpolation pass.
fn fill(text: &str, args: &[&dyn Display]) -> String {
    concat_agent::localized::format_message(text, args)
}

/// A locale file's name for its language and its strings. `None` for a
/// file that is not a JSON object.
fn parse(text: &str) -> Option<(String, HashMap<String, String>)> {
    let object = product_locale::unique_object(text).ok()?;
    let name = object
        .get("_")
        .and_then(|meta| meta.get("name"))
        .and_then(|name| name.as_str())
        .unwrap_or_default()
        .to_owned();
    let strings = object
        .iter()
        .filter(|(key, _)| key.as_str() != "_")
        .filter_map(|(key, value)| Some((key.clone(), value.as_str()?.to_owned())))
        .collect();
    Some((name, strings))
}

/// One test at a time may choose the language, since it is the process's;
/// and a test that reads English must hold this too, or it reads whatever
/// another thread chose (audit 2026-09-28, the two locale-flaky tests).
#[cfg(test)]
pub(crate) fn language_lock() -> std::sync::MutexGuard<'static, ()> {
    static LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
    LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Studio startup selects the saved language, even in a test without an
/// explicit language switch. Restore the exact previous catalog on every exit.
#[cfg(test)]
pub(crate) fn studio_language_scope() -> impl Drop {
    struct Scope {
        _lock: std::sync::MutexGuard<'static, ()>,
        previous: Option<Arc<Catalog>>,
    }
    impl Drop for Scope {
        fn drop(&mut self) {
            *active().write().unwrap() = self.previous.take();
        }
    }
    Scope {
        _lock: language_lock(),
        previous: active().read().unwrap().clone(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn language() -> std::sync::MutexGuard<'static, ()> {
        language_lock()
    }

    /// The inventory: every key the app can ask for, as `en.json` lists
    /// them with their English. `scripts/locales.py` keeps it in step with
    /// the source.
    fn inventory() -> HashMap<String, String> {
        parse(BUILT_IN[0].1).expect("en.json parses").1
    }

    #[test]
    fn every_shipped_locale_parses_names_itself_and_keys_off_the_inventory() {
        let inventory = inventory();
        assert!(inventory.len() > 100, "the inventory is missing");
        for (code, text) in BUILT_IN {
            let (name, strings) = parse(text).unwrap_or_else(|| panic!("{code}.json parses"));
            assert!(!name.is_empty(), "{code}.json names its language");
            for key in strings.keys() {
                assert!(
                    inventory.contains_key(key),
                    "{code}.json translates {key:?}, which nothing asks for"
                );
            }
            if code != ENGLISH {
                // A shipped translation covers the inventory: a missing
                // line would read in English in the middle of a page.
                let missing: Vec<&String> = inventory
                    .keys()
                    .filter(|key| !strings.contains_key(*key))
                    .collect();
                assert!(missing.is_empty(), "{code}.json lacks {missing:?}");
            }
        }
    }

    #[test]
    fn effective_inventory_preserves_all_product_keys_and_language_fallback() {
        let (_, en) = effective_builtin(ENGLISH, BUILT_IN[0].1);
        for (code, text) in BUILT_IN {
            let (_, effective) = effective_builtin(code, text);
            assert!(
                effective.keys().all(|key| en.contains_key(key)),
                "{code}: unknown key"
            );
            // During G1 the frozen 26 shipped languages must all retain full
            // coverage. A future upstream language may lack only product keys;
            // G2 adds the appropriate product English fallback test.
            assert_eq!(effective.len(), en.len(), "{code}: frozen coverage");
        }
        assert!(en.contains_key("modelSettings.verification"));
        assert_eq!(en["start.welcome"], "Welcome to BK CUT");
    }

    #[test]
    fn user_language_key_priority_and_brand_protection() {
        let held = keyed(HashMap::from([
            ("Settings".into(), "Legacy".into()),
            ("common.settings".into(), "Explicit".into()),
            ("start.welcome".into(), "Other product".into()),
            ("common.export".into(), "使用Concat".into()),
        ]));
        assert_eq!(held["common.settings"], "Explicit");
        assert!(!held.contains_key("start.welcome"));
        assert!(!held.contains_key("common.export"));
        assert!(parse(r#"{"common.export":"a","common.export":"b"}"#).is_none());
        for code in [
            "../outside",
            "..",
            "C:outside",
            "a/b",
            "a\\b",
            "CON",
            "LPT1",
        ] {
            assert!(!safe_locale_code(code), "{code}");
        }
        for code in ["zh-Hans", "en", "pirate", "my_locale"] {
            assert!(safe_locale_code(code), "{code}");
        }
    }

    /// The words the window's Rust draws in menus, notices and new titles,
    /// and the Media tab's empty line, are in the inventory with their
    /// English, so every language can say them.
    #[test]
    fn the_window_s_own_words_are_in_the_inventory_in_english() {
        let inventory = inventory();
        for (key, english) in [
            (
                "mediaPane.dropToImport",
                "Drop video and audio files anywhere in the window to import them.",
            ),
            ("studio.freezeFrame", "Freeze frame"),
            ("studio.newTitle", "New title"),
            (
                "studio.parkPlayheadToFreeze",
                "Park the playhead inside a picture clip to freeze",
            ),
            (
                "studio.freezeTrackLocked",
                "This track is locked. Unlock it to freeze a frame.",
            ),
            ("studio.sortAdded", "Sort by: Added"),
            ("studio.sortName", "Sort by: Name"),
            ("studio.sortType", "Sort by: Type"),
            ("common.untitledProject", "Untitled project"),
        ] {
            assert_eq!(
                inventory.get(key).map(String::as_str),
                Some(english),
                "{key}"
            );
        }
    }

    /// Every file in `locales/` is compiled in, and nothing else is: a
    /// language dropped into the folder and never listed here would be
    /// one the README promises and Settings does not offer. English
    /// first, as the inventory, then the rest by code.
    #[test]
    fn every_locale_file_ships_and_each_once() {
        let folder = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("locales");
        let mut files: Vec<String> = std::fs::read_dir(&folder)
            .expect("the locales folder")
            .flatten()
            .filter_map(|entry| {
                entry
                    .file_name()
                    .to_str()?
                    .strip_suffix(".json")
                    .map(str::to_owned)
            })
            .collect();
        files.sort();
        let mut shipped: Vec<String> = BUILT_IN.iter().map(|(code, _)| code.to_string()).collect();
        assert_eq!(shipped[0], ENGLISH);
        let rest = shipped[1..].to_vec();
        let mut sorted = rest.clone();
        sorted.sort();
        assert_eq!(
            rest, sorted,
            "BUILT_IN lists the locales by code after English"
        );
        shipped.sort();
        assert_eq!(shipped, files);
    }

    #[test]
    fn both_chinese_standards_ship_under_their_own_names() {
        let names: HashMap<&str, String> = BUILT_IN
            .iter()
            .map(|(code, text)| (*code, parse(text).expect("parses").0))
            .collect();
        assert_eq!(names["zh-Hans"], "简体中文");
        assert_eq!(names["zh-TW"], "繁體中文");
        // The two files are different translations, not one in two scripts
        // with a handful of lines swapped: the Taiwan file speaks of
        // 檔案 and 影片, the mainland file of 文件 and 视频.
        let hans = parse(BUILT_IN.iter().find(|(c, _)| *c == "zh-Hans").unwrap().1)
            .unwrap()
            .1;
        let tw = parse(BUILT_IN.iter().find(|(c, _)| *c == "zh-TW").unwrap().1)
            .unwrap()
            .1;
        assert_eq!(hans["common.export"], "导出");
        assert_eq!(tw["common.export"], "匯出");
        assert_eq!(hans["common.settings"], "设置");
        assert_eq!(tw["common.settings"], "設定");
    }

    /// Every key is dotted lowerCamelCase: an area, then a name for the
    /// string in it.
    #[test]
    fn every_key_is_dotted_lower_camel_case() {
        for key in inventory().keys() {
            let segments: Vec<&str> = key.split('.').collect();
            let fine = segments.len() >= 2
                && segments.iter().all(|segment| {
                    segment.starts_with(|c: char| c.is_ascii_lowercase())
                        && segment.chars().all(|c| c.is_ascii_alphanumeric())
                });
            assert!(fine, "{key:?} is not an area and a name in lowerCamelCase");
        }
    }

    /// A machine's own file from before keys, keyed by the English, still
    /// lays its lines over the shipped ones.
    #[test]
    fn a_file_keyed_by_the_english_still_reads() {
        let _language = language();
        let root = std::env::temp_dir().join(format!("concat-i18n-l-{}", std::process::id()));
        let dirs = AppDirs::under(&root);
        std::fs::create_dir_all(user_dir(&dirs)).expect("a locales folder");
        std::fs::write(
            user_dir(&dirs).join("de.json"),
            r#"{ "_": { "name": "Deutsch" }, "Settings": "Optionen", "common.export": "Ausgabe" }"#,
        )
        .expect("writes");
        select("de", &dirs);
        assert_eq!(t("common.settings"), "Optionen");
        assert_eq!(t("common.export"), "Ausgabe");
        select(ENGLISH, &dirs);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn placeholders_fill_in_order() {
        assert_eq!(fill("{1} of {0}", &[&3, &"a"]), "a of 3");
        assert_eq!(fill("plain", &[&1]), "plain");
    }

    #[test]
    fn interpolation_never_reinterprets_argument_text() {
        assert_eq!(
            fill("{0} / {1}", &[&"Keep {1} and {0} exactly", &"approval"]),
            "Keep {1} and {0} exactly / approval"
        );
        assert_eq!(fill("{1}{0}{1}", &[&"{1}", &"{0}"]), "{0}{1}{0}");
        assert_eq!(
            fill("正文 {0}；{9} / {00} / {{0}} / {broken", &[&"文字{1}"]),
            "正文 文字{1}；{9} / {00} / {文字{1}} / {broken"
        );
        assert_eq!(
            fill("{999999999999999999999999999999} {0}", &[&"ok"]),
            "{999999999999999999999999999999} ok"
        );
    }

    /// A key no locale translates reads in English; one nothing lists at
    /// all reads as itself.
    #[test]
    fn a_missing_translation_reads_as_the_key() {
        let _language = language();
        let root = std::env::temp_dir().join(format!("concat-i18n-{}", std::process::id()));
        let dirs = AppDirs::under(&root);
        select("de", &dirs);
        assert_eq!(current(), "de");
        assert_eq!(t("a key nobody translated"), "a key nobody translated");
        assert_ne!(t("common.settings"), "Settings");
        select(ENGLISH, &dirs);
        assert_eq!(t("common.settings"), "Settings");
    }
}
