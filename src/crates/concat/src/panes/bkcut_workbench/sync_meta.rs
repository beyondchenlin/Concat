// SPDX-License-Identifier: AGPL-3.0-or-later
//! Rebuildable revision sidecar. Only the workbench writer publishes it.
use super::*;
use sha2::{Digest, Sha256};
use std::io;
pub(super) const RETENTION: u64 = 30 * 86_400_000;
pub(super) fn sha(data: impl AsRef<[u8]>) -> String {
    format!("{:x}", Sha256::digest(data))
}
pub(super) fn uuid() -> io::Result<String> {
    let mut b = [0u8; 16];
    getrandom::fill(&mut b).map_err(|_| io::Error::other("随机数不可用"))?;
    b[6] = b[6] & 15 | 64;
    b[8] = b[8] & 63 | 128;
    let s = format!("{:032x}", u128::from_be_bytes(b));
    Ok(format!(
        "{}-{}-{}-{}-{}",
        &s[..8],
        &s[8..12],
        &s[12..16],
        &s[16..20],
        &s[20..]
    ))
}
#[derive(Clone, Default, Debug, Serialize, Deserialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(rename_all = "camelCase")]
pub(super) struct Hlc {
    pub physical_ms: u64,
    pub logical: u32,
    pub node_id: String,
}
impl Hlc {
    pub fn clamp_time(mut self, now: u64) -> Self {
        self.physical_ms = self.physical_ms.min(now.saturating_add(300_000));
        self
    }
    pub fn tick(&mut self, now: u64, node: &str) -> Self {
        let last = self.clone().clamp_time(now);
        self.physical_ms = now.max(last.physical_ms);
        self.logical = if now > last.physical_ms {
            0
        } else {
            last.logical.saturating_add(1)
        };
        self.node_id = node.into();
        self.clone()
    }
}
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Row {
    pub change_seq: u64,
    pub public_rev: Hlc,
    pub private_rev: Hlc,
    pub draft_rev: Hlc,
    pub lifecycle_rev: Hlc,
    pub hashes: [String; 5],
    pub trashed: bool,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Tomb {
    pub change_seq: u64,
    pub purged_rev: Hlc,
    pub at: u64,
}
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Meta {
    pub workbench_sha256: String,
    pub library_id: String,
    pub cursor: u64,
    pub min_retained_cursor: u64,
    pub clock: Hlc,
    pub rows: BTreeMap<String, Row>,
    pub tombstones: BTreeMap<String, Tomb>,
    pub devices: BTreeMap<String, BTreeMap<String, serde_json::Value>>,
    pub content: BTreeMap<String, (u64, u128, String)>,
}
pub(super) fn valid_key(key: &str) -> bool {
    key.split_once('-').is_some_and(|(p, id)| {
        matches!(p, "DY" | "KS" | "XHS" | "IG" | "LOCAL")
            && (1..=160).contains(&id.len())
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
    })
}
/// Never export authorization material embedded in a pasted label or free-text field.
pub(super) fn private_text(text: &str) -> bool {
    static DENY: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(
        r"(?i)(?:xsec_token|xsec_source|sessionid(?:_ss)?|passtoken|web_session|cookie|authorization)\s*[:=]|(?:https?://\S*[?#]|file://|content://|\b[a-z]:[\\/]|\\\\[^\\]|(?:^|\s)/(?:data|users|storage|mnt|home|var|private|sdcard)/)"
    ).unwrap()
    });
    DENY.is_match(text)
}
pub(super) fn clean(m: &MaterialRecord) -> BTreeMap<String, String> {
    let mut f = catalog::portable::safe_meta(&m.site_code, &m.fields);
    f.retain(|k, v| {
        !private_text(v)
            && match k.as_str() {
                // A phone and desktop may have different renditions of the same work.
                // Only a verified media manifest may set the local sizes.
                "noMedia" | "noCover" | "offline" | "state" | "sha256" | "bytes" | "albumSizes" => {
                    false
                }
                "url" | "profile" => m.site_code != "LOCAL" && !v.contains(['?', '#']),
                _ => !v.contains("://") && !v.starts_with('/'),
            }
    });
    f
}
impl Meta {
    pub fn load(path: &Path) -> io::Result<Self> {
        match fs::read(path.with_file_name("sync-meta.json")) {
            Ok(v) => Ok(serde_json::from_slice(&v)?),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(Self {
                library_id: uuid()?,
                ..Self::default()
            }),
            Err(e) => Err(e),
        }
    }
    pub fn reconcile(&mut self, db: &PersistedWorkbench, rev: [u8; 32], now: u64) {
        let digest = rev.iter().map(|v| format!("{v:02x}")).collect::<String>();
        self.tombstones.retain(|_, t| {
            if now.saturating_sub(t.at) < RETENTION {
                return true;
            }
            self.min_retained_cursor = self.min_retained_cursor.max(t.change_seq);
            false
        });
        if self.workbench_sha256 == digest {
            return;
        }
        self.workbench_sha256 = digest;
        let mut previous = std::mem::take(&mut self.rows);
        for (m, trash) in db
            .materials
            .iter()
            .map(|m| (m, false))
            .chain(db.trash.iter().map(|m| (m, true)))
        {
            if !valid_key(&m.key) {
                continue;
            }
            let mut f = clean(m);
            let private = ["label", "note", "category", "origins", "review"].map(|k| f.remove(k));
            let hash = |v: serde_json::Value| sha(v.to_string());
            let hashes = [
                hash(serde_json::json!(f)),
                hash(serde_json::json!([private, m.favorite])),
                sha(&m.study_draft),
                sha([u8::from(trash)]),
                hash(serde_json::json!([
                    m.local_path,
                    m.album_tail,
                    (["thumbPath", "avatarPath", "coverPath", "audioPath"]
                        .map(|k| m.fields.get(k)))
                ])),
            ];
            let mut row = previous.remove(&m.key).unwrap_or_default();
            if row.hashes != hashes {
                let rev = self.clock.tick(now, &self.library_id);
                if hashes[0] != row.hashes[0] {
                    row.public_rev = rev.clone()
                }
                if hashes[1] != row.hashes[1] {
                    row.private_rev = rev.clone()
                }
                if hashes[2] != row.hashes[2] {
                    row.draft_rev = rev.clone()
                }
                if hashes[3] != row.hashes[3] {
                    row.lifecycle_rev = rev
                }
                self.cursor += 1;
                row.change_seq = self.cursor;
                row.hashes = hashes;
                row.trashed = trash;
                self.tombstones.remove(&m.key);
            }
            self.rows.insert(m.key.clone(), row);
        }
        for key in previous.into_keys() {
            self.cursor += 1;
            self.tombstones.insert(
                key,
                Tomb {
                    change_seq: self.cursor,
                    purged_rev: self.clock.tick(now, &self.library_id),
                    at: now,
                },
            );
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rendition_lengths_are_not_public_metadata() {
        let mut row =
            serde_json::from_str::<MaterialRecord>(r#"{"key":"DY-1","site_code":"DY"}"#).unwrap();
        row.fields.insert("bytes".into(), "1024".into());
        row.fields.insert("albumSizes".into(), "512,512".into());
        row.fields.insert("title".into(), "test".into());
        let public = clean(&row);
        assert!(!public.contains_key("bytes") && !public.contains_key("albumSizes"));
        assert_eq!(public["title"], "test");
        assert_eq!(row.fields["bytes"], "1024");
    }
    #[test]
    fn crash_repair_and_tombstone() {
        let home = std::env::temp_dir().join(short_id("meta"));
        let mut st = DesktopWorkbenchState::load(&home);
        let path = st.store_file.clone();
        let row =
            serde_json::from_str::<MaterialRecord>(r#"{"key":"DY-1","site_code":"DY"}"#).unwrap();
        st.persisted.materials.push(row);
        st.save().unwrap();
        let old = Meta::load(&path).unwrap();
        let mut db = st.persisted.clone();
        db.materials[0].study_draft = "新稿".into();
        fs::write(&path, serde_json::to_vec(&db).unwrap()).unwrap();
        drop(DesktopWorkbenchState::load(&home));
        let mut current = Meta::load(&path).unwrap();
        assert_eq!(current.workbench_sha256, sha(fs::read(&path).unwrap()));
        assert!(current.rows["DY-1"].draft_rev > old.rows["DY-1"].draft_rev);
        assert_eq!(current.rows["DY-1"].public_rev, old.rows["DY-1"].public_rev);
        db.materials.clear();
        current.reconcile(&db, [2; 32], 500);
        assert_eq!(current.tombstones.len(), 1);
        current.reconcile(&db, [2; 32], 500 + RETENTION);
        assert_eq!(current.min_retained_cursor, current.cursor);
        assert_eq!(
            Hlc {
                physical_ms: u64::MAX,
                ..Default::default()
            }
            .clamp_time(1)
            .physical_ms,
            300001
        );
        assert!(!valid_key("XHS-url:bad"));
        assert!(!private_text("https://www.douyin.com/video/1"));
        for unsafe_text in [
            r"D:\work\secret.mp4",
            "cookie: sid=a",
            "https://host/cdn?sig=s",
            "/storage/emulated/video.mp4",
        ] {
            assert!(private_text(unsafe_text));
        }
        fs::remove_dir_all(home).unwrap();
    }
}
