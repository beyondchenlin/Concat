// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MaterialFilterTest {
    private fun item(
        key: String,
        site: MaterialSite = MaterialSite.DY,
        title: String = "测试作品",
        author: String = "作者A",
        downloaded: Boolean = true,
        favorite: Boolean = false,
        likes: Long = 100L,
        durationMs: Long = 15_000L,
        personal: JSONObject = JSONObject(),
        extra: JSONObject.() -> Unit = {},
    ): MaterialItem {
        val row = JSONObject()
            .put("title", title)
            .put("author", author)
            .put("site", site.labelZh)
            .put("likes", likes)
            .put("duration", durationMs)
            .apply(extra)
        return MaterialItem(
            key = key,
            site = site,
            workId = key.substringAfter('-'),
            row = row,
            localFile = null,
            albumFiles = emptyList(),
            thumbFile = null,
            coverFile = null,
            avatarFile = null,
            downloaded = downloaded,
            favorite = favorite,
            studyDraft = "",
            personal = personal,
        )
    }

    @Test
    fun `quick scopes and platform filter match 0_9_26 plus audio scope`() {
        val a = item("DY-1", MaterialSite.DY, downloaded = true, favorite = true, likes = 500)
        val b = item("KS-2", MaterialSite.KS, downloaded = false, likes = 200)
        val c = item("XHS-3", MaterialSite.XHS, downloaded = false, personal = JSONObject().put("noMedia", "1"))
        val trashItem = item("DY-9", MaterialSite.DY, downloaded = false, personal = JSONObject().put("trashed", 1700000000000L))

        val all = listOf(a, b, c)
        val trash = listOf(trashItem)

        // All
        assertEquals(3, MaterialFilterState().apply(all, trash, emptyMap()).size)
        // Platform DY
        assertEquals(listOf("DY-1"), MaterialFilterState(site = "DY").apply(all, trash, emptyMap()).map { it.key })
        // Quick: 待下载 (index 5) excludes cleared media
        assertEquals(listOf("KS-2"), MaterialFilterState(quick = 5).apply(all, trash, emptyMap()).map { it.key })
        // Quick: 已清理 (index 6)
        assertEquals(listOf("XHS-3"), MaterialFilterState(quick = 6).apply(all, trash, emptyMap()).map { it.key })
        val onlyCover = item("DY-4", downloaded = true, personal = JSONObject().put("noCover", "1"))
        assertEquals(listOf("XHS-3"), MaterialFilterState(quick = MaterialFilterState.QUICK_DELETED)
            .apply(all + onlyCover, trash, emptyMap()).map { it.key })
        // Quick: 本地收藏 (index 7)
        assertEquals(listOf("DY-1"), MaterialFilterState(quick = 7).apply(all, trash, emptyMap()).map { it.key })
        // Quick: 回收站 (index 9)
        assertEquals(listOf("DY-9"), MaterialFilterState(quick = MaterialFilterState.QUICK_TRASH).apply(all, trash, emptyMap()).map { it.key })
    }

    @Test
    fun `metrics and date range validation works`() {
        assertTrue(MaterialFilterState(metrics = mapOf("likes" to "100~500")).isValid())
        assertTrue(MaterialFilterState(metrics = mapOf("likes" to "?")).isValid())
        assertFalse(MaterialFilterState(metrics = mapOf("likes" to "500~100")).isValid())
        assertTrue(MaterialFilterState(added = "2026-01-01~2026-12-31").isValid())
        assertFalse(MaterialFilterState(added = "2026-12-31~2026-01-01").isValid())
    }

    @Test
    fun `statusBadge simplifies 0_9_26 labels`() {
        val cleared = item("DY-10", downloaded = false, personal = JSONObject().put("noMedia", "1"))
        assertEquals("已删除" to "原片已删除", cleared.statusBadge(null))

        val failed = item("DY-11", downloaded = false, personal = JSONObject().put("failure", "网络错误"))
        assertEquals("失败" to "下载失败", failed.statusBadge(null))

        val review = item("DY-12", downloaded = false, personal = JSONObject().put("review", "1"))
        assertEquals("待确认" to "升级后待确认", review.statusBadge(null))

        val missing = item("DY-13", downloaded = false) { put("file", "missing.mp4") }
        assertEquals("异常" to "文件缺失或不完整", missing.statusBadge(null))

        val runningJob = DownloadJob("00000000-0000-0000-0000-000000000001", "g", DownloadKind.SINGLE, "DY-14", "", DownloadPhase.RUNNING, 42)
        assertEquals("42%" to "下载中 42%", item("DY-14", downloaded = false).statusBadge(runningJob))
    }

    @Test
    fun `audio quick scope matches existing audio file`() {
        val temp = File.createTempFile("material-audio-", ".m4a")
        temp.writeBytes(byteArrayOf(1, 2, 3))
        try {
            val withAudio = item("DY-20", downloaded = true) { put("audioPath", temp.absolutePath) }
            val plain = item("DY-21", downloaded = true)
            val res = MaterialFilterState(quick = MaterialFilterState.QUICK_AUDIO).apply(listOf(withAudio, plain), emptyList(), emptyMap())
            assertEquals(listOf("DY-20"), res.map { it.key })
        } finally {
            temp.delete()
        }
    }

    @Test
    fun `parseCount handles Chinese and compact metric strings`() {
        assertEquals(12_000L, MaterialItem.parseCount(JSONObject().put("likes", "1.2万"), "likes"))
        assertEquals(10_000L, MaterialItem.parseCount(JSONObject().put("likes", "10k"), "likes"))
        assertEquals(25_000L, MaterialItem.parseCount(JSONObject().put("likes", "2.5w"), "likes"))
        assertEquals(100L, MaterialItem.parseCount(JSONObject().put("likes", "100+"), "likes"))
        assertEquals(1_234L, MaterialItem.parseCount(JSONObject().put("likes", "1,234"), "likes"))
        assertEquals(-1L, MaterialItem.parseCount(JSONObject().put("likes", ""), "likes"))
    }

    @Test
    fun `speech matched and excluded keys combine accurately with text filters`() {
        val a = item("DY-30", title = "镜头演示")
        val b = item("DY-31", title = "镜头演示")
        val all = listOf(a, b)

        // Matched via speech even when title lacks the keyword
        val inc = MaterialFilterState(q = "口播关键词").apply(
            all, emptyList(), emptyMap(),
            speechMatchedKeys = setOf("DY-30"),
        )
        assertEquals(listOf("DY-30"), inc.map { it.key })

        // Excluded via speechExcludedKeys removes hit
        val exc = MaterialFilterState(q = "镜头", exclude = "禁用词").apply(
            all, emptyList(), emptyMap(),
            speechExcludedKeys = setOf("DY-31"),
        )
        assertEquals(listOf("DY-30"), exc.map { it.key })
    }

    @Test
    fun `incomplete album reports missing badge and status 7 instead of never downloaded`() {
        val brokenAlbum = item("XHS-40", MaterialSite.XHS, downloaded = false) {
            put("mediaType", "图集")
            put("album", org.json.JSONArray().put("p1.jpg").put("p2.jpg"))
        }
        assertEquals("异常" to "文件缺失或不完整", brokenAlbum.statusBadge(null))
        val status7 = MaterialFilterState(statuses = setOf(MaterialFilterState.STATUS_LABELS[7]))
            .apply(listOf(brokenAlbum), emptyList(), emptyMap())
        assertEquals(listOf("XHS-40"), status7.map { it.key })
        val status0 = MaterialFilterState(statuses = setOf(MaterialFilterState.STATUS_LABELS[0]))
            .apply(listOf(brokenAlbum), emptyList(), emptyMap())
        assertTrue(status0.isEmpty())
    }

    @Test
    fun `author category tags check raw fields without matching placeholder`() {
        val noAuthor = item("DY-50", author = "")
        val byAuthor = MaterialFilterState(author = "未识别").apply(listOf(noAuthor), emptyList(), emptyMap())
        assertTrue(byAuthor.isEmpty())

        val tagged = item("DY-51", personal = JSONObject().put("category", "美食").put("label", "爆款")) {
            put("tags", "#探店")
        }
        assertEquals(listOf("DY-51"), MaterialFilterState(category = "美食").apply(listOf(tagged), emptyList(), emptyMap()).map { it.key })
        assertEquals(listOf("DY-51"), MaterialFilterState(label = "爆款").apply(listOf(tagged), emptyList(), emptyMap()).map { it.key })
        assertEquals(listOf("DY-51"), MaterialFilterState(tags = "探店").apply(listOf(tagged), emptyList(), emptyMap()).map { it.key })
    }

    @Test
    fun `sourceAt supports 10-digit epoch seconds and ISO date strings`() {
        val srcSec = org.json.JSONArray().put(JSONObject().put("at", 1735689600L)).toString() // 2025-01-01 UTC
        val srcIso = org.json.JSONArray().put(JSONObject().put("sourceAt", "2025-01-02")).toString()
        val byEpochSec = item("DY-60", personal = JSONObject().put("origins", srcSec))
        val byIso = item("DY-61", personal = JSONObject().put("origins", srcIso))
        val res = MaterialFilterState(sourceAt = "2025-01-01~2025-01-03").apply(listOf(byEpochSec, byIso), emptyList(), emptyMap())
        assertEquals(setOf("DY-60", "DY-61"), res.map { it.key }.toSet())
    }
}
