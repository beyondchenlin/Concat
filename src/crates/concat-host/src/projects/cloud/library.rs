// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shared picker and transfer plan. No platform writes a workbench or copy
//! book on the network worker. Only verified additions return to its owner.
use super::*;
use std::collections::BTreeSet;
use std::io::{Read, Seek, SeekFrom};

const KINDS: [(&str, &str, &str); 3] = [
    ("c", "copies", "文案"),
    ("b", "bgm", "BGM"),
    ("m", "materials", "素材"),
];
pub(super) fn handles(k: &str) -> bool {
    ["full:", "library:", "upload:lib:", "download:lib:"]
        .iter()
        .any(|p| k.starts_with(p))
}
fn material_key(s: &str) -> bool {
    s.split_once('-').is_some_and(|(p, id)| {
        matches!(p, "DY" | "KS" | "XHS" | "IG" | "LOCAL")
            && (1..=180).contains(&id.len())
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    })
}
fn fields(row: &Value) -> Value {
    let mut out = json!({});
    for field in [
        "title",
        "author",
        "caption",
        "workId",
        "work_id",
        "publishTime",
        "description",
        "duration",
        "width",
        "height",
        "likes",
        "comments",
        "shares",
    ] {
        if let Some(v) = row[field].as_str().filter(|v| {
            v.len() <= 32768
                && !v.contains("://")
                && !v.contains(":\\")
                && !v.starts_with(['/', '\\'])
        }) {
            out[field] = json!(v);
        }
    }
    out
}
fn describe(path: &str) -> Result<Value> {
    let p = Path::new(path);
    if !plain(p) {
        return Err("文件缺失或通过链接引用".into());
    }
    let ext = local_extension(p)?;
    let size = fs::metadata(p).map_err(io)?.len();
    check_file(&ext, size)?;
    Ok(json!({"ext":ext,"bytes":size,"sha256":file_hash(p)?}))
}
// JSONObject writes integral doubles as 1, while earlier desktop builds
// wrote 1.0. Both spellings may already be in the immutable remote library.
fn audio_ids(body: &Value) -> BTreeSet<String> {
    let mut forms = vec![body.clone()];
    for field in ["volume", "fade"] {
        if let Some(n) = body[field].as_f64().filter(|v| v.fract() == 0.0) {
            for mut item in forms.clone() {
                item[field] = if item[field].is_f64() {
                    json!(n as i64)
                } else {
                    json!(n)
                };
                forms.push(item);
            }
        }
    }
    forms
        .into_iter()
        .map(|mut item| {
            item.sort_all_objects();
            digest(item.to_string().as_bytes())
        })
        .collect()
}

#[test]
fn music_ids_match_both_integral_volume_and_fade_encodings() {
    let old = json!({"volume":1.0,"fade":0.0,"name":"曲目"});
    let new = json!({"volume":1,"fade":0,"name":"曲目"});
    assert_eq!(audio_ids(&old), audio_ids(&new));
    assert_eq!(audio_ids(&old).len(), 4);
    assert_ne!(
        audio_ids(&old),
        audio_ids(&json!({"volume":0.5,"fade":0,"name":"曲目"}))
    );
}

