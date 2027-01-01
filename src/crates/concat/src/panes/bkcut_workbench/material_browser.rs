// SPDX-License-Identifier: AGPL-3.0-or-later
//! A visible platform window, isolated from the assistant WebView and the user's browser.
//! Public Instagram downloads use a separate InPrivate profile on the download STA.
use super::download;
mod cookies;
mod host;
mod passive;
pub(super) use host::{open, resolve};
use std::sync::atomic::{AtomicBool, Ordering};
pub(super) fn home(site: &str) -> Option<&'static str> {
    Some(match site {
        "DY" => "douyin.com",
        "KS" => "kuaishou.com",
        "XHS" => "xiaohongshu.com",
        "IG" => "instagram.com",
        _ => return None,
    })
}
fn login_allowed(site: &str, raw: &str) -> bool {
    let Ok(url) = url::Url::parse(raw) else {
        return false;
    };
    if download::page_allowed(site, raw) {
        return true;
    }
    if url.scheme() != "https"
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return false;
    }
    let hosts: &[&str] = match site {
        "IG" => &["facebook.com", "meta.com"],
        "DY" => &["bytedance.com"],
        "XHS" => &["rednote.com"],
        "KS" => &["gifshow.com", "chenzhongtech.com"],
        _ => return false,
    };
    let host = url.domain().unwrap_or_default();
    hosts
        .iter()
        .any(|s| host == *s || host.strip_suffix(s).is_some_and(|pre| pre.ends_with('.')))
}
pub(super) fn manage(
    site: &str,
    root: PathBuf,
    clear: bool,
    import: Option<String>,
) -> &'static str {
    if clear {
        return if host::clear(site, root).unwrap_or(false) {
            "已清除该平台的登录态"
        } else {
            "浏览器仍在退出，请稍后重试"
        };
    }
    match host::cookies(site, root, import) {
        Ok(c) if cookies::logged_in(site, &c) => "已检测到登录凭据",
        Ok(_) => "未检测到登录凭据，请在平台窗口登录",
        Err(_) => "请检查 Cookie 文件，或安装 Microsoft Edge WebView2 Evergreen 运行时",
    }
}

