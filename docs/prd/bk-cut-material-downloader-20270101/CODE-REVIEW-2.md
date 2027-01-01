# Independent Code Review #2 — Security, WebView, UX & Release Compatibility

**Date**: 2027-01-01  
**Focus**: Login & Cookie Security, Domain Allowlists, Browser Media Sniffer, UI State Bugs, ProGuard/R8 & Release Gate Compatibility.

## Summary of Findings (All Scheduled for Fix)

- **[P0-1]** `scripts/bkcut_apk_native.py`: Release/beta gate hard-fails on `youtubedl-android`'s ZIP-disguised JNI payloads (`libpython.zip.so`, `libffmpeg.zip.so`).
- **[P0-2]** `proguard-performance.pro`: R8 minification (`release`/`beta`/`performance`) fails on absent optional classes referenced by `commons-compress` (`org.tukaani.xz.**`) and `jackson-databind` (`java.beans.*`, `DOMImplementationRegistry`).
- **[P1-1]** `PlatformCookieCodec`: Foreign/expired Netscape files fall through to `parseHeaderString`; `\t` missing from `INVALID_CHARS` can break `yt-dlp` Netscape parser.
- **[P1-2]** `PlatformCookieCodec`: `importIntoWebView` drops `Expires=` (imported cookies lost on app restart), sets `Domain=` on `__Host-*` cookies, and doesn't reject `;`/whitespace in `path`.
- **[P1-3]** `PlatformCookieCodec` + `MaterialModels`: `clearSiteCookies` / `hasAnyCookies` miss SSO `loginDomains` (`facebook.com`, `meta.com`, `bytedance.com`, `gifshow.com`) and omit `; Secure` for `__Secure-*`/`__Host-*` deletion.
- **[P1-4]** `MaterialBrowserScreen`: Confirmation dialog re-inspects with strict `expected != resolved` equality, causing spurious `"视频已变化，请重新识别"` failures when dimensions/sniffed list change while dialog is open.
- **[P1-5]** `BrowserMediaSniffer` + `MaterialBrowserScreen`: Accepts unplayable MSE byte-range chunks (`bytestart=`/`byteend=`), overly broad DY/KS host matching (`.avif`, API JSON), and lacks `Sec-Fetch-Dest` filtering.
- **[P1-6]** `MaterialSubScreens` + `MaterialModels` + `MaterialSourceParser`: Desktop UA drifts across restarts (`X11; Linux` vs `Windows NT`) and IG logged-in `lookup` sends `MOBILE_UA`.
- **[P1-7]** `MaterialBrowserScreen` + `MaterialSourceParser`: `window.INIT_STATE` unread in `buildReadPlayerScript`, `pickUrl` rejects `http://`, `sameVideoPage` host check blocks KS long-video desktop redirect, and blocked HTTPS redirect in `shouldOverrideUrlLoading` leaves stale notice.
- **[P2-1]** `MaterialSubScreens`: External app-scheme interception overwrites `status`, disabling `onPageFinished` session detection.
- **[P2-2]** `YtDlpFallbackEngine` + `MaterialLibraryScreen`: Unsynchronized `updateEngine()` vs `downloadVideo()` and UI-scope cancellation.
- **[P2-3]** `MaterialBrowserScreen`: Stale `shouldInterceptRequest` `view.post` can overwrite reset state after reload/`onPageStarted`.
- **[P2-4]** `MaterialLibraryScreen`: Cookie import dialog lacks double-submit guard and keeps cookie text in memory on dismiss/cancel.
- **[P2-5]** `THIRD_PARTY_NOTICES.md`: Needs notice entry for `youtubedl-android` / `yt-dlp` / bundled Python & FFmpeg prior to release.
