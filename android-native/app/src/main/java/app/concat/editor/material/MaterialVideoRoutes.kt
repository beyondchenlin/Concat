// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.net.URLDecoder

internal fun URL.parameters(name: String): List<String> =
    query.orEmpty().splitToSequence('&').mapNotNull { part ->
        try {
            if (URLDecoder.decode(part.substringBefore('='), "UTF-8") == name)
                URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
            else null
        } catch (_: IllegalArgumentException) { null }
    }.toList()

/** One bounded set per verified work. The request hint is never used as the saved resolution. */
internal class MaterialVideoRoutes(private val site: MaterialSite) {
    data class Candidate(
        val url: String,
        val kind: String,
        val width: Int,
        val height: Int,
        val bitrate: Int,
        val hint: Int,
        val referer: String,
    ) {
        val pixels = width.toLong() * height
        val requested = if (URL(url).host.equals(PLAY_HOST, true))
            quality(URL(url).parameters("ratio").singleOrNull().orEmpty()) else 0
        val grade = minOf(width, height).takeIf { it > 0 } ?: requested.takeIf { it > 0 } ?: hint
    }

    private val entries = linkedMapOf<String, Candidate>()
    private val bySize = compareByDescending<Candidate> { it.pixels }.thenByDescending { it.bitrate }
    private val priority = when (site) {
        MaterialSite.DY -> compareByDescending<Candidate> { it.grade }.then(bySize)
        MaterialSite.XHS -> compareByDescending<Candidate> { it.kind == "xhs_origin" }.then(bySize)
        else -> bySize
    }
    val hasVideo get() = entries.isNotEmpty()

    fun add(candidate: Candidate) {
        val old = entries[candidate.url]
        if (old != null && priority.compare(old, candidate) <= 0) return
        if (old == null && entries.size >= 96) {
            if (site != MaterialSite.DY) return
            // Keep one plain playback URL even when a page advertises many codec variants.
            val direct = entries.values.filter { it.kind == "direct" }
            val reserved = direct.singleOrNull()?.takeIf { candidate.kind != "direct" }
            val last = entries.values.filterNot { it === reserved }.maxWith(priority)
            if ((candidate.kind != "direct" || direct.isNotEmpty()) && priority.compare(candidate, last) >= 0) return
            entries.remove(last.url)
        }
        entries[candidate.url] = candidate
    }

    fun merge(other: MaterialVideoRoutes) = other.entries.values.forEach(::add)

    fun ranked(standard: Boolean = false): List<Candidate> {
        // For portrait videos the short edge is the p grade. Keep unknown renditions as fallbacks.
        val order = if (!standard) priority else compareBy<Candidate> {
            when (it.grade) {
                0 -> Int.MAX_VALUE
                in 1..720 -> 720 - it.grade
                else -> it.grade
            }
        }.then(priority)
        val sorted = entries.values.sortedWith(order)
        if (site == MaterialSite.KS) {
            val selected = sorted.take(4).toMutableList()
            // Multiple CDN mirrors of one grade must not displace every lower grade.
            val grades = sorted.filter { it.grade > 0 }.distinctBy { it.grade }.take(4)
            for (candidate in grades) {
                if (selected.any { it.grade == candidate.grade }) continue
                val replace = selected.indexOfLast { item -> selected.count { it.grade == item.grade } > 1 }
                if (replace >= 0) selected[replace] = candidate
            }
            selected.sortWith(order)
            sorted.firstOrNull { it.kind == "direct" && it !in selected }?.let(selected::add)
            return selected
        }
        if (standard || site != MaterialSite.DY || sorted.firstOrNull()?.kind == "player") return sorted
        // Only use a playback identifier supplied by a verified work, never its public work ID.
        val playback = sorted.mapNotNull { candidate ->
            val url = URL(candidate.url)
            if (url.host != PLAY_HOST || url.path.trimEnd('/') != "/aweme/v1/play") return@mapNotNull null
            val id = url.parameters("video_id").singleOrNull()?.takeIf { VIDEO_ID.matches(it) }
                ?: return@mapNotNull null
            Triple(candidate, url, id)
        }
        val (source, _, id) = playback.firstOrNull() ?: return sorted
        val used = playback.filter { (_, url, videoId) ->
            id == videoId && url.parameters("ratio").singleOrNull().equals("1080p", true)
        }.flatMap { it.second.parameters("line") }
        val alternatives = (listOf("0", "1") - used.toSet()).map { line ->
            Candidate("https://$PLAY_HOST/aweme/v1/play/?video_id=$id&ratio=1080p&line=$line",
                "line_$line", 0, 0, 0, 0, source.referer)
        }
        return (sorted + alternatives).sortedWith(priority)
    }