use std::{cell::RefCell, path::PathBuf, rc::Rc, sync::mpsc};
use webview2_com::{
    CoTaskMemPWSTR, CoreWebView2EnvironmentOptions, CreateCoreWebView2ControllerCompletedHandler,
    CreateCoreWebView2EnvironmentCompletedHandler, DownloadStartingEventHandler,
    ExecuteScriptCompletedHandler, LaunchingExternalUriSchemeEventHandler,
    Microsoft::Web::WebView2::Win32::*, NavigationCompletedEventHandler,
    NavigationStartingEventHandler, NewWindowRequestedEventHandler,
    PermissionRequestedEventHandler,
};
use windows::{
    Win32::{
        Foundation::{HWND, LPARAM, LRESULT, RECT, WPARAM},
        System::{
            Com::{COINIT_APARTMENTTHREADED, CoInitializeEx, CoUninitialize},
            LibraryLoader::GetModuleHandleW,
        },
        UI::WindowsAndMessaging::*,
    },
    core::{HSTRING, Interface, PCWSTR, PWSTR, w},
};
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
pub(super) struct Selection {
    pub links: Vec<(String, String)>,
    pub ranks: Vec<usize>,
    pub batch: String,
    pub download: bool,
    pub scan: Option<(usize, &'static str)>,
    pub source: Option<download::Source>,
}
const ACTION: u32 = WM_APP + 30;
// WebView2 pumps the STA even inside async completion waits. Preserve commands
// for the outer loop instead of running reentrant toolbar actions in WndProc.
type Resize = (HWND, HWND, ICoreWebView2Controller, bool);
thread_local! {
    static VISIBLE: RefCell<Option<Resize>> = const { RefCell::new(None) };
    static COMMANDS: RefCell<std::collections::VecDeque<usize>> = const { RefCell::new(std::collections::VecDeque::new()) };
}
struct Interactive;
impl Drop for Interactive {
    fn drop(&mut self) {
        VISIBLE.with(|v| v.take());
        COMMANDS.with(|q| q.borrow_mut().clear());
    }
}
fn queue_command(action: usize) {
    COMMANDS.with(|q| {
        let mut q = q.borrow_mut();
        if action != 73 || !q.contains(&73) {
            q.push_back(action);
        }
    });
}
#[test]
fn nested_dispatch_preserves_clicks_and_coalesces_timer() {
    let _interactive = Interactive;
    for action in [1, 73, 2, 73, 1] {
        queue_command(action);
    }
    COMMANDS.with(|q| assert_eq!(*q.borrow(), [1, 73, 2, 1]));
}
unsafe extern "system" fn procedure(hwnd: HWND, msg: u32, w: WPARAM, l: LPARAM) -> LRESULT {
    // SAFETY: the OS supplies the current window and message, no application pointers.
    unsafe {
        if msg == WM_COMMAND && (1..=6).contains(&w.0) || msg == WM_TIMER && w.0 == 73 {
            queue_command(w.0);
            return LRESULT(0);
        }
        if msg == WM_SIZE
            && let Some((owner, list, ctrl, sidebar)) = VISIBLE.with(|v| v.borrow().clone())
            && owner == hwnd
        {
            let mut rect = RECT::default();
            if GetClientRect(hwnd, &mut rect).is_ok() && rect.bottom > 40 && rect.right > 0 {
                rect.top = 40;
                if sidebar {
                    let full = rect.right;
                    rect.right = (full - 320).max(240);
                    let _ = MoveWindow(
                        list,
                        rect.right,
                        40,
                        (full - rect.right).max(0),
                        rect.bottom - 40,
                        true,
                    );
                }
                let _ = ctrl.SetBounds(rect);
            }
        }
        DefWindowProcW(hwnd, msg, w, l)
    }
}
struct Window(HWND);
impl Drop for Window {
    fn drop(&mut self) {
        unsafe {
            if IsWindow(Some(self.0)).as_bool() {
                let _ = DestroyWindow(self.0);
            }
        }
    }
}
struct Apartment;
impl Drop for Apartment {
    fn drop(&mut self) {
        unsafe { CoUninitialize() }
    }
}
struct Controller(ICoreWebView2Controller);
impl Drop for Controller {
    fn drop(&mut self) {
        unsafe {
            let _ = self.0.Close();
        }
    }
}

fn read(
    get: impl FnOnce(&mut PWSTR) -> windows::core::Result<()>,
) -> windows::core::Result<String> {
    let mut p = PWSTR::null();
    let result = get(&mut p);
    let owned = CoTaskMemPWSTR::from(p);
    result?;
    Ok(owned.to_string())
}
fn source(view: &ICoreWebView2) -> windows::core::Result<String> {
    read(|v| unsafe { view.Source(v) })
}
fn snapshot(view: &ICoreWebView2, action: usize) -> Result<serde_json::Value> {
    let (tx, rx) = mpsc::channel();
    let expected = serde_json::to_string(&source(view)?)?;
    let view = view.clone();
    let script = HSTRING::from(format!(
        "{}({action},{expected})",
        include_str!("material-page.js")
    ));
    ExecuteScriptCompletedHandler::wait_for_async_operation(
        Box::new(move |handler| unsafe {
            view.ExecuteScript(&script, &handler)
                .map_err(webview2_com::Error::WindowsError)
        }),
        Box::new(move |status, value| {
            status?;
            let _ = tx.send(value);
            Ok(())
        }),
    )?;
    let text = rx.recv()?;
    if text.len() > 16 * 1024 * 1024 {
        return Err("snapshot too large".into());
    }
    Ok(serde_json::from_str(&text)?)
}

#[cfg(test)]
fn select(
    site: &str,
    bound: Option<&str>,
    owner: Option<&str>,
    current: &str,
    data: &serde_json::Value,
    action: usize,
    collected: &std::collections::HashSet<String>,
) -> std::result::Result<Selection, &'static str> {
    select_with_capture(None, site, bound, owner, current, data, action, collected)
}
fn select_with_capture(
    capture: Option<&download::capture::Capture>,
    site: &str,
    bound: Option<&str>,
    owner: Option<&str>,
    current: &str,
    data: &serde_json::Value,
    action: usize,
    collected: &std::collections::HashSet<String>,
) -> std::result::Result<Selection, &'static str> {
    if data.is_null() {
        return Err("未识别到唯一可保存的播放源，请播放作品后重试");
    }
    if data["page"] != current {
        return Err("页面已变化，请重新确认");
    }
    if data["gate"] == true {
        return Err("请在平台页面完成登录或验证");
    }
    if action == 3 {
        let page = url::Url::parse(current).map_err(|_| "主页地址无效")?;
        if owner.is_none() || download::profile(site, &page).as_deref() != owner {
            return Err("请先从素材库打开对应的博主主页");
        }
        let mut seen = std::collections::HashSet::new();
        let links = data["items"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|a| {
                let url = a[0].as_str()?;
                let id = download::page_id(site, url)?;
                if url.len() > 4096 || collected.contains(&id) || !seen.insert(id) {
                    return None;
                }
                Some((
                    capture
                        .and_then(|c| c.link(site, url))
                        .or_else(|| download::internal_fetch_link(site, url))?,
                    a[1].as_str().unwrap_or("").chars().take(180).collect(),
                ))
            })
            .take(50)
            .collect::<Vec<_>>();
        return Ok(Selection {
            links,
            ranks: vec![],
            batch: String::new(),
            download: false,
            scan: None,
            source: None,
        });
    }
    let id = bound.ok_or("请用具体作品链接打开")?;
    let prepared = download::captured_source(site, id, current, data, action == 2, capture)
        .map_err(|e| e.message())?;
    Ok(Selection {
        links: vec![(
            download::internal_fetch_link(site, current).ok_or("作品链接无效")?,
            String::new(),
        )],
        source: Some(prepared),
        ranks: vec![],
        batch: String::new(),
        download: false,
        scan: None,
    })
}

type Post = std::result::Result<download::Source, download::Failure>;
enum Mode<'a> {
    Interactive(&'a dyn Fn(Selection)),
    Public(&'a mut Post, &'a AtomicBool),
    Resolve(&'a mut Post, &'a AtomicBool),
    Account(Option<&'a str>, &'a mut Vec<cookies::Cookie>),
    #[cfg(test)]
    ProfileCheck,
}

