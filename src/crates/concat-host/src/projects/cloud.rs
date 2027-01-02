// SPDX-License-Identifier: AGPL-3.0-or-later
//! Manual, closed-project sync. The desktop and Android UI pass in credentials for
//! one call only. Bindings live outside projects, so duplication stays independent.
use crate::{AppDirs, lock::ProjectLock, project_identity};
use http::Client;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
};

mod batch;
mod http;
mod library;
mod pair;

type Result<T> = std::result::Result<T, String>;
type Fonts = BTreeMap<String, PathBuf>;
const LIMIT: u64 = 7 << 20;
const BAD: &str = "工程或同步响应无效，已停止";
fn string(v: &Value) -> Result<&str> {
    v.as_str().ok_or(BAD.into())
}
fn hex(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}
fn parse(data: &[u8]) -> Result<Value> {
    if data.len() as u64 > LIMIT {
        return Err("工程描述过大".into());
    }
    serde_json::from_slice(data).map_err(|_| BAD.into())
}
fn digest(data: &[u8]) -> String {
    format!("{:x}", Sha256::digest(data))
}
fn io(_: std::io::Error) -> String {
    "读写中断，请检查空间、文件权限和网络后重试".into()
}
fn plain(p: &Path) -> bool {
    if !p.is_file()
        || p.components()
            .any(|part| part == std::path::Component::ParentDir)
    {
        return false;
    }
    // Android owns the aliases above Context.filesDir. Only trust the exact
    // private directory supplied by the application after verifying its identity.
    // Check every component from the file through that directory, inclusive.
    #[cfg(target_os = "android")]
    let private = std::env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .filter(|root| p.starts_with(root))
        .filter(|root| {
            matches!((AppDirs::android_base(), fs::canonicalize(root)),
                (Ok(base), Ok(real)) if base.data.parent() == Some(real.as_path()))
        });
    for path in p.ancestors() {
        if !fs::symlink_metadata(path).is_ok_and(|m| !project_identity::redirected(&m)) {
            return false;
        }
        #[cfg(target_os = "android")]
        if private.as_deref() == Some(path) {
            break;
        }
    }
    true
}

/// Android stores downloaded album pages as pN.img. Resolve that local alias
/// before building a snapshot, keeping the wire formats and size limits strict.
fn local_extension(path: &Path) -> Result<String> {
    use std::io::Read;
    let ext = path
        .extension()
        .and_then(|v| v.to_str())
        .ok_or(BAD)?
        .to_ascii_lowercase();
    if ext != "img" {
        return Ok(ext);
    }
    let mut header = [0; 12];
    fs::File::open(path)
        .and_then(|mut file| file.read_exact(&mut header))
        .map_err(io)?;
    if header.starts_with(b"\xff\xd8\xff") {
        Ok("jpg".into())
    } else if header.starts_with(b"\x89PNG\r\n\x1a\n") {
        Ok("png".into())
    } else if header.starts_with(b"RIFF") && &header[8..] == b"WEBP" {
        Ok("webp".into())
    } else {
        Err("素材图片格式不支持".into())
    }
}

fn check_file(ext: &str, n: u64) -> Result<()> {
    let max = match ext {
        "jpg" | "jpeg" | "webp" | "png" => 48,
        "mp4" | "webm" | "m4a" | "mp3" | "wav" | "aac" | "flac" => 512,
        _ => return Err("工程含不支持的素材格式".into()),
    };
    if n == 0 || n > max << 20 {
        return Err(format!("素材为空或超过 {max} MiB"));
    }
    Ok(())
}
fn file_hash(p: &Path) -> Result<String> {
    let mut h = Sha256::new();
    std::io::copy(&mut fs::File::open(p).map_err(io)?, &mut h).map_err(io)?;
    Ok(format!("{:x}", h.finalize()))
}

#[derive(Serialize, Deserialize, Clone)]
struct Binding {
    id: String,
    local: String,
    path: PathBuf,
    rev: u64,
    hash: String,
    #[serde(default)]
    tag: String,
}
impl Binding {
    fn new_download(dirs: &AppDirs, id: &str) -> Result<Self> {
        let local = project_identity::new()?;
        let path = dirs
            .data
            .join("Projects")
            .join(format!("cloud-{}", &local[14..]));
        Ok(Self {
            id: id.to_owned(),
            local,
            path,
            rev: 0,
            hash: String::new(),
            tag: String::new(),
        })
    }
    fn available(&self) -> bool {
        project_identity::read_persisted(&self.path)
            .ok()
            .flatten()
            .as_ref()
            == Some(&self.local)
            && self.path.join("project.concat").is_file()
    }
}
type Bindings = BTreeMap<String, Binding>;

