// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.ui.editor.SpeechTiming
import app.concat.editor.ui.editor.importSpeechTake
import app.concat.editor.api.ApiException
import app.concat.editor.ui.editor.speechDuration
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpeechModelsTest {
    @Test fun fallbackPreservesTimeAndReadyFreezesIt() {
        val gpu = SpeechTiming(500, SpeechExecution(SpeechDevice.GPU, true))
        assertEquals("GPU · Vulkan", gpu.label(true))
        val cpu = gpu.copy(fallback = true, execution = SpeechExecution(SpeechDevice.CPU))
        assertEquals("GPU → CPU", cpu.label(true))
        assertEquals(0L, cpu.elapsed(0))
        assertEquals(1650L, cpu.elapsed(2150))
        assertEquals(1650L, cpu.copy(ended = 2150).elapsed(9700))
    }

    @Test fun cacheAndSystemVoiceDoNotClaimAnInferenceDevice() {
        assertEquals("准备中", SpeechTiming(0).label(true))
        assertEquals("复用缓存", SpeechTiming(0, SpeechExecution(SpeechDevice.CACHE)).label(true))
        assertEquals("系统语音", SpeechTiming(0, SpeechExecution(SpeechDevice.SYSTEM)).label(true))
        assertEquals("28 毫秒", speechDuration(28, true, true))
        assertEquals("0.2 秒", speechDuration(280, true, false))
        assertEquals("12.3 s", speechDuration(12390, false, true))
    }

    @Test fun cleanupOnlyRemovesGeneratedScratchArtifacts() {
        val root = java.nio.file.Files.createTempDirectory("speech-test").toFile()
        try {
            val dir = File(root, SpeechModel.Q06.id)
            fun put(name: String) = File(dir, name).apply { parentFile!!.mkdirs(); writeText("test") }
            val retained = listOf(".ready", "model.safetensors", "render-demo/part.wav",
                "qwen-1234/unknown", "speech_tokenizer/config.json").map(::put)
            val parts = listOf("render-124/part.wav", "render-124/mix.bin", "qwen-1234/requests.json",
                "qwen-1234/part-11.wav", "qwen-678/load.log").map(::put)
            val abandoned = File(root, "speech-987.wav").apply { writeText("unfinished") }
            val unrelated = File(root, "speech-user.wav").apply { writeText("keep") }
            cleanSpeechScratch(root)
            assertFalse(abandoned.exists())
            assertTrue(unrelated.exists())
            assertTrue(retained.all { it.isFile })
            assertTrue(parts.none { it.exists() })
            assertFalse(File(dir, "render-124").exists())
            assertFalse(File(dir, "qwen-678").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun onlyRefusedImportsDiscardGeneratedAudio() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("speech-import").toFile()
        try {
            val pending = File(root, "draft.wav")
            val target = File(root, "take.wav")
            pending.writeText("take")
            val refused = runCatching {
                importSpeechTake(pending, target) { throw ApiException("failed", "probe") }
            }
            assertTrue(refused.exceptionOrNull() is ApiException)
            assertFalse(target.exists())
            pending.writeText("take")
            importSpeechTake(pending, target) { assertEquals("take", target.readText()) }
            assertFalse(pending.exists())
            pending.writeText("second")
            assertTrue(runCatching { importSpeechTake(pending, target) { fail() } }.isFailure)
            assertEquals("take", target.readText())
            val uncertain = File(root, "unknown.wav")
            pending.writeText("third")
            runCatching { importSpeechTake(pending, uncertain) { throw java.io.IOException("lost reply") } }
            assertEquals("third", uncertain.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun preloadTransportRetriesOnSameBackendAndPreservesIoErrors() = runBlocking {
        val attempts = mutableListOf<Boolean>()
        val value = renderWithFallback(true, { error("unexpected GPU fallback") }) { gpu ->
            usePreparedBatch({
                attempts.add(gpu)
                throw QwenPreloadFailure(java.io.IOException("stdin"))
            }, {
                attempts.add(gpu)
                "audio"
            })
        }
        assertEquals("audio", value)
        assertEquals(listOf(true, true), attempts)
        for (failure in listOf(java.io.IOException("full"), kotlinx.coroutines.CancellationException(),
                IllegalStateException("invalid WAV"))) {
            val result = runCatching {
                renderWithFallback(true, { error("unexpected fallback") }) {
                    usePreparedBatch({ throw failure }, { error("unexpected retry") })
                }
            }
            assertSame(failure, result.exceptionOrNull())
        }
    }

    @Test fun previewsSkipLongPunctuationHeaders() {
        for (model in SpeechModel.entries) {
            assertFalse(hasSpeechContent(speechPreviewText(model, "……！！！")))
            assertEquals("春天来了。", speechPreviewText(model, "—".repeat(66) + "春天来了。"))
            assertTrue(hasSpeechContent("123"))
        }
    }

    @Test fun vulkanRequiresAHardwareDeviceInWorkerReport() {
        fun detected(backend: String, type: String, name: String) = hasVulkanGpu(
            """{"devices":[{"backend":"$backend","type":"$type","description":"$name"}]}""")
        assertTrue(detected("vulkan", "igpu", "Adreno"))
        assertTrue(detected("vulkan", "gpu", "Mali"))
        assertFalse(detected("vulkan", "gpu", "Google SwiftShader"))
        assertFalse(detected("vulkan", "cpu", "CPU"))
        assertFalse(detected("cpu", "cpu", "CPU"))
        assertFalse(hasVulkanGpu("""{"devices":[]}"""))
    }

    @Test fun gpuRetriesOnceOnCpuOnlyAfterWorkerFailure() = runBlocking {
        val calls = mutableListOf<Boolean>()
        var retries = 0
        val result = renderWithFallback(true, { retries++ }) { gpu ->
            calls += gpu
            if (gpu) throw QwenGpuFailure(IllegalStateException("driver"))
            "audio"
        }
        assertEquals("audio", result)
        assertEquals(listOf(true, false), calls)
        assertEquals(1, retries)
        assertTrue(renderWithFallback(true, { error("unexpected") }) { it })
        assertFalse(renderWithFallback(false, { error("unexpected") }) { it })
        for (failure in listOf(kotlinx.coroutines.CancellationException(), IllegalStateException("memory"))) {
            val exception = runCatching {
                renderWithFallback(true, { retries++ }) { throw failure }
            }.exceptionOrNull()
            assertSame(failure, exception)
        }
        assertEquals(1, retries)
    }

    @Test fun qwenPreviewReusesCompleteSentencesOnly() = runBlocking {
        val cache = QwenAudioCache()
        val model = SpeechModel.Q17
        val first = "清晨六点，第一班列车穿过山谷。"
        val second = "听见远处的汽笛声了吗？现在让我们一起去看看窗外的美景吧。"
        val text = first + second
        val preview = speechPreviewText(model, text)
        assertEquals(first + second.substringBefore("？") + "？", preview)
        assertEquals(text.take(32), speechPreviewText(SpeechModel.KOKORO, text))
        assertEquals(listOf(text), cache.chunks(model, 1011, text))
        cache.resolve(model, 1011, listOf(preview)) { listOf(byteArrayOf(1)) }
        assertEquals(listOf(preview, text.drop(preview.length)), cache.chunks(model, 1011, text))
        assertEquals(listOf(text), cache.chunks(model, 1003, text))
        val continuous = "长".repeat(31) + "🌞" + "句".repeat(16)
        val partial = speechPreviewText(model, continuous)
        assertEquals("长".repeat(31), partial)
        cache.resolve(model, 1011, listOf(partial)) { listOf(byteArrayOf(1)) }
        assertEquals(listOf(continuous), cache.chunks(model, 1011, continuous))
    }

    @Test fun qwenReusesOnlyMatchingSourceAudioAndPreservesOrder() = runBlocking {
        val cache = QwenAudioCache()
        val calls = mutableListOf<List<String>>()
        suspend fun request(model: SpeechModel, voice: Int, vararg chunks: String) =
            cache.resolve(model, voice, chunks.toList()) { missing ->
                calls.add(missing)
                missing.map { it.toByteArray() }
            }.map { it.decodeToString() }
        val a = SpeechModel.Q06
        assertEquals(listOf("甲", "乙", "甲"), request(a, 1003, "甲", "乙", "甲"))
        assertEquals(listOf("乙", "丙", "甲"), request(a, 1003, "乙", "丙", "甲"))
        request(a, 1030, "甲") // Same speaker mix, different Sonic settings.
        assertEquals(listOf(listOf("甲", "乙"), listOf("丙")), calls)
        request(a, 1011, "甲")
        request(SpeechModel.Q17, 1003, "甲")
        cache.clear()
        request(a, 1003, "甲")
        assertEquals(5, calls.size)
    }

    @Test fun qwenCacheEvictsByBytesAndRejectsIncompleteBatches() = runBlocking {
        val cache = QwenAudioCache(4)
        val generated = mutableListOf<String>()
        suspend fun request(text: String) {
            cache.resolve(SpeechModel.Q17, 1011, listOf(text)) {
                generated.addAll(it)
                it.map { part -> part.toByteArray() }
            }
        }
        val failure = runCatching {
            cache.resolve(SpeechModel.Q17, 1011, listOf("aa", "bb")) { listOf(byteArrayOf(1)) }
        }
        assertTrue(failure.isFailure)
        for (text in listOf("aa", "bb", "aa", "cc", "aa", "bb", "large", "large", "bb")) request(text)
        assertEquals(listOf("aa", "bb", "cc", "bb", "large", "large"), generated)
    }

    @Test fun blendUsesMandarinProsodyWithoutEditingSource() {
        val source = File.createTempFile("voices", ".bin")
        val target = File.createTempFile("blend", ".bin")
        try {
            val row = KokoroBlend.ROW_BYTES
            RandomAccessFile(source, "rw").use { file ->
                file.setLength(KokoroBlend.TABLE_BYTES)
                for ((speaker, value) in listOf(3 to 10f, 48 to 2f)) {
                    val buffer = ByteBuffer.allocate(row).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(row / 4) { buffer.putFloat(value) }
                    file.seek(speaker.toLong() * row)
                    file.write(buffer.array())
                }
            }
            val sid = KokoroBlend.renderTable(source, target, VoiceCatalog.byId.getValue(1003))
            assertEquals(3, sid)
            assertEquals(KokoroBlend.TABLE_BYTES, target.length())
            fun read(file: File, index: Int) = RandomAccessFile(file, "r").use {
                it.seek(sid.toLong() * row + index * 4)
                Float.fromBits(Integer.reverseBytes(it.readInt()))
            }
            assertEquals(8f, read(target, 127), 0f)
            assertEquals(3f, read(target, 128), 0f)
            assertEquals(8f, read(target, 256), 0f)
            assertEquals(3f, read(target, row / 4 - 1), 0f)
            assertEquals(10f, read(source, 128), 0f)
        } finally {
            source.delete()
            target.delete()
        }
    }

    @Test fun eachSelectableVoiceHasAnOfflinePreviewForItsModel() {
        val folder = File("src/main/assets/speech-samples")
        val voices = SpeechModel.voices(true)
        val samples = SpeechModel.entries.flatMap { model ->
            VoiceCatalog.forFamily(voices, model.family).map { model.id + "-" + it.id + ".ogg" }
        }
        assertEquals(150, samples.size)
        val hashes = samples.map { name ->
            val bytes = File(folder, name).readBytes()
            assertEquals("OggS", String(bytes, 0, 4, Charsets.US_ASCII))
            assertTrue(bytes.size > 4096)
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toList()
        }
        assertEquals(samples.size, hashes.distinct().size)
    }

    @Test fun recommendationsAccountForReservedRamAndPressure() {
        fun choose(total: Long, available: Long, cores: Int = 8, low: Boolean = false, supported: Boolean = true) =
            SpeechModel.recommend(total, available, cores, low, supported)
        assertEquals(SpeechModel.KOKORO, choose(5700, 4100))
        assertEquals(SpeechModel.KOKORO, choose(8100, 6100))
        assertEquals(SpeechModel.Q06, choose(11300, 6100))
        assertEquals(SpeechModel.Q17, choose(15100, 6200))
        assertEquals(SpeechModel.Q06, choose(15100, 4800))
        assertEquals(SpeechModel.KOKORO, choose(15100, 3200))
        assertEquals(SpeechModel.KOKORO, choose(15100, 6200, 4))
        assertEquals(SpeechModel.KOKORO, choose(15100, 6200, low = true))
        assertEquals(SpeechModel.KOKORO, choose(15100, 6200, supported = false))
    }

    @Test fun voicesAreStableAndSharedByBothQwenSizes() {
        val voices = SpeechModel.voices(true)
        assertEquals((45..52).toList(), voices.take(8).map { it.id })
        assertEquals(44, VoiceCatalog.count(SpeechModel.KOKORO))
        assertEquals(53, VoiceCatalog.count(SpeechModel.Q06))
        assertEquals(53, VoiceCatalog.count(SpeechModel.Q17))
        assertEquals(53, VoiceCatalog.byId.size)
        assertEquals(53, VoiceCatalog.voices.map { it.portrait }.distinct().size)
        assertEquals(36, VoiceCatalog.voices.count { it.isBlend })
        assertEquals(SpeechModel.Q06.family, SpeechModel.Q17.family)
        assertEquals(SpeechModel.speakers.indices.map { it + 5000 }, voices.filter { it.family == SpeechModel.Q06.family }.map { it.id })
        assertEquals(voices.map { it.id }, SpeechModel.voices(false).map { it.id })
    }

    @Test fun sharedRolesRouteToValidCustomVoiceMixes() {
        val voices = SpeechModel.voices(true)
        val kokoro = VoiceCatalog.forFamily(voices, SpeechModel.KOKORO.family)
        val qwen = VoiceCatalog.forFamily(voices, SpeechModel.Q06.family)
        assertEquals(kokoro.map { it.id }.toSet(), QwenRoles.mixes.keys)
        assertEquals(44, QwenRoles.mixes.values.toSet().size)
        assertEquals(22, QwenRoles.mixes.values.map { it.speaker }.toSet().size)
        for ((id, mix) in QwenRoles.mixes) {
            assertEquals(mix.speaker, QwenRoles.speaker(id))
            val parts = mix.speaker.split('+')
            assertTrue(parts.size == 2 || (parts.size == 3 && parts[2] in listOf("35", "65")))
            assertNotEquals(parts[0], parts[1])
            assertTrue(parts.take(2).all { it in SpeechModel.speakers })
            assertTrue(mix.tempo in 0.85f..1.20f && mix.semitones in -3f..3f)
        }
        SpeechModel.speakers.forEachIndexed { index, name ->
            assertEquals(name, QwenRoles.speaker(5000 + index))
        }
        fun tab(category: VoiceCategory) = VoiceCatalog.browse(qwen, category, setOf(1003, 5008),
            SpeechModel.Q06.family).map { it.id }.toSet()
        assertEquals(QwenRoles.mixes.keys, tab(VoiceCategory.BLEND))
        assertEquals((5000..5008).toSet(), tab(VoiceCategory.QWEN))
        assertEquals(setOf(1003, 5008), tab(VoiceCategory.SAVED))
        assertFalse(VoiceCatalog.supports(5008, SpeechModel.KOKORO.family))
    }

    @Test fun categoryFiltersUseSpeakerIdentity() {
        val saved = setOf(45, 5003, 1006)
        val kokoro = VoiceCatalog.items(true).filter { it.family == SpeechModel.KOKORO.family }
        val all = VoiceCatalog.browse(kokoro, VoiceCategory.ALL, saved)
        assertEquals(kokoro.toSet(), all.toSet())
        assertEquals(45, all.first().id)
        assertEquals(setOf(45, 1006), VoiceCatalog.browse(kokoro, VoiceCategory.SAVED, saved).map { it.id }.toSet())
        fun ids(category: VoiceCategory) = VoiceCatalog.voices.filter { it.matches(category, saved) }.map { it.id }.toSet()
        assertEquals(saved, ids(VoiceCategory.SAVED))
        assertEquals(setOf(5003, 5004), ids(VoiceCategory.DIALECT))
        assertEquals(VoiceCatalog.byId.keys, ids(VoiceCategory.MEN) + ids(VoiceCategory.WOMEN))
        assertTrue((ids(VoiceCategory.MEN) intersect ids(VoiceCategory.WOMEN)).isEmpty())
        VoiceCategory.entries.forEach { assertTrue(it.name, ids(it).isNotEmpty()) }
    }

    @Test fun chunksPreferPunctuationAndPreserveUnicode() {
        val text = "汉".repeat(89) + "🌷" + "字".repeat(50) + "！" + "你".repeat(60)
        val chunks = speechChunks(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 90 && !it.last().isHighSurrogate() })
        assertTrue(chunks[1].endsWith("！"))
    }

    @Test fun punctuationNeverBecomesItsOwnSynthesisRequest() {
        for (length in listOf(89, 90, 91, 179, 180, 181, 18000)) {
            for (suffix in listOf("。", "？！", "…！", "🌷。")) {
                val source = "汉".repeat(length) + suffix
                val chunks = speechChunks(source)
                assertEquals(source, chunks.joinToString(""))
                assertTrue(chunks.all { it.length <= 90 && !it.last().isHighSurrogate() &&
                    it.any { c -> c.isLetterOrDigit() || c.isHighSurrogate() } })
            }
        }
        assertTrue(speechChunks("。？！ ，\n".repeat(100)).isEmpty())
        assertTrue(speechChunks("🌷" + "。".repeat(120)).isNotEmpty())
    }

    @Test fun qwenBatchEscapesTextAndPreservesOrder() {
        val chunks = listOf("--help", "--list-pipelines", "他说：\"好！\"\n下一行。")
        val requests = org.json.JSONArray(qwenRequests(SpeechModel.Q17, chunks, 1003).toString())
        assertEquals(chunks.size, requests.length())
        chunks.forEachIndexed { i, text ->
            val item = requests.getJSONObject(i)
            assertEquals("part-$i", item.getString("id"))
            assertEquals(text, item.getString("text"))
            assertEquals("Vivian+Serena", item.getJSONObject("options").getString("speaker"))
            assertEquals(42, item.getInt("seed"))
        }
    }

    @Test fun onlyShortQuantizedPromptsUseLowerTemperature() {
        val chunks = listOf("你好。", "今天是个好日子。")
        val small = qwenRequests(SpeechModel.Q06, chunks, 1003)
        val large = qwenRequests(SpeechModel.Q17, chunks, 1003)
        assertEquals("0.5", small.getJSONObject(0).getJSONObject("options").getString("temperature"))
        assertFalse(small.getJSONObject(1).getJSONObject("options").has("temperature"))
        assertFalse(large.getJSONObject(0).getJSONObject("options").has("temperature"))
    }

    @Test fun cancellingAStalledDownloadUnblocksRead() = runBlocking {
        val entered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            cancellableTransfer(disconnected::countDown) {
                entered.countDown()
                disconnected.await(8, TimeUnit.SECONDS)
                throw java.io.IOException("socket closed")
            }
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        withTimeout(3000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertEquals(0L, disconnected.count)
    }

    @Test fun allDownloadsUsePinnedModelScopeFiles() {
        val manifest = JSONObject(File("src/main/assets/tts-models.json").readText())
        assertEquals(SpeechModel.entries.map { it.id }.toSet(), manifest.keys().asSequence().toSet())
        for (model in SpeechModel.entries) {
            val files = manifest.getJSONArray(model.id)
            assertTrue(files.length() > 0)
            val paths = mutableSetOf<String>()
            for (i in 0 until files.length()) {
                val part = files.getJSONObject(i)
                val url = URI(part.getString("modelscope"))
                assertEquals("https", url.scheme)
                assertEquals("modelscope.cn", url.host)
                assertTrue(part.getString("sha256").matches(Regex("[0-9a-f]{64}")))
                assertTrue(part.getLong("bytes") > 0)
                assertTrue(paths.add(part.getString("path")))
            }
        }
    }
}
