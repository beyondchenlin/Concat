package app.concat.editor.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipToolbarTest {
    @Test fun replacementMovesOnceAndEarlierToolsShiftByOne() {
        val original = listOf("split", "speed", "volume", "fade", "delete", "copy", "fx", "replace", "slot")
        for (width in listOf(275f, 315f, 366f, 435f, 1024f)) {
            val columns = clipToolColumns(width).coerceAtMost(original.size)
            val row = placeReplacement(original, "replace", columns)
            assertEquals("replace", row[columns - 2])
            assertEquals(original - "replace", row.filterNot { it == "replace" })
            assertEquals(original.size, row.size)
        }
        assertEquals(listOf("split", "speed", "volume", "fade", "replace", "delete", "copy"),
            placeReplacement(original, "replace", clipToolColumns(366f)).take(7))
    }
}
