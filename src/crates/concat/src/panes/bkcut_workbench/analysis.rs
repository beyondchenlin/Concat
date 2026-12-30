//! Local source analysis in the material inspector.
use super::*;
use crate::ui::WorkbenchAnalysisRow;
use concat_footage::material::{self, Job, Request, Study};

#[derive(Default)]
struct Panel {
    key: String,
    path: String,
    result: Study,
    picks: Vec<usize>,
    alternate: Vec<usize>,
    active: Option<Arc<Job>>,
    listening: Option<Arc<std::sync::atomic::AtomicBool>>,
}

thread_local! {
    static PANEL:RefCell<Panel> = RefCell::default();
}

pub(super) fn select(app: &App, key: &str, path: &str) {
    let wb = app.global::<BkCutWorkbench>();
    let valid = !path.is_empty()
        && !matches!(
            Path::new(path)
                .extension()
                .and_then(|x| x.to_str())
                .unwrap_or_default()
                .to_ascii_lowercase()
                .as_str(),
            "png" | "jpg" | "jpeg" | "webp" | "bmp" | "heic"
        );
    wb.set_analysis_available(valid);
    PANEL.with_borrow_mut(|p| {
        if p.key != key || p.path != path {
            if let Some(job) = p.active.take() {
                job.cancel();
            }
            if wb.get_analysis_mode() != 0 {
                p.stop_listening();
            }
            *p = Panel {
                key: key.into(),
                path: path.into(),
                ..Default::default()
            };
            wb.set_analysis_progress("".into());
            wb.set_analysis_advanced(false);
            wb.set_analysis_mode(0);
            wb.set_analysis_busy(false);
            wb.set_analysis_notice("".into());
            wb.set_analysis_rows(ModelRc::default());
            wb.set_analysis_count(0);
        }
    });
}

impl Panel {
    fn stop_listening(&mut self) {
        if let Some(flag) = self.listening.take() {
            flag.store(true, std::sync::atomic::Ordering::Release);
            win_media::stop_listen();
        }
    }
}

// Decode only the selected window, even for containers Windows cannot open.
fn preview_pcm(
    path: &str,
    start: i64,
    end: i64,
    stop: &std::sync::atomic::AtomicBool,
) -> Result<Vec<u8>, String> {
    let options = concat_media::AudioOptions {
        start: Some(start as f64 / 1000.),
        duration: Some((end - start).min(60000) as f64 / 1000.),
        rate: 24000,
        channels: 1,
        format: concat_media::SampleFormat::I16,
        ..Default::default()
    };
    let mut decoder =
        concat_media::AudioDecoder::open(path, &options).map_err(|_| "无法解码音轨")?;
    let mut out=Vec::from(&b"RIFF\0\0\0\0WAVEfmt \x10\0\0\0\x01\0\x01\0\xc0\x5d\0\0\x80\xbb\0\0\x02\0\x10\0data\0\0\0\0"[..]);
    while let Some(frame) = decoder.next_frame().map_err(|_| "无法读取音轨")? {
        if stop.load(std::sync::atomic::Ordering::Acquire) {
            return Err("已停止".into());
        }
        out.extend(decoder.bytes_of(&frame));
    }
    let size = out.len() as u32;
    if size <= 44 {
        return Err("此区间没有声音".into());
    }
    out[4..8].copy_from_slice(&(size - 8).to_le_bytes());
    out[40..44].copy_from_slice(&(size - 44).to_le_bytes());
    Ok(out)
}

fn time(ms: i64) -> String {
    format!(
        "{:02}:{:02}:{:02},{:03}",
        ms / 3600000,
        ms / 60000 % 60,
        ms / 1000 % 60,
        ms % 1000
    )
}