fn read_post(
    host: &host::Host,
    site: &str,
    cancel: &AtomicBool,
    view: &ICoreWebView2,
    capture: &RefCell<download::capture::Capture>,
    status: &std::cell::Cell<i32>,
) -> Post {
    use download::Failure::*;
    use std::time::{Duration, Instant};
    let start = Instant::now();
    let mut identified = false;
    let mut next = Duration::from_millis(1000);
    while start.elapsed() < Duration::from_secs(16) {
        // WebView2 delivers navigation and script callbacks on this STA.
        unsafe {
            let mut msg = MSG::default();
            while PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
                if msg.message == WM_QUIT {
                    return Err(Cancelled);
                }
                let _ = TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
        }
        if cancel.load(Ordering::Acquire) || host.cancelling() {
            return Err(Cancelled);
        }
        unsafe {
            let _ = MsgWaitForMultipleObjectsEx(None, 25, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
        }
        if start.elapsed() < next {
            continue;
        }
        next = start.elapsed() + Duration::from_millis(900);
        let current = source(view).map_err(|_| Runtime)?;
        if current == "about:blank" || current.is_empty() {
            continue;
        }
        if !download::page_allowed(site, &current) {
            return Err(if login_allowed(site, &current) {
                Login
            } else {
                Identity
            });
        }
        let url = url::Url::parse(&current).map_err(|_| Identity)?;
        if let Err(reason @ (Login | Gate)) = download::work(site, &url) {
            return Err(reason);
        }
        match status.get() {
            401 => return Err(Login),
            403 | 451 => return Err(Gate),
            429 => return Err(Wait(super::now_ms() + 60_000)),
            404 | 410 => return Err(PostUnavailable),
            ..=-1 | 400.. => return Err(Network),
            _ => {}
        }
        let data = snapshot(view, 1).map_err(|_| Runtime)?;
        if source(view).map_err(|_| Runtime)? != current || data["page"] != current {
            continue;
        }
        if data["gate"] == true {
            return Err(if data["state"] == "access" {
                Login
            } else {
                Gate
            });
        }
        if url::Url::parse(&current).is_ok_and(|u| u.path().starts_with("/share/")) {
            continue;
        }
        let id = capture.borrow().bound.clone().unwrap_or_default();
        if id.is_empty() {
            continue;
        }
        identified = true;
        match download::captured_source(site, &id, &current, &data, false, Some(&capture.borrow()))
        {
            Err(Unavailable) => continue,
            result => return result,
        }
    }
    Err(match status.get() {
        200..=299 if identified => Unavailable,
        200..=399 => Identity,
        _ => Network,
    })
}

#[derive(Default)]
struct Probe {
    seen: std::collections::HashSet<String>,
    pending: Vec<(String, String)>,
    ranks: Vec<usize>,
    target: usize,
    idle: usize,
    running: bool,
}
impl Probe {
    fn start(&mut self) {
        self.running = true;
        self.target = self.seen.len() + 50;
        self.idle = 0;
    }
    fn accept(&mut self, site: &str, links: Vec<(String, String)>, end: bool) -> &'static str {
        let before = self.seen.len();
        for pair in links {
            if self.seen.len() >= self.target {
                break;
            }
            if let Some(id) = download::page_id(site, &pair.0) {
                if self.seen.insert(id) {
                    self.ranks.push(self.seen.len());
                    self.pending.push(pair);
                }
            }
        }
        self.idle = if before == self.seen.len() {
            self.idle + 1
        } else {
            0
        };
        let reason = if self.seen.len() >= self.target {
            "本轮已满 50 条，可继续"
        } else if end {
            "已到主页末尾"
        } else if self.idle >= 6 {
            "连续 6 轮无新增，已停止"
        } else {
            return "正在探测";
        };
        self.running = false;
        reason
    }
}

fn navigation_problem(code: i32) -> Option<&'static str> {
    match code {
        -1 => Some("主页网络连接失败，请重新加载"),
        401 | 403 | 451 => Some("请在平台页面完成登录或验证"),
        429 => Some("平台限流，请稍后再试"),
        400.. => Some("平台页面不可用，请稍后再试"),
        _ => None,
    }
}

