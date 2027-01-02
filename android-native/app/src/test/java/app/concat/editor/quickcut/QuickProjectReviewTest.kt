// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.quickcut

import app.concat.editor.ui.editor.ReplacementMedia
import app.concat.editor.ui.quickcut.QuickCutDraft
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QuickProjectReviewTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun returningFromMaterialsKeepsManualTypographyOnlyInTheCurrentDraft() {
        val draft = QuickCutDraft()
        val preset = TransparentTextPreset.ART_FRAME
        val state = draft.styleState(preset.id)
        assertEquals(preset, state.value.preset)
        val edited = state.value.copy(offsetX = 0.12, offsetY = -0.1, fontSize = 0.111)
        state.value = edited
        assertEquals(edited, draft.styleState(preset.id).value)
        assertEquals(QuickCutStyleConfig().withPreset(preset), QuickCutDraft().styleState(preset.id).value)
    }

    @Test fun managedFontRepairsCorruptCopiesWithoutReopeningEveryPreview() {
        val target = folder.newFile("quick-v1-smiley.otf")
        val fonts = ManagedFonts()
        var opens = 0
        fun prepare() = fonts.prepare(target) { opens++; "valid".byteInputStream() }
        target.writeText("wrong")
        prepare()
        assertEquals("valid", target.readText())
        val initial = opens
        prepare()
        assertEquals(initial, opens)
        target.writeText("bad")
        prepare()
        assertEquals("valid", target.readText())
        assertThrows(IllegalStateException::class.java) {
            fonts.prepare(folder.root) { "no".byteInputStream() }
        }
    }

    @Test fun templateProtectionFollowsStoredIdentityNotDisplayName() {
        val entries = readQuickEntries("""[
            {"path":"/user","name":"快剪一"},
            {"path":"/demo","name":"曾改过名","sampleId":"initialized","fav":true}
        ]""")
        assertFalse(entries[0].builtIn)
        assertTrue(entries[1].copy(pinned = true).builtIn)
        assertTrue(entries[1].favorite)
        assertEquals(entries, entries.withoutQuick("/demo"))
        assertEquals(listOf(entries[1]), entries.withoutQuick("/user"))
    }

    @Test fun aliasesAndRecentsEvictionDoNotBypassQuickProtection() {
        val root = folder.newFolder("protected")
        val info = app.concat.editor.api.ProjectInfo(root.path, "样片", 1080, 1920, 30, 1, 0)
        val entries = listOf(QuickEntry(info, sampleId = "initialized"))
        assertEquals(entries.single(), entries.findProject(File(root, "../protected/.").path))
        assertEquals(listOf(info), projectCards(emptyList(), entries))
        assertEquals(listOf(info), projectCards(listOf(info), entries))
        assertNull(entries.findProject(File(root.parentFile, "other").path))
    }

    @Test fun legacySamplesRequireMatchingMediaAndOriginalFolder() {
        val root = folder.newFolder("快剪二")
        val doc = File(root, "project.concat")
        fun matches(dir: File) = isLegacySample(dir, "快剪二", "晴日 · 七镜头", "shot-1.mp4")
        doc.writeText("/custom/shot-1.mp4")
        assertFalse(matches(root))
        doc.writeText("/app/files/quick-demo/shot-1.mp4")
        assertTrue(matches(root))
        val duplicate = folder.newFolder("快剪二 · 项目 1")
        doc.copyTo(File(duplicate, doc.name))
        assertFalse(matches(duplicate))
    }

    @Test fun copyNamesSkipExistingFoldersAndRenamedProjects() {
        val original = folder.newFolder("快剪一")
        folder.newFolder("快剪一 · 项目 1")
        val info = app.concat.editor.api.ProjectInfo(original.path, "快剪一", 1080, 1920, 30, 1, 0)
        assertEquals("快剪一 · 项目 3", quickCopyName(info, setOf("快剪一 · 项目 2")))
        assertEquals("快剪一 · 项目 2", quickCopyName(info.copy(name = "快剪一 · 项目 1"), emptySet()))
        assertEquals("甲-乙 · 项目 1", quickCopyName(info.copy(name = "甲/乙"), emptySet()))
    }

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
