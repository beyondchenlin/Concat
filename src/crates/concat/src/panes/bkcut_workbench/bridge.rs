// SPDX-License-Identifier: AGPL-3.0-or-later
//! Local single-writer bridge. The IPC worker never borrows a Slint object.
use super::*;
mod apply;
mod projects;
use serde_json::{Value, json};
use std::{
    io,
    sync::{Mutex, OnceLock, RwLock, mpsc},
    time::{Duration, Instant},
};
use sync_meta::{Meta, sha, uuid};
#[cfg(target_os = "windows")]
const FRAME: u64 = 8 << 20;
type Reply = Result<Value, &'static str>;
#[cfg(target_os = "windows")]
mod pipe;
#[cfg(target_os = "windows")]
static KEY: OnceLock<(String, String)> = OnceLock::new();
#[cfg(target_os = "windows")]
pub(crate) fn credentials() -> Option<&'static (String, String)> {
    KEY.get()
}

#[derive(Clone)]
struct Asset {
    path: PathBuf,
    bytes: u64,
    stamp: u128,
    preview: bool,
}
fn stamp(path: &Path) -> Option<(u64, u128)> {
    let m = path.metadata().ok()?;
    Some((
        m.len(),
        m.modified()
            .ok()?
            .duration_since(UNIX_EPOCH)
            .ok()?
            .as_nanos(),
    ))
}
fn hash_file(path: &Path) -> io::Result<String> {
    use sha2::{Digest, Sha256};
    let mut file = fs::File::open(path)?;
    let mut h = Sha256::new();
    io::copy(&mut file, &mut h)?;
    Ok(format!("{:x}", h.finalize()))
}
#[derive(Default)]
struct SyncReadSnapshot {
    meta: Meta,
    rows: Vec<Value>,
    assets: BTreeMap<String, Asset>,
    project_assets: Mutex<BTreeMap<String, Asset>>,
    works: usize,
    trash: usize,
}
impl SyncReadSnapshot {
    fn build(dirs: &AppDirs, db: &PersistedWorkbench, mut meta: Meta) -> Self {
        let mut assets = BTreeMap::new();
        let mut rows = Vec::new();
        let mut works = 0;
        let mut trash = 0;
        let mut indexed = std::collections::BTreeSet::new();
        for m in db.materials.iter().chain(&db.trash) {
            let Some(row) = meta.rows.get(&m.key) else {
                continue;
            };
            if row.trashed {
                trash += 1
            } else {
                works += 1
            }
            let mut pages = vec![];
            let mut previews = json!({});
            let mut complete = true;
            for (role, path) in catalog::assets(m) {
                if role == "audio" && !m.local_path.is_empty() {
                    continue;
                }
                let role = if role == "audio" { "media" } else { role };
                let asset = (|| {
                    if !catalog::owned(&path, dirs) {
                        return None;
                    }
                    let p = Path::new(&path);
                    let (bytes, time) = stamp(p)?;
                    if bytes == 0 || bytes > 512 << 20 || role != "media" && bytes > 10 << 20 {
                        return None;
                    }
                    indexed.insert(path.clone());
                    let digest = match meta.content.get(&path) {
                        Some((n, t, d)) if *n == bytes && *t == time => d.clone(),
                        _ => {
                            let d = hash_file(p).ok()?;
                            if stamp(p) != Some((bytes, time)) {
                                return None;
                            }
                            meta.content.insert(path.clone(), (bytes, time, d.clone()));
                            d
                        }
                    };
                    let ext = p.extension()?.to_str()?.to_ascii_lowercase();
                    if !matches!(
                        ext.as_str(),
                        "jpg"
                            | "jpeg"
                            | "webp"
                            | "png"
                            | "mp4"
                            | "webm"
                            | "m4a"
                            | "mp3"
                            | "wav"
                            | "aac"
                            | "flac"
                    ) || (role != "media"
                        && !matches!(ext.as_str(), "jpg" | "jpeg" | "webp" | "png"))
                    {
                        return None;
                    }
                    assets
                        .entry(digest.clone())
                        .and_modify(|existing: &mut Asset| {
                            existing.preview |= role != "media";
                        })
                        .or_insert(Asset {
                            path: p.into(),
                            bytes,
                            stamp: time,
                            preview: role != "media",
                        });
                    Some(
                        json!({"sha256":digest,"bytes":bytes,"ext":ext,"isVideo":matches!(ext.as_str(),"mp4"|"mov"|"webm"|"mkv"|"m4v")}),
                    )
                })();
                if role == "media" {
                    if let Some(mut value) = asset {
                        value["index"] = json!(pages.len());
                        pages.push(value)
                    } else {
                        complete = false
                    }
                } else if let Some(v) = asset {
                    previews[role] = v
                }
            }
            if pages
                .iter()
                .map(|v| v["bytes"].as_u64().unwrap_or_default())
                .sum::<u64>()
                > 512 << 20
                || pages.iter().any(|v| {
                    matches!(v["ext"].as_str(), Some("jpg" | "webp" | "png" | "jpeg"))
                        && v["bytes"].as_u64().unwrap_or(0) > 48 << 20
                })
            {
                complete = false
            }
            if !complete || pages.len() > 100 {
                pages.clear()
            }
            let kind = if pages.len() > 1
                || pages.first().is_some_and(|p| {
                    matches!(p["ext"].as_str(), Some("png" | "jpg" | "jpeg" | "webp"))
                }) {
                "album"
            } else if pages.first().is_some_and(|p| {
                matches!(
                    p["ext"].as_str(),
                    Some("wav" | "mp3" | "aac" | "m4a" | "flac")
                )
            }) {
                "audio"
            } else {
                "video"
            };
            let mut fields = sync_meta::clean(m);
            let mut value = json!({"key":m.key,"changeSeq":row.change_seq,"publicRev":row.public_rev,"privateRev":row.private_rev,"draftRev":row.draft_rev,"lifecycleRev":row.lifecycle_rev,
                "trashed":row.trashed,"favorite":m.favorite,"studyDraft":if sync_meta::private_text(&m.study_draft){""}else{&m.study_draft},
                "media":{"kind":kind,"externalLocalOnly":m.site_code=="LOCAL"&&!complete,"pages":pages},"previews":previews});
            for f in ["label", "category", "origins", "review", "note"] {
                value[f] = json!(fields.remove(f).unwrap_or_default())
            }
            value["public"] = json!(fields);
            if sync_meta::private_text(&m.study_draft) {
                value["draftLocalOnly"] = json!(true)
            }
            if m.fields
                .get("note")
                .is_some_and(|v| sync_meta::private_text(v))
            {
                value["noteLocalOnly"] = json!(true)
            }
            rows.push(value);
        }
        for (key, t) in &meta.tombstones {
            rows.push(
                json!({"key":key,"changeSeq":t.change_seq,"purged":true,"purgedRev":t.purged_rev}),
            )
        }
        meta.content.retain(|p, _| indexed.contains(p));
        rows.sort_by_key(|v| v["changeSeq"].as_u64());
        Self {
            meta,
            rows,
            assets,
            project_assets: Default::default(),
            works,
            trash,
        }
    }
    fn status(&self) -> Value {
        json!({"libraryId":self.meta.library_id,"cursor":self.meta.cursor,"minRetainedCursor":self.meta.min_retained_cursor,"workCount":self.works,"trashCount":self.trash})
    }
}
struct Lease {
    path: PathBuf,
    expires: Instant,
    owner: String,
    _file: fs::File,
}
#[derive(Default)]
struct Leases(Mutex<BTreeMap<String, Lease>>);
impl Leases {
    fn request(
        &self,
        cmd: &str,
        a: &Value,
        s: &SyncReadSnapshot,
        dirs: &AppDirs,
        now: Instant,
    ) -> Reply {
        let owner = a["deviceId"].as_str().ok_or("invalid")?;
        let mut leases = self.0.lock().map_err(|_| "busy")?;
        leases.retain(|_, l| l.expires > now);
        let until = now + Duration::from_secs(60);
        if cmd == "sync.close" {
            leases.retain(|_, l| l.owner != owner);
            return Ok(json!({}));
        }
        if cmd == "sync.lease_acquire" {
            let hash = a["sha256"].as_str().ok_or("invalid")?;
            let asset = s
                .assets
                .get(hash)
                .cloned()
                .or_else(|| s.project_assets.lock().ok()?.get(hash).cloned())
                .ok_or("missing")?;
            if a["preview"] == true && !asset.preview {
                return Err("missing");
            }
            if !catalog::project_asset(&asset.path, dirs)
                || stamp(&asset.path) != Some((asset.bytes, asset.stamp))
            {
                return Err("missing");
            }
            let mut options = fs::OpenOptions::new();
            options.read(true);
            #[cfg(target_os = "windows")]
            {
                use std::os::windows::fs::OpenOptionsExt;
                options.share_mode(1);
            }
            let file = options.open(&asset.path).map_err(|_| "missing")?;
            let id = uuid().map_err(|_| "busy")?;
            leases.insert(
                id.clone(),
                Lease {
                    path: asset.path.clone(),
                    expires: until,
                    owner: owner.into(),
                    _file: file,
                },
            );
            return Ok(json!({"leaseId":id,"path":asset.path,"bytes":asset.bytes}));
        }
        let id = a["leaseId"].as_str().ok_or("invalid")?;
        let lease = leases
            .get_mut(id)
            .filter(|l| l.owner == owner)
            .ok_or("missing")?;
        if cmd == "sync.lease_renew" {
            lease.expires = until
        } else {
            leases.remove(id);
        }
        Ok(json!({}))
    }
}
type Update = (PathBuf, PersistedWorkbench, Meta);
type PinnedPages = BTreeMap<(String, u64), (Instant, Arc<SyncReadSnapshot>)>;
struct Bridge {
    dirs: AppDirs,
    current: Arc<RwLock<Arc<SyncReadSnapshot>>>,
    status: RwLock<Option<Value>>,
    leases: Leases,
    pending: Mutex<Option<Update>>,
    requested: std::sync::atomic::AtomicBool,
    wake: mpsc::SyncSender<()>,
    pages: Mutex<PinnedPages>,
}
static ACTIVE: OnceLock<Arc<Bridge>> = OnceLock::new();
pub(super) fn leased(path: &Path) -> bool {
    ACTIVE.get().is_some_and(|b| {
        b.leases.0.lock().map_or(true, |mut leases| {
            leases.retain(|_, l| l.expires > Instant::now());
            leases.values().any(|l| l.path == path)
        })
    })
}
pub(super) fn refresh(path: &Path, db: &PersistedWorkbench) {
    if let Some(b) = ACTIVE.get()
        && path == b.dirs.data.join("bkcut-workbench/index/workbench.json")
        && let Ok(meta) = Meta::load(path)
        && let Ok(mut pending) = b.pending.lock()
    {
        if let Ok(mut latest) = b.status.write() {
            *latest = Some(json!({"libraryId":meta.library_id,"cursor":meta.cursor,
                "minRetainedCursor":meta.min_retained_cursor,"workCount":db.materials.len(),"trashCount":db.trash.len()}));
        }
        *pending = Some((path.to_owned(), db.clone(), meta));
        // Avoid walking the media library until an authorized sync client requests it.
        if b.requested.load(std::sync::atomic::Ordering::Acquire) {
            let _ = b.wake.try_send(());
        }
    }
}
thread_local! { static WINDOW:RefCell<Option<slint::Weak<App>>>= const{RefCell::new(None)}; }
fn submit(f: impl FnOnce(&App, &mut DesktopWorkbenchState) -> Reply + Send + 'static) -> Reply {
    let (tx, rx) = mpsc::sync_channel(1);
    let deadline = Instant::now() + Duration::from_secs(3);
    slint::invoke_from_event_loop(move || {
        let result = DESKTOP_WB_STATE.with_borrow(|slot| {
            if Instant::now() > deadline {
                return Err("busy");
            }
            let mut state = slot
                .as_ref()
                .ok_or("busy")?
                .try_borrow_mut()
                .map_err(|_| "busy")?;
            let app = WINDOW
                .with_borrow(|w| w.as_ref()?.upgrade())
                .ok_or("busy")?;
            if state.capture_draft(&app) {
                state.save().map_err(|_| "storage")?
            }
            let r = f(&app, &mut state)?;
            state.publish(&app);
            catalog::redraw(&app, &state.persisted);
            Ok(r)
        });
        let _ = tx.send(result);
    })
    .map_err(|_| "busy")?;
    rx.recv_timeout(Duration::from_secs(4))
        .map_err(|_| "busy")?
}
impl Bridge {
    fn request(&self, cmd: &str, a: &Value) -> Reply {
        if !self
            .requested
            .swap(true, std::sync::atomic::Ordering::AcqRel)
        {
            let _ = self.wake.try_send(());
        }
        if cmd == "sync.status"
            && let Some(status) = self.status.read().map_err(|_| "busy")?.clone()
        {
            return Ok(status);
        }
        let s = self.current.read().map_err(|_| "busy")?.clone();
        if s.meta.library_id.is_empty() {
            return Err("busy");
        }
        match cmd {
            "sync.status" => Ok(s.status()),
            "sync.changes" => self.changes(a, s),
            "sync.lease_acquire" | "sync.lease_renew" | "sync.lease_release" | "sync.close" => {
                self.leases.request(cmd, a, &s, &self.dirs, Instant::now())
            }
            "project.list" | "project.manifest" | "project.handoff_commit" => {
                projects::run(cmd, &self.dirs, &s, a)
            }
            "sync.apply" => apply::push(&self.dirs, &s, a),
            #[cfg(test)]
            "test.delay" => {
                std::thread::sleep(Duration::from_millis(1200));
                Ok(json!({}))
            }
            "sync.commit" => apply::commit(&self.dirs, &s, a),
            "sync.exists" => Ok(json!({"exists":apply::lookup(&self.dirs,&s,a).is_ok()})),
            "download.enqueue" | "download.status" | "download.cancel" => {
                apply::download_command(cmd, a)
            }
            _ => Err("unsupported"),
        }
    }
    fn changes(&self, a: &Value, current: Arc<SyncReadSnapshot>) -> Reply {
        let device = a["deviceId"].as_str().ok_or("invalid")?;
        let since = a["sinceCursor"].as_u64().unwrap_or(0);
        let to = a["toCursor"].as_u64().unwrap_or(current.meta.cursor);
        let after = a["afterSeq"].as_u64().unwrap_or(0).max(since);
        let limit = a["limit"].as_u64().unwrap_or(500).clamp(1, 500) as usize;
        if a["libraryId"]
            .as_str()
            .is_some_and(|id| id != current.meta.library_id)
            || since > to
            || to > current.meta.cursor
            || (since != 0 && since < current.meta.min_retained_cursor)
        {
            return Err("full_resync_required");
        }
        let mut snapshots = self.pages.lock().map_err(|_| "busy")?;
        snapshots.retain(|_, (t, _)| t.elapsed() < Duration::from_secs(600));
        let key = (device.to_string(), to);
        let s = if to == current.meta.cursor {
            current
        } else {
            snapshots.get(&key).ok_or("full_resync_required")?.1.clone()
        };
        let mut changes = vec![];
        let mut size = 512;
        let mut more = false;
        for r in s
            .rows
            .iter()
            .filter(|v| v["changeSeq"].as_u64().unwrap_or(0) > after)
        {
            size += serde_json::to_vec(r).map_err(|_| "invalid")?.len() + 1;
            if size > 4 << 20 || changes.len() == limit {
                more = true;
                break;
            }
            changes.push(r);
        }
        if more && changes.is_empty() {
            return Err("too_large");
        }
        if more {
            snapshots.retain(|(id, _), _| id != device);
            snapshots.insert(key, (Instant::now(), s.clone()));
        }
        Ok(json!({"libraryId":s.meta.library_id,"toCursor":to,"hasMore":more,"changes":changes}))
    }
}
#[cfg(target_os = "windows")]
pub(super) fn start(app: &App, dirs: &AppDirs, state: &DesktopWorkbenchState) -> io::Result<()> {
    if state.writer.is_none() || state.load_error.is_some() || ACTIVE.get().is_some() {
        return Err(io::Error::other("busy"));
    }
    let name = format!(
        "BKCut-Workbench-{}",
        &sha(dirs.data.to_string_lossy().as_bytes())[..16]
    );
    let server = pipe::create(&name)?;
    let mut secret = [0u8; 32];
    getrandom::fill(&mut secret).map_err(|_| io::Error::other("rng"))?;
    let token = sha(secret);
    let (wake, rx) = mpsc::sync_channel(1);
    let b = Arc::new(Bridge {
        dirs: dirs.clone(),
        current: Default::default(),
        status: Default::default(),
        leases: Default::default(),
        pending: Default::default(),
        requested: Default::default(),
        wake,
        pages: Default::default(),
    });
    WINDOW.with_borrow_mut(|w| *w = Some(app.as_weak()));
    ACTIVE
        .set(b.clone())
        .map_err(|_| io::Error::other("busy"))?;
    let sweeper = b.clone();
    std::thread::Builder::new()
        .name("workbench-leases".into())
        .spawn(move || {
            loop {
                std::thread::sleep(Duration::from_secs(1));
                if let Ok(mut leases) = sweeper.leases.0.lock() {
                    leases.retain(|_, l| l.expires > Instant::now())
                }
                if let Ok(mut pages) = sweeper.pages.lock() {
                    pages.retain(|_, (t, _)| t.elapsed() < Duration::from_secs(600))
                }
            }
        })?;
    let worker = b.clone();
    std::thread::Builder::new()
        .name("workbench-index".into())
        .spawn(move || {
            while rx.recv().is_ok() {
                let Some((path, db, mut meta)) =
                    worker.pending.lock().ok().and_then(|mut p| p.take())
                else {
                    continue;
                };
                if let Ok(s) = worker.current.read() {
                    meta.content.extend(s.meta.content.clone());
                }
                let snapshot = SyncReadSnapshot::build(&worker.dirs, &db, meta);
                let _ = storage::cache_index(&path, &snapshot.meta);
                if let Ok(mut current) = worker.current.write() {
                    *current = Arc::new(snapshot);
                }
            }
        })?;
    refresh(&state.store_file, &state.persisted);
    let check = token.clone();
    std::thread::Builder::new()
        .name("workbench-ipc".into())
        .spawn(move || pipe::listen(server, b, &check))?;
    KEY.set((name, token)).map_err(|_| io::Error::other("busy"))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture() -> (Arc<Bridge>, PathBuf, String) {
        let data = std::env::temp_dir().join(short_id("lan"));
        let dirs = AppDirs {
            config: data.clone(),
            data: data.clone(),
        };
        let dir = data.join("bkcut-workbench/materials");
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("demo.mp4");
        fs::write(&path, b"fixture").unwrap();
        let mut db = PersistedWorkbench::default();
        for key in ["DY-1", "XHS-2", "DY-url:foo"] {
            db.materials.push(serde_json::from_value(json!({"key":key,"site_code":"DY","local_path":path,"fields":{"noMedia":"1","noCover":"1","cookie":"secret","url":"https://www.douyin.com/video/1?sig=secret"}})).unwrap());
        }
        let mut meta = Meta {
            library_id: uuid().unwrap(),
            ..Default::default()
        };
        meta.reconcile(&db, [1; 32], now_ms());
        let snap = SyncReadSnapshot::build(&dirs, &db, meta);
        let (wake, _) = mpsc::sync_channel(1);
        (
            Arc::new(Bridge {
                dirs,
                current: Arc::new(RwLock::new(Arc::new(snap))),
                status: Default::default(),
                leases: Default::default(),
                pending: Default::default(),
                requested: Default::default(),
                wake,
                pages: Default::default(),
            }),
            path,
            sha(b"fixture"),
        )
    }
    #[test]
    fn bgm_is_available_to_projects_but_not_material_purge() {
        let (b, _, _) = fixture();
        let bgm = b.dirs.data.join("bkcut-workbench/bgm/sample.mp3");
        fs::create_dir_all(bgm.parent().unwrap()).unwrap();
        fs::write(&bgm, b"fixture").unwrap();
        assert!(catalog::project_asset(&bgm, &b.dirs));
        assert!(!catalog::owned(&bgm.to_string_lossy(), &b.dirs));
        fs::remove_dir_all(&b.dirs.data).unwrap();
    }
    #[test]
    fn leases_and_private_snapshot() {
        let (b, path, hash) = fixture();
        let t = Instant::now();
        let snap = b.current.read().unwrap().clone();
        let acquire = b
            .leases
            .request(
                "sync.lease_acquire",
                &json!({"deviceId":"p","sha256":hash}),
                &snap,
                &b.dirs,
                t,
            )
            .unwrap();
        assert_eq!(acquire["path"], json!(path));
        let args = json!({"deviceId":"p","leaseId":acquire["leaseId"]});
        for second in [20, 40, 60, 80] {
            b.leases
                .request(
                    "sync.lease_renew",
                    &args,
                    &snap,
                    &b.dirs,
                    t + Duration::from_secs(second),
                )
                .unwrap();
        }
        #[cfg(target_os = "windows")]
        assert!(fs::remove_file(&path).is_err());
        assert!(
            b.leases
                .request(
                    "sync.lease_renew",
                    &args,
                    &snap,
                    &b.dirs,
                    t + Duration::from_secs(141)
                )
                .is_err()
        );
        let result = b
            .request("sync.changes", &json!({"deviceId":"p","limit":1}))
            .unwrap();
        assert_eq!(result["hasMore"], true);
        for text in [
            "noMedia", "noCover", "secret", "demo.mp4", "url:foo", "cookie",
        ] {
            assert!(!result.to_string().contains(text))
        }
        assert_eq!(snap.works, 2);
        fs::remove_dir_all(&b.dirs.data).unwrap();
    }
    #[cfg(target_os = "windows")]
    #[test]
    fn windows_pipe_single_instance_reconnect_and_eof() {
        use std::io::{BufRead, BufReader};
        let (b, _, hash) = fixture();
        let name = short_id("BKCut-Workbench-test");
        let server = pipe::create(&name).unwrap();
        assert!(pipe::create(&name).is_err());
        let worker = b.clone();
        std::thread::spawn(move || pipe::listen(server, worker, "test"));
        let target = format!(r"\\.\pipe\{name}");
        for i in 0..2 {
            let mut c = fs::OpenOptions::new()
                .read(true)
                .write(true)
                .open(&target)
                .unwrap();
            writeln!(c,"{}",json!({"cmd":"sync.lease_acquire","reqId":i,"args":{"sha256":hash,"deviceId":"p"},"token":"test"})).unwrap();
            let mut line = String::new();
            BufReader::new(&c).read_line(&mut line).unwrap();
            assert!(line.contains("leaseId"));
            drop(c);
            for _ in 0..100 {
                std::thread::sleep(Duration::from_millis(5));
                if b.leases.0.lock().unwrap().is_empty() {
                    break;
                }
            }
            assert!(b.leases.0.lock().unwrap().is_empty())
        }
        fs::remove_dir_all(&b.dirs.data).unwrap();
    }

    #[cfg(target_os = "windows")]
    #[test]
    #[ignore = "requires built Phone.Tests.exe"]
    fn phone_bridge_process() {
        let (b, _, _) = fixture();
        let name = format!("BKCut-Workbench-{}", &sha(uuid().unwrap())[..16]);
        let server = pipe::create(&name).unwrap();
        let worker = b.clone();
        let token = sha(uuid().unwrap());
        let copy = token.clone();
        std::thread::spawn(move || pipe::listen(server, worker, &copy));
        let result = std::process::Command::new(
            Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../../phone-tests/bin/Debug/net8.0-windows/Phone.Tests.exe"),
        )
        .env("BKCUT_BRIDGE_PIPE", name)
        .env("BKCUT_BRIDGE_TOKEN", token)
        .arg("bridge")
        .arg(&b.dirs.data)
        .status()
        .unwrap();
        assert!(result.success());
        fs::remove_dir_all(&b.dirs.data).unwrap();
    }

    #[test]
    fn page_boundary_survives_concurrent_edits_and_expiry() {
        let (b, _, _) = fixture();
        let first = b
            .request(
                "sync.changes",
                &json!({"deviceId":"a","sinceCursor":0,"limit":1}),
            )
            .unwrap();
        let old = b.current.read().unwrap().clone();
        let mut new = SyncReadSnapshot {
            meta: old.meta.clone(),
            ..Default::default()
        };
        new.meta.cursor += 1;
        *b.current.write().unwrap() = Arc::new(new);
        let second=b.request("sync.changes",&json!({"deviceId":"a","toCursor":first["toCursor"],"afterSeq":first["changes"][0]["changeSeq"]})).unwrap();
        assert_eq!(second["changes"].as_array().unwrap().len(), 1);
        assert_ne!(first["changes"][0]["key"], second["changes"][0]["key"]);
        let mut stale = SyncReadSnapshot {
            meta: old.meta.clone(),
            ..Default::default()
        };
        stale.meta.min_retained_cursor = 2;
        *b.current.write().unwrap() = Arc::new(stale);
        assert_eq!(
            b.request("sync.changes", &json!({"deviceId":"a","sinceCursor":1})),
            Err("full_resync_required")
        );
        fs::remove_dir_all(&b.dirs.data).unwrap()
    }
}