fn run(host: &host::Host, site: String, link: String, mode: Mode<'_>) -> Result<()> {
    if !download::page_allowed(&site, &link)
        || [
            "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS",
            "WEBVIEW2_BROWSER_EXECUTABLE_FOLDER",
            "WEBVIEW2_USER_DATA_FOLDER",
            "WEBVIEW2_PIPE_FOR_SCRIPT_DEBUGGER",
            "WEBVIEW2_WAIT_FOR_SCRIPT_DEBUGGER",
        ]
        .iter()
        .any(|key| std::env::var_os(key).is_some_and(|s| !s.is_empty()))
    {
        return Err("unsupported environment".into());
    }
    let public = matches!(&mode, Mode::Public(..));
    let hidden = !matches!(&mode, Mode::Interactive(_));
    let owner = Rc::new(RefCell::new(download::profile(
        &site,
        &url::Url::parse(&link)?,
    )));
    let follow_profile = site == "XHS" && download::xhs_short(&link);
    let capture = Rc::new(RefCell::new(download::capture::Capture::default()));
    capture.borrow_mut().navigate(&site, &link);
    // SAFETY: private STA, window and all COM resources are dropped in reverse order.
    unsafe {
        let instance = GetModuleHandleW(None)?.into();
        let class = w!("BkCutMaterialPage");
        let _ = RegisterClassW(&WNDCLASSW {
            hInstance: instance,
            lpszClassName: class,
            lpfnWndProc: Some(procedure),
            hCursor: LoadCursorW(None, IDC_ARROW)?,
            ..Default::default()
        });
        let window = Window(CreateWindowExW(
            if hidden {
                WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW
            } else {
                Default::default()
            },
            class,
            w!("BK CUT · 平台窗口"),
            if hidden {
                WS_POPUP | WS_DISABLED
            } else {
                WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN
            },
            CW_USEDEFAULT,
            CW_USEDEFAULT,
            1040,
            780,
            None,
            None,
            Some(instance),
            None,
        )?);
        let hwnd = window.0;
        let list = CreateWindowExW(
            WS_EX_CLIENTEDGE,
            w!("LISTBOX"),
            w!(""),
            WS_CHILD | WS_VSCROLL | WINDOW_STYLE((LBS_MULTIPLESEL | LBS_NOINTEGRALHEIGHT) as u32),
            0,
            40,
            300,
            540,
            Some(hwnd),
            Some(HMENU(8 as *mut _)),
            Some(instance),
            None,
        )?;
        if matches!(&mode, Mode::Interactive(_)) {
            for (n, label) in [
                "下载当前作品",
                "保存正在播放的视频",
                "探测 50 条 / 暂停",
                "全选 / 取消全选",
                "收录所选",
                "下载所选",
            ]
            .iter()
            .enumerate()
            {
                CreateWindowExW(
                    Default::default(),
                    w!("BUTTON"),
                    &HSTRING::from(*label),
                    WS_VISIBLE | WS_CHILD,
                    4 + 164 * n as i32,
                    4,
                    160,
                    32,
                    Some(hwnd),
                    Some(HMENU((n + 1) as *mut _)),
                    Some(instance),
                    None,
                )?;
            }
        }
        let env = host.environment(public)?;
        let opts = env.CreateCoreWebView2ControllerOptions()?;
        opts.SetIsInPrivateModeEnabled(public)?;
        let (tx, rx) = mpsc::channel();
        CreateCoreWebView2ControllerCompletedHandler::wait_for_async_operation(
            Box::new(move |cb| {
                env.CreateCoreWebView2ControllerWithOptions(hwnd, &opts, &cb)
                    .map_err(webview2_com::Error::WindowsError)
            }),
            Box::new(move |status, c| {
                status?;
                let _ = tx.send(c);
                Ok(())
            }),
        )?;
        let ctrl = Controller(rx.recv()?.ok_or("no controller")?);
        let view = ctrl.0.CoreWebView2()?;
        if hidden {
            view.cast::<ICoreWebView2_8>()?.SetIsMuted(true)?;
        }
        if let Mode::Account(import, out) = mode {
            *out = cookies::account(&view, &site, import)?;
            return Ok(());
        }
        let settings = view.Settings()?;
        settings.SetAreHostObjectsAllowed(false)?;
        settings.SetIsWebMessageEnabled(false)?;
        settings.SetAreDevToolsEnabled(false)?;
        settings.SetAreDefaultContextMenusEnabled(false)?;
        settings.SetAreDefaultScriptDialogsEnabled(false)?;
        let fill = settings.cast::<ICoreWebView2Settings4>()?;
        fill.SetIsPasswordAutosaveEnabled(false)?;
        fill.SetIsGeneralAutofillEnabled(false)?;
        #[cfg(test)]
        if link == "https://www.douyin.com/user/bkcut-offline-fixture" {
            // Exercise the real WebView2 JSON bridge without opening a window or visiting a platform.
            ctrl.0.SetBounds(RECT {
                left: 0,
                top: 0,
                right: 900,
                bottom: 600,
            })?;
            ctrl.0.SetIsVisible(true)?;
            let body = w!(
                r#"<html><head><title>fixture</title><script type="application/json">{"aweme_id":"7312345678901234567","video":{"play_addr":{"url_list":["https://a.douyinvod.com/unit"]}}}</script></head><body><input type="password" style="display:none"><main style="height:240px;overflow:auto" onscroll="this.lastChild.style.display='block'"><a href="https://www.douyin.com/video/7312345678901234567">sample</a><div style="height:320px"></div><a style="display:none" href="https://www.douyin.com/video/7312345678901234568">page-two</a></main><script>const feed=document.querySelector('main');setInterval(()=>{if(feed.scrollTop>0)feed.lastChild.style.display='block'},60)</script></body></html>"#
            );
            view.NavigateToString(body)?;
            let start = std::time::Instant::now();
            loop {
                let data = snapshot(&view, 3)?;
                if data["items"][0][1] == "sample" {
                    break;
                }
                if start.elapsed() > std::time::Duration::from_secs(12) {
                    return Err("offline card unavailable".into());
                }
                std::thread::sleep(std::time::Duration::from_millis(40));
            }
            let scroll = snapshot(&view, 4)?;
            if scroll["advanced"] != true {
                return Err(format!("scroll did not advance {scroll}").into());
            }
            while snapshot(&view, 3)?["items"][1][1] != "page-two" {
                if start.elapsed() > std::time::Duration::from_secs(15) {
                    return Err("offline scroll failed".into());
                }
                std::thread::sleep(std::time::Duration::from_millis(40));
            }
            let mut data = snapshot(&view, 1)?;
            let current = "https://www.douyin.com/video/7312345678901234567";
            data["page"] = serde_json::json!(current);
            let result = select(
                "DY",
                Some("7312345678901234567"),
                None,
                current,
                &data,
                1,
                &Default::default(),
            )?;
            if result.source.is_none() || !snapshot(&view, 2)?.is_null() {
                return Err("wrong snapshot".into());
            }
            let partial = w!(
                r#"<html><body><main><a href="https://www.douyin.com/video/7312345678901234567">public</a><p>登录后查看更多</p></main></body></html>"#
            );
            view.NavigateToString(partial)?;
            let start = std::time::Instant::now();
            loop {
                let data = snapshot(&view, 3)?;
                if data["limited"] == true {
                    assert_eq!(data["items"][0][1], "public");
                    assert_eq!(snapshot(&view, 4)?["advanced"], false);
                    break;
                }
                if start.elapsed() > std::time::Duration::from_secs(8) {
                    return Err("preview classification failed".into());
                }
                std::thread::sleep(std::time::Duration::from_millis(40));
            }
            view.NavigateToString(w!(
                "<html><body><input type='password'>请先登录</body></html>"
            ))?;
            while snapshot(&view, 3)?["state"] != "access" {
                if start.elapsed() > std::time::Duration::from_secs(12) {
                    return Err("login detection failed".into());
                }
                std::thread::sleep(std::time::Duration::from_millis(40));
            }
            return Ok(());
        }
        let mut t = 0;
        let scope = site.clone();
        let work = capture.clone();
        passive::install(&view, &site, capture.clone())?;
        let profile = owner.clone();
        let first_nav = std::cell::Cell::new(None);
        view.add_NavigationStarting(
            &NavigationStartingEventHandler::create(Box::new(move |_, args| {
                if let Some(a) = args {
                    a.SetCancel(true)?;
                    let url = read(|p| a.Uri(p))?;
                    if login_allowed(&scope, &url) {
                        if follow_profile {
                            let mut nav = 0;
                            a.NavigationId(&mut nav)?;
                            if first_nav.get().is_none() {
                                first_nav.set(Some(nav));
                            }
                            if first_nav.get() == Some(nav)
                                && work.borrow().bound.is_none()
                                && let Ok(page) = url::Url::parse(&url)
                                && let Some(id) = download::profile(&scope, &page)
                            {
                                profile.borrow_mut().get_or_insert(id);
                            }
                        }
                        work.borrow_mut().navigate(&scope, &url);
                        a.SetCancel(false)?;
                    }
                }
                Ok(())
            })),
            &mut t,
        )?;
        let scope = site.clone();
        view.add_NewWindowRequested(
            &NewWindowRequestedEventHandler::create(Box::new(move |sender, args| {
                if let Some(a) = args {
                    a.SetHandled(true)?;
                    let url = read(|p| a.Uri(p))?;
                    if login_allowed(&scope, &url)
                        && let Some(view) = sender
                    {
                        view.Navigate(&HSTRING::from(url))?;
                    }
                }
                Ok(())
            })),
            &mut t,
        )?;
        view.add_PermissionRequested(
            &PermissionRequestedEventHandler::create(Box::new(|_, args| {
                if let Some(a) = args {
                    a.SetState(COREWEBVIEW2_PERMISSION_STATE_DENY)?;
                }
                Ok(())
            })),
            &mut t,
        )?;
        view.cast::<ICoreWebView2_4>()?.add_DownloadStarting(
            &DownloadStartingEventHandler::create(Box::new(|_, args| {
                if let Some(a) = args {
                    a.SetCancel(true)?;
                    a.SetHandled(true)?;
                }
                Ok(())
            })),
            &mut t,
        )?;
        view.cast::<ICoreWebView2_18>()?
            .add_LaunchingExternalUriScheme(
                &LaunchingExternalUriSchemeEventHandler::create(Box::new(|_, args| {
                    if let Some(a) = args {
                        a.SetCancel(true)?;
                    }
                    Ok(())
                })),
                &mut t,
            )?;
        let status = Rc::new(std::cell::Cell::new(0));
        {
            let code = status.clone();
            view.add_NavigationCompleted(
                &NavigationCompletedEventHandler::create(Box::new(move |_, args| {
                    if let Some(args) = args {
                        let mut value = 0;
                        args.cast::<ICoreWebView2NavigationCompletedEventArgs2>()?
                            .HttpStatusCode(&mut value)?;
                        code.set(if value == 0 { -1 } else { value });
                    }
                    Ok(())
                })),
                &mut t,
            )?;
        }
        ctrl.0.SetIsVisible(true)?;
        view.Navigate(&HSTRING::from(link))?;
        let send = match mode {
            Mode::Account(..) => unreachable!(),
            Mode::Public(result, cancel) | Mode::Resolve(result, cancel) => {
                ctrl.0.SetBounds(RECT {
                    left: 0,
                    top: 0,
                    right: 1280,
                    bottom: 800,
                })?;
                *result = read_post(host, &site, cancel, &view, &capture, &status);
                return Ok(());
            }
            #[cfg(test)]
            Mode::ProfileCheck => {
                ctrl.0.SetBounds(RECT {
                    left: 0,
                    top: 0,
                    right: 1280,
                    bottom: 800,
                })?;
                let mut probe = Probe::default();
                let mut previous_scroll = None;
                let mut initial_count = None;
                let mut saw_more = false;
                probe.start();
                let deadline = std::time::Instant::now() + std::time::Duration::from_secs(65);
                while std::time::Instant::now() < deadline {
                    let wait = std::time::Instant::now() + std::time::Duration::from_millis(3000);
                    while std::time::Instant::now() < wait {
                        let mut msg = MSG::default();
                        while PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
                            let _ = TranslateMessage(&msg);
                            DispatchMessageW(&msg);
                        }
                        std::thread::sleep(std::time::Duration::from_millis(20));
                    }
                    if status.get() == 0 {
                        continue;
                    }
                    if let Some(why) = navigation_problem(status.get()) {
                        return Err(why.into());
                    }
                    let current = source(&view)?;
                    let data = snapshot(&view, 3)?;
                    eprintln!(
                        "profile feed={} cards={} links={} height={} top={} gate={} state={}",
                        data["feed"],
                        data["cards"],
                        data["anchors"],
                        data["height"],
                        data["top"],
                        data["gate"],
                        data["state"]
                    );
                    let selection = select(
                        &site,
                        None,
                        owner.borrow().as_deref(),
                        &current,
                        &data,
                        3,
                        &probe.seen,
                    )?;
                    let reason = probe.accept(&site, selection.links, data["end"] == true);
                    eprintln!(
                        "profile http={} count={} idle={} state={reason}",
                        status.get(),
                        probe.seen.len(),
                        probe.idle
                    );
                    if let Some(top) = previous_scroll {
                        if data["top"].as_f64().unwrap_or_default() > top
                            && probe.seen.len() > initial_count.unwrap_or(0)
                        {
                            saw_more = true;
                        }
                    }
                    if initial_count.is_none() && !probe.seen.is_empty() {
                        initial_count = Some(probe.seen.len());
                        previous_scroll = data["top"].as_f64();
                    }
                    if data["limited"] == true {
                        return Err("only public preview available".into());
                    }
                    if !probe.running {
                        break;
                    }
                    if probe.seen.is_empty() {
                        continue;
                    }
                    let next = if source(&view)? == current {
                        snapshot(&view, 4)?
                    } else {
                        serde_json::Value::Null
                    };
                    if next["gate"] == true || next["limited"] == true || next["page"] != current {
                        return Err("page changed".into());
                    }
                    eprintln!("advanced={}", next["advanced"]);
                }
                if probe.seen.is_empty() {
                    return Err("no public works".into());
                }
                if !saw_more {
                    return Err("no additional works observed after scrolling".into());
                }
                return Ok(());
            }
            Mode::Interactive(send) => send,
        };
        let _ = ShowWindow(hwnd, SW_SHOW);
        #[cfg(test)]
        eprintln!("window ready pid={}", std::process::id());
        let mut probe = Probe::default();
        let batch = super::short_id("profile");
        let selected = |i| SendMessageW(list, LB_GETSEL, Some(WPARAM(i)), None).0 > 0;
        let _interactive = Interactive;
        let mut bounds = RECT::default();
        let mut msg = MSG::default();
        while IsWindow(Some(hwnd)).as_bool() {
            let mut rect = RECT::default();
            GetClientRect(hwnd, &mut rect)?;
            rect.top = 40;
            let full = rect.right;
            if !probe.pending.is_empty() {
                rect.right = (full - 320).max(240);
            }
            if rect != bounds && rect.bottom > 40 && full > 0 {
                MoveWindow(
                    list,
                    rect.right,
                    40,
                    (full - rect.right).max(0),
                    rect.bottom - 40,
                    true,
                )?;
                let _ = ShowWindow(
                    list,
                    if probe.pending.is_empty() {
                        SW_HIDE
                    } else {
                        SW_SHOW
                    },
                );
                ctrl.0.SetBounds(rect)?;
                bounds = rect;
                VISIBLE.with(|v| {
                    v.replace(Some((
                        hwnd,
                        list,
                        ctrl.0.clone(),
                        !probe.pending.is_empty(),
                    )))
                });
            }
            host.poll(hwnd);
            if host.cancelling() || !IsWindow(Some(hwnd)).as_bool() {
                break;
            }
            if let Some(action) = COMMANDS.with(|q| q.borrow_mut().pop_front()) {
                msg.hwnd = hwnd;
                msg.message = if action == 73 { WM_TIMER } else { ACTION };
                msg.wParam = WPARAM(action);
            } else if !PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
                let _ = MsgWaitForMultipleObjectsEx(None, 35, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
                continue;
            }
            if msg.message == WM_QUIT {
                break;
            }
            let tick = msg.message == WM_TIMER && msg.wParam.0 == 73;
            if msg.hwnd == hwnd && (msg.message == ACTION || tick) {
                if tick && !probe.running {
                    continue;
                }
                let action = if tick { 3 } else { msg.wParam.0 };
                let _ = KillTimer(Some(hwnd), 73);
                let message = if tick && IsIconic(hwnd).as_bool() {
                    probe.running = false;
                    "窗口已最小化，自动暂停"
                } else if action == 3 && !tick && probe.running {
                    probe.running = false;
                    "已暂停"
                } else if action == 4 {
                    probe.running = false;
                    let all = (0..probe.pending.len()).all(selected);
                    SendMessageW(
                        list,
                        LB_SETSEL,
                        Some(WPARAM((!all) as usize)),
                        Some(LPARAM(-1)),
                    );
                    "点击列表可逐项选择"
                } else {
                    if action == 3 && !tick {
                        probe.start();
                    }
                    if action != 3 {
                        probe.running = false;
                    }
                    let current = source(&view)?;
                    let kind = if action >= 5 { 3 } else { action };
                    let data = snapshot(&view, kind)?;
                    if !IsWindow(Some(hwnd)).as_bool() {
                        break;
                    }
                    let result = if let Some(reason) =
                        navigation_problem(status.get()).filter(|_| kind == 3)
                    {
                        Err(reason)
                    } else if source(&view)? != current {
                        Err("页面已变化，请重新确认")
                    } else {
                        let cap = capture.borrow();
                        select_with_capture(
                            Some(&cap),
                            &site,
                            cap.bound.as_deref(),
                            owner.borrow().as_deref(),
                            &current,
                            &data,
                            kind,
                            &probe.seen,
                        )
                    };
                    match result {
                        Ok(selection) if action == 3 => {
                            let first = probe.pending.len();
                            let info = probe.accept(&site, selection.links, data["end"] == true);
                            #[cfg(test)]
                            eprintln!(
                                "probe: candidates={} new={} anchors={} cards={} top={} height={} idle={} limited={}",
                                probe.seen.len(),
                                probe.pending.len() - first,
                                data["anchors"],
                                data["cards"],
                                data["top"],
                                data["height"],
                                probe.idle,
                                data["limited"]
                            );
                            for (i, (link, title)) in probe.pending.iter().enumerate().skip(first) {
                                let label = HSTRING::from(format!(
                                    "{}  {}",
                                    probe.ranks[i],
                                    if title.is_empty() { link } else { title }
                                ));
                                if SendMessageW(
                                    list,
                                    LB_ADDSTRING,
                                    None,
                                    Some(LPARAM(label.as_ptr() as isize)),
                                )
                                .0 != i as isize
                                {
                                    return Err("list unavailable".into());
                                }
                            }
                            if data["limited"] == true {
                                probe.running = false;
                                "仅显示公开作品，已停止翻页"
                            } else if probe.running {
                                let safe = if probe.seen.is_empty() {
                                    true
                                } else {
                                    let next = if source(&view)? == current {
                                        snapshot(&view, 4)?
                                    } else {
                                        serde_json::Value::Null
                                    };
                                    next["page"] == current
                                        && next["changed"] != true
                                        && next["gate"] != true
                                        && next["limited"] != true
                                };
                                if !safe || SetTimer(Some(hwnd), 73, 3000, None) == 0 {
                                    probe.running = false;
                                    "页面变化或需验证，已停止"
                                } else {
                                    info
                                }
                            } else {
                                info
                            }
                        }
                        Ok(_) if action >= 5 => {
                            let mut links = Vec::new();
                            let mut ranks = Vec::new();
                            for i in (0..probe.pending.len()).rev() {
                                if selected(i) {
                                    links.push(probe.pending.remove(i));
                                    ranks.push(probe.ranks.remove(i));
                                    SendMessageW(list, LB_DELETESTRING, Some(WPARAM(i)), None);
                                }
                            }
                            if links.is_empty() {
                                "请先在右侧选择作品"
                            } else {
                                links.reverse();
                                ranks.reverse();
                                send(Selection {
                                    links,
                                    ranks,
                                    batch: batch.clone(),
                                    download: action == 6,
                                    scan: None,
                                    source: None,
                                });
                                "已交给素材库去重"
                            }
                        }
                        Ok(selection) => {
                            send(selection);
                            break;
                        }
                        Err(msg) => {
                            probe.running = false;
                            msg
                        }
                    }
                };
                if action == 3 && !probe.running {
                    let count = probe
                        .seen
                        .len()
                        .saturating_sub(probe.target.saturating_sub(50));
                    send(Selection {
                        links: vec![],
                        ranks: vec![],
                        source: None,
                        batch: batch.clone(),
                        download: false,
                        scan: Some((count, message)),
                    });
                }
                SetWindowTextW(
                    hwnd,
                    &HSTRING::from(format!(
                        "BK CUT · {site} · {message} · 已发现 {} · 待选 {}",
                        probe.seen.len(),
                        probe.pending.len()
                    )),
                )?;
                continue;
            }
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }
    Ok(())
}

