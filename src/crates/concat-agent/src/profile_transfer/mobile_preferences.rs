// SPDX-License-Identifier: AGPL-3.0-or-later
//! Non-secret fields read by ProductPreferences and the exact MobileLocale
//! language set generated from concat/locales plus product-locales/overlay.
use super::{Failure, Result, err};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

// Captured from stageMobileLocaleAssets' 27-entry generated index. Adding or
// removing a language requires regenerating this reviewed current-format list.
const LANGUAGES: &[&str] = &[
    "ar", "az", "bn", "de", "en", "es", "fa", "fr", "he", "hi", "hr", "hu", "id", "it", "ja", "ko",
    "nl", "pl", "pt-BR", "ru", "th", "tr", "uk", "ur", "vi", "zh-Hans", "zh-TW",
];

/// Explicit projection of bkcut-mobile-ui/language. No other shared preference
/// or credential store is read. The shell has not yet been wired to this API.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MobilePreferences {
    pub language: String,
}
impl MobilePreferences {
    pub fn new(language: &str) -> Result<Self> {
        let result = Self {
            language: language.into(),
        };
        result.validate()?;
        Ok(result)
    }
    pub(super) fn validate(&self) -> Result<()> {
        if LANGUAGES.contains(&self.language.as_str()) {
            Ok(())
        } else {
            Err(err(Failure::InvalidSettings))
        }
    }
}

// Same field names/defaults and integer widths as host::product_preferences.
// The current host tolerates unknown nested fields; projection discards those
// instead of exporting an unknown future secret field.
#[derive(Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct NewProjectDefaults {
    location: Option<String>,
    match_media: bool,
    width: u32,
    height: u32,
    rate_num: i64,
    rate_den: i64,
}

pub(super) fn project(document: Value) -> Result<(Value, Vec<String>)> {
    let source = document
        .as_object()
        .ok_or_else(|| err(Failure::InvalidSettings))?;
    let mut output = Map::new();
    let mut omitted = Vec::new();
    for (key, value) in source {
        match key.as_str() {
            "downloadSource" => {
                if !value.is_null()
                    && !value.as_str().is_some_and(|s| {
                        s.is_empty()
                            || [
                                "auto",
                                "mirror",
                                "hf-mirror",
                                "upstream",
                                "custom",
                                "modelscope",
                            ]
                            .contains(&s)
                    })
                {
                    return Err(err(Failure::InvalidSettings));
                }
                output.insert(key.clone(), value.clone());
            }
            "downloadBase" => {
                if !value.is_null() {
                    let base = value
                        .as_str()
                        .ok_or_else(|| err(Failure::InvalidSettings))?;
                    if !base.is_empty() {
                        let parsed =
                            url::Url::parse(base).map_err(|_| err(Failure::InvalidSettings))?;
                        if base.len() > 2048
                            || base.chars().any(|c| c.is_control() || c.is_whitespace())
                            || !["https", "http"].contains(&parsed.scheme())
                            || parsed.host_str().is_none()
                            || !parsed.username().is_empty()
                            || parsed.password().is_some()
                            || parsed.query().is_some()
                            || parsed.fragment().is_some()
                            || base.contains('\\')
                        {
                            return Err(err(Failure::InvalidSettings));
                        }
                    }
                }
                output.insert(key.clone(), value.clone());
            }
            "newProjectDefaults" => {
                if value.is_null() {
                    output.insert(key.clone(), Value::Null);
                    continue;
                }
                let object = value
                    .as_object()
                    .ok_or_else(|| err(Failure::InvalidSettings))?;
                // Deserialize only the known public fields, with the actual
                // host defaults, before writing their projection.
                let mut known = Map::new();
                for name in [
                    "location",
                    "matchMedia",
                    "width",
                    "height",
                    "rateNum",
                    "rateDen",
                ] {
                    if let Some(value) = object.get(name) {
                        known.insert(name.into(), value.clone());
                    }
                }
                let defaults = serde_json::json!({"location":null,"matchMedia":true,"width":1920,"height":1080,"rateNum":30,"rateDen":1});
                let mut resolved = defaults.as_object().expect("literal object").clone();
                resolved.extend(known.clone());
                let checked: NewProjectDefaults = serde_json::from_value(Value::Object(resolved))
                    .map_err(|_| err(Failure::InvalidSettings))?;
                if checked
                    .location
                    .as_ref()
                    .is_some_and(|s| s.len() > 32768 || s.chars().any(char::is_control))
                {
                    return Err(err(Failure::InvalidSettings));
                }
                output.insert(key.clone(), Value::Object(known));
            }
            _ => omitted.push(key.clone()),
        }
    }
    Ok((Value::Object(output), omitted))
}
