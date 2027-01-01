// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL

/** Keep page order (including repeats), but collapse redundant hosts within a page. */
internal class MaterialAlbum(private val site: MaterialSite) {
    data class Page(val mirrors: List<String>, val isVideo: Boolean) {
        val url get() = mirrors.first()
    }
    private var expected = 0
    var pages: List<Page> = emptyList()
        private set
    val incomplete get() = pages.size < expected

    private fun JSONObject.list(vararg fields: String) =
        fields.firstNotNullOfOrNull { optJSONArray(it)?.takeIf { array -> array.length() > 0 } }

    private fun Any?.obj(): JSONObject? = when (this) {
        is JSONObject -> this
        is String -> if (length < 1_000_000) runCatching { JSONObject(this) }.getOrNull() else null
        else -> null
    }

    private fun page(vararg values: Any?, video: Boolean = false): Page {
        val urls = linkedSetOf<String>()
        fun add(value: Any?) {
            if (urls.size >= 8) return
            when (value) {
                is JSONArray -> repeat(minOf(16, value.length())) {
                    val entry = value.opt(it)
                    if (entry !is JSONArray) add(entry)
                }
                is JSONObject -> add(MaterialSourceParser.firstNonBlank(value, "url", "src", "urlDefault", "url_default"))
                is String -> {
                    if (value.length !in 1..16384) return
                    val link = if (value.startsWith("//")) "https:$value" else value.replaceFirst(Regex("^http:"), "https:")
                    val url = runCatching { URL(link) }.getOrNull() ?: return
                    if (MaterialSite.permitted(url, if (video) site.mediaDomains else site.imageDomains) &&
                        !MaterialSourceParser.isWatermarked(url)) urls.add(link)
                }
            }
        }
        values.forEach(::add)
        return Page(urls.toList(), video)
    }

    /** Different script blocks are separate snapshots. Never patch one partial carousel with another. */
    fun inspect(work: JSONObject, parent: JSONObject?) {
        if (pages.isNotEmpty()) return
        val batch = when (site) {
            MaterialSite.LOCAL -> return
            MaterialSite.DY -> {
                val images = work.list("images", "imageList") ?: work.optJSONObject("image_post_info")?.list("images")
                    ?: work.optJSONObject("imagePostInfo")?.list("images") ?: return
                count(work, "image_count", "imageCount")
                read(images) { item ->
                    val image = item as? JSONObject
                    fun variants(name: String) = image?.optJSONObject(name)?.list("url_list", "urlList")
                    page(variants("origin_image"), variants("originImage"), variants("display_image"),
                        variants("displayImage"), image?.list("url_list", "urlList"), item)
                }
            }
            MaterialSite.XHS -> {
                val kind = work.optString("type")
                if (kind.equals("video", true) || (!kind.equals("normal", true) &&
                        (work.optJSONObject("video")?.length() ?: 0) > 0)) return
                count(work, "image_count", "imageCount")
                val images = work.list("imageList", "image_list") ?: return
                read(images) { item ->
                    val image = item as? JSONObject
                    if (image?.optBoolean("livePhoto") == true) {
                        val s = image.optJSONObject("stream")
                        val urls = JSONArray()
                        for (codec in listOf("h264", "h265", "av1")) {
                            val list = s?.optJSONArray(codec) ?: continue
                            for (i in 0 until minOf(8, list.length())) {
                                val entry = list.optJSONObject(i) ?: continue
                                val master = MaterialSourceParser.firstNonBlank(entry, "masterUrl", "master_url", "url")
                                if (master.isNotBlank()) urls.put(master)
                                for (bk in listOf("backupUrls", "backup_urls", "backupUrl", "backup_url")) {
                                    when (val b = entry.opt(bk)) {
                                        is JSONArray -> for (j in 0 until minOf(4, b.length())) urls.put(b.optString(j))
                                        is String -> if (b.isNotBlank()) urls.put(b)
                                    }
                                }
                            }
                        }
                        if (urls.length() > 0) {
                            val livePage = page(urls, video = true)
                            if (livePage.mirrors.isNotEmpty()) return@read livePage
                        }
                    }
                    val list = image?.list("infoList", "info_list")
                    val full = list?.let { sizes ->
                        (0 until minOf(64, sizes.length())).mapNotNull { sizes.optJSONObject(it) }
                            .firstOrNull { MaterialSourceParser.firstNonBlank(it, "imageScene", "image_scene") == "WB_DFT" }
                    }
                    page(image?.opt("urlDefault"), image?.opt("url_default"), full, item, list,
                        image?.opt("urlPre"), image?.opt("url_pre"))
                }
            }
            MaterialSite.KS -> kuaishou(work, parent)
            MaterialSite.IG -> instagram(work)
        }
        expected = maxOf(expected, batch.size)
        if (batch.size == expected && batch.all { it.mirrors.isNotEmpty() }) pages = batch
    }

    private fun count(obj: JSONObject?, vararg names: String) {
        for (name in names) expected = maxOf(expected, obj?.optInt(name) ?: 0)
    }

