// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use concat_host::projects;

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Entry {
    pub path: String,
    pub name: String,
    #[serde(default)]
    pub width: u32,
    #[serde(default)]
    pub height: u32,
    pub pinned: bool,
    pub favorite: bool,
}

// Quick links follow the same path rules as the editor's recents, including
// a trailing separator and both Windows slash spellings.
pub(super) fn same_project(a: &str, b: &str) -> bool {
    if cfg!(windows) {
        a.trim_end_matches(['/', '\\'])
            .replace('/', "\\")
            .eq_ignore_ascii_case(&b.trim_end_matches(['/', '\\']).replace('/', "\\"))
    } else {
        Path::new(a) == Path::new(b)
    }
}

impl PersistedWorkbench {
    pub(super) fn quick_action(&mut self, path: &str, action: &str) -> Result<(), String> {
        let rows = &mut self.quick_projects;
        let Some(i) = rows.iter().position(|p| same_project(&p.path, path)) else {
            if action == "save" {
                let info = projects::open(path)?;
                rows.push(Entry {
                    path: info.path,
                    name: info.name,
                    width: info.width,
                    height: info.height,
                    ..Default::default()
                });
            }
            return Ok(());
        };
        match action {
            "pin" => rows[i].pinned = !rows[i].pinned,
            "favorite" => rows[i].favorite = !rows[i].favorite,
            "up" if i > 0 && rows[i - 1].pinned == rows[i].pinned => rows.swap(i - 1, i),
            "down" if i + 1 < rows.len() && rows[i + 1].pinned == rows[i].pinned => {
                rows.swap(i + 1, i)
            }
            "remove" => {
                rows.remove(i);
            }
            "save" => {
                let info = projects::open(&rows[i].path)?;
                rows[i].name = info.name;
                rows[i].width = info.width;
                rows[i].height = info.height;
            }
            _ => {}
        }
        rows.sort_by_key(|p| !p.pinned);
        Ok(())
    }
}

fn install(dir: &Path, file: &str, data: &[u8]) -> Result<(), String> {
    fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let dest = dir.join(file);
    if !dest.exists() {
        let tmp = dir.join(short_id("install"));
        fs::write(&tmp, data).map_err(|e| e.to_string())?;
        fs::rename(tmp, dest).map_err(|e| e.to_string())?;
    }
    Ok(())
}

macro_rules! asset {
    ($file:literal) => {
        include_bytes!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../../assets/quickcut/",
            $file
        ))
    };
}

// These are reserved app assets. A failed installation should never leave
// a partial font in the picker, or overwrite a link or a directory.
fn install_managed(dir: &Path, file: &str, bytes: &[u8]) -> std::io::Result<()> {
    use std::io::{ErrorKind, Read, Write};
    let path = dir.join(file);
    match path.symlink_metadata() {
        Ok(meta) if !meta.is_file() => {
            return Err(std::io::Error::other(format!("Not a font file: {file}")));
        }
        Ok(meta) if meta.len() == bytes.len() as u64 => {
            let mut input = fs::File::open(&path)?;
            let mut buf = [0; 32 * 1024];
            let mut matches = true;
            for chunk in bytes.chunks(buf.len()) {
                input.read_exact(&mut buf[..chunk.len()])?;
                if &buf[..chunk.len()] != chunk {
                    matches = false;
                    break;
                }
            }
            if matches {
                return Ok(());
            }
        }
        Ok(_) => {}
        Err(e) if e.kind() == ErrorKind::NotFound => {}
        Err(e) => return Err(e),
    }
    let tmp = dir.join(short_id("font")).with_extension("part");
    let mut out = fs::File::create_new(&tmp)?;
    let result = out.write_all(bytes).and_then(|_| out.sync_all());
    drop(out);
    let result = result.and_then(|_| fs::rename(&tmp, &path));
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}

