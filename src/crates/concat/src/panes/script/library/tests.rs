// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use book::Book;
use slint::Model;

#[test]
fn group_episodes_survive_delete_undo_and_history_refresh() {
    let mut book = Book::default();
    let episode = |text: &str| Row {
        group: "跑步日记".into(),
        ..Row::new("AI", text, "")
    };
    let a = book.put(episode("第一条"), None).unwrap();
    let b = book.put(episode("第二条"), None).unwrap();
    let edited = book.put(episode("改写稿"), Some(&a)).unwrap();
    assert_eq!(edited.episode, 1);
    let i = book.remove(&b).unwrap();
    book.merge(vec![a, b.clone()], true);
    assert_eq!(book.rows, vec![edited.clone()]);
    assert!(book.put(episode("改写稿"), None).is_err());
    let c = book.put(episode("第三条"), None).unwrap();
    assert_eq!(c.episode, 3);
    book.restore(&b, i, &[]).unwrap();
    assert_eq!(
        book.filtered(&[], "跑步日记", "AI 生成", ""),
        vec![&edited, &b, &c]
    );
    assert_eq!(book.filtered(&[], "", "", "改写"), vec![&edited]);
    let mut moved = edited.clone();
    moved.group = "另一个系列".into();
    assert_eq!(book.put(moved, Some(&edited)).unwrap().episode, 1);
}

#[test]
fn external_hide_is_source_specific_and_timeline_mirrors_stay_deleted() {
    let mut book = Book::default();
    let a = book.put(Row::new("手动", "去跑步", ""), None).unwrap();
    let sources = [
        Row::new("文本", "去\n跑步", "1"),
        Row::new("素材", "去\n跑步", "2"),
    ];
    assert_eq!(book.filtered(&sources, "", "", ""), vec![&a, &sources[1]]);
    book.remove(&a).unwrap();
    assert!(book.filtered(&sources, "", "", "").is_empty());
    book.remove(&sources[0]).unwrap();
    assert_eq!(book.filtered(&sources, "", "已隐藏", ""), vec![&sources[0]]);
    assert_eq!(book.filtered(&sources, "", "素材", ""), vec![&sources[1]]);
    book.restore(&sources[0], 0, &sources).unwrap();
    assert_eq!(
        book.filtered(&sources, "", "工程文本", ""),
        vec![&sources[0]]
    );
}

#[test]
fn candidate_split_only_recognizes_standalone_separators() {
    let rows = candidates(
        "x",
        "第一稿\n\n保留段落\n <<<下一稿>>> \n第二稿<<<下一稿>>>末尾",
    );
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].text, "第一稿\n\n保留段落");
    assert_eq!(rows[1].text, "第二稿<<<下一稿>>>末尾");
    assert_eq!(rows[1].reference, "ai:x:1");
}

#[test]
fn whole_file_import_preserves_numbers_and_blank_lines() {
    let body = "\u{FEFF}1. 标题\r\n\r\n2. 正文\r\n";
    let wb::CopyParseResult::TextPack { lines, .. } = wb::parse_copy_input(body.as_bytes(), true)
    else {
        panic!()
    };
    assert_eq!(lines, ["1. 标题\n\n2. 正文\n"]);
    for text in ["PK赛第一天", "普通文字", "abcdftyp这是一条文案"] {
        let wb::CopyParseResult::TextPack { lines, .. } =
            wb::parse_copy_input(text.as_bytes(), true)
        else {
            panic!("valid text rejected")
        };
        assert_eq!(lines, [text]);
    }
    let mut bytes = vec![b'a'; 9000];
    bytes.push(0);
    assert!(matches!(
        wb::parse_copy_input(&bytes, true),
        wb::CopyParseResult::BinaryRejected(_)
    ));
    assert!(matches!(
        wb::parse_copy_input(b"a\0b", true),
        wb::CopyParseResult::BinaryRejected(_)
    ));
    #[cfg(windows)]
    {
        let wb::CopyParseResult::TextPack { lines, .. } =
            wb::parse_copy_input(&[0xd6, 0xd0, 0xce, 0xc4], true)
        else {
            panic!()
        };
        assert_eq!(lines, ["中文"]);
    }
}

