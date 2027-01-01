// SPDX-License-Identifier: AGPL-3.0-or-later
//! Same project sidecar and UTF-8 fingerprints as Android ProjectCopies.
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::fs::{self, File};
use std::io::{ErrorKind, Write};
use std::path::Path;

fn hash(s: &str) -> String {
    format!("{:x}", Sha256::digest(s.as_bytes()))
}
fn flat(s: &str) -> String {
    s.replace(['\r', '\n'], "")
}
fn valid(s: &str) -> bool {
    !s.trim().is_empty() && s.encode_utf16().count() <= 65536
}

#[derive(Default, Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub(super) struct Row {
    pub source: String,
    pub text: String,
    #[serde(default, rename = "ref")]
    pub reference: String,
    #[serde(default)]
    pub group: String,
    #[serde(default)]
    pub episode: u32,
}
impl Row {
    pub fn new(source: &str, text: &str, reference: &str) -> Self {
        Self {
            source: source.into(),
            text: text.into(),
            reference: reference.into(),
            ..Default::default()
        }
    }
    pub fn external(&self) -> bool {
        matches!(self.source.as_str(), "素材" | "字幕" | "文本" | "文案包")
    }
    pub fn label(&self) -> &str {
        match self.source.as_str() {
            "手动" => "手写",
            "AI" => "AI 生成",
            "导入" | "文案包" => "TXT 导入",
            "字幕" => "工程字幕",
            "文本" => "工程文本",
            s if s.starts_with("版本 ") => "工程版本",
            s => s,
        }
    }
    pub fn id(&self) -> String {
        if self.external() {
            format!(
                "external:{}",
                hash(&format!(
                    "{}\0{}\0{}",
                    self.source, self.reference, self.text
                ))
            )
        } else {
            hash(&self.text)
        }
    }
    fn mirror(&self) -> String {
        format!("mirror:{}", hash(&flat(&self.text)))
    }
    pub fn meta(&self) -> String {
        let series = if self.group.is_empty() {
            String::new()
        } else {
            format!("{} · 第 {} 条    ", self.group, self.episode)
        };
        format!(
            "{series}{}    {} 字",
            self.label(),
            self.text.chars().count()
        )
    }
}
pub(super) fn candidates(id: &str, body: &str) -> Vec<Row> {
    let mut result = vec![];
    let mut part = String::new();
    let mut i = 0;
    for line in body.split_inclusive('\n').chain(["<<<下一稿>>>"]) {
        if line.trim() == "<<<下一稿>>>" {
            if !part.trim().is_empty() {
                result.push(Row::new("AI", part.trim(), &format!("ai:{id}:{i}")));
            }
            i += 1;
            part.clear();
        } else {
            part.push_str(line);
        }
    }
    result
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub(super) struct Book {
    format: u32,
    pub rows: Vec<Row>,
    #[serde(default)]
    pub groups: BTreeMap<String, u32>,
    #[serde(default)]
    excluded: BTreeSet<String>,
    #[serde(default)]
    hidden: BTreeSet<String>,
}

impl Default for Book {
    fn default() -> Self {
        Self {
            format: 1,
            rows: vec![],
            groups: BTreeMap::new(),
            excluded: BTreeSet::new(),
            hidden: BTreeSet::new(),
        }
    }
}

impl Book {
    fn decode(bytes: &[u8]) -> Result<Self, String> {
        let bad = "文案库格式异常，已保留原文件".to_owned();
        let mut book = if bytes.iter().find(|b| !b.is_ascii_whitespace()) == Some(&b'[') {
            Self {
                rows: serde_json::from_slice(bytes).map_err(|_| bad.clone())?,
                ..Self::default()
            }
        } else {
            serde_json::from_slice(bytes).map_err(|_| bad.clone())?
        };
        if book.format != 1 {
            return Err(bad);
        }
        let mut seen = HashSet::new();
        book.rows.retain_mut(|r| {
            if r.external() {
                r.source = "摘录".into();
            }
            if !r.group.is_empty() {
                let n = book.groups.entry(r.group.clone()).or_default();
                *n = (*n).max(r.episode);
            }
            seen.insert(r.text.clone())
        });
        Ok(book)
    }
    pub fn put(&mut self, mut row: Row, replace: Option<&Row>) -> Result<Row, String> {
        if !valid(&row.text) || row.external() {
            return Err("请填写 1 至 65536 字的文案".into());
        }
        if row.group.encode_utf16().count() > 24
            || matches!(row.group.as_str(), "全部分组" | "未分组")
        {
            return Err("请更换组名，最长 24 字".into());
        }
        let at = replace
            .map(|old| {
                self.rows
                    .iter()
                    .position(|r| r == old)
                    .ok_or("文案已变动，请重新选择")
            })
            .transpose()?;
        if self
            .rows
            .iter()
            .enumerate()
            .any(|(i, r)| Some(i) != at && r.text == row.text)
        {
            return Err("已有相同文案，请直接选择".into());
        }
        row.episode = if row.group.is_empty() {
            0
        } else if let Some(old) = replace.filter(|r| r.group == row.group) {
            old.episode
        } else {
            let n = self.groups.entry(row.group.clone()).or_default();
            *n = n.checked_add(1).ok_or("分组编号已满")?;
            *n
        };
        if let Some(i) = at {
            self.excluded
                .extend([self.rows[i].id(), self.rows[i].mirror()]);
            self.rows[i] = row.clone();
        } else {
            self.rows.insert(0, row.clone());
        }
        self.include(&row);
        Ok(row)
    }
    fn include(&mut self, r: &Row) {
        self.excluded.remove(&r.id());
        self.excluded.remove(&r.mirror());
    }
    pub fn merge(&mut self, rows: Vec<Row>, history: bool) {
        let mut seen: HashSet<_> = self.rows.iter().map(|r| r.text.clone()).collect();
        let mut added = vec![];
        for r in rows {
            if valid(&r.text)
                && !r.external()
                && (!history || !self.excluded.contains(&r.id()))
                && seen.insert(r.text.clone())
            {
                self.include(&r);
                added.push(r);
            }
        }
        self.rows.splice(..0, added);
    }
    pub fn remove(&mut self, row: &Row) -> Result<usize, String> {
        if row.external() {
            self.hidden.insert(row.id());
            return Ok(0);
        }
        let i = self
            .rows
            .iter()
            .position(|r| r == row)
            .ok_or("请重新选择文案")?;
        self.rows.remove(i);
        self.excluded.extend([row.id(), row.mirror()]);
        Ok(i)
    }
    pub fn restore(&mut self, row: &Row, i: usize, external: &[Row]) -> Result<(), String> {
        if row.external() {
            if self.hidden.remove(&hash(&row.text)) {
                self.hidden
                    .extend(external.iter().filter(|r| r.text == row.text).map(Row::id));
            }
            self.hidden.remove(&row.id());
        } else {
            if self.rows.iter().any(|r| r.text == row.text) {
                return Err("已有相同文案".into());
            }
            self.include(row);
            self.rows.insert(i.min(self.rows.len()), row.clone());
        }
        Ok(())
    }
    pub fn filtered<'a>(
        &'a self,
        external: &'a [Row],
        group: &str,
        source: &str,
        query: &str,
    ) -> Vec<&'a Row> {
        let q = query.trim().to_lowercase();
        let hidden = source == "已隐藏";
        let saved: HashSet<_> = self.rows.iter().map(|r| flat(&r.text)).collect();
        let mut seen = HashSet::new();
        let mut rows: Vec<_> = self
            .rows
            .iter()
            .chain(external)
            .filter(|r| {
                if r.text.trim().is_empty()
                    || (!group.is_empty()
                        && (if group == "未分组" {
                            !r.group.is_empty()
                        } else {
                            r.group != group
                        }))
                {
                    return false;
                }
                if r.external() {
                    let h = !self.hidden.is_empty()
                        && (self.hidden.contains(&r.id()) || self.hidden.contains(&hash(&r.text)));
                    if h != hidden {
                        return false;
                    }
                    if source.is_empty()
                        && ((r.source == "文本" && saved.contains(&flat(&r.text)))
                            || (!self.excluded.is_empty() && self.excluded.contains(&r.mirror())))
                    {
                        return false;
                    }
                } else if hidden {
                    return false;
                }
                (hidden || source.is_empty() || r.label() == source)
                    && (q.is_empty()
                        || r.text.to_lowercase().contains(&q)
                        || r.group.to_lowercase().contains(&q)
                        || r.label().to_lowercase().contains(&q))
                    && seen.insert(if hidden { r.id() } else { r.text.clone() })
            })
            .collect();
        if !group.is_empty() {
            rows.sort_by_key(|r| r.episode);
        }
        rows
    }
}