fn local(kind: &str, v: &Value, originals: bool) -> Result<Value> {
    let mut files = json!({});
    let mut body = match kind {
        "c" => {
            json!({"text":string(&v["text"])?,"group":string(&v["group"])?,"episode":v["episode"].as_u64().ok_or(BAD)?})
        }
        "b" => {
            let path = string(&v["path"])?;
            let f = describe(path)?;
            if !matches!(
                f["ext"].as_str(),
                Some("m4a" | "wav" | "aac" | "mp3" | "flac")
            ) {
                return Err("音乐格式不支持".into());
            }
            files[string(&f["sha256"])?] = json!(path);
            json!({"name":string(&v["name"])?,"ext":f["ext"],"size":f["bytes"],"sha":f["sha256"],
                "favorite":v["favorite"],"volume":v["volume"],"fade":v["fade"]})
        }
        "m" => {
            let id = string(&v["key"])?;
            if !material_key(id) {
                return Err(BAD.into());
            }
            let mut assets = vec![];
            if originals {
                let paths = v["files"].as_array().ok_or(BAD)?;
                let mut missing = 0;
                for path in paths {
                    if !Path::new(string(path)?).try_exists().map_err(io)? {
                        missing += 1;
                        continue;
                    }
                    let f = describe(string(path)?)?;
                    if !matches!(
                        f["ext"].as_str(),
                        Some("jpg" | "jpeg" | "png" | "webp" | "webm" | "mp4")
                    ) {
                        return Err("素材格式不支持".into());
                    }
                    files[string(&f["sha256"])?] = path.clone();
                    assets.push(json!({"role":"media","kind":"media","refId":format!("part-{}",assets.len()),
                        "ext":f["ext"],"bytes":f["bytes"],"sha256":f["sha256"]}));
                }
                if missing > 0 && missing != paths.len() {
                    return Err("图集部分缺失，请单独核对".into());
                }
            }
            json!({"key":id,"fields":fields(&v["fields"]),"assets":assets})
        }
        _ => return Err(BAD.into()),
    };
    if kind == "b" {
        for k in ["volume", "fade"] {
            if let Some(n) = body[k].as_f64().filter(|v| v.fract() == 0.0) {
                body[k] = json!(n as i64);
            }
        }
    }
    let id = if kind == "m" {
        string(&body["key"])?.to_owned()
    } else {
        body.sort_all_objects();
        digest(body.to_string().as_bytes())
    };
    let name = match kind {
        "c" => body["text"].as_str(),
        "b" => body["name"].as_str(),
        _ => body["fields"]["title"].as_str(),
    }
    .unwrap_or(&id);
    let size = if kind == "m" {
        body["assets"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|f| f["bytes"].as_u64())
            .sum::<u64>()
    } else {
        body["size"]
            .as_u64()
            .unwrap_or(body.to_string().len() as u64)
    };
    Ok(
        json!({"id":id,"name":name.chars().take(60).collect::<String>(),"size":size,"body":body,"files":files}),
    )
}

