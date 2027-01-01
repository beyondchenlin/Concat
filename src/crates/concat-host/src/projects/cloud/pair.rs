// SPDX-License-Identifier: AGPL-3.0-or-later
//! Portable snapshots never contain a path that the receiver can follow.
use super::*;
use crate::project_identity::{self, FIELD};
use std::io::Read;
use std::sync::atomic::Ordering;

pub(super) struct Snapshot {
    pub payload: Value,
    pub hash: String,
    pub files: BTreeMap<String, (PathBuf, u64)>,
    pub chunks: BTreeMap<String, Vec<String>>,
    pub paths: Vec<String>,
    original: (String, String),
}

fn safe(v: &Value) -> bool {
    match v {
        Value::Array(a) => a.iter().all(safe),
        Value::Object(o) => o.iter().all(|(k, v)| {
            !matches!(
                k.to_ascii_lowercase().as_str(),
                "cookies"
                    | "cookie"
                    | "authorization"
                    | "token"
                    | "localpath"
                    | "apikey"
                    | "access_token"
            ) && safe(&Value::String(k.clone()))
                && safe(v)
        }),
        Value::String(s) => {
            let s = s.to_ascii_lowercase();
            !s.starts_with(['/', '\\'])
                && ![
                    ":/",
                    ":\\",
                    "../",
                    "..\\",
                    "xsec_token=",
                    "authorization:",
                    "cookie:",
                    "sessionid=",
                    "web_session=",
                    "?token=",
                    "&token=",
                    "signature=",
                ]
                .iter()
                .any(|p| s.contains(p))
        }
        _ => true,
    }
}

pub(super) fn fingerprint(p: &Value) -> String {
    let mut v = p.clone();
    for key in ["manifest", "nativeDoc"] {
        if let Some(obj) = v[key].as_object_mut() {
            obj.remove(FIELD);
        }
    }
    if let Some(m) = v["manifest"].as_object_mut() {
        m.remove("concat");
    }
    if let Some(d) = v["nativeDoc"].as_object_mut() {
        d.remove("view");
    }
    v.sort_all_objects();
    digest(v.to_string().as_bytes())
}

fn validate_native(m: &Value, doc: &Value) -> Result<()> {
    if !super::super::is_settings_only(m)
        || m["bkCutNativeDocument"] != 1
        || doc["concat-project"] != 1
        || !project_identity::valid(string(&m[FIELD])?)
        || m[FIELD] != doc[FIELD]
    {
        return Err(BAD.into());
    }
    let name = string(&m["name"])?;
    if name.trim().is_empty()
        || name.encode_utf16().count() > 120
        || name.contains(['/', '\\', ':'])
        || name.chars().any(char::is_control)
    {
        return Err("工程名称无效".into());
    }
    let parsed = concat_doc::file::read(doc.to_string().as_bytes()).map_err(|_| BAD)?;
    if !parsed.notes.is_empty()
        || project_identity::from_native(parsed.document.tables())?.as_deref() != m[FIELD].as_str()
    {
        return Err("请先在编辑器修复工程或升级客户端".into());
    }
    Ok(())
}