fn export(r: &Study, kind: &str) -> String {
    match kind {
        "csv" => {
            let mut out = String::from("\u{feff}镜头,开始毫秒,结束毫秒,文案\r\n");
            for (i, s) in r.shots.iter().enumerate() {
                let guard = if s.text.trim_start().starts_with(['=', '+', '-', '@']) {
                    "'"
                } else {
                    ""
                };
                out.push_str(&format!(
                    "{},{},{},\"{}{}\"\r\n",
                    i + 1,
                    s.start,
                    s.end,
                    guard,
                    s.text.replace('"', "\"\"")
                ));
            }
            out
        }
        "srt" => r
            .lines
            .iter()
            .enumerate()
            .map(|(i, s)| {
                format!(
                    "{}\r\n{} --> {}\r\n{}\r\n\r\n",
                    i + 1,
                    time(s.start),
                    time(s.end),
                    s.text.split_whitespace().collect::<Vec<_>>().join(" ")
                )
            })
            .collect(),
        _ => r
            .lines
            .iter()
            .map(|s| s.text.trim())
            .collect::<Vec<_>>()
            .join("\n"),
    }
}

fn render(app: &App, p: &Panel) {
    let wb = app.global::<BkCutWorkbench>();
    let shots = wb.get_analysis_mode() == 2;
    let r = &p.result;
    wb.set_analysis_count(p.picks.len() as i32);
    wb.set_analysis_model(if r.model.is_empty() {
        "未安装模型".into()
    } else {
        SharedString::from(&r.model)
    });
    let rows = if shots { &r.shots } else { &r.lines };
    let items = rows
        .iter()
        .enumerate()
        .map(|(i, row)| WorkbenchAnalysisRow {
            heading: format!("{}  {} – {}", i + 1, time(row.start), time(row.end)).into(),
            body: SharedString::from(&row.text),
            order: if shots {
                p.picks
                    .iter()
                    .position(|n| *n == i)
                    .map_or(0, |n| n as i32 + 1)
            } else {
                0
            },
        })
        .collect::<Vec<_>>();
    wb.set_analysis_rows(ModelRc::new(VecModel::from(items)));
    wb.set_analysis_notice(if !rows.is_empty() {
        format!(
            "共 {} {}",
            rows.len(),
            if shots { "个镜头" } else { "段口播" }
        )
        .into()
    } else if !shots && r.heard {
        "没有识别到口播".into()
    } else if !shots && r.model.is_empty() {
        "请在设置中安装字幕识别模型".into()
    } else {
        "".into()
    });
}

thread_local! {
    static HITS:RefCell<Vec<material::Hit>> = const {RefCell::new(Vec::new())};
}

