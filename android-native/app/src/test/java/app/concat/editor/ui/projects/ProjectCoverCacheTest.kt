// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectCoverCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val cache = ProjectCoverCache<String>(2)

    @Test fun switchingTabsReusesTheSameDecodedImageUntilTheFileChanges() {
        val file = folder.newFile().apply { writeText("one") }
        val image = cache.load("A", file) { file.readText() }
        assertSame(image, cache.peek("A"))
        assertSame(image, cache.load("A", file) { error("decoded twice") })
        file.writeText("two")
        assertTrue(file.setLastModified(file.lastModified() + 5000))
        assertEquals("two", cache.load("A", file) { file.readText() })
        assertTrue(file.delete())
        assertNull(cache.load("A", file) { error("missing cover") })
        assertNull(cache.peek("A"))
    }

    @Test fun refreshingWhileWritingDoesNotCacheAPartialFrame() {
        val file = folder.newFile().apply { writeText("old") }
        cache.load("A", file) { "old" }
        file.writeText("part")
        assertEquals("old", cache.load("A", file) { file.writeText("finished"); null })
        assertEquals("finished", cache.load("A", file) { file.readText() })
    }

    @Test fun boundedCacheNeverSharesFramesAcrossProjects() {
        val file = folder.newFile()
        cache.load("A", file) { "a" }
        cache.load("B", file) { "b" }
        assertEquals("a", cache.peek("A"))
        cache.load("C", file) { "c" }
        assertNull(cache.peek("B"))
        assertEquals("a", cache.peek("A"))
        assertEquals("c", cache.peek("C"))
    }
}
