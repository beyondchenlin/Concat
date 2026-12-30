// SPDX-License-Identifier: AGPL-3.0-or-later
//! A visible platform window, isolated from the assistant WebView and the user's browser.
//! Public Instagram downloads use a separate InPrivate profile on the download STA.
use super::download;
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
unsafe extern "system" fn procedure(hwnd: HWND, msg: u32, w: WPARAM, l: LPARAM) -> LRESULT {
    // SAFETY: the OS supplies the current window and message, no application pointers.
    unsafe {
        if msg == WM_COMMAND && (1..=6).contains(&w.0) {
            let _ = PostMessageW(Some(hwnd), ACTION, w, LPARAM(0));
            return LRESULT(0);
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

fn select(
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
                    url.to_owned(),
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
    let prepared =
        download::browser_source(site, id, current, data, action == 2).map_err(|e| e.message())?;
    Ok(Selection {
        links: vec![(current.to_owned(), String::new())],
        source: Some(prepared),
        ranks: vec![],
        batch: String::new(),
        download: false,
        scan: None,
    })
}

pub(super) fn open(
    site: String,
    link: String,
    folder: PathBuf,
    send: impl Fn(Selection),
) -> Result<()> {
    run(site, link, folder, Mode::Interactive(&send))
}

type Post = std::result::Result<download::Source, download::Failure>;
enum Mode<'a> {
    Interactive(&'a dyn Fn(Selection)),
    Public(&'a mut Post),
    #[cfg(test)]
    ProfileCheck,
}

pub(super) fn public_post(link: &str, folder: PathBuf) -> Post {
    let mut result = Err(download::Failure::Unavailable);
    run(
        "IG".into(),
        link.to_owned(),
        folder,
        Mode::Public(&mut result),
    )
    .map_err(|_| download::Failure::Unavailable)?;
    result
}

fn read_post(
    view: &ICoreWebView2,
    bound: &RefCell<Option<String>>,
    status: &std::cell::Cell<i32>,
) -> Post {
    use download::Failure::*;
    use std::time::{Duration, Instant};
    let start = Instant::now();
    let mut next = Duration::from_millis(1000);
    while start.elapsed() < Duration::from_secs(16) {
        // WebView2 delivers navigation and script callbacks on this STA.
        unsafe {
            let mut msg = MSG::default();
            while PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
                if msg.message == WM_QUIT {
                    return Err(Unavailable);
                }
                let _ = TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
        }
        std::thread::sleep(Duration::from_millis(25));
        if start.elapsed() < next {
            continue;
        }
        next = start.elapsed() + Duration::from_millis(900);
        let current = source(view).map_err(|_| Unavailable)?;
        if current == "about:blank" || current.is_empty() {
            continue;
        }
        if !download::page_allowed("IG", &current) {
            return Err(Identity);
        }
        match status.get() {
            401 | 403 | 451 => return Err(Gate),
            429 => return Err(Wait(super::now_ms() + 60_000)),
            404 | 410 => return Err(PostUnavailable),
            400.. => return Err(Unavailable),
            _ => {}
        }
        let data = snapshot(view, 1).map_err(|_| Unavailable)?;
        if source(view).map_err(|_| Unavailable)? != current || data["page"] != current {
            continue;
        }
        if data["gate"] == true {
            return Err(Gate);
        }
        if url::Url::parse(&current).is_ok_and(|u| u.path().starts_with("/share/")) {
            continue;
        }
        let id = bound.borrow().clone().unwrap_or_default();
        match download::browser_source("IG", &id, &current, &data, false) {
            Err(Unavailable) => continue,
            result => return result,
        }
    }
    Err(Unavailable)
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

fn run(site: String, link: String, folder: PathBuf, mode: Mode<'_>) -> Result<()> {
    if !download::page_allowed(&site, &link)
        || std::env::vars_os().any(|(k, _)| {
            k.to_string_lossy()
                .to_ascii_uppercase()
                .starts_with("WEBVIEW2_")
        })
    {
        return Err("unsupported environment".into());
    }
    std::fs::create_dir_all(&folder)?;
    let owner = Rc::new(RefCell::new(download::profile(
        &site,
        &url::Url::parse(&link)?,
    )));
    let follow_profile = site == "XHS" && download::xhs_short(&link);
    let bound = Rc::new(RefCell::new(download::page_id(&site, &link)));
    // SAFETY: private STA, window and all COM resources are dropped in reverse order.
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok()?;
        let _apartment = Apartment;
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
            Default::default(),
            class,
            w!("BK CUT · 平台窗口"),
            WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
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
        let (tx, rx) = mpsc::channel();
        let path = HSTRING::from(folder.as_os_str());
        let options: ICoreWebView2EnvironmentOptions =
            CoreWebView2EnvironmentOptions::default().into();
        options.SetAllowSingleSignOnUsingOSPrimaryAccount(false)?;
        options
            .cast::<ICoreWebView2EnvironmentOptions6>()?
            .SetAreBrowserExtensionsEnabled(false)?;
        CreateCoreWebView2EnvironmentCompletedHandler::wait_for_async_operation(
            Box::new(move |cb| {
                CreateCoreWebView2EnvironmentWithOptions(PCWSTR::null(), &path, &options, &cb)
                    .map_err(webview2_com::Error::WindowsError)
            }),
            Box::new(move |status, env| {
                status?;
                let _ = tx.send(env);
                Ok(())
            }),
        )?;
        let env = rx
            .recv()?
            .ok_or("no environment")?
            .cast::<ICoreWebView2Environment10>()?;
        let opts = env.CreateCoreWebView2ControllerOptions()?;
        opts.SetIsInPrivateModeEnabled(true)?;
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
            while snapshot(&view, 3)?["gate"] != true {
                if start.elapsed() > std::time::Duration::from_secs(12) {
                    return Err("login detection failed".into());
                }
                std::thread::sleep(std::time::Duration::from_millis(40));
            }
            return Ok(());
        }
        let mut t = 0;
        let scope = site.clone();
        let work = bound.clone();
        let profile = owner.clone();
        let first_nav = std::cell::Cell::new(None);
        view.add_NavigationStarting(
            &NavigationStartingEventHandler::create(Box::new(move |_, args| {
                if let Some(a) = args {
                    a.SetCancel(true)?;
                    let url = read(|p| a.Uri(p))?;
                    if download::page_allowed(&scope, &url) {
                        if follow_profile {
                            let mut nav = 0;
                            a.NavigationId(&mut nav)?;
                            if first_nav.get().is_none() {
                                first_nav.set(Some(nav));
                            }
                            if first_nav.get() == Some(nav)
                                && work.borrow().is_none()
                                && let Ok(page) = url::Url::parse(&url)
                                && let Some(id) = download::profile(&scope, &page)
                            {
                                profile.borrow_mut().get_or_insert(id);
                            }
                        }
                        if let Some(id) = download::page_id(&scope, &url) {
                            work.borrow_mut().get_or_insert(id);
                        }
                        a.SetCancel(false)?;
                    }
                }
                Ok(())
            })),
            &mut t,
        )?;
        view.add_NewWindowRequested(
            &NewWindowRequestedEventHandler::create(Box::new(|_, args| {
                if let Some(a) = args {
                    a.SetHandled(true)?;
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
            Mode::Public(result) => {
                ctrl.0.SetBounds(RECT {
                    left: 0,
                    top: 0,
                    right: 1280,
                    bottom: 800,
                })?;
                *result = read_post(&view, &bound, &status);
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
            }
            if GetMessageW(&mut msg, None, 0, 0).0 <= 0 {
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
                        select(
                            &site,
                            bound.borrow().as_deref(),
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
    let _ = std::fs::remove_dir_all(root);
}

#[test]
#[ignore = "only with an explicit public creator page"]
fn live_profile_probe() {
    let link = std::env::var("BK_CUT_TEST_PROFILE").unwrap();
    let folder = std::env::temp_dir().join(super::short_id("profile-probe"));
    let result = run("DY".into(), link, folder.clone(), Mode::ProfileCheck);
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
    open("DY".into(), link, folder.clone(), |selection| {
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
