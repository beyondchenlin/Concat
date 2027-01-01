// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.engine.AssistantBridge
import app.concat.editor.material.checkDesktopFonts
import app.concat.editor.material.DesktopFontUnavailable
import app.concat.editor.quickcut.CopyFileParser
import app.concat.editor.quickcut.CopyImportResult
import app.concat.editor.settings.MobileLocale
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PosterTest {
    @Test fun desktopHandoffAcceptsAllSharedFontsAndRejectsUnknownFiles() {
        val fonts = org.json.JSONArray()
        val doc = JSONObject().put("fonts", fonts)
        for (face in app.concat.editor.quickcut.TextFace.entries.filter { it.file.isNotEmpty() }) {
            fonts.put(JSONObject().put("family", face.family))
        }
        assertEquals(19, fonts.length())
        app.concat.editor.material.checkDesktopFonts(doc)
        fonts.put(JSONObject().put("family", "Not a bundled font"))
        assertThrows(app.concat.editor.material.DesktopFontUnavailable::class.java) {
            app.concat.editor.material.checkDesktopFonts(doc)
        }
    }

    @Test fun handoffRestoresLegacyTitlesAndValidatesEveryFontReference() {
        val doc = JSONObject("""{
            "fonts":[{"family":"Smiley Sans","path":"old"},{"family":"Smiley Sans","path":"new"}],
            "items":{"c1":{"content":{"title":{"font_family":"BK Heavy"}}}},
            "lanes":{"t2":{"captions":{"title":{"font_family":"Ma Shan Zheng"}}}}
        }""")
        fun desc(id: String) = JSONObject().put("kind", "font").put("refId", id)
            .put("builtinFontFamily", "Smiley Sans")
        val expected = listOf("Smiley Sans", "BK Heavy", "Ma Shan Zheng")
        assertEquals(expected, checkDesktopFonts(doc))
        assertEquals(expected, checkDesktopFonts(doc, listOf(desc("old"), desc("new"))))
        for (rows in listOf(
            listOf(desc("new")),
            listOf(desc("old"), desc("old"), desc("new")),
            listOf(desc("old"), desc("new").put("builtinFontFamily", "BK Heavy")),
            listOf(desc("old"), desc("new").put("kind", "media"))
        )) {
            assertThrows(DesktopFontUnavailable::class.java) { checkDesktopFonts(doc, rows) }
        }
    }

    @Test fun rewriteBackRestoresManualDraftAndDoesNotDismissDuringSave() {
        val hub = WritingState()
        hub.open(CopyEntry("手写", ""))
        hub.body = "新写的多行\n文案"
        hub.rewrite()
        assertTrue(hub.rewriting)
        hub.versions()
        hub.back()
        assertEquals(WritingPage.Generate, hub.page)
        hub.back()
        assertEquals(WritingPage.Edit, hub.page)
        assertEquals("新写的多行\n文案", hub.body)
        hub.saving = true
        hub.back()
        assertFalse(hub.confirmDiscard)
        hub.saving = false
        hub.back()
        assertTrue(hub.confirmDiscard)
        assertTrue(hub.edited)
    }

    @Test fun copiedProjectMayReuseScriptVersionNumbersForNewContent() {
        val old = CopyEntry("版本 1", "母版", "v:1")
        val fresh = old.copy(text = "新工程稿件")
        assertEquals(listOf(fresh, old), CopyBook(listOf(old)).merge(listOf(fresh), true).rows)
    }
    @Test fun singleTxtKeepsTheEntireCopyAndOriginalNumbering() {
        val body = "1、跑了6.01公里\r\n\r\n2、一起出发"
        for (bytes in listOf(("\uFEFF" + body).toByteArray(), body.toByteArray(charset("GBK")))) {
            val copy = CopyFileParser.read("晨跑.txt", bytes.inputStream(), single = true) as CopyImportResult.TextPack
            assertEquals(listOf(body.replace("\r\n", "\n")), copy.lines)
            assertEquals(2, (CopyFileParser.parseBytes("晨跑.txt", bytes) as CopyImportResult.TextPack).lines.size)
        }
        assertTrue(CopyFileParser.parseBytes("bad.txt", byteArrayOf(0, 1, 2), true) is CopyImportResult.BinaryRejected)
    }

    @Test fun wrapKeepsNumbersAndExplicitBreaks() {
        val copy = "今天跑了6.01公里\n\n继续加油！"
        assertEquals("今天跑了\n6.01公里\n\n继续加油！", posterWrap(copy) { _, a, b -> b - a <= 6 })
        assertEquals("跑\n🏃\n步", posterWrap("跑🏃步") { _, a, b -> b - a <= 1 })
        assertEquals("12\n34\n56", posterWrap("123456") { _, a, b -> b - a <= 2 })
    }

    @Test fun everyLookRoundTripsAsOneOrdinaryTextClip() {
        val view = ProjectView("Test", 1080, 1920, 30, 1, false, false, emptyList(), emptyList(), emptyList(), null)
        for (look in PosterLook.entries) {
            val size = posterSize(view.width, view.height, look)
            val draft = TextDraft(null, 1.0, "今天跑了\n6.01公里", size, look.ink, look.face.weight,
                look.attributes(size), duration = 7.0, offsetY = 0.09)
            val command = draft.command(view, { null })
            assertTrue(command.similar(draft.command(view, { null }, preview = true)))
            assertEquals("addTextClip", command.getString("op"))
            assertEquals(7.0, command.getDouble("duration"), 0.0)
            assertEquals(0.09, command.getDouble("offsetY"), 0.0)
            val original = command.getJSONObject("style")
            val clip = Clip("t", "lane", "", "", ClipKind.Text, 1.0, 7.0, 0.0, 1.0, 1.0, original)
            val edit = draft.copy(clipId = "t", content = "换句话", extras = JSONObject().put("lineHeight", 1.7))
                .command(view.copy(clips = listOf(clip)), { null })
            assertEquals("updateClip", edit.getString("op"))
            val patch = edit.getJSONObject("patch")
            assertEquals(1, patch.length())
            val text = patch.getJSONObject("text")
            assertEquals("换句话", text.getString("content"))
            assertEquals(1.7, text.getDouble("lineHeight"), 0.0)
            assertEquals(original.getDouble("strokeWidth"), text.getDouble("strokeWidth"), 0.0)
            for (key in listOf("strokeColor", "fontFamily", "background", "align"))
                assertEquals(original.get(key), text.get(key))
        }
    }

    @Test fun candidatesCanBeUsedIndependentlyWithoutReplacingTheSource() {
        val original = CopyEntry("导入", "原稿")
        val results = candidateCopies("123", "晨跑\n一公里\n$COPY_SEPARATOR\n晨跑日记\n$COPY_SEPARATOR\n新一天")
        assertEquals(3, results.size)
        assertEquals("晨跑\n一公里", results[0].text)
        val merged = CopyBook(listOf(original)).merge(results, true)
        assertEquals(results + original, merged.merge(results, true).rows)
        assertEquals(listOf("一篇"), candidateCopies("2", "一篇").map { it.text })
        assertEquals(130, CopyBook().merge((1..130).map { CopyEntry("手写", "$it") }, false).rows.size)
    }

    @Test fun rewriteProtectsUnsavedDraftAndRestoresOriginalOnFailure() {
        var dirty = true
        val edits = mutableListOf<String>()
        val bridge = Proxy.newProxyInstance(AssistantBridge::class.java.classLoader,
            arrayOf(AssistantBridge::class.java)) { _, method, args ->
            when (method.name) {
                "manuscript" -> JSONObject().put("text", "旧稿").put("dirty", dirty).put("saved", true).toString()
                "editManuscript" -> { edits.add(args[0] as String); "{}" }
                "saveManuscript" -> error("save failed")
                else -> error(method.name)
            }
        } as AssistantBridge
        assertEquals("script.unsaved", runCatching { preparePosterSource(bridge, "新稿") }.exceptionOrNull()?.message)
        dirty = false
        assertEquals(bridge.manuscript(), preparePosterSource(bridge, "旧稿"))
        assertTrue(edits.isEmpty())
        assertEquals("save failed", runCatching { preparePosterSource(bridge, "新稿") }.exceptionOrNull()?.message)
        assertEquals(listOf("新稿", "旧稿"), edits)
    }

    @Test fun rewriteUsesGrantedModelAndReturnsCandidatesWithoutEditingTimeline() = runBlocking {
        val calls = mutableListOf<String>()
        var manuscript = "旧稿"
        var generated = false
        val bridge = Proxy.newProxyInstance(AssistantBridge::class.java.classLoader,
            arrayOf(AssistantBridge::class.java)) { _, method, args ->
            val name = method.name.substringBefore('-')
            fun draft() = JSONObject().put("text", manuscript).put("saved", true).toString()
            when (name) {
                "connect" -> null
                "snapshot" -> JSONObject().put("sessionId", "local").put("phase", "ready").put("loaded", true)
                    .put("writingRevision", if (generated) "2" else "1")
                    .put("acceptedId", if (generated) "request" else "").toString()
                "models" -> """{"channels":[{"id":"test","model":"local","label":"local"}],"version":"7"}"""
                "manuscript" -> draft()
                "history" -> if (generated) """{"versions":[],"candidates":[{"id":"reply"}]}""" else """{"versions":[],"candidates":[]}"""
                "editManuscript" -> { calls += name; manuscript = args[0] as String; draft() }
                "saveManuscript" -> { calls += name; draft() }
                "generate" -> {
                    calls += name
                    assertEquals(listOf(posterInstruction("短一点"), true, "test", 7L), args.toList())
                    generated = true
                    "request"
                }
                "candidateText" -> "第一稿\n$COPY_SEPARATOR\n第二稿"
                else -> error(name)
            }
        } as AssistantBridge
        val model = AssistantPanelModel(bridge, "test", MobileLocale("zh", emptyMap(), emptyMap(), emptyMap()), this) {
            fail("Writing must not edit the timeline")
        }
        suspend fun settle() = withTimeout(5000L) { while (model.busy) yield() }
        model.connect()
        model.openWriting()
        settle()
        val intent = requireNotNull(model.prepareSend(false, true, posterInstruction("短一点"), true))
            .copy(posterSource = "选中的稿子")
        model.send(intent)
        settle()
        assertTrue(calls.isEmpty())
        model.send(intent, authorize = true)
        settle()
        assertEquals(listOf("editManuscript", "saveManuscript", "generate"), calls)
        assertEquals("选中的稿子", model.text)
        val id = model.history.getJSONArray("candidates").getJSONObject(0).getString("id")
        assertEquals(listOf("第一稿", "第二稿"), candidateCopies(id, bridge.candidateText(id)).map { it.text })
    }
}
