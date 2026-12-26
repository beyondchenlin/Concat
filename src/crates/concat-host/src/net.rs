// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The one way the host reaches the network: models, sounds, update checks
//! and the manifests that vouch for a download all go through [`get`],
//! which also says why a request failed in terms a person can act on
//! ([`Cause`]).
//!
//! An HTTPS connection is trusted when its certificate chains to a root
//! Concat ships (Mozilla's list, as webpki-roots carries it) or to a root
//! the system trusts. ureq trusted the shipped list alone, so a network that
//! re-signs HTTPS with a root of its own - a proxy or a GitHub accelerator
//! in China, an antivirus that scans HTTPS, a company's gateway - failed
//! every download with "invalid peer certificate: UnknownIssuer", while
//! the browser on the same machine, which trusts that root, worked (#517).
//! ureq's own `native-certs` swaps the shipped list for the system's rather
//! than adding to it, and Android gives a process no system store to read,
//! so that would have failed every download on a phone instead.

use std::sync::{Arc, OnceLock};
use std::time::Duration;

use crate::route::Route;

/// Which roots a connection trusts.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Trust {
    /// The shipped roots and the system's: for a file whose digest Concat
    /// already knows - a model, whose sums are compiled in, or an
    /// installer or sound checked against a manifest fetched with
    /// [`Trust::Shipped`].
    System,
    /// The shipped roots alone, for the manifests that say what a download
    /// must hash to: the update manifest and the sound list. A root the
    /// system was given by a proxy or an antivirus is enough to re-sign
    /// github.com, and a manifest fetched through it could name a swapped
    /// installer's digest beside the swapped installer. Behind such a
    /// network the update check and the sound list fail, as every download
    /// did before #517; the files they vouch for still come over
    /// [`Trust::System`].
    Shipped,
}

/// Why a request got no answer, in the terms a person can act on. What
/// the operating system said is kept beside it in [`Failure`]; this is the
/// class it falls in, which is the same on every platform.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cause {
    /// Something on this computer refused Concat a connection before it
    /// left the machine: a firewall, an antivirus's web shield, parental
    /// controls, a VPN's kill switch. Windows says WSAEACCES (10013), Unix
    /// EACCES or EPERM. The browser beside it is usually allowed.
    Blocked,
    /// No route to anywhere: no network, or the adapter is down.
    Offline,
    /// The name could not be looked up.
    Dns,
    /// The proxy the settings name could not be reached or would not
    /// carry the request: not running, a sign-in Concat cannot give, a
    /// policy that turns the host away.
    Proxy,
    /// The certificate was not one Concat trusts: something re-signs
    /// secure connections on the way.
    Certificate,
    /// The connection was cut, as a network that filters traffic cuts it.
    Reset,
    /// The server, or something in front of it, turned the connection away.
    Refused,
    /// Nothing came back in time.
    Timeout,
    /// The server answered, with an error status.
    Status(u16),
    /// Anything else; underlying transport text is not safe to display.
    Other,
}

impl Cause {
    /// The cause as a sentence of English, for the log and for the
    /// messages the engine hands back; the window says it in the reader's
    /// language from the cause itself.
    pub fn describe(self) -> String {
        match self {
            Cause::Blocked => "something on this computer blocked BK CUT from the network - \
                               a firewall, an antivirus or a VPN; the browser may be allowed \
                               where BK CUT is not"
                .to_owned(),
            Cause::Offline => "this computer is not connected to the internet".to_owned(),
            Cause::Dns => "the server's name could not be looked up".to_owned(),
            Cause::Proxy => "the proxy could not be used".to_owned(),
            Cause::Certificate => {
                "the connection's certificate is not trusted: something on the network \
                 re-signs secure connections"
                    .to_owned()
            }
            Cause::Reset => "the connection was cut off".to_owned(),
            Cause::Refused => "the connection was refused".to_owned(),
            Cause::Timeout => "the server took too long to answer".to_owned(),
            Cause::Status(code) => format!("the server answered HTTP {code}"),
            Cause::Other => "the request failed".to_owned(),
        }
    }

    /// How much a cause says about why everything failed, when sources
    /// failed in different ways: a block on this machine explains every
    /// other failure, and one server's 404 explains none.
    fn weight(self) -> u8 {
        match self {
            Cause::Blocked => 9,
            Cause::Proxy => 8,
            Cause::Certificate => 7,
            Cause::Offline => 6,
            Cause::Dns => 5,
            Cause::Reset => 4,
            Cause::Refused => 3,
            Cause::Timeout => 2,
            Cause::Status(_) => 1,
            Cause::Other => 0,
        }
    }

