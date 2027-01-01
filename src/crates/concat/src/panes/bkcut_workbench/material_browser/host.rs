// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use cookies::Cookie;
use std::{
    cell::Cell,
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
type Reply<T> = mpsc::Sender<T>;
enum Command {
    Open(String, Box<dyn Fn(Selection) + Send>, Reply<bool>),
    Resolve(String, Arc<AtomicBool>, Reply<Post>),
    Cookies(Option<String>, Reply<Option<Vec<Cookie>>>),
    Clear(Reply<bool>),
}
#[derive(Clone)]
struct Client {
    tx: mpsc::Sender<Command>,
    clearing: Arc<AtomicBool>,
}
fn connect(site: &str, root: PathBuf) -> Result<Client> {
    static CLIENTS: OnceLock<Mutex<std::collections::HashMap<(String, PathBuf), Client>>> =
        OnceLock::new();
    if home(site).is_none() {
        return Err("invalid site".into());
    }
    let mut clients = CLIENTS
        .get_or_init(Default::default)
        .lock()
        .map_err(|_| "STA stopped")?;
    let key = (site.to_owned(), root.clone());
    if let Some(c) = clients.get(&key) {
        return Ok(c.clone());
    }
    let (tx, rx) = mpsc::channel();
    let client = Client {
        tx,
        clearing: Arc::default(),
    };
    let clearing = client.clearing.clone();
    let site = site.to_owned();
    std::thread::Builder::new()
        .name(format!("platform-{site}"))
        .spawn(move || {
            if unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED) }.is_err() {
                return;
            }
            let _apartment = Apartment;
            let host = Host {
                site,
                root,
                rx,
                clearing,
                session: Default::default(),
                public: Default::default(),
                exit: Rc::new(Cell::new(true)),
            };
            loop {
                match host.rx.recv_timeout(Duration::from_millis(40)) {
                    Ok(cmd) => host.process(cmd, None),
                    Err(mpsc::RecvTimeoutError::Timeout) => pump(),
                    Err(_) => break,
                }
            }
        })?;
    clients.insert(key, client.clone());
    Ok(client)
}

