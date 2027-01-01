// SPDX-License-Identifier: AGPL-3.0-or-later
use super::{Identity, Result, Unavailable, domain, public_ip};
use std::{
    net::{IpAddr, SocketAddr, ToSocketAddrs},
    time::Duration,
};
use url::Url;

#[derive(Debug, PartialEq)]
pub(super) struct Proxy {
    pub scheme: &'static str,
    pub addr: SocketAddr,
}

fn bypassed(host: &str, rules: &str, windows: bool) -> bool {
    rules.split(if windows { ';' } else { ',' }).any(|s| {
        let s = s.trim().to_ascii_lowercase();
        let s = s.strip_suffix(":443").unwrap_or(&s);
        if windows && s == "<local>" {
            return !host.contains(['.', ':']);
        }
        if windows && s.contains('*') {
            let glob = regex::escape(s).replace(r"\*", ".*");
            return regex::Regex::new(&format!("^{glob}$")).is_ok_and(|re| re.is_match(host));
        }
        s == "*"
            || (!s.is_empty() && domain(host, s.trim_start_matches("*.").trim_start_matches('.')))
    })
}
pub(super) fn local_proxy(host: &str, setting: &str, bypass: &str) -> Option<Proxy> {
    if bypassed(host, bypass, false) {
        return None;
    }
    let mut default = None;
    let mut socks = None;
    let mut https = None;
    for entry in setting.split([';', ' ', '\t']).filter(|s| !s.is_empty()) {
        match entry.split_once('=') {
            Some((key, v)) if key.eq_ignore_ascii_case("https") => https = Some(v),
            Some((key, v)) if key.eq_ignore_ascii_case("socks") => socks = Some(v),
            None if default.is_none() => default = Some(entry),
            _ => {}
        }
    }
    let (raw, scheme) = if let Some(s) = https {
        (s, "http")
    } else if let Some(s) = socks {
        (s, "socks5")
    } else {
        (default?, "http")
    };
    let url = if raw.contains("://") {
        Url::parse(raw)
    } else {
        Url::parse(&format!("{scheme}://{raw}"))
    }
    .ok()?;
    let scheme = match url.scheme() {
        "socks5" | "socks5h" => "socks5",
        "http" => "http",
        _ => return None,
    };
    if !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !matches!(url.path(), "" | "/")
    {
        return None;
    }
    let ip = match url.host()? {
        url::Host::Domain(name) if name.eq_ignore_ascii_case("localhost") => {
            IpAddr::V4(std::net::Ipv4Addr::LOCALHOST)
        }
        url::Host::Domain(name) => name.parse().ok()?,
        url::Host::Ipv4(v) => v.into(),
        url::Host::Ipv6(v) => v.into(),
    };
    let port = url.port_or_known_default()?;
    if !ip.is_loopback() || port == 0 {
        return None;
    }
    Some(Proxy {
        scheme,
        addr: SocketAddr::new(ip, port),
    })
}

#[cfg(target_os = "windows")]
mod native {
    use super::*;
    use std::sync::mpsc;
    use windows::{
        Win32::{
            Foundation::{GlobalFree, HGLOBAL},
            NetworkManagement::{IpHelper::*, Ndis::IfOperStatusUp},
            Networking::{WinHttp::*, WinSock::AF_INET},
        },
        core::{HSTRING, PCWSTR, PWSTR, w},
    };

