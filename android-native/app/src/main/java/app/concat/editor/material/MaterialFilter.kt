// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Structured filter & sort model aligned 1:1 with material-library-android 0.9.26 CatalogFilter,
 * with BK CUT's "已分离音频" quick scope placed at index 8 (Decision 2A).
 */
data class MaterialFilterState(
    val site: String = "", // "", "DY", "KS", "XHS", "IG"
    val quick: Int = 0, // index into QUICK_SCOPES
    val sort: Int = 0, // index into SORT_LABELS
    val asc: Boolean = false,
    val offline: Boolean = false,
    val creatorKey: String = "",
    // Visual FilterPanel fields
    val q: String = "",
    val include: String = "",
    val exclude: String = "",
    val sites: Set<String> = emptySet(), // labelZh: 抖音, 快手, 小红书, Ins
    val types: Set<String> = emptySet(), // 视频, 单图, 图集, 轮播, 未知
    val statuses: Set<String> = emptySet(), // STATUS_LABELS
    val aspects: Set<String> = emptySet(), // 横屏, 竖屏, 方形, 未知
    val flags: Map<Int, Boolean> = emptyMap(), // index in FLAG_LABELS -> true/false
    val author: String = "",
    val authorId: String = "",
    val category: String = "",
    val label: String = "",
    val tags: String = "",
    val recommendation: Set<String> = emptySet(), // 推荐, 不推荐, 未标记
    val fileBatch: String = "",
    val batch: String = "",
    val keyword: String = "",
    val order: String = "",
    val plan: String = "",
    val task: String = "",
    val sourceAt: String = "",
    val added: String = "",
    val published: String = "",
    val time: String = "",
    val metrics: Map<String, String> = emptyMap(), // METRIC_KEYS -> "min~max" or "?"
) {
    val isTrash: Boolean get() = quick == QUICK_TRASH
    val isAudioScope: Boolean get() = quick == QUICK_AUDIO

    val restricted: Boolean
        get() = isTrash || q.isNotBlank() || include.isNotBlank() || exclude.isNotBlank() || offline

    val searchesSpeech: Boolean
        get() = q.isNotBlank() || include.isNotBlank() || exclude.isNotBlank()

    fun activeFilterCount(): Int {
        var n = 0
        if (q.isNotBlank()) n++
        if (include.isNotBlank()) n++
        if (exclude.isNotBlank()) n++
        if (sites.isNotEmpty()) n++
        if (types.isNotEmpty()) n++
        if (statuses.isNotEmpty()) n++
        if (aspects.isNotEmpty()) n++
        n += flags.size
        if (author.isNotBlank()) n++
        if (authorId.isNotBlank()) n++
        if (category.isNotBlank()) n++
        if (label.isNotBlank()) n++
        if (tags.isNotBlank()) n++
        if (recommendation.isNotEmpty()) n++
        if (fileBatch.isNotBlank()) n++
        if (batch.isNotBlank()) n++
        if (keyword.isNotBlank()) n++
        if (order.isNotBlank()) n++
        if (plan.isNotBlank()) n++
        if (task.isNotBlank()) n++
        if (sourceAt.isNotBlank()) n++
        if (added.isNotBlank()) n++
        if (published.isNotBlank()) n++
        if (time.isNotBlank()) n++
        n += metrics.values.count { it.isNotBlank() }
        if (creatorKey.isNotBlank()) n++
        return n
    }

    fun isValid(): Boolean {
        for (raw in metrics.values) {
            val r = raw.trim()
            if (r.isEmpty() || r == "?") continue
            if (!METRIC_RANGE_RE.matches(r)) return false
            val parts = r.split("~")
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                val a = parts[0].toDoubleOrNull() ?: return false
                val b = parts[1].toDoubleOrNull() ?: return false
                if (a > b) return false
            }
        }
        for (raw in listOf(sourceAt, added, published, time)) {
            val r = raw.trim()
            if (r.isEmpty()) continue
            val parts = r.split("~")
            if (parts.size > 2) return false
            val start = runCatching { LocalDate.parse(parts.first()) }.getOrNull() ?: return false
            val end = runCatching { LocalDate.parse(parts.last()) }.getOrNull() ?: return false
            if (start.isAfter(end)) return false
        }
        return true
    }

    internal fun apply(
        allWorks: List<MaterialItem>,
        trash: List<MaterialItem>,
        jobsByKey: Map<String, DownloadJob>,
        speechMatchedKeys: Set<String> = emptySet(),
        speechExcludedKeys: Set<String> = emptySet(),
    ): List<MaterialItem> {
        val base = if (isTrash) trash else allWorks
        return base.filter { matches(it, jobsByKey[it.key], speechMatchedKeys, speechExcludedKeys) }
            .sortedWith { a, b -> compare(a, b) }
    }

    internal fun matches(
        item: MaterialItem,
        job: DownloadJob?,
        speechMatchedKeys: Set<String> = emptySet(),
        speechExcludedKeys: Set<String> = emptySet(),
    ): Boolean {
        if (creatorKey.isNotBlank() && item.creatorKey != creatorKey) return false
        if (site.isNotBlank() && item.site.code != site) return false
        if (sites.isNotEmpty() && item.site.labelZh !in sites &&
            !(item.site == MaterialSite.IG && "Instagram" in sites)) return false

        val mediaType = item.row.optString("mediaType").ifBlank {
            when {
                item.isAlbum && item.pageCount > 1 -> "图集"
                item.isAlbum -> "单图"
                item.downloaded -> "视频"
                else -> "未知"
            }
        }
        if (types.isNotEmpty() && mediaType !in types) return false

        val quickOk = when (quick) {
            1 -> flagValue(item, 0) // 有视频
            2 -> flagValue(item, 2) // 有封面
            3 -> item.isAlbum || mediaType in setOf("单图", "图集", "轮播", "图文", "图片") // 图文
            4 -> flagValue(item, 6) // 仅信息
            5 -> statusValue(item, job, 1) // 待下载
            6 -> statusValue(item, job, 6) // 已清理
            7 -> flagValue(item, 7) // 本地收藏
            QUICK_AUDIO -> flagValue(item, 5) // 已分离音频 (Decision 2A)
            QUICK_DELETED -> !item.downloaded && item.isClearedMedia
            else -> true // 全部 / 回收站
        }
        if (!quickOk) return false

        for ((idx, expected) in flags) {
            if (flagValue(item, idx) != expected) return false
        }

        if (statuses.isNotEmpty()) {
            val matched = STATUS_LABELS.indices.any { i ->
                STATUS_LABELS[i] in statuses && statusValue(item, job, i)
            }
            if (!matched) return false
        }

        if (aspects.isNotEmpty()) {
            val aspect = when {
                item.width <= 0 || item.height <= 0 -> "未知"
                item.width == item.height -> "方形"
                item.width > item.height -> "横屏"
                else -> "竖屏"
            }
            if (aspect !in aspects) return false
        }

        for ((field, rawRange) in metrics) {
            val range = rawRange.trim()
            if (range.isEmpty()) continue
            val v = metricValue(item, field)
            if (range == "?") {
                if (v >= 0) return false
                continue
            }
            val parts = range.split("~")
            if (v < 0) return false
            val lo = parts.getOrNull(0)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            val hi = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            if (lo != null && v < lo) return false
            if (hi != null && v > hi) return false
        }

        val dateFilters = listOf("added" to added, "time" to time, "published" to published)
        for ((field, rawRange) in dateFilters) {
            val range = rawRange.trim()
            if (range.isEmpty()) continue
            val ts = dateMillis(item, field)
            if (ts <= 0L) return false
            val day = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            val parts = range.split("~")
            if (day < parts.first() || day > parts.last()) return false
        }

        val fieldPairs = listOf(
            author to (item.row.optString("author") + " " + item.personal.optString("author")),
            authorId to (item.row.optString("authorId") + " " + item.personal.optString("authorId")),
            category to (item.row.optString("category") + " " + item.personal.optString("category")),
            label to (item.row.optString("label") + " " + item.personal.optString("label")),
            tags to (item.row.optString("tags") + " " + item.personal.optString("tags")),
        )
        for ((term, target) in fieldPairs) {
            if (term.isNotBlank() && !containsAllWords(target.lowercase(Locale.ROOT), term)) return false
        }

        val sources = Origins.read(item.personal)
        val hasSourceScope = recommendation.isNotEmpty() || fileBatch.isNotBlank() || sourceAt.isNotBlank() ||
            batch.isNotBlank() || keyword.isNotBlank() || order.isNotBlank() || task.isNotBlank() || plan.isNotBlank()
        val hay = StringBuilder()
        for (k in listOf("title", "description", "author", "authorId", "id", "tags", "url", "shareLink")) {
            hay.append(' ').append(item.row.optString(k))
        }
        hay.append(' ').append(item.studyDraft)
        for (k in listOf("category", "label", "note")) {
            hay.append(' ').append(item.personal.optString(k))
        }

        var sourceMatched = false
        for (src in sources) {
            if (!acceptsSource(src)) continue
            sourceMatched = true
            for (k in listOf("batch", "keyword", "order", "task", "plan")) {
                hay.append(' ').append(src.optString(k))
            }
        }
        if (hasSourceScope && !sourceMatched) return false

        val required = "$q $include".trim()
        val excluded = exclude.trim()
        if (required.isEmpty() && excluded.isEmpty()) return true

        val text = hay.toString().lowercase(Locale.ROOT)
        val links = (item.row.optString("url") + " " + item.profileUrl).lowercase(Locale.ROOT)
        if (excluded.isNotEmpty()) {
            if (!matchSearchTerms(text, links, excluded, include = false)) return false
            if (item.key in speechExcludedKeys) return false
        }
        if (required.isEmpty()) return true
        if (matchSearchTerms(text, links, required, include = true)) return true
        return item.key in speechMatchedKeys
    }

    private fun acceptsSource(src: org.json.JSONObject): Boolean {
        if (recommendation.isNotEmpty()) {
            val rec = when (src.optString("recommended")) {
                "true" -> "推荐"
                "false" -> "不推荐"
                else -> "未标记"
            }
            if (rec !in recommendation) return false
        }
        if (fileBatch.isNotBlank() && src.optString("file") != fileBatch) return false
        if (sourceAt.isNotBlank()) {
            val day = parseSourceDay(src) ?: return false
            val parts = sourceAt.trim().split("~")
            if (day < parts.first() || day > parts.last()) return false
        }
        if (batch.isNotBlank() && !src.optString("batch").equals(batch.trim(), ignoreCase = true)) return false
        val checks = listOf(keyword to "keyword", order to "order", task to "task", plan to "plan")
        for ((term, key) in checks) {
            if (term.isNotBlank() && !containsAllWords(src.optString(key).lowercase(Locale.ROOT), term)) return false
        }
        return true
    }

    private fun compare(a: MaterialItem, b: MaterialItem): Int {
        val x = sortValue(a, sort)
        val y = sortValue(b, sort)
        if ((x < 0) != (y < 0)) return if (x < 0) 1 else -1
        val cmp = if (asc) x.compareTo(y) else y.compareTo(x)
        return if (cmp != 0) cmp else a.key.compareTo(b.key)
    }

    companion object {
        const val QUICK_AUDIO = 8
        const val QUICK_TRASH = 9
        const val QUICK_DELETED = 10

        val QUICK_SCOPES = listOf(
            "全部", "有视频", "有封面", "图文", "仅信息",
            "待下载", "已清理", "本地收藏", "已分离音频", "回收站", "已删除",
        )

        val SORT_LABELS = listOf(
            "最近收录", "下载时间", "发布时间", "点赞", "收藏",
            "评论", "播放", "文件大小", "本机占用", "时长", "上次查看",
        )

        val TYPE_LABELS = listOf("视频", "单图", "图集", "轮播", "未知")
        val ASPECT_LABELS = listOf("横屏", "竖屏", "方形", "未知")
        val SITE_LABELS = listOf("抖音", "快手", "小红书", "Ins")
        val RECOMMENDATION_LABELS = listOf("推荐", "不推荐", "未标记")

        val FLAG_LABELS = listOf(
            "有视频", "完整图集", "有封面", "独立封面", "预览", "公共音频",
            "仅信息", "本地收藏", "有笔记", "曾查看", "已删原片", "已删封面",
        )

        val STATUS_LABELS = listOf(
            "从未下载", "待下载", "下载中", "暂停", "失败", "已下载",
            "已清理", "异常缺失", "升级后待确认", "排队中", "资料失败", "待登录或验证", "无独立预览",
        )

        val METRIC_KEYS = listOf(
            "likes", "views", "comments", "favorites", "shares", "followers",
            "duration", "width", "height", "fps", "bytes", "_bytes", "resolution",
        )

        val METRIC_NAMES = listOf(
            "点赞", "播放", "评论", "收藏", "分享", "粉丝",
            "时长（秒）", "宽", "高", "帧率", "文件大小（字节）", "本机占用（字节）", "分辨率（短边）",
        )

        private val METRIC_RANGE_RE = Regex("(?:[0-9]+(?:\\.[0-9]+)?(?:~(?:[0-9]+(?:\\.[0-9]+)?)?)?|~[0-9]+(?:\\.[0-9]+)?)")

        private fun containsAllWords(text: String, terms: String): Boolean =
            terms.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).all { w -> w.isEmpty() || w in text }

        private fun matchSearchTerms(text: String, links: String, terms: String, include: Boolean): Boolean {
            val linkParts by lazy { links.split(Regex("[^\\p{L}\\p{N}_-]+")) }
            for (word in terms.lowercase(Locale.ROOT).split(Regex("\\s+"))) {
                if (word.isEmpty()) continue
                var hit = word in text
                if (!hit && word in links) {
                    hit = word.any { it in "/.=" } || word in linkParts
                }
                if (hit != include) return false
            }
            return true
        }

        private fun parseSourceDay(src: org.json.JSONObject): String? {
            val raw = src.opt("at") ?: src.opt("sourceAt") ?: return null
            if (raw == org.json.JSONObject.NULL) return null
            val num = when (raw) {
                is Number -> raw.toLong()
                else -> raw.toString().trim().toLongOrNull()
            }
            if (num != null && num > 0L) {
                val ms = if (num < 100_000_000_000L) num * 1000L else num
                return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            }
            val text = raw.toString().trim()
            if (text.length >= 10 && text[4] == '-' && text[7] == '-') {
                val prefix = text.substring(0, 10)
                if (runCatching { LocalDate.parse(prefix) }.isSuccess) return prefix
            }
            return null
        }

        fun dateMillis(item: MaterialItem, field: String): Long {
            val v = when (field) {
                "added" -> {
                    val a = item.personal.optLong("added", -1L).takeIf { it > 0L }
                    val t = item.row.optLong("time", -1L).takeIf { it > 0L }
                    val o = item.row.optLong("observed", -1L).takeIf { it > 0L }
                    a ?: t ?: o ?: -1L
                }
                "viewed" -> item.personal.optLong("viewed", -1L).takeIf { it > 0L } ?: -1L
                else -> item.row.optLong(field, -1L).takeIf { it > 0L } ?: -1L
            }
            return if (v in 1L..99_999_999_999L) v * 1000L else v
        }

        fun metricValue(item: MaterialItem, field: String): Double = when (field) {
            "resolution" -> if (item.width > 0 && item.height > 0) minOf(item.width, item.height).toDouble() else -1.0
            "duration" -> if (item.row.has("duration")) item.row.optDouble("duration", -1000.0) / 1000.0 else -1.0
            "fps" -> item.row.optDouble("fps", -1.0)
            "bytes" -> item.row.optLong("bytes", -1L).toDouble()
            "_bytes" -> item.space().toDouble()
            else -> MaterialItem.parseCount(item.row, field).toDouble()
        }

        fun sortValue(item: MaterialItem, sort: Int): Double = when (sort) {
            0 -> dateMillis(item, "added").toDouble()
            1 -> dateMillis(item, "time").toDouble()
            2 -> dateMillis(item, "published").toDouble()
            3 -> metricValue(item, "likes")
            4 -> metricValue(item, "favorites")
            5 -> metricValue(item, "comments")
            6 -> metricValue(item, "views")
            7 -> metricValue(item, "bytes")
            8 -> metricValue(item, "_bytes")
            9 -> metricValue(item, "duration")
            10 -> dateMillis(item, "viewed").toDouble()
            else -> dateMillis(item, "added").toDouble()
        }

        fun flagValue(item: MaterialItem, i: Int): Boolean = when (i) {
            0 -> item.downloaded && !item.isAlbum
            1 -> item.downloaded && item.isAlbum
            2 -> item.hasPreview
            3 -> item.coverFile?.isFile == true
            4 -> item.thumbFile?.isFile == true
            5 -> item.audioLocalPath.isNotEmpty() && File(item.audioLocalPath).isFile
            6 -> !item.downloaded && !item.hasPreview && item.space() == 0L
            7 -> item.favorite
            8 -> item.studyDraft.isNotBlank() || item.personal.optString("note").isNotBlank()
            9 -> item.personal.has("viewed")
            10 -> item.isClearedMedia
            else -> item.isClearedCover
        }

        internal fun statusValue(item: MaterialItem, job: DownloadJob?, i: Int): Boolean = when (i) {
            0 -> !item.downloaded && !item.isClearedMedia && !item.hasDeclaredMedia
            1 -> !item.downloaded && item.site != MaterialSite.LOCAL && !item.isClearedMedia && !item.isOffline
            2 -> job?.phase == DownloadPhase.RUNNING
            3 -> job?.phase == DownloadPhase.PAUSED || job?.phase == DownloadPhase.INTERRUPTED
            4 -> job?.phase == DownloadPhase.FAILED || (job == null && item.personal.optString("failure").isNotBlank())
            5 -> item.downloaded
            6 -> item.isClearedMedia || item.isClearedCover
            7 -> item.isMissingOriginal
            8 -> item.personal.has("review") || job?.ready != null
            9 -> job?.phase == DownloadPhase.QUEUED
            10 -> item.personal.optString("previewStatus") == "失败"
            11, 12 -> item.personal.optString("previewStatus") == STATUS_LABELS[i]
            else -> false
        }
    }
}