#[test]
fn profile_selection_is_scoped_and_bounded() {
    let page = "https://www.douyin.com/user/owner";
    let mut links = vec![serde_json::json!([
        "https://www.kuaishou.com/short-video/abcde",
        "other"
    ])];
    for i in 0..80 {
        links.push(serde_json::json!([
            format!("https://www.douyin.com/video/71234567890{i}"),
            "作品"
        ]));
    }
    let data = serde_json::json!({"page":page,"items":links});
    assert!(
        select(
            "DY",
            None,
            Some("other"),
            page,
            &data,
            3,
            &Default::default()
        )
        .is_err()
    );
    let selection = select(
        "DY",
        None,
        Some("owner"),
        page,
        &data,
        3,
        &Default::default(),
    )
    .unwrap();
    assert_eq!(selection.links.len(), 50);
    assert!(selection.links[0].0.contains("douyin.com"));
    assert!(selection.source.is_none());
    let mut probe = Probe::default();
    probe.start();
    probe.accept("DY", selection.links.clone(), false);
    assert!(!probe.running);
    probe.start();
    let more = select("DY", None, Some("owner"), page, &data, 3, &probe.seen).unwrap();
    probe.accept("DY", more.links, false);
    assert_eq!(probe.pending.len(), 80);
    for _ in 0..6 {
        assert!(probe.running);
        probe.accept("DY", vec![], false);
    }
    assert!(!probe.running);
    probe.start();
    probe.accept("DY", vec![], true);
    assert!(!probe.running);
    let collected = selection
        .links
        .iter()
        .filter_map(|(url, _)| download::page_id("DY", url))
        .collect();
    assert_eq!(
        select("DY", None, Some("owner"), page, &data, 3, &collected)
            .unwrap()
            .links
            .len(),
        30
    );
}