    // All strings returned by the two WinHTTP queries are GlobalAlloc-owned.
    unsafe fn take(s: PWSTR) -> String {
        if s.is_null() {
            return String::new();
        }
        unsafe {
            let value = s.to_string().unwrap_or_default();
            let _ = GlobalFree(Some(HGLOBAL(s.0.cast())));
            value
        }
    }
    fn pac(config: String, target: String) -> Option<(String, String)> {
        unsafe {
            let session = WinHttpOpen(w!("BK CUT"), WINHTTP_ACCESS_TYPE_NO_PROXY, None, None, 0);
            if session.is_null() {
                return None;
            }
            let _ = WinHttpSetTimeouts(session, 2000, 2000, 2000, 2000);
            let config = HSTRING::from(config);
            let mut opts = WINHTTP_AUTOPROXY_OPTIONS {
                dwFlags: WINHTTP_AUTOPROXY_CONFIG_URL,
                lpszAutoConfigUrl: PCWSTR(config.as_ptr()),
                ..Default::default()
            };
            let mut result = WINHTTP_PROXY_INFO::default();
            let ok = WinHttpGetProxyForUrl(session, &HSTRING::from(target), &mut opts, &mut result);
            let _ = WinHttpCloseHandle(session);
            ok.ok()?;
            Some((take(result.lpszProxy), take(result.lpszProxyBypass)))
        }
    }
    #[test]
    fn pac_returns_proxy_from_local_script() {
        use std::{
            io::{Read, Write},
            net::TcpListener,
        };
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let config = format!("http://{}/fixture.pac", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            let Ok((mut conn, _)) = listener.accept() else {
                return;
            };
            let script = "function FindProxyForURL(url,host){ return 'PROXY 127.0.0.1:3333'; }";
            let mut buf = [0; 2048];
            let _ = conn.read(&mut buf);
            let _ = write!(
                conn,
                "HTTP/1.1 200 OK\r\nContent-Type: application/x-ns-proxy-autoconfig\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                script.len(),
                script
            );
        });
        let first = pac_request(config.clone(), "https://example.invalid/".into());
        let second = pac_request(config, "https://example.invalid/".into());
        let (server, _) = first
            .recv_timeout(Duration::from_secs(5))
            .unwrap()
            .expect("WinHTTP local PAC");
        assert_eq!(
            second
                .recv_timeout(Duration::from_secs(5))
                .unwrap()
                .unwrap()
                .0,
            server
        );
        assert_eq!(
            local_proxy("example.invalid", &server, "")
                .unwrap()
                .addr
                .port(),
            3333
        );
    }
    type Route = Option<(String, String)>;
    type Waiters = Vec<mpsc::SyncSender<Route>>;
    // Share an in-flight WinHTTP query for the same PAC and origin. Never hold
    // the map lock across WinHTTP or wait behind a different origin.
    fn pac_request(config: String, target: String) -> mpsc::Receiver<Route> {
        use std::{collections::BTreeMap, sync::Mutex};
        static PENDING: Mutex<BTreeMap<(String, String), Waiters>> = Mutex::new(BTreeMap::new());
        let key = (config.clone(), target.clone());
        let (tx, rx) = mpsc::sync_channel(1);
        let mut pending = PENDING.lock().unwrap();
        if let Some(waiters) = pending.get_mut(&key) {
            waiters.push(tx);
        } else if pending.len() < 16 {
            pending.insert(key.clone(), vec![tx]);
            let running = key.clone();
            if std::thread::Builder::new()
                .spawn(move || {
                    let result = pac(config, target);
                    let waiters = PENDING.lock().unwrap().remove(&running).unwrap_or_default();
                    for waiter in waiters {
                        let _ = waiter.send(result.clone());
                    }
                })
                .is_err()
            {
                pending.remove(&key);
            }
        }
        rx
    }
    pub(super) fn system(url: &Url) -> Option<Proxy> {
        let host = url.domain()?;
        let (config, server, rules) = unsafe {
            let mut c = WINHTTP_CURRENT_USER_IE_PROXY_CONFIG::default();
            WinHttpGetIEProxyConfigForCurrentUser(&mut c).ok()?;
            (
                take(c.lpszAutoConfigUrl),
                take(c.lpszProxy),
                take(c.lpszProxyBypass),
            )
        };
        if config.is_empty() {
            return (!bypassed(host, &rules, true))
                .then(|| local_proxy(host, &server, ""))
                .flatten();
        }
        // Do not disclose signed queries to a proxy configuration script.
        let target = format!("https://{host}/");
        let rx = pac_request(config, target);
        let Ok(Some((server, rules))) = rx.recv_timeout(Duration::from_secs(2)) else {
            log::warn!("PAC lookup failed or timed out, using direct connection");
            return None;
        };
        if bypassed(host, &rules, true) {
            return None;
        }
        local_proxy(host, &server, "")
    }
    pub(super) fn tun(address: std::net::IpAddr) -> bool {
        let std::net::IpAddr::V4(address) = address.to_canonical() else {
            return false;
        };
        unsafe {
            let mut table = std::ptr::null_mut();
            if GetIpForwardTable2(AF_INET, &mut table).is_err() || table.is_null() {
                return false;
            }
            let rows = std::slice::from_raw_parts(
                std::ptr::addr_of!((*table).Table).cast::<MIB_IPFORWARD_ROW2>(),
                (*table).NumEntries as usize,
            );
            let found = rows.iter().any(|row| {
                let dst = row.DestinationPrefix;
                let n = dst.PrefixLength;
                if n > 32 || row.Loopback || row.ValidLifetime == 0 {
                    return false;
                }
                let ip = u32::from_be(dst.Prefix.Ipv4.sin_addr.S_un.S_addr);
                if (ip ^ u32::from(address)).leading_zeros() < u32::from(n) {
                    return false;
                }
                let mut iface = MIB_IF_ROW2 {
                    InterfaceIndex: row.InterfaceIndex,
                    ..Default::default()
                };
                GetIfEntry2(&mut iface).is_ok()
                    && iface.OperStatus == IfOperStatusUp
                    && iface.Type != IF_TYPE_SOFTWARE_LOOPBACK
                    && (n >= 15
                        || iface.Type == IF_TYPE_TUNNEL
                        || iface.InterfaceAndOperStatusFlags._bitfield & 1 == 0)
            });
            FreeMibTable(table.cast());
            found
        }
    }
}
#[cfg(not(target_os = "windows"))]
mod native {
    pub(super) fn system(_: &url::Url) -> Option<super::Proxy> {
        None
    }
    pub(super) fn tun(_: std::net::IpAddr) -> bool {
        false
    }
}
pub(super) fn proxy(url: &Url) -> Option<Proxy> {
    let host = url.domain()?;
    let bypass = std::env::var("NO_PROXY").unwrap_or_default();
    if bypassed(host, &bypass, false) {
        return None;
    }
    match std::env::var("HTTPS_PROXY") {
        Ok(raw) if !raw.trim().is_empty() => local_proxy(host, &raw, ""),
        _ => native::system(url),
    }
}
pub(super) fn routable(ip: IpAddr, allow_fake_ip: bool, tun: impl FnOnce() -> bool) -> bool {
    public_ip(ip)
        || (allow_fake_ip
            && matches!(ip.to_canonical(),IpAddr::V4(ip) if matches!(ip.octets(),[198,18..=19,..]))
            && tun())
}
pub(super) fn agent(url: &Url, allow_fake_ip: bool) -> Result<ureq::Agent> {
    url.domain().ok_or(Identity)?;
    configured(proxy(url), allow_fake_ip)
}
fn configured(route: Option<Proxy>, allow_fake_ip: bool) -> Result<ureq::Agent> {
    let mut builder = ureq::AgentBuilder::new()
        .try_proxy_from_env(false)
        .redirects(0)
        .timeout_connect(Duration::from_secs(12))
        .timeout_read(Duration::from_secs(18))
        .timeout(Duration::from_secs(180));
    if let Some(Proxy { scheme, addr }) = route {
        // ureq 2 splits proxy names on ':'. Resolve only this placeholder, including for ::1.
        let endpoint = format!("localhost:{}", addr.port());
        builder = builder
            .proxy(ureq::Proxy::new(format!("{scheme}://{endpoint}")).map_err(|_| Unavailable)?)
            .resolver(move |name: &str| Ok(if name == endpoint { vec![addr] } else { vec![] }));
    } else {
        builder = builder.resolver(move |host: &str| {
            Ok(host
                .to_socket_addrs()?
                .filter(|a| routable(a.ip(), allow_fake_ip, || native::tun(a.ip())))
                .collect())
        });
    }
    Ok(builder.build())
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn socks5_delegates_the_hostname_over_loopback() {
        use std::{
            io::{Read, Write},
            net::TcpListener,
        };
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let proxy = local_proxy(
            "example.invalid",
            &format!("socks5h://{}", listener.local_addr().unwrap()),
            "",
        );
        let client = configured(proxy, false).unwrap();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(3)))
                .unwrap();
            let mut hello = [0; 3];
            stream.read_exact(&mut hello).unwrap();
            assert_eq!(hello, [5, 1, 0]);
            stream.write_all(&[5, 0]).unwrap();
            let mut request = [0; 5];
            stream.read_exact(&mut request).unwrap();
            assert_eq!(&request[..4], &[5, 1, 0, 3]);
            let mut domain = vec![0; request[4] as usize];
            stream.read_exact(&mut domain).unwrap();
            assert_eq!(domain, b"example.invalid");
        });
        assert!(client.get("https://example.invalid/").call().is_err());
        server.join().unwrap();
    }
    #[test]
    fn windows_formats_and_exclusions() {
        for (s, scheme, port) in [
            ("127.0.0.1:80", "http", 80),
            ("socks5h://[::1]:1080", "socks5", 1080),
            ("http=x;socks=localhost:23;https=localhost:24", "http", 24),
            ("127.0.0.1:80;socks=localhost:23", "socks5", 23),
        ] {
            let p = local_proxy("x.com", s, "").unwrap();
            assert_eq!((p.scheme, p.addr.port()), (scheme, port));
        }
        assert!(bypassed("nas", "*.org;<local>", true));
        assert!(bypassed("a.org", "*.org;<local>", true));
        assert!(!bypassed("a.org", "*.org;<local>", false));
        assert!(!bypassed("a.org", "<local>", true));
    }
}

