//! Private catalog. The public 40-column export never serializes this state.
use super::*;
use crate::ui::CatalogRow;
use std::collections::BTreeSet;
pub(super) mod intake;
pub(super) mod portable;
const MONTH: u64 = 30 * 86400000;
const SITES: [&str; 6] = ["全部平台", "DY", "KS", "XHS", "IG", "LOCAL"];
const SORT: [(&str, &str); 11] = [
    ("最近收录", "added"),
    ("下载", "time"),
    ("发布", "published"),
    ("点赞", "likes"),
    ("收藏数", "favorites"),
    ("评论", "comments"),
    ("播放", "views"),
    ("文件大小", "bytes"),
    ("本机占用", "disk"),
    ("时长", "duration"),
    ("最近查看", "viewed"),
];
fn field<'a>(m: &'a MaterialRecord, k: &str) -> &'a str {
    m.fields.get(k).map_or("", String::as_str)
}
fn creator(m: &MaterialRecord) -> String {
    let id = ["profile", "authorId"]
        .into_iter()
        .map(|k| {
            field(m, k)
                .split(['?', '#'])
                .next()
                .unwrap_or("")
                .trim_end_matches('/')
        })
        .find(|v| !v.is_empty());
    id.map_or_else(
        || m.key.clone(),
        |v| format!("{}:{}", m.site_code, v.to_lowercase()),
    )
}
pub(super) fn assets(m: &MaterialRecord) -> Vec<(&'static str, String)> {
    let mut files: Vec<_> = m
        .paths()
        .into_iter()
        .filter(|p| !p.is_empty())
        .map(|p| ("media", p))
        .collect();
    for kind in ["audio", "cover", "thumb", "avatar"] {
        if let Some(p) = m
            .fields
            .get(&format!("{kind}Path"))
            .filter(|p| !p.is_empty())
        {
            files.push((kind, p.clone()));
        }
    }
    files
}
fn bytes(m: &MaterialRecord) -> u64 {
    assets(m)
        .iter()
        .filter_map(|(_, f)| fs::metadata(f).ok())
        .map(|v| v.len())
        .sum()
}
fn size(n: u64) -> String {
    if n < 1024 {
        format!("{n} B")
    } else if n < 1048576 {
        format!("{:.1} KB", n as f64 / 1024.)
    } else {
        format!("{:.2} MB", n as f64 / 1048576.)
    }
}
fn number(m: &MaterialRecord, k: &str) -> f64 {
    let n = |key| {
        field(m, key)
            .replace(',', "")
            .parse::<f64>()
            .ok()
            .filter(|n| n.is_finite())
            .unwrap_or(-1.)
    };
    match k {
        "added" => {
            if n("observed") > 0. {
                n("observed")
            } else {
                m.updated_at as f64
            }
        }
        "duration" => n(k) / 1000.,
        "disk" => bytes(m) as f64,
        "resolution" => n("width").min(n("height")),
        "published" | "time" | "viewed" => {
            let v = n(k);
            if v > 0. && v < 1e11 { v * 1000. } else { v }
        }
        _ => n(k),
    }
}
fn matches(m: &MaterialRecord, scope: &str, q: &str) -> bool {
    let flag = |s: &str| field(m, s) == "1";
    let album = !m.album_tail.is_empty()
        || matches!(
            field(m, "mediaType"),
            "单图" | "图片" | "图集" | "图文" | "轮播"
        );
    let exists = |key| Path::new(field(m, key)).is_file();
    let cover = exists("coverPath") || exists("thumbPath");
    let a = number(m, "width");
    let b = number(m, "height");
    let aspect = if a <= 0. || b <= 0. {
        ""
    } else if a > b {
        "横屏"
    } else if a < b {
        "竖屏"
    } else {
        "方形"
    };
    let has = |s: &str| match s {
        "待核对" => intake::needs_review(m),
        "有视频" => m.available() && !album && !quick::usable_audio(Path::new(&m.local_path)),
        "图集" | "图文" => album,
        "完整图集" => {
            album
                && m.available()
                && (number(m, "pageCount") <= 0.
                    || number(m, "pageCount") == m.paths().len() as f64)
        }
        "独立封面" => exists("coverPath"),
        "预览" => exists("thumbPath"),
        "曾查看" => number(m, "viewed") > 0.,
        "公共音频" => exists("audioPath"),
        "有封面" => cover,
        "仅信息" => !m.available() && !cover && bytes(m) == 0,
        "待下载" => {
            !m.available() && m.site_code != "LOCAL" && !flag("noMedia") && !flag("offline")
        }
        "已清理" => flag("noMedia") || flag("noCover"),
        "收藏" | "本地收藏" => m.favorite,
        "学习稿" => !m.study_draft.trim().is_empty(),
        "有笔记" => !field(m, "note").is_empty(),
        "有音频" => {
            !field(m, "audioPath").is_empty() || quick::usable_audio(Path::new(&m.local_path))
        }
        "已下载" => m.available(),
        "已删原片" => flag("noMedia"),
        "已删封面" => flag("noCover"),
        _ => true,
    };
    if !has(scope) {
        return false;
    }
    if q.is_empty() {
        return true;
    }
    if !intake::accepts(m, q) {
        return false;
    }
    let hay = format!(
        "{} {} {} {}",
        m.key,
        aspect,
        m.study_draft,
        [
            "title",
            "author",
            "authorId",
            "description",
            "tags",
            "label",
            "category",
            "note",
            "mediaType",
            "state",
            "music"
        ]
        .map(|k| field(m, k))
        .join(" ")
    )
    .to_lowercase();
    let links = format!("{} {}", field(m, "url"), field(m, "profile")).to_lowercase();
    q.split_whitespace().all(|word| {
        if intake::source_term(word) {
            return true;
        }
        let t = word.trim_start_matches('-');
        let mut hit = match t {
            "已下载" | "已清理" | "有音频" | "有笔记" | "已删原片" | "已删封面" | "有封面"
            | "有视频" | "学习稿" | "收藏" | "本地收藏" | "曾查看" | "公共音频" | "图集"
            | "图文" | "完整图集" | "独立封面" | "预览" | "仅信息" | "待下载" => {
                has(t)
            }
            _ => {
                hay.contains(t)
                    || (links.contains(t)
                        && (t.contains(['/', '.', '='])
                            || links
                                .split(|c: char| !c.is_alphanumeric() && c != '-' && c != '_')
                                .any(|v| v == t)))
            }
        };
        for (label, key) in SORT.into_iter().chain([
            ("收藏", "favorites"),
            ("分享", "shares"),
            ("粉丝", "followers"),
            ("宽", "width"),
            ("高", "height"),
            ("帧率", "fps"),
            ("分辨率", "resolution"),
            ("收录", "added"),
        ]) {
            let Some(rest) = t.strip_prefix(label) else {
                continue;
            };
            let Some(op) = [">=", "<=", ">", "<", "="]
                .into_iter()
                .find(|o| rest.starts_with(o))
            else {
                continue;
            };
            let s = &rest[op.len()..];
            let mut v = number(m, key);
            let target = if let Ok(day) = chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d") {
                if v >= 0. {
                    v = (v + 28800000.).div_euclid(86400000.);
                }
                day.and_hms_opt(0, 0, 0).unwrap().and_utc().timestamp() as f64 / 86400.
            } else {
                s.parse().unwrap_or(f64::NAN)
            };
            hit = if s == "?" {
                v < 0.
            } else {
                v >= 0.
                    && match op {
                        ">=" => v >= target,
                        "<=" => v <= target,
                        ">" => v > target,
                        "<" => v < target,
                        _ => v == target,
                    }
            };
            break;
        }
        hit != word.starts_with('-')
    })
}
#[derive(Default)]
struct View {
    scope: String,
    site: usize,
    sort: usize,
    asc: bool,
    author: String,
    q: String,
    picked: BTreeSet<String>,
    visible: BTreeSet<String>,
    pending: Option<Plan>,
}
impl View {
    fn rows<'a>(&self, db: &'a PersistedWorkbench) -> &'a [MaterialRecord] {
        if self.scope == "回收站" {
            &db.trash
        } else {
            &db.materials
        }
    }
    fn chosen(&self, db: &PersistedWorkbench) -> Vec<MaterialRecord> {
        self.rows(db)
            .iter()
            .filter(|m| self.picked.contains(&m.key))
            .cloned()
            .collect()
    }
    fn render(&mut self, app: &App, db: &PersistedWorkbench) {
        let wb = app.global::<BkCutWorkbench>();
        let mut list: Vec<_> = self
            .rows(db)
            .iter()
            .filter(|m| {
                (self.site == 0 || m.site_code == SITES[self.site])
                    && (self.author.is_empty() || creator(m) == self.author)
                    && matches(m, &self.scope, &self.q)
            })
            .collect();
        list.sort_by_cached_key(|m| {
            let n = number(m, SORT[self.sort].1);
            (
                if self.scope == "博主" {
                    creator(m)
                } else {
                    String::new()
                },
                n < 0.,
                (if self.asc { n } else { -n } * 1000.) as i128,
            )
        });
        self.visible = list.iter().map(|m| m.key.clone()).collect();
        self.picked.retain(|k| self.visible.contains(k));
        let space = list.iter().map(|m| bytes(m)).sum();
        let creator_info = if self.author.is_empty() {
            String::new()
        } else {
            let downloaded = list.iter().filter(|m| m.available()).count();
            let waiting = list.iter().filter(|m| matches(m, "待下载", "")).count();
            let name = db
                .materials
                .iter()
                .find(|m| creator(m) == self.author)
                .map_or("", |m| field(m, "author"));
            format!(" · {name} · 已下载 {downloaded} · 待下载 {waiting}")
        };
        wb.set_catalog_summary(
            format!(
                "匹配 {} 条 · 已选 {} 条 · 当前文件 {} · 回收站 {} 条 / {} · {} 位博主{creator_info}",
                list.len(),
                self.picked.len(),
                size(space),
                db.trash.len(),
                size(db.trash.iter().map(bytes).sum()),
                list.iter()
                    .filter(|m| creator(m) != m.key)
                    .map(|m| creator(m))
                    .collect::<BTreeSet<_>>()
                    .len()
            )
            .into(),
        );
        let rows: Vec<_> = list
            .into_iter()
            .map(|m| {
                let state = if field(m, "review") == "conflict" {
                    "同步冲突 · 待核对".into()
                } else if self.scope == "回收站" {
                    format!("入站 {} 天", age(m) / 86400000)
                } else if m.available() {
                    "已下载".into()
                } else if field(m, "noMedia") == "1" {
                    "已清理".into()
                } else {
                    "仅信息".into()
                };
                CatalogRow {
                    key: m.key.as_str().into(),
                    picked: self.picked.contains(&m.key),
                    title: format!(
                        "{}{}{}",
                        if m.favorite { "★ " } else { "" },
                        field(m, "title"),
                        if m.study_draft.is_empty() {
                            ""
                        } else {
                            " · 有学习稿"
                        }
                    )
                    .into(),
                    detail: format!(
                        "{} · {} · {} · {} · 点赞 {} · {} {} {}",
                        m.site_code,
                        field(m, "author"),
                        state,
                        size(bytes(m)),
                        field(m, "likes"),
                        field(m, "category"),
                        field(m, "label"),
                        field(m, "note")
                    )
                    .into(),
                }
            })
            .collect();
        wb.set_catalog_rows(ModelRc::new(VecModel::from(rows)));
        wb.set_catalog_site(SITES[self.site].into());
        wb.set_catalog_scope(self.scope.as_str().into());
        wb.set_catalog_sort(
            format!("{} {}", SORT[self.sort].0, if self.asc { "↑" } else { "↓" }).into(),
        );
    }
}
fn age(m: &MaterialRecord) -> u64 {
    now_ms().saturating_sub(field(m, "trashed").parse().unwrap_or(now_ms()))
}
pub(super) fn plain_path(p: &Path) -> bool {
    if !p.is_absolute()
        || p.components()
            .any(|c| matches!(c, std::path::Component::ParentDir))
    {
        return false;
    }
    #[cfg(target_os = "windows")]
    if !matches!(p.components().next(),Some(std::path::Component::Prefix(prefix)) if matches!(prefix.kind(),std::path::Prefix::Disk(_)))
        || p.as_os_str()
            .to_string_lossy()
            .get(2..)
            .is_some_and(|s| s.contains(':'))
    {
        return false;
    }
    p.ancestors().all(|a| {
        fs::symlink_metadata(a).is_ok_and(|m| {
            #[cfg(target_os = "windows")]
            {
                use std::os::windows::fs::MetadataExt;
                if m.file_attributes() & 0x400 != 0 {
                    return false;
                }
            }
            !m.is_symlink()
        })
    })
}
pub(super) fn owned(path: &str, dirs: &AppDirs) -> bool {
    let p = Path::new(path);
    p.is_file()
        && plain_path(p)
        && [
            "bkcut-workbench/materials",
            "material-audio",
            "bkcut-workbench/covers",
            "bkcut-workbench/previews",
        ]
        .iter()
        .any(|d| p.starts_with(dirs.data.join(d)))
}
// BGM is readable for a project handoff, but never part of the material purge set.
#[cfg(any(test, target_os = "windows"))]
pub(super) fn project_asset(path: &Path, dirs: &AppDirs) -> bool {
    owned(&path.to_string_lossy(), dirs)
        || (path.starts_with(dirs.data.join("bkcut-workbench/bgm"))
            && path.is_file()
            && plain_path(path))
}
struct ManagedCopy {
    paths: Vec<String>,
    keep: bool,
}
impl Drop for ManagedCopy {
    fn drop(&mut self) {
        if !self.keep {
            for p in &self.paths {
                let _ = fs::remove_file(p);
            }
        }
    }
}
fn managed_copy(item: &MaterialRecord, dir: &Path, dirs: &AppDirs) -> Result<ManagedCopy, ()> {
    fs::create_dir_all(dir).map_err(|_| ())?;
    if !plain_path(dir) || item.album_tail.len() >= 100 {
        return Err(());
    }
    let mut copy = ManagedCopy {
        paths: vec![],
        keep: false,
    };
    let mut total = 0;
    for path in item.paths() {
        let src = Path::new(&path);
        if owned(&path, dirs) || !plain_path(src) {
            return Err(());
        }
        let ext = src
            .extension()
            .and_then(|v| v.to_str())
            .ok_or(())?
            .to_ascii_lowercase();
        if !portable::ext_ok(&ext) {
            return Err(());
        }
        let size = src.metadata().map_err(|_| ())?.len();
        if size > (512 << 20) - total {
            return Err(());
        }
        total += size;
        let dest = dir.join(format!("{}.{}", sync_meta::uuid().map_err(|_| ())?, ext));
        let mut out = fs::File::create_new(&dest).map_err(|_| ())?;
        copy.paths.push(dest.to_string_lossy().to_string());
        let mut input = fs::File::open(src).map_err(|_| ())?.take(size + 1);
        if std::io::copy(&mut input, &mut out).map_err(|_| ())? != size {
            return Err(());
        }
        out.sync_all().map_err(|_| ())?;
    }
    Ok(copy)
}
fn target(kind: &str, op: &str, m: &MaterialRecord) -> bool {
    match op {
        "purge" | "trash" => true,
        "media" => kind == "media",
        "cover" => matches!(kind, "cover" | "thumb"),
        "info" => matches!(kind, "media" | "cover" | "thumb"),
        "thumb" => kind == "thumb" && Path::new(field(m, "coverPath")).is_file(),
        _ => false,
    }
}
struct Plan {
    op: String,
    rows: Vec<MaterialRecord>,
    files: BTreeSet<String>,
    amount: u64,
    skipped: Vec<String>,
}
fn plan(
    op: &str,
    items: Vec<MaterialRecord>,
    db: &PersistedWorkbench,
    dirs: &AppDirs,
) -> Result<Plan, String> {
    let mut out = Plan {
        op: op.into(),
        rows: vec![],
        files: BTreeSet::new(),
        amount: 0,
        skipped: vec![],
    };
    let mut projects: Vec<_> = db.quick_projects.iter().map(|q| q.path.clone()).collect();
    projects.extend(
        Api::with_dirs(dirs.clone(), Arc::new(|_| {}))
            .recents()
            .into_iter()
            .map(|p| p.path),
    );
    let mut refs = BTreeMap::new();
    for m in db.materials.iter().chain(&db.trash) {
        for (_, f) in assets(m) {
            if let Ok(p) = fs::canonicalize(f) {
                *refs.entry(p).or_insert(0usize) += 1;
            }
        }
    }
    for b in &db.bgm_tracks {
        if let Ok(p) = fs::canonicalize(&b.path) {
            refs.insert(p, 2);
        }
    }
    for m in items {
        let paths: Vec<_> = assets(&m)
            .into_iter()
            .filter(|(kind, _)| target(kind, op, &m))
            .map(|(_, p)| p)
            .collect();
        if op != "restore" && paths.iter().any(|p| bridge::leased(Path::new(p))) {
            out.skipped.push("手机正在读取文件".into());
            continue;
        }
        if op != "restore" {
            let used = concat_footage::material::references(
                &resolve_projects_dir(dirs),
                &projects,
                &paths,
            )?;
            if !used.is_empty() {
                out.skipped.push(used.join("、"));
                continue;
            }
        }
        if !matches!(op, "trash" | "restore" | "purge")
            && (paths.is_empty() || paths.iter().any(|p| !owned(p, dirs)))
        {
            out.skipped.push("外部文件或无可清理项".into());
            continue;
        }
        if !matches!(op, "trash" | "restore") {
            let unique = paths.iter().filter(|p| owned(p, dirs)).collect::<Vec<_>>();
            if unique.iter().any(|p| {
                fs::canonicalize(p)
                    .ok()
                    .is_none_or(|p| refs.get(&p) != Some(&1))
            }) {
                out.skipped.push("共享文件".into());
                continue;
            }
            for p in unique {
                out.amount += fs::metadata(p).map_err(|e| e.to_string())?.len();
                out.files.insert(p.clone());
            }
        }
        out.rows.push(m);
    }
    Ok(out)
}
#[cfg(any(test, target_os = "windows"))]
pub(super) fn can_trash(db: &PersistedWorkbench, m: &MaterialRecord, dirs: &AppDirs) -> bool {
    if assets(m)
        .iter()
        .any(|(_, path)| db.bgm_tracks.iter().any(|b| b.path == *path))
    {
        return false;
    }
    plan("trash", vec![m.clone()], db, dirs).is_ok_and(|p| p.rows.len() == 1)
}
fn move_rows(db: &mut PersistedWorkbench, p: &Plan) {
    for m in &p.rows {
        let mut row = m.clone();
        match p.op.as_str() {
            "trash" => {
                db.materials.retain(|v| v.key != m.key);
                row.fields.insert("trashed".into(), now_ms().to_string());
                db.trash.push(row);
            }
            "restore" => {
                db.trash.retain(|v| v.key != m.key);
                row.fields.remove("trashed");
                row.fields.insert("offline".into(), "1".into());
                db.materials.insert(0, row);
            }
            "purge" => {
                db.trash.retain(|v| v.key != m.key);
                db.tasks.forget(&m.key);
                db.download_failed.remove(&m.key);
            }
            op => {
                if matches!(op, "media" | "info") {
                    row.local_path.clear();
                    row.album_tail.clear();
                    row.fields.remove("albumSizes");
                    row.fields.insert("noMedia".into(), "1".into());
                    row.fields.insert("state".into(), "已清理".into());
                }
                if matches!(op, "cover" | "info" | "thumb") {
                    row.fields.remove("thumbPath");
                    if op != "thumb" {
                        row.fields.remove("coverPath");
                        row.fields.insert("noCover".into(), "1".into());
                    }
                }
                if let Some(found) = db.materials.iter_mut().find(|v| v.key == m.key) {
                    *found = row;
                }
            }
        }
    }
}

