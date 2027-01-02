// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaterialProfileScanTest {
    private val home = "https://www.douyin.com/user/test-owner"
    private val scan = MaterialProfileScan(MaterialSourceParser("$home?token=private"))
    private fun page(vararg links: String): JSONObject {
        val cards = JSONArray()
        for (link in links) cards.put(JSONObject().put("link", link).put("title", "  示例  ").put("views", "3万"))
        return JSONObject().put("url", home).put("items", cards).put("author", "小李")
    }

    @Test fun scansFiftyAtATimeWithoutSkippingTheRemainingVisibleCards() {
        val all = page(*(0..54).map { "https://www.douyin.com/video/${7300000000000000000L + it}" }.toTypedArray())
        val first = scan.read(all)
        assertEquals(50, first.added.size)
        assertNotNull(first.stop)
        scan.begin()
        val last = scan.read(all)
        assertEquals(5, last.added.size)
        assertEquals(55, last.added.last().row.getInt("rank"))
        assertNull(last.stop)
    }

    @Test fun profileAndModalLinksMustKeepOwnerAndDeduplicateByWork() {
        val id = "7312345678901234567"
        val result = scan.read(page("$home?modal_id=$id", "https://www.douyin.com/video/$id?token=private",
            "https://www.kuaishou.com/photo/abcde", home))
        val chosen = result.added.single()
        assertEquals("DY-$id", chosen.key)
        assertEquals(home, chosen.row.getString("profile"))
        assertEquals("小李", chosen.row.getString("author"))
        assertEquals("示例", chosen.title)
        assertFalse(chosen.row.toString().contains("private"))
        assertFalse(scan.sameProfile("$home?modal_id=$id"))
        assertFalse(scan.sameProfile("https://www.douyin.com/user/other"))
        assertFalse(scan.sameProfile("https://www.kuaishou.com/user/test-owner"))
    }

    @Test fun kuaishouKeepsShareInMemoryAndSavesOnlyTheCreatorPage() {
        val share = "https://c.kuaishou.com/fw/user/3xtestowner?shareToken=private"
        val clean = "https://www.kuaishou.com/profile/3xtestowner"
        val mobile = MaterialProfileScan(MaterialSourceParser(share))
        assertTrue(mobile.mobileShare)
        assertEquals(share, mobile.entryUrl(false))
        assertEquals(clean, mobile.entryUrl(true))
        assertTrue(mobile.sameProfile(clean))
        assertFalse(mobile.sameProfile("$clean-other"))
        val link = "https://v.m.chenzhongtech.com/fw/photo/3xtest123"
        val card = mobile.read(page(link).put("url", share)).added.single()
        assertEquals(link, card.url)
        assertEquals(clean, card.row.getString("profile"))
        assertFalse(card.row.toString().contains("private"))
        val partial = page(link).put("url", share).put("reported", 24)
        repeat(2) { assertNull(mobile.read(partial).stop) }
        assertTrue(mobile.read(partial).stop!!.contains("24"))
        val live = MaterialProfileScan(MaterialSourceParser("https://live.kuaishou.com/profile/3xtestowner"))
        assertEquals(clean, live.entryUrl(true))
    }

    @Test fun partialPreviewKeepsOnlyPublicCardsAndStops() {
        val data = page("https://www.douyin.com/video/7312345678901234567").put("gate",2)
        val result = scan.read(data)
        assertEquals(1,result.added.size)
        assertTrue(result.stop!!.contains("停止翻页"))
        scan.begin()
        assertTrue(scan.read(data).added.isEmpty())
        assertTrue(scan.read(data.put("gate",1)).added.isEmpty())
    }

    @Test fun gateOrProfileChangeStopsBeforeImportAndIdleIsBounded() {
        val data = page("https://www.douyin.com/video/7312345678901234567")
        assertTrue(scan.read(data.put("url", "$home-other")).added.isEmpty())
        assertTrue(scan.read(data.put("url", home).put("gate", 1)).added.isEmpty())
        assertEquals(1, scan.read(data.put("gate", 0)).added.size)
        repeat(5) { assertNull(scan.read(data).stop) }
        assertNotNull(scan.read(data).stop)
    }
}
