// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import org.junit.Assert.*
import org.junit.Test

class CopyBookTest {
    private val first = CopyEntry("手写", "第一次夜跑", group = "夜跑")
    private val second = CopyEntry("AI", "第二次夜跑", "ai:1:0", group = "夜跑")
    private val original = CopyBook().create("夜跑").put(first).put(second)

    @Test fun legacyListMigratesWithoutDroppingHistoryOrTruncatingLaterCopies() {
        val book = CopyBook.decode("""[{"source":"AI","text":"初稿","ref":"ai:abc:0"}]""")
            .merge((1..350).map { CopyEntry("手写", "新稿 $it") }, false)
        assertEquals(351, book.rows.size)
        assertEquals("ai:abc:0", book.rows.last().ref)
        assertEquals(book, CopyBook.decode(book.encode()))
    }

    @Test fun deleteAndRestorePreserveEpisodeNumbersAndIgnoreHistoryRefresh() {
        val old = original.rows.last()
        val deleted = original.remove(old)
        assertFalse(deleted.encode().contains(old.text))
        val fresh = CopyBook.decode(deleted.encode()).merge(listOf(first), true)
        assertEquals(deleted, fresh)
        val next = fresh.put(first.copy(text = "第三次")).restore(old, 1)
        assertEquals(listOf(1, 2, 3), copyRows(next, emptyList(), "夜跑", "", "").map { it.episode })
        assertEquals(original, deleted.restore(old, 1))
    }

    @Test fun editedAiCopyKeepsItsGroupAndDoesNotReappearOnHistoryMerge() {
        val ai = original.rows.first()
        val renamed = original.put(ai.copy(text = "第二次改写"), ai)
        val refreshed = CopyBook.decode(renamed.encode()).merge(listOf(second), true)
        assertEquals(renamed, refreshed)
        assertEquals(2, refreshed.rows.first().episode)
        assertEquals("第二次改写", copyRows(refreshed, emptyList(), "夜跑", "AI 生成", "改写").single().text)
    }

    @Test fun movingToAnotherSeriesNeverReusesAnEpisode() {
        val current = original.rows.first()
        val next = original.create("旅行").put(current.copy(group = "旅行"), current)
        assertEquals(1, next.rows.first().episode)
        val moved = next.put(current, next.rows.first())
        assertEquals(3, moved.rows.first().episode)
        assertEquals(moved, CopyBook.decode(moved.encode()))
    }

    @Test fun hidingAndRestoringAnExternalCopyIsIndependentOfTheTimeline() {
        val clip = CopyEntry("文本", "剪辑文字")
        val rows = listOf(clip)
        val hidden = CopyBook.decode(original.remove(clip).encode())
        assertEquals(original.rows, copyRows(hidden, rows, "", "", ""))
        assertEquals(clip, copyRows(hidden, rows, "", "已隐藏", "").single())
        assertEquals(original, hidden.restore(clip, -1))
        assertThrows(IllegalArgumentException::class.java) { original.put(clip) }
    }

    @Test fun wrappedTimelineTitlesResolveToTheOriginalOnlyInTheCombinedList() {
        val plain = CopyEntry("导入", "傍晚的风刚刚好\n和朋友一起跑了三公里")
        val wrapped = CopyEntry("文本", "傍晚的风刚刚好\n和朋友一起跑了三公\n里")
        val book = CopyBook().put(plain)
        val rows = copyRows(book, listOf(wrapped), "", "", "")
        assertEquals(plain, rows.single())
        assertEquals(plain, timelineCopy(rows, wrapped.text))
        assertEquals(wrapped, copyRows(book, listOf(wrapped), "", "工程文本", "").single())
        val alternate = plain.copy(text = plain.text.replace("\n", ""))
        assertEquals(2, copyRows(book.put(alternate), listOf(wrapped), "", "", "").size)
    }

    @Test fun duplicateOrStaleEditsCannotOverwriteOtherEntries() {
        val current = original.rows.first()
        assertThrows(IllegalArgumentException::class.java) { original.put(first, current) }
        assertThrows(IllegalArgumentException::class.java) { original.remove(current).put(second, current) }
        assertThrows(IllegalArgumentException::class.java) { original.create("夜跑") }
    }

    @Test fun filteringCannotSelectAnotherManuscriptWithTheSameCharacters() {
        val one = CopyEntry("手写", "甲\n乙", group = "夜跑")
        val two = CopyEntry("手写", "甲乙", group = "旅行")
        val picker = CopyPickerState()
        picker.choose(one)
        assertNull(picker.selected(listOf(two)))
        assertNull(timelineCopy(listOf(one, two), "甲\n\n乙"))
        assertEquals(one, picker.selected(listOf(two, one)))
        val clip = CopyEntry("文本", one.text, "clip-id")
        assertNull(picker.selected(listOf(clip)))
        picker.choose(clip)
        assertNull(picker.selected(listOf(one)))
    }

    @Test fun hideAndRestoreAreScopedToOneSourceAndHandleLegacyTextKeys() {
        val clip = CopyEntry("文本", "同一句话", "clip1")
        val material = CopyEntry("素材", clip.text, "work1")
        val external = listOf(clip, material)
        val hidden = CopyBook.decode(original.remove(clip).encode())
        assertEquals(listOf(clip), copyRows(hidden, external, "", "已隐藏", ""))
        assertEquals(listOf(material), copyRows(hidden, external, "", "素材", ""))
        val legacy = original.copy(hidden = setOf(clip.key))
        assertEquals(external, copyRows(legacy, external, "", "已隐藏", ""))
        assertEquals(hidden, legacy.restore(material, -1, external))
        assertEquals(original, hidden.restore(clip, -1, external))
    }

    @Test fun deletedDraftDoesNotReappearAsAWrappedClipOrOnAiRefresh() {
        val ai = original.rows.first()
        val clip = CopyEntry("文本", "第二次\n夜跑")
        val removed = original.remove(ai)
        val refreshed = CopyBook.decode(removed.encode()).merge(listOf(ai), history = true)
        assertEquals(removed.rows, copyRows(refreshed, listOf(clip), "", "", ""))
        assertEquals(clip, copyRows(refreshed, listOf(clip), "", "工程文本", "").single())
        val stored = refreshed.put(ai.copy(group = ""))
        assertEquals(ai.text, stored.rows.first().text)
        assertTrue(stored.excluded.isEmpty())
    }

    @Test fun newAiInstructionsAreNotSilentlyLostOrSavedAsCopy() {
        val hub = WritingState()
        hub.open(CopyEntry("手写", ""), true)
        hub.instruction = "写三段夜跑日记"
        hub.back()
        assertTrue(hub.promptEdited)
        assertTrue(hub.confirmDiscard)
        assertEquals(WritingPage.Generate, hub.page)
        assertEquals("", hub.current().text)
        assertEquals("写三段夜跑日记", hub.instruction)
    }
}
