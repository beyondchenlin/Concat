// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use webview2_com::GetCookiesCompletedHandler;

pub(crate) struct Cookie {
    pub domain: String,
    pub path: String,
    pub name: String,
    pub value: String,
    pub secure: bool,
    pub http_only: bool,
    pub expires: i64,
}
impl Cookie {
    fn valid(&self, site: &str) -> bool {
        let domain = self.domain.strip_prefix('.').unwrap_or(&self.domain);
        !domain.starts_with('.')
            && !domain.is_empty()
            && domain
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.'))
            && download::page_allowed(site, &format!("https://{domain}/"))
            && !self.name.is_empty()
            && self
                .name
                .bytes()
                .all(|b| b.is_ascii_graphic() && !b";,=".contains(&b))
            && self.path.starts_with('/')
            && !self.value.is_empty()
            && [&self.path, &self.name, &self.value]
                .iter()
                .all(|s| s.len() <= 4096 && !s.chars().any(char::is_control))
            && (self.expires == 0 || self.expires > (super::super::now_ms() / 1000) as i64)
    }
}
pub(super) fn logged_in(site: &str, items: &[Cookie]) -> bool {
    let has = |name: &str| items.iter().any(|c| c.name == name && c.valid(site));
    match site {
        "IG" => has("sessionid"),
        "DY" => has("sessionid") || has("sessionid_ss"),
        "KS" => has("passToken") || has("kuaishou.server.web_st"),
        "XHS" => has("id_token") || (has("web_session") && has("a1")),
        _ => false,
    }
}
fn parse(site: &str, raw: &str) -> Vec<Cookie> {
    let mut out = vec![];
    for line in raw.lines().take(512) {
        let line = line.trim();
        if line.starts_with('#') && !line.starts_with("#HttpOnly_") {
            continue;
        }
        if line.contains('\t') {
            let fields = line
                .trim_start_matches("#HttpOnly_")
                .split('\t')
                .collect::<Vec<_>>();
            if let [domain, _, path, secure, expires, name, value] = fields.as_slice()
                && let Ok(expires) = expires.parse::<i64>()
            {
                out.push(Cookie {
                    domain: domain.to_string(),
                    path: path.to_string(),
                    name: name.to_string(),
                    value: value.to_string(),
                    secure: *secure == "TRUE",
                    http_only: line.starts_with("#HttpOnly_"),
                    expires: if expires == -1 { 0 } else { expires },
                });
            }
        } else {
            let Some(host) = home(site) else { continue };
            let line = line
                .strip_prefix("Cookie:")
                .or_else(|| line.strip_prefix("cookie:"))
                .unwrap_or(line);
            for pair in line.split(';').take(128) {
                if let Some((k, v)) = pair.trim().split_once('=') {
                    out.push(Cookie {
                        domain: format!(".{host}"),
                        path: "/".into(),
                        name: k.into(),
                        value: v.into(),
                        secure: true,
                        http_only: true,
                        expires: 0,
                    });
                }
            }
        }
    }
    out.retain(|c| c.valid(site));
    out.truncate(256);
    out
}
pub(super) fn account(
    view: &ICoreWebView2,
    site: &str,
    import: Option<&str>,
) -> Result<Vec<Cookie>> {
    unsafe {
        let manager = view.cast::<ICoreWebView2_2>()?.CookieManager()?;
        if let Some(raw) = import {
            let cookies = parse(site, raw);
            if cookies.is_empty() {
                return Err("没有匹配该站点的 Cookie".into());
            }
            for c in cookies {
                let cookie = manager.CreateCookie(
                    &HSTRING::from(c.name),
                    &HSTRING::from(c.value),
                    &HSTRING::from(c.domain),
                    &HSTRING::from(c.path),
                )?;
                cookie.SetIsHttpOnly(c.http_only)?;
                cookie.SetIsSecure(c.secure)?;
                if c.expires > 0 {
                    cookie.SetExpires(c.expires as f64)?;
                }
                manager.AddOrUpdateCookie(&cookie)?;
            }
        }
        let (tx, rx) = mpsc::channel();
        GetCookiesCompletedHandler::wait_for_async_operation(
            Box::new(move |handler| {
                manager
                    .GetCookies(PCWSTR::null(), &handler)
                    .map_err(webview2_com::Error::WindowsError)
            }),
            Box::new(move |status, list| {
                status?;
                let _ = tx.send(list);
                Ok(())
            }),
        )?;
        let list = rx.recv()?.ok_or("no cookie list")?;
        let mut count = 0;
        list.Count(&mut count)?;
        let mut out = vec![];
        for i in 0..count.min(4096) {
            let c = list.GetValueAtIndex(i)?;
            let domain = read(|p| c.Domain(p))?;
            if !download::page_allowed(
                site,
                &format!("https://{}/", domain.trim_start_matches('.')),
            ) {
                continue;
            }
            let (mut http, mut secure, mut session, mut expiry) = (
                Default::default(),
                Default::default(),
                Default::default(),
                0.,
            );
            c.IsHttpOnly(&mut http)?;
            c.IsSecure(&mut secure)?;
            c.IsSession(&mut session)?;
            c.Expires(&mut expiry)?;
            let item = Cookie {
                domain,
                name: read(|p| c.Name(p))?,
                value: read(|p| c.Value(p))?,
                path: read(|p| c.Path(p))?,
                http_only: http.as_bool(),
                secure: secure.as_bool(),
                expires: if session.as_bool() || expiry == -1. {
                    0
                } else {
                    expiry as i64
                },
            };
            if item.valid(site) {
                out.push(item)
            }
        }
        Ok(out)
    }
}
#[test]
fn domain_filter_and_login() {
    let data = "#HttpOnly_.instagram.com\tTRUE\t/\tTRUE\t-1\tsessionid\ttest\n.facebook.com\tTRUE\t/\tTRUE\t0\ttoken\tno\n.meta.com\tTRUE\t/\tTRUE\t0\tid\tno";
    let c = parse("IG", data);
    assert_eq!(c.len(), 1);
    assert!(logged_in("IG", &c));
    assert_eq!(c[0].expires, 0);
    let text = netscape("IG", &c);
    assert!(text.contains("#HttpOnly_.instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\ttest"));
    assert!(!text.contains("facebook") && !text.contains("meta.com"));
    assert!(!logged_in("XHS", &parse("XHS", "web_session=a")));
    assert!(logged_in(
        "XHS",
        &parse("XHS", "Cookie: a1=x; web_session=anything")
    ));
}

pub(super) fn netscape(site: &str, items: &[Cookie]) -> String {
    use std::fmt::Write;
    let mut out = String::from("# Netscape HTTP Cookie File\n");
    for c in items.iter().filter(|c| c.valid(site)) {
        let http = if c.http_only { "#HttpOnly_" } else { "" };
        let boolean = |v| if v { "TRUE" } else { "FALSE" };
        let _ = writeln!(
            out,
            "{http}{}\t{}\t{}\t{}\t{}\t{}\t{}",
            c.domain,
            boolean(c.domain.starts_with('.')),
            c.path,
            boolean(c.secure),
            c.expires.max(0),
            c.name,
            c.value
        );
    }
    out
}
