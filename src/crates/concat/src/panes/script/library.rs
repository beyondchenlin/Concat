// SPDX-License-Identifier: AGPL-3.0-or-later
//! Desktop project copy picker. Timeline and workbench rows are references;
//! only the independent project copy book can be changed here.
mod book;
mod poster;
#[cfg(test)]
mod tests;

use super::{App, ScriptPane, Shell, Studio};
use crate::{
    doc_view,
    panes::bkcut_workbench as wb,
    ui::{CopyRow, CopyUi},
};
use book::{Row, Store, candidates};
use slint::{ComponentHandle, ModelRc, SharedString, VecModel};
use std::{
    cell::RefCell,
    collections::BTreeSet,
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

fn external(studio: &Studio) -> Vec<Row> {
    let doc = studio.doc();
    let mut items = doc_view::items(doc);
    items.sort_by_key(|(_, item)| item.start);
    let mut captions = vec![];
    let mut rows = vec![];
    for (id, item) in items {
        if let Some(t) = doc_view::title(item) {
            if doc_view::lane(doc, item.lane).is_some_and(|lane| lane.captions.is_some()) {
                captions.push(t.content.as_str());
            } else {
                rows.push(Row::new("文本", &t.content, &doc_view::text(id)));
            }
        }
    }
    if !captions.is_empty() {
        rows.insert(0, Row::new("字幕", &captions.join("\n"), ""));
    }
    rows.extend(
        wb::copy_sources()
            .into_iter()
            .map(|(source, text, id)| Row::new(source, &text, &id)),
    );
    rows
}

fn import_txt(path: &Path) -> Result<String, String> {
    if path.metadata().map_err(|e| e.to_string())?.len() > 4 * 65536 + 3 {
        return Err("TXT 超过单条文案的长度限制".into());
    }
    let bytes = std::fs::read(path).map_err(|e| e.to_string())?;
    match wb::parse_copy_input(&bytes, true) {
        wb::CopyParseResult::TextPack { lines, .. } => {
            Ok(lines.into_iter().next().ok_or("没有可导入的正文")?)
        }
        wb::CopyParseResult::BinaryRejected(s) => Err(s.to_string()),
        _ => Err("请选择 UTF-8 或 GBK 编码的 TXT 文件".into()),
    }
}
fn strings(values: &[String]) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from(
        values.iter().map(|s| s.as_str().into()).collect::<Vec<_>>(),
    ))
}

