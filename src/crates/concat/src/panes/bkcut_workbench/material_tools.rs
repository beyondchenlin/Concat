//! Local material actions. Keep album order and quick-cut choices out of shared tables.
use super::*;

#[derive(Default)]
struct Album {
    key: String,
    files: Vec<String>,
    page: usize,
    picks: Vec<usize>,
}
impl Album {
    fn paths(&self) -> Vec<String> {
        if self.picks.is_empty() {
            self.files.clone()
        } else {
            self.picks.iter().map(|i| self.files[*i].clone()).collect()
        }
    }
    fn render(&self, app: &App) {
        let wb = app.global::<BkCutWorkbench>();
        wb.set_mat_page_picked(self.picks.contains(&self.page));
        let Some(path) = self.files.get(self.page) else {
            wb.set_mat_picture(Default::default());
            wb.set_mat_page("".into());
            return;
        };
        let picture = slint::Image::load_from_path(Path::new(path));
        let caption = if self.picks.is_empty() {
            "默认全部".to_owned()
        } else {
            format!(
                "按顺序选中 {}",
                self.picks
                    .iter()
                    .map(|i| (i + 1).to_string())
                    .collect::<Vec<_>>()
                    .join("、")
            )
        };
        wb.set_mat_page(
            format!(
                "第 {} / {} 页 · {caption}{}",
                self.page + 1,
                self.files.len(),
                if picture.is_err() {
                    " · 请打开目录预览"
                } else {
                    ""
                }
            )
            .into(),
        );
        wb.set_mat_picture(picture.unwrap_or_default());
    }
}
thread_local! {
    static ALBUM:RefCell<Album>=RefCell::default();
    static CHOICE:RefCell<String>=RefCell::default();
}

pub(super) fn select(app: &App, item: Option<&MaterialRecord>) {
    let wb = app.global::<BkCutWorkbench>();
    wb.set_mat_audio(item.is_some_and(|m| quick::usable_audio(Path::new(&m.local_path))));
    let key = item.map_or("", |m| m.key.as_str());
    let files = item
        .filter(|m| {
            !m.album_tail.is_empty()
                || matches!(
                    m.fields.get("mediaType").map(String::as_str),
                    Some("单图" | "图片" | "图集" | "轮播" | "图文")
                )
        })
        .filter(|m| m.available())
        .map(MaterialRecord::paths)
        .unwrap_or_default();
    ALBUM.with_borrow_mut(|a| {
        if key != a.key || files != a.files {
            *a = Album {
                key: key.to_string(),
                files,
                ..Default::default()
            };
            wb.set_mat_confirm(false);
            a.render(app);
        }
    });
}
pub(super) fn selected(item: &MaterialRecord) -> Vec<String> {
    ALBUM.with_borrow(|a| {
        if a.key == item.key && !a.files.is_empty() && a.files == item.paths() {
            a.paths()
        } else {
            item.paths()
        }
    })
}

fn draft(source: &str) -> String {
    let clean = regex::Regex::new(r"(?i)https?://\S+|#[^#\s]+")
        .unwrap()
        .replace_all(source, " ");
    let lines: Vec<_> = clean
        .split_inclusive(['。', '！', '？', '!', '?', '\n'])
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    let Some(first) = lines.first() else {
        return String::new();
    };
    let topic = first
        .trim_end_matches(['。', '！', '？', '!', '?', '，', ',', '；', ';'])
        .chars()
        .take(48)
        .collect::<String>();
    let (kind, idea) = if first.ends_with(['？', '?']) {
        (
            "提问",
            format!("如果换成你，你会怎么回答「{topic}」？把条件换一换，看看答案会不会变。"),
        )
    } else if first.chars().any(|c| c.is_numeric()) {
        (
            "数字",
            format!(
                "「{topic}」，这个数字是怎么算出来的？把前提和过程拆开，看看换个条件还成不成立。"
            ),
        )
    } else {
        (
            "陈述",
            format!("「{topic}」，放到你身上也成立吗？从一个具体场景说起，看看什么情况下值得试。"),
        )
    };
    let mut out = format!("开场 · {kind}\n「{first}」\n\n");
    if lines.len() > 2 {
        out += &format!("展开\n{}\n\n", lines[1..lines.len() - 1].join("\n"));
    }
    if lines.len() > 1 {
        out += &format!("收尾\n「{}」\n\n", lines.last().unwrap());
    }
    out + &format!("换个角度讲\n{idea}")
}