pub(crate) fn fonts(dirs: &AppDirs) -> Result<(), String> {
    let dir = dirs.config.join("fonts");
    fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let mut errors = Vec::new();
    let mut put = |file: &str, bytes: &[u8]| {
        if let Err(e) = install_managed(&dir, file, bytes) {
            errors.push(format!("{file}: {e}"));
        }
    };
    put("OFL-hei.txt", asset!("OFL-hei.txt"));
    put("OFL-song.txt", asset!("OFL-song.txt"));
    put("OFL-kai.txt", asset!("OFL-kai.txt"));
    macro_rules! notices {
        ($($name:literal),+ $(,)?) => {
            $(put(concat!("OFL-", $name, ".txt"), include_bytes!(concat!(
                env!("CARGO_MANIFEST_DIR"), "/../../../assets/quickcut/fonts/OFL-", $name, ".txt"
            )));)+
        };
    }
    notices!(
        "smiley",
        "yuanmo",
        "huangyou",
        "lubri",
        "kuaile",
        "assorted",
        "marker",
        "chillround",
        "tangyuan",
        "xiaowei",
        "mashan",
        "longcang",
        "zhimang",
        "maocao",
        "pixel",
        "pixel-ark-pixel",
        "pixel-cubic-11",
        "pixel-galmuri",
    );
    for face in crate::fonts::quick::FACES {
        put(face.file, face.data);
    }
    if !errors.is_empty() {
        return Err(errors.join(", "));
    }
    Ok(())
}

#[derive(Clone, Copy, PartialEq)]
enum Sample {
    Single,
    Seven,
}

impl Sample {
    fn title(self) -> &'static str {
        match self {
            Self::Single => "快剪一",
            Self::Seven => "快剪二",
        }
    }

    fn pending(self, dirs: &AppDirs) -> PathBuf {
        dirs.config.join(format!("{}.pending.json", self.title()))
    }
}

fn demo(dirs: AppDirs, root: &Path, sample: Sample) -> Result<String, String> {
    let pending = sample.pending(&dirs);
    let title = sample.title();
    if pending.try_exists().map_err(|e| e.to_string())? {
        let bytes = fs::read(&pending).map_err(|e| e.to_string())?;
        let (path, id): (String, String) =
            serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        if concat_host::project_identity::read_persisted(Path::new(&path))?.as_ref() == Some(&id) {
            // The project was already published. Never recreate it or overwrite
            // edits made between publication and registering the quick link.
            let info = projects::open(&path)?;
            projects::remember(&dirs.config, &info)?;
            return Ok(path);
        }
    }
    fs::create_dir_all(&dirs.config).map_err(|e| e.to_string())?;
    let mut name = title.to_owned();
    for n in 2.. {
        if !root.join(&name).try_exists().map_err(|e| e.to_string())? {
            break;
        }
        name = format!("{title} {n}");
    }
    let info = projects::publish_example(root, &name, |scratch, destination| {
        let path = build_demo(dirs.clone(), scratch, sample, &name)?;
        let id = concat_host::project_identity::read_persisted(Path::new(&path))?
            .ok_or("示例工程缺少标识")?;
        let data = serde_json::to_vec(&(destination, id)).map_err(|e| e.to_string())?;
        let tmp = pending.with_extension(short_id("tmp"));
        let mut file = fs::File::create_new(&tmp).map_err(|e| e.to_string())?;
        file.write_all(&data)
            .and_then(|_| file.sync_all())
            .map_err(|e| e.to_string())?;
        drop(file);
        fs::rename(tmp, &pending).map_err(|e| e.to_string())?;
        Ok(path)
    })?;
    projects::remember(&dirs.config, &info)?;
    Ok(info.path)
}