fn search(app: &App, dirs: AppDirs, query: String) {
    let wb = app.global::<BkCutWorkbench>();
    if wb.get_analysis_searching() {
        return;
    }
    wb.set_analysis_hits(ModelRc::default());
    if query.trim().is_empty() {
        wb.set_analysis_search_notice("请输入关键词".into());
        return;
    }
    let sources = DESKTOP_WB_STATE.with_borrow(|slot| {
        slot.as_ref()
            .map(|s| {
                s.borrow()
                    .persisted
                    .materials
                    .iter()
                    .filter(|m| !m.local_path.is_empty() && m.album_tail.is_empty())
                    .map(|m| material::Source {
                        key: m.key.clone(),
                        path: m.local_path.clone(),
                        title: m
                            .fields
                            .get("title")
                            .cloned()
                            .unwrap_or_else(|| m.key.clone()),
                    })
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default()
    });
    wb.set_analysis_searching(true);
    wb.set_analysis_search_notice("正在查找…".into());
    let weak = app.as_weak();
    std::thread::spawn(move || {
        let hits = material::search(&dirs, &sources, &query);
        let _ = slint::invoke_from_event_loop(move || {
            let Some(app) = weak.upgrade() else { return };
            let wb = app.global::<BkCutWorkbench>();
            wb.set_analysis_searching(false);
            let rows = hits
                .iter()
                .map(|hit| WorkbenchAnalysisRow {
                    heading: format!("{} · {} · {}", time(hit.line.start), hit.model, hit.title)
                        .into(),
                    body: hit.line.text.clone().into(),
                    order: 0,
                })
                .collect::<Vec<_>>();
            wb.set_analysis_search_notice(
                format!("找到 {} 句 · 点击打开原片并回听", hits.len()).into(),
            );
            HITS.with_borrow_mut(|v| *v = hits);
            wb.set_analysis_hits(ModelRc::new(VecModel::from(rows)));
        });
    });
}

pub(super) fn create(
    dirs: AppDirs,
    root: &Path,
    source: &str,
    r: &Study,
    picks: &[usize],
    existing: Option<&str>,
    work: &str,
    quick: bool,
    setup: Option<&material_tools::Setup>,
) -> Result<String, String> {
    if picks.is_empty() || picks.iter().any(|i| *i >= r.shots.len()) {
        return Err("请先选择镜头".into());
    }
    if picks.len() > 1023 {
        return Err("一次最多选择 1023 个镜头，请分批创建工程".into());
    }
    fs::create_dir_all(root).map_err(|e| e.to_string())?;
    let mut api = Api::with_dirs(dirs.clone(), Arc::new(|_| {}));
    let mut offset = 0.;
    let mut prior = None;
    let path = if let Some(target) = existing {
        if !Path::new(target).join("project.concat").is_file() {
            return Err("请选择包含 project.concat 的工程文件夹".into());
        }
        let view = dispatch_view(&mut api, json!({"method":"project.open","path":target}))?;
        offset = view_duration_sec(&view).unwrap_or(0.);
        prior = view.project["media"].as_object().and_then(|items| {
            items.iter().find_map(|(id, m)| {
                let file = Path::new(target).join(m["path"].as_str()?);
                (file == Path::new(source)).then(|| id.clone())
            })
        });
        target.to_owned()
    } else {
        let (width, height) = setup.map(|s| s.size).unwrap_or((r.width, r.height));
        dispatch_view(
            &mut api,
            json!({"method":"project.create","location":root,
        "name":format!("{}-{}",if quick{"镜头快剪"}else{"镜头剪辑"},now_ms()),
        "video":{"width":width,"height":height,"rateNum":30,"rateDen":1}}),
        )?
        .created_path
        .ok_or("缺少工程路径")?
    };
    let res = (|| -> Result<(), String> {
        let media = if let Some(id) = prior {
            id
        } else {
            dispatch_view(
                &mut api,
                json!({"method":"media.import","path":path,"file":source}),
            )?
            .created_id
            .ok_or("无法导入原片")?
        };
        let track = dispatch_view(
            &mut api,
            json!({"method":"edit.apply","path":path,"command":{"op":"addTrack","bottom":true}}),
        )?
        .created_id
        .ok_or("无法创建轨道")?;
        let mut start = 0;
        let mut commands = Vec::new();
        for i in picks {
            let s = &r.shots[*i];
            commands.push(json!({"op":"addMediaClipExact","mediaId":media,"trackId":track,"kind":"video",
                "start":offset+start as f64/1000.,"sourceStart":s.start as f64/1000.,"sourceEnd":s.end as f64/1000.}));
            start += s.end - s.start;
        }
        dispatch_view(
            &mut api,
            json!({"method":"edit.apply","path":path,"command":{"op":"batch","commands":commands}}),
        )?;
        if let Some(s) = setup {
            s.apply(&mut api, &path, start as f64 / 1000.)?;
        }
        Ok(())
    })();
    let close = dispatch_json(
        &mut api,
        json!({"method":"project.close","path":path,"save":res.is_ok()}),
    );
    res?;
    close?;
    material::bind(&dirs, Path::new(source), work, &path)
        .map_err(|e| format!("工程已保存，未能关联校对稿：{e}"))?;
    Ok(path)
}

pub(super) fn wire(
    app: &App,
    dirs: AppDirs,
    open: Arc<dyn Fn(&str, bool) -> Result<(), String> + Send + Sync>,
    refresh: Arc<dyn Fn() + Send + Sync>,
) {
    let weak = app.as_weak();
    app.global::<BkCutWorkbench>()
        .on_analysis_action(move |action, index, value| {
            let Some(app) = weak.upgrade() else { return };
            let wb = app.global::<BkCutWorkbench>();
            let i = index as usize;
            let act = action.as_str();
            if act == "search" {
                search(&app, dirs.clone(), value.to_string());
                return;
            }
            if act == "hit" {
                if let Some(hit) = HITS.with_borrow(|v| v.get(i).cloned()) {
                    wb.invoke_mat_set_filter("".into());
                    wb.invoke_mat_select(hit.key.clone().into());
                    if wb.get_mat_selected_key().as_str() == hit.key && wb.get_analysis_available()
                    {
                        wb.set_analysis_mode(1);
                        wb.invoke_analysis_action(
                            "locate".into(),
                            hit.line.start as i32,
                            hit.model.into(),
                        );
                    }
                }
                return;
            }
            let setup = if act == "quick" {
                match material_tools::setup(&app) {
                    Ok(v) => v,
                    Err(e) => {
                        wb.set_analysis_notice(e.into());
                        return;
                    }
                }
            } else {
                None
            };
            let delivery = matches!(act, "append" | "mp4" | "quick" | "create");
            if delivery && (wb.get_analysis_busy() || wb.get_analysis_count() == 0) {
                wb.set_analysis_notice("请先选择镜头".into());
                return;
            }
            let folder = if matches!(act, "append" | "mp4") {
                let dialog = rfd::FileDialog::new().set_title(if act == "append" {
                    "选择要追加的 BK CUT 工程文件夹"
                } else {
                    "选择分镜 MP4 保存位置"
                });
                let Some(dir) = dialog.pick_folder() else {
                    return;
                };
                Some(if act == "mp4" {
                    dir.join(format!("BK-CUT-{}", now_ms()))
                } else {
                    dir
                })
            } else {
                None
            };
            if act == "draft" {
                if !wb.get_analysis_busy() {
                    let text = PANEL.with_borrow(|p| export(&p.result, "txt"));
                    if !text.is_empty() {
                        let old = wb.get_mat_selected_draft();
                        let draft: SharedString =
                            format!("{}\n\n{text}", old.trim_end()).trim_start().into();
                        wb.set_mat_selected_draft(draft.clone());
                        wb.invoke_mat_save_draft(wb.get_mat_selected_key(), draft);
                        wb.set_analysis_mode(0);
                    }
                }
                return;
            }
            if matches!(act, "txt" | "srt" | "csv") {
                if wb.get_analysis_busy() {
                    return;
                }
                let text = PANEL.with_borrow(|p| export(&p.result, act));
                if let Some(file) = rfd::FileDialog::new()
                    .set_file_name(format!("BK-CUT-{}.{act}", now_ms()))
                    .save_file()
                {
                    wb.set_analysis_notice(match fs::write(file, text) {
                        Ok(_) => "导出成功".into(),
                        Err(e) => e.to_string().into(),
                    });
                }
                return;
            }
            PANEL.with_borrow_mut(|p| {
                if act == "cancel" {
                    if let Some(job) = &p.active {
                        job.cancel();
                        wb.set_analysis_notice("正在取消…".into());
                    }
                    return;
                }
                if act == "tab" {
                    p.stop_listening();
                    wb.set_analysis_mode(index);
                    if index == 0 || index == 3 {
                        return;
                    }
                    render(&app, p);
                    if !p.result.stamp.is_empty() || p.active.is_some() {
                        return;
                    }
                }
                if p.active.is_some() {
                    return;
                }
                let mut req = Request {
                    work: p.key.clone(),
                    path: p.path.clone(),
                    action: act.into(),
                    advanced: wb.get_analysis_advanced(),
                    index: i,
                    text: value.to_string(),
                    stamp: p.result.stamp.clone(),
                    model: p.result.model.clone(),
                };
                match act {
                    "tab" | "create" | "append" | "quick" | "mp4" => req.action = "read".into(),
                    "locate" => {
                        req.action = "read".into();
                        req.model = value.to_string();
                    }
                    "algorithm" => {
                        req.advanced = !req.advanced;
                        req.action = "read".into();
                    }
                    "all" => {
                        p.picks = (0..p.result.shots.len()).collect();
                        render(&app, p);
                        return;
                    }
                    "model" => {
                        let models = &p.result.models;
                        if models.len() < 2 {
                            wb.set_analysis_notice("可在设置中安装其他字幕识别模型".into());
                            return;
                        }
                        let cur = models.iter().position(|m| m == &req.model).unwrap_or(0);
                        req.model = models[(cur + 1) % models.len()].clone();
                        req.action = "read".into();
                    }
                    "pick" | "reset" => {
                        if act == "reset" {
                            p.picks.clear();
                        } else if p.picks.contains(&i) {
                            p.picks.retain(|x| *x != i);
                        } else if i < p.result.shots.len() {
                            p.picks.push(i);
                        }
                        render(&app, p);
                        return;
                    }
                    "listen" => {
                        let list = if wb.get_analysis_mode() == 2 {
                            &p.result.shots
                        } else {
                            &p.result.lines
                        };
                        let Some(s) = list.get(i).cloned() else {
                            return;
                        };
                        if p.listening.is_some() {
                            p.stop_listening();
                            render(&app, p);
                            return;
                        }
                        win_media::stop_bgm();
                        let flag = Arc::new(std::sync::atomic::AtomicBool::new(false));
                        p.listening = Some(flag.clone());
                        let weak = app.as_weak();
                        let source = p.path.clone();
                        wb.set_analysis_notice("正在回听（最多 60 秒），再次点击停止".into());
                        std::thread::spawn(move || {
                            let result =
                                preview_pcm(&source, s.start, s.end, &flag).and_then(|wav| {
                                    if flag.load(std::sync::atomic::Ordering::Acquire)
                                        || win_media::listen(&wav)
                                    {
                                        Ok(())
                                    } else {
                                        Err("音频设备不可用".to_owned())
                                    }
                                });
                            let _ = slint::invoke_from_event_loop(move || {
                                if let Some(app) = weak.upgrade() {
                                    PANEL.with_borrow_mut(|p| {
                                        if p.listening
                                            .as_ref()
                                            .is_some_and(|v| Arc::ptr_eq(&flag, v))
                                        {
                                            p.listening = None;
                                            app.global::<BkCutWorkbench>().set_analysis_notice(
                                                result.err().unwrap_or_default().into(),
                                            );
                                        }
                                    });
                                }
                            });
                        });
                        return;
                    }
                    _ => {}
                }
                p.stop_listening();
                let job = Arc::new(Job::default());
                p.active = Some(job.clone());
                wb.set_analysis_busy(true);
                wb.set_analysis_notice(
                    match act {
                        "speech" => "正在识别原片…",
                        "shots" => "正在识别画面切换…",
                        "create" => "正在创建工程…",
                        _ => "正在读取… ",
                    }
                    .into(),
                );
                let kind = act.to_owned();
                let picks = p.picks.clone();
                let (dirs, weak, open, refresh) =
                    (dirs.clone(), app.as_weak(), open.clone(), refresh.clone());
                std::thread::spawn(move || {
                    let progress_weak = std::sync::Mutex::new(weak.clone());
                    let token = job.clone();
                    let percent = std::sync::atomic::AtomicUsize::new(0);
                    let report = move |v: f32| {
                        let n = (v.clamp(0., 1.) * 100.) as usize;
                        if percent.swap(n, std::sync::atomic::Ordering::Relaxed) == n {
                            return;
                        }
                        let token = token.clone();
                        let weak = progress_weak.lock().unwrap().clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(app) = weak.upgrade()
                                && PANEL.with_borrow(|p| {
                                    p.active.as_ref().is_some_and(|j| Arc::ptr_eq(&token, j))
                                })
                            {
                                app.global::<BkCutWorkbench>()
                                    .set_analysis_progress(format!("{n}%").into());
                            }
                        });
                    };
                    let result = job.run(&dirs, &req, report).and_then(|study| {
                        let path = if kind == "mp4" {
                            let dir = folder.as_ref().ok_or("请选择导出目录")?;
                            for (n, &idx) in picks.iter().enumerate() {
                                let ui = weak.clone();
                                let token = job.clone();
                                let total = picks.len();
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(app) = ui.upgrade()
                                        && PANEL.with_borrow(|p| {
                                            p.active
                                                .as_ref()
                                                .is_some_and(|j| Arc::ptr_eq(&token, j))
                                        })
                                    {
                                        app.global::<BkCutWorkbench>().set_analysis_progress(
                                            format!("正在导出 {}/{total}", n + 1).into(),
                                        );
                                    }
                                });
                                job.export_clip(&req, &study, idx, dir, n + 1, |_| {})
                                    .map_err(|e| {
                                        format!("{e}，已保存 {n} 个镜头，{}", dir.display())
                                    })?;
                            }
                            None
                        } else if delivery {
                            let root = resolve_projects_dir(&dirs);
                            Some(create(
                                dirs,
                                &root,
                                &req.path,
                                &study,
                                &picks,
                                folder.as_ref().and_then(|f| f.to_str()),
                                &req.work,
                                kind == "quick",
                                setup.as_ref(),
                            )?)
                        } else {
                            None
                        };
                        Ok((study, path))
                    });
                    let _ = slint::invoke_from_event_loop(move || {
                        let Some(app) = weak.upgrade() else { return };
                        let wb = app.global::<BkCutWorkbench>();
                        let created = PANEL.with_borrow_mut(|p| {
                            if !p.active.as_ref().is_some_and(|v| Arc::ptr_eq(v, &job)) {
                                return None;
                            }
                            p.active = None;
                            wb.set_analysis_busy(false);
                            wb.set_analysis_progress("".into());
                            match result {
                                Ok((r, path)) => {
                                    if kind == "algorithm" {
                                        wb.set_analysis_advanced(req.advanced);
                                        std::mem::swap(&mut p.picks, &mut p.alternate);
                                    }
                                    p.result = r;
                                    render(&app, p);
                                    if kind == "mp4"
                                        && let Some(dir) = &folder
                                    {
                                        wb.set_analysis_notice(
                                            format!(
                                                "已导出 {} 个镜头至 {}",
                                                picks.len(),
                                                dir.display()
                                            )
                                            .into(),
                                        );
                                    }
                                    path
                                }
                                Err(msg) => {
                                    wb.set_analysis_notice(msg.into());
                                    None
                                }
                            }
                        });
                        if kind == "locate" && wb.get_mat_selected_key().as_str() == req.work {
                            if let Some(line) = PANEL.with_borrow(|p| {
                                p.result.lines.iter().position(|s| s.start == index as i64)
                            }) {
                                wb.invoke_analysis_action("listen".into(), line as i32, "".into());
                            }
                        }
                        if let Some(path) = created {
                            if kind == "quick" {
                                let saved =
                                    DESKTOP_WB_STATE.with_borrow(|slot| -> Result<(), String> {
                                        let mut st =
                                            slot.as_ref().ok_or("工作台不可用")?.borrow_mut();
                                        st.persisted.quick_action(&path, "save")?;
                                        st.save().map_err(|e| e.to_string())?;
                                        st.publish(&app);
                                        Ok(())
                                    });
                                if let Err(e) = saved {
                                    wb.set_analysis_notice(e.into());
                                    return;
                                }
                            }
                            refresh();
                            if let Err(msg) = open(&path, false) {
                                wb.set_analysis_notice(msg.into());
                            }
                        }
                    });
                });
            });
        });
}