pub(super) struct Setup {
    pub size: (u32, u32),
    style: QuickCutStyleParams,
    copy: String,
    bgm: Option<BgmTrack>,
    beats: bool,
}
impl Setup {
    pub fn apply(&self, mut api: &mut Api, path: &str, duration: f64) -> Result<(), String> {
        if let Some(music) = &self.bgm {
            let len = concat_media::probe(&music.path)
                .map_err(|_| "请重新选择快剪配置中的音频")?
                .duration
                .ok_or("无法读取配乐时长")?
                .as_f64()
                .min(duration);
            let id = dispatch_view(
                &mut api,
                json!({"method":"media.import","path":path,"file":music.path}),
            )?
            .created_id
            .ok_or("无法导入配乐")?;
            let mut edit = |cmd: Value| {
                dispatch_view(
                    &mut api,
                    json!({"method":"edit.apply","path":path,"command":cmd}),
                )
            };
            if self.beats {
                edit(json!({"op":"setMediaBeats","mediaId":id,"marks":"every"}))?;
            }
            let lane = edit(json!({"op":"addTrack","bottom":true}))?
                .created_id
                .ok_or("无法建立配乐轨道")?;
            let clip=edit(json!({"op":"addMediaClipExact","mediaId":id,"trackId":lane,"kind":"audio","start":0.0,"sourceStart":0.0,"sourceEnd":len}))?.created_id.ok_or("无法添加配乐")?;
            edit(
                json!({"op":"updateClip","clipId":clip,"patch":{"volume":music.default_volume,"fadeOut":music.fade_out_sec.min(len/2.)}}),
            )?;
        }
        let pages = pages(&self.copy, self.style.wrap_mode);
        if pages.is_empty() {
            return Ok(());
        }
        let frames = (duration * 30. + 1e-6).floor() as u64;
        if pages.len() as u64 > frames.clamp(1, 120) {
            return Err("学习稿过长，请精简后再套用快剪配置".into());
        }
        let lane = dispatch_view(
            api,
            json!({"method":"edit.apply","path":path,"command":{"op":"addTrack","bottom":false}}),
        )?
        .created_id
        .ok_or("无法创建文字轨道")?;
        let at = |i: usize| (frames * i as u64 / pages.len() as u64) as f64 / 30.;
        for (i, page) in pages.iter().enumerate() {
            let end = if i + 1 == pages.len() {
                duration
            } else {
                at(i + 1)
            };
            insert_text(
                api,
                path,
                &self.style,
                page,
                Some(&lane),
                at(i),
                end - at(i),
            )?;
        }
        Ok(())
    }
}
// Three lines per title, distributed on frame boundaries across the selected shots.
fn pages(copy: &str, mode: i32) -> Vec<String> {
    let mut lines = Vec::new();
    for raw in copy.lines() {
        if mode == 0 && raw.is_ascii() {
            let mut line = String::new();
            for word in raw.split_whitespace() {
                if !line.is_empty() && line.len() + 1 + word.len() > 24 {
                    lines.push(std::mem::take(&mut line));
                }
                if !line.is_empty() {
                    line.push(' ');
                }
                line.push_str(word);
            }
            if !line.is_empty() {
                lines.push(line);
            }
        } else {
            lines.extend(
                format_quickcut_text(raw, mode)
                    .lines()
                    .filter(|s| !s.trim().is_empty())
                    .map(str::to_owned),
            );
        }
    }
    lines.chunks(3).map(|page| page.join("\n")).collect()
}