    /// Of several causes, the one that best explains them all.
    pub fn telling(causes: impl IntoIterator<Item = Cause>) -> Option<Cause> {
        causes.into_iter().max_by_key(|cause| cause.weight())
    }
}

/// A request that got no answer: ureq's error, the class it falls in, and
/// the proxy it went through, if one.
pub struct Failure {
    /// What ureq said; a status is the server's response, whole.
    pub error: ureq::Error,
    /// What it means.
    pub cause: Cause,
    /// The proxy the request went through, as a message names it.
    pub proxy: Option<String>,
}

impl std::fmt::Display for Failure {
    fn fmt(&self, out: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        out.write_str(&self.cause.describe())?;
        if let Some(proxy) = &self.proxy {
            write!(out, " (through the proxy {})", diagnostic_proxy(proxy))?;
        }
        Ok(())
    }
}

// Debug output follows the same rule as user-visible errors: ureq may
// retain an entire credential-bearing request URL inside its error object.
impl std::fmt::Debug for Failure {
    fn fmt(&self, out: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        out.debug_struct("Failure")
            .field("cause", &self.cause)
            .field("proxy", &self.proxy.as_deref().map(diagnostic_proxy))
            .finish()
    }
}

fn diagnostic_proxy(proxy: &str) -> String {
    if proxy.contains("://") {
        diagnostic_host(proxy)
    } else {
        diagnostic_host(&format!("http://{proxy}"))
    }
}

/// A host-only diagnostic label. No user info, path, query, fragment, port,
/// percent escapes, whitespace, or control characters enter a log or reply.
/// Malformed addresses get a fixed label rather than their original text.
pub(crate) fn diagnostic_host(url: &str) -> String {
    let Some((scheme, rest)) = url.split_once("://") else {
        return "unknown host".to_owned();
    };
    if !matches!(
        scheme.to_ascii_lowercase().as_str(),
        "http" | "https" | "socks" | "socks4" | "socks4a" | "socks5" | "socks5h"
    ) {
        return "unknown host".to_owned();
    }
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    let host_port = authority.rsplit('@').next().unwrap_or_default();
    if let Some(bracketed) = host_port.strip_prefix('[') {
        if let Some((host, suffix)) = bracketed.split_once(']') {
            if (suffix.is_empty()
                || suffix
                    .strip_prefix(':')
                    .is_some_and(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit())))
                && let Ok(address) = host.parse::<std::net::Ipv6Addr>()
            {
                return format!("[{address}]");
            }
        }
        return "unknown host".to_owned();
    }
    let (host, port) = host_port
        .split_once(':')
        .map_or((host_port, None), |(h, p)| (h, Some(p)));
    if host.is_empty()
        || host.len() > 253
        || !host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
        || port.is_some_and(|p| p.is_empty() || !p.bytes().all(|b| b.is_ascii_digit()))
    {
        return "unknown host".to_owned();
    }
    host.to_ascii_lowercase()
}

/// A GET of `url`, made ready by `prepare` (headers, a range), and sent:
/// through the proxy the environment or the system names for it, and
/// directly when the proxy cannot carry it - a setting left behind by a
/// proxy that is no longer running should not cost a download that would
/// have worked without it. See [`crate::route`].
///
/// A status is an answer and is not retried; when both ways fail, the
/// failure kept is the one that says more about why.
pub fn get(
    url: &str,
    connect: Duration,
    read: Duration,
    trust: Trust,
    prepare: &dyn Fn(ureq::Request) -> ureq::Request,
) -> Result<ureq::Response, Box<Failure>> {
    through(url, &|route| {
        prepare(agent(route, connect, read, trust).get(url))
            .call()
            .map_err(Box::new)
    })
}

/// [`get`], over connections that are kept: for many small files from one
/// host, where opening a connection for each takes longer than the file.
/// `at_once` is how many are asked for side by side, and so how many
/// connections are worth keeping.
pub fn get_kept(
    url: &str,
    connect: Duration,
    read: Duration,
    trust: Trust,
    at_once: usize,
    prepare: &dyn Fn(ureq::Request) -> ureq::Request,
) -> Result<ureq::Response, Box<Failure>> {
    type Kept = (String, Duration, Duration, Trust, ureq::Agent);
    static KEPT: std::sync::Mutex<Vec<Kept>> = std::sync::Mutex::new(Vec::new());

    through(url, &|route| {
        let by = route.map(|route| route.shown.clone()).unwrap_or_default();
        let agent = {
            let mut kept = KEPT.lock().unwrap_or_else(|held| held.into_inner());
            let found = kept
                .iter()
                .find(|(way, c, r, t, _)| (way, *c, *r, *t) == (&by, connect, read, trust))
                .map(|(.., agent)| agent.clone());
            found.unwrap_or_else(|| {
                let agent = builder(route, connect, read, trust)
                    .max_idle_connections(at_once)
                    .max_idle_connections_per_host(at_once)
                    .build();
                kept.push((by, connect, read, trust, agent.clone()));
                agent
            })
        };
        prepare(agent.get(url)).call().map_err(Box::new)
    })
}

