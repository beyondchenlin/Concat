// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use download::capture::{Capture, api};
use webview2_com::{
    HistoryChangedEventHandler, SourceChangedEventHandler, WebResourceResponseReceivedEventHandler,
    WebResourceResponseViewGetContentCompletedHandler,
};
use windows::Win32::System::Com::IStream;

fn content(stream: IStream) -> Option<Vec<u8>> {
    let mut buf = vec![0u8; 65536];
    let mut out = vec![];
    loop {
        let mut count = 0;
        // SAFETY: the stream and writable buffer are valid throughout this STA call.
        unsafe {
            stream
                .Read(buf.as_mut_ptr().cast(), buf.len() as u32, Some(&mut count))
                .ok()
                .ok()?;
        }
        if count == 0 {
            return Some(out);
        }
        if out.len() + count as usize > 4 * 1024 * 1024 {
            return None;
        }
        out.extend_from_slice(buf.get(..count as usize)?);
    }
}

pub(super) fn install(view: &ICoreWebView2, site: &str, cap: Rc<RefCell<Capture>>) -> Result<()> {
    let mut token = 0;
    let update = || {
        let site = site.to_owned();
        let cap = cap.clone();
        move |v: Option<ICoreWebView2>| {
            if let Some(view) = v
                && let Ok(url) = source(&view)
            {
                cap.borrow_mut().navigate(&site, &url)
            }
            Ok(())
        }
    };
    let changed = update();
    let history = update();
    let site = site.to_owned();
    unsafe {
        view.add_SourceChanged(
            &SourceChangedEventHandler::create(Box::new(move |v, _| changed(v))),
            &mut token,
        )?;
        view.add_HistoryChanged(
            &HistoryChangedEventHandler::create(Box::new(move |v, _| history(v))),
            &mut token,
        )?;
        view.cast::<ICoreWebView2_2>()?
            .add_WebResourceResponseReceived(
                &WebResourceResponseReceivedEventHandler::create(Box::new(move |_, args| {
                    let Some(args) = args else { return Ok(()) };
                    let request = args.Request()?;
                    let url = read(|p| request.Uri(p))?;
                    let response = args.Response()?;
                    let mut status = 0;
                    response.StatusCode(&mut status)?;
                    if !matches!(status, 200 | 206) {
                        return Ok(());
                    }
                    let headers = response.Headers()?;
                    let header = |name: &str| {
                        read(|p| headers.GetHeader(&HSTRING::from(name), p)).unwrap_or_default()
                    };
                    let mime = header("Content-Type").to_ascii_lowercase();
                    if status == 200 && mime.contains("json") && api(&site, &url) {
                        if header("Content-Length")
                            .parse::<u64>()
                            .is_ok_and(|n| n > 4 * 1024 * 1024)
                        {
                            return Ok(());
                        }
                        let generation = cap.borrow().nav_gen;
                        let weak = Rc::downgrade(&cap);
                        let site = site.clone();
                        let _ = response.GetContent(
                            &WebResourceResponseViewGetContentCompletedHandler::create(Box::new(
                                move |result, stream| {
                                    if result.is_ok()
                                        && let Some(cap) = weak.upgrade()
                                        && cap.borrow().nav_gen == generation
                                        && let Some(body) = stream.and_then(content)
                                    {
                                        cap.borrow_mut().json(&site, generation, &body);
                                    }
                                    Ok(())
                                },
                            )),
                        );
                    } else if mime.starts_with("video/") {
                        let size = header(if status == 206 {
                            "Content-Range"
                        } else {
                            "Content-Length"
                        });
                        cap.borrow_mut().video(&site, &url, status, &mime, &size);
                    }
                    Ok(())
                })),
                &mut token,
            )?;
    }
    Ok(())
}
