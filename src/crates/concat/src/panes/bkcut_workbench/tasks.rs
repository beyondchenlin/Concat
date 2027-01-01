//! Live work is persisted with the queue. Receipts and diagnostics contain no URLs or captions.
use super::*;
use crate::ui::TaskCenterRow;
use std::collections::BTreeSet;
const FILTERS: [&str; 6] = ["全部状态", "排队中", "下载中", "待继续", "失败", "最近回执"];
const PLATFORMS: [(&str, &str); 5] = [
    ("", "全部平台"),
    ("DY", "抖音"),
    ("KS", "快手"),
    ("XHS", "小红书"),
    ("IG", "Instagram"),
];

#[derive(Default, Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Book {
    jobs: BTreeMap<String, Entry>,
    history: Vec<Entry>,
    events: Vec<Entry>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Entry {
    batch: String,
    token: String,
    site: String,
    position: usize,
    tries: u32,
    at: u64,
    phase: String,
    reason: String,
}
#[derive(Default, Clone)]
pub(super) struct Filter {
    platform: usize,
    status: usize,
    batch: String,
}
fn make(key: &str, batch: &str, position: usize) -> Entry {
    Entry {
        batch: batch.to_owned(),
        token: short_id("t"),
        site: key.split_once('-').map_or("", |x| x.0).into(),
        position,
        tries: 0,
        at: now_ms(),
        phase: "排队中".into(),
        reason: String::new(),
    }
}
impl Book {
    fn event(&mut self, entry: Entry) {
        if matches!(
            entry.phase.as_str(),
            "主页探测"
                | "已暂停"
                | "已完成"
                | "已收录"
                | "已移出"
                | "失败"
                | "已中断"
                | "已恢复"
                | "批次暂停"
        ) {
            self.history.insert(0, entry.clone());
            self.history.truncate(50);
        }
        self.events.push(entry);
        if self.events.len() > 1000 {
            self.events.drain(..self.events.len() - 1000);
        }
    }
    pub(super) fn change(&mut self, key: &str, phase: &str, reason: &str) {
        let e = self
            .jobs
            .entry(key.into())
            .or_insert_with(|| make(key, &short_id("b"), 1));
        if e.phase == phase && e.reason == reason && phase != "排队中" {
            return;
        }
        if phase == "下载中" {
            e.tries += 1;
        }
        e.phase = phase.into();
        e.at = now_ms();
        e.reason = reason.into();
        let record = e.clone();
        if matches!(phase, "已完成" | "已移出" | "已恢复") {
            self.jobs.remove(key);
        }
        self.event(record);
    }
    pub(super) fn queue(&mut self, keys: &[String]) {
        self.queue_ranked(keys, &short_id("b"), &[]);
    }
    pub(super) fn queue_ranked(&mut self, keys: &[String], batch: &str, ranks: &[usize]) {
        for (i, k) in keys.iter().enumerate() {
            self.jobs
                .entry(k.clone())
                .or_insert_with(|| make(k, batch, ranks.get(i).copied().unwrap_or(i + 1)));
            self.change(k, "排队中", "");
        }
    }
    #[cfg(target_os = "windows")]
    pub(super) fn profile(&mut self, site: &str, count: usize, batch: &str, scan: Option<&str>) {
        let mut e = make(&format!("{site}-profile"), batch, count);
        e.phase = if scan.is_some() {
            "主页探测"
        } else {
            "已收录"
        }
        .into();
        e.reason = scan.unwrap_or("主页批选").into();
        self.event(e);
    }
    pub(super) fn capture(&mut self, site: &str, count: usize, reason: &str) {
        if count == 0 && !reason.starts_with("离线导入") {
            return;
        }
        let mut e = make(&format!("{site}-capture"), &short_id("b"), count);
        e.phase = "已收录".into();
        e.reason = reason.into();
        self.event(e);
    }
    pub(super) fn restore(&mut self, keys: &[String], failed: &BTreeSet<String>) {
        let batch = short_id("b");
        for (i, k) in keys.iter().enumerate() {
            self.jobs
                .entry(k.clone())
                .or_insert_with(|| make(k, &batch, i + 1));
            self.change(k, "已中断", "上次未完成，请确认后继续");
        }
        for k in failed {
            if !self.jobs.contains_key(k) {
                self.change(k, "失败", "旧任务待重试");
            }
        }
    }
    pub(super) fn forget(&mut self, key: &str) {
        self.jobs.remove(key);
    }
    pub(super) fn held(&self, key: &str) -> bool {
        self.jobs
            .get(key)
            .is_some_and(|e| matches!(e.phase.as_str(), "已暂停" | "已中断" | "批次暂停"))
    }
    fn diagnostics(&self) -> String {
        use sha2::{Digest, Sha256};
        let id = |s: &str| format!("{:x}", Sha256::digest(s.as_bytes()))[..12].to_owned();
        let mut text="BK CUT / Windows / material-v1\ntime_ms\tbatch\ttask\tsite\tposition\tattempt\tstate\treason\n".to_string();
        for e in &self.events {
            let site = PLATFORMS
                .iter()
                .find(|p| p.0 == e.site)
                .map_or("ALL", |p| p.0);
            let phase = match e.phase.as_str() {
                "排队中" | "已中断" | "已暂停" | "下载中" | "失败" | "已完成" | "已移出"
                | "已恢复" | "批次暂停" | "已收录" | "主页探测" => e.phase.as_str(),
                _ => "其他",
            };
            let reason = classify(&e.reason);
            text += &format!(
                "{}\t{}\t{}\t{site}\t{}\t{}\t{phase}\t{reason}\n",
                e.at,
                id(&e.batch),
                id(&e.token),
                e.position,
                e.tries
            );
        }
        text
    }
}
fn classify(msg: &str) -> &'static str {
    if msg.is_empty() {
        return "-";
    }
    for (needle, label) in [
        ("无新增", "idle"),
        ("末尾", "end"),
        ("50 条", "limit"),
        ("暂停", "paused"),
        ("网络", "network"),
        ("限流", "rate_limit"),
        ("验证", "verification"),
        ("登录", "login"),
        ("完整", "integrity"),
        ("保存", "storage"),
        ("空间", "storage"),
        ("重复", "duplicate"),
        ("不一致", "identity"),
        ("主页", "profile"),
        ("分享", "share"),
        ("导入", "import"),
        ("中断", "interrupted"),
        ("原片", "media"),
    ] {
        if msg.contains(needle) {
            return label;
        }
    }
    "other"
}
fn short(s: &str) -> &str {
    s.get(s.len().saturating_sub(6)..).unwrap_or(s)
}
fn visible(st: &DesktopWorkbenchState) -> Vec<(String, &Entry)> {
    let f = &st.downloads.filter;
    let book = &st.persisted.tasks;
    let mut rows: Vec<_> = if f.status == 5 {
        book.history
            .iter()
            .enumerate()
            .map(|(i, e)| (format!("history-{i}"), e))
            .collect()
    } else {
        let live: BTreeSet<_> = st.persisted.materials.iter().map(|m| &m.key).collect();
        book.jobs
            .iter()
            .filter(|(k, _)| live.contains(*k))
            .map(|(k, e)| (k.clone(), e))
            .collect()
    };
    rows.retain(|(_, e)| {
        (f.platform == 0 || e.site == PLATFORMS[f.platform].0)
            && (f.batch.is_empty() || f.batch == e.batch)
            && match f.status {
                0 | 5 => true,
                3 => matches!(e.phase.as_str(), "已中断" | "已暂停" | "批次暂停"),
                _ => e.phase == FILTERS[f.status],
            }
    });
    rows.sort_by_key(|(_, e)| (std::cmp::Reverse(e.at), e.position));
    rows
}
pub(super) fn render(app: &App, st: &DesktopWorkbenchState) {
    let wb = app.global::<BkCutWorkbench>();
    if !wb.get_task_open() {
        return;
    }
    let f = &st.downloads.filter;
    let rows = visible(st);
    let count = |phase: &str| rows.iter().filter(|(_, e)| e.phase == phase).count();
    let unresolved = rows.iter().filter(|(k, _)| k.contains("-url:")).count();
    let summary = if f.status == 5 {
        format!("最近回执 · {} 条 · 最多保留 50 条", rows.len())
    } else {
        format!(
            "当前 {} 条 · 排队 {} · 下载 {} · 暂停 {} · 中断 {} · 失败 {} · 未解析 {unresolved}",
            rows.len(),
            count("排队中"),
            count("下载中"),
            count("已暂停") + count("批次暂停"),
            count("已中断"),
            count("失败")
        )
    };
    wb.set_task_summary(summary.into());
    wb.set_task_platform(PLATFORMS[f.platform].1.into());
    wb.set_task_filter(FILTERS[f.status].into());
    wb.set_task_batch(if f.batch.is_empty() {
        "全部批次".into()
    } else {
        format!("批次 {}", short(&f.batch)).into()
    });
    let names: BTreeMap<_, _> = st
        .persisted
        .materials
        .iter()
        .map(|m| (&m.key, m.fields.get("title")))
        .collect();
    let items = rows
        .into_iter()
        .map(|(key, e)| {
            let platform = PLATFORMS
                .iter()
                .find(|p| p.0 == e.site)
                .map_or("采集", |p| p.1);
            let title = names
                .get(&key)
                .copied()
                .flatten()
                .filter(|t| !t.is_empty() && !key.contains("-url:"))
                .map_or_else(
                    || format!("{platform} · 任务 {}", short(&e.token)),
                    Clone::clone,
                );
            let time = chrono::DateTime::from_timestamp_millis(e.at as i64)
                .map(|t| {
                    (t + chrono::Duration::hours(8))
                        .format("%m-%d %H:%M")
                        .to_string()
                })
                .unwrap_or_default();
            let pos = if matches!(e.phase.as_str(), "已收录" | "主页探测") {
                format!("{} 条", e.position)
            } else {
                format!("第 {} 项 · 尝试 {} 次", e.position, e.tries)
            };
            let mut detail = format!("{time} · {platform} · {pos}");
            if !e.reason.is_empty() {
                detail.push_str(" · ");
                detail.push_str(&e.reason);
            }
            TaskCenterRow {
                key: key.into(),
                title: format!("{}   {title}", e.phase).into(),
                detail: detail.into(),
                batch: format!("批次 {}", short(&e.batch)).into(),
                can_pause: f.status != 5 && e.phase == "排队中",
                can_retry: f.status != 5 && !matches!(e.phase.as_str(), "排队中" | "下载中"),
                can_remove: f.status != 5 && e.phase != "下载中",
            }
        })
        .collect::<Vec<_>>();
    wb.set_task_rows(ModelRc::new(VecModel::from(items)));
}
fn operate(st: &mut DesktopWorkbenchState, op: &str, key: &str) -> Result<String, String> {
    let rows = visible(st);
    let mut keys: Vec<_> = rows
        .into_iter()
        .filter(|(k, e)| {
            (key.is_empty() || k == key)
                && match op {
                    "pause" => e.phase == "排队中",
                    "resume" => matches!(e.phase.as_str(), "已暂停" | "已中断" | "批次暂停"),
                    "retry" => e.phase == "失败",
                    "restart" => {
                        !key.is_empty() && !matches!(e.phase.as_str(), "下载中" | "排队中")
                    }
                    "remove" => !key.is_empty() && e.phase != "下载中",
                    _ => false,
                }
        })
        .map(|(k, _)| k)
        .collect();
    if st.downloads.filter.status == 5 || keys.is_empty() {
        return Err("当前筛选范围没有可操作的任务".into());
    }
    keys.sort_by_key(|k| {
        st.persisted
            .tasks
            .jobs
            .get(k)
            .map(|e| (e.batch.clone(), e.position))
    });
    let before = st.persisted.clone();
    let old_pending = st.downloads.pending.clone();
    let old_links = (op == "remove").then(|| st.downloads.links.clone());
    let paused = st.downloads.paused;
    let mut changed = 0;
    let mut blocked = 0;
    if paused && matches!(op, "resume" | "restart" | "retry") {
        // The global pause is split into individual holds before a scoped restart.
        for k in st.downloads.pending.drain(..) {
            if !st.persisted.tasks.held(&k) {
                st.persisted.tasks.change(&k, "已暂停", "手动暂停");
            }
        }
        st.downloads.paused = false;
    }
    for k in keys {
        if st.downloads.current.as_ref() == Some(&k) {
            continue;
        }
        match op {
            "pause" | "remove" => {
                st.downloads.pending.retain(|v| v != &k);
                if op == "remove" {
                    st.downloads.links.remove(&k);
                    st.persisted.download_failed.remove(&k);
                    st.persisted.tasks.change(&k, "已移出", "");
                } else {
                    st.persisted.tasks.change(&k, "已暂停", "手动暂停");
                }
            }
            _ => {
                let Some(m) = st.persisted.materials.iter().find(|m| m.key == k) else {
                    continue;
                };
                if st
                    .persisted
                    .download_holds
                    .get(&m.site_code)
                    .is_some_and(|until| *until > now_ms())
                {
                    blocked += 1;
                    continue;
                }
                if m.available()
                    || m.fields.get("url").is_none_or(String::is_empty)
                    || st.downloads.pending.contains(&k)
                {
                    continue;
                }
                st.downloads.pending.push_back(k.clone());
                st.persisted.tasks.change(&k, "排队中", "重新开始");
                st.persisted.download_failed.remove(&k);
            }
        }
        changed += 1;
    }
    if let Err(err) = st.save() {
        st.persisted = before;
        st.downloads.pending = old_pending;
        if let Some(links) = old_links {
            st.downloads.links = links;
        }
        st.downloads.paused = paused;
        return Err(err.to_string());
    }
    if changed > 0 && st.downloads.current.is_none() && matches!(op, "resume" | "restart" | "retry")
    {
        st.downloads.streak.clear();
    }
    if op == "remove" {
        st.downloads.prepared.remove(key);
    }
    Ok(format!("已处理 {changed} 条 · 平台限流暂缓 {blocked} 条"))
}
pub(super) fn wire(app: &App, state: Rc<RefCell<DesktopWorkbenchState>>) {
    let weak = app.as_weak();
    let callback = move |op: SharedString, key: SharedString| {
        let Some(app) = weak.upgrade() else { return };
        let wb = app.global::<BkCutWorkbench>();
        let mut st = state.borrow_mut();
        wb.set_task_notice("".into());
        match op.as_str() {
            "cancel" if st.downloads.current.as_deref() == Some(key.as_str()) => {
                st.downloads
                    .cancel
                    .store(true, std::sync::atomic::Ordering::Release);
                wb.set_task_notice("正在取消下载".into());
                return;
            }
            "show" => {
                if st.capture_draft(&app) && st.save().is_err() {
                    wb.set_status_notice("无法保存学习稿".into());
                    return;
                }
                st.downloads.filter = Filter {
                    platform: PLATFORMS
                        .iter()
                        .position(|p| p.0 == st.site_filter)
                        .unwrap_or(0),
                    ..Default::default()
                };
                wb.set_task_open(true);
            }
            "close" => {
                wb.set_task_open(false);
                st.publish(&app);
                return;
            }
            "reset" => st.downloads.filter = Filter::default(),
            "history" => {
                st.downloads.filter.status = if st.downloads.filter.status == 5 {
                    0
                } else {
                    5
                }
            }
            "filter" => {
                st.downloads.filter.status = (st.downloads.filter.status + 1) % FILTERS.len()
            }
            "platform" => {
                st.downloads.filter.platform = (st.downloads.filter.platform + 1) % PLATFORMS.len()
            }
            "focus" => {
                let batch = visible(&st)
                    .iter()
                    .find(|(k, _)| k == key.as_str())
                    .map(|(_, e)| e.batch.clone());
                if let Some(batch) = batch {
                    st.downloads.filter.batch = batch;
                }
            }
            "batch" => {
                let mut list = st
                    .persisted
                    .tasks
                    .jobs
                    .values()
                    .chain(&st.persisted.tasks.history)
                    .map(|e| e.batch.clone())
                    .collect::<Vec<_>>();
                list.sort();
                list.dedup();
                list.reverse();
                let i = list
                    .iter()
                    .position(|s| *s == st.downloads.filter.batch)
                    .map_or(0, |i| i + 1);
                st.downloads.filter.batch = list.get(i).cloned().unwrap_or_default();
            }
            "export" => {
                let log = st.persisted.tasks.diagnostics();
                drop(st);
                if let Some(path) = rfd::FileDialog::new()
                    .set_file_name("BK-CUT-tasks.tsv")
                    .save_file()
                {
                    let msg = if fs::write(path, log).is_ok() {
                        "已导出最近 1000 条以内的诊断事件，不含链接或私人文本"
                    } else {
                        "诊断日志写入失败"
                    };
                    wb.set_task_notice(msg.into());
                }
                return;
            }
            _ => {
                let result = operate(&mut st, &op, &key);
                if result.is_ok() {
                    pump_downloads(&app, &mut st);
                }
                wb.set_task_notice(result.unwrap_or_else(|e| e).into());
                st.publish(&app);
            }
        }
        render(&app, &st);
    };
    app.global::<BkCutWorkbench>().on_task_action(callback);
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_task_center_restart_scope_and_retry() {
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
                let root = std::env::temp_dir().join(short_id("task-native"));
                let mut st = DesktopWorkbenchState::load(&root);
                st.persisted.materials =
                    parse_worktable_csv("平台,作品编号\n抖音,7312345678901234567\nIns,abcde")
                        .unwrap();
                let keys = st
                    .persisted
                    .materials
                    .iter()
                    .map(|m| m.key.clone())
                    .collect::<Vec<_>>();
                assert_eq!(keys.len(), 2);
                st.persisted.tasks.queue(&keys);
                st.downloads.pending.extend(keys.clone());
                st.save().unwrap();
                let state = Rc::new(RefCell::new(DesktopWorkbenchState::load(&root)));
                wire(&app, state.clone());
                let wb = app.global::<BkCutWorkbench>();
                let action = |op: &str| wb.invoke_task_action(op.into(), "".into());
                action("show");
                action("reset");
                assert_eq!(wb.get_task_rows().row_count(), 2);
                action("platform");
                assert_eq!(wb.get_task_rows().row_count(), 1);
                {
                    let mut st = state.borrow_mut();
                    operate(&mut st, "resume", "").unwrap();
                    assert_eq!(st.downloads.pending.len(), 1);
                    let key = st.downloads.pending.pop_front().unwrap();
                    assert!(key.starts_with("DY-"));
                    assert!(st.persisted.tasks.held("IG-abcde"));
                    st.persisted.tasks.change(&key, "下载中", "");
                    let idx = st
                        .persisted
                        .materials
                        .iter()
                        .position(|m| m.key == key)
                        .unwrap();
                    record_failure(&mut st, "DY", idx, download::Failure::Invalid);
                    operate(&mut st, "retry", "").unwrap();
                    assert!(operate(&mut st, "retry", "").is_err());
                    assert_eq!(st.downloads.pending.len(), 1);
                    assert!(st.persisted.tasks.held("IG-abcde"));
                    operate(&mut st, "pause", "").unwrap();
                    assert!(st.downloads.pending.is_empty());
                    assert!(st.persisted.tasks.held(&key));
                }
                action("history");
                assert!(wb.get_task_rows().row_count() >= 2);
                action("close");
                assert!(!wb.get_task_open());
                fs::remove_dir_all(root).unwrap();
            })
            .unwrap()
            .join()
            .unwrap();
    }
    #[test]
    fn log_bounds_and_redaction() {
        let mut book = Book::default();
        for _ in 0..1010 {
            book.capture("DY", 50, "https://secret.example/?cookie=123");
        }
        assert_eq!(book.history.len(), 50);
        let log = book.diagnostics();
        assert_eq!(log.lines().count(), 1002);
        assert!(!log.contains("secret") && !log.contains("cookie"));
    }
}