#[cfg(test)]
mod tests {
    use super::*;
    use concat_footage::material::Span;
    #[test]
    fn formats_corrected_material() {
        let row = Span {
            start: 3599999,
            end: 3600456,
            text: "=a,\"话\"".into(),
        };
        let r = Study {
            lines: vec![row.clone()],
            shots: vec![row.clone()],
            ..Study::default()
        };
        assert!(export(&r, "srt").contains("00:59:59,999 --> 01:00:00,456"));
        assert_eq!(export(&r, "txt"), row.text);
        assert!(export(&r, "csv").contains("\"'=a,\"\"话\"\"\""));
    }

    // A 12 s, four-scene spoken fixture and a locally installed tiny model.
    #[test]
    #[ignore = "BK_CUT_STUDY_CLIP and BK_CUT_STUDY_MODEL"]
    fn spoken_source_to_reordered_project() {
        let root = std::env::temp_dir().join(format!("bkcut-study-{}", now_ms()));
        let dirs = AppDirs {
            data: root.join("data"),
            config: root.join("config"),
        };
        let model = dirs.data.join("whisper-models/ggml-tiny.bin");
        let mut req = Request {
            path: std::env::var("BK_CUT_STUDY_CLIP").unwrap(),
            action: "shots".into(),
            work: "work-a".into(),
            ..Default::default()
        };
        let run = |q: &Request| Job::default().run(&dirs, q, |_| {});
        let wav = preview_pcm(
            &req.path,
            2350,
            3560,
            &std::sync::atomic::AtomicBool::new(false),
        )
        .unwrap();
        assert!((wav.len() as i64 - 44 - 1210 * 48).abs() < 96);
        let shot = run(&req).unwrap();
        println!("cuts {:?}", shot.shots);
        assert_eq!(shot.shots.len(), 4);
        assert_eq!(shot.shots[0].start, 0);
        assert_eq!(shot.shots[3].end, 12000);
        assert!(shot.shots.windows(2).all(|w| w[0].end == w[1].start));
        req.stamp = shot.stamp.clone();
        req.action = "speech".into();
        assert!(run(&req).is_err());
        fs::create_dir_all(model.parent().unwrap()).unwrap();
        fs::copy(std::env::var("BK_CUT_STUDY_MODEL").unwrap(), &model).unwrap();
        let speech = run(&req).unwrap();
        println!("speech {:?}", speech.lines);
        assert!(!speech.lines.is_empty());
        req.action = "fix".into();
        req.text = "第一段校对".into();
        run(&req).unwrap();
        req.action = "read".into();
        let r = run(&req).unwrap();
        assert_eq!(r.lines[0].text, req.text);
        assert!(export(&r, "csv").contains(&req.text));
        assert!(export(&r, "srt").contains(&req.text));
        req.work = "work-b".into();
        assert_eq!(run(&req).unwrap().lines, speech.lines);
        req.stamp = "replaced".into();
        assert!(run(&req).is_err());
        let picks = [3, 0, 2];
        let path = create(
            dirs.clone(),
            &root.join("Projects"),
            &req.path,
            &r,
            &picks,
            None,
            "work-a",
            false,
            None,
        )
        .unwrap();
        let mut api = Api::with_dirs(dirs.clone(), Arc::new(|_| {}));
        let view = dispatch_view(&mut api, json!({"method":"project.open","path":path})).unwrap();
        let doc = view.document().unwrap();
        let mut items = doc.items.iter().map(|(_, v)| v).collect::<Vec<_>>();
        items.sort_by_key(|it| it.start);
        assert_eq!(items.len(), picks.len());
        let mut at = 0;
        for (it, id) in items.iter().zip(picks) {
            let concat_doc::model::Content::Media(media) = &it.content else {
                panic!("expected media")
            };
            let src = media.time.source_at(it.offset).unwrap().display_seconds();
            let s = &r.shots[id];
            assert!((src * 1000. - s.start as f64).abs() < 1.);
            assert!((it.start.display_seconds() * 1000. - at as f64).abs() < 1.);
            at += s.end - s.start;
            assert!((it.end().unwrap().display_seconds() * 1000. - at as f64).abs() < 1.);
        }
        dispatch_json(
            &mut api,
            json!({"method":"project.close","path":path,"save":false}),
        )
        .unwrap();
        let sources = [material::Source {
            key: "work-a".into(),
            path: req.path.clone(),
            title: "fixture".into(),
        }];
        assert_eq!(material::search(&dirs, &sources, "第一段校对").len(), 1);
        assert!(material::search(&dirs, &sources, &speech.lines[0].text).is_empty());
        let mut window = concat_speech::transcribe::TranscribeRequest {
            path: req.path.clone(),
            audio_stream: None,
            source_start: 0.,
            window: 3.,
            model_id: "tiny".into(),
            language: None,
            speech: None,
        };
        let reused = material::cached_window(&dirs, &window, &path).unwrap();
        assert_eq!(reused[0].text, "第一段校对");
        assert!(reused.iter().all(|v| v.end <= 3.));
        window.source_start = 3.;
        assert!(
            material::cached_window(&dirs, &window, &path)
                .unwrap()
                .iter()
                .all(|v| v.start >= 0. && v.end <= 3.)
        );
        window.audio_stream = Some(500);
        assert!(material::cached_window(&dirs, &window, &path).is_none());
        let dest = root.join("Projects");
        assert_eq!(
            material::references(&dest, &[], std::slice::from_ref(&req.path))
                .unwrap()
                .len(),
            1
        );
        create(
            dirs.clone(),
            &dest,
            &req.path,
            &r,
            &[1],
            Some(&path),
            "work-a",
            false,
            None,
        )
        .unwrap();
        let more = dispatch_view(&mut api, json!({"method":"project.open","path":path})).unwrap();
        assert_eq!(more.document().unwrap().items.iter().count(), 4);
        assert_eq!(more.project["media"].as_object().unwrap().len(), 1);
        assert!((view_duration_sec(&more).unwrap() - 12.).abs() < 0.001);
        dispatch_json(
            &mut api,
            json!({"method":"project.close","path":path,"save":false}),
        )
        .unwrap();
        let quick = create(
            dirs.clone(),
            &dest,
            &req.path,
            &r,
            &[2, 0],
            None,
            "work-a",
            true,
            None,
        )
        .unwrap();
        let mut list = PersistedWorkbench::default();
        list.quick_action(&quick, "save").unwrap();
        assert_eq!(list.quick_projects.len(), 1);
        assert_eq!(
            material::references(&dest, &[], std::slice::from_ref(&req.path))
                .unwrap()
                .len(),
            2
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    #[ignore = "BK_CUT_STUDY_CLIP and BK_CUT_STUDY_OUTPUT"]
    fn model_and_batch_export() {
        let root = PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap());
        let dirs = AppDirs {
            data: root.join("data"),
            config: root.join("config"),
        };
        let req = Request {
            path: std::env::var("BK_CUT_STUDY_CLIP").unwrap(),
            action: "shots".into(),
            advanced: true,
            ..Default::default()
        };
        let job = Job::default();
        let r = job.run(&dirs, &req, |_| {}).unwrap();
        println!("transnet {:?}", r.shots);
        assert_eq!(r.shots.len(), 4);
        for (i, s) in r.shots.iter().enumerate() {
            assert!((s.start - 3000 * i as i64).abs() < 100);
        }
        let dir = root.join(format!("shots-{}", now_ms()));
        for (n, id) in [3, 0, 2].into_iter().enumerate() {
            let file = job.export_clip(&req, &r, id, &dir, n + 1, |_| {}).unwrap();
            assert!(Path::new(&file).is_file());
            println!("export {file}");
        }
        job.cancel();
        assert!(job.export_clip(&req, &r, 1, &dir, 4, |_| {}).is_err());
        assert_eq!(fs::read_dir(dir).unwrap().count(), 3);
    }
}
