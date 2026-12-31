// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native preferences for the mobile shell. Desktop and mobile use the same
//! historical field names and the same source-selection and format semantics.
//! Unrelated fields, including fields of newer builds, survive every save.

use crate::models::SourcePreference;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::Path;

/// Defaults copied into future projects, never applied to an open edit.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct NewProjectDefaults {
    /// Preferred location, only adopted by a reviewed platform resolver.
    pub location: Option<String>,
    /// Match the first inserted visual source.
    pub match_media: bool,
    /// Default width in pixels.
    pub width: u32,
    /// Default height in pixels.
    pub height: u32,
    /// Exact frame rate numerator.
    pub rate_num: i64,
    /// Exact frame rate denominator.
    pub rate_den: i64,
}

impl Default for NewProjectDefaults {
    fn default() -> Self {
        Self {
            location: None,
            match_media: true,
            width: 1920,
            height: 1080,
            rate_num: 30,
            rate_den: 1,
        }
    }
}

impl NewProjectDefaults {
    /// Checked creation-time frame defaults for the single native document.
    /// Invalid stored values fall back for this new project only; no preference
    /// file or existing project is rewritten.
    pub fn frame(&self) -> concat_doc::model::Frame {
        use std::num::NonZeroU32;
        let mut frame = concat_doc::model::Frame::hd();
        frame.width = NonZeroU32::new(self.width.clamp(2, concat_core::frame::MAX_SIDE)).unwrap();
        frame.height = NonZeroU32::new(self.height.clamp(2, concat_core::frame::MAX_SIDE)).unwrap();
        if let Some(rate) = concat_core::time::FrameRate::checked(self.rate_num, self.rate_den)
            .and_then(|rate| {
                let fps = rate.fps();
                if fps.numerator() > 1000 * fps.denominator() {
                    return None;
                }
                concat_doc::Rate::new(
                    u32::try_from(fps.numerator()).ok()?,
                    u32::try_from(fps.denominator()).ok()?,
                )
                .ok()
            })
        {
            frame.rate = rate;
        }
        frame
    }
}

const FILE: &str = "settings.json";
const MAX_BYTES: u64 = 8 * 1024 * 1024;

/// A read-only snapshot. A mutation must use the exact observed revision.
pub struct ProductPreferences {
    document: Map<String, Value>,
    /// Digest of the observed file, or a distinguished missing value.
    pub revision: String,
}