pub(super) fn capture(root: &Path, b: &Binding, fonts: &Fonts) -> Result<Option<Snapshot>> {
    let (m, source) = super::super::read_for_session(root.to_str().ok_or(BAD)?)?;
    let mut m = m.ok_or(BAD)?;
    let bytes = source.native_bytes().ok_or("请先打开并保存为原生工程")?;
    let mut doc = parse(bytes)?;
    validate_native(&m, &doc)?;
    super::super::describe_manifest(root.to_str().ok_or(BAD)?, &m)?;
    if m[FIELD] != b.local {
        return Err("本机工程身份已改变，请重新选择".into());
    }
    let original = (
        String::from_utf8(source.stored_bytes().ok_or(BAD)?.to_vec()).map_err(|_| BAD)?,
        String::from_utf8(bytes.to_vec()).map_err(|_| BAD)?,
    );
    m.as_object_mut().ok_or(BAD)?.remove("bkCutDraft");
    m[FIELD] = json!(format!("bkcat-project:{}", b.id));
    doc[FIELD] = m[FIELD].clone();
    let mut assets = vec![];
    let mut files = BTreeMap::new();
    let mut paths = Vec::new();
    let mut chunks = BTreeMap::new();
    if let Some(table) = doc.get_mut("media").and_then(Value::as_object_mut) {
        for (key, entry) in table {
            let raw = Path::new(string(&entry["path"])?);
            if raw
                .components()
                .any(|c| matches!(c, std::path::Component::ParentDir))
            {
                return Err(BAD.into());
            }
            let path = root.join(raw);
            if !path.try_exists().map_err(io)? {
                return Ok(None);
            }
            if !plain(&path) {
                return Err(format!("素材缺失或路径不可用：{}", path.display()));
            }
            let ext = path
                .extension()
                .and_then(|e| e.to_str())
                .ok_or(BAD)?
                .to_ascii_lowercase();
            let bytes = fs::metadata(&path).map_err(io)?.len();
            check_file(&ext, bytes)?;
            concat_media::probe(&path).map_err(|_| "工程引用了不可识别的素材")?;
            let mut input = fs::File::open(&path).map_err(io)?;
            let mut whole = Sha256::new();
            let mut parts = Vec::new();
            let mut buf = vec![0; bytes.min(http::CHUNK) as usize];
            for pos in (0..bytes).step_by(http::CHUNK as usize) {
                let part = &mut buf[..(bytes - pos).min(http::CHUNK) as usize];
                input.read_exact(part).map_err(io)?;
                whole.update(&*part);
                parts.push(digest(part));
            }
            let sha = format!("{:x}", whole.finalize());
            chunks.insert(sha.clone(), parts);
            assets.push(json!({"refId":key,"kind":"media","sha256":sha,"bytes":bytes,"ext":ext}));
            paths.push(path.to_string_lossy().into_owned());
            files.insert(sha, (path, bytes));
            entry["path"] = json!(key);
        }
    }
    if let Some(table) = doc.get_mut("fonts").and_then(Value::as_array_mut) {
        for (i, f) in table.iter_mut().enumerate() {
            let family = string(&f["family"])?;
            if !fonts.contains_key(family) {
                return Err(format!("请换用内置字体：{family}"));
            }
            let id = format!("font{i}");
            assets.push(json!({"refId":id,"kind":"font","builtinFontFamily":family}));
            f["path"] = json!(id);
        }
    }
    if assets.len() > 4096 {
        return Err("工程引用超过 4096 项".into());
    }
    assets.sort_by(|a, b| a["refId"].as_str().cmp(&b["refId"].as_str()));
    let payload = json!({"manifest":m,"nativeDoc":doc,"assets":assets});
    if !safe(&payload) {
        return Err("工程含本机路径、私密字段或网址，请检查后再同步".into());
    }
    Ok(Some(Snapshot {
        hash: fingerprint(&payload),
        payload,
        files,
        chunks,
        original,
        paths,
    }))
}

pub(super) struct Prepared {
    manifest: Value,
    document: Value,
}

