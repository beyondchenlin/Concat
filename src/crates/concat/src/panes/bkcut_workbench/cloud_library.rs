// SPDX-License-Identifier: AGPL-3.0-or-later
//! Capture on the UI thread; the host hashes files off-thread. Recheck
//! collisions against live state and use the workbench's normal writer.
use super::*;
use serde_json::{Value, json};

pub(crate) fn inventory(key: &str) -> Result<Value, String> {
    DESKTOP_WB_STATE.with(|slot| {
        let state = slot.borrow();
        let st = state
            .as_ref()
            .and_then(|v| v.try_borrow().ok())
            .ok_or("请先打开工作台")?;
        if st.load_error.is_some() {
            return Err("工作台读取失败，已停止同步".into());
        }
        let flags = key
            .split(':')
            .nth(if key.contains(":lib:") { 2 } else { 1 })
            .unwrap_or("");
        Ok(snapshot(&st.persisted, flags))
    })
}
fn snapshot(db: &PersistedWorkbench, flags: &str) -> Value {
    let mut data = json!({});
    if flags.contains('c') {
        let mut rows = vec![];
        for pack in &db.copy_packs {
            let imported = pack
                .id
                .strip_prefix("cloud-copy-")
                .and_then(|v| v.split_once('-'))
                .and_then(|(v, _)| v.parse::<usize>().ok());
            for (i, text) in pack
                .lines
                .iter()
                .enumerate()
                .filter(|(_, t)| !t.trim().is_empty())
            {
                let group = if imported == Some(0) {
                    String::new()
                } else {
                    pack.name
                        .chars()
                        .scan(0, |n, c| {
                            *n += c.len_utf16();
                            (*n <= 24).then_some(c)
                        })
                        .collect()
                };
                rows.push(json!({"text":text,"group":group,"episode":imported.unwrap_or(i+1)}));
            }
        }
        data["c"] = json!(rows);
    }
    if flags.contains('b') {
        data["b"]=json!(db.bgm_tracks.iter().map(|t|json!({"trackId":t.id,"name":t.name,"path":t.path,"favorite":t.favorite,"volume":t.default_volume,"fade":t.fade_out_sec})).collect::<Vec<_>>());
    }
    if flags.contains('m') {
        data["blockedMaterials"] = json!(db.trash.iter().map(|m| &m.key).collect::<Vec<_>>());
        data["m"] = json!(
            db.materials
                .iter()
                .map(|m| {
                    let paths = std::iter::once(&m.local_path)
                        .chain(&m.album_tail)
                        .filter(|s| !s.is_empty())
                        .collect::<Vec<_>>();
                    json!({"key":m.key,"fields":m.fields,"files":paths})
                })
                .collect::<Vec<_>>()
        );
    }
    data
}