impl ProductPreferences {
    /// Read without creating files or silently replacing a corrupt document.
    pub fn load(config: &Path) -> Result<Self, String> {
        let path = config.join(FILE);
        let metadata = match fs::symlink_metadata(&path) {
            Ok(value) => value,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                return Ok(Self {
                    document: Map::new(),
                    revision: "missing".into(),
                });
            }
            Err(_) => return Err("mobile.preferencesReadFailed".into()),
        };
        if !metadata.is_file() || metadata.file_type().is_symlink() || metadata.len() > MAX_BYTES {
            return Err("mobile.preferencesReadFailed".into());
        }
        let mut bytes = Vec::new();
        File::open(&path)
            .and_then(|f| f.take(MAX_BYTES + 1).read_to_end(&mut bytes))
            .map_err(|_| "mobile.preferencesReadFailed")?;
        if bytes.len() as u64 > MAX_BYTES || bytes.len() as u64 != metadata.len() {
            return Err("mobile.preferencesReadFailed".into());
        }
        let document = serde_json::from_slice::<Value>(&bytes)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .ok_or("mobile.preferencesReadFailed")?;
        Ok(Self {
            document,
            revision: format!("{:x}", Sha256::digest(&bytes)),
        })
    }

    /// Defaults affect future projects only. A missing field means defaults.
    pub fn new_projects(&self) -> Result<NewProjectDefaults, String> {
        match self.document.get("newProjectDefaults") {
            None | Some(Value::Null) => Ok(NewProjectDefaults::default()),
            Some(value) => serde_json::from_value(value.clone())
                .map_err(|_| "mobile.preferencesReadFailed".into()),
        }
    }

    /// Historical explicit sources remain authoritative; missing values use
    /// the common host default, including its verified mirror fallback list.
    pub fn downloads(&self) -> Result<(SourcePreference, String), String> {
        let string = |key: &str| -> Result<&str, String> {
            match self.document.get(key) {
                None | Some(Value::Null) => Ok(""),
                Some(Value::String(value)) => Ok(value.as_str()),
                Some(_) => Err("mobile.preferencesReadFailed".into()),
            }
        };
        Ok((
            SourcePreference::parse(string("downloadSource")?),
            string("downloadBase")?.to_owned(),
        ))
    }

    /// The caller serializes mutations for the app-owned configuration file.
    /// Existing custom URLs are retained when another source is selected.
    pub fn save_downloads(
        config: &Path,
        expected: &str,
        source: &str,
        custom_base: &str,
    ) -> Result<Self, String> {
        let preference = SourcePreference::ALL
            .into_iter()
            .find(|p| p.name() == source)
            .ok_or("mobile.preferencesInvalid")?;
        let mut before = Self::load(config)?;
        if before.revision != expected {
            return Err("mobile.preferencesChanged".into());
        }
        let (_, old_base) = before.downloads()?;
        let base = if preference == SourcePreference::Custom {
            let base = custom_base.trim().trim_end_matches('/');
            // The existing downloader verifies every file against its digest.
            // This setting is user input, not a model network grant. Require a
            // usable HTTP(S) base; keep older unedited choices as stored.
            let authority = base
                .strip_prefix("https://")
                .or_else(|| base.strip_prefix("http://"))
                .and_then(|rest| rest.split('/').next())
                .unwrap_or("");
            if base.len() > 2048
                || authority.is_empty()
                || authority.contains('@')
                || base.chars().any(|c| c.is_control() || c.is_whitespace())
                || base.contains(['?', '#', '\\'])
            {
                return Err("mobile.preferencesInvalid".into());
            }
            // Use the downloader's parser without sending a request.
            ureq::get(base)
                .request_url()
                .map_err(|_| "mobile.preferencesInvalid")?;
            base.to_owned()
        } else {
            old_base
        };
        before.document.insert(
            "downloadSource".into(),
            Value::String(preference.name().into()),
        );
        before
            .document
            .insert("downloadBase".into(), Value::String(base));
        let bytes = serde_json::to_vec_pretty(&before.document)
            .map_err(|_| "mobile.preferencesWriteFailed")?;
        if bytes.len() as u64 > MAX_BYTES {
            return Err("mobile.preferencesWriteFailed".into());
        }
        fs::create_dir_all(config).map_err(|_| "mobile.preferencesWriteFailed")?;
        let mut staging = tempfile::Builder::new()
            .prefix(".bkcut-prefs-")
            .tempfile_in(config)
            .map_err(|_| "mobile.preferencesWriteFailed")?;
        staging
            .write_all(&bytes)
            .and_then(|()| staging.as_file().sync_all())
            .map_err(|_| "mobile.preferencesWriteFailed")?;
        if Self::load(config)?.revision != expected {
            return Err("mobile.preferencesChanged".into());
        }
        let published = staging
            .persist(config.join(FILE))
            .map_err(|_| "mobile.preferencesWriteFailed")?;
        published
            .sync_all()
            .map_err(|_| "mobile.preferencesWriteFailed")?;
        #[cfg(unix)]
        File::open(config)
            .and_then(|dir| dir.sync_all())
            .map_err(|_| "mobile.preferencesWriteFailed")?;
        let saved = Self::load(config)?;
        if saved.revision != format!("{:x}", Sha256::digest(&bytes)) {
            return Err("mobile.preferencesChanged".into());
        }
        Ok(saved)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn new_install_uses_modelscope_without_creating_a_file() {
        let dir = tempfile::tempdir().unwrap();
        let value = ProductPreferences::load(dir.path()).unwrap();
        assert_eq!(value.downloads().unwrap().0, SourcePreference::ModelScope);
        assert!(value.new_projects().unwrap().match_media);
        assert!(!dir.path().join(FILE).exists());
    }
    #[test]
    fn explicit_legacy_choice_and_other_fields_survive_save() {
        let dir = tempfile::tempdir().unwrap();
        let original = serde_json::json!({"downloadSource":"auto","downloadBase":"https://example.test/models",
            "newProjectDefaults":{"width":1280,"height":720,"matchMedia":false},
            "unknownFutureField":{"keep":[1,2,3]}});
        fs::write(
            dir.path().join(FILE),
            serde_json::to_vec(&original).unwrap(),
        )
        .unwrap();
        let before = ProductPreferences::load(dir.path()).unwrap();
        assert_eq!(before.downloads().unwrap().0, SourcePreference::Auto);
        assert_eq!(before.new_projects().unwrap().frame().width.get(), 1280);
        assert!(!before.new_projects().unwrap().match_media);
        let saved =
            ProductPreferences::save_downloads(dir.path(), &before.revision, "modelscope", "")
                .unwrap();
        assert_eq!(
            saved.downloads().unwrap(),
            (
                SourcePreference::ModelScope,
                "https://example.test/models".into()
            )
        );
        assert_eq!(
            saved.document["unknownFutureField"],
            original["unknownFutureField"]
        );
        assert_eq!(
            saved.document["newProjectDefaults"],
            original["newProjectDefaults"]
        );
        assert!(
            ProductPreferences::save_downloads(dir.path(), &before.revision, "auto", "").is_err()
        );
        assert_eq!(
            ProductPreferences::load(dir.path()).unwrap().revision,
            saved.revision
        );
    }
    #[test]
    fn invalid_input_and_unreadable_document_never_overwrite() {
        let dir = tempfile::tempdir().unwrap();
        let before = ProductPreferences::load(dir.path()).unwrap();
        assert!(
            ProductPreferences::save_downloads(dir.path(), &before.revision, "custom", "bad")
                .is_err()
        );
        assert!(!dir.path().join(FILE).exists());
        fs::write(dir.path().join(FILE), b"not json").unwrap();
        assert!(ProductPreferences::save_downloads(dir.path(), "missing", "auto", "").is_err());
        assert_eq!(fs::read(dir.path().join(FILE)).unwrap(), b"not json");
    }

    #[test]
    fn malformed_custom_urls_do_not_overwrite_existing_preferences() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(FILE);
        let original = serde_json::json!({
            "downloadSource": "upstream",
            "downloadBase": "https://existing.example.test/models",
            "newProjectDefaults": {"width": 1280, "height": 720, "matchMedia": false},
            "unknownFutureField": {"keep": [1, 2, 3]}
        });
        let original_bytes = serde_json::to_vec(&original).unwrap();
        fs::write(&path, &original_bytes).unwrap();
        let before = ProductPreferences::load(dir.path()).unwrap();
        for invalid in [
            "https://:",
            "https://example.com:not-a-port",
            "https://",
            "https://example.com:65536",
            "https://[2001:db8::1",
            "https://[::gg]/models",
        ] {
            let error =
                ProductPreferences::save_downloads(dir.path(), &before.revision, "custom", invalid)
                    .err();
            assert_eq!(
                error.as_deref(),
                Some("mobile.preferencesInvalid"),
                "{invalid}"
            );
            assert_eq!(fs::read(&path).unwrap(), original_bytes, "{invalid}");
            assert_eq!(
                ProductPreferences::load(dir.path()).unwrap().revision,
                before.revision,
                "{invalid}"
            );
        }
    }

    #[test]
    fn custom_urls_accept_hosts_ports_and_ipv6_without_fetching() {
        let dir = tempfile::tempdir().unwrap();
        for (input, expected) in [
            ("https://example.test/models", "https://example.test/models"),
            (
                "http://localhost:8080/models/",
                "http://localhost:8080/models",
            ),
            (
                "https://[2001:db8::1]:8443/models",
                "https://[2001:db8::1]:8443/models",
            ),
            ("https://[::1]/models", "https://[::1]/models"),
        ] {
            let before = ProductPreferences::load(dir.path()).unwrap();
            let saved =
                ProductPreferences::save_downloads(dir.path(), &before.revision, "custom", input)
                    .unwrap();
            assert_eq!(
                saved.downloads().unwrap(),
                (SourcePreference::Custom, expected.to_owned()),
                "{input}"
            );
            assert_eq!(
                ProductPreferences::load(dir.path())
                    .unwrap()
                    .downloads()
                    .unwrap(),
                saved.downloads().unwrap(),
                "{input}"
            );
        }
    }

    #[test]
    fn legacy_invalid_custom_base_can_be_read_and_kept_for_other_sources() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(FILE);
        let original = serde_json::json!({
            "downloadSource": "custom",
            "downloadBase": "https://:",
            "newProjectDefaults": {"width": 1280, "height": 720, "matchMedia": false},
            "unknownFutureField": {"keep": ["legacy", 42]}
        });
        fs::write(&path, serde_json::to_vec(&original).unwrap()).unwrap();
        let mut before = ProductPreferences::load(dir.path()).unwrap();
        assert_eq!(
            before.downloads().unwrap(),
            (SourcePreference::Custom, "https://:".to_owned())
        );
        for source in SourcePreference::ALL {
            if source == SourcePreference::Custom {
                continue;
            }
            let saved = ProductPreferences::save_downloads(
                dir.path(),
                &before.revision,
                source.name(),
                "https://replacement.example.test/models",
            )
            .unwrap();
            assert_eq!(saved.downloads().unwrap(), (source, "https://:".to_owned()));
            assert_eq!(
                saved.document["unknownFutureField"],
                original["unknownFutureField"]
            );
            assert_eq!(
                saved.document["newProjectDefaults"],
                original["newProjectDefaults"]
            );
            before = saved;
        }
    }
}
