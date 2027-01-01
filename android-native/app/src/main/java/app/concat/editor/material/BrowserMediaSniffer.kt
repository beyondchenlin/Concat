// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONObject
import java.net.URL
import java.util.Locale

/**
 * Pure Kotlin media-candidate classifier & verifier for MaterialBrowserScreen.
 * Supports three paths on desktop WebViews where <video>.currentSrc is frequently `blob:`:
 * 1) Direct HTTPS <video> confirmed by page/owner/declared metadata;
 * 2) Hydrated DOM state URLs (e.g. xig_polaris_media, __INITIAL_STATE__, __APOLLO_STATE__, INIT_STATE);
 * 3) Passive WebView shouldInterceptRequest progressive CDN captures filtered to permitted media domains.
 */
internal object BrowserMediaSniffer {
    data class SniffedVideo(
        val source: String,
        val width: Int,
        val height: Int,
        val originLabel: String,
    )

    private val NON_VIDEO_EXT = Regex("\\.(?:jpe?g|png|webp|avif|gif|svg|ico|css|js|mjs|json|woff2?|ttf|otf|vtt|srt|m3u8|mpd)(?:$|\\?|_)", RegexOption.IGNORE_CASE)
    private val VIDEO_PATH_HINT = Regex("(?:\\.mp4|\\.webm|/aweme/v1/play|/video/|video_id=|mime_type=video)", RegexOption.IGNORE_CASE)
    private val AUDIO_ONLY_HINT = Regex("(?:audio_only|mime=audio|dash_ln_heaac|/m78/|type=audio)", RegexOption.IGNORE_CASE)
    private val BYTE_RANGE_HINT = Regex("(?:^|[?&])byte(?:start|end)=", RegexOption.IGNORE_CASE)

    fun isSniffableMediaUrl(site: MaterialSite, raw: String): Boolean {
        if (site == MaterialSite.LOCAL) return false
        val trimmed = raw.trim()
        if (trimmed.length !in 12..16000 || !trimmed.startsWith("https://", ignoreCase = true)) return false
        val url = runCatching { URL(trimmed) }.getOrNull() ?: return false
        if (!MaterialSite.permitted(url, site.mediaDomains)) return false
        if (MaterialSourceParser.isWatermarked(url)) return false
        val full = url.path.orEmpty() + (url.query?.let { "?$it" } ?: "")
        if (NON_VIDEO_EXT.containsMatchIn(full)) return false
        if (AUDIO_ONLY_HINT.containsMatchIn(full)) return false
        // Reject raw MSE/DASH byte-range fragments; they are not playable standalone MP4 files.
        if (BYTE_RANGE_HINT.containsMatchIn(full)) return false
        val host = url.host.lowercase(Locale.ROOT)
        return when (site) {
            MaterialSite.IG -> VIDEO_PATH_HINT.containsMatchIn(full) && !full.contains("t51.2885-15")
            MaterialSite.DY -> host.endsWith("douyinvod.com") ||
                (host.endsWith("snssdk.com") && url.path.orEmpty().contains("/aweme/v1/play")) ||
                VIDEO_PATH_HINT.containsMatchIn(full)
            MaterialSite.XHS -> (host.contains("sns-video") || VIDEO_PATH_HINT.containsMatchIn(full)) && !host.contains("sns-webpic")
            MaterialSite.KS -> VIDEO_PATH_HINT.containsMatchIn(full) && !full.contains("/uhead/") && !full.contains("/upic/")
            MaterialSite.LOCAL -> false
        }
    }

    /** Ranks captured progressive CDN URLs so complete MP4s and XHS original keys come first. */
    fun bestCapturedUrl(site: MaterialSite, captured: Collection<String>): String? {
        val valid = captured.distinct().filter { isSniffableMediaUrl(site, it) }
        if (valid.isEmpty()) return null
        return valid.sortedWith(
            compareByDescending<String> { it.contains("sns-video-bd.xhscdn.com", ignoreCase = true) }
                .thenByDescending { it.contains(".mp4", ignoreCase = true) }
        ).firstOrNull()
    }

    /**
     * Resolves the safest playable video URL from DOM inspection data + passive network captures.
     * Always enforces sameVideoPage() and permitted mediaDomains.
     */
    fun resolve(
        parser: MaterialSourceParser,
        pageUrl: String?,
        domData: JSONObject?,
        capturedUrls: Collection<String>,
    ): SniffedVideo? {
        if (!parser.sameVideoPage(pageUrl)) return null
        val w = domData?.optInt("width", 0)?.coerceAtLeast(0) ?: 0
        val h = domData?.optInt("height", 0)?.coerceAtLeast(0) ?: 0

        // Path 1: Direct HTTPS <video>.currentSrc confirmed by owner/declared rules.
        val direct = domData?.let(parser::confirmedVideo)
        if (direct != null) {
            return SniffedVideo(direct, w, h, "播放器直链")
        }

        // Path 2: Hydrated DOM state URL matched to the same workId (solves desktop blob: MSE).
        val domSource = domData?.optString("domSource").orEmpty()
        val domOwner = domData?.optString("domOwner").orEmpty()
        if (domSource.isNotBlank() && domOwner == parser.workId && isValidCandidate(parser.site, domSource)) {
            return SniffedVideo(domSource, w, h, "页面数据")
        }

        // Path 3: Passive shouldInterceptRequest progressive media capture on the verified work page.
        val sniffed = bestCapturedUrl(parser.site, capturedUrls)
        if (sniffed != null && isValidCandidate(parser.site, sniffed)) {
            return SniffedVideo(sniffed, w, h, "网络嗅探")
        }
        return null
    }

    /** Confirms a previously previewed source is still valid on the same work page without brittle metadata equality. */
    fun confirmSource(
        parser: MaterialSourceParser,
        pageUrl: String?,
        expected: SniffedVideo,
        domData: JSONObject?,
        capturedUrls: Collection<String>,
    ): Boolean {
        if (!parser.sameVideoPage(pageUrl) || !isValidCandidate(parser.site, expected.source)) return false
        val direct = domData?.let(parser::confirmedVideo)
        if (direct == expected.source) return true
        val domSource = domData?.optString("domSource").orEmpty()
        val domOwner = domData?.optString("domOwner").orEmpty()
        if (domOwner == parser.workId && domSource == expected.source) return true
        return expected.source in capturedUrls
    }

    internal fun isValidCandidate(site: MaterialSite, raw: String): Boolean {
        if (raw.length !in 12..16000 || !raw.startsWith("https://", ignoreCase = true)) return false
        val url = runCatching { URL(raw) }.getOrNull() ?: return false
        return MaterialSite.permitted(url, site.mediaDomains) && !MaterialSourceParser.isWatermarked(url)
    }
}