// ureq's blocking DNS/connect/read calls may outlive cancellation. Only the owner
// writes files. Disconnecting the bounded channel ends the pump on its next read.
pub(super) fn call(request: ureq::Request) -> Result<ureq::Response> {
    let (tx, rx) = std::sync::mpsc::sync_channel(1);
    std::thread::Builder::new()
        .spawn(move || {
            let _ = tx.send(match request.call() {
                Ok(r) | Err(ureq::Error::Status(_, r)) => Ok(r),
                Err(_) => Err(super::Network),
            });
        })
        .map_err(|_| super::Network)?;
    loop {
        super::check_cancel()?;
        match rx.recv_timeout(Duration::from_millis(40)) {
            Ok(result) => return result,
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => return Err(super::Network),
            _ => {}
        }
    }
}
pub(super) fn body(response: ureq::Response) -> Box<dyn std::io::Read> {
    use std::io::{self, Read};
    struct Pump {
        rx: std::sync::mpsc::Receiver<io::Result<Vec<u8>>>,
        current: io::Cursor<Vec<u8>>,
    }
    impl Read for Pump {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            loop {
                if super::check_cancel().is_err() {
                    return Err(io::Error::other("cancelled"));
                }
                let n = self.current.read(buf)?;
                if n > 0 || buf.is_empty() {
                    return Ok(n);
                }
                match self.rx.recv_timeout(Duration::from_millis(40)) {
                    Ok(chunk) => self.current = io::Cursor::new(chunk?),
                    Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => return Ok(0),
                    _ => {}
                }
            }
        }
    }
    let (tx, rx) = std::sync::mpsc::sync_channel(2);
    std::thread::spawn(move || {
        let mut stream = response.into_reader();
        loop {
            let mut chunk = vec![0; 65536];
            match stream.read(&mut chunk) {
                Ok(0) => break,
                Ok(n) => chunk.truncate(n),
                Err(e) => {
                    let _ = tx.send(Err(e));
                    break;
                }
            }
            if tx.send(Ok(chunk)).is_err() {
                break;
            }
        }
    });
    Box::new(Pump {
        rx,
        current: Default::default(),
    })
}

#[test]
fn interrupt_blocked_request() {
    use std::{
        sync::{
            Arc,
            atomic::{AtomicBool, Ordering},
        },
        time::Instant,
    };
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let flag = Arc::new(AtomicBool::new(false));
    super::bind_cancel(flag.clone());
    let (tx, rx) = std::sync::mpsc::channel();
    let server = std::thread::spawn(move || {
        let (_socket, _) = listener.accept().unwrap();
        flag.store(true, Ordering::Release);
        let _ = rx.recv_timeout(Duration::from_secs(3));
    });
    let now = Instant::now();
    let result = call(
        ureq::AgentBuilder::new()
            .try_proxy_from_env(false)
            .build()
            .get(&format!("http://{addr}/")),
    );
    let _ = tx.send(());
    server.join().unwrap();
    super::bind_cancel(Arc::default());
    assert!(matches!(result, Err(super::Cancelled)));
    assert!(now.elapsed() < Duration::from_secs(1));
}
