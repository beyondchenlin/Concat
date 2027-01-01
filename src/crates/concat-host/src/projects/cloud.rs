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

mod http;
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
    p.is_file()
        && p.ancestors()
            .all(|p| fs::symlink_metadata(p).is_ok_and(|m| !project_identity::redirected(&m)))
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

fn recent(dirs: &AppDirs) -> BTreeMap<String, super::ProjectInfo> {
    super::list(&dirs.config)
        .into_iter()
        .filter_map(|p| {
            let root = Path::new(&p.path);
            if !root.join("project.concat").is_file() {
                return None;
            }
            let id = project_identity::read_persisted(root).ok()??;
            Some((id, p))
        })
        .collect()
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
        choices.push(json!({"key":id,"label":format!("{status} · {name} · v{rev} · {author}")}));
    }
    if create {
        for (id, info) in local {
            if state.values().any(|b| &b.local == id && b.rev > 0) {
                continue;
            }
            choices.push(json!({"key":id,"label":format!("发布 · {}",info.name)}));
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
    let url = string(&request["url"])?.trim().trim_end_matches('/');
    let client = Client::new(url, string(&request["token"])?)?.guard(allowed);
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
    let local = recent(dirs);
    let remote = index["projects"].as_array().ok_or(BAD)?;
    let create = index["canCreate"] == true;
    let key = request["key"].as_str().unwrap_or("");
    let mut reply = json!({});
    if !key.is_empty() {
        let publishing = project_identity::valid(key);
        let mut b = if publishing {
            let info = local
                .get(key)
                .filter(|_| create)
                .ok_or("无法发布这个工程")?;
            if let Some(found) = state.values().find(|b| b.local == key) {
                found.clone()
            } else {
                let id = project_identity::new()?;
                Binding {
                    id: id[14..].to_string(),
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
                Binding::new_download(dirs, key)?
            }
        };
        let row = remote.iter().find(|p| p["id"] == b.id);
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
        let divergent = if b.rev == 0 || snap.is_none() {
            false
        } else if b.rev > head {
            true
        } else if b.rev == head && !b.tag.is_empty() && b.tag == tag {
            false
        } else if head > b.rev && changed {
            // Two edits already require conflict handling.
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
        if !state.contains_key(&b.id) {
            // Persist the random identity before the first network write.
            state.insert(b.id.clone(), b.clone());
            save(&file, &state)?;
        }
        let confirmation = request["confirm"].as_str().unwrap_or("");
        let proof = digest(
            json!([
                scope,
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
        if let Some(p) = incoming {
            let hash = pair::fingerprint(&p);
            if snap.as_ref().is_none_or(|s| s.hash != hash) {
                let name = string(&p["manifest"]["name"])?;
                let size = total(&p)?;
                let conflict = changed || divergent;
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
                        json!({"confirm":proof,"fonts":faces,"message":format!("{action}《{name}》第 {head} 版？素材共 {:.2} MiB，已存在的文件会复用。",size as f64/1048576.)}),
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
                    if recover {
                        state.insert(b.id.clone(), b.clone());
                        save(&file, &state)?;
                    }
                    pair::install(&b, prepared, snap.as_ref())?;
                }
            }
            b.rev = head;
            b.hash = hash;
            b.tag = tag.to_owned();
        } else if changed {
            let s = snap.as_ref().ok_or(BAD)?;
            if confirmation != proof {
                let size: u64 = s.files.values().map(|(_, n)| n).sum();
                return Ok(
                    json!({"confirm":proof,"message":format!("上传《{}》及全部引用素材？共 {} 个文件，{:.2} MiB。工程成员可以下载原片。{}",
                    string(&s.payload["manifest"]["name"])?,s.files.len(),size as f64/1048576.,
                    if s.paths.is_empty(){String::new()}else{format!("\n{}",s.paths.join("\n"))})}),
                );
            }
            (b.rev, b.tag) = client.publish(&b, s, tag)?;
            b.hash = s.hash.clone();
        } else {
            b.tag = tag.to_owned();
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
        return Ok(reply);
    }
    reply["rows"] = json!(list(&local, &state, remote, create)?);
    Ok(reply)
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