/// A POST of `body` as JSON to `url`, routed and retried as [`get`] is. A
/// request sent twice, once through a proxy that dropped it and once
/// directly, has to be one the server can take twice.
pub fn post_json(
    url: &str,
    connect: Duration,
    read: Duration,
    trust: Trust,
    prepare: &dyn Fn(ureq::Request) -> ureq::Request,
    body: &str,
) -> Result<ureq::Response, Box<Failure>> {
    through(url, &|route| {
        prepare(agent(route, connect, read, trust).post(url))
            .set("Content-Type", "application/json")
            .send_string(body)
            .map_err(Box::new)
    })
}

/// What one try at a request gave. The error is boxed: it carries a whole
/// response, and every good answer would be moved about at its size.
type Answer = Result<ureq::Response, Box<ureq::Error>>;

/// `send` through the proxy named for `url`, and directly when there is
/// none or it cannot carry the request.
fn through(
    url: &str,
    send: &dyn Fn(Option<&Route>) -> Answer,
) -> Result<ureq::Response, Box<Failure>> {
    let send = |route: Option<&Route>| {
        send(route).map_err(|error| {
            let cause = classify(&error, route.is_some());
            Box::new(Failure {
                error: *error,
                cause,
                proxy: route.map(|route| route.shown.clone()),
            })
        })
    };
    let Some(route) = crate::route::for_url(url) else {
        return send(None);
    };
    log::debug!(
        "network: {} through the proxy {}",
        diagnostic_host(url),
        route.shown
    );
    let proxied = match send(Some(&route)) {
        Ok(response) => return Ok(response),
        Err(failure) if matches!(failure.error, ureq::Error::Status(..)) => return Err(failure),
        Err(failure) => failure,
    };
    log::info!(
        "network: {} failed through the proxy, trying directly: {proxied}",
        diagnostic_host(url)
    );
    match send(None) {
        Ok(response) => Ok(response),
        Err(direct) if direct.cause.weight() > proxied.cause.weight() => Err(direct),
        Err(_) => Err(proxied),
    }
}

/// An agent with these timeouts, through `route` when there is one.
fn agent(route: Option<&Route>, connect: Duration, read: Duration, trust: Trust) -> ureq::Agent {
    builder(route, connect, read, trust).build()
}

fn builder(
    route: Option<&Route>,
    connect: Duration,
    read: Duration,
    trust: Trust,
) -> ureq::AgentBuilder {
    let tls = match trust {
        Trust::System => tls(),
        Trust::Shipped => shipped_tls(),
    };
    let mut builder = ureq::AgentBuilder::new()
        .timeout_connect(connect)
        .timeout_read(read)
        .tls_config(Arc::clone(tls));
    if let Some(route) = route {
        builder = builder.proxy(route.proxy.clone());
    }
    builder
}

/// The class `error` falls in. `proxied` because a connection refused or a
/// name not found is the proxy's when there is one: it is the only host
/// the machine connects to.
pub fn classify(error: &ureq::Error, proxied: bool) -> Cause {
    use ureq::ErrorKind;

    let kind = match error {
        ureq::Error::Status(code, _) => return Cause::Status(*code),
        ureq::Error::Transport(transport) => transport.kind(),
    };
    match kind {
        ErrorKind::ProxyConnect | ErrorKind::ProxyUnauthorized | ErrorKind::InvalidProxyUrl => {
            return Cause::Proxy;
        }
        ErrorKind::Dns => return if proxied { Cause::Proxy } else { Cause::Dns },
        _ => {}
    }
    // What the operating system said, wherever ureq wrapped it.
    let mut source = std::error::Error::source(error);
    while let Some(inner) = source {
        if let Some(io) = inner.downcast_ref::<std::io::Error>() {
            return match classify_io(io) {
                Cause::Refused if proxied => Cause::Proxy,
                cause => cause,
            };
        }
        source = inner.source();
    }
    Cause::Other
}