fn commit(st: &mut DesktopWorkbenchState, p: &Plan, dirs: &AppDirs) -> Result<String, String> {
    let old = st.persisted.clone();
    for m in &p.rows {
        if st.downloads.current.as_ref() == Some(&m.key)
            || st.downloads.pending.contains(&m.key)
            || !old.materials.iter().chain(&old.trash).any(|v| {
                v.key == m.key
                    && v.paths() == m.paths()
                    && v.fields == m.fields
                    && v.study_draft == m.study_draft
                    && v.favorite == m.favorite
            })
        {
            return Err("资料或下载任务有变，请重新选择".into());
        }
    }
    let check = plan(&p.op, p.rows.clone(), &old, dirs)?;
    if check.rows.len() != p.rows.len() || check.files != p.files || check.amount != p.amount {
        return Err("文件或工程引用有变，请重新检查".into());
    }
    move_rows(&mut st.persisted, p);
    st.persisted.catalog_cleanup.extend(p.files.iter().cloned());
    if let Err(e) = st.save() {
        st.persisted = old;
        return Err(e.to_string());
    }
    let mut freed = 0;
    if !p.files.is_empty() {
        storage::verify_revision(&st.store_file, st.revision.get()).map_err(|e| e.to_string())?;
    }
    for f in &p.files {
        if owned(f, dirs) && !bridge::leased(Path::new(f)) {
            let n = fs::metadata(f).map_or(0, |v| v.len());
            if fs::remove_file(f).is_ok() {
                freed += n;
                st.persisted.catalog_cleanup.remove(f);
            }
        }
    }
    if !p.files.is_empty() {
        st.save().map_err(|e| e.to_string())?;
    }
    for m in &p.rows {
        st.downloads.links.remove(&m.key);
    }
    Ok(format!(
        "已处理 {} 条 · 跳过 {} 条 · 已释放 {}{}",
        p.rows.len(),
        p.skipped.len(),
        size(freed),
        if freed < p.amount {
            " · 部分文件被占用，未清理"
        } else {
            ""
        }
    ))
}
fn save(st: &mut DesktopWorkbenchState, db: PersistedWorkbench) -> Result<(), String> {
    let old = std::mem::replace(&mut st.persisted, db);
    if let Err(e) = st.save() {
        st.persisted = old;
        return Err(e.to_string());
    }
    Ok(())
}
fn prompt(p: &Plan) -> String {
    let action = match p.op.as_str() {
        "trash" => "移到回收站，保留文件和学习稿",
        "restore" => "恢复到素材库，不自动联网",
        "purge" => "永久删除记录、学习稿和库内文件，无法撤销。外部文件保留",
        "media" => "删除库内原片和图集，保留封面与资料",
        "cover" => "删除封面和缩略图，保留原片",
        "thumb" => "只删除有独立封面的缩略图",
        _ => "删除库内原片和封面，保留作品资料与学习稿",
    };
    format!(
        "{action} · {} 条 · 可释放 {} · 跳过 {} 条 {}",
        p.rows.len(),
        size(p.amount),
        p.skipped.len(),
        p.skipped.first().map_or("", String::as_str)
    )
}
enum Work {
    Legacy(intake::Batch),
    Audit(intake::Audit),
    Plan(Plan),
    Import(portable::Incoming),
    Notice(String),
}
thread_local! {static CURRENT_VIEW:RefCell<std::rc::Weak<RefCell<View>>>=const { RefCell::new(std::rc::Weak::new()) };}
pub(super) fn redraw(app: &App, db: &PersistedWorkbench) {
    if app.global::<BkCutWorkbench>().get_managing()
        && let Some(v) = CURRENT_VIEW.with_borrow(|w| w.upgrade())
        && let Ok(mut view) = v.try_borrow_mut()
    {
        view.render(app, db);
    }
}
pub(super) fn wire(app: &App, dirs: AppDirs, state: Rc<RefCell<DesktopWorkbenchState>>) {
    let view = Rc::new(RefCell::new(View::default()));
    CURRENT_VIEW.with_borrow_mut(|w| *w = Rc::downgrade(&view));
    let staged = RefCell::new(None::<intake::Batch>);
    let scan = RefCell::new(None::<intake::Audit>);
    let incoming = Rc::new(RefCell::new(None::<portable::Incoming>));
    let weak = app.as_weak();
    let callback = move |action: SharedString, key: SharedString| {
        let Some(app) = weak.upgrade() else { return };
        let wb = app.global::<BkCutWorkbench>();
        let op = action.as_str();
        if wb.get_catalog_busy() {
            return;
        }
        if matches!(op, "show" | "delete" | "confirm" | "legacy" | "audit")
            && (wb.get_analysis_busy() || wb.get_mat_tool_busy() || wb.get_busy())
        {
            let msg = "请等待当前任务完成再整理素材";
            if wb.get_managing() {
                wb.set_catalog_notice(msg.into());
            } else {
                wb.set_status_notice(msg.into());
            }
            return;
        }
        if !wb.get_catalog_prompt().is_empty() && !matches!(op, "close" | "cancel" | "confirm") {
            return;
        }
        // Native pickers run nested event loops. Take fresh borrows and selections only after return.
        let modal = matches!(op, "legacy" | "csv" | "export" | "import");
        if modal {
            wb.set_catalog_busy(true);
        }
        let picked = (|| {
            #[cfg(test)]
            if modal && key == "simulate-reentry" {
                // Simulate the nested dispatch Windows runs while the picker owns the UI.
                let mut nested = state.try_borrow_mut().expect("picker held workbench");
                assert!(view.try_borrow_mut().is_ok());
                assert!(nested.capture_draft(&app));
                nested.save().unwrap();
                return None;
            }
            let files = if op == "legacy" {
                let paths = rfd::FileDialog::new()
                    .add_filter(
                        "作品表或旧库副本",
                        &[
                            "csv", "zip", "db", "sqlite", "xml", "json", "mp4", "mkv", "m4v",
                            "mov", "webm", "jpg", "jpeg", "png", "gif", "webp", "heic", "avif",
                            "mp3", "wav", "m4a", "aac", "flac",
                        ],
                    )
                    .pick_files()?;
                Some(paths)
            } else {
                None
            };
            let dialog = rfd::FileDialog::new();
            let file = match op {
                "csv" => dialog.set_file_name("BK-CUT.csv").save_file(),
                "export" => dialog
                    .set_title("个人包包含原件与私人学习稿，请勿公开分享")
                    .set_file_name("BK-CUT.bkmat")
                    .save_file(),
                "import" => dialog.add_filter("个人迁移包", &["bkmat"]).pick_file(),
                _ => None,
            };
            if file.is_none() && matches!(op, "csv" | "export" | "import") {
                return None;
            }
            Some((files, file))
        })();
        if modal {
            wb.set_catalog_busy(false);
        }
        let Some((files, file)) = picked else { return };
        let Ok(mut v) = view.try_borrow_mut() else {
            return;
        };
        let Ok(mut st) = state.try_borrow_mut() else {
            return;
        };
        if (op == "import" || (op == "confirm" && incoming.borrow().is_some()))
            && (st.downloads.current.is_some() || !st.downloads.pending.is_empty())
        {
            wb.set_catalog_notice("请先等待下载队列完成，再导入个人包".into());
            return;
        }
        if matches!(op, "show" | "delete") || op == "legacy" && !wb.get_managing() {
            if st.capture_draft(&app)
                && let Err(e) = st.save()
            {
                wb.set_status_notice(e.to_string().into());
                return;
            }
            *v = View {
                scope: "全部".into(),
                ..Default::default()
            };
            wb.set_catalog_query("".into());
            wb.set_managing(true);
            if op == "delete" {
                v.picked.insert(key.to_string());
            }
        }
        let op = if op == "delete" { "trash" } else { op };
        let chosen = v.chosen(&st.persisted);
        if op == "backups" {
            let dir = dirs.data.join("bkcut-workbench/conflict-backups");
            let file = fs::read_dir(&dir)
                .ok()
                .into_iter()
                .flatten()
                .flatten()
                .map(|e| e.path())
                .filter(|p| {
                    p.extension().is_some_and(|x| x == "txt")
                        && plain_path(p)
                        && chosen.iter().any(|m| {
                            p.file_stem().is_some_and(|n| {
                                n.to_string_lossy().starts_with(&format!("{}-", m.key))
                            })
                        })
                })
                .max();
            drop(st);
            drop(v);
            if let Some(path) = file {
                let _ = opener::reveal(path);
            } else {
                wb.set_catalog_notice("所选作品暂无同步冲突副本".into())
            }
            return;
        }
        if op == "manage-copy" {
            if chosen.len() != 1 || chosen[0].site_code != "LOCAL" || !chosen[0].available() {
                wb.set_catalog_notice("请单选一条本地外链原片".into());
                return;
            }
            let item = chosen[0].clone();
            let dir = dirs.data.join("bkcut-workbench/materials");
            let dirs = dirs.clone();
            let weak = weak.clone();
            wb.set_catalog_busy(true);
            std::thread::spawn(move || {
                let paths = managed_copy(&item, &dir, &dirs);
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(app) = weak.upgrade() else { return };
                    let wb = app.global::<BkCutWorkbench>();
                    wb.set_catalog_busy(false);
                    let Ok(mut files) = paths else {
                        wb.set_catalog_notice("纳管失败，请检查文件、大小和磁盘空间".into());
                        return;
                    };
                    let saved = DESKTOP_WB_STATE.with_borrow(|slot| {
                        let mut st = slot.as_ref()?.try_borrow_mut().ok()?;
                        if st.capture_draft(&app) {
                            st.save().ok()?
                        }
                        let mut db = st.persisted.clone();
                        let row = db
                            .materials
                            .iter_mut()
                            .find(|m| m.key == item.key && m.paths() == item.paths())?;
                        row.local_path = files.paths[0].clone();
                        row.album_tail = files.paths[1..].to_vec();
                        save(&mut st, db).ok()?;
                        files.keep = true;
                        st.publish(&app);
                        redraw(&app, &st.persisted);
                        Some(())
                    });
                    wb.set_catalog_notice(
                        if saved.is_some() {
                            "已复制到受管素材库，外部原件保留"
                        } else {
                            "资料已变化，请重试"
                        }
                        .into(),
                    );
                });
            });
            return;
        }
        let notice = |s: &str| wb.set_catalog_notice(s.into());
        let reset = || {
            wb.set_catalog_edit(false);
            wb.set_catalog_clean(false);
            wb.set_catalog_prompt("".into());
        };
        if !matches!(op, "confirm" | "save") {
            reset();
        }
        let mut db = st.persisted.clone();
        if !matches!(
            op,
            "collect"
                | "sources"
                | "filter-source"
                | "apply-source"
                | "recover"
                | "confirm"
                | "result"
                | "pick"
                | "all"
        ) {
            wb.set_intake_mode("".into());
            wb.set_intake_details("".into());
            staged.borrow_mut().take();
            scan.borrow_mut().take();
        }
        match op {
            "collect" | "sources" => {
                wb.set_intake_mode(op.into());
                wb.set_intake_details(
                    if op == "sources" {
                        let rows = if chosen.is_empty() {
                            db.materials
                                .iter()
                                .filter(|m| v.visible.contains(&m.key))
                                .cloned()
                                .collect()
                        } else {
                            chosen
                        };
                        intake::describe(&rows)
                    } else {
                        "最多收录前 50 个不同作品 · 仅离线入库，下载请单独选择".into()
                    }
                    .into(),
                );
                notice("");
            }
            "apply-source" | "filter-source" => {
                let src = intake::manual(
                    &wb.get_intake_batch(),
                    &wb.get_intake_keyword(),
                    &wb.get_intake_order(),
                );
                if op == "filter-source" {
                    let q = [("批次", "batch"), ("关键词", "keyword"), ("排序", "order")]
                        .into_iter()
                        .filter(|(_, k)| !src[*k].is_empty())
                        .map(|(l, k)| format!("{l}={}", src[k]))
                        .collect::<Vec<_>>()
                        .join(" ");
                    wb.set_catalog_query(q.as_str().into());
                    v.q = q.to_lowercase();
                    v.picked.clear();
                    wb.set_intake_mode("".into());
                } else if wb.get_intake_mode() == "collect" {
                    match intake::Batch::collect(&wb.get_intake_links(), src) {
                        Ok(batch) => {
                            wb.set_catalog_prompt(batch.preview(&db).into());
                            *staged.borrow_mut() = Some(batch);
                        }
                        Err(e) => notice(&e),
                    }
                } else {
                    match intake::tag(&mut db, &v.picked, src).and_then(|_| save(&mut st, db)) {
                        Ok(()) => {
                            notice("已更新所选作品来源");
                            wb.set_intake_mode("".into());
                        }
                        Err(e) => notice(&e),
                    }
                }
            }
            "audit" | "legacy" => {
                let dirs = dirs.clone();
                let weak = weak.clone();
                wb.set_catalog_busy(true);
                notice("正在只读核对…");
                std::thread::spawn(move || {
                    let result = match files {
                        Some(paths) => intake::load(paths)
                            .and_then(|b| {
                                b.stage(&dirs.data.join("bkcut-workbench/materials"), &db)
                            })
                            .map(Work::Legacy),
                        None => intake::audit(&db, &dirs).map(Work::Audit),
                    };
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(app) = weak.upgrade() {
                            let wb = app.global::<BkCutWorkbench>();
                            wb.set_catalog_busy(false);
                            RESULT.with_borrow_mut(|r| *r = Some(result));
                            wb.invoke_catalog("result".into(), "".into());
                        }
                    });
                });
            }
            "recover" => {
                if let Some(a) = scan.borrow().as_ref() {
                    wb.set_catalog_prompt(
                        format!(
                            "{}\n仅重试曾确认清理且仍未被引用的文件。此操作不可撤销。",
                            a.report
                        )
                        .into(),
                    );
                }
            }
            "show" => notice("多词同时匹配 · 减号排除 · 点博主后可按账号整理 · 回收站保留原件"),
            "close" | "cancel" => {
                v.pending = None;
                incoming.borrow_mut().take();
                reset();
                notice("");
                if op == "close" {
                    wb.set_managing(false);
                    st.publish(&app);
                    return;
                }
            }
            "reset" => {
                *v = View {
                    scope: "全部".into(),
                    ..Default::default()
                };
                wb.set_catalog_query("".into());
                notice("");
            }
            "search" => {
                v.q = wb.get_catalog_query().to_lowercase();
                v.picked.clear();
            }
            "site" => {
                v.site = (v.site + 1) % SITES.len();
                v.picked.clear();
                v.author.clear();
            }
            "sort" => v.sort = (v.sort + 1) % SORT.len(),
            "reverse" => v.asc = !v.asc,
            "scope" => {
                v.scope = key.to_string();
                v.picked.clear();
                v.author.clear();
                notice("");
            }
            "pick" if !v.picked.remove(key.as_str()) && v.visible.contains(key.as_str()) => {
                v.picked.insert(key.to_string());
            }
            "pick" => {}
            "all" => {
                v.picked = if v.picked == v.visible {
                    BTreeSet::new()
                } else {
                    v.visible.clone()
                }
            }
            "expired" => {
                v.picked = db
                    .trash
                    .iter()
                    .filter(|m| v.visible.contains(&m.key) && age(m) >= MONTH)
                    .map(|m| m.key.clone())
                    .collect()
            }
            "author" => {
                if let Some(m) = db.materials.iter().find(|m| m.key == key.as_str()) {
                    if creator(m) == m.key {
                        notice("暂无账号标识，未按昵称合并");
                        return;
                    }
                    v.scope = "博主".into();
                    v.author = creator(m);
                    v.picked.clear();
                    notice(&format!("当前博主 · {} · 点击全部退出", field(m, "author")));
                }
            }
            "open" => {
                if let Some(m) = st
                    .persisted
                    .materials
                    .iter_mut()
                    .find(|m| m.key == key.as_str())
                {
                    m.fields.insert("viewed".into(), now_ms().to_string());
                }
                st.site_filter.clear();
                st.selected_mat_key = key.to_string();
                if let Err(e) = st.save() {
                    notice(&e.to_string());
                    return;
                }
                wb.set_managing(false);
                wb.set_analysis_mode(0);
                st.publish(&app);
                return;
            }
            "confirm" => {
                let done = if let Some(batch) = staged.borrow_mut().take() {
                    wb.set_intake_links("".into());
                    batch.apply(&mut st)
                } else if let Some(a) = scan.borrow_mut().take() {
                    intake::resume(&mut st, &dirs, &a)
                } else if let Some(mut batch) = incoming.borrow_mut().take() {
                    if batch
                        .rows
                        .iter()
                        .any(|a| db.materials.iter().chain(&db.trash).any(|m| m.key == a.key))
                    {
                        Err("记录已变化，请重新导入".into())
                    } else {
                        let n = batch.rows.len();
                        db.materials.append(&mut batch.rows);
                        save(&mut st, db).map(|_| {
                            batch.files.clear();
                            format!("已离线导入 {n} 条")
                        })
                    }
                } else if let Some(p) = v.pending.take() {
                    commit(&mut st, &p, &dirs)
                } else {
                    Err("请重新选择".into())
                };
                reset();
                wb.set_intake_mode("".into());
                notice(&done.unwrap_or_else(|s| s));
                v.picked.clear();
                st.publish(&app);
            }
            "result" => {
                if let Some(result) = RESULT.with_borrow_mut(|r| r.take()) {
                    match result {
                        Err(msg) | Ok(Work::Notice(msg)) => notice(&msg),
                        Ok(Work::Legacy(batch)) => {
                            wb.set_catalog_prompt(batch.preview(&db).into());
                            *staged.borrow_mut() = Some(batch);
                            notice("");
                        }
                        Ok(Work::Audit(a)) => {
                            wb.set_intake_mode("audit".into());
                            wb.set_intake_details(a.report.as_str().into());
                            *scan.borrow_mut() = Some(a);
                            notice("");
                        }
                        Ok(Work::Plan(p)) => {
                            let msg = prompt(&p);
                            if p.rows.is_empty() {
                                notice(&msg)
                            } else {
                                notice("");
                                wb.set_catalog_prompt(msg.into());
                                v.pending = Some(p);
                            }
                        }
                        Ok(Work::Import(batch)) => {
                            if batch.rows.is_empty() {
                                notice("全部记录已存在，未覆盖本机资料")
                            } else {
                                wb.set_catalog_prompt(
                                    format!(
                                        "离线导入 {} 条、{} 个文件，跳过已存在的作品和回收站记录。",
                                        batch.rows.len(),
                                        batch.files.len()
                                    )
                                    .into(),
                                );
                                *incoming.borrow_mut() = Some(batch);
                                notice("");
                            }
                        }
                    }
                }
            }
            _ if chosen.is_empty() && op != "import" => {
                notice("请先选择作品");
                return;
            }
            "clean" => wb.set_catalog_clean(true),
            "edit" => {
                let value = |k| {
                    if chosen.len() == 1 {
                        field(&chosen[0], k).to_string()
                    } else {
                        String::new()
                    }
                };
                wb.set_catalog_label(value("label").into());
                wb.set_catalog_category(value("category").into());
                wb.set_catalog_note(value("note").into());
                wb.set_catalog_edit(true);
                notice("批量整理时留空保留原值，私人笔记仅供单条编辑。学习稿可在查看作品时编辑。");
            }
            "star" | "save" => {
                let star = !chosen.iter().all(|m| m.favorite);
                for m in db
                    .materials
                    .iter_mut()
                    .filter(|m| v.picked.contains(&m.key))
                {
                    if op == "star" {
                        m.favorite = star;
                    } else {
                        for (k, value) in [
                            ("label", wb.get_catalog_label()),
                            ("category", wb.get_catalog_category()),
                            ("note", wb.get_catalog_note()),
                        ] {
                            if chosen.len() == 1 || k != "note" && !value.trim().is_empty() {
                                m.fields.insert(
                                    k.into(),
                                    if k == "note" {
                                        let mut left = 20000;
                                        value
                                            .trim()
                                            .chars()
                                            .take_while(|c| {
                                                if left < c.len_utf16() {
                                                    return false;
                                                }
                                                left -= c.len_utf16();
                                                true
                                            })
                                            .collect()
                                    } else {
                                        value.trim().chars().take(2000).collect()
                                    },
                                );
                            }
                        }
                    }
                }
                if let Err(e) = save(&mut st, db) {
                    notice(&e);
                    return;
                }
                reset();
                notice("已保存");
                st.publish(&app);
            }
            "download" => {
                let before = st.downloads.pending.len();
                for m in chosen.iter().filter(|m| {
                    !m.available() && m.site_code != "LOCAL" && !field(m, "url").is_empty()
                }) {
                    if !st.downloads.pending.contains(&m.key)
                        && st.downloads.current.as_ref() != Some(&m.key)
                    {
                        st.downloads.pending.push_back(m.key.clone());
                    }
                }
                let added = st.downloads.pending.len() - before;
                let keys = st
                    .downloads
                    .pending
                    .iter()
                    .skip(before)
                    .cloned()
                    .collect::<Vec<_>>();
                let prior = st.persisted.tasks.clone();
                st.persisted.tasks.queue(&keys);
                if st.downloads.paused {
                    for key in &keys {
                        st.persisted.tasks.change(key, "已暂停", "队列已暂停");
                    }
                }
                if let Err(e) = st.save() {
                    st.persisted.tasks = prior;
                    st.downloads.pending.truncate(before);
                    notice(&e.to_string());
                    return;
                }
                notice(&format!("新增 {added} 个任务，可返回素材库查看"));
                pump_downloads(&app, &mut st);
            }
            "csv" | "export" | "import" | "trash" | "purge" | "restore" | "media" | "cover"
            | "info" | "thumb" => {
                if op == "export" && file.as_ref().is_some_and(|f| f.exists()) {
                    notice("请改用新文件名，以免覆盖已有迁移包");
                    return;
                }
                if chosen.iter().any(|m| {
                    st.downloads.current.as_ref() == Some(&m.key)
                        || st.downloads.pending.contains(&m.key)
                }) {
                    notice("请先等待所选作品下载完成");
                    return;
                }
                let (dirs, weak, action) = (dirs.clone(), weak.clone(), op.to_owned());
                let rows = chosen;
                wb.set_catalog_busy(true);
                notice("正在核对文件与项目…");
                v.render(&app, &st.persisted);
                std::thread::spawn(move || {
                    let result = match action.as_str() {
                        "csv" => fs::write(file.unwrap(), encode_worktable_csv(&rows))
                            .map(|_| Work::Notice("已导出公开清单".into()))
                            .map_err(|e| e.to_string()),
                        "export" => portable::write(&file.unwrap(), &rows)
                            .map(|_| {
                                Work::Notice(format!(
                                    "已导出个人包 {} 条，含私人学习稿，请妥善保管",
                                    rows.len()
                                ))
                            })
                            .map_err(|e| e.to_string()),
                        "import" => portable::read(
                            &file.unwrap(),
                            &dirs.data.join("bkcut-workbench/materials"),
                            &db.materials
                                .iter()
                                .chain(&db.trash)
                                .map(|m| m.key.clone())
                                .collect(),
                        )
                        .map(Work::Import)
                        .map_err(|e| e.to_string()),
                        _ => plan(&action, rows, &db, &dirs).map(Work::Plan),
                    };
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(app) = weak.upgrade() {
                            let wb = app.global::<BkCutWorkbench>();
                            wb.set_catalog_busy(false);
                            RESULT.with_borrow_mut(|r| *r = Some(result));
                            wb.invoke_catalog("result".into(), "".into());
                        }
                    });
                });
                return;
            }
            _ => {}
        }
        v.render(&app, &st.persisted);
    };
    app.global::<BkCutWorkbench>().on_catalog(callback);
}
thread_local! {static RESULT:RefCell<Option<Result<Work,String>>>=const{RefCell::new(None)};}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture(key: &str, files: &[String]) -> MaterialRecord {
        let site = key.split_once('-').unwrap().0;
        MaterialRecord {
            key: key.into(),
            site_code: site.into(),
            local_path: files.first().cloned().unwrap_or_default(),
            album_tail: files.iter().skip(1).cloned().collect(),
            favorite: true,
            study_draft: "城市漫步 · 私人学习稿".into(),
            fields: BTreeMap::from([
                ("title".into(), "晨光 · 上海".into()),
                ("author".into(), "小林".into()),
                ("authorId".into(), "alice".into()),
                ("likes".into(), "500".into()),
                ("width".into(), "480".into()),
                ("height".into(), "320".into()),
                ("duration".into(), "12000".into()),
                ("label".into(), "旅行".into()),
                ("note".into(), "地铁口".into()),
                ("category".into(), "城市".into()),
                (
                    "mediaType".into(),
                    if files.len() > 1 { "图集" } else { "视频" }.into(),
                ),
            ]),
            updated_at: now_ms(),
        }
    }
    #[test]
    fn private_filters_and_identity() {
        let mut a = fixture("DY-1234567890123456789", &[]);
        assert!(matches(
            &a,
            "学习稿",
            "旅行 -广告 点赞>=500 时长<13 横屏 地铁口"
        ));
        assert!(!matches(&a, "学习稿", "点赞>500"));
        assert!(!matches(&a, "全部", "-上海"));
        let mut b = a.clone();
        b.fields.insert("authorId".into(), "bob".into());
        assert_ne!(creator(&a), creator(&b));
        a.fields.insert("noMedia".into(), "1".into());
        assert!(!matches(&a, "待下载", ""));
        let public = String::from_utf8(encode_worktable_csv(&[a])).unwrap();
        assert!(!public.contains("私人学习稿") && !public.contains("地铁口"));
    }
    #[test]
    fn native_catalog_callbacks() {
        std::thread::Builder::new()
            .stack_size(32 << 20)
            .spawn(|| {
                use slint::{
                    Model,
                    platform::software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
                };
                slint::platform::set_platform(Box::new(
                    crate::agent::window::tests::NativeTestPlatform(MinimalSoftwareWindow::new(
                        RepaintBufferType::NewBuffer,
                    )),
                ))
                .unwrap();
                let app = App::new().unwrap();
                let root = std::env::temp_dir().join(short_id("catalog-native"));
                let dirs = AppDirs::under(&root);
                let mut initial = DesktopWorkbenchState::load(&dirs.data);
                let key = "DY-1234567890123456789";
                initial.persisted.materials = vec![
                    fixture(key, &[]),
                    fixture("XHS-12345678901234567890abcd", &[]),
                ];
                let state = Rc::new(RefCell::new(initial));
                super::wire(&app, dirs.clone(), state.clone());
                let wb = app.global::<BkCutWorkbench>();
                let act = |op: &str, arg: &str| wb.invoke_catalog(op.into(), arg.into());
                act("show", "");
                assert!(wb.get_managing());
                for op in ["legacy","csv","export","import"] {
                    wb.set_mat_selected_key(key.into());
                    wb.set_mat_selected_draft(op.into());
                    act(op,"simulate-reentry");
                    assert_eq!(state.borrow().persisted.materials[0].study_draft,op);
                    assert!(!wb.get_catalog_busy());
                }
                wb.set_catalog_query("旅行 点赞>=500 -广告".into());
                act("search", "");
                assert_eq!(wb.get_catalog_rows().row_count(), 2);
                act("all", "");
                act("edit", "");
                wb.set_catalog_category("周末".into());
                act("save", "");
                act("author", key);
                assert!(wb.get_catalog_summary().contains("待下载 1"));
                assert_eq!(wb.get_catalog_rows().row_count(), 1);
                act("all", "");
                act("star", "");
                act("scope", "收藏");
                assert_eq!(wb.get_catalog_rows().row_count(), 1);
                act("open", key);
                assert!(!wb.get_managing());
                wb.set_mat_selected_draft("新稿".into());
                act("show", "");
                let reopened = DesktopWorkbenchState::load(&dirs.data);
                assert!(
                    reopened
                        .persisted
                        .materials
                        .iter()
                        .all(|m| field(m, "category") == "周末" && field(m, "label") == "旅行")
                );
                assert_eq!(reopened.persisted.materials[0].study_draft, "新稿");
                for op in ["trash", "restore"] {
                    let p = {
                        let db = &state.borrow().persisted;
                        let rows = if op == "trash" {
                            &db.materials
                        } else {
                            &db.trash
                        };
                        plan(op, rows.clone(), db, &dirs).unwrap()
                    };
                    RESULT.with_borrow_mut(|r| *r = Some(Ok(Work::Plan(p))));
                    act("result", "");
                    assert!(!wb.get_catalog_prompt().is_empty());
                    act("confirm", "");
                    act("scope", if op == "trash" { "回收站" } else { "全部" });
                    assert_eq!(wb.get_catalog_rows().row_count(), 2);
                }
                assert!(
                    DesktopWorkbenchState::load(&dirs.data)
                        .persisted
                        .trash
                        .is_empty()
                );
                act("collect","");
                wb.set_intake_links("https://www.douyin.com/video/7340000000000000011 https://www.douyin.com/video/7340000000000000012".into());
                wb.set_intake_batch("summer".into());
                act("apply-source","");
                assert!(wb.get_catalog_prompt().contains("新增 2 条"));
                act("confirm","");
                act("sources","");
                act("filter-source","");
                assert_eq!(wb.get_catalog_rows().row_count(),2);
                fs::remove_dir_all(root).unwrap();
            })
            .unwrap()
            .join()
            .unwrap();
    }
    #[test]
    fn migration_cleanup_restore_and_purge() {
        let base = std::env::temp_dir().join(short_id("bkcut-catalog"));
        let dirs = AppDirs {
            data: base.join("data"),
            config: base.join("config"),
        };
        let mut st = DesktopWorkbenchState::load(&dirs.data);
        let managed = dirs.data.join("bkcut-workbench/materials");
        fs::create_dir_all(&managed).unwrap();
        let external = base.join("outside.mp4");
        fs::write(&external, b"owned by user").unwrap();
        let m = fixture(
            "DY-1234567890123456789",
            &[external.to_string_lossy().into_owned()],
        );
        let package = base.join("test.bkmat");
        let mut too_long = m.clone();
        too_long.study_draft = "测".repeat(20_001);
        assert!(portable::write(&package, &[too_long]).is_err());
        assert!(!package.exists());
        portable::write(&package, std::slice::from_ref(&m)).unwrap();
        assert!(
            plan("media", vec![m.clone()], &st.persisted, &dirs)
                .unwrap()
                .rows
                .is_empty()
        );
        let mut data = fs::read(&package).unwrap();
        let last = data.len() - 6;
        data[last] ^= 1;
        fs::write(base.join("bad"), data).unwrap();
        assert!(portable::read(&base.join("bad"), &managed, &BTreeSet::new()).is_err());
        assert_eq!(fs::read_dir(&managed).unwrap().count(), 0);
        let mut batch = portable::read(&package, &managed, &BTreeSet::new()).unwrap();
        assert!(
            portable::read(&package, &managed, &BTreeSet::from([m.key.clone()]))
                .unwrap()
                .rows
                .is_empty()
        );
        st.persisted.materials.append(&mut batch.rows);
        batch.files.clear();
        let path = st.persisted.materials[0].local_path.clone();
        for op in ["trash", "restore", "media", "trash", "purge"] {
            let mut rows = st.persisted.materials.clone();
            rows.extend(st.persisted.trash.clone());
            let p = plan(op, rows, &st.persisted, &dirs).unwrap();
            assert_eq!(p.rows.len(), 1);
            commit(&mut st, &p, &dirs).unwrap();
            st = DesktopWorkbenchState::load(&dirs.data);
            if op == "restore" {
                assert!(st.persisted.materials[0].available());
            }
            if op == "media" {
                assert!(!Path::new(&path).exists());
                assert_eq!(st.persisted.materials[0].study_draft, m.study_draft);
            }
        }
        assert!(
            external.is_file()
                && st.persisted.trash.is_empty()
                && st.persisted.materials.is_empty()
        );
    }
    #[test]
    #[ignore = "explicit cross-device fixture"]
    fn private_package_device() {
        let root = PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap());
        let video = std::env::var("BK_CUT_STUDY_CLIP").unwrap();
        let m = fixture("DY-6666666666666666666", &[video]);
        let album = fixture(
            "XHS-12345678901234567890abcd",
            &[3, 1].map(|i| {
                root.join(format!("page{i}.jpg"))
                    .to_string_lossy()
                    .into_owned()
            }),
        );
        let path = root.join(short_id("Windows") + ".bkmat");
        portable::write(&path, &[m, album]).unwrap();
        println!("wrote {}", path.display());
        if let Some(file) = std::env::var_os("BK_CUT_ANDROID_PACKAGE") {
            let imported = portable::read(
                Path::new(&file),
                &root.join("android-verified"),
                &BTreeSet::new(),
            )
            .unwrap();
            assert!(!imported.rows.is_empty());
            for m in &imported.rows {
                println!(
                    "android {} {} {} {} {}",
                    m.key,
                    m.available(),
                    bytes(m),
                    field(m, "label"),
                    m.favorite
                );
            }
            assert!(
                imported
                    .rows
                    .iter()
                    .any(|m| m.available() && !m.study_draft.is_empty())
            );
        }
    }
}
