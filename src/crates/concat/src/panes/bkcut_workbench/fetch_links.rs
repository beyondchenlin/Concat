// SPDX-License-Identifier: AGPL-3.0-or-later
//! Private, expiring note links. Never serialize as part of the library.
use super::{MaterialRecord, download, now_ms, short_id};
use std::{collections::BTreeMap, fs, io, path::Path};
const TTL: u64 = 86_400_000;

#[derive(serde::Serialize, serde::Deserialize, Clone)]
struct Entry {
    expires: u64,
    url: String,
}
#[derive(Default, Clone)]
pub(super) struct Links(BTreeMap<String, Entry>);
impl Links {
    pub(super) fn get(&self, key: &str) -> Option<&String> {
        let e = self.0.get(key)?;
        (e.expires > now_ms()).then_some(&e.url)
    }
    pub(super) fn remove(&mut self, key: &str) -> Option<String> {
        self.0
            .remove(key)
            .filter(|e| e.expires > now_ms())
            .map(|e| e.url)
    }
    pub(super) fn insert(&mut self, key: String, raw: String) {
        let Some(id) = key.strip_prefix("XHS-") else {
            return;
        };
        let Some(url) = download::internal_fetch_link("XHS", &raw) else {
            return;
        };
        if url.contains('?')
            && (download::page_id("XHS", &url).as_deref() == Some(id)
                || (id.starts_with("url:") && download::xhs_short(&url)))
        {
            self.0.insert(
                key,
                Entry {
                    expires: now_ms() + TTL,
                    url,
                },
            );
        }
    }
    pub(super) fn load(index: &Path, rows: &[MaterialRecord]) -> Self {
        let file = index.with_file_name("local-fetch-links.json");
        let mut out = Self::default();
        if let Ok(data) = fs::read(&file)
            && let Ok(entries) = serde_json::from_slice::<BTreeMap<String, Entry>>(&data)
        {
            let now = now_ms();
            for (key, e) in entries {
                if e.expires > now && e.expires <= now + TTL {
                    out.insert(key.clone(), e.url);
                    if let Some(saved) = out.0.get_mut(&key) {
                        saved.expires = e.expires;
                    }
                }
            }
        }
        out.retain(rows);
        if file.exists() {
            out.save(index, rows)
        }
        out
    }
    fn retain(&mut self, rows: &[MaterialRecord]) {
        let now = now_ms();
        let keys: std::collections::HashSet<_> = rows
            .iter()
            .filter(|m| m.site_code == "XHS" && !m.available())
            .map(|m| &m.key)
            .collect();
        self.0
            .retain(|key, e| e.expires > now && keys.contains(key));
    }
    pub(super) fn save(&self, index: &Path, rows: &[MaterialRecord]) {
        let mut active = self.clone();
        active.retain(rows);
        let file = index.with_file_name("local-fetch-links.json");
        let tmp = file.with_extension(short_id("tmp"));
        let result = (|| -> io::Result<()> {
            if active.0.is_empty() {
                if file.try_exists()? {
                    fs::remove_file(&file)?
                }
            } else {
                let mut f = fs::File::create_new(&tmp)?;
                serde_json::to_writer(&mut f, &active.0)?;
                f.sync_all()?;
                drop(f);
                fs::rename(&tmp, &file)?;
            }
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
            log::warn!("Local fetch cache unavailable");
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn expire_and_forget() {
        let root = std::env::temp_dir().join(short_id("ttl"));
        let mut state = super::super::DesktopWorkbenchState::load(&root);
        let raw = "https://www.xiaohongshu.com/discovery/item/0123456789abcdef?xsec_token=abc%3D&extra=secret&xsec_source=pc#frag";
        let key = super::super::add_link(
            &mut state,
            super::super::parse_material_link(raw).unwrap(),
            String::new(),
        );
        assert_eq!(key, "XHS-0123456789abcdef");
        state.save().unwrap();
        let mut reloaded = super::super::DesktopWorkbenchState::load(&root);
        assert_eq!(
            reloaded.downloads.links.get(&key).unwrap(),
            "https://www.xiaohongshu.com/discovery/item/0123456789abcdef?xsec_token=abc%3D&xsec_source=pc"
        );
        let file = state.store_file.with_file_name("local-fetch-links.json");
        reloaded.downloads.links.0.get_mut(&key).unwrap().expires = 1;
        fs::write(
            &file,
            serde_json::to_vec(&reloaded.downloads.links.0).unwrap(),
        )
        .unwrap();
        assert!(
            super::super::DesktopWorkbenchState::load(&root)
                .downloads
                .links
                .get(&key)
                .is_none()
        );
        assert!(!file.exists());
        state
            .downloads
            .links
            .save(&state.store_file, &state.persisted.materials);
        assert!(file.exists());
        state.downloads.links.remove(&key);
        state.save().unwrap();
        assert!(!file.exists());
        fs::remove_dir_all(root).unwrap();
    }
}