const PRESETS: [&str; 4] = ["白字描边", "暖黄字幕", "磨砂卡片", "艺术边框"];
pub(super) fn setup(app: &App) -> Result<Option<Setup>, String> {
    let id = CHOICE.with_borrow(Clone::clone);
    if id.is_empty() {
        return Ok(None);
    }
    let wb = app.global::<BkCutWorkbench>();
    let copy = if wb.get_mat_selected_draft().trim().is_empty() {
        wb.get_mat_selected_title()
    } else {
        wb.get_mat_selected_draft()
    }
    .to_string();
    if let Some(i) = id
        .strip_prefix("preset:")
        .and_then(|v| v.parse::<i32>().ok())
    {
        return Ok(Some(Setup {
            size: (1080, 1920),
            style: QuickCutStyleParams::for_preset(i),
            copy,
            bgm: None,
            beats: false,
        }));
    }
    DESKTOP_WB_STATE.with_borrow(|s| {
        let state = s.as_ref().ok_or("工作台未载入")?.borrow();
        let p = state
            .persisted
            .profiles
            .iter()
            .find(|p| p.id == id)
            .ok_or("请重新选择快剪配置")?;
        let bgm = p
            .bgm_id
            .as_ref()
            .map(|id| {
                state
                    .persisted
                    .bgm_tracks
                    .iter()
                    .find(|v| &v.id == id)
                    .cloned()
                    .ok_or("找不到配置中的配乐")
            })
            .transpose()?;
        Ok(Some(Setup {
            size: aspect_dimensions(p.aspect, p.custom_w, p.custom_h),
            copy,
            bgm,
            beats: p.beat_sync,
            style: QuickCutStyleParams {
                preset: p.preset,
                wrap_mode: p.wrap,
                font_size: p.font_size,
                line_height: p.line_height,
                align: p.align,
                stroke_width: p.stroke_width,
                shadow: p.shadow,
                plate_enabled: p.plate_enabled,
                offset_x: p.offset_x,
                offset_y: p.offset_y,
            },
        }))
    })
}

#[cfg(windows)]
fn speak(text: &str, out: &Path) -> Result<(), String> {
    use std::os::windows::process::CommandExt;
    use std::process::{Command, Stdio};
    // Only the constant program is interpreted. Private copy is sent through stdin.
    let program = r#"$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Speech
$tts=New-Object System.Speech.Synthesis.SpeechSynthesizer
try {
  $text=[IO.StreamReader]::new([Console]::OpenStandardInput(),[Text.Encoding]::UTF8).ReadToEnd()
  $lang=if ($text -match '[\u3400-\u9fff]') {'zh'} else {'en'}
  $voice=$tts.GetInstalledVoices() | Where-Object { $_.Enabled -and $_.VoiceInfo.Culture.TwoLetterISOLanguageName -eq $lang } | Select-Object -First 1
  if(!$voice){exit 3}
  $tts.SelectVoice($voice.VoiceInfo.Name)
  $tts.SetOutputToWaveFile($env:BK_CUT_VOICE_FILE)
  $tts.Speak($text)
} finally { $tts.Dispose() }"#;
    let exe = PathBuf::from(std::env::var_os("SystemRoot").ok_or("找不到系统目录")?)
        .join(r"System32\WindowsPowerShell\v1.0\powershell.exe");
    let mut child = Command::new(exe)
        .args(["-NoProfile", "-NonInteractive", "-Command", program])
        .env("BK_CUT_VOICE_FILE", out)
        .creation_flags(0x08000000)
        .stdin(Stdio::piped())
        .spawn()
        .map_err(|e| e.to_string())?;
    let sent = child
        .stdin
        .take()
        .ok_or("配音初始化失败")?
        .write_all(text.as_bytes());
    let status = child.wait().map_err(|e| e.to_string())?;
    if status.code() == Some(3) {
        return Err("请先在 Windows 设置中安装文稿对应的中文或英文语音包".into());
    }
    if sent.is_err() || !status.success() {
        return Err("本机配音失败，请检查系统语音包".into());
    }
    Ok(())
}
#[cfg(not(windows))]
fn speak(_: &str, _: &Path) -> Result<(), String> {
    Err("此平台请在编辑器中配音".into())
}