fn build_demo(
    mut dirs: AppDirs,
    root: &Path,
    sample: Sample,
    name: &str,
) -> Result<String, String> {
    let dir = dirs.data.join("quick-demo");
    let seven = sample == Sample::Seven;
    macro_rules! files {
        ($($file:literal),+) => {{
            $(install(&dir, $file, asset!($file))?;)+
            vec![$($file),+]
        }};
    }
    let (pictures, audio, duration) = if seven {
        (
            files!(
                "shot-1.mp4",
                "shot-2.mp4",
                "shot-3.mp4",
                "shot-4.mp4",
                "shot-5.mp4",
                "shot-6.mp4",
                "shot-7.mp4"
            ),
            files!("voice-35.m4a", "sun-35.m4a"),
            35.0,
        )
    } else {
        (files!("day.mp4"), files!("voice.m4a", "sun.m4a"), 8.0)
    };
    fs::create_dir_all(root).map_err(|e| e.to_string())?;
    let font = dirs.config.join("fonts/quick-v1-black.otf");
    dirs.config = root.join("init-config");
    let mut api = Api::with_dirs(dirs, Arc::new(|_| {}));
    let path = dispatch_view(
        &mut api,
        json!({"method":"project.create","name":name,"location":root,
        "video":{"width":1080,"height":1920,"rateNum":30,"rateDen":1}}),
    )?
    .created_path
    .ok_or("工程创建失败")?;
    let mut apply = |command: Value| {
        dispatch_view(
            &mut api,
            if let Some(file) = command.as_str() {
                json!({"method":"media.import","path":path,"file":dir.join(file)})
            } else {
                json!({"method":"edit.apply","path":path,"command":command})
            },
        )
    };
    apply(json!({"op":"addFont","family":"BK Heavy","path":font}))?;
    let mut videos = Vec::new();
    for file in pictures {
        videos.push(apply(json!(file))?.created_id.ok_or("缺少视频")?);
    }
    let doc =
        apply(json!({"op":"addClipsInSequence","mediaIds":videos,"trackId":null,"start":0.0}))?
            .document()?;
    // Only the fresh demonstration project should discard the editor's empty starter lanes.
    for lane in crate::doc_view::lanes(&doc) {
        if crate::doc_view::on_lane(&doc, lane).next().is_none() {
            apply(json!({"op":"removeTrack","trackId":lane.to_string()}))?;
        }
    }
    for (index, file) in audio.into_iter().enumerate() {
        let sound = apply(json!(file))?.created_id.ok_or("缺少音频")?;
        let lane = apply(json!({"op":"addTrack","bottom":true}))?
            .created_id
            .ok_or("缺少音轨")?;
        let item = apply(
            json!({"op":"addClip","mediaId":sound,"trackId":lane,"start":0.0,"ripple":false}),
        )?
        .created_id
        .ok_or("缺少片段")?;
        if index == 1 {
            apply(json!({"op":"updateClip","clipId":item,"patch":{"volume":0.18}}))?;
        }
    }
    for big in [true, false] {
        let track = apply(json!({"op":"addTrack","bottom":false}))?
            .created_id
            .ok_or("缺少文字轨")?;
        let style = json!({"content":"","fontFamily":"BK Heavy","fontWeight":900,"fontSize":if big {0.057} else {0.033},
            "color":if big {"#ffdf62"} else {"#ffffff"},"strokeColor":"#172432","strokeWidth":if big {0.005} else {0.003}});
        let mut cues = Vec::new();
        for (text, start, duration) in if big {
            vec![("晴日漫游", 0.0, duration)]
        } else if seven {
            vec![
                ("留住今天的好心情", 0.0, 10.0),
                ("轻点画面，替换素材", 10.0, 15.0),
                ("再改一改标题，分享你的故事", 25.0, 10.0),
            ]
        } else {
            vec![
                ("留住今天的好心情", 0.0, 2.4),
                ("轻点画面，替换素材", 2.4, 2.2),
                ("再改一改标题，分享你的故事", 4.6, 3.4),
            ]
        } {
            if !big {
                cues.push(json!({"text":text,"start":start,"duration":duration}));
                continue;
            }
            let mut words = style.clone();
            words["content"] = json!(text);
            let id = apply(json!({"op":"addTextClip","trackId":track,"above":true,"start":start,"duration":duration,
                "style":words}))?.created_id.ok_or("缺少标题")?;
            apply(
                json!({"op":"setClipTransform","clipId":id,"scale":1.0,"rotation":0.0,"offsetX":0.0,"offsetY":-0.26}),
            )?;
        }
        if !big {
            apply(json!({"op":"placeCaptions","trackId":track,"cues":cues,
                "look":{"style":style,"offsetY":0.28}}))?;
        }
    }
    dispatch_json(
        &mut api,
        json!({"method":"project.close","path":path,"save":true}),
    )?;
    Ok(path)
}