#[derive(Default)]
struct Library {
    session: u64,
    path: PathBuf,
    store: Store,
    external: Vec<Row>,
    groups: Vec<String>,
    sources: Vec<String>,
    selected: Option<Row>,
    edit: Option<Row>,
    replace: Option<Row>,
    undo: Option<(Instant, Row, usize)>,
    history: Option<(usize, usize, String, u64)>,
    preview: poster::Preview,
    title: Option<concat_doc::model::Title>,
    waiting: bool,
    // Kept only while an explicit first request is waiting for the native document.
    pending: Option<(String, String)>,
    initial_instruction: String,
    discard_ai: bool,
}
impl Library {
    fn filters(&mut self, ui: &CopyUi) {
        let groups = vec!["全部分组".to_owned(), "未分组".to_owned()]
            .into_iter()
            .chain(self.store.book.groups.keys().cloned())
            .collect::<Vec<_>>();
        let labels: BTreeSet<_> = self
            .store
            .book
            .rows
            .iter()
            .chain(&self.external)
            .map(|r| r.label().to_string())
            .collect();
        let sources = vec!["全部来源".to_owned(), "已隐藏".to_owned()]
            .into_iter()
            .chain(labels)
            .collect::<Vec<_>>();
        if groups != self.groups {
            let selected = self.groups.get(ui.get_group_index() as usize);
            ui.set_groups(strings(&groups));
            ui.set_group_index(groups.iter().position(|s| Some(s) == selected).unwrap_or(0) as i32);
            self.groups = groups;
        }
        if sources != self.sources {
            let selected = self.sources.get(ui.get_source_index() as usize);
            ui.set_sources(strings(&sources));
            ui.set_source_index(
                sources
                    .iter()
                    .position(|s| Some(s) == selected)
                    .unwrap_or(0) as i32,
            );
            self.sources = sources;
        }
    }
    fn reset(ui: &CopyUi) {
        ui.set_query("".into());
        ui.set_group_index(0);
        ui.set_source_index(0);
    }
    fn visible(&self, ui: &CopyUi) -> Vec<&Row> {
        let value = |list: &Vec<String>, i: i32| {
            if i > 0 {
                list.get(i as usize).cloned().unwrap_or_default()
            } else {
                String::new()
            }
        };
        self.store.book.filtered(
            &self.external,
            &value(&self.groups, ui.get_group_index()),
            &value(&self.sources, ui.get_source_index()),
            &ui.get_query(),
        )
    }
    fn list(&mut self, ui: &CopyUi) {
        self.filters(ui);
        let rows = self.visible(ui);
        let selected = self.selected.as_ref().is_some_and(|s| rows.contains(&s));
        ui.set_rows(ModelRc::new(VecModel::from(
            rows.iter()
                .map(|r| CopyRow {
                    key: r.id().into(),
                    summary: r
                        .text
                        .trim()
                        .chars()
                        .take(140)
                        .collect::<String>()
                        .replace(['\r', '\n'], " ")
                        .into(),
                    meta: r.meta().into(),
                })
                .collect::<Vec<_>>(),
        )));
        ui.set_hidden(ui.get_source_index() == 1);
        if !selected && ui.get_page() == "browse" {
            self.select(ui, None);
        }
    }
    fn select(&mut self, ui: &CopyUi, row: Option<Row>) {
        ui.set_selected(row.as_ref().map(Row::id).unwrap_or_default().into());
        ui.set_meta(row.as_ref().map(Row::meta).unwrap_or_default().into());
        ui.set_external(row.as_ref().is_some_and(Row::external));
        ui.set_draft(
            row.as_ref()
                .map(|r| r.text.as_str())
                .unwrap_or_default()
                .into(),
        );
        self.selected = row;
    }
    fn browse(&mut self, ui: &CopyUi) {
        self.pending = None;
        self.waiting = false;
        self.discard_ai = false;
        self.initial_instruction.clear();
        self.edit = None;
        self.replace = None;
        self.title = None;
        ui.set_can_place(false);
        ui.set_page("browse".into());
        self.select(ui, self.selected.clone());
    }
    fn edit(&mut self, ui: &CopyUi, mut row: Row, replace: Option<Row>) {
        if replace.is_none() && ui.get_group_index() > 1 {
            row.group = self.groups[ui.get_group_index() as usize].clone();
        }
        let mut groups = vec!["选择已有组".to_string()];
        groups.extend(self.store.book.groups.keys().cloned());
        ui.set_edit_groups(strings(&groups));
        ui.set_edit_group_index(groups.iter().position(|g| g == &row.group).unwrap_or(0) as i32);
        ui.set_group(row.group.as_str().into());
        ui.set_draft(row.text.as_str().into());
        self.edit = Some(row);
        self.replace = replace;
        ui.set_page("edit".into());
    }
    fn persist(&mut self, next: book::Book) -> Result<(), String> {
        if next != self.store.book {
            let project = self.path.parent().ok_or("请重新打开工程")?;
            concat_host::projects::drafts::retain_external_work(project)?;
        }
        self.store.save(&self.path, next)
    }

