//! All imported paths are untrusted. Recovery can only operate on this installation's own journal.
use super::*;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::io::{Cursor, Read};
type Map = BTreeMap<String, String>;
const LIMIT: usize = 32 * 1024 * 1024;
const FIELDS: [&str; 10] = [
    "batch",
    "keyword",
    "order",
    "plan",
    "task",
    "recommended",
    "score",
    "reason",
    "at",
    "file",
];
pub(in super::super) fn column(h: &str) -> Option<&'static str> {
    Some(match h {
        "batchId" | "批次" | "来源批次" => "batch",
        "关键词" | "命中关键词" | "matchedKeyword" | "matched_keyword" => "keyword",
        "来源排序" | "排序来源" | "sortMode" => "order",
        "方案" | "planId" => "plan",
        "任务" | "taskId" | "taskName" => "task",
        "来源采集时间" | "collectedAt" | "sourceAt" => "at",
        "推荐" => "recommended",
        "评分" => "score",
        "原因" => "reason",
        "work_url" | "作品地址" | "分享链接" | "链接" | "视频链接" => "url",
        "work_title" => "title",
        "platform" => "site",
        "作品ID" | "视频ID" => "id",
        "creator_nickname" | "作者" => "author",
        "profile_url" => "profile",
        "标签" => "tags",
        _ => return FIELDS[..9].iter().copied().find(|k| *k == h),
    })
}
fn origins(m: &MaterialRecord) -> Vec<Map> {
    serde_json::from_str(field(m, "origins")).unwrap_or_default()
}
fn valid(s: &Map) -> bool {
    s.iter().all(|(k, v)| {
        FIELDS.contains(&k.as_str())
            && v.encode_utf16().count() <= 256
            && !v.chars().any(char::is_control)
    }) && s
        .get("recommended")
        .is_none_or(|v| matches!(v.as_str(), "true" | "false"))
        && s.get("score")
            .is_none_or(|n| n.parse::<f64>().is_ok_and(|v| (0.0..=100.).contains(&v)))
}
fn attach(m: &mut MaterialRecord, mut s: Map) -> Result<(), String> {
    s.retain(|_, v| !v.is_empty());
    if !valid(&s) {
        return Err("来源格式错误，请核对推荐、评分或字段长度".into());
    }
    let mut a = origins(m);
    if let Some(prior) = a.iter_mut().find(|b| {
        ["batch", "keyword", "order", "file"]
            .iter()
            .all(|k| s.get(*k) == b.get(*k))
    }) {
        prior.extend(s)
    } else {
        if a.len() >= 256 {
            return Err("单条来源已达 256 条".into());
        }
        a.push(s)
    }
    m.fields
        .insert("origins".into(), serde_json::to_string(&a).unwrap());
    Ok(())
}
pub(in super::super) fn mark(m: &mut MaterialRecord, batch: &str, order: usize) {
    let _ = attach(
        m,
        Map::from([
            ("batch".into(), batch.into()),
            ("order".into(), order.to_string()),
            ("at".into(), now_ms().to_string()),
        ]),
    );
}
pub(in super::super) fn combine(m: &mut MaterialRecord, other: &MaterialRecord) {
    for s in origins(other) {
        let _ = attach(m, s);
    }
}
fn term(t: &str) -> Option<(&'static str, &str)> {
    let (name, value) = t.split_once('=')?;
    Some((
        match name {
            "批次" => "batch",
            "关键词" => "keyword",
            "排序" => "order",
            "方案" => "plan",
            "任务" => "task",
            "推荐" => "recommended",
            "文件" => "file",
            "原因" => "reason",
            "评分" => "score",
            "来源时间" => "at",
            _ => return None,
        },
        match value {
            "是" | "推荐" => "true",
            "否" | "不推荐" => "false",
            "未标记" => "",
            _ => value,
        },
    ))
}
pub(super) fn source_term(t: &str) -> bool {
    term(t).is_some()
}
pub(super) fn accepts(m: &MaterialRecord, q: &str) -> bool {
    let tests: Vec<_> = q.split_whitespace().filter_map(term).collect();
    tests.is_empty()
        || origins(m).iter().any(|s| {
            tests.iter().all(|(k, v)| {
                let raw = s.get(*k).map_or("", String::as_str).to_lowercase();
                if *k == "batch" && raw.len() == 64 && v.len() >= 12 {
                    raw.starts_with(v)
                } else if matches!(*k, "batch" | "recommended" | "score") {
                    raw == *v
                } else {
                    raw.contains(v)
                }
            })
        })
}
pub(super) fn describe(rows: &[MaterialRecord]) -> String {
    let mut count = BTreeMap::new();
    for row in rows {
        for a in origins(row) {
            let text = FIELDS
                .into_iter()
                .zip([
                    "批次",
                    "关键词",
                    "排序",
                    "方案",
                    "任务",
                    "推荐",
                    "评分",
                    "原因",
                    "来源时间",
                    "文件",
                ])
                .filter_map(|(k, label)| {
                    a.get(k).map(|v| {
                        if matches!(k, "batch" | "file") && v.len() == 64 && v.is_ascii() {
                            format!("{label}={}", &v[..12])
                        } else {
                            format!("{label}={v}")
                        }
                    })
                })
                .collect::<Vec<_>>()
                .join(" ");
            *count.entry(text).or_insert(0) += 1;
        }
    }
    let n = count.len();
    let list = count
        .into_iter()
        .take(4)
        .map(|(t, c)| format!("{} · {c}", t.chars().take(100).collect::<String>()))
        .collect::<Vec<_>>()
        .join("\n");
    format!("{n} 组来源 · 可在搜索栏组合输入 批次=春季 关键词=旅行 推荐=是\n{list}")
}
pub(super) fn manual(batch: &str, keyword: &str, order: &str) -> Map {
    Map::from([
        ("batch".into(), batch.trim().to_string()),
        ("keyword".into(), keyword.trim().to_string()),
        ("order".into(), order.trim().to_string()),
    ])
}
pub(super) fn tag(
    db: &mut PersistedWorkbench,
    keys: &BTreeSet<String>,
    mut src: Map,
) -> Result<(), String> {
    if src.values().all(String::is_empty) || keys.is_empty() {
        return Err("请选择作品并填写来源".into());
    }
    src.insert("at".into(), now_ms().to_string());
    for m in db.materials.iter_mut().filter(|m| keys.contains(&m.key)) {
        attach(m, src.clone())?
    }
    Ok(())
}
#[derive(Default)]
pub(super) struct Batch {
    rows: BTreeMap<String, MaterialRecord>,
    skipped: usize,
    duplicates: usize,
    links: Map,
    expected: BTreeMap<String, Vec<(String, u64, String)>>,
    media: BTreeMap<String, PathBuf>,
    stage: Option<portable::Incoming>,
}
fn clean_key(key: &str) -> bool {
    let (site, id) = key.split_once('-').unwrap_or_default();
    matches!(site, "DY" | "KS" | "XHS" | "IG" | "LOCAL")
        && (1..=180).contains(&id.len())
        && id
            .bytes()
            .all(|v| v.is_ascii_alphanumeric() || b"-_".contains(&v))
}
fn scalar(v: &Value) -> String {
    match v {
        Value::String(s) => s.trim().into(),
        Value::Number(_) | Value::Bool(_) => v.to_string(),
        _ => String::new(),
    }
}
fn fields(v: &Value) -> Map {
    v.as_object()
        .into_iter()
        .flatten()
        .filter_map(|(k, v)| {
            let value = scalar(v);
            (!value.is_empty()).then(|| (k.clone(), value))
        })
        .collect()
}
fn imported(
    key: &str,
    mut data: Map,
    personal: &Value,
    draft: String,
    review: bool,
) -> Result<MaterialRecord, String> {
    let (code, id) = key.split_once('-').ok_or("旧库编号无效")?;
    if !clean_key(key) || data.get("id").is_some_and(|i| i != id) {
        return Err("作品标识不一致".into());
    }
    data.insert("id".into(), id.into());
    data.insert(
        "site".into(),
        match code {
            "DY" => "抖音",
            "KS" => "快手",
            "XHS" => "小红书",
            "IG" => "Instagram",
            _ => "本地",
        }
        .into(),
    );
    let mut f = portable::safe_meta(code, &data);
    for k in ["noCover", "noMedia", "label", "note", "category"] {
        let mut v = scalar(&personal[k]);
        if v == "true" {
            v = "1".into()
        }
        if !v.is_empty() && v != "false" {
            f.insert(k.into(), v);
        }
    }
    if !f.contains_key("url")
        && let Some(link) = download::canonical(code, id, false)
    {
        f.insert("url".into(), link);
    }
    f.insert("offline".into(), "1".into());
    if review {
        f.insert("review".into(), "1".into());
    }
    let mut row = MaterialRecord {
        key: key.into(),
        site_code: code.into(),
        local_path: String::new(),
        album_tail: vec![],
        favorite: personal["star"] == true,
        study_draft: draft,
        fields: f,
        updated_at: now_ms(),
    };
    if let Some(list) = personal["sources"].as_array() {
        for src in list {
            let mut s = fields(src);
            s.retain(|k, _| FIELDS.contains(&k.as_str()));
            attach(&mut row, s)?;
        }
    }
    Ok(row)
}
impl Batch {
    fn expect(&mut self, key: &str, media: &Value) {
        if !clean_key(key) {
            return;
        }
        let num = |v: &Value| scalar(v).parse().unwrap_or(0u64);
        let list = if let Some(pages) = media["pages"]
            .as_array()
            .or_else(|| media["album"].as_array())
        {
            pages
                .iter()
                .enumerate()
                .map(|(i, p)| {
                    let name = if p["file"].is_string() {
                        scalar(&p["file"])
                    } else {
                        format!("{:03}.{}", i + 1, scalar(&p["ext"]))
                    };
                    (name, num(&p["bytes"]), scalar(&p["sha256"]))
                })
                .collect()
        } else {
            let mut name = scalar(&media["file"]);
            if name.is_empty() {
                let recovery = scalar(&media["recovery"]);
                name = if recovery.len() == 8 {
                    format!("{key}.restored-{recovery}.mp4")
                } else if media["alternate"] == true {
                    format!("{key}.source.mp4")
                } else {
                    format!("{key}.mp4")
                };
            }
            vec![(name, num(&media["bytes"]), scalar(&media["sha256"]))]
        };
        if !list.is_empty() && list.len() <= 256 && list.iter().all(|(_, n, _)| *n > 0) {
            self.expected.insert(key.into(), list);
        }
    }
    pub(super) fn stage(mut self, root: &Path, db: &PersistedWorkbench) -> Result<Self, String> {
        let mut copy = portable::Incoming {
            rows: vec![],
            files: vec![],
        };
        let mut used = BTreeSet::new();
        let mut total = 0u64;
        let io = |e: std::io::Error| e.to_string();
        for (key, parts) in &self.expected {
            let Some(row) = self.rows.get_mut(key) else {
                continue;
            };
            if field(row, "noMedia") == "1"
                || db.trash.iter().any(|r| r.key == *key)
                || db.materials.iter().any(|r| {
                    r.key == *key && (!r.local_path.is_empty() || field(r, "noMedia") == "1")
                })
            {
                continue;
            }
            let selected = parts
                .iter()
                .map(|(n, _, _)| self.media.get(n.rsplit(['/', '\\']).next().unwrap_or("")))
                .collect::<Option<Vec<_>>>();
            let Some(selected) = selected else { continue };
            fs::create_dir_all(root).map_err(io)?;
            let mut names = vec![];
            for (src, (_, n, hash)) in selected.into_iter().zip(parts) {
                if !used.insert(src) {
                    return Err("同一原片匹配多个作品，请分批迁移".into());
                }
                total = total.saturating_add(*n);
                if total > 8_589_934_592 || src.metadata().map_err(io)?.len() != *n {
                    return Err("旧原件大小不符，或超过 8 GiB".into());
                }
                let dest = root.join(format!(
                    "{}.{}",
                    short_id("asset"),
                    src.extension().unwrap().to_string_lossy()
                ));
                let mut writer = fs::File::create_new(&dest).map_err(io)?;
                copy.files.push(dest.clone());
                let mut reader = fs::File::open(src).map_err(io)?;
                let mut digest = Sha256::new();
                let mut buf = [0u8; 65536];
                let mut left = *n;
                while left > 0 {
                    let len = left.min(buf.len() as u64) as usize;
                    reader.read_exact(&mut buf[..len]).map_err(io)?;
                    digest.update(&buf[..len]);
                    writer.write_all(&buf[..len]).map_err(io)?;
                    left -= len as u64;
                }
                writer.sync_all().map_err(io)?;
                if !hash.is_empty()
                    && !format!("{:x}", digest.finalize()).eq_ignore_ascii_case(hash)
                {
                    return Err("旧原件摘要不匹配，未导入".into());
                }
                names.push(dest.to_string_lossy().into_owned());
            }
            row.local_path = names.remove(0);
            row.album_tail = names;
            row.fields.insert(
                "bytes".into(),
                parts.iter().map(|p| p.1).sum::<u64>().to_string(),
            );
            row.fields.insert(
                "albumSizes".into(),
                parts
                    .iter()
                    .map(|p| p.1.to_string())
                    .collect::<Vec<_>>()
                    .join(","),
            );
            row.fields.remove("review");
        }
        self.stage = Some(copy);
        Ok(self)
    }
    fn add(&mut self, mut row: MaterialRecord, file: &str) -> Result<(), String> {
        if self.rows.len() + self.skipped + self.duplicates >= 10000 {
            return Err("请每次导入不超过一万条".into());
        }
        let mut s = Map::new();
        for k in &FIELDS[..9] {
            if let Some(v) = row.fields.remove(*k) {
                s.insert(k.to_string(), v);
            }
        }
        if !file.is_empty() {
            s.entry("batch".into()).or_insert_with(|| file.into());
            s.insert("file".into(), file.into());
            if !valid(&s) {
                self.skipped += 1;
                return Ok(());
            }
            attach(&mut row, s)?;
        }
        if let Some(v) = row.fields.get_mut("url") {
            let link = download::public_link(&row.site_code, v).unwrap_or_default();
            if link != *v && !v.is_empty() {
                self.links.insert(row.key.clone(), v.clone());
                *v = link;
            }
        }
        if let Some(prior) = self.rows.get_mut(&row.key) {
            self.duplicates += 1;
            for src in origins(&row) {
                attach(prior, src)?;
            }
            if !row.study_draft.is_empty() {
                prior.study_draft = row.study_draft;
            }
            prior.favorite |= row.favorite;
            for (k, v) in row.fields {
                prior.fields.entry(k).or_insert(v);
            }
        } else {
            self.rows.insert(row.key.clone(), row);
        }
        Ok(())
    }
    pub(super) fn collect(raw: &str, mut src: Map) -> Result<Self, String> {
        let mut batch = Self::default();
        if src.get("batch").is_none_or(String::is_empty) {
            src.insert("batch".into(), format!("采集-{}", now_ms()));
        }
        src.insert("at".into(), now_ms().to_string());
        for (site, label, id, url) in share_links(raw) {
            if url::Url::parse(&url)
                .ok()
                .is_some_and(|u| download::profile(&site, &u).is_some())
            {
                batch.skipped += 1;
                continue;
            }
            let key = format!("{site}-{id}");
            let mut m = MaterialRecord {
                key,
                site_code: site,
                local_path: String::new(),
                album_tail: vec![],
                favorite: false,
                study_draft: String::new(),
                updated_at: now_ms(),
                fields: Map::from([
                    ("url".into(), url),
                    ("id".into(), id.clone()),
                    ("site".into(), label.clone()),
                    ("title".into(), format!("{label}作品 {id}")),
                ]),
            };
            attach(&mut m, src.clone())?;
            batch.add(m, "")?;
        }
        if batch.rows.is_empty() {
            Err("没有可收录的作品链接，主页请在平台窗口批选".into())
        } else {
            Ok(batch)
        }
    }
    pub(super) fn preview(&self, db: &PersistedWorkbench) -> String {
        let existing: BTreeSet<_> = db
            .materials
            .iter()
            .chain(&db.trash)
            .map(|m| &m.key)
            .collect();
        let old = self.rows.keys().filter(|k| existing.contains(k)).count();
        let review = self
            .rows
            .values()
            .filter(|m| field(m, "review") == "1" && !existing.contains(&m.key))
            .count();
        format!(
            "离线收录 · 新增 {} 条 · 已有 {old} 条 · 重复 {} 行 · 跳过 {} 条 · 待核对 {review} 条 · 匹配原件 {}/{} 个。保留本机文件与学习稿，旧路径和任务不自动恢复。",
            self.rows.len() - old,
            self.duplicates,
            self.skipped,
            self.stage.as_ref().map_or(0, |s| s.files.len()),
            self.media.len()
        )
    }
    pub(super) fn apply(mut self, st: &mut DesktopWorkbenchState) -> Result<String, String> {
        let mut db = st.persisted.clone();
        let mut rows = self.rows;
        let total = rows.len();
        let mut changed = 0;
        for m in &db.trash {
            if rows
                .remove(&m.key)
                .is_some_and(|r| !r.local_path.is_empty())
            {
                return Err("作品已回收，请重新导入".into());
            }
        }
        for m in &mut db.materials {
            if let Some(row) = rows.remove(&m.key) {
                for s in origins(&row) {
                    attach(m, s)?;
                }
                if !row.local_path.is_empty() {
                    if !m.local_path.is_empty() || field(m, "noMedia") == "1" {
                        return Err("作品已变化，请重新导入".into());
                    }
                    m.local_path = row.local_path.clone();
                    m.album_tail = row.album_tail.clone();
                    if field(m, "review") == "1" {
                        m.fields.remove("review");
                    }
                    for k in ["bytes", "albumSizes"] {
                        m.fields.insert(k.into(), field(&row, k).into());
                    }
                }
                if m.study_draft.is_empty() {
                    m.study_draft = row.study_draft;
                }
                m.favorite |= row.favorite;
                for (k, v) in row.fields {
                    if !matches!(
                        k.as_str(),
                        "review" | "noMedia" | "noCover" | "offline" | "origins"
                    ) {
                        m.fields.entry(k).or_insert(v);
                    }
                }
                changed += 1;
            }
        }
        let count = rows.len();
        db.materials.extend(rows.into_values());
        let skipped = self.skipped + total.saturating_sub(count + changed);
        let summary = format!(
            "离线导入 · 新增 {count} · 合并 {changed} · 重复 {} · 跳过 {skipped}",
            self.duplicates
        );
        db.tasks.capture("", count + changed, &summary);
        let prior = st.downloads.links.clone();
        for (k, v) in self.links {
            st.downloads.links.insert(k, v);
        }
        if let Err(e) = save(st, db) {
            st.downloads.links = prior;
            return Err(e);
        }
        if let Some(mut stage) = self.stage.take() {
            stage.files.clear();
        }
        Ok(format!(
            "已新增 {count} 条 · 合并 {changed} 条 · 未启动下载"
        ))
    }
}

