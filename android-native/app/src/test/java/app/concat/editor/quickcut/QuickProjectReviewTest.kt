// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.quickcut

import app.concat.editor.ui.editor.ReplacementMedia
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QuickProjectReviewTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun aBadRowCannotDropTheRestOrDuplicateLazyListKeys() {
        val rows = readQuickEntries("""[
            {"path":"/a","name":"甲","fav":true},null,"broken",{},{"path":null},
            {"path":"/b","name":"乙","pin":true,"rateNum":30000,"rateDen":1001},
            {"path":"/a","name":"duplicate"}
        ]""")
        assertEquals(listOf("/b", "/a"), rows.map { it.project.path })
        assertTrue(rows[0].pinned)
        assertTrue(rows[1].favorite)
        assertEquals(1001L, rows[0].project.rateDen)
    }

    @Test fun aDirectoryAloneIsNotAProject() {
        val root = folder.newFolder()
        assertFalse(hasProjectManifest(root))
        listOf("concat.json", "wolfcut.json").forEach { name ->
            val manifest = File(root, name)
            manifest.writeText("{}")
            assertTrue(hasProjectManifest(root))
            manifest.delete()
        }
    }

    @Test fun replacingSurvivesLibraryDeletionAndRedownload() {
        val store = folder.newFolder()
        val input = folder.newFile("配音.m4a")
        input.writeText("original audio")
        val saved = ReplacementMedia.store(input, store)
        assertEquals(input.name, saved.name)
        assertEquals(saved, ReplacementMedia.store(input, store))
        input.writeText("modified audio")
        val second = ReplacementMedia.store(input, store)
        assertNotEquals(saved, second)
        assertTrue(input.delete())
        assertEquals("original audio", saved.readText())
        assertEquals("modified audio", second.readText())
        assertFalse(store.walk().any { it.extension == "part" })
    }

    @Test fun punctuationRunsStayTogetherAtTheBoundary() {
        val result = TextLayoutFormatter.wrapPreventLineStartPunctuation("晴日漫游！？下一站", 8)
        assertEquals("晴日漫游！？\n下一站", result)
    }

    @Test fun autoWrapAlsoRespectsTheMeasuredCanvasWidth() {
        val text = "ReviewTestMoreTextToWrap\n晴日漫游！？下一站"
        val wrapped = TextLayoutFormatter.format(text, TextWrapMode.AUTO) { line, start, end ->
            line.substring(start, end).length <= 4
        }
        assertEquals("Revi\newTe\nstMo\nreTe\nxtTo\nWrap\n晴日漫游！？\n下一站", wrapped)
        assertEquals(text, TextLayoutFormatter.format(text, TextWrapMode.MANUAL) { _, _, _ -> false })
    }

    @Test fun wrappingNeverSplitsASupplementaryCharacter() {
        val result = TextLayoutFormatter.wrapPreventLineStartPunctuation("晴日漫🌈下一站", 8)
        assertFalse(result.contains("\uD83C\n\uDF08"))
        assertEquals("晴日漫🌈\n下一站", result)
    }

    @Test fun punctuationModePreservesExplicitParagraphs() {
        val result = TextLayoutFormatter.format("晴日漫游。\n出发", TextWrapMode.PUNCTUATION)
        assertEquals("晴日漫游。\n出发", result)
    }

    @Test fun unusableInputsCannotReplaceClips() {
        val store = folder.newFolder()
        assertTrue(runCatching { ReplacementMedia.store(folder.newFile(), store) }.isFailure)
        assertTrue(store.listFiles().orEmpty().isEmpty())
        assertFalse(ReplacementMedia.accepts("video", true))
        assertFalse(ReplacementMedia.accepts("audio", false))
        assertFalse(ReplacementMedia.accepts("unknown", false))
        assertTrue(ReplacementMedia.accepts("image", false))
        assertTrue(ReplacementMedia.accepts("video", false))
        assertTrue(ReplacementMedia.accepts("audio", true))
    }
}
