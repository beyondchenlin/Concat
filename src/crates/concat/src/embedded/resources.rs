// SPDX-License-Identifier: AGPL-3.0-or-later

use concat_agent::runtime_resources as shared;
use concat_api::AppDirs;
use std::path::PathBuf;

mod bundled {
    include!(concat!(env!("OUT_DIR"), "/agent_assets.rs"));
}

/// Desktop adapter of the shared runtime resource verifier. The test-only
/// failed factory has no resources and cannot start a real browser component.
pub struct RuntimeResources {
    inner: Option<shared::RuntimeResources>,
}

impl RuntimeResources {
    #[cfg(test)]
    pub(crate) fn for_failed_factory() -> Self {
        Self { inner: None }
    }

    pub(crate) fn bundled(dirs: &AppDirs, component: &str) -> Result<Self, String> {
        Self::checked(
            bundled::ASSETS,
            dirs.data.join("bk-cat").join("web-runtime").join(component),
            component,
        )
    }

    fn checked(
        assets: &[(&str, &[u8])],
        profile: PathBuf,
        component: &str,
    ) -> Result<Self, String> {
        shared::RuntimeResources::checked(assets, profile, component, include_str!("transport.js"))
            .map(|inner| Self { inner: Some(inner) })
    }

    /// A fixed resource allowlist, independent of the desktop UI.
    pub fn resource(&self, path: &str) -> Option<(&'static str, Vec<u8>)> {
        self.inner.as_ref()?.resource(path)
    }

    /// Application-owned engine cache, separate from session storage.
    pub fn user_data_dir(&self) -> PathBuf {
        self.inner
            .as_ref()
            .map(shared::RuntimeResources::user_data_dir)
            .unwrap_or_default()
    }
}

pub(crate) use shared::random_capability;

#[cfg(test)]
use sha2::{Digest, Sha256};
#[cfg(test)]
const PI_COMMIT: &str = "d36266e06669c6991a7c9509d1da04d18d30378d";

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn assets() -> Vec<(String, Vec<u8>)> {
        let mut files = vec![
            ("index.html".to_owned(), b"<html></html>".to_vec()),
            ("runtime.js".to_owned(), b"void 0;".to_vec()),
            ("bootstrap.js".to_owned(), b"void 1;".to_vec()),
            ("PI-LICENSE.txt".to_owned(), b"original license".to_vec()),
        ];
        let mut metadata = serde_json::Map::new();
        for (name, bytes) in &files[..3] {
            metadata.insert(
                name.clone(),
                json!({
                    "bytes": bytes.len(), "sha256": format!("{:x}", Sha256::digest(bytes))
                }),
            );
        }
        files.push((
            "manifest.json".into(),
            serde_json::to_vec(&json!({
                "piCommit": PI_COMMIT, "piVersion": "1.5.2", "runtimeVersion": "0.1.0",
                "protocolVersion": "2025-11-25", "sqliteSchemaVersion": 2, "files": metadata
            }))
            .unwrap(),
        ));
        files
    }

    fn checked(files: &[(String, Vec<u8>)]) -> Result<RuntimeResources, String> {
        let refs: Vec<_> = files
            .iter()
            .map(|(name, bytes)| (name.as_str(), bytes.as_slice()))
            .collect();
        RuntimeResources::checked(&refs, PathBuf::from("isolated-cache"), &"a".repeat(64))
    }

    #[test]
    fn resource_allowlist_rejects_network_and_path_confusion() {
        let resources = checked(&assets()).unwrap();
        for path in [
            "/index.html",
            "/runtime.js",
            "/bootstrap.js",
            "/transport.js",
        ] {
            assert!(resources.resource(path).is_some(), "{path}");
        }
        for path in [
            "/",
            "/../runtime.js",
            "/%72untime.js",
            "/runtime.js?v=1",
            "/runtime.js#x",
            "https://other.invalid/runtime.js",
            "/manifest.json",
            "/PI-LICENSE.txt",
        ] {
            assert!(resources.resource(path).is_none(), "{path}");
        }
    }

    #[test]
    fn modified_or_missing_bundles_never_load() {
        assert!(checked(&[]).is_err());
        let mut files = assets();
        files[1].1.push(b'!');
        assert!(checked(&files).is_err());
        assert!(checked(&assets()[1..]).is_err());
        let mut files = assets();
        files.retain(|(name, _)| name != "PI-LICENSE.txt");
        assert!(checked(&files).is_err());
    }

    #[test]
    fn each_native_component_has_a_distinct_unpredictable_capability() {
        let first = random_capability().unwrap();
        let second = random_capability().unwrap();
        assert_eq!(first.len(), 64);
        assert_ne!(first, second);
    }
}