fn migrate_names(dirs: &AppDirs, state: &mut DesktopWorkbenchState) -> Result<(), String> {
    migrate_names_in(dirs, state, &resolve_projects_dir(dirs))
}

fn migrate_names_in(
    dirs: &AppDirs,
    state: &mut DesktopWorkbenchState,
    root: &Path,
) -> Result<(), String> {
    if state.persisted.quick_names_updated {
        return Ok(());
    }
    let assets = dirs.data.join("quick-demo");
    for (old, new) in [("晴日 · 快剪示例", "快剪一"), ("晴日 · 七镜头", "快剪二")]
    {
        let folder = root.join(old);
        let Some(row) = state
            .persisted
            .quick_projects
            .iter_mut()
            .find(|row| row.name == old && same_project(&row.path, &folder.to_string_lossy()))
        else {
            continue;
        };
        if !projects::is_project(&folder) {
            continue;
        }
        let _lock = concat_host::lock::ProjectLock::acquire(&folder, "quick-migration")
            .map_err(|e| e.to_string())?;
        let info = projects::open(&row.path)?;
        if info.name != old {
            // Another editor (or a previous partial migration) saved first.
            // Repair the card from disk without modifying that document.
            projects::refresh_recent(&dirs.config, &row.path)?;
            row.name = info.name;
            continue;
        }
        let mut session = concat_host::Session::open_info(&info)?;
        if session.name() == old
            && crate::doc_view::bin(&session.document())
                .any(|(_, media)| Path::new(&media.path).parent() == Some(assets.as_path()))
        {
            session.save(Some(new))?;
            let updated = projects::open(&row.path)?;
            projects::refresh_recent(&dirs.config, &row.path)?;
            row.name = updated.name;
        }
    }
    state.persisted.quick_names_updated = true;
    state.save().map_err(|e| e.to_string())
}

pub(super) fn usable_audio(file: &Path) -> bool {
    usable_material(file, true)
}

fn usable_material(file: &Path, audio: bool) -> bool {
    file.metadata()
        .is_ok_and(|meta| meta.is_file() && meta.len() > 0)
        && matches_format(file, audio)
}

fn matches_format(file: &Path, audio: bool) -> bool {
    match file
        .extension()
        .unwrap_or_default()
        .to_string_lossy()
        .to_ascii_lowercase()
        .as_str()
    {
        "wav" | "mp3" | "m4a" | "flac" | "ogg" | "aac" | "opus" | "aiff" | "aif" => audio,
        "mp4" | "mov" | "mkv" | "webm" | "png" | "jpg" | "jpeg" | "webp" | "gif" | "bmp"
        | "avif" | "heic" | "m4v" | "avi" | "ts" | "mts" | "m2ts" => !audio,
        _ => false,
    }
}

// Apply the same download and per-page size checks as the library before
// exposing individual album pages in either the add or replace picker.
fn picker_paths(record: &MaterialRecord, audio: bool) -> impl Iterator<Item = String> {
    record
        .available()
        .then(|| record.paths())
        .into_iter()
        .flatten()
        .filter(move |path| matches_format(Path::new(path), audio))
}