fn json_value(s: &str) -> Result<Value, String> {
    if s.is_empty() {
        return Ok(json!({}));
    }
    serde_json::from_str(s).map_err(|_| "旧库记录无效".into())
}
fn database(path: &Path, out: &mut Batch, file: &str) -> Result<(), String> {
    use rusqlite::{Connection, OpenFlags};
    let db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)
        .map_err(|_| "无法打开旧库，请选择完整数据库副本")?;
    db.execute_batch("PRAGMA trusted_schema=OFF; PRAGMA query_only=ON;")
        .map_err(|_| "无法启用只读模式")?;
    let mut stmt=db.prepare("SELECT work_key,coalesce(metadata,''),coalesce(media,''),coalesce(personal,''),coalesce(draft,''),queued IS NOT NULL OR review IS NOT NULL FROM works LIMIT 10001").map_err(|_|"请选择参考项目 materials.db 完整副本")?;
    let mut rows = stmt.query([]).map_err(|_| "旧库读取失败")?;
    while let Some(r) = rows.next().map_err(|_| "旧库记录无法读取")? {
        let col = |i: usize| {
            r.get::<_, String>(i)
                .map_err(|_| "旧库字段无效".to_string())
        };
        let key = col(0)?;
        let mut data = fields(&json_value(&col(1)?)?);
        let media = col(2)?;
        let info = json_value(&media)?;
        data.extend(fields(&info));
        let p = json_value(&col(3)?)?;
        if p["trash"].as_i64().unwrap_or_default() > 0 {
            out.skipped += 1;
            continue;
        }
        out.expect(&key, &info);
        let review = r.get::<_, bool>(5).unwrap_or(true) || !media.is_empty();
        match imported(&key, data, &p, col(4)?, review) {
            Ok(m) => out.add(m, file)?,
            Err(_) => out.skipped += 1,
        }
    }
    Ok(())
}
fn xml(raw: &str, out: &mut Batch, file: &str) -> Result<(), String> {
    let doc = roxmltree::Document::parse(raw).map_err(|_| "旧偏好文件损坏")?;
    if !doc.root_element().has_tag_name("map") {
        return Err("不支持的偏好文件".into());
    }
    let mut entries = BTreeMap::new();
    for n in doc.root_element().children().filter(|n| n.is_element()) {
        let name = n.attribute("name").unwrap_or_default();
        let (kind, key) = name.split_once(':').unwrap_or(("draft", name));
        if !clean_key(key)
            || !matches!(
                kind,
                "draft" | "work" | "item" | "missing" | "queue" | "personal" | "review"
            )
        {
            continue;
        }
        let values = entries.entry(key).or_insert_with(Map::new);
        values.insert(kind.into(), n.text().unwrap_or_default().to_string());
    }
    for (key, mut values) in entries {
        let mut get = |k: &str| json_value(&values.remove(k).unwrap_or_default());
        let mut meta = fields(&get("work")?);
        let media = get("item")?;
        meta.extend(fields(&media));
        let p = get("personal")?;
        if p["trash"].as_i64().unwrap_or_default() > 0 {
            out.skipped += 1;
            continue;
        }
        out.expect(key, &media);
        let check = media.get("bytes").is_some()
            || media.get("file").is_some()
            || media.get("album").is_some()
            || ["missing", "queue", "review"]
                .iter()
                .any(|k| values.contains_key(*k));
        match imported(
            key,
            meta,
            &p,
            values.remove("draft").unwrap_or_default(),
            check,
        ) {
            Ok(m) => out.add(m, file)?,
            Err(_) => out.skipped += 1,
        }
    }
    Ok(())
}
fn manifest(raw: &str, out: &mut Batch, file: &str) -> Result<(), String> {
    let doc = json_value(raw)?;
    if let Some(rows) = doc["materials"].as_array() {
        for row in rows {
            let old: MaterialRecord =
                serde_json::from_value(row.clone()).map_err(|_| "工作台记录格式无效")?;
            let p = json!({"star":old.favorite,"sources":origins(&old)});
            if !old.local_path.is_empty() {
                let mut media = json!({"file":old.local_path,"bytes":field(&old,"bytes"),"sha256":field(&old,"sha256")});
                if !old.album_tail.is_empty() {
                    let sizes = field(&old, "albumSizes").split(',').collect::<Vec<_>>();
                    media["album"] = Value::Array(
                        old.paths()
                            .iter()
                            .enumerate()
                            .map(|(i, p)| json!({"file":p,"bytes":sizes.get(i)}))
                            .collect(),
                    );
                }
                out.expect(&old.key, &media);
            }
            let record = imported(
                &old.key,
                old.fields,
                &p,
                old.study_draft,
                !old.local_path.is_empty()
                    || doc["download_queue"]
                        .as_array()
                        .is_some_and(|q| q.iter().any(|k| k == &old.key)),
            )?;

            out.add(record, file)?;
        }
    } else {
        let rows = doc["works"]
            .as_array()
            .or_else(|| doc["items"].as_array())
            .ok_or("未找到作品清单")?;
        for row in rows {
            let f = fields(row);
            let site = match f.get("site").map(String::as_str).unwrap_or_default() {
                "抖音" => "DY",
                "快手" => "KS",
                "小红书" => "XHS",
                "Instagram" | "Ins" => "IG",
                v => v,
            };
            let key = format!("{}-{}", site, f.get("id").map(String::as_str).unwrap_or(""));
            match imported(&key, f, &Value::Null, String::new(), false) {
                Ok(m) => out.add(m, file)?,
                Err(_) => out.skipped += 1,
            }
        }
    }
    Ok(())
}
pub(super) fn load(paths: Vec<PathBuf>) -> Result<Batch, String> {
    if paths.len() > 288 {
        return Err("每次最多选择 288 个文件".into());
    }
    let mut total = 0usize;
    let mut out = Batch::default();
    for path in paths {
        let ext = path
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        if portable::ext_ok(&ext) {
            let name = path
                .file_name()
                .unwrap_or_default()
                .to_string_lossy()
                .into_owned();
            if out.media.insert(name, path).is_some() {
                return Err("同名原件请分批选择".into());
            }
            continue;
        }
        let mut bytes = Vec::new();
        fs::File::open(&path)
            .and_then(|f| f.take((LIMIT + 1) as u64).read_to_end(&mut bytes))
            .map_err(|_| "无法读取旧库")?;
        total += bytes.len();
        if bytes.len() > LIMIT || total > LIMIT * 2 {
            return Err("单文件上限 32 MiB，请分批导入".into());
        }
        let file = format!("{:x}", Sha256::digest(&bytes));
        if ext == "db" || ext == "sqlite" {
            database(&path, &mut out, &file)?;
            continue;
        }
        let mut kind = ext;
        if bytes.starts_with(b"PK") {
            let mut archive = zip::ZipArchive::new(Cursor::new(bytes)).map_err(|_| "压缩包无效")?;
            let name = archive
                .file_names()
                .find(|s| *s == "manifest.json")
                .or_else(|| {
                    archive
                        .file_names()
                        .find(|s| s.ends_with(".csv") && !s.contains(['/', '\\']))
                })
                .ok_or("包内没有作品清单")?
                .to_owned();
            let mut data = vec![];
            archive
                .by_name(&name)
                .map_err(|_| "压缩包目录无效")?
                .take((LIMIT + 1) as u64)
                .read_to_end(&mut data)
                .map_err(|_| "清单解压失败")?;
            if data.len() > LIMIT {
                return Err("压缩包清单过大".into());
            }
            kind = if name.ends_with(".csv") {
                "csv"
            } else {
                "json"
            }
            .into();
            bytes = data;
        }
        let raw = std::str::from_utf8(&bytes)
            .map_err(|_| "请选择 UTF-8 清单")?
            .trim_start_matches('\u{feff}');
        match kind.as_str() {
            "xml" => xml(raw, &mut out, &file)?,
            "json" => manifest(raw, &mut out, &file)?,
            "csv" => {
                for m in parse_worktable_csv(raw)? {
                    out.add(m, &file)?
                }
            }
            _ => return Err("请选择 CSV、ZIP、DB、XML 或工作台 JSON".into()),
        }
    }
    if out.rows.is_empty() {
        return Err("没有可导入的作品，已跳过无效或已回收的记录".into());
    }
    Ok(out)
}

