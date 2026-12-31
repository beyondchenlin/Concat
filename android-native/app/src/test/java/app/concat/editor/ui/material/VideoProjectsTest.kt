// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoProjectsTest {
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

    @Test fun noAccumulatedDrift() {
        val commands = shotBatch(rows(1000).selectedShots(), "m", "v").getJSONArray("commands")
        repeat(1000) {
            val row = commands.getJSONObject(it)
            assertEquals(row.getDouble("sourceStart"), row.getDouble("start"), 0.0)
        }
    }
}