#[test]
fn migrates_android_rows_and_never_overwrites_a_newer_revision() {
    let path = std::env::temp_dir().join(format!(
        "bk-copy-{}.json",
        crate::embedded::random_capability().unwrap()
    ));
    std::fs::write(
        &path,
        r#"[{"source":"素材","text":"第一稿","ref":"asset"}]"#,
    )
    .unwrap();
    let mut store = Store::load(&path).unwrap();
    assert_eq!(store.book.rows[0].source, "摘录");
    let mut next = store.book.clone();
    next.merge(
        (0..150)
            .map(|i| Row::new("AI", &format!("第 {i} 稿"), ""))
            .collect(),
        true,
    );
    store.save(&path, next).unwrap();
    assert_eq!(Store::load(&path).unwrap().book.rows.len(), 151);
    let value: serde_json::Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    assert_eq!(value["format"], 1);
    assert_eq!(value["rows"][150]["ref"], "asset");
    std::fs::write(&path, b"{broken").unwrap();
    assert!(store.save(&path, Book::default()).is_err());
    assert!(Store::load(&path).is_err());
    assert_eq!(std::fs::read(&path).unwrap(), b"{broken");
    std::fs::remove_file(path).unwrap();
}

#[test]
fn desktop_picker_edit_reopen_confirm_undo_and_place() {
    crate::host::frame_publication_tests::with_window(|app, studio, models| {
        crate::i18n::install(app);
        app.set_on_start(false);
        app.show().unwrap();
        studio.script.ready = true;
        let ui = app.global::<CopyUi>();
        let mut lib = Library::default();
        macro_rules! act {
            ($a:expr,$s:expr) => {
                lib.handle(studio, app, $a, $s).unwrap()
            };
        }
        studio.playing = true;
        studio.playhead = 1.25;
        act!("open", "");
        assert!(!studio.playing);
        act!("new", "");
        ui.set_group("晨跑日记".into());
        ui.set_draft("今天跑了 5.2 公里\n明天继续".into());
        act!("save", "");
        assert_eq!(ui.get_rows().row_count(), 1);
        act!("edit", "");
        ui.set_draft("不保存".into());
        act!("back", "");
        assert_eq!(ui.get_page(), "discard");
        act!("confirm", "");
        assert!(ui.get_draft().contains("5.2"));
        act!("ask", "");
        act!("back", "");
        assert_eq!(ui.get_rows().row_count(), 1);
        act!("ask", "");
        act!("confirm", "");
        assert_eq!(ui.get_rows().row_count(), 0);
        act!("undo", "");
        assert_eq!(ui.get_rows().row_count(), 1);
        act!("back", "");
        act!("open", "");
        let key = ui.get_rows().row_data(0).unwrap().key;
        act!("pick", key.as_str());
        assert_eq!(ui.get_page(), "browse");
        assert!(ui.get_meta().contains("晨跑日记"));
        act!("search", "未命中");
        assert!(ui.get_selected().is_empty());
        act!("search", "");
        act!("pick", key.as_str());
        let snapshot = |name: &str| {
            let image = app.window().take_snapshot().unwrap();
            assert!(image.width() > 0 && image.height() > 0);
            if let Some(dir) = std::env::var_os("BK_COPY_TEST_PREVIEW_DIR") {
                image::save_buffer(
                    Path::new(&dir).join(format!("{name}.png")),
                    image.as_bytes(),
                    image.width(),
                    image.height(),
                    image::ColorType::Rgba8,
                )
                .unwrap();
            }
        };
        // Exercise the actual desktop list with different origins and groups.
        lib.external.extend([
            Row::new("字幕", "昨晚下过雨，今天跑道边的树叶都在发光。", ""),
            Row::new("文本", "把每天出门的第一分钟留给自己", "clip"),
            Row::new("文案包", "周末约上朋友，沿着江边慢慢跑", "pack"),
            Row::new("素材", "今天的日出，是跑到桥头才看到的。", "asset"),
        ]);
        let mut populated = lib.store.book.clone();
        for (origin, body, group) in [
            ("导入", "天刚亮，巷子里的早餐铺已经开门了。", "城市随拍"),
            ("AI", "不追配速，今天只听风声和脚步声。", "晨跑日记"),
            ("手动", "新路线的终点，是一家刚出炉的面包店。", "城市随拍"),
            ("AI", "早起半小时，遇见安静的河堤。", "晨跑日记"),
            ("导入", "从走一公里开始，慢慢找到自己的节奏。", ""),
        ] {
            let mut row = Row::new(origin, body, "");
            row.group = group.into();
            populated.put(row, None).unwrap();
        }
        lib.persist(populated).unwrap();
        lib.list(&ui);
        assert_eq!(ui.get_rows().row_count(), 10);
        snapshot("library");
        let picked = std::rc::Rc::new(RefCell::new(None));
        let observed = picked.clone();
        ui.on_action(move |action, key| {
            if action == "pick" {
                *observed.borrow_mut() = Some(key);
            }
        });
        use slint::platform::{PointerEventButton, WindowEvent};
        let position = slint::LogicalPosition::new(56., 160.);
        app.window()
            .dispatch_event(WindowEvent::PointerMoved { position });
        app.window().dispatch_event(WindowEvent::PointerPressed {
            position,
            button: PointerEventButton::Left,
        });
        app.window().dispatch_event(WindowEvent::PointerReleased {
            position,
            button: PointerEventButton::Left,
        });
        assert_eq!(
            *picked.borrow(),
            Some(ui.get_rows().row_data(0).unwrap().key)
        );
        act!("edit", "");
        assert_eq!(ui.get_edit_groups().row_count(), 3);
        act!("back", "");
        act!("ai", "rewrite");
        assert_eq!(ui.get_draft(), "今天跑了 5.2 公里\n明天继续");
        act!("back", "");
        act!("ai", "new");
        assert!(ui.get_draft().is_empty());
        act!("back", "");
        assert_eq!(ui.get_selected(), key);
        act!("group", "1");
        assert!(ui.get_selected().is_empty());
        act!("group", "0");
        act!("pick", key.as_str());
        let mut preview = poster::Preview::default();
        let (fit, _) = preview.paint(studio, &"晨跑日记\n".repeat(12), 0).unwrap();
        assert!(fit.font_size < 0.09);
        assert!(preview.paint(studio, &"晨跑日记\n".repeat(100), 0).is_err());
        for index in 0..9 {
            assert!(preview.paint(studio, "晨跑日记", index).is_ok());
        }
        act!("style", "2");
        snapshot("poster");
        assert!(ui.get_preview().size().width > 0);
        act!("back", "");
        assert_eq!(ui.get_selected(), key);
        act!("style", "0");
        assert!(ui.get_can_place());
        let original = studio.doc().items.len();
        act!("place", "");
        studio.publish(app, models);
        assert_eq!(studio.doc().items.len(), original + 1);
        let item = doc_view::item_by(studio.doc(), &studio.selection[0]).unwrap();
        assert_eq!(item.start, doc_view::tick(1.25));
        let title = doc_view::title(item).unwrap();
        assert_eq!(title.font_family, "BK Bold");
        assert_eq!(title.content, "今天跑了 5.2 公里\n明天继续");
        studio.undo();
        assert_eq!(studio.doc().items.len(), original);
        studio.redo();
        assert_eq!(studio.doc().items.len(), original + 1);
        act!("open", "");
        assert_eq!(ui.get_rows().row_count(), 6);
        act!("candidate", "新的第一稿\n<<<下一稿>>>\n新的第二稿");
        assert_eq!(ui.get_rows().row_count(), 8);
        assert_eq!(ui.get_draft(), "新的第一稿");
        act!("ask", "");
        act!("confirm", "");
        act!("candidate", "新的第一稿");
        assert_eq!(ui.get_draft(), "新的第一稿");
        assert_eq!(ui.get_rows().row_count(), 8);
    });
}