#[derive(Default, PartialEq)]
pub(super) struct Audit {
    files: BTreeMap<String, (u64, std::time::SystemTime)>,
    gone: BTreeSet<String>,
    pub(super) report: String,
}
pub(super) fn audit(db: &PersistedWorkbench, dirs: &AppDirs) -> Result<Audit, String> {
    let mut plan = Audit::default();
    let all: Vec<_> = db.materials.iter().chain(&db.trash).collect();
    let refs: BTreeSet<_> = all
        .iter()
        .flat_map(|m| assets(m))
        .map(|(_, p)| p)
        .chain(db.bgm_tracks.iter().map(|b| b.path.clone()))
        .filter_map(|s| fs::canonicalize(s).ok())
        .collect();
    let projects: Vec<_> = db
        .quick_projects
        .iter()
        .map(|p| p.path.clone())
        .chain(
            Api::with_dirs(dirs.clone(), Arc::new(|_| {}))
                .recents()
                .into_iter()
                .map(|p| p.path),
        )
        .collect();
    for f in &db.catalog_cleanup {
        if matches!(Path::new(f).try_exists(), Ok(false)) {
            plan.gone.insert(f.clone());
            continue;
        }
        if !owned(f, dirs) || fs::canonicalize(f).is_ok_and(|p| refs.contains(&p)) {
            continue;
        }
        if !concat_footage::material::references(
            &resolve_projects_dir(dirs),
            &projects,
            std::slice::from_ref(f),
        )?
        .is_empty()
        {
            continue;
        }
        if let Ok(meta) = fs::metadata(f)
            && let Ok(at) = meta.modified()
        {
            plan.files.insert(f.clone(), (meta.len(), at));
        }
    }
    let mut unknown = 0;
    let mut space = 0;
    let root = dirs.data.join("bkcut-workbench/materials");
    let mut pending = vec![root];
    while let Some(dir) = pending.pop() {
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_symlink() {
                    continue;
                }
                if path.is_dir() {
                    pending.push(path);
                    continue;
                }
                if !db
                    .catalog_cleanup
                    .contains(&path.to_string_lossy().to_string())
                    && fs::canonicalize(&path).is_ok_and(|f| !refs.contains(&f))
                {
                    unknown += 1;
                    space += path.metadata().map_or(0, |m| m.len());
                }
            }
        }
    }
    let needs = all.iter().filter(|m| needs_review(m)).count();
    plan.report = format!(
        "库内 {} 条 · 回收站 {} 条 · 待核对 {needs} 条 · 未归档 {unknown} 个（{}，保留）\n清理日志 {} 条 · 已完成 {} 条 · 可重试 {} 个文件（{}）",
        db.materials.len(),
        db.trash.len(),
        size(space),
        db.catalog_cleanup.len(),
        plan.gone.len(),
        plan.files.len(),
        size(plan.files.values().map(|p| p.0).sum())
    );
    Ok(plan)
}
pub(super) fn needs_review(m: &MaterialRecord) -> bool {
    matches!(field(m, "review"), "1" | "conflict") || (!m.local_path.is_empty() && !m.available())
}
pub(super) fn resume(
    st: &mut DesktopWorkbenchState,
    dirs: &AppDirs,
    check: &Audit,
) -> Result<String, String> {
    if st.downloads.current.is_some()
        || !st.downloads.pending.is_empty()
        || &audit(&st.persisted, dirs)? != check
    {
        return Err("文件或任务已变化，请再次检查".into());
    }
    let mut db = st.persisted.clone();
    for f in &check.gone {
        db.catalog_cleanup.remove(f);
    }
    let mut count = 0;
    // A stale plan must fail before the first irreversible side effect.
    storage::verify_revision(&st.store_file, st.revision.get()).map_err(|e| e.to_string())?;
    for f in check.files.keys() {
        if owned(f, dirs) && fs::remove_file(f).is_ok() {
            db.catalog_cleanup.remove(f);
            count += 1;
        }
    }
    save(st, db)?;
    Ok(format!(
        "已核销 {} 条 · 重新清理 {count} 个文件 · 未归档文件已保留",
        check.gone.len()
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    #[ignore = "explicit old media and db"]
    fn selected_originals_and_album() {
        let base = PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap());
        let dir = base.join("paired");
        let root = base.join(short_id("paired-test"));
        let mut st = DesktopWorkbenchState::load(&root);
        let get = || {
            fs::read_dir(&dir)
                .unwrap()
                .map(|d| d.unwrap().path())
                .collect()
        };
        let dest = root.join("bkcut-workbench/materials");
        let batch = load(get()).unwrap().stage(&dest, &st.persisted).unwrap();
        assert_eq!(batch.stage.as_ref().unwrap().files.len(), 3);
        drop(batch);
        assert!(fs::read_dir(&dest).unwrap().next().is_none());
        let batch = load(get()).unwrap().stage(&dest, &st.persisted).unwrap();
        println!("{}", batch.preview(&st.persisted));
        batch.apply(&mut st).unwrap();
        let reopened = DesktopWorkbenchState::load(&root);
        let items = &reopened.persisted.materials;
        assert_eq!(items.len(), 2);
        assert!(items.iter().all(MaterialRecord::available));
        assert_eq!(items[1].album_tail.len(), 1);
        for (p, file) in items[1].paths().iter().zip(["001.jpg", "002.jpg"]) {
            assert_eq!(fs::read(p).unwrap(), fs::read(dir.join(file)).unwrap())
        }
        assert_eq!(
            fs::read(&items[0].local_path).unwrap(),
            fs::read(dir.join(format!("{}.mp4", items[0].key))).unwrap()
        );
        assert!(items.iter().all(|m| !needs_review(m)));
        let batch = load(get())
            .unwrap()
            .stage(&dest, &reopened.persisted)
            .unwrap();
        assert!(batch.stage.unwrap().files.is_empty());
    }
    #[test]
    fn source_conditions_share_one_origin() {
        let text = "https://www.douyin.com/video/7340000000000000001 https://www.douyin.com/video/7340000000000000001 https://www.douyin.com/video/7340000000000000002";
        let mut batch = Batch::collect(text, manual("spring", "travel", "")).unwrap();
        assert_eq!(batch.rows.len(), 2);
        let row = batch.rows.values_mut().next().unwrap();
        attach(row, manual("winter", "food", "")).unwrap();
        assert!(matches(row, "全部", "批次=spring 关键词=travel"));
        assert!(!matches(row, "全部", "批次=spring 关键词=food"));
        assert!(
            !String::from_utf8(encode_worktable_csv(std::slice::from_ref(row)))
                .unwrap()
                .contains("spring")
        );
    }
    #[test]
    fn audit_keeps_unassigned_and_live_files() {
        let root = std::env::temp_dir().join(short_id("catalog-journal"));
        let dirs = AppDirs::under(&root);
        let mut st = DesktopWorkbenchState::load(&dirs.data);
        let dir = dirs.data.join("bkcut-workbench/materials");
        fs::create_dir_all(&dir).unwrap();
        let f = |n: &str| dir.join(n).to_string_lossy().to_string();
        let orphan = f("unused.mp4");
        let retry = f("retry.mp4");
        let live = f("live.mp4");
        for path in [&orphan, &retry, &live] {
            fs::write(path, b"test").unwrap();
        }
        let mut row = imported(
            "DY-7340000000000000001",
            Map::new(),
            &Value::Null,
            String::new(),
            false,
        )
        .unwrap();
        row.local_path = live.clone();
        st.persisted.materials.push(row);
        st.persisted
            .catalog_cleanup
            .extend([retry.clone(), live.clone(), f("already-gone")]);
        st.save().unwrap();
        let mut st = DesktopWorkbenchState::load(&dirs.data);
        let plan = audit(&st.persisted, &dirs).unwrap();
        assert_eq!(plan.files.len(), 1);
        assert_eq!(plan.gone.len(), 1);
        // A different writer has re-imported the file without changing its bytes.
        let mut other = DesktopWorkbenchState::load(&dirs.data);
        let mut added = other.persisted.materials[0].clone();
        added.key = "LOCAL-reimport".to_owned();
        added.local_path = retry.clone();
        other.persisted.materials.push(added);
        other.save().unwrap();
        assert!(resume(&mut st, &dirs, &plan).is_err());
        assert_eq!(fs::read(&retry).unwrap(), b"test");
        other.persisted.materials.pop();
        other.save().unwrap();
        let mut st = DesktopWorkbenchState::load(&dirs.data);
        fs::write(&retry, b"changed").unwrap();
        assert!(resume(&mut st, &dirs, &plan).is_err());
        let plan = audit(&st.persisted, &dirs).unwrap();
        println!("{}", plan.report);
        resume(&mut st, &dirs, &plan).unwrap();
        assert!(
            !Path::new(&retry).exists() && Path::new(&live).exists() && Path::new(&orphan).exists()
        );
        assert_eq!(
            DesktopWorkbenchState::load(&dirs.data)
                .persisted
                .catalog_cleanup
                .len(),
            1
        );
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    #[ignore = "explicit shared device fixtures"]
    fn import_reference_store_and_reopen() {
        let base = PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap());
        let files = || {
            [
                "batch.csv",
                "materials.db",
                "library.xml",
                "study_drafts.xml",
                "workbench.json",
                "manifest.zip",
            ]
            .map(|n| base.join("samples").join(n))
            .to_vec()
        };
        let root = base.join(short_id("test-db"));
        let mut st = DesktopWorkbenchState::load(&root);
        for i in 0..2 {
            let batch = load(files()).unwrap();
            println!("{}", batch.preview(&st.persisted));
            batch.apply(&mut st).unwrap();
            st = DesktopWorkbenchState::load(&root);
            assert_eq!(st.persisted.materials.len(), 6);
            assert!(st.downloads.pending.is_empty());
            let rows = &st.persisted.materials;
            assert_eq!(rows.iter().filter(|m| needs_review(m)).count(), 3);
            assert_eq!(rows[2].study_draft, "来自旧库的学习稿");
            assert_eq!(rows[3].study_draft, "林间草稿");
            assert!(rows[2].favorite && rows[4].favorite);
            assert_eq!(origins(&rows[0]).len(), 2);
            assert!(matches(&rows[0], "全部", "批次=spring 推荐=是"));
            assert!(!matches(&rows[0], "全部", "关键词=food 推荐=是"));
            assert!(
                !serde_json::to_string(rows)
                    .unwrap()
                    .contains("old-private-location")
            );
            if i == 0 {
                st.persisted.materials[2].study_draft = "来自旧库的学习稿".into();
                st.save().unwrap();
            }
        }
        let package = base.join(short_id("Sources") + ".bkmat");
        portable::write(&package, &st.persisted.materials).unwrap();
        let loaded = portable::read(&package, &root, &BTreeSet::new()).unwrap();
        assert_eq!(origins(&loaded.rows[0]).len(), 2);
        if let Some(pkg) = std::env::var_os("BK_CUT_INTAKE_ANDROID") {
            let loaded = portable::read(Path::new(&pkg), &root, &BTreeSet::new()).unwrap();
            let row = loaded
                .rows
                .iter()
                .find(|m| m.key == "DY-7340000000000000001")
                .unwrap();
            assert!(matches(row, "全部", "批次=spring 关键词=travel 推荐=是"));
            assert!(!matches(row, "全部", "批次=winter 推荐=是"));
            println!(
                "Android -> Windows {} rows, {} sources on first work",
                loaded.rows.len(),
                origins(row).len()
            );
        }
    }
}