fn audio(root: &Path, source: &str, voice: Option<&str>) -> Result<String, String> {
    fs::create_dir_all(root).map_err(|e| e.to_string())?;
    let ext = if voice.is_some() { "wav" } else { "m4a" };
    let file = root.join(format!(
        "{}.{}",
        short_id(if voice.is_some() { "voice" } else { "aac" }),
        ext
    ));
    let temp = file.with_extension(format!("tmp.{ext}"));
    let result = (|| {
        if let Some(text) = voice {
            if text.trim().is_empty() {
                return Err("请先填写学习稿".to_string());
            }
            speak(text, &temp)?;
        } else {
            let probe = concat_media::probe(source).map_err(|e| e.to_string())?;
            if probe.audio.is_none() {
                return Err("这条视频没有音轨".into());
            }
            if !probe
                .audio_streams
                .iter()
                .any(|v| v.codec.eq_ignore_ascii_case("aac"))
            {
                return Err("当前支持无损分离 AAC 音轨".into());
            }
            concat_media::audio::extract_aac(Path::new(source), &temp)
                .map_err(|e| e.to_string())?;
        }
        let check = concat_media::probe(&temp).map_err(|e| e.to_string())?;
        if check.audio.is_none()
            || check.video.is_some()
            || check.duration.is_none_or(|d| d.as_f64() <= 0.)
        {
            return Err("音频校验失败".into());
        }
        fs::rename(&temp, &file).map_err(|e| e.to_string())?;
        Ok(file.to_string_lossy().into_owned())
    })();
    if result.is_err() {
        let _ = fs::remove_file(temp);
    }
    result
}