#[test]
#[ignore = "requires Windows WebView2 runtime"]
fn webview2_offline_fixture() {
    let root = std::env::temp_dir().join(super::short_id("bkcut-window-test"));
    open(
        "DY".into(),
        "https://www.douyin.com/user/bkcut-offline-fixture".into(),
        root.clone(),
        |_| panic!("offline only"),
    )
    .unwrap();
    assert!(host::clear("DY", root.clone()).unwrap());
    std::fs::remove_dir(root).unwrap();
}

#[test]
#[ignore = "only with an explicit public creator page"]
fn live_profile_probe() {
    let link = std::env::var("BK_CUT_TEST_PROFILE").unwrap();
    let folder = std::env::temp_dir().join(super::short_id("profile-probe"));
    let result = host::profile_check(link, folder.clone());
    let _ = std::fs::remove_dir_all(folder);
    result.unwrap();
}

#[test]
#[ignore = "manual official-site sign-in and selected public works only"]
fn interactive_profile_check() {
    let link = std::env::var("BK_CUT_MANUAL_PROFILE").unwrap();
    let root = std::path::PathBuf::from(std::env::var("BK_CUT_STUDY_OUTPUT").unwrap())
        .join(super::short_id("public-selection"));
    let folder = std::env::temp_dir().join(super::short_id("interactive-profile"));
    open("DY".into(), link, folder.clone(), move |selection| {
        if let Some((count, reason)) = selection.scan {
            eprintln!("round: count={count} reason={reason}");
        } else if selection.source.is_none() && !selection.download {
            let mut st = super::DesktopWorkbenchState::load(&root);
            let before = st.persisted.materials.len();
            for ((url, title), rank) in selection.links.into_iter().zip(selection.ranks) {
                let input = super::parse_material_link(&url).unwrap();
                let key = super::add_link(&mut st, input, title);
                let row = st
                    .persisted
                    .materials
                    .iter_mut()
                    .find(|m| m.key == key)
                    .unwrap();
                super::catalog::intake::mark(row, &selection.batch, rank);
            }
            st.save().unwrap();
            let loaded = super::DesktopWorkbenchState::load(&root);
            assert_eq!(
                loaded.persisted.materials.len(),
                st.persisted.materials.len()
            );
            eprintln!(
                "selection saved: new={} total={}",
                loaded.persisted.materials.len() - before,
                loaded.persisted.materials.len()
            );
        }
    })
    .unwrap();
    let _ = std::fs::remove_dir_all(folder);
}

