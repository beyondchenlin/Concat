# Independent Code Review #1 — Engine, Parser & Fallback Lifecycle

**Date**: 2027-01-01  
**Focus**: Core Download Engine, Scheme A 4-Platform Parser, Scheme B (`yt-dlp`) Fallback, Concurrency, File/Resource Lifecycle.

## Summary of Findings (All Scheduled for Fix)

- **[P0-1]** `MaterialTransferService` + `DownloadFiles`: Scheme A failure after `prepare()` leaves `.pending-$id`; fallback `downloadViaYtDlp()` calls `prepare()` again and fails with `pauseBatch = true`.
- **[P0-2]** `YtDlpFallbackEngine` + `DownloadFiles`: Plaintext `bkcut-cookies-*.txt` written inside `.pending-$id` leaks on process kill because `discardStage()` only cleans `video.mp4` / `p1..100`.
- **[P1-3]** `MaterialTransferService` + `YtDlpFallbackEngine` + `MaterialDownloads`: Short links failing Scheme A before `workId` is resolved fail immediately in `downloadViaYtDlp` (`key.isEmpty()`); IG `/share/p/` missing from `publicDownloadLink()`.
- **[P1-4]** `MaterialSourceParser`: XHS `optString("originVideoKey")` turns JSON `null` into `"null"` -> `https://sns-video-bd.xhscdn.com/null`; HTTP 403 on unsigned `xhs_origin` aborts instead of falling back to `stream`.
- **[P1-5]** `MaterialSourceParser`: `v.douyin.com` and `v.kuaishou.com` missing from `isMobileShareHost(url)`.
- **[P1-6]** `YtDlpFallbackEngine` + `MaterialTransferService`: `shouldTrigger()` ignores HTTP 429/rate-limit and album errors; `yt-dlp` login/rate-limit errors throw `pauseSite = false`.
- **[P1-7]** `MaterialSourceParser`: `extractInstagramPolarisScripts` stops at first `xig_polaris_media` / `items[0]` and misses `xdt_shortcode_media`.
- **[P1-8]** `MaterialSourceParser`: Logged-in `instagramLookup` sends Desktop cookies + Web `X-IG-App-ID` with `MOBILE_UA` and no `Referer`.
- **[P1-9]** `YtDlpFallbackEngine`: Unsynchronized race between `updateEngine()` and `downloadVideo()`.
- **[P2-10]** `YtDlpFallbackEngine`: Missing `MIN_FREE_SPACE` guard, `--playlist-items 1`, `--remux-video mp4`, and accurate >512 MiB reporting.
- **[P2-11]** `MaterialAlbum`: XHS LivePhoto stops at first non-empty codec array and omits snake_case backup keys.
- **[P2-12]** `MaterialSourceParser`: `checkAccess(html)` visible-body check runs before script extraction, risking false positives on logged-out desktop SPA pages.
- **[P2-13]** `PlatformCookieCodec`: All-foreign/all-expired Netscape files fall back to `parseHeaderString`.
- **[P2-14]** `MaterialSourceParser`: Kuaishou `APOLLO_STATE` misses singular `coverUrl` and `videoResource.json.{h264,hevc}.adaptationSet`; `photoH265Url` precedes `photoUrl`.