// The picker can stay open while the files on disk change. Check only the
// selected record again. Local file dialogs use an empty path here.
pub(crate) fn picker_file_available(path: &str) -> bool {
    DESKTOP_WB_STATE.with(|slot| {
        let slot = slot.borrow();
        let Some(state) = slot.as_ref() else {
            return false;
        };
        let state = state.borrow();
        let wb = &state.persisted;
        wb.bgm_tracks
            .iter()
            .any(|t| t.path == path && usable_audio(Path::new(path)))
            || wb.materials.iter().any(|m| {
                (m.local_path == path || m.album_tail.iter().any(|p| p == path)) && m.available()
            })
    })
}

pub(super) fn wire(
    app: &App,
    dirs: &AppDirs,
    state: &Rc<RefCell<DesktopWorkbenchState>>,
    open: super::OpenProject,
    refresh: Arc<dyn Fn() + Send + Sync>,
) {
    let wb = app.global::<BkCutWorkbench>();
    let weak = app.as_weak();
    let pool = Rc::clone(state);
    let dialog = app.as_weak();
    wb.on_replace_open(move |id, audio| {
        let Some(a) = dialog.upgrade() else { return };
        let wb = a.global::<BkCutWorkbench>();
        let st = pool.borrow();
        let mut list = Vec::new();
        let mut music = Vec::new();
        if audio {
            for t in &st.persisted.bgm_tracks {
                if usable_audio(Path::new(&t.path)) {
                    music.push(crate::ui::QuickEntry {
                        name: t.name.as_str().into(),
                        path: t.path.as_str().into(),
                        ..Default::default()
                    });
                }
            }
        }
        for m in &st.persisted.materials {
            for p in picker_paths(m, audio) {
                let file = Path::new(&p);
                list.push(crate::ui::QuickEntry {
                    name: file
                        .file_name()
                        .unwrap_or_default()
                        .to_string_lossy()
                        .as_ref()
                        .into(),
                    path: p.into(),
                    ..Default::default()
                });
            }
        }
        wb.set_replace_music(ModelRc::new(VecModel::from(music)));
        wb.set_replace_files(ModelRc::new(VecModel::from(list)));
        wb.set_appending(id == "append");
        wb.set_replace_sound(audio);
        wb.set_replace_id(format!("{}:{id}", crate::host::project_epoch()).into());
    });
    wb.on_audition(|path| {
        win_media::stop_bgm();
        if !path.is_empty() {
            win_media::play_bgm(&path);
        }
    });
    let data = Rc::clone(state);
    wb.on_quick_action(move |path, action| {
        let Some(app) = weak.upgrade() else { return };
        let wb = app.global::<BkCutWorkbench>();
        if action == "open" || action == "rename" {
            if let Err(e) = open(&path, false) {
                wb.set_status_notice(e.into());
            } else if action == "rename" {
                app.global::<crate::ui::Editor>().invoke_modify_project();
            }
            return;
        }
        let mut st = data.borrow_mut();
        let before = st.persisted.quick_projects.clone();
        match st
            .persisted
            .quick_action(&path, &action)
            .and_then(|_| st.save().map_err(|e| e.to_string()))
        {
            Ok(()) => {
                st.publish(&app);
                wb.set_status_notice(if action == "save" {
                    "已保存为快剪".into()
                } else {
                    SharedString::default()
                });
            }
            Err(e) => {
                st.persisted.quick_projects = before;
                wb.set_status_notice(e.into());
            }
        }
        if action == "save" && wb.get_active_section() == 0 {
            let msg = wb.get_status_notice().to_string();
            crate::host::on_ui(move |studio, _, _| studio.notify(&msg, msg != "已保存为快剪"));
        }
    });

    if state.borrow().load_error.is_some() {
        return;
    }
    if !state.borrow().persisted.quick_names_updated {
        if let Err(e) = migrate_names(dirs, &mut state.borrow_mut()) {
            wb.set_status_notice(e.into());
        }
        state.borrow().publish(app);
        refresh();
    }
    let single = !state.borrow().persisted.quick_initialized;
    let seven = !state.borrow().persisted.quick_seven_initialized;
    if !(single || seven) {
        return;
    }
    let dirs = dirs.clone();
    let weak = app.as_weak();
    std::thread::spawn(move || {
        let root = resolve_projects_dir(&dirs);
        for (missing, sample) in [(single, Sample::Single), (seven, Sample::Seven)] {
            if !missing {
                continue;
            }
            let result = demo(dirs.clone(), &root, sample);
            let pending = sample.pending(&dirs);
            let weak = weak.clone();
            let refresh = refresh.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(app) = weak.upgrade() {
                    DESKTOP_WB_STATE.with(|slot| {
                        let slot = slot.borrow();
                        let Some(state) = slot.as_ref() else { return };
                        let mut st = state.borrow_mut();
                        match result.and_then(|p| st.persisted.quick_action(&p, "save")) {
                            Ok(()) => match sample {
                                Sample::Single => st.persisted.quick_initialized = true,
                                Sample::Seven => st.persisted.quick_seven_initialized = true,
                            },
                            Err(e) => {
                                app.global::<BkCutWorkbench>().set_status_notice(e.into());
                                return;
                            }
                        }
                        if let Err(e) = st.save() {
                            app.global::<BkCutWorkbench>()
                                .set_status_notice(e.to_string().into());
                        } else {
                            let _ = fs::remove_file(pending);
                        }
                        st.publish(&app);
                    });
                    refresh();
                }
            });
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn managed_fonts_repair_truncation_and_same_length_damage_only() {
        let dir = std::env::temp_dir().join(short_id("font-test"));
        fs::create_dir_all(&dir).unwrap();
        let file = "quick-v1-smiley.otf";
        let path = dir.join(file);
        for previous in [b"bad".as_slice(), b"wrong"] {
            fs::write(&path, previous).unwrap();
            install_managed(&dir, file, b"valid").unwrap();
            assert_eq!(fs::read(&path).unwrap(), b"valid");
        }
        fs::create_dir(dir.join("folder")).unwrap();
        assert!(install_managed(&dir, "folder", b"valid").is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn moving_does_not_cross_pins_or_erase_flags() {
        let mut st = PersistedWorkbench::default();
        for path in ["one", "two", "three"] {
            st.quick_projects.push(Entry {
                path: path.into(),
                ..Default::default()
            });
        }
        for (path, action) in [
            ("one", "pin"),
            ("three", "favorite"),
            ("three", "up"),
            ("three", "up"),
        ] {
            st.quick_action(path, action).unwrap();
        }
        let paths: Vec<_> = st.quick_projects.iter().map(|e| e.path.as_str()).collect();
        assert_eq!(paths, ["one", "three", "two"]);
        assert!(st.quick_projects[1].favorite);
        assert!(same_project("one/", "one"));
        assert!(!same_project("one", "one-two"));
        #[cfg(windows)]
        assert!(same_project("C:/data/项目/", r"c:\DATA\项目"));
    }

    #[test]
    fn music_and_picture_filters_exclude_missing_or_empty_files() {
        let root = std::env::temp_dir().join(short_id("replace-filter"));
        fs::create_dir_all(&root).unwrap();
        let audio = root.join("voice.M4A");
        let photo = root.join("frame.JPEG");
        assert!(!usable_audio(&audio));
        fs::write(&audio, []).unwrap();
        assert!(!usable_audio(&audio));
        fs::write(&audio, asset!("voice.m4a")).unwrap();
        fs::write(&photo, [1]).unwrap();
        assert!(usable_audio(&audio));
        assert!(!usable_material(&audio, false));
        assert!(!usable_audio(&photo));
        assert!(usable_material(&photo, false));
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn picker_skips_incomplete_and_truncated_albums_but_keeps_page_order() {
        let root = std::env::temp_dir().join(short_id("picker-album"));
        fs::create_dir_all(&root).unwrap();
        let mut record = parse_worktable_csv("平台,作品编号\nIns,abc123")
            .unwrap()
            .remove(0);
        let first = root.join("first.jpg");
        let second = root.join("second.png");
        record.local_path = first.to_string_lossy().into_owned();
        record.album_tail = vec![second.to_string_lossy().into_owned()];
        record.fields.insert("albumSizes".into(), "4,2".into());
        fs::write(&first, b"abcd").unwrap();
        assert_eq!(picker_paths(&record, false).count(), 0);
        fs::write(&second, b"a").unwrap();
        assert_eq!(picker_paths(&record, false).count(), 0);
        fs::write(&second, b"ab").unwrap();
        assert_eq!(picker_paths(&record, true).count(), 0);
        assert_eq!(
            picker_paths(&record, false).collect::<Vec<_>>(),
            record.paths()
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn migration_defers_an_open_example_and_never_overwrites_a_user_rename() {
        let tmp = std::env::temp_dir().join(short_id("locked-demo"));
        let dirs = AppDirs {
            config: tmp.join("cfg"),
            data: tmp.join("data"),
        };
        let root = tmp.join("projects");
        let info = projects::create(
            root.to_str().unwrap(),
            "晴日 · 快剪示例",
            1080,
            1920,
            30,
            1,
            [0, 0, 0, 255],
        )
        .unwrap();
        let mut state = DesktopWorkbenchState::load(&dirs.data);
        state.persisted.quick_action(&info.path, "save").unwrap();
        {
            let _lock =
                concat_host::lock::ProjectLock::acquire(Path::new(&info.path), "editor").unwrap();
            let mut session = concat_host::Session::open_info(&info).unwrap();
            assert!(migrate_names_in(&dirs, &mut state, &root).is_err());
            assert!(!state.persisted.quick_names_updated);
            session.save(Some("我的项目")).unwrap();
        }
        migrate_names_in(&dirs, &mut state, &root).unwrap();
        assert_eq!(state.persisted.quick_projects[0].name, "我的项目");
        assert_eq!(projects::open(&info.path).unwrap().name, "我的项目");
        fs::remove_dir_all(tmp).unwrap();
    }

    #[test]
    fn interrupted_registration_reuses_the_published_example_and_preserves_edits() {
        let tmp = std::env::temp_dir().join(short_id("quick-resume"));
        let dirs = AppDirs {
            config: tmp.join("cfg"),
            data: tmp.join("data"),
        };
        fonts(&dirs).unwrap();
        let root = tmp.join("projects");
        let path = demo(dirs.clone(), &root, Sample::Single).unwrap();
        let info = projects::open(&path).unwrap();
        {
            let _lock = concat_host::lock::ProjectLock::acquire(Path::new(&path), "test").unwrap();
            let mut session = concat_host::Session::open_info(&info).unwrap();
            session.save(Some("用户的标题")).unwrap();
        }
        assert_eq!(demo(dirs.clone(), &root, Sample::Single).unwrap(), path);
        assert_eq!(projects::open(&path).unwrap().name, "用户的标题");
        assert_eq!(projects::list(&dirs.config).len(), 1);
        assert!(!root.join("快剪一 2").exists());
        fs::remove_dir_all(tmp).unwrap();
    }

    #[test]
    fn seven_shot_project_has_seven_independent_cuts_and_two_full_audio_lanes() {
        let tmp = std::env::temp_dir().join(short_id("seven-shot-test"));
        let dirs = AppDirs {
            config: tmp.join("cfg"),
            data: tmp.join("data"),
        };
        fonts(&dirs).unwrap();
        let path = demo(dirs.clone(), &tmp.join("projects"), Sample::Seven).unwrap();
        let mut api = Api::with_dirs(dirs, Arc::new(|_| {}));
        let doc = dispatch_view(&mut api, json!({"method":"project.open","path":path}))
            .unwrap()
            .document()
            .unwrap();
        use crate::doc_view::{lane_end, lanes, on_lane};
        let tracks = lanes(&doc);
        assert_eq!(tracks.len(), 5);
        for (&lane, count) in tracks.iter().zip([1, 1, 7, 1, 3]) {
            assert_eq!(on_lane(&doc, lane).count(), count);
            assert!((lane_end(&doc, lane).display_seconds() - 35.0).abs() < 0.001);
        }
        for (index, (_, shot)) in on_lane(&doc, tracks[2]).enumerate() {
            assert_eq!(shot.start.display_seconds(), index as f64 * 5.0);
        }
        assert_eq!(doc.media.len(), 9);
        assert!(doc.lanes.get(tracks[4]).unwrap().captions.is_some());
        assert_eq!(
            on_lane(&doc, tracks[4])
                .filter(|(_, item)| doc.is_caption(item))
                .count(),
            3
        );
        assert!(on_lane(&doc, tracks[3]).all(|(_, item)| !doc.is_caption(item)));
        assert_eq!(crate::srt::title_cues(&doc, Some(tracks[4])).len(), 3);
        assert!(doc.lanes.get(tracks[3]).unwrap().captions.is_none());
        drop(api);
        fs::remove_dir_all(tmp).unwrap();
    }

    #[test]
    fn quick_project_roundtrip() {
        let tmp = std::env::temp_dir().join(short_id("quick-project-test"));
        let dirs = AppDirs {
            config: tmp.join("cfg"),
            data: tmp.join("data"),
        };
        fonts(&dirs).unwrap();
        let path = demo(dirs.clone(), &tmp.join("projects"), Sample::Single).unwrap();
        let mut st = DesktopWorkbenchState::load(&dirs.data);
        for action in ["save", "save", "pin", "favorite"] {
            st.persisted.quick_action(&path, action).unwrap();
        }
        st.persisted
            .quick_action(&format!("{path}/"), "save")
            .unwrap();
        st.save().unwrap();
        let mut saved = DesktopWorkbenchState::load(&dirs.data).persisted;
        assert_eq!(saved.quick_projects.len(), 1);
        assert!(saved.quick_projects[0].favorite && saved.quick_projects[0].pinned);
        saved.quick_action(&path, "remove").unwrap();
        assert!(saved.quick_projects.is_empty());
        let mut api = Api::with_dirs(dirs, Arc::new(|_| {}));
        let view = dispatch_view(&mut api, json!({"method":"project.open","path":path})).unwrap();
        let doc = view.document().unwrap();
        assert_eq!(crate::doc_view::items(&doc).len(), 7);
        let lanes = crate::doc_view::lanes(&doc);
        assert_eq!(lanes.len(), 5);
        assert_eq!(
            lanes
                .iter()
                .map(|id| crate::doc_view::on_lane(&doc, *id).count())
                .collect::<Vec<_>>(),
            vec![1, 1, 1, 1, 3]
        );
        assert_eq!(crate::doc_view::picture_lane(&doc), Some(lanes[2]));
        // A short picture can be hidden by an eight-second project duration
        // when only the title and audio reach the end. Check every lane.
        for lane in lanes {
            let mut cursor = concat_doc::Tick::ZERO;
            for (_, item) in crate::doc_view::on_lane(&doc, lane) {
                assert_eq!(item.start, cursor, "gap or overlap on {lane:?}");
                cursor = crate::doc_view::end(item);
            }
            assert_eq!(cursor.display_seconds(), 8.0, "wrong end on {lane:?}");
        }
        assert_eq!(doc.fonts.len(), 1);
        drop(api);
        fs::remove_dir_all(tmp).unwrap();
    }
}