pub(crate) fn open(
    site: String,
    link: String,
    root: PathBuf,
    send: impl Fn(Selection) + Send + 'static,
) -> Result<()> {
    let c = connect(&site, root)?;
    let (tx, rx) = mpsc::channel();
    c.tx.send(Command::Open(link, Box::new(send), tx))
        .map_err(|_| "STA stopped")?;
    if rx.recv()? {
        Ok(())
    } else {
        Err("WebView2 Evergreen runtime required".into())
    }
}
pub(crate) fn resolve(site: &str, link: &str, root: PathBuf, cancel: Arc<AtomicBool>) -> Post {
    use download::Failure::*;
    static SERIAL: Mutex<()> = Mutex::new(());
    let _guard = SERIAL.lock().map_err(|_| Runtime)?;
    let mut jitter = [0; 2];
    let _ = getrandom::fill(&mut jitter);
    let until =
        Instant::now() + Duration::from_millis(1500 + (u16::from_le_bytes(jitter) % 2001) as u64);
    while Instant::now() < until {
        if cancel.load(Ordering::Acquire) {
            return Err(Cancelled);
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    let c = connect(site, root).map_err(|_| Runtime)?;
    let (tx, rx) = mpsc::channel();
    c.tx.send(Command::Resolve(link.to_owned(), cancel.clone(), tx))
        .map_err(|_| Runtime)?;
    loop {
        if cancel.load(Ordering::Acquire) {
            return Err(Cancelled);
        }
        match rx.recv_timeout(Duration::from_millis(50)) {
            Ok(result) => return result,
            Err(mpsc::RecvTimeoutError::Disconnected) => return Err(Runtime),
            _ => {}
        }
    }
}
pub(crate) fn cookies(site: &str, root: PathBuf, raw: Option<String>) -> Result<Vec<Cookie>> {
    let c = connect(site, root)?;
    let (tx, rx) = mpsc::channel();
    c.tx.send(Command::Cookies(raw, tx))
        .map_err(|_| "STA stopped")?;
    rx.recv_timeout(Duration::from_secs(30))?
        .ok_or_else(|| "CookieManager unavailable".into())
}
pub(super) fn clear(site: &str, root: PathBuf) -> Result<bool> {
    let c = connect(site, root)?;
    let (tx, rx) = mpsc::channel();
    c.clearing.store(true, Ordering::Release);
    c.tx.send(Command::Clear(tx)).map_err(|_| "STA stopped")?;
    Ok(rx.recv_timeout(Duration::from_secs(12))?)
}

fn pump() {
    unsafe {
        let mut msg = MSG::default();
        while PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }
}
pub(super) struct Host {
    site: String,
    root: PathBuf,
    rx: mpsc::Receiver<Command>,
    clearing: Arc<AtomicBool>,
    session: RefCell<Option<ICoreWebView2Environment10>>,
    public: RefCell<Option<ICoreWebView2Environment10>>,
    exit: Rc<Cell<bool>>,
}
impl Host {
    fn folder(&self, public: bool) -> PathBuf {
        self.root.join(format!(
            "{}-{}",
            if public { "public" } else { "session" },
            self.site
        ))
    }
    pub(super) fn cancelling(&self) -> bool {
        self.clearing.load(Ordering::Acquire)
    }
    pub(super) fn poll(&self, hwnd: HWND) {
        if self.cancelling() {
            return;
        }
        if let Ok(command) = self.rx.try_recv() {
            match command {
                Command::Clear(tx) => {
                    self.clearing.store(true, Ordering::Release);
                    self.deferred_clear(tx);
                }
                cmd => self.process(cmd, Some(hwnd)),
            }
        }
    }
    fn deferred_clear(&self, tx: Reply<bool>) {
        // A clear racing try_recv must run only after the visible controller has dropped.
        DEFERRED.with(|pending| pending.replace(Some(tx)));
    }
    fn process(&self, cmd: Command, visible: Option<HWND>) {
        use download::Failure::*;
        match cmd {
            Command::Open(link, send, tx) => {
                let result = if let Some(hwnd) = visible {
                    unsafe {
                        if IsIconic(hwnd).as_bool() {
                            let _ = ShowWindow(hwnd, SW_RESTORE);
                        }
                        let _ = SetForegroundWindow(hwnd);
                    }
                    true
                } else {
                    run(self, self.site.clone(), link, Mode::Interactive(&send)).is_ok()
                };
                let _ = tx.send(result);
                if visible.is_none()
                    && let Some(tx) = DEFERRED.with(|p| p.take())
                {
                    self.process(Command::Clear(tx), None)
                }
            }
            Command::Cookies(raw, tx) => {
                let _ = tx.send(self.account(raw.as_deref()).ok());
            }
            Command::Resolve(link, cancel, tx) => {
                let mut result = Err(Runtime);
                if cancel.load(Ordering::Acquire) || self.cancelling() {
                    let _ = tx.send(Err(Cancelled));
                    return;
                }
                let authenticated = self.folder(false).exists()
                    && self
                        .account(None)
                        .is_ok_and(|c| cookies::logged_in(&self.site, &c));
                let mode = if authenticated {
                    Mode::Resolve(&mut result, &cancel)
                } else {
                    Mode::Public(&mut result, &cancel)
                };
                if run(self, self.site.clone(), link, mode).is_err() {
                    result = Err(Runtime)
                }
                let _ = tx.send(result);
            }
            Command::Clear(tx) => {
                // Keep the event source alive after closing every controller.
                let event_source = self.session.borrow_mut().take();
                let until = Instant::now() + Duration::from_secs(5);
                while !self.exit.get() && Instant::now() < until {
                    pump();
                    unsafe {
                        let _ =
                            MsgWaitForMultipleObjectsEx(None, 25, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
                    }
                }
                if self.exit.get() {
                    drop(event_source);
                } else {
                    // BrowserProcessExited can arrive after the first wait expires.
                    self.session.replace(event_source);
                }
                let path = self.folder(false);
                let done =
                    self.exit.get() && (!path.exists() || std::fs::remove_dir_all(path).is_ok());
                self.clearing.store(false, Ordering::Release);
                let _ = tx.send(done);
            }
        }
    }
    fn account(&self, import: Option<&str>) -> Result<Vec<Cookie>> {
        let mut out = vec![];
        let url = format!("https://www.{}/", home(&self.site).ok_or("site")?);
        run(
            self,
            self.site.clone(),
            url,
            Mode::Account(import, &mut out),
        )?;
        Ok(out)
    }
    pub(super) fn environment(&self, public: bool) -> Result<ICoreWebView2Environment10> {
        let slot = if public { &self.public } else { &self.session };
        let folder = self.folder(public);
        if let Some(env) = slot.borrow().as_ref() {
            if !public {
                self.exit.set(false)
            }
            return Ok(env.clone());
        }
        std::fs::create_dir_all(&folder)?;
        unsafe {
            let (tx, rx) = mpsc::channel();
            let path = HSTRING::from(folder.as_os_str());
            let options: ICoreWebView2EnvironmentOptions =
                CoreWebView2EnvironmentOptions::default().into();
            options.SetAllowSingleSignOnUsingOSPrimaryAccount(false)?;
            options
                .cast::<ICoreWebView2EnvironmentOptions2>()?
                .SetExclusiveUserDataFolderAccess(true)?;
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

            if !public {
                let exited = self.exit.clone();
                let mut token = 0;
                env.cast::<ICoreWebView2Environment5>()?
                    .add_BrowserProcessExited(
                        &webview2_com::BrowserProcessExitedEventHandler::create(Box::new(
                            move |_, _| {
                                exited.set(true);
                                Ok(())
                            },
                        )),
                        &mut token,
                    )?;
                self.exit.set(false);
            }
            slot.replace(Some(env.clone()));
            Ok(env)
        }
    }
}
thread_local! {static DEFERRED:RefCell<Option<Reply<bool>>>=const{RefCell::new(None)};}

#[cfg(test)]
pub(super) fn profile_check(link: String, root: PathBuf) -> Result<()> {
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok()?;
    }
    let _apartment = Apartment;
    let host = Host {
        site: "DY".into(),
        root,
        rx: mpsc::channel().1,
        clearing: Default::default(),
        session: Default::default(),
        public: Default::default(),
        exit: Default::default(),
    };
    run(&host, "DY".into(), link, Mode::ProfileCheck)
}