fn export_album(root: &Path, files: &[String]) -> Result<String, String> {
    let folder = root.join(short_id("BK-CUT"));
    fs::create_dir(&folder).map_err(|e| e.to_string())?;
    for (i, f) in files.iter().enumerate() {
        let src = Path::new(f);
        let name = src.file_name().ok_or("缺少原件")?.to_string_lossy();
        let dest = folder.join(format!("{:04}-{name}", i + 1));
        if let Err(e) = fs::copy(src, &dest) {
            let _ = fs::remove_file(dest);
            return Err(format!("已保存 {i} 个原件，{e}"));
        }
    }
    Ok(format!(
        "已导出 {} 个原件到 {}",
        files.len(),
        folder.display()
    ))
}
enum Output {
    Files(String),
    Audio(String),
    Project(String),
}
pub(super) fn wire(
    app: &App,
    dirs: AppDirs,
    state: Rc<RefCell<DesktopWorkbenchState>>,
    open: Arc<dyn Fn(&str, bool) -> Result<(), String> + Send + Sync>,
    refresh: Arc<dyn Fn() + Send + Sync>,
) {
    let weak = app.as_weak();
    app.global::<BkCutWorkbench>().on_mat_tool(move |op| {
        let Some(app) = weak.upgrade() else { return };
        let wb = app.global::<BkCutWorkbench>();
        let op = op.as_str();
        if op == "template" {
            let mut choices = vec![(String::new(), "原片直剪".to_string())];
            choices.extend(
                state
                    .borrow()
                    .persisted
                    .profiles
                    .iter()
                    .map(|p| (p.id.clone(), p.name.clone())),
            );
            choices.extend(
                PRESETS
                    .iter()
                    .enumerate()
                    .map(|(i, n)| (format!("preset:{i}"), n.to_string())),
            );
            CHOICE.with_borrow_mut(|id| {
                let idx = choices
                    .iter()
                    .position(|(key, _)| key == id)
                    .map_or(0, |i| (i + 1) % choices.len());
                *id = choices[idx].0.clone();
                wb.set_mat_template(choices[idx].1.as_str().into());
            });
            return;
        }
        if matches!(op, "prev" | "next" | "pick") {
            ALBUM.with_borrow_mut(|a| {
                let n = a.files.len();
                if n == 0 {
                    return;
                }
                match op {
                    "prev" => a.page = (a.page + n - 1) % n,
                    "next" => a.page = (a.page + 1) % n,
                    _ => {
                        if let Some(i) = a.picks.iter().position(|v| *v == a.page) {
                            a.picks.remove(i);
                        } else {
                            a.picks.push(a.page)
                        }
                    }
                }
                a.render(&app);
            });
            return;
        }
        if wb.get_mat_tool_busy() {
            return;
        }
        let key = wb.get_mat_selected_key();
        let Some(item) = state
            .borrow()
            .persisted
            .materials
            .iter()
            .find(|m| m.key == key.as_str())
            .cloned()
        else {
            return;
        };
        let title = wb.get_mat_selected_title().to_string();
        let copy = wb.get_mat_selected_draft().to_string();
        if op == "draft" {
            let desc = item.fields.get("description").map_or("", String::as_str);
            let source = if title.contains(desc) {
                title
            } else if desc.contains(&title) {
                desc.to_string()
            } else {
                format!("{title}\n{desc}")
            };
            let next = draft(&source);
            if next.is_empty() {
                wb.set_status_notice("暂无可用原文".into());
                return;
            }
            if !copy.trim().is_empty() && !wb.get_mat_confirm() {
                wb.set_mat_confirm(true);
                wb.set_status_notice("再次确认将替换当前学习稿".into());
                return;
            }
            wb.set_mat_confirm(false);
            wb.set_mat_selected_draft(next.clone().into());
            wb.invoke_mat_save_draft(key, next.into());
            return;
        }
        if !item.available() {
            wb.set_status_notice("请先下载完整原件".into());
            return;
        }
        if op == "voice" {
            wb.invoke_mat_save_draft(key, copy.clone().into());
        }
        let folder = if op == "export" {
            let Some(dir) = rfd::FileDialog::new()
                .set_title("选择原件保存目录")
                .pick_folder()
            else {
                return;
            };
            Some(dir)
        } else {
            None
        };
        let files = selected(&item);
        let (weak, dirs, open, refresh) =
            (weak.clone(), dirs.clone(), open.clone(), refresh.clone());
        let voice = op == "voice";
        wb.set_mat_tool_busy(true);
        wb.set_status_notice("正在处理素材…".into());
        std::thread::spawn(move || {
            let result = (|| -> Result<Output, String> {
                if let Some(dir) = folder {
                    return export_album(&dir, &files).map(Output::Files);
                }
                let file = audio(
                    &dirs.data.join("material-audio"),
                    &item.local_path,
                    voice.then_some(copy.as_str()),
                )?;
                if !voice {
                    return Ok(Output::Audio(file));
                }
                let projects = resolve_projects_dir(&dirs);
                build_desktop_quickcut_project(
                    dirs,
                    &projects,
                    &short_id("学习稿配音"),
                    0,
                    1080,
                    1920,
                    &QuickCutStyleParams::for_preset(0),
                    &files,
                    Some(&file),
                    1.,
                    0.,
                    false,
                    "",
                )
                .map(Output::Project)
            })();
            let _ = slint::invoke_from_event_loop(move || {
                let Some(app) = weak.upgrade() else { return };
                let wb = app.global::<BkCutWorkbench>();
                wb.set_mat_tool_busy(false);
                let notice = match result {
                    Ok(Output::Files(text)) | Err(text) => text,
                    Ok(Output::Project(path)) => {
                        refresh();
                        open(&path, false)
                            .err()
                            .unwrap_or_else(|| "已生成独立配音轨道".into())
                    }
                    Ok(Output::Audio(file)) => DESKTOP_WB_STATE.with_borrow(|s| {
                        let Some(state) = s.as_ref() else { return file };
                        let mut st = state.borrow_mut();
                        let id = short_id("loc");
                        let key = format!("LOCAL-{id}");
                        let fields = BTreeMap::from([
                            ("mediaType".into(), "音频".into()),
                            ("title".into(), format!("原声 · {title}")),
                            ("id".into(), id),
                            ("site".into(), "本地".into()),
                        ]);
                        st.persisted.materials.insert(
                            0,
                            MaterialRecord {
                                key: key.clone(),
                                site_code: "LOCAL".into(),
                                local_path: file,
                                album_tail: vec![],
                                favorite: false,
                                study_draft: String::new(),
                                fields,
                                updated_at: now_ms(),
                            },
                        );
                        if st.selected_mat_key == item.key {
                            st.capture_draft(&app);
                            st.site_filter = "AUDIO".into();
                            st.selected_mat_key = key;
                        }
                        st.publish(&app);
                        st.save()
                            .err()
                            .map(|e| e.to_string())
                            .unwrap_or_else(|| "已无损分离至本地音频，可存入常用 BGM".into())
                    }),
                };
                wb.set_status_notice(notice.into());
            });
        });
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn draft_and_album_order() {
        let generated = draft("3次？#话题 第二句。最后！ https://example.com");
        assert!(
            generated.contains("提问")
                && generated.contains("展开")
                && generated.contains("最后！")
        );
        assert!(!generated.contains("话题") && !generated.contains("https"));
        let mut a = Album {
            files: vec!["a".into(), "b".into(), "c".into()],
            ..Default::default()
        };
        assert_eq!(a.paths(), a.files);
        a.picks = vec![2, 0];
        assert_eq!(a.paths(), ["c", "a"]);
    }

    #[cfg(windows)]
    #[test]
    #[ignore = "requires the study clip, album pages and Windows speech"]
    fn audio_voice_album_and_styled_shots() {
        use concat_footage::material::{Job, Request};
        let source = std::env::var("BK_CUT_STUDY_CLIP").unwrap();
        let root =
            PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap()).join(short_id("tools"));
        let dirs = AppDirs {
            data: root.join("data"),
            config: root.join("config"),
        };
        let sound = audio(&root, &source, None).unwrap();
        let voice = audio(
            &root,
            &source,
            Some("Welcome to the video editor. This is the first scene."),
        )
        .unwrap();
        assert!(audio(&root, &source, Some(" ")).is_err());
        let files = [3, 1].map(|n| {
            root.parent()
                .unwrap()
                .join(format!("page{n}.jpg"))
                .to_string_lossy()
                .into_owned()
        });
        export_album(&root, &files).unwrap();
        let project = build_desktop_quickcut_project(
            dirs.clone(),
            &root,
            "album-voice",
            0,
            1080,
            1920,
            &QuickCutStyleParams::for_preset(0),
            &files,
            Some(&voice),
            1.,
            0.,
            false,
            "",
        )
        .unwrap();
        let read = |p: &str| -> Value {
            serde_json::from_slice(&fs::read(Path::new(p).join("project.concat")).unwrap()).unwrap()
        };
        assert_eq!(read(&project)["items"].as_object().unwrap().len(), 3);
        let setup = Setup {
            size: (1080, 1080),
            style: QuickCutStyleParams::for_preset(2),
            copy: "Welcome to the video editor.OK\nThis is the first scene.\nNow we are switching\nto the next picture.\nThank you for watching our short\nvideo.".into(),
            beats: false,
            bgm: Some(BgmTrack {
                id: "bg".into(),
                name: "audio".into(),
                path: sound,
                source_label: String::new(),
                pinned: false,
                favorite: false,
                sort_order: 0,
                created_at: 0,
                default_volume: 0.25,
                fade_out_sec: 1.5,
            }),
        };
        let r = Job::default()
            .run(
                &dirs,
                &Request {
                    path: source.clone(),
                    action: "shots".into(),
                    ..Default::default()
                },
                |_| {},
            )
            .unwrap();
        let p = analysis::create(
            dirs.clone(),
            &root,
            &source,
            &r,
            &[2, 0],
            None,
            "work",
            true,
            Some(&setup),
        )
        .unwrap();
        let doc = read(&p);
        assert_eq!(doc["items"].as_object().unwrap().len(), 6);
        assert!(doc.to_string().contains("editor.OK"));
        let mut api = Api::with_dirs(
            dirs,
            Arc::new(|event| {
                if let concat_api::Event::ExportFailed { error, .. } = event {
                    eprintln!("export failed {error:?}");
                }
            }),
        );
        api.open(&p).unwrap();
        let output = root.join("Quick.mp4");
        api.export(
            &p,
            &concat_api::ExportSpec {
                output: output.to_string_lossy().into_owned(),
                ..Default::default()
            },
        )
        .unwrap();
        api.finish();
        let saved = concat_media::probe(&output).unwrap();
        assert_eq!(saved.video.unwrap().width, 1080);
        assert!(saved.audio.is_some());
        assert!((saved.duration.unwrap().as_f64() - 6.).abs() < 0.05);
        println!("verified {}", root.display());
    }
}
