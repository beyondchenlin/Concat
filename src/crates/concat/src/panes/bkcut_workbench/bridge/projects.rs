// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native pairs only. Never interpret paths supplied by another device.
use super::*;
use concat_host::{project_identity, projects as host};
const MARKER: &str = "bkCutNativeDocument";
// Files are registered by path in the native document, but travel by
// family. Validate each original reference before collapsing old paths.
fn project_fonts(
    doc: &Value,
    incoming: Option<&[Value]>,
) -> Result<Vec<&'static crate::fonts::quick::Face>, &'static str> {
    use std::collections::HashSet;
    let mut faces = Vec::new();
    let mut families = HashSet::new();
    let mut used = HashSet::new();
    if let Some(table) = doc.get("fonts") {
        for row in table.as_array().ok_or("invalid")? {
            let family = row["family"].as_str().ok_or("invalid")?;
            let face = crate::fonts::quick::find(family).ok_or("unsupported_font")?;
            if let Some(assets) = incoming {
                let id = row["path"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .ok_or("invalid")?;
                let mut matches = assets.iter().filter(|a| a["refId"] == id);
                let asset = matches.next().ok_or("invalid")?;
                if !used.insert(id)
                    || matches.next().is_some()
                    || asset["kind"] != "font"
                    || asset["builtinFontFamily"] != family
                {
                    return Err("invalid");
                }
            }
            if families.insert(face.family) {
                faces.push(face);
            }
        }
    }
    if incoming.is_some_and(|a| a.iter().filter(|v| v["kind"] == "font").count() != used.len()) {
        return Err("invalid");
    }
    // Older default and saved styles sometimes only recorded the family.
    for (table, field) in [("items", "content"), ("lanes", "captions")] {
        for row in doc[table].as_object().into_iter().flat_map(|t| t.values()) {
            let Some(name) = row[field]["title"]["font_family"].as_str() else {
                continue;
            };
            let family = name.trim().trim_matches(['"', '\'']);
            if let Some(face) = crate::fonts::quick::find(family)
                && families.insert(face.family)
            {
                faces.push(face);
            }
        }
    }
    Ok(faces)
}

fn validate(v: &Value) -> bool {
    match v {
        Value::Object(o) => o.iter().all(|(k, v)| {
            !matches!(
                k.to_ascii_lowercase().as_str(),
                "cookies" | "cookie" | "authorization" | "localpath" | "token"
            ) && validate(v)
        }),
        Value::Array(a) => a.iter().all(validate),
        Value::String(t) => {
            !sync_meta::private_text(t)
                && !t.starts_with(['/', '\\'])
                && !t.contains(":\\")
                && !t.contains("://")
                && !t.contains("xsec_token=")
                && !t.contains("../")
        }
        _ => true,
    }
}
pub(super) fn run(cmd: &str, dirs: &AppDirs, s: &SyncReadSnapshot, a: &Value) -> Reply {
    if cmd == "project.handoff_commit" {
        return import(dirs, s, a);
    }
    let mut list = vec![];
    for item in host::list(&dirs.config) {
        let root = Path::new(&item.path);
        if !catalog::plain_path(root)
            || !catalog::plain_path(&root.join("project.concat"))
            || !catalog::plain_path(&root.join("concat.json"))
        {
            continue;
        }
        let Ok(Some(id)) = project_identity::read_persisted(root) else {
            continue;
        };
        if cmd == "project.list" {
            if validate(&json!(item.name)) {
                list.push(json!({"name":item.name,"projectId":id}))
            }
            continue;
        }
        if a["projectId"] != id {
            continue;
        }
        let (evidence, mut native) = host::read_native_pair_evidence(root)
            .map_err(|_| "busy")?
            .ok_or("missing")?;
        let bytes = fs::read(root.join("concat.json")).map_err(|_| "missing")?;
        if sha(&bytes) != evidence.manifest_sha256 {
            return Err("busy");
        }
        let manifest: Value = serde_json::from_slice(&bytes).map_err(|_| "invalid")?;
        let faces = project_fonts(&native, None)?;
        let mut assets = vec![];
        if let Some(table) = native.get_mut("media").and_then(Value::as_object_mut) {
            for (key, row) in table {
                let p = Path::new(row["path"].as_str().ok_or("invalid")?);
                let ext = p
                    .extension()
                    .and_then(|x| x.to_str())
                    .ok_or("invalid")?
                    .to_ascii_lowercase();
                if !catalog::project_asset(p, dirs)
                    || !matches!(
                        ext.as_str(),
                        "mp4"
                            | "webm"
                            | "m4a"
                            | "wav"
                            | "flac"
                            | "mp3"
                            | "aac"
                            | "jpg"
                            | "jpeg"
                            | "webp"
                            | "png"
                    )
                {
                    return Err("external_local_only");
                }
                let (bytes, time) = stamp(p)
                    .filter(|(n, _)| (1..=512 << 20).contains(n))
                    .ok_or("too_large")?;
                let d = match s
                    .assets
                    .iter()
                    .find(|(_, v)| v.path == p && v.stamp == time && v.bytes == bytes)
                {
                    Some((digest, _)) => digest.clone(),
                    None => {
                        // Project-only recordings are absent from the workbench index.
                        let digest = hash_file(p).map_err(|_| "missing")?;
                        if stamp(p) != Some((bytes, time)) {
                            return Err("busy");
                        }
                        s.project_assets.lock().map_err(|_| "busy")?.insert(
                            digest.clone(),
                            Asset {
                                path: p.into(),
                                bytes,
                                stamp: time,
                                preview: false,
                            },
                        );
                        digest
                    }
                };
                row["path"] = json!(key);
                assets.push(json!({"refId":key,"kind":"media","sha256":d,"ext":ext,"bytes":bytes}));
            }
        }
        if !faces.is_empty() {
            let mut fonts = vec![];
            for face in faces {
                let family = face.family;
                fonts.push(json!({"family":family, "path":family}));
                assets.push(json!({"refId":family,"kind":"font","builtinFontFamily":family}));
            }
            native["fonts"] = Value::Array(fonts);
        }
        let result = json!({"manifest":manifest,"nativeDoc":native,"assets":assets});
        if !validate(&result) {
            return Err("invalid");
        }
        return Ok(result);
    }
    if cmd == "project.list" {
        Ok(json!({"projects":list}))
    } else {
        Err("missing")
    }
}
struct Stage(PathBuf);
impl Drop for Stage {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
fn import(dirs: &AppDirs, s: &SyncReadSnapshot, a: &Value) -> Reply {
    let manifest = &a["manifest"];
    let mut native = a["nativeDoc"].clone();
    if manifest[MARKER] != 1
        || native["concat-project"] != 1
        || !host::is_settings_only(manifest)
        || !validate(a)
    {
        return Err("invalid");
    }
    let id = project_identity::from_document(manifest)
        .map_err(|_| "invalid")?
        .ok_or("invalid")?;
    if native[project_identity::FIELD] != id {
        return Err("invalid");
    }
    let raw = manifest["name"].as_str().ok_or("invalid")?.trim();
    if raw.is_empty()
        || raw.encode_utf16().count() > 120
        || raw.contains(['/', '\\', ':'])
        || raw.chars().any(char::is_control)
    {
        return Err("invalid");
    }
    let assets = a["assets"]
        .as_array()
        .filter(|a| a.len() <= 4096)
        .ok_or("invalid")?;
    let faces = project_fonts(&native, Some(assets))?;
    let mut missing = vec![];
    // IndexMut would insert null for absent tables, making a text-only
    // document require recovery before it can be copied.
    if let Some(table) = native.get_mut("media").and_then(Value::as_object_mut) {
        for (ref_id, entry) in table {
            if entry["path"] != *ref_id {
                return Err("invalid");
            }
            let desc = assets
                .iter()
                .find(|v| v["refId"] == *ref_id && v["kind"] != "font")
                .ok_or("invalid")?;
            match apply::lookup(dirs, s, desc) {
                Ok(p) => entry["path"] = json!(p),
                Err("missing") => missing.push(desc["sha256"].clone()),
                Err(e) => return Err(e),
            }
        }
    }
    if !missing.is_empty() {
        return Ok(json!({"missing":missing}));
    }
    if !faces.is_empty() {
        install_quick_fonts(dirs).map_err(|_| "storage")?;
        native["fonts"] = Value::Array(faces.into_iter().map(|face| {
            json!({"family":face.family, "path":dirs.config.join("fonts").join(face.file)})
        }).collect());
    }
    let root = dirs.data.join("Projects");
    fs::create_dir_all(&root).map_err(|_| "storage")?;
    if !catalog::plain_path(&root) {
        return Err("storage");
    }
    let temp = root.join(format!(".handoff-{}", uuid().map_err(|_| "storage")?));
    fs::create_dir(&temp).map_err(|_| "storage")?;
    let stage = Stage(temp);
    let input = stage.0.join("source");
    fs::create_dir(&input).map_err(|_| "storage")?;
    for (file, data) in [("concat.json", manifest), ("project.concat", &native)] {
        let mut f = fs::File::create_new(input.join(file)).map_err(|_| "storage")?;
        f.write_all(&serde_json::to_vec(data).map_err(|_| "invalid")?)
            .and_then(|_| f.sync_all())
            .map_err(|_| "storage")?;
    }
    let mut name = format!("{raw} (来自手机)");
    let mut dest = root.join(host::folder_name(&name));
    let mut n = 2;
    while dest.exists() {
        name = format!("{raw} (来自手机) {n}");
        dest = root.join(host::folder_name(&name));
        n += 1
    }
    let copy = host::duplicate(&input.to_string_lossy(), &name).map_err(|_| "invalid")?;
    let copy = Path::new(&copy.path);
    let new_id = project_identity::read_persisted(copy)
        .map_err(|_| "invalid")?
        .ok_or("invalid")?;
    if new_id == id
        || host::read_native_pair_evidence(copy)
            .map_err(|_| "invalid")?
            .is_none()
    {
        return Err("invalid");
    }
    fs::rename(copy, &dest).map_err(|_| "storage")?;
    let info = host::open(&dest.to_string_lossy()).map_err(|_| "invalid")?;
    let remembered = host::remember(&dirs.config, &info).is_ok();
    Ok(json!({"name":name,"projectId":new_id,"remembered":remembered,"missing":[]}))
}
#[test]
fn legacy_fonts_are_recovered_once_and_only_from_unambiguous_refs() {
    let doc = json!({
        "fonts":[{"family":"Smiley Sans","path":"old"},{"family":"Smiley Sans","path":"new"}],
        "items":{"c1":{"content":{"title":{"font_family":"BK Heavy"}}}},
        "lanes":{"t2":{"captions":{"title":{"font_family":"Ma Shan Zheng"}}}}
    });
    let desc = |id: &str| json!({"kind":"font","refId":id,"builtinFontFamily":"Smiley Sans"});
    let rows = project_fonts(&doc, Some(&[desc("old"), desc("new")])).unwrap();
    assert_eq!(
        rows.iter().map(|face| face.family).collect::<Vec<_>>(),
        ["Smiley Sans", "BK Heavy", "Ma Shan Zheng"]
    );
    assert!(project_fonts(&doc, Some(&[desc("old")])).is_err());
    assert!(project_fonts(&doc, Some(&[desc("old"), desc("old"), desc("new")])).is_err());
    let mut wrong = desc("new");
    wrong["builtinFontFamily"] = json!("BK Heavy");
    assert!(project_fonts(&doc, Some(&[desc("old"), wrong])).is_err());
}

#[test]
fn shared_fonts_round_trip_and_paint_in_preview_and_export() {
    use crate::fonts::quick::FACES;
    use std::sync::atomic::AtomicBool;

    let root = Stage(std::env::temp_dir().join(short_id("shared-fonts")));
    let dirs = AppDirs::under(&root.0);
    install_quick_fonts(&dirs).unwrap();
    let installed = concat_host::text_presets::installed_fonts(&dirs);
    let mut fonts = concat_text::Fonts::bundled();
    let titles = concat_host::Titles::new(&dirs);
    let s = SyncReadSnapshot::default();
    let id = "bkcat-project:0123456789abcdef0123456789abcdef";
    assert!(matches!(
        project_fonts(&json!({"fonts":[{"family":"../external.ttf"}]}), None),
        Err("unsupported_font")
    ));
    let mut samples = std::collections::HashSet::new();
    for face in FACES {
        let path = dirs.config.join("fonts").join(face.file);
        assert!(fs::read(&path).unwrap() == face.data, "{}", face.family);
        assert!(
            installed
                .iter()
                .any(|(family, file)| { family == face.family && Path::new(file) == path }),
            "missing from picker: {}",
            face.family
        );
        assert_eq!(crate::studio::font_label(face.family), face.label);
        assert!(fonts.add_file(&path));
        assert!(
            fonts.missing(face.family, 400, "大字报").is_empty(),
            "{}",
            face.family
        );

        let req = json!({
            "manifest":{"name":face.label,"concat":"0.2.15","video":{"width":640,"height":360,
                "rateNum":30,"rateDen":1},"bkCutNativeDocument":1,"bkCatProjectId":id},
            "nativeDoc":{"concat-project":1,"mint":{"0":7},"view":{"showing":"tl1","tabs":["tl1"]},
                "bkCatProjectId":id,"sequences":{"tl1":{"name":"Timeline 1",
                    "frame":{"width":640,"height":360,"rate":{"num":30,"den":1}}}},
                "lanes":{"t2":{"sequence":"tl1","order":"i"}},
                "items":{"c7":{"lane":"t2","start":0,"len":1058400000,
                    "content":{"title":{"content":"大字报","font_family":face.family}}}},
                "fonts":[{"family":face.family,"path":"font0"}]},
            "assets":[{"kind":"font","refId":"font0","builtinFontFamily":face.family}]
        });
        let reply = import(&dirs, &s, &req).unwrap();
        let out = run("project.manifest", &dirs, &s, &reply).unwrap();
        assert_eq!(out["nativeDoc"]["fonts"][0]["path"], face.family);
        assert_eq!(out["assets"][0]["builtinFontFamily"], face.family);
        let project = dirs
            .data
            .join("Projects")
            .join(host::folder_name(reply["name"].as_str().unwrap()));
        let bytes = fs::read(project.join("project.concat")).unwrap();
        let doc = concat_doc::file::read(&bytes).unwrap().document;
        assert_eq!(Path::new(&doc.fonts[0].path), path);
        let live = titles.clips_live(&doc, 640, 360);
        let export = titles
            .clips_for_export(&doc, 640, 360, &AtomicBool::new(false))
            .unwrap();
        assert_eq!((live.len(), export.len()), (1, 1));
        assert!(live[0].held.is_some());
        assert_eq!(live[0].block, export[0].block);
        let pixels = fs::read(&export[0].clip.path).unwrap();
        assert!(
            samples.insert(sha(&pixels)),
            "duplicate rendering for {}",
            face.family
        );
    }
}

#[test]
fn independent_native_handoff() {
    let root = std::env::temp_dir().join(short_id("handoff"));
    let dirs = AppDirs::under(&root);
    fs::create_dir_all(&dirs.config).unwrap();
    let id = "bkcat-project:0123456789abcdef0123456789abcdef";
    let mut req = json!({"manifest":{"name":"测试","concat":"0.2.15","video":{"width":1920,"height":1080,"rateNum":30,"rateDen":1},"bkCutNativeDocument":1,"bkCatProjectId":id},
 "nativeDoc":{"concat-project":1,"mint":{"0":7},"view":{"showing":"tl1","tabs":["tl1"]},"bkCatProjectId":id,
 "media":{"m6":{"path":"m6","name":"video.mp4","length":1058400000,"rate":{"num":10,"den":1},"size":{"width":32,"height":32},"video_codec":"h264"}},
 "sequences":{"tl1":{"name":"Timeline 1","frame":{"width":1920,"height":1080,"rate":{"num":30,"den":1}}}},
 "lanes":{"t2":{"sequence":"tl1","order":"i"}},"items":{"c7":{"lane":"t2","start":0,"len":1058400000,"content":{"media":{"media":"m6"}},"name":"video.mp4"}},
 "fonts":[{"family":"BK Heavy","path":"font1"}]},
 "assets":[{"kind":"font","refId":"font1","builtinFontFamily":"BK Heavy"}]});
    let bytes = include_bytes!("../../../../../concat-media/fixtures/dash/video.mp4");
    let digest = sha(bytes);
    req["assets"]
        .as_array_mut()
        .unwrap()
        .push(json!({"kind":"video","refId":"m6","sha256":digest,"bytes":bytes.len(),"ext":"mp4"}));
    let s = SyncReadSnapshot::default();
    assert_eq!(import(&dirs, &s, &req).unwrap()["missing"][0], digest);
    let blobs = dirs.data.join("bkcut-workbench/materials/blobs");
    fs::create_dir_all(&blobs).unwrap();
    fs::write(blobs.join(format!("{digest}.mp4")), bytes).unwrap();
    let a = import(&dirs, &s, &req).unwrap();
    let path = dirs
        .data
        .join("Projects")
        .join(host::folder_name(a["name"].as_str().unwrap()));
    let (before, doc) = host::read_native_pair_evidence(&path).unwrap().unwrap();
    assert!(
        doc["fonts"][0]["path"]
            .as_str()
            .unwrap()
            .contains("quick-v1-black.otf")
    );
    assert!(Path::new(doc["media"]["m6"]["path"].as_str().unwrap()).exists());
    let outbound = run("project.manifest", &dirs, &s, &a).unwrap();
    assert_eq!(outbound["nativeDoc"]["media"]["m6"]["path"], "m6");
    assert!(s.project_assets.lock().unwrap().contains_key(&digest));
    let b = import(&dirs, &s, &req).unwrap();
    assert_ne!(a["projectId"], id);
    assert_ne!(a["projectId"], b["projectId"]);
    assert_eq!(
        before,
        host::read_native_pair_evidence(&path).unwrap().unwrap().0
    );
    req["nativeDoc"]["media"]["m6"]["path"] = json!(r"C:\outside.exe");
    assert!(import(&dirs, &s, &req).is_err());
    fs::remove_dir_all(root).unwrap()
}