#[test]
fn reopen_hidden_across_groups_and_undo_preserves_the_new_selection() {
    crate::host::frame_publication_tests::with_window(|app, studio, _| {
        studio.script.ready = true;
        let mut lib = Library::default();
        let ui = app.global::<CopyUi>();
        macro_rules! act {
            ($a:expr,$s:expr) => {
                lib.handle(studio, app, $a, $s).unwrap()
            };
        }
        act!("open", "");
        let material = Row::new("素材", "河边的风景", "1");
        lib.external.push(material.clone());
        for name in ["第一天", "第二天"] {
            act!("new", "");
            ui.set_draft(name.into());
            ui.set_group("系列".into());
            act!("save", "");
        }
        let first = lib.store.book.rows[1].clone();
        let second = lib.store.book.rows[0].clone();
        assert_eq!(first.label(), "手写");
        assert_eq!(Row::new("手动", "旧手稿", "").label(), first.label());
        act!("pick", &material.id());
        act!("ask", "");
        act!("confirm", "");
        act!("group", "2");
        act!("source", "1");
        assert_eq!(ui.get_group_index(), 0);
        assert_eq!(ui.get_rows().row_count(), 1);
        act!("pick", &material.id());
        act!("restore", "");
        assert_eq!(ui.get_rows().row_count(), 0);
        act!("source", "0");
        act!("pick", &first.id());
        act!("ask", "");
        act!("confirm", "");
        act!("search", "第二");
        act!("pick", &second.id());
        act!("undo", "");
        assert_eq!(ui.get_query(), "第二");
        assert_eq!(ui.get_selected().as_str(), second.id());
        assert_eq!(ui.get_rows().row_count(), 1);
        act!("search", "");
        assert_eq!(ui.get_rows().row_count(), 3);
    });
}

