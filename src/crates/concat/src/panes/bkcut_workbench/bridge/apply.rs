// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use std::collections::BTreeSet;
use sync_meta::{Hlc, valid_key};
const MAX: u64 = 512 << 20;
fn digest(v: &Value) -> Result<&str, &'static str> {
    v.as_str()
        .filter(|s| {
            s.len() == 64
                && s.bytes()
                    .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
        })
        .ok_or("invalid")
}
fn extension(a: &Value) -> Result<&str, &'static str> {
    a["ext"]
        .as_str()
        .filter(|s| {
            matches!(
                *s,
                "jpg"
                    | "jpeg"
                    | "webp"
                    | "png"
                    | "mp4"
                    | "webm"
                    | "m4a"
                    | "wav"
                    | "flac"
                    | "mp3"
                    | "aac"
            )
        })
        .ok_or("invalid")
}
fn target(dirs: &AppDirs, a: &Value) -> Result<PathBuf, &'static str> {
    let d = digest(&a["sha256"])?;
    let ext = extension(a)?;
    Ok(dirs
        .data
        .join("bkcut-workbench/materials/blobs")
        .join(format!("{d}.{ext}")))
}
pub(super) fn lookup(
    dirs: &AppDirs,
    s: &SyncReadSnapshot,
    a: &Value,
) -> Result<PathBuf, &'static str> {
    let d = digest(&a["sha256"])?;
    let ext = extension(a)?;
    let bytes = a["bytes"]
        .as_u64()
        .filter(|n| (1..=MAX).contains(n))
        .ok_or("invalid")?;
    let path = target(dirs, a)?;
    if let Some(old) = s
        .assets
        .get(d)
        .cloned()
        .or_else(|| s.project_assets.lock().ok()?.get(d).cloned())
        && old.bytes == bytes
        && old.path.extension().is_some_and(|x| x == ext)
        && catalog::owned(&old.path.to_string_lossy(), dirs)
        && stamp(&old.path) == Some((bytes, old.stamp))
    {
        return Ok(old.path);
    }
    if !catalog::owned(&path.to_string_lossy(), dirs)
        || stamp(&path).is_none_or(|t| t.0 != bytes)
        || hash_file(&path).ok().as_deref() != Some(d)
    {
        return Err("missing");
    }
    Ok(path)
}
pub(super) fn commit(dirs: &AppDirs, s: &SyncReadSnapshot, a: &Value) -> Reply {
    let d = digest(&a["sha256"])?;
    let ext = extension(a)?;
    let device = digest(&a["deviceId"])?;
    let id = a["uploadId"]
        .as_str()
        .filter(|v| v.len() == 32 && v.bytes().all(|b| b.is_ascii_hexdigit()))
        .ok_or("invalid")?;
    let role = a["role"].as_str().ok_or("invalid")?;
    let max = match role {
        "cover" | "thumb" | "avatar" => 10 << 20,
        "image" => 48 << 20,
        "audio" | "video" => MAX,
        _ => return Err("invalid"),
    };
    let bytes = a["bytes"]
        .as_u64()
        .filter(|n| *n > 0 && *n <= max)
        .ok_or("too_large")?;
    let path = dirs
        .data
        .join("bkcut-workbench/sync-stage")
        .join(device)
        .join(format!("{id}.part"));
    if !catalog::plain_path(&path)
        || stamp(&path).is_none_or(|t| t.0 != bytes)
        || hash_file(&path).ok().as_deref() != Some(d)
        || !download::validate_blob(&path, role, ext, bytes)
    {
        return Err("invalid");
    }
    let dest = target(dirs, a)?;
    for dir in [
        "bkcut-workbench/materials",
        "bkcut-workbench/materials/blobs",
    ] {
        let p = dirs.data.join(dir);
        if !p.exists() {
            fs::create_dir(&p).map_err(|_| "storage")?
        }
        if !catalog::plain_path(&p) {
            return Err("invalid");
        }
    }
    if dest.exists() {
        if !catalog::plain_path(&dest) || hash_file(&dest).ok().as_deref() != Some(d) {
            return Err("invalid");
        }
        fs::remove_file(path).map_err(|_| "storage")?;
    } else {
        fs::rename(path, &dest).map_err(|_| "storage")?
    }
    let (_, time) = stamp(&dest).filter(|(n, _)| *n == bytes).ok_or("invalid")?;
    s.project_assets.lock().map_err(|_| "busy")?.insert(
        d.into(),
        Asset {
            path: dest,
            bytes,
            stamp: time,
            preview: false,
        },
    );
    Ok(json!({"sha256":d,"bytes":bytes}))
}
fn truncate(raw: &str) -> String {
    let mut left = 20000;
    raw.chars()
        .take_while(|c| {
            if c.len_utf16() > left {
                return false;
            }
            left -= c.len_utf16();
            true
        })
        .collect()
}
fn merge_text(local: &str, remote: &str, base: &str) -> (String, bool) {
    if local == remote || sha(remote) == base {
        return (local.into(), false);
    }
    if sha(local) == base {
        return (remote.into(), false);
    }
    (
        format!("<<<<<<< 本机\n{local}\n=======\n{remote}\n>>>>>>> 另一端"),
        true,
    )
}
fn union(local: &str, remote: &str, base: &str) -> String {
    let split = |s: &str| {
        s.split([',', '，', '\n', '、'])
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(String::from)
            .collect::<BTreeSet<_>>()
    };
    let (l, r, b) = (split(local), split(remote), split(base));
    l.union(&r)
        .filter(|k| !b.contains(*k) || l.contains(*k) && r.contains(*k))
        .cloned()
        .collect::<Vec<_>>()
        .join("、")
}
fn clock(op: &Value, key: &str, now: u64) -> Hlc {
    serde_json::from_value::<Hlc>(op[key].clone())
        .ok()
        .filter(|v| v.node_id.len() <= 128)
        .unwrap_or_default()
        .clamp_time(now)
}
fn merge(
    db: &mut PersistedWorkbench,
    meta: &mut Meta,
    op: &Value,
    owner: &str,
    dirs: &AppDirs,
    assets: (Vec<String>, BTreeMap<String, String>),
    trash_allowed: bool,
) -> Reply {
    let (paths, previews) = assets;
    let key = op["key"]
        .as_str()
        .filter(|k| valid_key(k))
        .ok_or("invalid")?;
    let site = key.split_once('-').unwrap().0;
    let now = now_ms();
    let rev = op["baseRev"].as_u64().ok_or("invalid")?;
    let old = meta.rows.get(key).cloned().unwrap_or_default();
    let base = meta
        .devices
        .entry(owner.into())
        .or_default()
        .get(key)
        .cloned()
        .unwrap_or_default();
    for field in [
        "label",
        "baseLabel",
        "category",
        "note",
        "origins",
        "baseOrigins",
        "studyDraft",
    ] {
        if op[field].as_str().is_some_and(sync_meta::private_text) {
            return Err("invalid");
        }
    }
    let operation = sha(op.to_string());
    if base["operation"] == operation && !meta.tombstones.contains_key(key) {
        return Ok(base);
    }
    if rev > meta.cursor || rev < base["baseRev"].as_u64().unwrap_or(0) {
        return Err("full_resync_required");
    }
    if !meta.rows.contains_key(key)
        && !meta.tombstones.contains_key(key)
        && rev != 0
        && rev <= meta.min_retained_cursor
        && op["revive"] != true
    {
        return Err("full_resync_required");
    }
    if let Some(t) = meta.tombstones.get(key)
        && (op["revive"] != true || rev < t.change_seq)
    {
        return Err("full_resync_required");
    }
    let mut row = if let Some(i) = db.materials.iter().position(|m| m.key == key) {
        db.materials.remove(i)
    } else if let Some(i) = db.trash.iter().position(|m| m.key == key) {
        db.trash.remove(i)
    } else {
        MaterialRecord {
            key: key.into(),
            site_code: site.into(),
            local_path: String::new(),
            album_tail: vec![],
            fields: BTreeMap::new(),
            study_draft: String::new(),
            updated_at: now,
            favorite: false,
        }
    };
    let original = row.clone();
    let public = clock(op, "publicRev", now);
    let private = clock(op, "privateRev", now);
    let draft = clock(op, "draftRev", now);
    let life = clock(op, "lifecycleRev", now);
    for h in [&public, &private, &draft, &life] {
        if h > &meta.clock {
            meta.clock = h.clone()
        }
    }
    if let Some(fields) = op["public"].as_object() {
        let mut candidate = row.clone();
        candidate.fields = fields
            .iter()
            .filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_string())))
            .collect();
        for (k, v) in sync_meta::clean(&candidate) {
            if !WORKTABLE_KEYS.contains(&k.as_str())
                || v.is_empty()
                || v == "未识别博主"
                || v.contains(":\\")
                || v.starts_with('/')
                || v.starts_with("\\\\")
            {
                continue;
            }
            if k == "url" && download::page_id(site, &v).as_deref() != Some(&key[site.len() + 1..])
            {
                continue;
            }
            if public > old.public_rev || row.fields.get(&k).is_none_or(String::is_empty) {
                row.fields.insert(k, v);
            }
        }
    }
    for field in ["label", "origins"] {
        if let Some(v) = op[field].as_str() {
            let cur = row.fields.get(field).map_or("", String::as_str);
            let prior = op[if field == "label" {
                "baseLabel"
            } else {
                "baseOrigins"
            }]
            .as_str()
            .or_else(|| base[field].as_str())
            .unwrap_or("");
            let merged = if field == "origins" && (cur.starts_with('[') || v.starts_with('[')) {
                let parse = |raw: &str| serde_json::from_str::<Vec<Value>>(raw).unwrap_or_default();
                let (left, right, baseline) = (parse(cur), parse(v), parse(prior));
                let mut values = vec![];
                for value in left.iter().chain(&right) {
                    if !values.contains(value)
                        && (!baseline.contains(value)
                            || left.contains(value) && right.contains(value))
                    {
                        values.push(value.clone());
                    }
                }
                json!(values).to_string()
            } else {
                union(cur, v, prior)
            };
            if !merged.is_empty() || !cur.is_empty() {
                row.fields.insert(field.into(), merged);
            }
        }
    }
    if let Some(v) = op["favorite"].as_bool()
        && (private > old.private_rev || private == old.private_rev && v)
    {
        row.favorite = v
    }
    if private > old.private_rev
        && let Some(v) = op["category"].as_str()
        && (!v.is_empty() || row.fields.contains_key("category"))
    {
        row.fields.insert("category".into(), v.into());
    }
    let mut backup = String::new();
    for (field, tag) in [("studyDraft", "baseDraftSha"), ("note", "baseNoteSha")] {
        let Some(remote) = op[field].as_str() else {
            continue;
        };
        let hash = digest(&op[tag])?;
        let local = if field == "studyDraft" {
            row.study_draft.as_str()
        } else {
            row.fields.get(field).map_or("", String::as_str)
        };
        if rev == base["baseRev"].as_u64().unwrap_or(u64::MAX)
            && base[tag].as_str().is_some_and(|prior| prior != hash)
        {
            return Err("full_resync_required");
        }
        if sync_meta::private_text(local) {
            continue;
        }
        if field == "note" && local.is_empty() && remote.is_empty() {
            continue;
        }
        let (text, conflict) = merge_text(local, remote, hash);
        if conflict || text.encode_utf16().count() > 20000 {
            backup.push_str(&format!("{field}\n{text}\n"));
            row.fields.insert("review".into(), "conflict".into());
        }
        if field == "studyDraft" {
            row.study_draft = truncate(&text)
        } else {
            row.fields.insert(field.into(), truncate(&text));
        }
    }
    if !backup.is_empty() {
        let folder = dirs.data.join("bkcut-workbench/conflict-backups");
        fs::create_dir_all(&folder).map_err(|_| "storage")?;
        if !catalog::plain_path(&folder) {
            return Err("storage");
        }
        let mut file = fs::File::create_new(folder.join(format!(
            "{key}-{now}-{}.txt",
            uuid().map_err(|_| "storage")?
        )))
        .map_err(|_| "storage")?;
        file.write_all(backup.as_bytes())
            .and_then(|_| file.sync_all())
            .map_err(|_| "storage")?;
    }
    if !paths.is_empty() && !row.available() {
        row.local_path = paths[0].clone();
        row.album_tail = paths[1..].to_vec();
        row.fields.remove("noMedia");
        row.fields.remove("offline");
        if let Some(pages) = op["media"]["pages"].as_array() {
            let sizes = pages
                .iter()
                .filter_map(|p| p["bytes"].as_u64())
                .collect::<Vec<_>>();
            row.fields
                .insert("bytes".into(), sizes.iter().sum::<u64>().to_string());
            row.fields.insert(
                "albumSizes".into(),
                sizes
                    .iter()
                    .map(u64::to_string)
                    .collect::<Vec<_>>()
                    .join(","),
            );
        }
    }
    if row.fields.get("noCover").is_none_or(|v| v != "1") {
        for (k, v) in previews {
            row.fields.insert(k, v);
        }
    }
    if op["review"] == "conflict" {
        row.fields.insert("review".into(), "conflict".into());
    }
    let changed = sync_meta::clean(&row) != sync_meta::clean(&original)
        || row.study_draft != original.study_draft
        || row.favorite != original.favorite
        || row.local_path != original.local_path;
    // A same-operation edit is not a concurrent desktop edit. Only the
    // pre-merge revision, lifecycle clock and preflight can veto this trash.
    let trash = match op["trashed"].as_bool() {
        Some(false) => false,
        Some(true) if old.trashed => true,
        Some(true) => rev == old.change_seq && life >= old.lifecycle_rev && trash_allowed,
        None => old.trashed && !changed,
    };
    let refusal = if op["trashed"] == true && !trash {
        Some(if trash_allowed {
            "newer_edit"
        } else {
            "referenced"
        })
    } else {
        None
    };
    if changed || trash != old.trashed {
        row.updated_at = now
    }
    let next = json!({"operation":operation,"key":key,"trashRefused":refusal,"review":row.fields.get("review"),"baseRev":rev,"baseDraftSha":op["baseDraftSha"],"baseNoteSha":op["baseNoteSha"],"label":op["label"],"origins":op["origins"]});
    meta.devices
        .entry(owner.into())
        .or_default()
        .insert(key.into(), next.clone());
    if trash {
        row.fields
            .entry("trashed".into())
            .or_insert_with(|| now.to_string());
        db.trash.push(row)
    } else {
        row.fields.remove("trashed");
        db.materials.push(row)
    }
    Ok(next)
}
pub(super) fn push(dirs: &AppDirs, s: &SyncReadSnapshot, a: &Value) -> Reply {
    let owner = digest(&a["deviceId"])?.to_string();
    let since = a["sinceCursor"].as_u64().ok_or("invalid")?;
    if a["libraryId"] != s.meta.library_id
        || since < s.meta.min_retained_cursor
        || since > s.meta.cursor
    {
        return Err("full_resync_required");
    }
    let mut seen = BTreeSet::new();
    let mut prepared = vec![];
    for op in a["ops"]
        .as_array()
        .filter(|v| v.len() <= 500)
        .ok_or("invalid")?
    {
        if !seen.insert(op["key"].as_str().ok_or("invalid")?)
            || op["baseRev"].as_u64().is_none_or(|r| r > since)
        {
            return Err("invalid");
        }
        let mut paths = vec![];
        let mut previews = BTreeMap::new();
        let mut total = 0;
        if let Some(pages) = op["media"]["pages"].as_array() {
            if pages.len() > 100 {
                return Err("too_large");
            }
            let kind = op["media"]["kind"].as_str().ok_or("invalid")?;
            if pages.is_empty() || (kind != "album" && pages.len() != 1) {
                return Err("invalid");
            }
            for (i, p) in pages.iter().enumerate() {
                let ext = extension(p)?;
                let valid = match kind {
                    "video" | "album" if p["isVideo"] == true => matches!(ext, "mp4" | "webm"),
                    "album" if p["isVideo"] == false => {
                        matches!(ext, "jpg" | "webp" | "png" | "jpeg")
                    }
                    "audio" if p["isVideo"] == false => {
                        matches!(ext, "aac" | "wav" | "flac" | "m4a" | "mp3")
                    }
                    _ => false,
                };
                if !valid {
                    return Err("invalid");
                }
                let bytes = p["bytes"].as_u64().ok_or("invalid")?;
                if p["index"].as_u64() != Some(i as u64)
                    || bytes > MAX - total
                    || p["isVideo"] == false && op["media"]["kind"] == "album" && bytes > 48 << 20
                {
                    return Err("invalid");
                }
                total += bytes;
                paths.push(lookup(dirs, s, p)?.to_string_lossy().to_string());
            }
        }
        for role in ["cover", "avatar", "thumb"] {
            let v = &op["previews"][role];
            if v.is_null() {
                continue;
            }
            let p = lookup(dirs, s, v)?;
            if !matches!(extension(v)?, "jpg" | "jpeg" | "png" | "webp")
                || v["bytes"].as_u64().unwrap_or(MAX) > 10 << 20
            {
                return Err("invalid");
            }
            previews.insert(format!("{role}Path"), p.to_string_lossy().to_string());
        }
        prepared.push((op.clone(), paths, previews));
    }
    // Resolve project references on the pipe worker, never in the Slint callback.
    let mut blocked = BTreeSet::new();
    let mut checked = None;
    if prepared.iter().any(|(op, _, _)| op["trashed"] == true) {
        let path = dirs.data.join("bkcut-workbench/index/workbench.json");
        let (db, revision) = storage::read_index(&path).map_err(|_| "busy")?;
        checked = Some(revision);
        for (op, paths, previews) in &prepared {
            if op["trashed"] != true {
                continue;
            }
            let key = op["key"].as_str().ok_or("invalid")?;
            let mut candidate = db
                .materials
                .iter()
                .find(|m| m.key == key)
                .cloned()
                .unwrap_or(
                    serde_json::from_value(json!({"key":key,"site_code":key.split('-').next()}))
                        .map_err(|_| "invalid")?,
                );
            if !paths.is_empty() && !candidate.available() {
                candidate.local_path = paths[0].clone();
                candidate.album_tail = paths[1..].to_vec();
            }
            candidate.fields.extend(previews.clone());
            if !catalog::can_trash(&db, &candidate, dirs) {
                blocked.insert(key.to_owned());
            }
        }
    }
    let dirs = dirs.clone();
    submit(move |_, state| {
        if checked.is_some_and(|rev| rev != state.revision.get()) {
            return Err("busy");
        }
        let mut meta = Meta::load(&state.store_file).map_err(|_| "storage")?;
        if since < meta.min_retained_cursor {
            return Err("full_resync_required");
        }
        let mut db = state.persisted.clone();
        let mut results = vec![];
        for (op, paths, previews) in prepared {
            if state
                .downloads
                .current
                .as_deref()
                .is_some_and(|k| op["key"] == k)
                || state.downloads.pending.iter().any(|k| op["key"] == *k)
            {
                return Err("busy");
            }
            results.push(merge(
                &mut db,
                &mut meta,
                &op,
                &owner,
                &dirs,
                (paths, previews),
                !blocked.contains(op["key"].as_str().ok_or("invalid")?),
            )?);
        }
        let prior = std::mem::replace(&mut state.persisted, db);
        if state.save_synced(Some(&meta)).is_err() {
            state.persisted = prior;
            return Err("storage");
        }
        let cursor = Meta::load(&state.store_file).map_err(|_| "storage")?.cursor;
        let refused = results
            .iter()
            .filter(|v| v["trashRefused"].is_string())
            .map(|v| json!({"key":v["key"],"reason":v["trashRefused"]}))
            .collect::<Vec<_>>();
        Ok(json!({"accepted":results.len(),"cursor":cursor,"trashRefused":refused}))
    })
}
pub(super) fn download_command(cmd: &str, a: &Value) -> Reply {
    let action = cmd.to_string();
    let a = a.clone();
    submit(move |app, st| {
        let key = if action == "download.enqueue" {
            let raw = a["url"].as_str().ok_or("invalid")?;
            let u = url::Url::parse(raw).map_err(|_| "invalid")?;
            let mut parsed = parse_material_link(raw).map_err(|_| "invalid")?;
            let internal = download::internal_fetch_link(&parsed.0, raw).ok_or("invalid")?;
            let kept = url::Url::parse(&internal).map_err(|_| "invalid")?;
            if !raw.starts_with("https://")
                || raw.chars().any(char::is_whitespace)
                || !download::page_allowed(&parsed.0, raw)
                || u.fragment().is_some()
                || u.query().is_some()
                    && (parsed.0 != "XHS"
                        || u.query_pairs().count() == 0
                        || u.query_pairs().count() != kept.query_pairs().count()
                        || u.query_pairs().any(|p| !kept.query_pairs().any(|v| v == p)))
            {
                return Err("invalid");
            }
            if download::profile(&parsed.0, &u).is_some() {
                if u.query().is_some() {
                    return Err("invalid");
                }
                // Post a new event so the browser callback can take its own UI borrow.
                let weak = app.as_weak();
                let link = raw.to_owned();
                slint::invoke_from_event_loop(move || {
                    if let Some(app) = weak.upgrade() {
                        app.global::<BkCutWorkbench>()
                            .invoke_mat_browser(link.into())
                    }
                })
                .map_err(|_| "busy")?;
                return Ok(json!({"status":"profile","site":parsed.0}));
            }
            if parsed.2.starts_with("url:")
                && !matches!(
                    u.host_str(),
                    Some("v.douyin.com" | "v.kuaishou.com" | "xhslink.com" | "www.xhslink.com")
                )
            {
                return Err("invalid");
            }
            parsed.3 = download::public_link(&parsed.0, raw).ok_or("invalid")?;
            let key = add_link(st, parsed, String::new());
            if let Some(origin) = a["origin"]
                .as_str()
                .filter(|v| v.len() < 512 && !v.contains("://") && !sync_meta::private_text(v))
                && let Some(m) = st.persisted.materials.iter_mut().find(|m| m.key == key)
            {
                let origins = union(
                    m.fields.get("origins").map_or("", String::as_str),
                    origin,
                    "",
                );
                m.fields.insert("origins".into(), origins);
            }
            if u.query().is_some() {
                st.downloads.remote_links.insert(key.clone(), internal)
            }
            key
        } else {
            a["key"].as_str().ok_or("invalid")?.to_owned()
        };
        let row = st
            .persisted
            .materials
            .iter()
            .find(|m| m.key == key)
            .ok_or("missing")?;
        let state = row.fields.get("state").cloned().unwrap_or_default();
        let status = if row.available() {
            st.downloads.remote_links.remove(&key);
            "already_downloaded"
        } else if action == "download.cancel" {
            st.downloads.remote_links.remove(&key);
            if st.downloads.current.as_ref() == Some(&key) {
                st.downloads
                    .cancel
                    .store(true, std::sync::atomic::Ordering::Release)
            }
            st.downloads.pending.retain(|k| k != &key);
            st.save().map_err(|_| "storage")?;
            "cancelled"
        } else if action == "download.enqueue" && state == download::Failure::Login.message() {
            st.downloads.remote_links.remove(&key);
            "gate_login_required"
        } else if action == "download.enqueue" {
            enqueue(app, st, &key, false);
            "queued"
        } else if state == download::Failure::Login.message()
            || state == download::Failure::Gate.message()
        {
            "gate_login_required"
        } else if st.persisted.download_failed.contains(&key) {
            "failed"
        } else {
            "queued"
        };
        Ok(json!({"status":status,"key":if valid_key(&key){key}else{String::new()}}))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn two_devices_keep_both_drafts_and_full_backup() {
        let root = std::env::temp_dir().join(short_id("threeway"));
        let dirs = AppDirs::under(&root);
        let mut meta = Meta {
            library_id: uuid().unwrap(),
            ..Default::default()
        };
        let mut db = PersistedWorkbench::default();
        let mut op = json!({"key":"DY-123","baseRev":0,"baseDraftSha":sha(""),"studyDraft":"稿件一","baseNoteSha":sha(""),"note":"备注一","public":{"author":"博主","noMedia":"1","cookie":"private"}});
        merge(
            &mut db,
            &mut meta,
            &op,
            "one",
            &dirs,
            (vec![], BTreeMap::new()),
            true,
        )
        .unwrap();
        meta.reconcile(&db, [1; 32], now_ms());
        op["studyDraft"] = json!("😀".repeat(15000));
        op["note"] = json!("备注二");
        merge(
            &mut db,
            &mut meta,
            &op,
            "two",
            &dirs,
            (vec![], BTreeMap::new()),
            true,
        )
        .unwrap();
        let row = &db.materials[0];
        assert_eq!(row.fields["review"], "conflict");
        assert!(!row.fields.contains_key("noMedia"));
        assert!(
            row.study_draft.encode_utf16().count() <= 20000 && row.study_draft.contains("稿件一")
        );
        assert_eq!(meta.devices.len(), 2);
        let backup = fs::read_dir(dirs.data.join("bkcut-workbench/conflict-backups"))
            .unwrap()
            .next()
            .unwrap()
            .unwrap()
            .path();
        let text = fs::read_to_string(backup).unwrap();
        assert!(text.contains("备注二") && text.contains(&"😀".repeat(15000)));
        assert_eq!(
            merge_text("x", "changed", &sha("x")),
            ("changed".into(), false)
        );
        assert_eq!(merge_text("left", "x", &sha("x")), ("left".into(), false));
        fs::remove_dir_all(root).unwrap()
    }
    #[test]
    fn refusal_is_per_row_and_edit_plus_trash_is_not_concurrent() {
        let dirs = AppDirs::under(&std::env::temp_dir().join(short_id("refused")));
        let mut db = PersistedWorkbench::default();
        let mut meta = Meta::default();
        for (key, allowed) in [("DY-1", false), ("DY-2", true)] {
            let op = json!({"key":key,"baseRev":0,"public":{"title":"new","bytes":"720"},"trashed":true});
            let result = merge(
                &mut db,
                &mut meta,
                &op,
                "phone",
                &dirs,
                Default::default(),
                allowed,
            )
            .unwrap();
            assert_eq!(result["trashRefused"] == "referenced", !allowed);
        }
        assert_eq!(db.materials[0].key, "DY-1");
        assert_eq!(db.trash[0].key, "DY-2");
        assert!(!db.trash[0].fields.contains_key("bytes"));
        db.materials[0]
            .fields
            .insert("label".into(), "one、two、desktop".into());
        let op = json!({"key":"DY-1","baseRev":0,"baseLabel":"one、two","label":"two、phone"});
        merge(
            &mut db,
            &mut meta,
            &op,
            "other",
            &dirs,
            Default::default(),
            true,
        )
        .unwrap();
        assert_eq!(db.materials[0].fields["label"], "desktop、phone、two");
    }
    #[test]
    fn staged_decode_and_atomic_publish() {
        let root = std::env::temp_dir().join(short_id("stage"));
        let dirs = AppDirs::under(&root);
        let device = sha("phone");
        let dir = dirs.data.join("bkcut-workbench/sync-stage").join(&device);
        fs::create_dir_all(&dir).unwrap();
        let id = "a".repeat(32);
        let path = dir.join(format!("{id}.part"));
        let media = include_bytes!("../../../../../concat-media/fixtures/dash/video.mp4");
        fs::write(&path, media).unwrap();
        let mut a = json!({"deviceId":device,"uploadId":id,"sha256":sha("bad"),"ext":"mp4","bytes":media.len(),"role":"video"});
        let snapshot = SyncReadSnapshot::default();
        assert!(commit(&dirs, &snapshot, &a).is_err());
        assert!(path.is_file());
        a["sha256"] = json!(sha(media));
        commit(&dirs, &snapshot, &a).unwrap();
        assert!(lookup(&dirs, &snapshot, &a).is_ok());
        assert!(!path.exists());
        assert_eq!(hash_file(&target(&dirs, &a).unwrap()).unwrap(), sha(media));
        fs::remove_dir_all(root).unwrap()
    }
}