    private fun read(items: JSONArray, transform: (Any?) -> Page): List<Page> {
        if (maxOf(expected, items.length()) > MaterialSourceParser.MAX_ALBUM_PAGES)
            throw MaterialReasonException("单条作品超过 100 页，未入库")
        return List(items.length()) { transform(items.opt(it)) }
    }

    private fun kuaishou(work: JSONObject, parent: JSONObject?): List<Page> {
        val ext = work.opt("ext_params").obj() ?: work.opt("extParams").obj()
        val raw = ext?.opt("atlas")?.takeUnless { it == JSONObject.NULL } ?: work.opt("atlas")
            ?: parent?.takeIf { it.optJSONObject("photo") === work }?.opt("atlas")
        val atlas = raw.obj()?.let { it.opt("atlasInfo").obj() ?: it } ?: work.opt("atlasInfo").obj()
        count(atlas, "count", "photoCount")
        val type = work.optString("photoType")
        val images = when {
            raw is JSONArray -> raw
            raw is String && raw.startsWith("[") && raw.length < 1_000_000 -> runCatching { JSONArray(raw) }.getOrNull()
            else -> atlas?.list("list", "images", "photoList", "atlas")
        } ?: if (type == "ATLAS") work.list("atlasList", "images", "photoList") else null
        if (images == null) {
            if (type == "ATLAS") expected = maxOf(expected, 1)
            return if (type == "SINGLE_PICTURE" || work.optBoolean("singlePicture"))
                listOf(page(work.opt("imageUrls"), work.opt("coverUrls"), work.opt("webpCoverUrls"))) else emptyList()
        }
        val servers = atlas?.list("cdn", "cdnList", "cdn_list") ?: ext?.list("cdn", "cdnList", "cdn_list")
        return read(images) { entry ->
            val item = entry as? JSONObject
            val path = item?.let { MaterialSourceParser.firstNonBlank(it, "path", "url", "src") } ?: entry as? String ?: ""
            val mirrors = JSONArray()
            if (servers != null && path.isNotBlank() && ':' !in path && !path.startsWith("//")) {
                repeat(minOf(8, servers.length())) { i ->
                    val host = servers.optJSONObject(i)?.let { MaterialSourceParser.firstNonBlank(it, "cdn", "host") }
                        ?: servers.optString(i)
                    if (host.matches(Regex("[a-zA-Z0-9.-]{1,120}"))) mirrors.put("https://$host/" + path.trimStart('/'))
                }
            }
            page(item?.list("urls", "urlList", "imageUrls", "cdnList", "cdn"), item?.optJSONObject("cdn"), path, mirrors)
        }
    }

    private fun instagram(work: JSONObject): List<Page> {
        val children = work.optJSONObject("edge_sidecar_to_children")
        count(work, "carousel_media_count")
        count(children, "count")
        val items = work.list("carousel_media") ?: children?.list("edges")
        val type = work.optString("__typename")
        if (items == null) {
            if (work.optInt("media_type") == 8 || type.endsWith("GraphSidecar")) {
                expected = maxOf(expected, 2)
                return emptyList()
            }
            if (work.optInt("media_type") == 1 || type.endsWith("GraphImage") ||
                work.has("is_video") && !work.optBoolean("is_video")) return listOf(instagramPage(work))
            return emptyList()
        }
        return read(items) { entry ->
            val child = entry as? JSONObject
            instagramPage(child?.optJSONObject("node") ?: child ?: JSONObject())
        }
    }

    private fun instagramPage(item: JSONObject): Page {
        val video = item.optInt("media_type") == 2 || item.optBoolean("is_video") ||
            item.optString("__typename").endsWith("GraphVideo") || item.list("video_versions") != null ||
            MaterialSourceParser.firstNonBlank(item, "video_url", "videoUrl").isNotBlank()
        val sizes = if (video) item.list("video_versions") else
            item.optJSONObject("image_versions2")?.list("candidates") ?: item.list("display_resources")
        val ranked = sizes?.let { list ->
            (0 until minOf(64, list.length())).mapNotNull { list.optJSONObject(it) }
                .sortedByDescending { it.optLong("width", it.optLong("config_width")) *
                    it.optLong("height", it.optLong("config_height")) }
        }.orEmpty()
        return if (video) page(JSONArray(ranked), item.opt("video_url"), item.opt("videoUrl"), video = true)
        else page(JSONArray(ranked), item.opt("display_url"), item.opt("thumbnail_src"))
    }

    fun linkedImage(data: JSONObject, workId: String) {
        if (site != MaterialSite.IG || expected > 0 || data.optString("@type") != "ImageObject") return
        val owner = data.optJSONObject("mainEntityOfPage")?.let { MaterialSourceParser.firstNonBlank(it, "@id", "url") }
            ?: MaterialSourceParser.firstNonBlank(data, "mainEntityOfPage", "url", "@id")
        val url = runCatching { URL(owner) }.getOrNull() ?: return
        if (!MaterialSite.permitted(url, site.pageDomains) || site.extractWorkId(url) != workId) return
        val image = page(data.opt("contentUrl"))
        if (image.mirrors.isNotEmpty()) pages = listOf(image)
    }
}