/// The class an I/O error falls in: from a connection, or from a body
/// being read.
pub fn classify_io(error: &std::io::Error) -> Cause {
    use std::io::ErrorKind;

    // TLS speaks through I/O errors with rustls's own inside.
    if let Some(tls) = error
        .get_ref()
        .and_then(|inner| inner.downcast_ref::<rustls::Error>())
    {
        return match tls {
            rustls::Error::InvalidCertificate(_) | rustls::Error::NoCertificatesPresented => {
                Cause::Certificate
            }
            _ => Cause::Reset,
        };
    }
    match error.kind() {
        // WSAEACCES (10013) on Windows; EACCES and EPERM elsewhere.
        ErrorKind::PermissionDenied => Cause::Blocked,
        ErrorKind::NetworkUnreachable | ErrorKind::HostUnreachable | ErrorKind::NetworkDown => {
            Cause::Offline
        }
        ErrorKind::ConnectionRefused => Cause::Refused,
        ErrorKind::ConnectionReset | ErrorKind::ConnectionAborted | ErrorKind::UnexpectedEof => {
            Cause::Reset
        }
        ErrorKind::TimedOut | ErrorKind::WouldBlock => Cause::Timeout,
        // A name ureq could not resolve for a SOCKS proxy.
        ErrorKind::NotFound => Cause::Dns,
        _ => Cause::Other,
    }
}

/// The TLS configuration [`Trust::Shipped`] shares: the shipped roots only.
fn shipped_tls() -> &'static Arc<rustls::ClientConfig> {
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CONFIG.get_or_init(|| {
        let config = rustls::ClientConfig::builder_with_provider(
            rustls::crypto::ring::default_provider().into(),
        )
        .with_protocol_versions(&[&rustls::version::TLS12, &rustls::version::TLS13])
        .expect("ring offers cipher suites for TLS 1.2 and 1.3")
        .with_root_certificates(rustls::RootCertStore {
            roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
        })
        .with_no_client_auth();
        Arc::new(config)
    })
}

/// The TLS configuration every agent shares. Built once: reading the
/// system's store takes a keychain query on macOS and a registry walk on
/// Windows, which is not worth paying per request.
fn tls() -> &'static Arc<rustls::ClientConfig> {
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CONFIG.get_or_init(|| {
        // ring, as ureq builds its own default with: ureq turns that
        // provider on, and naming it here does not depend on which
        // provider the process installed as its default, if any.
        let config = rustls::ClientConfig::builder_with_provider(
            rustls::crypto::ring::default_provider().into(),
        )
        .with_protocol_versions(&[&rustls::version::TLS12, &rustls::version::TLS13])
        .expect("ring offers cipher suites for TLS 1.2 and 1.3")
        .with_root_certificates(roots())
        .with_no_client_auth();
        Arc::new(config)
    })
}

/// The shipped roots, and the system's beside them.
fn roots() -> rustls::RootCertStore {
    let mut roots = rustls::RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    };
    let system = rustls_native_certs::load_native_certs();
    // A store that cannot be read, in whole or part, leaves the shipped
    // roots, which is where every download stood before.
    if let Some(error) = system.errors.first() {
        log::debug!("network: the system's root certificates were not all read: {error}");
    }
    let (added, _) = roots.add_parsable_certificates(system.certs);
    log::debug!("network: {added} of the system's root certificates trusted beside the editor's");
    roots
}

#[cfg(test)]
mod tests {
    use super::*;

    /// An I/O error as ureq hands it back from a connection.
    fn transport(error: std::io::Error) -> ureq::Error {
        ureq::Error::from(error)
    }

    #[test]
    fn network_diagnostics_never_render_transport_or_proxy_secrets() {
        let secret = "https://USERINFO_TOKEN:PASS_TOKEN@source.example/PATH_TOKEN?key=QUERY_TOKEN#FRAGMENT_TOKEN";
        let failure = Failure {
            error: transport(std::io::Error::other(format!(
                "request failed for {secret}"
            ))),
            cause: Cause::Status(503),
            proxy: Some(
                "https://PROXY_USER:PROXY_PASS@proxy.example/PROXY_PATH?key=PROXY_QUERY".to_owned(),
            ),
        };
        let shown = format!("{failure} {failure:?}");
        assert!(shown.contains("503"));
        assert!(shown.contains("proxy.example"));
        for secret in [
            "USERINFO_TOKEN",
            "PASS_TOKEN",
            "PATH_TOKEN",
            "QUERY_TOKEN",
            "FRAGMENT_TOKEN",
            "PROXY_USER",
            "PROXY_PASS",
            "PROXY_PATH",
            "PROXY_QUERY",
        ] {
            assert!(
                !shown.contains(secret),
                "a synthetic secret reached diagnostic output"
            );
        }
    }