fn add(db: &mut PersistedWorkbench, row: &Value) -> Option<()> {
    let data = &row["data"];
    let id = row["id"].as_str()?;
    let files = row["files"]
        .as_array()?
        .iter()
        .map(|v| v.as_str().map(str::to_owned))
        .collect::<Option<Vec<_>>>()?;
    if files.iter().any(|p| !Path::new(p).is_file()) {
        return None;
    }
    match row["kind"].as_str()? {
        "c" => {
            let text = data["text"].as_str()?;
            let group = data["group"].as_str()?;
            let episode = data["episode"].as_u64()?;
            let id = format!("cloud-copy-{episode}-{id}");
            if text.trim().is_empty()
                || db.copy_packs.iter().any(|p| p.id == id)
                || snapshot(db, "c")["c"].as_array()?.iter().any(|v| v == data)
            {
                return None;
            }
            db.copy_packs.push(CopyPack {
                id,
                name: if group.is_empty() {
                    text.chars().take(24).collect()
                } else {
                    group.to_owned()
                },
                lines: vec![text.into()],
                pinned: false,
                favorite: false,
                sort_order: db.copy_packs.len() as i32,
                created_at: now_ms(),
            });
        }
        "b" => {
            let id = format!("cloud-{id}");
            if let Some(track) = db.bgm_tracks.iter_mut().find(|t| t.id == id) {
                let verified = files.first()?;
                if track.path == *verified {
                    return None;
                }
                // fetch_path preserves edited bytes and restores to a new
                // path. Keep the existing track's playback preferences.
                track.path.clone_from(verified);
                return Some(());
            }
            db.bgm_tracks.push(BgmTrack {
                id,
                name: data["name"].as_str()?.into(),
                path: files.first()?.clone(),
                source_label: "云同步".into(),
                pinned: false,
                favorite: data["favorite"].as_bool()?,
                sort_order: db.bgm_tracks.len() as i32,
                created_at: now_ms(),
                default_volume: data["volume"].as_f64()?.clamp(0.05, 1.),
                fade_out_sec: data["fade"].as_f64()?.clamp(0., 5.),
            });
        }
        "m" => {
            if row["supplement"] == true {
                let old = db.materials.iter_mut().find(|m| m.key == id)?;
                if std::iter::once(&old.local_path)
                    .chain(&old.album_tail)
                    .filter(|p| !p.is_empty())
                    .any(|p| Path::new(p).try_exists().unwrap_or(true) && !files.contains(p))
                {
                    return None;
                }
                old.local_path = files.first()?.clone();
                old.album_tail = files.into_iter().skip(1).collect();
                old.updated_at = now_ms();
                return Some(());
            }
            if db.materials.iter().chain(&db.trash).any(|m| m.key == id) {
                return None;
            }
            db.materials.push(MaterialRecord {
                key: id.into(),
                site_code: id.split_once('-')?.0.into(),
                local_path: files.first().cloned().unwrap_or_default(),
                album_tail: files.into_iter().skip(1).collect(),
                favorite: false,
                study_draft: String::new(),
                fields: serde_json::from_value(data["fields"].clone()).ok()?,
                updated_at: now_ms(),
            });
        }
        _ => return None,
    }
    Some(())
}
pub(crate) fn apply(app: &App, rows: &[Value]) -> Result<String, String> {
    DESKTOP_WB_STATE.with(|slot| {
        let state = slot
            .borrow()
            .clone()
            .ok_or("工作台已关闭，重新下载即可重试")?;
        let mut st = state.try_borrow_mut().map_err(|_| "工作台忙，未导入")?;
        let mut next = st.persisted.clone();
        let count = rows.iter().filter(|v| add(&mut next, v).is_some()).count();
        if count > 0 {
            let old = std::mem::replace(&mut st.persisted, next);
            if st.save().is_err() {
                st.persisted = old;
                return Err("保存私人库失败，原内容已保留，请重新下载".into());
            }
            st.publish(app);
        }
        Ok(format!(
            "已导入 {count} 项，跳过重复、回收站或无效条目 {} 项",
            rows.len() - count
        ))
    })
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn imports_are_additive_and_exclude_drafts() {
        let mut db = PersistedWorkbench::default();
        let copy = json!({"kind":"c","id":"example","data":{"text":"文案","group":"视频","episode":9},"files":[]});
        assert!(add(&mut db, &copy).is_some());
        assert!(add(&mut db, &copy).is_none());
        assert_eq!(snapshot(&db, "c")["c"][0], copy["data"]);
        let next = json!({"kind":"c","id":"other","data":{"text":"文案","group":"视频","episode":10},"files":[]});
        assert!(add(&mut db, &next).is_some());
        assert_eq!(snapshot(&db, "c")["c"][1], next["data"]);
        let m = json!({"kind":"m","id":"LOCAL-test","data":{"fields":{"title":"工程"}},"files":[]});
        assert!(add(&mut db, &m).is_some());
        db.materials[0].study_draft = "不发送".into();
        assert!(!snapshot(&db, "m").to_string().contains("不发送"));
        db.trash.push(db.materials.remove(0));
        assert!(add(&mut db, &m).is_none());
    }
}