#[cfg(test)]
#[test]
#[ignore = "requires two explicit public video samples in BK_CUT_TASK_LINKS"]
fn live_task_center_callbacks() {
    use slint::platform::{
        EventLoopProxy, Platform, WindowAdapter,
        software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    };
    use std::sync::mpsc::{Sender, channel};
    type Event = Box<dyn FnOnce() + Send>;
    #[derive(Clone)]
    struct Proxy(Sender<Event>);
    impl EventLoopProxy for Proxy {
        fn quit_event_loop(&self) -> Result<(), slint::EventLoopError> {
            Ok(())
        }
        fn invoke_from_event_loop(&self, event: Event) -> Result<(), slint::EventLoopError> {
            self.0
                .send(event)
                .map_err(|_| slint::EventLoopError::EventLoopTerminated)
        }
    }
    struct Native(Rc<MinimalSoftwareWindow>, Proxy);
    impl Platform for Native {
        fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, slint::PlatformError> {
            Ok(self.0.clone())
        }
        fn new_event_loop_proxy(&self) -> Option<Box<dyn EventLoopProxy>> {
            Some(Box::new(self.1.clone()))
        }
    }
    std::thread::Builder::new()
        .stack_size(32 << 20)
        .spawn(|| {
            let (tx, rx) = channel();
            let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
            slint::platform::set_platform(Box::new(Native(window.clone(), Proxy(tx)))).unwrap();
            let app = App::new().unwrap();
            crate::i18n::install(&app);
            app.set_on_start(true);
            window.set_size(slint::PhysicalSize::new(1440, 920));
            let root = std::env::temp_dir().join(short_id("task-live"));
            let out = PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap());
            let mut st = DesktopWorkbenchState::load(&root);
            let keys = share_links(&std::env::var("BK_CUT_TASK_LINKS").unwrap())
                .into_iter()
                .map(|link| add_link(&mut st, link, String::new()))
                .collect::<Vec<_>>();
            assert_eq!(keys.len(), 2);
            st.persisted.tasks.queue(&keys);
            st.downloads.pending.extend(keys.clone());
            st.save().unwrap();
            let state = Rc::new(RefCell::new(DesktopWorkbenchState::load(&root)));
            DESKTOP_WB_STATE.with(|slot| *slot.borrow_mut() = Some(state.clone()));
            wire(&app, state.clone());
            let wb = app.global::<BkCutWorkbench>();
            wb.set_active_section(2);
            let action = |op: &str, key: &str| wb.invoke_task_action(op.into(), key.into());
            let capture = |file: &str| {
                slint::platform::update_timers_and_animations();
                let img = app.window().take_snapshot().unwrap();
                image::save_buffer(
                    out.join(file),
                    img.as_bytes(),
                    img.width(),
                    img.height(),
                    image::ColorType::Rgba8,
                )
                .unwrap();
            };
            action("show", "");
            action("reset", "");
            // Model a prior network failure on the first job, then use the actual retry callback.
            {
                let mut st = state.borrow_mut();
                let idx = st
                    .persisted
                    .materials
                    .iter()
                    .position(|m| m.key == keys[0])
                    .unwrap();
                st.downloads.pending.retain(|k| k != &keys[0]);
                record_failure(&mut st, "DY", idx, download::Failure::Unavailable);
            }
            action("retry", "");
            action("resume", "");
            action("pause", &keys[1]);
            assert!(state.borrow().persisted.tasks.held(&keys[1]));
            capture("Windows-running.png");
            let drain = || {
                let deadline = std::time::Instant::now() + std::time::Duration::from_secs(120);
                while state.borrow().downloads.current.is_some() {
                    rx.recv_timeout(deadline.saturating_duration_since(std::time::Instant::now()))
                        .unwrap()();
                }
            };
            drain();
            assert!(state.borrow().persisted.tasks.held(&keys[1]));
            action("resume", "");
            drain();
            if !state.borrow().persisted.download_failed.is_empty() {
                action("retry", "");
                drain();
            }
            action("history", "");
            capture("Windows-history.png");
            let db = &state.borrow().persisted;
            fs::write(out.join("Windows.tsv"), db.tasks.diagnostics()).unwrap();
            assert_eq!(db.materials.iter().filter(|m| m.available()).count(), 2);
            assert_eq!(
                db.tasks
                    .history
                    .iter()
                    .filter(|e| e.phase == "已完成")
                    .count(),
                2
            );
            assert!(db.tasks.jobs.is_empty());
            fs::remove_dir_all(root).unwrap();
        })
        .unwrap()
        .join()
        .unwrap();
}