#[cfg(all(test, target_os = "windows"))]
#[test]
#[ignore = "requires Phone.Tests.exe and an isolated Slint event loop"]
fn lan_end_to_end() {
    std::thread::Builder::new().stack_size(32<<20).spawn(||{
    use slint::platform::{EventLoopProxy,Platform,WindowAdapter,software_renderer::{MinimalSoftwareWindow,RepaintBufferType}};
    type Event=Box<dyn FnOnce()+Send>;
    struct Proxy(mpsc::Sender<Event>);
    impl EventLoopProxy for Proxy{
      fn quit_event_loop(&self)->Result<(),slint::EventLoopError>{Ok(())}
      fn invoke_from_event_loop(&self,f:Event)->Result<(),slint::EventLoopError>{self.0.send(f).unwrap();Ok(())}
    }
    struct Backend(Rc<MinimalSoftwareWindow>,mpsc::Sender<Event>);
    impl Platform for Backend {
      fn create_window_adapter(&self)->Result<Rc<dyn WindowAdapter>,slint::PlatformError>{Ok(self.0.clone())}
      fn new_event_loop_proxy(&self)->Option<Box<dyn EventLoopProxy>>{Some(Box::new(Proxy(self.1.clone())))}
    }
    let (tx,rx)=mpsc::channel();
    slint::platform::set_platform(Box::new(Backend(MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer),tx))).unwrap();
    let app=App::new().unwrap();
    let root=std::env::temp_dir().join(short_id("lan-ui"));
    let dirs=AppDirs::under(&root);
    let writer=Arc::new(storage::writer(&dirs.data).unwrap());
    let mut st=DesktopWorkbenchState::load_locked(&dirs.data,writer);
    let dash=Path::new(env!("CARGO_MANIFEST_DIR")).join("../concat-media/fixtures/dash");
    concat_media::audio::mux_dash(&dash.join("video.mp4"),Some(&dash.join("audio.mp4")),&dirs.data.join("fixture.mp4")).unwrap();
    let key="DY-1234567890123456789";
    st.persisted.materials.push(serde_json::from_value(json!({"key":key,"site_code":"DY","study_draft":"base","fields":{"url":"https://www.douyin.com/video/1234567890123456789?sig=private","noMedia":"1"}})).unwrap());
    st.save().unwrap();
    let rc=Rc::new(RefCell::new(st));
    DESKTOP_WB_STATE.with_borrow_mut(|slot|*slot=Some(rc.clone()));
    catalog::wire(&app,dirs.clone(),rc.clone());
    let wb=app.global::<BkCutWorkbench>();
    wb.set_mat_selected_key(key.into());
    wb.set_mat_selected_draft("unsaved desktop draft".into());
    start(&app,&dirs,&rc.borrow()).unwrap();
    let (name,token)=credentials().unwrap();
    let mut proc=std::process::Command::new(Path::new(env!("CARGO_MANIFEST_DIR")).join("../../phone-tests/bin/Debug/net8.0-windows/Phone.Tests.exe"))
        .env("BKCUT_BRIDGE_PIPE",name).env("BKCUT_BRIDGE_TOKEN",token).arg("e2e").arg(&dirs.data).spawn().unwrap();
    let start=Instant::now();
    loop {
       if let Some(exit)=proc.try_wait().unwrap(){assert!(exit.success());break}
       if start.elapsed()>Duration::from_secs(60){let _=proc.kill();panic!("test timeout")}
       if let Ok(f)=rx.recv_timeout(Duration::from_millis(10)){f()}
    }
    let row=&rc.borrow().persisted.materials.iter().find(|r|r.key==key).unwrap().clone();
    assert!(row.study_draft.contains("unsaved desktop draft")&&row.study_draft.contains("phone draft"));
    assert_eq!(row.fields["review"],"conflict");
    assert!(row.available());
    DESKTOP_WB_STATE.with_borrow_mut(|slot|*slot=None);
    fs::remove_dir_all(root).unwrap()
 }).unwrap().join().unwrap()
}