    fn history(&mut self, ui: &CopyUi, s: &ScriptPane) -> Result<(), String> {
        if !s.ready {
            return Ok(());
        }
        let key = (
            s.versions.len(),
            s.candidates.len(),
            s.candidates
                .last()
                .map(|c| c.candidate_id.clone())
                .unwrap_or_default(),
            s.versions.last().map_or(0, |v| v.version),
        );
        if self.history.as_ref() == Some(&key) {
            return Ok(());
        }
        let new_candidate = self.waiting
            && self.history.as_ref().is_some_and(|old| old.2 != key.2)
            && !key.2.is_empty()
            && s.generation_error.is_empty();
        let mut rows: Vec<_> = s
            .candidates
            .iter()
            .rev()
            .flat_map(|c| candidates(&c.candidate_id, &c.content))
            .collect();
        let newest = s.candidates.last().and_then(|last| {
            candidates(&last.candidate_id, &last.content)
                .into_iter()
                .next()
                .map(|r| r.text)
        });
        rows.extend(
            s.versions
                .iter()
                .rev()
                .map(|v| Row::new(&format!("版本 {}", v.version), &v.content, "")),
        );
        let mut next = self.store.book.clone();
        next.merge(rows, true);
        self.persist(next)?;
        self.history = Some(key);
        if new_candidate {
            self.waiting = false;
            if ui.get_page() == "ai" && ui.get_requirements().as_str() == self.initial_instruction {
                self.browse(ui);
                Self::reset(ui);
                let row = self
                    .store
                    .book
                    .rows
                    .iter()
                    .find(|r| Some(&r.text) == newest.as_ref())
                    .cloned();
                self.select(ui, row);
            }
            let notice = if newest
                .as_ref()
                .is_some_and(|text| self.store.book.rows.iter().any(|r| &r.text == text))
            {
                "候选稿已生成，原文已保留"
            } else {
                "候选稿为空、过长或曾被删除，请到 AI 助手的文案页查看"
            };
            ui.set_notice(notice.into());
        }
        self.list(ui);
        Ok(())
    }
    fn back(&mut self, ui: &CopyUi) {
        match ui.get_page().as_str() {
            "browse" => {
                ui.set_open(false);
                ui.set_rows(ModelRc::default());
                ui.set_preview(Default::default());
                self.external.clear();
                self.preview = Default::default();
            }
            "discard" => ui.set_page(if self.discard_ai { "ai" } else { "edit" }.into()),
            "ai" if ui.get_requirements().as_str() != self.initial_instruction => {
                self.discard_ai = true;
                ui.set_page("discard".into());
            }
            "edit"
                if self.edit.as_ref().is_some_and(|r| {
                    (self.replace.is_none() && r.source == "导入")
                        || r.text != ui.get_draft().as_str()
                        || r.group != ui.get_group().as_str()
                }) =>
            {
                ui.set_page("discard".into())
            }
            _ => self.browse(ui),
        }
    }