pub(super) fn prepare_restore(
    client: &Client,
    dir: &Path,
    b: &Binding,
    rev: u64,
    p: &Value,
    fonts: &Fonts,
    old: Option<&Snapshot>,
) -> Result<Prepared> {
    let mut m = p["manifest"].clone();
    let mut doc = p["nativeDoc"].clone();
    if !safe(p) || m[FIELD] != format!("bkcat-project:{}", b.id) || m.get("bkCutDraft").is_some() {
        return Err(BAD.into());
    }
    validate_native(&m, &doc)?;
    super::super::describe_manifest(b.path.to_str().ok_or(BAD)?, &m)?;
    let rows = p["assets"]
        .as_array()
        .filter(|a| a.len() <= 4096)
        .ok_or(BAD)?;
    let mut refs = BTreeMap::new();
    for r in rows {
        if refs.insert(string(&r["refId"])?, r).is_some() {
            return Err(BAD.into());
        }
    }
    let mut media = vec![];
    if let Some(table) = doc.get_mut("media").and_then(Value::as_object_mut) {
        for (key, entry) in table {
            let desc = refs.remove(key.as_str()).ok_or(BAD)?;
            if desc["kind"] != "media" || entry["path"] != *key {
                return Err(BAD.into());
            }
            media.push((key.clone(), desc));
        }
    }
    if let Some(table) = doc.get_mut("fonts").and_then(Value::as_array_mut) {
        for f in table {
            let family = string(&f["family"])?;
            let desc = refs.remove(string(&f["path"])?).ok_or(BAD)?;
            if desc["kind"] != "font" || desc["builtinFontFamily"] != family {
                return Err(BAD.into());
            }
            let path = fonts
                .get(family)
                .filter(|p| p.is_file())
                .ok_or("目标设备未安装工程所需的内置字体")?;
            f["path"] = json!(path);
        }
    }
    if !refs.is_empty() {
        return Err(BAD.into());
    }
    fs::create_dir_all(dir).map_err(io)?;
    for (key, desc) in media {
        let ext = string(&desc["ext"])?;
        let existing = old
            .and_then(|s| s.files.get(desc["sha256"].as_str()?))
            .filter(|(path, _)| {
                path.extension()
                    .and_then(|x| x.to_str())
                    .is_some_and(|x| x.eq_ignore_ascii_case(ext))
            });
        let path = if let Some((path, n)) = existing {
            if desc["bytes"] != *n {
                return Err(BAD.into());
            }
            path.clone()
        } else {
            client.fetch(dir, &b.id, rev, desc)?
        };
        doc["media"][&key]["path"] = json!(path);
    }
    m[FIELD] = json!(b.local);
    doc[FIELD] = json!(b.local);
    validate_native(&m, &doc)?;
    Ok(Prepared {
        manifest: m,
        document: doc,
    })
}

pub(super) fn install(b: &Binding, prepared: Prepared, old: Option<&Snapshot>) -> Result<()> {
    let Prepared {
        manifest: mut m,
        document: doc,
    } = prepared;
    if let Some(s) = old {
        let before = parse(s.original.0.as_bytes())?;
        if let Some(draft) = before.get("bkCutDraft") {
            m["bkCutDraft"] = draft.clone();
        }
        for (hash, (path, _)) in &s.files {
            if !plain(path) || &file_hash(path)? != hash {
                return Err("素材在同步期间发生变化，请重试".into());
            }
        }
        replace(
            &b.path,
            &b.local,
            &s.original,
            m.to_string(),
            doc.to_string(),
        )?;
        // These derived Android cards describe the previous timeline.
        for name in [".concat-thumb.png", ".concat-card.json"] {
            let _ = fs::remove_file(b.path.join(name));
        }
    } else {
        let parent = b.path.parent().ok_or(BAD)?;
        fs::create_dir_all(parent).map_err(io)?;
        let stage = tempfile::tempdir_in(parent).map_err(io)?;
        let staged = stage.path().join("project");
        fs::create_dir(&staged).map_err(io)?;
        for (name, data) in [("concat.json", m), ("project.concat", doc)] {
            super::super::publication::write_new(&staged.join(name), data.to_string().as_bytes())?;
        }
        super::super::read_native_pair_evidence(&staged)?.ok_or(BAD)?;
        crate::templates::publish_directory(&staged, &b.path).map_err(io)?;
    }
    Ok(())
}

fn replace(root: &Path, id: &str, old: &(String, String), m: String, d: String) -> Result<()> {
    use super::super::{manifest_path, paired_save, project_key, save_writer, ticket, write_state};
    let key = project_key(root)?;
    let state = write_state(&key);
    let _guard = state.writing.lock().map_err(|_| BAD)?;
    let t = ticket();
    let done = paired_save::write(
        &key,
        &manifest_path(&key),
        &old.0,
        Some(&old.1),
        m,
        d,
        id,
        save_writer()?,
        t.0,
    )?;
    state.written.store(done.ticket, Ordering::Release);
    Ok(())
}