#[derive(Default)]
pub(super) struct Store {
    pub book: Book,
    revision: Option<[u8; 32]>,
}
fn read(path: &Path) -> Result<Option<Vec<u8>>, String> {
    match fs::read(path) {
        Ok(bytes) => Ok(Some(bytes)),
        Err(e) if e.kind() == ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e.to_string()),
    }
}
impl Store {
    pub fn load(path: &Path) -> Result<Self, String> {
        match read(path)? {
            None => Ok(Self::default()),
            Some(bytes) => Ok(Self {
                book: Book::decode(&bytes)?,
                revision: Some(Sha256::digest(bytes).into()),
            }),
        }
    }
    pub fn save(&mut self, path: &Path, next: Book) -> Result<(), String> {
        if next == self.book {
            return Ok(());
        }
        let bytes = serde_json::to_vec(&next).map_err(|e| e.to_string())?;
        let tmp = path.with_extension(format!("{}.tmp", std::process::id()));
        let mut file = File::create_new(&tmp).map_err(|e| e.to_string())?;
        let result = (|| {
            file.write_all(&bytes)
                .and_then(|_| file.sync_all())
                .map_err(|e| e.to_string())?;
            drop(file);
            if read(path)?.map(|b| <[u8; 32]>::from(Sha256::digest(b))) != self.revision {
                return Err("文案库已在其他窗口修改，请重新打开".to_string());
            }
            fs::rename(&tmp, path).map_err(|e| e.to_string())
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
            return result;
        }
        self.revision = Some(Sha256::digest(bytes).into());
        self.book = next;
        Ok(())
    }
}