    companion object {
        private const val PLAY_HOST = "aweme.snssdk.com"
        private val VIDEO_ID = Regex("[A-Za-z0-9_-]{8,128}")
        private val QUALITY = Regex("""(?i)(?<!\d)(2160|1440|1080|960|720|576|540|480|360|270|240)p(?![a-z0-9])""")
        private val DISTRIBUTORS = listOf("pkoplink.com", "ctydoh.cn", "jspcdn.cn", "sjxydc.com")
        private val EDGE_HOST = Regex("""(?i)(?:[a-z0-9][a-z0-9-]{0,62}\.){2,4}[a-z]{2,8}""")
        private val EDGE_AUTHORITY = Regex("""(?i)[a-z0-9.-]+(:443)?""")

        fun quality(label: String) = QUALITY.find(label)?.groupValues?.get(1)?.toInt() ?: 0

        // These hosts can only serve the final response to a VOD redirect, never an input URL.
        fun delegatedVideo(from: URL, status: Int, to: URL): Boolean =
            status == 302 && from.host.endsWith(".douyinvod.com", true) &&
                MaterialSite.permitted(to, DISTRIBUTORS) && EDGE_HOST.matches(to.host) &&
                EDGE_AUTHORITY.matches(to.authority)

        fun temporary(status: Int) = status in setOf(408, 500, 502, 503, 504, 404, 410)
    }
}

internal data class Rendition(val width: Int = 0, val height: Int = 0, val rate: Int = 0, val hint: Int = 0) {
    fun nested(obj: JSONObject): Rendition {
        val w = obj.optInt("width", obj.optInt("Width"))
        val h = obj.optInt("height", obj.optInt("Height"))
        val rate = listOf("bit_rate", "bitRate", "Bitrate", "BitRate", "bitrate", "avgBitrate", "videoBitrate")
            .firstNotNullOfOrNull { obj.optInt(it).takeIf { n -> n > 0 } } ?: rate
        val hint = listOf("gear_name", "gearName", "GearName", "ratio", "url_key", "urlKey", "UrlKey")
            .firstNotNullOfOrNull { MaterialVideoRoutes.quality(obj.optString(it)).takeIf { n -> n > 0 } } ?: hint
        return if (w > 0 && h > 0) Rendition(w, h, rate, hint) else copy(rate = rate, hint = hint)
    }
}

/** Visit only playback fields within the matched work. Other URLs may be posters or recommendations. */
internal fun collectDouyinVideo(
    video: JSONObject,
    excluded: (JSONObject) -> Boolean,
    accept: (String, Rendition, String) -> Unit,
) {
    if (excluded(video)) return
    val links = listOf("url_list", "urlList", "UrlList", "src", "url", "masterUrl", "master_url")
    val play = listOf("play_addr", "playAddr", "PlayAddr")
    var remaining = 4096
    fun visit(value: Any?, parent: Rendition, kind: String, depth: Int) {
        if (value == null || depth > 6 || --remaining < 0) return
        when (value) {
            is String -> accept(value, parent, kind)
            is JSONArray -> repeat(minOf(value.length(), 96)) { visit(value.opt(it), parent, kind, depth + 1) }
            is JSONObject -> if (!excluded(value)) {
                val meta = parent.nested(value)
                for (key in links + play) visit(value.opt(key), meta, kind, depth + 1)
            }
        }
    }
    val direct = Rendition().nested(video).copy(width = 0, height = 0)
    for (name in play) visit(video.opt(name), direct, "direct", 0)
    for (name in listOf("bit_rate", "bitRateList", "bitrateInfo", "bitRate", "bit_rate_list",
            "play_addr_h264", "play_addr_bytevc1", "playAddrH264", "playAddrBytevc1")) {
        visit(video.opt(name), Rendition(), "variant", 0)
    }
}