    fn chosen(&self) -> Result<Row, String> {
        self.selected.clone().ok_or_else(|| "请先选择文案".into())
    }
    fn handle(
        &mut self,
        studio: &mut Studio,
        app: &App,
        action: &str,
        value: &str,
    ) -> Result<(), String> {
        let ui = app.global::<CopyUi>();
        let Some(session) = studio.session.as_ref() else {
            ui.set_open(false);
            return Err("请先打开工程".into());
        };
        let id = session.session_id();
        if matches!(action, "open" | "store" | "candidate") {
            let path = Path::new(session.path()).join(".bkcut-copy-recent.json");
            let store = Store::load(&path)?;
            if studio.playing {
                studio.pause();
            }
            if studio.source.as_ref().is_some_and(|source| source.playing) {
                studio.source_toggle();
            }
            let undo = if self.session == id {
                self.undo.take().filter(|(t, _, _)| *t > Instant::now())
            } else {
                None
            };
            *self = Self {
                session: id,
                path,
                store,
                external: external(studio),
                undo,
                ..Default::default()
            };
            Self::reset(&ui);
            ui.set_notice("".into());
            ui.set_undoable(self.undo.is_some());
            self.browse(&ui);
            self.list(&ui);
            ui.set_open(true);
            studio.open_script_workspace(false);
            studio.script.publish(app);
            if action != "open" {
                let rows = if action == "candidate" {
                    candidates("manual", value)
                } else {
                    vec![Row::new("手写", value, "")]
                };
                let first = rows.first().ok_or("没有可保存的正文")?.text.clone();
                if rows
                    .iter()
                    .any(|r| r.text.trim().is_empty() || r.text.encode_utf16().count() > 65536)
                {
                    return Err("每条文案需为 1 至 65536 字".into());
                }
                let mut next = self.store.book.clone();
                next.merge(rows, false);
                self.persist(next)?;
                self.select(
                    &ui,
                    self.store
                        .book
                        .rows
                        .iter()
                        .find(|r| r.text == first)
                        .cloned(),
                );
                ui.set_notice("已存入本工程文案库".into());
                self.list(&ui);
            }
            return self.history(&ui, &studio.script);
        }
        if !ui.get_open() || id != self.session {
            ui.set_open(false);
            *self = Self::default();
            return Ok(());
        }
        if self
            .undo
            .as_ref()
            .is_some_and(|(t, _, _)| *t <= Instant::now())
        {
            self.undo = None;
            ui.set_undoable(false);
        }
        if action == "poll" {
            return self.history(&ui, &studio.script);
        }
        ui.set_notice("".into());
        let page = ui.get_page();
        match action {
            "back" => self.back(&ui),
            "pick" => {
                let row = self
                    .visible(&ui)
                    .into_iter()
                    .find(|r| r.id() == value)
                    .cloned();
                self.select(&ui, row);
            }
            "group" | "source" | "search" => {
                if action == "search" {
                    ui.set_query(value.into());
                } else if action == "source" {
                    ui.set_source_index(value.parse().unwrap_or(0));
                    if ui.get_source_index() == 1 {
                        ui.set_group_index(0);
                    }
                } else {
                    ui.set_group_index(value.parse().unwrap_or(0));
                }
                self.list(&ui);
            }
            "new" => self.edit(&ui, Row::new("手写", "", ""), None),
            "import" => {
                let text = import_txt(Path::new(value))?;
                self.edit(&ui, Row::new("导入", &text, ""), None);
            }
            "edit" => {
                let row = self.chosen()?;
                if row.external() {
                    self.edit(&ui, Row::new("摘录", &row.text, &row.reference), None);
                } else {
                    self.edit(&ui, row.clone(), Some(row));
                }
            }
            "save" => {
                let mut row = self.edit.clone().ok_or("请重新打开编辑器")?;
                row.text = ui.get_draft().to_string();
                row.group = ui.get_group().trim().into();
                let mut next = self.store.book.clone();
                let row = next.put(row, self.replace.as_ref())?;
                self.persist(next)?;
                self.browse(&ui);
                if !self.visible(&ui).contains(&&row) {
                    Self::reset(&ui);
                }
                self.select(&ui, Some(row));
                self.list(&ui);
                ui.set_notice("文案已保存".into());
            }
            "ask" => ui.set_page("ask".into()),
            "confirm" if page == "discard" => self.browse(&ui),
            "confirm" if page == "ask" => {
                let row = self.chosen()?;
                let mut next = self.store.book.clone();
                let index = next.remove(&row)?;
                self.persist(next)?;
                ui.set_notice(
                    if row.external() {
                        "已隐藏，可在「已隐藏」中恢复"
                    } else {
                        "已从文案库删除"
                    }
                    .into(),
                );
                self.undo = Some((Instant::now() + Duration::from_secs(6), row, index));
                ui.set_undoable(true);
                self.select(&ui, None);
                self.browse(&ui);
                self.list(&ui);
            }
            "undo" | "restore" if page == "browse" => {
                let (row, i) = if action == "undo" {
                    let (_, row, i) = self.undo.clone().ok_or("已超过撤销时间")?;
                    (row, i)
                } else {
                    (self.chosen()?, 0)
                };
                let mut next = self.store.book.clone();
                next.restore(&row, i, &self.external)?;
                self.persist(next)?;
                if action == "undo"
                    || self
                        .undo
                        .as_ref()
                        .is_some_and(|(_, previous, _)| previous == &row)
                {
                    self.undo = None;
                    ui.set_undoable(false);
                }
                if action == "restore" {
                    // Keep the hidden list open for restoring several items.
                    self.select(&ui, None);
                } else if self.selected.is_none() && self.visible(&ui).contains(&&row) {
                    self.select(&ui, Some(row));
                }
                self.list(&ui);
                ui.set_notice("已恢复".into());
            }
            "ai" => {
                self.waiting = false;
                self.pending = None;
                if value == "new" {
                    ui.set_draft("".into());
                }
                ui.set_requirements(
                    if value == "new" {
                        ""
                    } else {
                        "保留原意，改写成适合短视频的大字报，句子简短，分行清晰"
                    }
                    .into(),
                );
                self.initial_instruction = ui.get_requirements().to_string();
                ui.set_page("ai".into());
            }
            "style" => {
                let look = value.parse::<i32>().unwrap_or(0).clamp(0, 8);
                let row = self.chosen()?;
                self.title = None;
                ui.set_can_place(false);
                ui.set_preview(Default::default());
                ui.set_look(look);
                ui.set_page("style".into());
                let (title, picture) = self.preview.paint(studio, &row.text, look)?;
                self.title = Some(title);
                ui.set_preview(picture);
                ui.set_can_place(true);
            }
            "place" if page == "style" => {
                let title = self.title.clone().ok_or("请选择样式")?;
                studio.close_source();
                if !studio.place_poster(title) {
                    return Err("未能添加文本，请检查字体和时间线状态".into());
                }
                ui.set_open(false);
                ui.set_rows(ModelRc::default());
                ui.set_preview(Default::default());
                // A quick trip to the timeline must not cancel the six-second undo.
                *self = Self {
                    session: self.session,
                    undo: self.undo.take(),
                    ..Default::default()
                };
            }
            _ => {}
        }
        Ok(())
    }
}