fn save(path: &Path, state: &Bindings) -> Result<()> {
    let mut t = tempfile::NamedTempFile::new_in(path.parent().ok_or(BAD)?).map_err(io)?;
    serde_json::to_writer(&mut t, state).map_err(|_| BAD)?;
    t.as_file().sync_all().map_err(io)?;
    t.persist(path).map_err(|_| "无法记录同步进度")?;
    Ok(())
}

fn read(path: &Path) -> Result<Bindings> {
    match fs::read(path) {
        Ok(bytes) => {
            serde_json::from_slice(&bytes).map_err(|_| "同步记录损坏，停止以保护原稿".into())
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(BTreeMap::new()),
        Err(e) => Err(io(e)),
    }
}

// A fresh directory is published atomically, but the recent-projects list
// and the binding live elsewhere. Finish an interrupted publication before
// allowing a retry to allocate another directory for the same remote ID.
fn finish_receive(dirs: &AppDirs, file: &Path, state: &mut Bindings) -> Result<()> {
    let journal = file.with_extension("receiving");
    if !journal.try_exists().map_err(io)? {
        return Ok(());
    }
    let pending = read(&journal)?;
    if pending.len() != 1 {
        return Err(BAD.into());
    }
    let (id, binding) = pending.into_iter().next().ok_or(BAD)?;
    if id != binding.id
        || !hex(&id, 32)
        || !project_identity::valid(&binding.local)
        || binding.path
            != dirs
                .data
                .join("Projects")
                .join(format!("cloud-{}", &binding.local[14..]))
    {
        return Err(BAD.into());
    }
    if binding.path.try_exists().map_err(io)? {
        if !binding.available() {
            return Err("上次下载目录的工程身份不匹配，请核对目录后重试".into());
        }
        let info = super::open(binding.path.to_str().ok_or(BAD)?)?;
        super::remember(&dirs.config, &info)?;
        state.insert(id, binding);
        save(file, state)?;
    }
    fs::remove_file(journal).map_err(io)
}

fn recent(dirs: &AppDirs) -> Result<BTreeMap<String, super::ProjectInfo>> {
    let mut projects = BTreeMap::new();
    for p in super::list(&dirs.config) {
        let root = Path::new(&p.path);
        if root.join("project.concat").is_file()
            && let Ok(Some(id)) = project_identity::read_persisted(root)
            && projects.insert(id, p).is_some()
        {
            return Err("发现重复的工程身份，请用应用内复制功能分离工程后重试".into());
        }
    }
    Ok(projects)
}

fn list(
    local: &BTreeMap<String, super::ProjectInfo>,
    state: &Bindings,
    remote: &[Value],
    create: bool,
) -> Result<Vec<Value>> {
    let mut choices = vec![];
    for p in remote {
        let id = string(&p["id"])?;
        if !hex(id, 32) {
            return Err(BAD.into());
        }
        let name = string(&p["name"])?;
        let rev = p["revision"].as_u64().ok_or(BAD)?;
        let author = string(&p["author"])?;
        let status = match state.get(id) {
            None => "下载",
            Some(b) if b.rev == 0 => "下载",
            Some(b) if !b.available() && !local.contains_key(&b.local) => "重新下载",
            Some(b) if b.rev < rev => "有更新",
            _ => "检查同步",
        };
        let binding = state.get(id);
        let path = binding.and_then(|b| {
            local
                .get(&b.local)
                .map(|p| p.path.clone())
                .or_else(|| b.available().then(|| b.path.to_string_lossy().into_owned()))
        });
        choices.push(
            json!({"key":id,"label":format!("{status} · {name} · v{rev} · {author}"),
            "localId":binding.map(|b| &b.local),"path":path,"revision":rev,
            "base":binding.map(|b| b.rev),"canUpload":path.is_some(),"canDownload":true}),
        );
    }
    if create {
        for (id, info) in local {
            if state
                .values()
                .any(|b| &b.local == id && (b.rev > 0 || remote.iter().any(|p| p["id"] == b.id)))
            {
                continue;
            }
            choices.push(json!({"key":id,"label":format!("仅本机 · {}",info.name),
                "localId":id,"path":info.path,"base":0,"revision":0,"canUpload":true,"canDownload":false}));
        }
    }
    Ok(choices)
}

/// A session-only request from a trusted native UI, never exposed as an agent tool.
/// Empty key lists available projects. A second call with a matching confirmation
/// is mandatory for every write, including a conflict copy.
pub fn run(
    dirs: &AppDirs,
    request: &Value,
    fonts: &BTreeMap<String, PathBuf>,
) -> std::result::Result<Value, String> {
    run_with_network_check(dirs, request, fonts, &|| true)
}

/// Recheck the device network policy before every HTTP exchange, including
/// each resumed block. This synchronous callback stays on the caller's thread.
pub fn run_with_network_check(
    dirs: &AppDirs,
    request: &Value,
    fonts: &BTreeMap<String, PathBuf>,
    allowed: &dyn Fn() -> bool,
) -> std::result::Result<Value, String> {
    if let Some(key) = request["key"].as_str()
        && library::handles(key)
    {
        return library::run(dirs, request, fonts, allowed, key);
    }
    if let Some(mode) = request["key"]
        .as_str()
        .and_then(|key| key.strip_prefix("batch:"))
    {
        return batch::run(dirs, request, fonts, allowed, mode);
    }
    let url = string(&request["url"])?.trim().trim_end_matches('/');
    let client = Client::configured(request)?.guard(allowed);
    let root = dirs.config.join("cloud-sync");
    fs::create_dir_all(&root).map_err(io)?;
    let _exclusive =
        ProjectLock::acquire(&root, "cloud-sync").map_err(|_| "已有同步任务，请稍后重试")?;
    let index = client.get("")?;
    let scope = digest(
        format!(
            "{}\n{}\n{}",
            url,
            string(&index["server"])?,
            string(&index["principal"])?
        )
        .as_bytes(),
    );
    let file = root.join(format!("{scope}.json"));
    let mut state = read(&file)?;
    finish_receive(dirs, &file, &mut state)?;
    let local = recent(dirs)?;
    let remote = index["projects"].as_array().ok_or(BAD)?;
    let create = index["canCreate"] == true;
    let mut seen = std::collections::BTreeSet::new();
    for (id, b) in &state {
        if b.id != *id
            || !seen.insert(&b.local)
            || b.available()
                && local
                    .get(&b.local)
                    .is_some_and(|p| Path::new(&p.path) != b.path)
        {
            return Err("工程绑定有冲突，请先核对本机工程目录".into());
        }
    }
    // Namespaced keys fail closed on older engines, which only accept raw IDs.
    let raw = request["key"].as_str().unwrap_or("");
    if let Some((decision @ ("approve" | "deny"), id)) = raw.split_once(':') {
        if !create || !hex(id, 32) || index["pendingDevice"]["request"] != id {
            return Err("设备申请已过期或未获授权，请重新核对".into());
        }
        let approve = decision == "approve";
        client.post("/pairing", &json!({"request":id,"approve":approve}))?;
        return Ok(
            json!({"message":if approve {"已批准新设备，请在新设备上检查连接"} else {"已拒绝配对"}}),
        );
    }
    let (direction, key) = match raw.split_once(':') {
        Some((d @ ("upload" | "download" | "both"), k)) if !k.is_empty() => (d, k),
        _ => ("auto", raw),
    };
    let confirmation = request["confirm"].as_str().unwrap_or("");
    let nonce = match confirmation.split_once('.') {
        Some((n, _)) if hex(n, 32) => n.to_owned(),
        _ => project_identity::new()?[14..].to_owned(),
    };
    let mut reply = json!({});
    if !key.is_empty() {
        let batch = request["batch"].as_str();
        if batch.is_some() && (!create || branch_mismatch(&index, request)) {
            return Err("批量任务的服务或账号已变化".into());
        }
        let publishing = project_identity::valid(key);
        let mut b = if publishing {
            let info = local.get(key).ok_or("无法发布这个工程")?;
            if let Some(found) = state.values().find(|b| b.local == key) {
                found.clone()
            } else {
                if !create || direction == "download" {
                    return Err("此工程尚未上传，请从云同步目录选择远端工程".into());
                }
                Binding {
                    id: nonce.clone(),
                    local: key.into(),
                    path: info.path.clone().into(),
                    rev: 0,
                    hash: String::new(),
                    tag: String::new(),
                }
            }
        } else {
            if !hex(key, 32) {
                return Err(BAD.into());
            }
            if let Some(found) = state.get(key) {
                found.clone()
            } else {
                if direction == "upload" {
                    return Err("本机尚未绑定此工程，请先下载".into());
                }
                let mut fresh = Binding::new_download(dirs, key)?;
                fresh.local = format!("bkcat-project:{nonce}");
                fresh.path = dirs.data.join("Projects").join(format!("cloud-{nonce}"));
                if fresh.path.try_exists().map_err(io)? || local.contains_key(&fresh.local) {
                    return Err("下载目录或身份已被占用，请重新选择".into());
                }
                fresh
            }
        };
        let row = remote.iter().find(|p| p["id"] == b.id);
        if publishing && !state.contains_key(&b.id) && row.is_some() {
            return Err("远端工程身份已占用，请刷新".into());
        }
        if row.is_none() && (!publishing || b.rev > 0) {
            return Err("云端工程不可用，已保留本机稿".into());
        }
        let head = match row {
            Some(p) => p["revision"].as_u64().filter(|n| *n > 0).ok_or(BAD)?,
            None => 0,
        };
        if !hex(&b.id, 32) || !project_identity::valid(&b.local) {
            return Err(BAD.into());
        }
        let tag = row.and_then(|r| r["revisionTag"].as_str()).unwrap_or("");
        if !tag.is_empty() && !hex(tag, 64) {
            return Err(BAD.into());
        }
        if !b.available()
            && let Some(info) = local.get(&b.local)
        {
            b.path = info.path.clone().into();
        }
        let existing = b.available();
        if let Some(mode) = batch {
            let first_download = mode == "download" && !state.contains_key(&b.id);
            if !first_download && (!existing || b.rev == 0) {
                return Err("不在可批量处理的已绑定工程中".into());
            }
        }
        if let Some(path) = request["localPath"].as_str().filter(|p| !p.is_empty())
            && (!existing || Path::new(path) != b.path)
        {
            return Err("卡片与工程绑定不一致，请刷新后重试".into());
        }
        if publishing && !existing {
            return Err("本机工程已移动，无法发布".into());
        }
        let lock = if existing {
            let guard =
                ProjectLock::acquire(&b.path, "cloud-sync").map_err(|_| "请先保存并关闭此工程")?;
            super::recover_native_save(&b.path)?;
            Some(guard)
        } else {
            None
        };
        let snap = if existing {
            pair::capture(&b.path, &b, fonts)?
        } else {
            None
        };
        if snap.is_none() && head == 0 {
            return Err("素材缺失，无法发布，请先找回原片".into());
        }
        let recover = snap.is_none() && (b.rev > 0 || b.path.try_exists().map_err(io)?);
        let changed = snap.as_ref().is_some_and(|s| s.hash != b.hash);
        let version = |rev| client.get(&format!("/{}/versions/{rev}", b.id));
        // After a database restore, even an identical revision counter can name
        // another edit. For old sidecars, compare the actual base snapshot once.
        let mut fetched = None;
        let divergent = if b.rev == 0 {
            false
        } else if b.rev > head {
            true
        } else if b.rev == head && !b.tag.is_empty() && b.tag == tag {
            false
        } else if direction == "auto" && head > b.rev && changed {
            // Preserve the legacy conflict flow. Explicit directions always
            // verify the base, even if both sides have diverged locally.
            false
        } else {
            let prior = version(b.rev)?;
            let mismatch = pair::fingerprint(&prior) != b.hash;
            if b.rev == head {
                fetched = Some(prior);
            }
            mismatch
        };
        let download = head > 0 && (snap.is_none() || head != b.rev || divergent);
        let incoming = if download {
            Some(match fetched {
                Some(p) => p,
                None => version(head)?,
            })
        } else {
            None
        };
        if direction != "auto" && divergent {
            return Err("远端历史已变化，已停止传输并保留本机稿。请核对历史版本".into());
        }
        if direction == "download" && !download && changed {
            return Err(format!(
                "本机有未上传的修改，远端仍是 v{head}。已保留本机稿，未传输"
            ));
        }
        let estimate = if changed && !download && index["estimate"] == true {
            let s = snap.as_ref().ok_or(BAD)?;
            let plan = client.post(
                &format!("/{}/estimate", b.id),
                &json!({"base":b.rev,"baseTag":tag,"assets":s.payload["assets"]}),
            )?;
            Some(plan["mediaBytes"].as_u64().ok_or(BAD)?)
        } else {
            None
        };
        let proof = digest(
            json!([
                scope,
                nonce,
                digest(string(&request["token"])?.as_bytes()),
                estimate,
                batch,
                b.id,
                b.local,
                b.path,
                b.rev,
                b.hash,
                head,
                tag,
                recover,
                request["key"],
                snap.as_ref().map(|s| (&s.hash, &s.paths)),
                incoming.as_ref().map(|p| digest(p.to_string().as_bytes()))
            ])
            .to_string()
            .as_bytes(),
        );
        let proof = format!("{nonce}.{proof}");
        if let Some(p) = incoming {
            let hash = pair::fingerprint(&p);
            if snap.as_ref().is_none_or(|s| s.hash != hash) {
                if direction == "upload" {
                    return Err(if recover {
                        "本机原片缺失，请先修复或选择下载恢复".into()
                    } else if changed {
                        format!(
                            "两端都改过，远端已到 v{head}。请先复制本机工程另发，或选择下载并保留本机副本"
                        )
                    } else {
                        format!("远端已有 v{head}，上传已停止。请选择下载查看新版")
                    });
                }
                let name = string(&p["manifest"]["name"])?;
                let size = total(&p)?;
                let conflict = changed || divergent;
                if batch.is_some() && (conflict || recover) {
                    return Err("需要单独确认冲突或恢复，批量任务已跳过".into());
                }
                if confirmation != proof {
                    let action = if recover {
                        "原目录或素材不可用。保留原位置的文件，改用新目录重新下载并绑定"
                    } else if divergent {
                        "云端历史已变化。先另存本机副本，再取回云端"
                    } else if conflict {
                        "双方都有修改。先另存本机副本，再取回云端"
                    } else {
                        "取回云端"
                    };
                    let faces: Vec<_> = p["nativeDoc"]["fonts"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .filter_map(|f| f["family"].as_str())
                        .collect();
                    return Ok(
                        json!({"confirm":proof,"fonts":faces,"action":"download","conflict":conflict,"recover":recover,
                            "message":format!("{url} → 本机\n{action}《{name}》第 {head} 版？来自 {}。素材共 {:.2} MiB，已存在的文件会复用。{}",
                            row.and_then(|r|r["author"].as_str()).unwrap_or("远端"),size as f64/1048576.,
                            if conflict {"副本可能共用原片，请勿清理。"} else {""})}),
                    );
                }
                if recover {
                    b = Binding::new_download(dirs, &b.id)?;
                }
                // Finish validation and downloads before duplicating a local draft.
                let prepared = pair::prepare_restore(
                    &client,
                    &dirs.data.join("cloud-sync/media"),
                    &b,
                    head,
                    &p,
                    fonts,
                    snap.as_ref(),
                )?;
                let current = client.get("")?;
                if current["server"] != index["server"]
                    || current["principal"] != index["principal"]
                    || !current["projects"]
                        .as_array()
                        .ok_or(BAD)?
                        .iter()
                        .any(|r| Some(r) == row)
                {
                    return Err("下载期间远端版本发生变化，请重新核对".into());
                }
                if snap.is_none() {
                    if b.path.try_exists().map_err(io)? {
                        return Err("下载目录已被占用，请重新核对".into());
                    }
                    let mut pending = b.clone();
                    pending.rev = head;
                    pending.hash = hash.clone();
                    pending.tag = tag.to_owned();
                    save(
                        &file.with_extension("receiving"),
                        &Bindings::from([(b.id.clone(), pending)]),
                    )?;
                }
                if conflict {
                    drop(lock);
                    let backup = format!("本机冲突副本 {}", &project_identity::new()?[14..24]);
                    let copy = super::duplicate(b.path.to_str().ok_or(BAD)?, &backup)?;
                    super::remember(&dirs.config, &copy)?;
                    let _guard = ProjectLock::acquire(&b.path, "cloud-sync")
                        .map_err(|_| "工程已打开，停止更新")?;
                    let current =
                        pair::capture(&b.path, &b, fonts)?.ok_or("本机素材已变化，停止更新")?;
                    let original = snap.as_ref().ok_or(BAD)?;
                    if current.hash != original.hash || current.paths != original.paths {
                        return Err("本机内容已变化，停止更新".into());
                    }
                    pair::install(&b, prepared, Some(original))?;
                    reply["copy"] = json!(backup);
                } else {
                    pair::install(&b, prepared, snap.as_ref())?;
                }
            }
            if batch.is_some() && confirmation != proof {
                let name = string(&p["manifest"]["name"])?;
                return Ok(json!({"confirm":proof, "action":"baseline",
                    "message":format!("《{name}》内容相同，仅将同步基准更新至 v{head}。")}));
            }
            b.rev = head;
            b.hash = hash;
            b.tag = tag.to_owned();
        } else if changed {
            let s = snap.as_ref().ok_or(BAD)?;
            if confirmation != proof {
                let size: u64 = s.files.values().map(|(_, n)| n).sum();
                let transfer = estimate
                    .map(|n| format!("预计新增素材 {n} 字节"))
                    .unwrap_or_else(|| "新增传输量未知，按总量预留".into());
                return Ok(
                    json!({"confirm":proof,"action":"upload","mediaBytes":estimate,"message":format!("本机 → {url}\nv{head} → v{} · 上传《{}》及全部引用素材？共 {} 个文件，{:.2} MiB。{transfer}。包括工程外及未上时间线的原片，工程成员可以下载。{}",head+1,
                    string(&s.payload["manifest"]["name"])?,s.files.len(),size as f64/1048576.,
                    if s.paths.is_empty(){String::new()}else{format!("\n{}",s.paths.join("\n"))})}),
                );
            }
            if !state.contains_key(&b.id) {
                // Reserve a stable ID for retries only after the user approves.
                state.insert(b.id.clone(), b.clone());
                save(&file, &state)?;
            }
            (b.rev, b.tag) = client.publish(&b, s, tag)?;
            b.hash = s.hash.clone();
        } else {
            b.tag = tag.to_owned();
        }
        if batch.is_some() && confirmation.is_empty() {
            return Ok(json!({"message":"内容相同，跳过"}));
        }
        let info = super::open(b.path.to_str().ok_or(BAD)?)?;
        super::remember(&dirs.config, &info)?;
        reply["message"] = json!(format!(
            "已同步《{}》第 {} 版{}",
            info.name,
            b.rev,
            reply["copy"]
                .as_str()
                .map(|n| format!(" · 已保留 {n}"))
                .unwrap_or_default()
        ));
        state.insert(b.id.clone(), b);
        save(&file, &state)?;
        let journal = file.with_extension("receiving");
        if journal.try_exists().map_err(io)? {
            fs::remove_file(journal).map_err(io)?;
        }
        return Ok(reply);
    }
    reply["rows"] = json!(list(&local, &state, remote, create)?);
    reply["explicitDirection"] = json!(true);
    reply["server"] = index["server"].clone();
    reply["principal"] = index["principal"].clone();
    reply["canCreate"] = json!(create);
    if create && index["pendingDevice"].is_object() {
        reply["pendingDevice"] = index["pendingDevice"].clone();
    }
    Ok(reply)
}

fn branch_mismatch(index: &Value, request: &Value) -> bool {
    index["server"] != request["server"] || index["principal"] != request["principal"]
}

fn total(p: &Value) -> Result<u64> {
    let mut files = BTreeMap::new();
    for r in p["assets"]
        .as_array()
        .filter(|a| a.len() <= 4096)
        .ok_or(BAD)?
    {
        if r["kind"] == "font" {
            continue;
        }
        let n = r["bytes"].as_u64().ok_or(BAD)?;
        check_file(string(&r["ext"])?, n)?;
        files.insert(string(&r["sha256"])?, n);
    }
    Ok(files.values().sum())
}

#[cfg(test)]
mod tests;
