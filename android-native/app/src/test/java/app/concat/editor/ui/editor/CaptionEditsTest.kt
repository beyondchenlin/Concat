// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track
import app.concat.editor.settings.SubtitleRules
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionEditsTest {
    private val first = Clip("a", "lane", "", "", ClipKind.Text, 0.0, 1.0, 0.0, 1.0, 1.0, JSONObject(), caption = true)
    private val title = first.copy(id = "title", caption = false)
    private val view = ProjectView("Demo", 720, 1280, 30, 1, false, false, emptyList(),
        listOf(Track("lane", true, false, JSONObject()), Track("other", true, false, JSONObject())),
        listOf(first, title, first.copy(id = "b"), first.copy(id = "c", trackId = "other")), null, "timeline")

    private val emptyRules = SubtitleRules.parse("")

    @Test fun semanticDecisionsCanOnlyMoveABoundedNumberOfExistingCharacters() {
        val left = "今天我们去看大熊"
        val right = "猫一起走进动物园"
        val whole = listOf(CaptionSegment(1.0, 3.0, left + right, originalText = left + right))
        val layout = listOf(LinePlan(listOf(left.length)))
        val line = captionBoundaries(whole, emptyRules, layout)
        fun adjust(shifts: List<Int>, cap: Int = 12) =
            applyBoundaryChoices(whole, line, shifts, cap, layout, emptyRules)
        val adjusted = adjust(listOf(1)).single()
        assertEquals(left + "猫\n" + right.drop(1), adjusted.text)
        assertEquals(whole.single().originalText, adjusted.originalText)
        assertEquals(whole, adjust(listOf(3)))
        assertEquals(whole, adjust(listOf(2), 9))
        assertEquals(whole, adjust(emptyList()))
        val pair = listOf(CaptionSegment(0.0, 1.0, left), CaptionSegment(1.0, 2.0, right))
        val pairLayout = List(2) { LinePlan() }
        val across = captionBoundaries(pair, emptyRules, pairLayout)
        assertEquals(line.single().copy(across = true), across.single())
        for (n in -2..2) {
            val result = applyBoundaryChoices(pair, across, listOf(n), 12, pairLayout, emptyRules)
            assertEquals(left.length + n, result.first().text.length)
            assertEquals(left + right, result.joinToString("") { it.text })
            assertEquals(pair.map { it.start to it.end }, result.map { it.start to it.end })
        }
        val rules = SubtitleRules.parse("大熊猫=🐼")
        assertEquals(pair, applyBoundaryChoices(pair, across, listOf(1), 12, pairLayout, rules))
    }

    @Test fun modelChecksDictionaryApprovedBreaksInBothDirections() {
        for ((left, right, move) in listOf(
            Triple("保护心血","管健康",1), Triple("促进干","细胞再生",2), Triple("提高人体免","疫力",-1),
            Triple("我们研究干","细胞移植技术",-1), Triple("保护心血","管健康很重要",1),
            Triple("每天补充维生","素能够帮助身体",1), Triple("他考上北京","大学之后很开心",2),
            Triple("一百块人民","币可以做什么",1), Triple("今天开始","坚持运动吧",0)
        )) {
            val cues = listOf(CaptionSegment(0.0, 1.0, left), CaptionSegment(1.1, 2.0, right))
            val layout = List(2) { LinePlan() }
            val plan = captionBoundaries(cues, emptyRules, layout)
            assertEquals(1, plan.size)
            assertEquals(left.takeLast(6), plan.single().left)
            assertEquals(right.take(6), plan.single().right)
            val result = applyBoundaryChoices(cues, plan, listOf(move), 12, layout, emptyRules)
            assertEquals(left.length + move, result[0].text.length)
            assertEquals(left + right, result.joinToString("") { it.text })
        }
    }

    @Test fun shortTechnicalTermsCanMoveWithoutLeavingAnOrphan() {
        fun checkSplit(words: String, at: Int, move: Int, expected: String) {
            val cues = listOf(CaptionSegment(0.0, 1.0, words))
            val layout = listOf(LinePlan(listOf(at)))
            val plans = captionBoundaries(cues, emptyRules, layout)
            val out = applyBoundaryChoices(cues, plans, listOf(move), 6, layout, emptyRules)
            assertEquals(expected, out.single().text)
        }
        checkSplit("保护心血管健康", 4, 1, "保护心血管\n健康")
        checkSplit("促进干细胞再生", 3, -1, "促进\n干细胞再生")
        checkSplit("提高人体免疫力", 4, 2, "提高人体免疫力")
    }

    @Test fun threeAndFourRowsUseAllOffsetsInTheOriginalString() {
        for (n in 3..4) {
            val str = listOf("今天开始保护心血","管健康我们研究干","细胞移植还有人民","币汇率今天有变化").take(n).joinToString("")
            val cues = listOf(CaptionSegment(0.0, 3.0, str))
            val layout = listOf(LinePlan((1 until n).map { it * 8 }))
            val plans = captionBoundaries(cues, emptyRules, layout)
            assertEquals(n-1, plans.size)
            val result = applyBoundaryChoices(cues, plans, listOf(1,-1,1).take(n-1), 10, layout, emptyRules)
            val rows = result.single().text.lines()
            assertEquals(n, rows.size)
            assertEquals(str, rows.joinToString(""))
            assertTrue(rows[0].endsWith("心血管"))
            assertTrue(rows[2].startsWith("干细胞"))
            if (n == 4) assertTrue(rows[2].endsWith("人民币"))
        }
    }

    @Test fun onlyUnprotectedNearbyWordsCanReachTheModel() {
        val left = "今天 我们去看大熊"
        val right = "猫一起走进动物园"
        val sentence = listOf(CaptionSegment(0.0, 2.0, left + right))
        val layout = listOf(LinePlan(listOf(left.length)))
        val plan = captionBoundaries(sentence, emptyRules, layout)
        assertEquals(Boundary(0, false, left.takeLast(6), right.take(6), left.length), plan.single())
        val adjusted = applyBoundaryChoices(sentence, plan, listOf(1), 12, layout, emptyRules)
        assertEquals(left + "猫\n" + right.drop(1), adjusted.single().text)
        assertTrue(captionBoundaries(sentence, SubtitleRules.parse("大熊猫=🐼"), layout).isEmpty())
        val exception = SubtitleRules.parse("大熊猫=大熊猫\n猫=🐱")
        assertEquals(left + right, exception.replace(left + right))
        assertTrue(captionBoundaries(sentence, exception, layout).isEmpty())
        assertEquals(plan, captionBoundaries(sentence, SubtitleRules.parse("大熊猫=大熊猫", false), layout))
        val a = CaptionSegment(0.0, 1.0, left)
        val b = CaptionSegment(1.05, 2.0, right)
        val pairLayout = List(2) { LinePlan() }
        for (unsafe in listOf(a.copy(originalText = left + "。"), a.copy(text = "6"),
            a.copy(text = "手动\n" + left), a.copy(end = 0.5), a.copy(end = 1.2))) {
            assertTrue(captionBoundaries(listOf(unsafe, b), emptyRules, pairLayout).isEmpty())
        }
        val reserved = listOf(LinePlan(reserved = true), LinePlan())
        assertTrue(captionBoundaries(listOf(a,b), emptyRules, reserved).isEmpty())
        // A number elsewhere in the same sentence must not skip the break.
        val amount = listOf(CaptionSegment(0.0, 2.0, "每天喝500毫升牛奶很健康"))
        val locked = listOf(LinePlan(listOf(8), setOf(6,7)))
        val plans = captionBoundaries(amount, emptyRules, locked)
        assertEquals("毫升", plans.single().left)
        assertEquals(amount, applyBoundaryChoices(amount, plans, listOf(-1), 10, locked, emptyRules))
    }

    @Test fun captionReviewDefaultsOnAndDetectsKeyChangesWithoutRestarting() = runBlocking {
        val options = CaptionsUi()
        assertTrue(options.semantic)
        val original = listOf(CaptionSegment(2.0, 4.0, "今天大家都在研究干细胞移植技术"))
        var configured = false
        var ready = 0
        val calls = mutableListOf<String>()
        val query: suspend (JSONObject) -> Any = { json ->
            val method = json.getString("method")
            calls.add(method)
            when (method) {
                "captions.modelReady" -> {
                    assertEquals(1, json.length())
                    configured
                }
                "captions.linePlan" -> JSONArray("[[[9],[],false]]")
                "captions.boundaries" -> {
                    assertEquals(2, json.length())
                    assertEquals("家都在研究干", json.getJSONArray("windows").getJSONArray(0).getString(0))
                    JSONArray("[-1]")
                }
                else -> throw AssertionError(method)
            }
        }
        suspend fun review(enabled: Boolean = options.semantic) =
            automaticCaptionReview(enabled, query, original, options.lineChars, { emptyRules }) { ready++ }

        assertEquals(original to null, review())
        assertEquals(listOf("captions.modelReady"), calls)
        assertEquals(0, ready)
        configured = true
        calls.clear()
        val adjusted = review()
        assertEquals(listOf("captions.modelReady", "captions.linePlan", "captions.boundaries"), calls)
        assertEquals(original.single().copy(text = "今天大家都在研究\n干细胞移植技术"), adjusted.first.single())
        assertEquals(1, ready)
        calls.clear()
        assertEquals(original to null, review(enabled = false))
        assertTrue(calls.isEmpty())
        configured = false
        assertEquals(original to null, review())
        assertEquals(listOf("captions.modelReady"), calls)
        assertEquals(1, ready)
    }

    @Test fun failedModelStepsSilentlyKeepTheLocalCaption() = runBlocking {
        val input = listOf(CaptionSegment(0.0, 1.0, "今天大家都在研究干细胞移植技术"))
        for (failure in listOf("vault", "plan", "timeout", "unauthorized", "bad-json", "invalid-shift", "no-breaks")) {
            var providerCalls = 0
            val query: suspend (JSONObject) -> Any = { json ->
                when (json.getString("method")) {
                    "captions.modelReady" -> if (failure == "vault") error("unavailable") else true
                    "captions.linePlan" -> when (failure) {
                        "plan" -> error("unavailable")
                        "no-breaks" -> JSONArray("[[[],[],false]]")
                        else -> JSONArray("[[[9],[],false]]")
                    }
                    "captions.boundaries" -> {
                        providerCalls++
                        when (failure) {
                            "timeout" -> throw java.net.SocketTimeoutException()
                            "unauthorized" -> error("401")
                            "bad-json" -> "not JSON"
                            else -> JSONArray("[3]")
                        }
                    }
                    else -> throw AssertionError()
                }
            }
            assertEquals(failure, input to null, automaticCaptionReview(true, query, input, 12, { emptyRules }))
            assertEquals(if (failure in listOf("vault", "plan", "no-breaks")) 0 else 1, providerCalls)
        }
    }

    @Test fun modelReviewBatchesOnlyShortWindowsAndRollsBackAnInvalidBatch() = runBlocking {
        val original = List(35) { index ->
            CaptionSegment(index * 2.0, index * 2.0 + 1, "今天大家都在研究干细胞移植技术",
                originalText = "今天大家都在研究干细胞移植技术。")
        }
        val batches = mutableListOf<Int>()
        var bad = false
        val request: suspend (JSONObject) -> Any = { json ->
            when (json.getString("method")) {
                "captions.linePlan" -> JSONArray().apply {
                    assertEquals(35, json.getJSONArray("cues").length())
                    repeat(35) { put(JSONArray().put(JSONArray().put(9)).put(JSONArray()).put(false)) }
                }
                "captions.boundaries" -> {
                    val windows = json.getJSONArray("windows")
                    assertEquals(2, json.length())
                    batches.add(windows.length())
                    JSONArray().apply {
                        for (i in 0 until windows.length()) {
                            val window = windows.getJSONArray(i)
                            assertEquals(2, window.length())
                            assertEquals("家都在研究干", window.getString(0))
                            assertEquals("细胞移植技术", window.getString(1))
                            put(if (bad && windows.length() < 32) 3 else -1)
                        }
                    }
                }
                else -> error("Unexpected request")
            }
        }
        val result = refineCaptionDraft(request, original, 12, emptyRules)
        assertEquals(listOf(32, 3), batches)
        assertTrue(result.first.all { it.text == "今天大家都在研究\n干细胞移植技术" })
        bad = true
        assertEquals(original, refineCaptionDraft(request, original, 12, emptyRules).first)
        val offline = refineCaptionDraft({ error("offline") }, original, 12, emptyRules)
        assertEquals(original, offline.first)
    }

    @Test fun literalSubtitleRulesHaveNoCascadeAndPreserveEverySpace() {
        val rules = app.concat.editor.settings.SubtitleRules.parse("干细胞=干某包\r\n干某包=   \n糖=🍬\n二型糖＝二型🍭\na b=x=y\n.*=字面")
        assertEquals(null, rules.error)
        assertEquals("干某包干某包   二型🍭🍬", rules.replace("干细胞干细胞干某包二型糖糖"))
        assertEquals("   ", rules.wire().getJSONArray(1).getString(1))
        assertEquals("a  b x=y 字面干细 胞", rules.replace("a  b a b .*干细 胞"))
        assertEquals("糖", app.concat.editor.settings.SubtitleRules.parse("糖=🍬", false).replace("糖"))
        for (bad in listOf("糖", "=糖", "糖=", "糖=1\n糖=2")) {
            assertFalse(app.concat.editor.settings.SubtitleRules.parse(bad).active)
        }
        val project = view.copy(clips = view.clips.map { it.copy(text = JSONObject().put("content", "干某包")) })
        val edits = project.replacementEdits("lane", null, rules)
        assertEquals(2, edits.size)
        assertEquals("   ", edits.first().getJSONObject("patch").getJSONObject("text").getString("content"))
        assertEquals(1, project.replacementEdits("lane", "a", rules).size)
        assertEquals("干某包", project.clip("a")!!.text!!.getString("content"))
    }

    @Test fun repeatedPreviewPreservesTheOriginalAndStylesBetweenMatches() {
        val rules = app.concat.editor.settings.SubtitleRules.parse("干细胞=🍬")
        val old = JSONObject("""{"content":"甲干细胞乙干细胞丙","runs":[{"start":4,"end":5,"italic":true}],
            "words":[{"from":4,"to":5,"start":0.5,"end":0.8}]}""")
        val original = old.toString()
        val project = view.copy(clips = listOf(first.copy(text = old)))
        repeat(2) {
            val text = project.replacementEdits("lane", "a", rules).single().getJSONObject("patch").getJSONObject("text")
            assertEquals(original, old.toString())
            assertEquals("甲🍬乙🍬丙", text.getString("content"))
            val run = text.getJSONArray("runs").getJSONObject(0)
            assertEquals(2 to 3, run.getInt("start") to run.getInt("end"))
            assertTrue(run.getBoolean("italic"))
            val word = text.getJSONArray("words").getJSONObject(0)
            assertEquals(2 to 3, word.getInt("from") to word.getInt("to"))
            assertEquals(0.5, word.getDouble("start"), 0.0)
        }
    }

    @Test fun cancelledCaptionJobCannotTriggerLateModelReview() {
        val reviewed = mutableListOf<String>()
        val tracker = app.concat.editor.api.JobTracker("captions") { reviewed.add(it.getString("job")) }
        fun done(id: String) = tracker.offer(JSONObject().put("event", "captions.done").put("job", id))
        tracker.expect()
        tracker.start("old")
        assertEquals("old", tracker.stopCaptionJob())
        done("old")
        tracker.expect()
        done("old")
        done("new")
        tracker.start("new")
        assertEquals(listOf("new"), reviewed)
    }

    @Test fun resizedReviewReflowsModelBreaksButPreservesManualOnes() {
        val ui = CaptionsUi(segments = listOf(CaptionSegment(0.0, 1.0, "模型\n换行"),
            CaptionSegment(1.0, 2.0, "手动\n换行")), suggestedLines = setOf(0))
        assertEquals(listOf("模型换行", "手动\n换行"), ui.resized(10).segments.map { it.text })
        assertEquals(ui, ui.resized(12))
    }

    @Test fun reviewKeepsRecoverableDecimalBoundariesAndRawRecognition() {
        val raw = listOf("增长6", ".", "3%，还有", "6", ".3%，同比增长。", "！").mapIndexed { i, s ->
            CaptionSegment(i.toDouble(), i + 1.0, s)
        }
        assertEquals("增长6 . 3 % 重量300 公斤", CaptionDisplayText.clean("增长6 . 3 %，重量300 公斤！"))
        val reviewed = reviewCaptions(raw, CaptionsUi())
        assertEquals(listOf("增长6", ".", "3% 还有", "6", "3% 同比增长"), reviewed.map { it.text })
        assertEquals(".3%，同比增长。", reviewed.last().originalText)
        assertEquals(4.0, reviewed.last().start, 0.0)
        assertEquals(raw.map { it.text }, reviewCaptions(raw, CaptionsUi(hidePunctuation = false)).map { it.text })
        assertEquals(4, reviewCaptions(raw, CaptionsUi(protectNumbers = false)).size)
    }

    @Test fun captionLayoutIsASoftStyleChangeWithSingleAndLinkedScopes() {
        val words = "今天带你走进古城 看看百年前的街道"
        val style = JSONObject().put("captionLayout", "bottom").put("captionLineChars", 12)
        val clip = first.copy(text = JSONObject(style.toString()).put("content", words))
        val project = view.copy(
            tracks = listOf(Track("lane", true, false, JSONObject().put("style", style))),
            clips = listOf(clip, clip.copy(id = "b")),
        )
        val draft = TextDraft(clip.id, 0.0, words, 0.07, "#ffffff", original = clip.text,
            extras = JSONObject().put("captionLineChars", 10).put("captionBalanced", true))
        val single = draft.command(project, { null }, linkCaptions = false)
        val updated = single.getJSONObject("patch").getJSONObject("text")
        assertEquals(words, updated.getString("content"))
        assertEquals(10, updated.getInt("captionLineChars"))
        assertTrue(updated.getBoolean("captionBalanced"))
        val all = draft.command(project, { null }).getJSONArray("commands")
        assertEquals(2, all.length())
        val lane = all.getJSONObject(0).getJSONObject("look").getJSONObject("style")
        assertEquals(10, lane.getInt("captionLineChars"))
        assertFalse(lane.has("content"))
        assertEquals(12, style.getInt("captionLineChars"))
    }

    @Test fun toggleIsPerLaneAndTimelineAndNeverChangesTheProject() {
        val initial = EditorUi(view)
        val single = initial.withCaptionsLinked("lane", false)
        assertTrue(initial.captionsLinked("lane"))
        assertFalse(single.captionsLinked("lane"))
        assertTrue(single.captionsLinked("other"))
        assertTrue(single.copy(view = view.copy(timelineId = "second")).captionsLinked("lane"))
        assertEquals(initial, single.withCaptionsLinked("lane", true))
        assertEquals(initial, initial.withCaptionsLinked("missing", false))
    }

    @Test fun oneGestureChangesOnlyRequestedPropertiesOnRealCaptions() {
        val batch = view.captionTransform(first, true, true, 0.2, -0.1, 1.5, null).getJSONArray("commands")
        assertEquals(2, batch.length())
        assertTrue(batch.getJSONObject(0).getBoolean("all"))
        assertEquals("timeline", batch.getJSONObject(0).getString("timelineId"))
        val edit = batch.getJSONObject(1)
        assertEquals("setCaptionTransform", edit.getString("op"))
        assertEquals("lane", edit.getString("trackId"))
        assertEquals("a", edit.getString("clipId"))
        assertTrue(edit.getBoolean("all"))
        assertEquals(1.5, edit.getDouble("scale"), 0.0)
        assertFalse(edit.has("rotation") || edit.has("offsetY") || edit.has("opacity"))
        val single = view.captionTransform(first, false, true, 0.2, -0.1, null, 45.0).getJSONArray("commands")
        assertEquals(2, single.length())
        assertFalse(single.getJSONObject(0).getBoolean("all"))
        assertFalse(single.getJSONObject(1).getBoolean("all"))
        assertEquals("a", single.getJSONObject(1).getString("clipId"))
        assertFalse(single.getJSONObject(1).has("scale"))
    }

    @Test fun opacityHonoursTheScopeAndLeavesTitlesAlone() {
        val linked = view.opacityEdit(first, 0.4, true)
        assertEquals("setCaptionTransform", linked.getString("op"))
        assertTrue(linked.getBoolean("all"))
        assertEquals(0.4, linked.getDouble("opacity"), 0.0)
        assertFalse(linked.has("scale"))
        assertFalse(view.opacityEdit(first, 0.4, false).getBoolean("all"))
        assertEquals("updateClip", view.opacityEdit(title, 0.4, true).getString("op"))
        assertEquals(listOf("a", "b"), view.captionsOn("lane").map { it.id }.toList())
    }

    @Test fun pinchAndLiftingEitherFingerDoNotMoveOrSnapANearCentreCaption() {
        val frame = Size(1000f, 1000f)
        val drag = PlacementDrag(Offset(504f, 600f), 8f, 10f)
        val start = Placement(1.0, 0.004, 0.1, 0.0)
        val zoom = start.copy(scale = 1.2, rotation = 15.0)
        assertEquals(zoom, drag.update(zoom, Offset.Zero, frame))
        assertEquals(zoom, drag.update(zoom, Offset(1f, 0f), frame))
        assertEquals(false to false, drag.snapped)
        val pan = drag.update(zoom, Offset(25f, 0f), frame)
        assertEquals(0.03, pan.offsetX, 1e-6)
        assertEquals(pan, drag.update(pan, Offset.Zero, frame))
        assertEquals(0.0, drag.update(pan, Offset(-26f, 0f), frame).offsetX, 0.0)
    }

    @Test fun captionBackgroundAndShadowEachKeepTheirIndependentColourOrAlpha() {
        val finish = JSONObject("""{"hollow":true,"shadows":[{"color":"#0000ff55","angle":32},{"color":"#123456"}]}""")
        val custom = JSONObject().put("background", "#0000ff66").put("finish", finish)
        val defaults = JSONObject().put("background", "#00ff0077")
        val captions = view.copy(
            tracks = listOf(Track("lane", true, false, JSONObject().put("style", defaults))),
            clips = listOf(first, first.copy(id = "b", text = custom)),
        )
        val fields = JSONObject().put("background", "#ff000099").put("shadow", false)
            .put("finish", shadowFinish(null, "#ff000033", false))
        fun apply(vararg parts: PaintEdit): Pair<JSONObject, JSONObject> {
            val edits = captions.captionStyleEdits(first, CaptionStylePatch(fields, parts.toSet()))
            return edits.first().getJSONObject("look").getJSONObject("style") to
                edits[1].getJSONObject("patch").getJSONObject("text")
        }
        val (base, strength) = apply(PaintEdit.BackgroundAlpha, PaintEdit.ShadowAlpha)
        assertEquals("#00ff0099", base.getString("background"))
        assertEquals("#0000ff99", strength.getString("background"))
        val layers = strength.getJSONObject("finish").getJSONArray("shadows")
        assertEquals("#0000ff33", layers.getJSONObject(0).getString("color"))
        assertEquals(32, layers.getJSONObject(0).getInt("angle"))
        assertEquals("#123456", layers.getJSONObject(1).getString("color"))
        assertTrue(strength.getJSONObject("finish").getBoolean("hollow"))
        val (_, recoloured) = apply(PaintEdit.BackgroundRgb, PaintEdit.ShadowRgb)
        assertEquals("#ff000066", recoloured.getString("background"))
        assertEquals("#ff000055", recoloured.getJSONObject("finish").getJSONArray("shadows").getJSONObject(0).getString("color"))
        assertEquals("#0000ff55", finish.getJSONArray("shadows").getJSONObject(0).getString("color"))
        val (_, preset) = apply(PaintEdit.Preset)
        assertEquals("#ff000099", preset.getString("background"))
        assertEquals(1, preset.getJSONObject("finish").getJSONArray("shadows").length())
        assertTrue(preset.getJSONObject("finish").getBoolean("hollow"))
    }

    @Test fun queuedWordOrStyleEditsMergeWithTheLatestCaption() {
        val old = JSONObject("""{"content":"old","color":"#ffffff","fontSize":0.05,"fontWeight":500}""")
        val current = JSONObject("""{"content":"new","color":"#ff0000","fontSize":0.08,"fontWeight":900}""")
        val project = view.copy(clips = listOf(first.copy(text = current)), tracks = listOf(
            Track("lane", true, false, JSONObject().put("style", JSONObject()))))
        val draft = TextDraft("a", 0.0, "old", 0.05, "#ffffff", 500.0, original = old)
        for (preview in listOf(true, false)) {
            val command = draft.copy(content = "corrected").command(project, { null }, preview)
            assertEquals("updateClip", command.getString("op"))
            val saved = command.getJSONObject("patch").getJSONObject("text")
            assertEquals("corrected", saved.getString("content"))
            assertEquals("#ff0000", saved.getString("color"))
            assertEquals(900, saved.getInt("fontWeight"))
            assertEquals(0.08, saved.getDouble("fontSize"), 0.0)
        }
        val edit = draft.copy(size = 0.1).command(project, { null }).getJSONArray("commands")
        val lane = edit.getJSONObject(0).getJSONObject("look").getJSONObject("style")
        assertEquals(1, lane.length())
        assertEquals(0.1, lane.getDouble("fontSize"), 0.0)
        assertEquals("new", edit.getJSONObject(1).getJSONObject("patch").getJSONObject("text").getString("content"))
    }
}