fn upload(c: &Client, kind: &str, base: &str, row: &Value) -> Result<()> {
    let item = &row["body"];
    if kind == "c" {
        c.post(&format!("{base}/save"), item)?;
        return Ok(());
    }
    let id = string(&row["id"])?;
    let (prefix, finish, data) = if kind == "b" {
        (base.to_owned(), "save", item.clone())
    } else {
        (
            format!("{base}/{id}"),
            "commit",
            json!({"base":row["base"].as_u64().unwrap_or(0),
                "baseTag":row["baseTag"].as_str().unwrap_or(""),"snapshot":item}),
        )
    };
    let plan = c.post(&format!("{prefix}/prepare"), &data)?;
    if plan["existing"] == true || plan["unchanged"] == true {
        return Ok(());
    }
    for missing in plan["missing"].as_array().ok_or(BAD)? {
        let sha = string(&missing["sha256"])?;
        let path = Path::new(string(&row["files"][sha])?);
        if !plain(path) || file_hash(path)? != sha {
            return Err("文件已变化，重新预览".into());
        }
        let mut file = fs::File::open(path).map_err(io)?;
        let mut pos = missing["offset"].as_u64().ok_or(BAD)?;
        let size = file.metadata().map_err(io)?.len();
        if pos >= size || pos % http::CHUNK != 0 {
            return Err(BAD.into());
        }
        file.seek(SeekFrom::Start(pos)).map_err(io)?;
        while pos < size {
            let mut buf = vec![0; (size - pos).min(http::CHUNK) as usize];
            file.read_exact(&mut buf).map_err(io)?;
            let path = if kind == "b" { "audio" } else { "uploads" };
            let answer = c.put(&format!("{prefix}/{path}/{sha}"), pos, &buf)?;
            pos += buf.len() as u64;
            if answer["offset"] != pos {
                return Err(BAD.into());
            }
        }
    }
    c.post(&format!("{prefix}/{finish}"), &data)?;
    Ok(())
}
fn download(
    c: &Client,
    dir: &Path,
    kind: &str,
    base: &str,
    row: &Value,
    originals: bool,
) -> Result<Value> {
    let id = string(&row["id"])?;
    let mut data;
    let mut files = Vec::new();
    if kind == "m" {
        let rev = row["revision"].as_u64().ok_or(BAD)?;
        let tag = string(&row["tag"])?;
        if !hex(tag, 64) {
            return Err(BAD.into());
        }
        let url = format!("{base}/{id}/versions/{rev}");
        let snap = c.matching(&url, tag)?;
        if snap["key"] != id {
            return Err(BAD.into());
        }
        data = json!({"key":id,"fields":fields(&snap["fields"])});
        if originals {
            let assets = snap["assets"].as_array().ok_or(BAD)?;
            if assets.len() > 256 {
                return Err(BAD.into());
            }
            let mut remaining = row["size"].as_u64().ok_or(BAD)?;
            for f in assets.iter().filter(|a| a["role"] == "media") {
                remaining = remaining
                    .checked_sub(f["bytes"].as_u64().ok_or(BAD)?)
                    .ok_or(BAD)?;
                files.push(c.fetch_path(dir, &format!("{url}/files"), Some(tag), f)?);
            }
            if remaining != 0 {
                return Err(BAD.into());
            }
        }
    } else {
        data = c.get(&format!("{base}/{id}"))?;
        data.sort_all_objects();
        if digest(data.to_string().as_bytes()) != id {
            return Err("条目标识已变化".into());
        }
        if kind == "b" {
            if row["size"] != data["size"]
                || !matches!(
                    data["ext"].as_str(),
                    Some("mp3" | "m4a" | "wav" | "aac" | "flac")
                )
            {
                return Err(BAD.into());
            }
            files.push(c.fetch_path(
                dir,
                &format!("{base}/audio"),
                None,
                &json!({"sha256":data["sha"],"ext":data["ext"],"bytes":data["size"]}),
            )?);
        }
    }
    Ok(json!({"kind":kind,"id":id,"data":data,"files":files,
        "supplement":row["supplement"]==true}))
}
pub(super) fn run(
    dirs: &AppDirs,
    q: &Value,
    fonts: &Fonts,
    allowed: &dyn Fn() -> bool,
    key: &str,
) -> Result<Value> {
    let parts = key.split(':').collect::<Vec<_>>();
    let (flags, mode, only) = match parts.as_slice() {
        ["library", k] => (*k, "list", None),
        ["full", flags, d @ ("upload" | "download" | "both")] => (*flags, *d, None),
        [d @ ("upload" | "download"), "lib", k, id] => (*k, *d, Some(*id)),
        _ => return Err(BAD.into()),
    };
    if flags.is_empty()
        || !flags.chars().all(|c| "pcbmo".contains(c))
        || flags.contains('o') && !flags.contains('m')
    {
        return Err(BAD.into());
    }
    let originals = flags.contains('o');
    let c = Client::configured(q)?.guard(allowed);
    let index = c.get("")?;
    if index["canCreate"] != true {
        return Err("仅本人设备可操作私人库".into());
    }
    let mut ops = vec![];
    let mut choices = vec![];
    let mut summary = vec![];
    let mut up = 0u64;
    let mut down = 0u64;
    let mut same = 0;
    for (kind, route, label) in KINDS {
        if !flags.contains(kind) {
            continue;
        }
        let base = format!("/library/{route}");
        let remote = c.get(&base).map_err(|e| format!("{label} · {e}"))?;
        let remote = remote["items"].as_array().ok_or(BAD)?;
        let mut seen = BTreeSet::new();
        for r in remote {
            let id = string(&r["id"])?;
            if !(if kind == "m" {
                material_key(id)
            } else {
                hex(id, 64)
            }) || !seen.insert(id)
            {
                return Err(BAD.into());
            }
        }
        let mut local_ids = BTreeSet::new();
        if kind == "m"
            && let Some(blocked) = q["inventory"]["blockedMaterials"].as_array()
        {
            local_ids.extend(blocked.iter().filter_map(Value::as_str).map(str::to_owned));
            if !local_ids.is_empty() {
                summary.push(format!(
                    "素材 · 跳过回收站、正在传输或原片不完整的条目 {} 项",
                    local_ids.len()
                ));
            }
        }
        if kind == "c"
            && let Some(pending) = q["inventory"]["pending"].as_array()
        {
            local_ids.extend(
                pending
                    .iter()
                    .filter_map(Value::as_str)
                    .filter(|v| hex(v, 64))
                    .map(str::to_owned),
            );
        }
        let mut queue = vec![];
        let mut restored = BTreeSet::new();
        for v in q["inventory"][kind]
            .as_array()
            .ok_or("无法读取所选本机库")?
        {
            match local(kind, v, originals) {
                Ok(mut row) => {
                    let id = string(&row["id"])?;
                    // Changed playback preferences are a new upload. The
                    // original version is still present if its bytes match.
                    if kind == "b"
                        && let Some(source) =
                            v["trackId"].as_str().and_then(|s| s.strip_prefix("cloud-"))
                        && remote
                            .iter()
                            .any(|r| r["id"] == source && r["sha"] == row["body"]["sha"])
                    {
                        restored.insert(source);
                    }
                    if !local_ids.insert(id.to_owned()) {
                        continue;
                    }
                    let mut known = seen.contains(id);
                    if kind == "b" {
                        let aliases = audio_ids(&row["body"]);
                        known |= aliases.iter().any(|v| seen.contains(v.as_str()));
                        local_ids.extend(aliases);
                    }
                    if known {
                        if kind == "m" && originals {
                            let existing = remote.iter().find(|r| r["id"] == id).ok_or(BAD)?;
                            let has_local = row["size"].as_u64().ok_or(BAD)? > 0;
                            let has_remote = existing["size"].as_u64().ok_or(BAD)? > 0;
                            if has_local && !has_remote && mode != "download" {
                                // Supplement only the missing bytes. Omitted
                                // fields are preserved by the relay.
                                row["base"] = existing["revision"].clone();
                                row["baseTag"] = existing["tag"].clone();
                                row["body"]["fields"] = json!({});
                                row["supplement"] = json!(true);
                                queue.push((true, row));
                                continue;
                            }
                            if !has_local && has_remote && mode != "upload" {
                                let mut extra = existing.clone();
                                extra["supplement"] = json!(true);
                                queue.push((false, extra));
                                continue;
                            }
                        }
                        same += 1;
                        continue;
                    }
                    if mode != "download" {
                        queue.push((true, row));
                    }
                }
                Err(e) => {
                    if kind == "m"
                        && let Some(k) = v["key"].as_str()
                    {
                        local_ids.insert(k.to_owned());
                    }
                    summary.push(format!("{label} · 跳过 {e}"));
                }
            }
        }
        if mode != "upload" {
            for r in remote {
                let id = string(&r["id"])?;
                if !local_ids.contains(id) && !restored.contains(id) {
                    queue.push((false, r.clone()));
                }
            }
        }
        for (send, row) in queue {
            let id = string(&row["id"])?;
            if only.is_some_and(|v| v != id) {
                continue;
            }
            let name = string(&row["name"])?.chars().take(60).collect::<String>();
            let size = if kind == "m" && !originals {
                0
            } else {
                row["size"].as_u64().ok_or(BAD)?
            };
            let side = if send { "上传" } else { "下载" };
            if mode == "list" {
                let scope = if kind == "m" && originals { "mo" } else { kind };
                choices.push(json!({"key":format!("lib:{scope}:{id}"),"label":format!("{label} · {name}"),"canUpload":send,"canDownload":!send}));
            } else {
                if send {
                    up = up.saturating_add(size);
                } else {
                    down = down.saturating_add(size);
                }
                let note = if row["supplement"] == true {
                    " · 仅补原片"
                } else {
                    ""
                };
                summary.push(format!("{side} · {label} · {name}{note}"));
                ops.push(json!([send, kind, base, row]));
            }
        }
    }
    if mode == "list" {
        let hint = match flags {
            "mo" => "视频含可用原片，确认前请核对大小。",
            "m" => "视频仅传资料。需要原片时请切换到「含原片」。",
            _ => "",
        };
        return Ok(
            json!({"rows":choices,"canCreate":true,"message":format!("只列待补齐的条目，双方已有 {same} 项。{hint}")}),
        );
    }
    let mut project = q.clone();
    project["key"] = json!(format!("batch:{mode}"));
    project["confirm"] = json!("");
    let stamp = |p: &Value| {
        digest(
            json!([
                key,
                q["url"],
                digest(string(&q["token"]).unwrap_or("").as_bytes()),
                index["server"],
                index["principal"],
                ops,
                p
            ])
            .to_string()
            .as_bytes(),
        )
    };
    let frozen = q["confirm"]
        .as_str()
        .and_then(|s| s.split_once('.'))
        .and_then(|(proof, raw)| {
            let p: Value = serde_json::from_str(raw).ok()?;
            (stamp(&p) == proof).then_some(p)
        });
    let plan = if let Some(p) = frozen {
        json!({"confirm":p})
    } else if flags.contains('p') {
        batch::run(dirs, &project, fonts, allowed, mode)?
    } else {
        json!({})
    };
    let hint = plan["message"].as_str().unwrap_or("");
    let proof = format!("{}.{}", stamp(&plan["confirm"]), plan["confirm"]);
    let count = ops.len();
    if q["confirm"] != proof {
        let origin = string(&q["url"])?;
        let mut out = json!({"message":format!("同步目标 {origin}\n{hint}\n私人库新增 {count} 项，双方已有 {same} 项跳过。上传约 {up} B，下载约 {down} B。素材原片{}，不含私人备注和学习稿。\n{}",if originals{"已选"}else{"未选"},summary.join("\n"))});
        if count > 0 || plan["confirm"].is_string() {
            out["confirm"] = json!(proof);
            out["fonts"] = plan["fonts"].clone();
        }
        return Ok(out);
    }
    let dir = dirs.data.join("cloud-sync/library");
    fs::create_dir_all(&dir).map_err(io)?;
    let mut results = vec![];
    if plan["confirm"].is_string() {
        project["confirm"] = plan["confirm"].clone();
        let result = batch::run(dirs, &project, fonts, allowed, mode)?;
        results.push(string(&result["message"])?.to_owned());
    }
    let mut imports = vec![];
    for op in ops {
        if !allowed() {
            results.push("网络变化，后续条目暂停".into());
            break;
        }
        let row = &op[3];
        let kind = string(&op[1])?;
        let base = string(&op[2])?;
        let result = if op[0] == true {
            upload(&c, kind, base, row).map(|_| "已上传")
        } else {
            download(&c, &dir, kind, base, row, originals).map(|v| {
                imports.push(v);
                "已校验，待导入"
            })
        };
        let stop = result
            .as_ref()
            .is_err_and(|e| e.contains("撤销") || e.contains("网络"));
        results.push(format!(
            "{} · {}",
            string(&row["name"])?,
            result.as_ref().map(|v| *v).unwrap_or("失败")
        ));
        if let Err(e) = result.as_ref() {
            results.push(e.clone());
        }
        if stop {
            break;
        }
    }
    Ok(json!({"imports":imports,"message":results.join("\n")}))
}