#[test]
fn switching_styles_never_uses_a_previous_successful_preview_on_error() {
    crate::host::frame_publication_tests::with_window(|app, studio, _| {
        studio.script.ready = true;
        let mut lib = Library::default();
        let ui = app.global::<CopyUi>();
        lib.handle(studio, app, "store", &"行\n".repeat(33))
            .unwrap();
        assert!(lib.handle(studio, app, "style", "0").is_err());
        assert_eq!(ui.get_page(), "style");
        assert!(!ui.get_can_place());
        lib.handle(studio, app, "style", "1").unwrap();
        assert!(ui.get_can_place());
        assert!(lib.handle(studio, app, "style", "3").is_err());
        assert!(!ui.get_can_place());
        assert!(lib.handle(studio, app, "place", "").is_err());
        assert!(studio.doc().items.is_empty());
    });
}

#[test]
fn window_close_and_escape_keep_the_unsaved_editor_until_discard_is_confirmed() {
    crate::host::frame_publication_tests::with_window(|app, studio, _| {
        use slint::platform::WindowEvent;
        crate::i18n::install(app);
        app.set_on_start(false);
        app.show().unwrap();
        studio.script.ready = true;
        let mut lib = Library::default();
        let ui = app.global::<CopyUi>();
        lib.handle(studio, app, "open", "").unwrap();
        lib.handle(studio, app, "new", "").unwrap();
        ui.set_draft("不要丢失".into());
        let owner = std::rc::Rc::new(RefCell::new(lib));
        let receiver = owner.clone();
        let weak = app.as_weak();
        ui.on_action(move |action, _| {
            if action == "back" {
                receiver
                    .borrow_mut()
                    .back(&weak.upgrade().unwrap().global::<CopyUi>());
            }
        });
        app.window().take_snapshot().unwrap();
        assert!(copy_prevents_close(app));
        assert_eq!(ui.get_page(), "discard");
        assert!(copy_prevents_close(app));
        ui.invoke_action("back".into(), "".into());
        assert_eq!(ui.get_page(), "edit");
        assert_eq!(ui.get_draft(), "不要丢失");
        app.window().take_snapshot().unwrap();
        app.window().dispatch_event(WindowEvent::KeyPressed {
            text: "\u{1b}".into(),
        });
        assert_eq!(ui.get_page(), "discard");
        owner
            .borrow_mut()
            .handle(studio, app, "confirm", "")
            .unwrap();
        assert!(!copy_prevents_close(app));
    });
}

