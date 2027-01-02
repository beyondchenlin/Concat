// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONObject

/** Accept only public work cards from the profile the user opened. */
internal class MaterialProfileScan(private val home: MaterialSourceParser) {
    val batch = java.util.UUID.randomUUID().toString()
    data class Card(val key: String, val url: String, val title: String, val row: JSONObject, val batch: String = java.util.UUID.randomUUID().toString())
    data class Step(val added: List<Card>, val stop: String?)
    private val keys = hashSetOf<String>()
    private var idle = 0
    private var limit = 50
    private val owner = home.page.path.trimEnd('/').substringAfterLast('/')
    private val desktopProfile = if (home.site == MaterialSite.KS) home.site.profileUrl(owner) else ""
    val mobileShare = home.site == MaterialSite.KS && home.page.path.startsWith("/fw/user/") &&
        home.page.host.equals("c.kuaishou.com", ignoreCase = true) && !home.page.query.isNullOrBlank()

    fun entryUrl(desktop: Boolean): String {
        if (desktopProfile.isEmpty()) return home.page.toString()
        if (desktop) return desktopProfile
        return if (mobileShare) home.page.toString() else "https://c.kuaishou.com/fw/user/$owner"
    }

    fun begin() {
        idle = 0
        limit = keys.size + 50
    }

    fun sameProfile(url: String?): Boolean {
        if (!home.isProfile || url == null) return false
        val current = runCatching { MaterialSourceParser(url) }.getOrNull() ?: return false
        return current.site == home.site && current.isProfile &&
            current.page.path.trimEnd('/').substringAfterLast('/') == owner
    }

    fun read(data: JSONObject): Step {
        if (!sameProfile(data.optString("url"))) return Step(emptyList(), "主页已变化，请重新打开")
        // A partial public preview can contain cards. A challenge or private page cannot.
        val gate = data.optInt("gate")
        if (gate != 0 && gate != 2) return Step(emptyList(), "平台要求登录或验证，已暂停")
        val items = data.optJSONArray("items") ?: return Step(emptyList(), "无法读取主页")
        val added = arrayListOf<Card>()
        for (index in 0 until items.length()) {
            if (keys.size >= limit) break
            val card = items.optJSONObject(index) ?: continue
            val source = runCatching { MaterialSourceParser(card.optString("link")) }.getOrNull() ?: continue
            if (source.site != home.site || source.workKey.isBlank() || !keys.add(source.workKey)) continue
            val title = card.optString("title").trim().replace(Regex("\\s+"), " ").take(350)
            val link = source.publicDownloadLink()
            val row = JSONObject().put("site", home.site.labelZh).put("id", source.workId)
                .put("url", link).put("title", title).put("rank", keys.size)
                .put("author", data.optString("author").take(100))
                .put("profile", desktopProfile.ifEmpty { "https://${home.page.host}${home.page.path}" })
                .put("followers", data.optString("followers").take(32))
                .put("views", card.optString("views").take(32)).put("likes", card.optString("likes").take(32))
            if (link.contains("/note/")) row.put("mediaType", "图集")
            // The original page may carry a short-lived signature; keep it in memory only.
            added.add(Card(source.workKey, source.page.toString(), title.ifEmpty { source.workKey }, row, batch))
        }
        idle = if (added.isEmpty()) idle + 1 else 0
        val stop = when {
            gate == 2 -> "仅显示公开作品，已停止翻页"
            keys.size >= limit -> "本批已收录 50 条候选"
            mobileShare && keys.isNotEmpty() && data.optInt("reported") > keys.size &&
                (idle >= 3 || data.optBoolean("end")) -> "主页共 ${data.optInt("reported")} 条，网页可读"
            data.optBoolean("end") -> "已到页尾"
            home.site == MaterialSite.KS && idle >= 3 && keys.isEmpty() ->
                if (data.optBoolean("login")) "未发现作品，请点账号确认登录" else "未发现作品，请切换版本或重新分享主页"
            idle >= 6 -> if (keys.isEmpty()) "未发现公开作品" else "连续 6 次没有新增，已暂停"
            else -> null
        }
        return Step(added, stop)
    }
}