/// Check the same dirty state for the system close button and for Back.
/// A second close while the confirmation is up must not discard anything.
pub(crate) fn copy_prevents_close(app: &App) -> bool {
    let ui = app.global::<CopyUi>();
    if !ui.get_open() {
        return false;
    }
    if matches!(ui.get_page().as_str(), "edit" | "ai") {
        ui.invoke_action("back".into(), "".into());
    }
    matches!(ui.get_page().as_str(), "edit" | "ai" | "discard")
}

impl Library {
    // Opening the writing view is read-only. A first explicit send may need
    // a native document, whose creation completes on a project worker.
    fn prepare_request(
        &mut self,
        studio: &mut Studio,
        app: &App,
    ) -> Result<Option<(String, String)>, String> {
        let ui = app.global::<CopyUi>();
        if !ui.get_open()
            || ui.get_page() != "ai"
            || !studio
                .session
                .as_ref()
                .is_some_and(|s| s.session_id() == self.session)
            || !studio.script.ready
            || studio.script.is_busy()
            || studio.script.generation.is_some()
        {
            return Ok(None);
        }
        let instruction = ui.get_requirements().to_string();
        if instruction.trim().is_empty() || instruction.len() > 8192 {
            return Err("请填写有效的生成或改写要求".into());
        }
        let body = ui.get_draft().to_string();
        if studio.script.snapshot.is_none() {
            if studio.script.legacy.is_some() {
                return Err("本工程有旧版文案，请先在 AI 助手的文案页复制旧稿或保存新版本".into());
            }
            self.pending = Some((instruction, body));
            studio.save_script_text(String::new());
            studio.script.publish(app);
            return Ok(None);
        }
        self.pending = None;
        self.history(&ui, &studio.script)?;
        Ok(Some((instruction, body)))
    }

    fn pending_ready(&mut self, studio: &Studio, ui: &CopyUi) -> bool {
        if studio.script.is_busy() {
            return false;
        }
        let Some((instruction, body)) = self.pending.take() else {
            return false;
        };
        ui.get_open()
            && ui.get_page() == "ai"
            && studio.script.snapshot.is_some()
            && instruction == ui.get_requirements().as_str()
            && body == ui.get_draft().as_str()
    }
}

pub(super) fn install(app: &App) {
    let state = std::rc::Rc::new(RefCell::new(Library::default()));
    let generation = state.clone();
    app.global::<CopyUi>().on_generate(move || {
        let mut input = None;
        Shell::with(|shell, app| {
            let mut studio = shell.studio.borrow_mut();
            let ui = app.global::<CopyUi>();
            ui.set_notice("".into());
            match generation.borrow_mut().prepare_request(&mut studio, &app) {
                Ok(request) => input = request,
                Err(message) => ui.set_notice(message.into()),
            }
        });
        if let Some((instruction, body)) = input {
            match crate::embedded::submit_copy_generation(instruction.clone(), &body) {
                Ok(()) => {
                    let mut library = generation.borrow_mut();
                    library.initial_instruction = instruction;
                    library.waiting = true;
                }
                Err(error) => super::with_studio(|studio| studio.script.error = error),
            }
        }
    });
    app.global::<CopyUi>().on_action(move |action, value| {
        let value = if action == "import" {
            let Some(path) = rfd::FileDialog::new()
                .set_title("导入单条文案")
                .add_filter("TXT", &["txt"])
                .pick_file()
            else {
                return;
            };
            path.to_string_lossy().into_owned()
        } else {
            value.to_string()
        };
        Shell::with(|shell, app| {
            let Ok(mut studio) = shell.studio.try_borrow_mut() else {
                return;
            };
            let ui = app.global::<CopyUi>();
            let Ok(mut library) = state.try_borrow_mut() else {
                return;
            };
            if let Err(error) = library.handle(&mut studio, &app, action.as_str(), &value) {
                if ui.get_open() {
                    ui.set_notice(error.into());
                } else {
                    studio.notify(&error, true);
                }
            }
            if matches!(action.as_str(), "place" | "open" | "candidate" | "store") {
                studio.publish(&app, &shell.models);
            }
            if action == "poll" && library.pending_ready(&studio, &ui) {
                drop(library);
                drop(studio);
                ui.invoke_generate();
            }
        });
    });
}