#[test]
fn opening_ai_is_read_only_and_previous_generation_cannot_replace_the_next_draft() {
    use concat_agent::scripts::{GenerationTicket, ScriptCandidate, ScriptSnapshot, ScriptVersion};
    let candidate = |id: &str, text: &str| ScriptCandidate {
        candidate_id: id.into(),
        content: text.into(),
        sha256: "sample".into(),
        ticket: GenerationTicket {
            project_id: "a".into(),
            document_id: "d".into(),
            revision: 1,
            edit_revision: 1,
            sha256: "sample".into(),
        },
    };
    crate::host::frame_publication_tests::with_window(move |app, studio, _| {
        studio.script.ready = true;
        let ui = app.global::<CopyUi>();
        let mut lib = Library::default();
        macro_rules! act {
            ($a:expr,$s:expr) => {
                lib.handle(studio, app, $a, $s).unwrap()
            };
        }
        act!("store", "稿件甲");
        studio.script.legacy = Some(ScriptSnapshot {
            project_id: "a".into(),
            document_id: "d".into(),
            revision: 1,
            latest: ScriptVersion {
                version: 1,
                content: "旧稿".into(),
                sha256: "sample".into(),
                candidate_id: None,
            },
            selected: None,
        });
        act!("ai", "rewrite");
        act!("poll", "");
        assert!(!studio.script.is_busy() && studio.script.snapshot.is_none());
        assert!(lib.prepare_request(studio, app).is_err());
        assert!(!studio.script.is_busy() && studio.script.snapshot.is_none());
        let old = studio.script.legacy.take();
        studio.script.snapshot = old;
        let (_, body) = lib.prepare_request(studio, app).unwrap().unwrap();
        assert_eq!(body, "稿件甲");
        lib.waiting = true;
        act!("back", "");
        act!("new", "");
        ui.set_draft("稿件乙".into());
        act!("save", "");
        act!("ai", "rewrite");
        ui.set_requirements("换个开头".into());
        studio
            .script
            .candidates
            .push(candidate("a", "新稿甲\n<<<下一稿>>>\n新稿乙"));
        act!("poll", "");
        assert_eq!(ui.get_page(), "ai");
        assert_eq!(ui.get_draft(), "稿件乙");
        assert_eq!(ui.get_requirements(), "换个开头");
        assert_eq!(ui.get_rows().row_count(), 4);
        act!("back", "");
        assert_eq!(ui.get_page(), "discard");
        act!("back", "");
        assert_eq!(ui.get_page(), "ai");
        assert_eq!(ui.get_requirements(), "换个开头");
        lib.initial_instruction = ui.get_requirements().to_string();
        lib.waiting = true;
        studio
            .script
            .candidates
            .push(candidate("b", "<<<下一稿>>>"));
        act!("poll", "");
        assert_ne!(ui.get_draft(), "新稿甲");
        assert!(!ui.get_notice().contains("已生成"));
    });
}
