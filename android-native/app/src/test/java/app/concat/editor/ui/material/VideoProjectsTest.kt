// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.PlatformSession
import java.net.URL

class VideoProjectsTest {
    @Test fun loginModesAndSessionHintsAreSiteSpecific() {
        val mobile = "Mozilla/5.0 (Linux; Android 14; sdk; wv) AppleWebKit/537.36 Version/4.0 Chrome/124.0.0.0 Mobile Safari/537.36"
        assertEquals(mobile, browserAgent(mobile, false))
        assertEquals("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36",
            browserAgent(mobile, true))
        for (site in MaterialSite.entries.filterNot { it == MaterialSite.LOCAL }) {
            assertTrue(MaterialSite.permitted(URL(site.loginPage), site.loginDomains))
            assertTrue(MaterialSite.permitted(URL(site.homePage), site.loginDomains))
        }
        assertNotEquals(MaterialSite.KS.loginOrigin, MaterialSite.KS.loginPage)
        assertFalse(PlatformSession.hasSessionCookie(MaterialSite.XHS, "a1=visitor"))
        assertFalse(PlatformSession.hasSessionCookie(MaterialSite.IG, "ds_user_id=1; sessionid="))
        assertTrue(PlatformSession.hasSessionCookie(MaterialSite.IG, "other=1; sessionid=test"))
    }
    private fun rows(n: Int) = JSONObject().put("shots", JSONArray().apply {
        repeat(n) { put(JSONObject().put("start", it * 101).put("end", (it + 1) * 101)) }
    })

    @Test fun fullSplitRequiresContiguousRanges() {
        assertEquals(1023, rows(1023).selectedShots().size)
        for (bad in listOf(rows(0), rows(1024), rows(3).apply {
            getJSONArray("shots").getJSONObject(1).put("start", 102)
        })) assertThrows(IllegalArgumentException::class.java) { bad.selectedShots() }
    }

    @Test fun preservePickOrderAndSourceRanges() {
        val selected = rows(24).selectedShots(listOf(23, 0, 4))
        val cmds = shotBatch(selected, "media", "track", 1.5).getJSONArray("commands")
        assertEquals(3, cmds.length())
        assertEquals(2.323, cmds.getJSONObject(0).getDouble("sourceStart"), 1e-8)
        assertEquals(0.0, cmds.getJSONObject(1).getDouble("sourceStart"), 1e-8)
        assertEquals(1.702, cmds.getJSONObject(2).getDouble("start"), 1e-8)
    }

    @Test fun pickedTailStopsAtVideoEndEvenWhenReordered() {
        val picks = listOf(Shot(3000, 89722), Shot(0, 3000)).map { it.fitSource(89.7, 30.0) }
        val commands = shotBatch(picks, "m", "v").getJSONArray("commands")
        assertEquals(89.7, commands.getJSONObject(0).getDouble("sourceEnd"), 0.0)
        assertEquals(86.7, commands.getJSONObject(1).getDouble("start"), 0.0)
        assertEquals(339233L, Shot(0, 339362).fitSource(339.233333, 30.0).end)
        assertThrows(IllegalArgumentException::class.java) { Shot(0, 89722).fitSource(88.0, 30.0) }
        assertThrows(IllegalArgumentException::class.java) { Shot(89695, 89722).fitSource(89.7, 30.0) }
    }

    @Test fun noAccumulatedDrift() {
        val commands = shotBatch(rows(1000).selectedShots(), "m", "v").getJSONArray("commands")
        repeat(1000) {
            val row = commands.getJSONObject(it)
            assertEquals(row.getDouble("sourceStart"), row.getDouble("start"), 0.0)
        }
    }

    @Test fun automaticSplitsNeverWriteRoundedSourceEnd() {
        val cuts = listOf(Shot(0, 3000), Shot(3000, 85000), Shot(85000, 89722))
        for (full in listOf(89.7216, 89.7224)) {
            val commands = splitBatch(cuts, "original", full, 30.0).getJSONArray("commands")
            assertEquals(2, commands.length())
            listOf(85.0, 3.0).forEachIndexed { index, expected ->
                val row = commands.getJSONObject(index)
                assertEquals("splitClips", row.getString("op"))
                assertEquals(expected, row.getDouble("time"), 0.0)
                assertFalse(row.has("sourceEnd"))
            }
        }
        assertThrows(IllegalArgumentException::class.java) { splitBatch(cuts, "original", 88.0, 30.0) }
        assertEquals(0, splitBatch(listOf(Shot(0,89722)), "original", 89.7216, 30.0)
            .getJSONArray("commands").length())
    }
}