#[test]
fn sso_is_separate_from_platform_pages() {
    for (site, domain) in [
        ("IG", "accountscenter.meta.com"),
        ("IG", "facebook.com"),
        ("DY", "bytedance.com"),
    ] {
        let url = format!("https://{domain}/login");
        assert!(login_allowed(site, &url));
        assert!(!download::page_allowed(site, &url));
        assert!(!login_allowed(
            site,
            &format!("https://{domain}.example.org/")
        ));
    }
}

#[test]
#[ignore = "requires Windows WebView2 runtime"]
fn webview2_offline_account_lifecycle() {
    let root = std::env::temp_dir().join(super::short_id("bkcut-account-test"));
    let sample = "#HttpOnly_.instagram.com\tTRUE\t/\tTRUE\t2147483647\tsessionid\tlocal-fixture\n.facebook.com\tTRUE\t/\tTRUE\t2147483647\ttoken\tforbidden";
    let c = host::cookies("IG", root.clone(), Some(sample.into())).unwrap();
    assert!(cookies::logged_in("IG", &c));
    assert!(c.iter().all(|item| item.domain.ends_with("instagram.com")));
    let attempts: Vec<_> = (0..3)
        .map(|_| {
            let root = root.clone();
            std::thread::spawn(move || {
                cookies::logged_in("IG", &host::cookies("IG", root, None).unwrap())
            })
        })
        .collect();
    for thread in attempts {
        assert!(thread.join().unwrap())
    }
    assert!(host::clear("IG", root.clone()).unwrap());
    assert!(!root.join("session-IG").exists());
    std::fs::remove_dir(root).unwrap();
}

pub(super) fn export(site: &str, root: PathBuf) -> Result<Option<String>> {
    let items = host::cookies(site, root, None)?;
    if !cookies::logged_in(site, &items) {
        return Ok(None);
    }
    Ok(Some(cookies::netscape(site, &items)))
}