    #[test]
    fn diagnostic_hosts_are_restricted_to_hostnames_and_ip_literals() {
        assert_eq!(
            diagnostic_host("https://user:pass@EXAMPLE.com:443/private?key=token#fragment"),
            "example.com"
        );
        assert_eq!(
            diagnostic_host("https://[::1]:443/private?key=token"),
            "[::1]"
        );
        for invalid in [
            "TOKEN",
            "https://bad\nTOKEN/private",
            "https://host:TOKEN/path",
            "https://%54OKEN/path",
            "https://[bad]/path",
            "file://TOKEN/path",
        ] {
            assert_eq!(diagnostic_host(invalid), "unknown host");
        }
    }

    #[test]
    fn a_failure_is_classed_by_what_the_system_said() {
        use std::io::{Error, ErrorKind};

        // The report: WSAEACCES (10013) on Windows, which is EACCES (13)
        // or EPERM (1) on a Mac or Linux - a firewall or an antivirus.
        #[cfg(windows)]
        let refused_by_this_machine = Error::from_raw_os_error(10013);
        #[cfg(not(windows))]
        let refused_by_this_machine = Error::from_raw_os_error(13);
        assert_eq!(
            classify(&transport(refused_by_this_machine), false),
            Cause::Blocked
        );
        #[cfg(unix)]
        assert_eq!(
            classify(&transport(Error::from_raw_os_error(1)), false),
            Cause::Blocked
        );

        let class = |kind| classify(&transport(Error::from(kind)), false);
        assert_eq!(class(ErrorKind::NetworkUnreachable), Cause::Offline);
        assert_eq!(class(ErrorKind::TimedOut), Cause::Timeout);
        assert_eq!(class(ErrorKind::ConnectionReset), Cause::Reset);
        assert_eq!(class(ErrorKind::ConnectionRefused), Cause::Refused);
        // Refused through a proxy is the proxy: it is the only host the
        // machine connected to, and one left set after it stopped is the
        // usual reason.
        let refused = transport(Error::from(ErrorKind::ConnectionRefused));
        assert_eq!(classify(&refused, true), Cause::Proxy);
        assert_eq!(class(ErrorKind::Other), Cause::Other);

        // A certificate nobody here trusts, as rustls says it through ureq.
        let untrusted = Error::new(
            ErrorKind::InvalidData,
            rustls::Error::InvalidCertificate(rustls::CertificateError::UnknownIssuer),
        );
        assert_eq!(classify(&transport(untrusted), false), Cause::Certificate);

        let missing = ureq::Error::Status(
            404,
            ureq::Response::new(404, "Not Found", "").expect("a response"),
        );
        assert_eq!(classify(&missing, false), Cause::Status(404));
    }

    #[test]
    fn a_real_refused_connection_is_classed_as_refused() {
        // A port that was just free: nothing listens on it.
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .and_then(|listener| listener.local_addr())
            .expect("a port")
            .port();
        // Windows retries a refused connect twice, half a second and a
        // second apart, before it says so; a two-second connect timeout ran
        // out first there and called it a timeout.
        let failure = get(
            &format!("http://127.0.0.1:{port}/model.bin"),
            Duration::from_secs(10),
            Duration::from_secs(2),
            Trust::System,
            &|request| request,
        )
        .expect_err("nothing answers");
        assert_eq!(failure.cause, Cause::Refused);
        assert_eq!(failure.proxy, None, "loopback never goes through a proxy");
    }

    #[test]
    fn the_cause_that_explains_most_is_the_one_told() {
        let told = Cause::telling([Cause::Status(404), Cause::Blocked, Cause::Timeout]);
        assert_eq!(told, Some(Cause::Blocked));
        assert_eq!(
            Cause::telling([Cause::Status(404), Cause::Timeout]),
            Some(Cause::Timeout)
        );
        assert_eq!(Cause::telling([]), None);
        assert!(Cause::Blocked.describe().contains("firewall"));
    }

    /// The shipped roots are always there, whatever the system's store
    /// gave: a machine whose store is empty or unreadable is no worse off
    /// than before.
    #[test]
    fn the_shipped_roots_are_always_trusted() {
        assert!(roots().len() >= webpki_roots::TLS_SERVER_ROOTS.len());
        // The configuration is whole: a connection can be started on it.
        // The name is never looked up.
        let name = rustls::pki_types::ServerName::try_from("github.com").expect("a valid name");
        assert!(rustls::ClientConnection::new(Arc::clone(tls()), name.clone()).is_ok());
        assert!(rustls::ClientConnection::new(Arc::clone(shipped_tls()), name).is_ok());
    }
}
