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
    @Test fun qwenIdleBudgetRespondsToCurrentHeadroom() {
        val mib = 1L shl 20
        fun limit(spare: Int, low: Boolean = false) =
            qwenIdleMs(8192 * mib, (spare + 500) * mib, 500 * mib, low)
        assertEquals(0L, limit(255))
        assertEquals(15_000L, limit(256))
        assertEquals(15_000L, limit(1023))
        assertEquals(60_000L, limit(1024))
        assertEquals(60_000L, limit(3071))
        assertEquals(120_000L, limit(3072))
        assertEquals(0L, limit(4096, true))
    }

    @Test fun readAheadSkipsResidentWindowsAndStopsOnPressure() = runBlocking {
        val file = File.createTempFile("qwen", ".weights")
        try {
            val window = 16L shl 20
            RandomAccessFile(file, "rw").use { it.setLength(4 * window + 37) }
            val offsets = mutableListOf<Long>()
            val bytes = readQwenWeights(listOf(file), { true }) { _, offset, _ ->
                offsets.add(offset)
                offset != window && offset != 4 * window
            }
            assertEquals((0L..4L).map { it * window }, offsets)
            assertEquals(window + 37, bytes)
            // A tiny unused tail must not trigger I/O on a warm model.
            assertEquals(0L, readQwenWeights(listOf(file), { true }) { _, _, length -> length > 37 })
            var checks = 0
            assertEquals(0L, readQwenWeights(listOf(file), { ++checks == 1 }) { _, offset, _ ->
                check(offset < 4 * window)
                true
            })
            assertEquals(2, checks)
        } finally { file.delete() }
    }

    @Test fun coldRenderCannotBypassLowMemorySessionLimits() {
        val minimum = 6L shl 30
        val threshold = 300L shl 20
        val available = threshold + (256L shl 20)
        assertTrue(canKeepQwenSession(minimum, available, threshold, false))
        assertFalse(canKeepQwenSession(minimum - 1, available, threshold, false))
        assertFalse(canKeepQwenSession(minimum, available - 1, threshold, false))
        assertFalse(canKeepQwenSession(minimum, available, threshold, true))
    }
    @Test fun brokenOrSilentWaveRetriesOnCpuBeforeCaching() = runBlocking {
        val wave = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(40).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(4).putInt(42).array()
        val f = File.createTempFile("speech-check", ".wav")
        try {
            for (bad in listOf(wave.copyOf(45), wave.copyOf().apply { fill(0, 44) }) +
                listOf(0, 4, 8, 12, 16, 20, 24, 28, 32, 34, 36, 40).map { i ->
                    wave.copyOf().apply { this[i] = -1 }
                }) {
                f.writeBytes(bad)
                assertThrows(IllegalStateException::class.java) { readWorkerWave(f, false) }
                var fallback = 0
                val audio = renderWithFallback(true, { fallback++ }) { gpu ->
                    if (!gpu) f.writeBytes(wave)
                    readWorkerWave(f, gpu)
                }
                assertArrayEquals(wave, audio)
                assertEquals(1, fallback)
                assertFalse(f.exists())
            }
        } finally { f.delete() }
    }
    @Test fun kokoroUsesSharedCardAndActualPresetAudioInBothLanguages() {
        for (zh in listOf(true, false)) {
            val all = VoiceCatalog.items(zh, VoiceCatalog.replicas)
            val items = VoiceCatalog.forFamily(all, "kokoro")
            assertEquals(36, items.count { it.sharedRoleId != null })
            val item = items.single { it.id == 1027 }
            assertEquals(6101, VoiceCatalog.displayProfile(item).id)
            fun find(category: VoiceCategory, keyword: String = "") =
                VoiceCatalog.browse(items, category, emptySet(), "kokoro", keyword).contains(item)
            assertTrue(find(VoiceCategory.EXPLAIN, "悬疑解说"))
            assertTrue(find(VoiceCategory.BLEND, "悬疑旁白"))
            assertTrue(find(VoiceCategory.ALL, "凌晨两点"))
            assertFalse(find(VoiceCategory.REPLICA))
            assertFalse(find(VoiceCategory.ALL, "门开了"))
            assertEquals("speech-samples/kokoro-zh-1027.ogg",
                VoiceCatalog.byId.getValue(item.id).sampleAsset(SpeechModel.KOKORO))
            val lite = VoiceCatalog.forFamily(VoiceCatalog.items(zh), "kokoro").single { it.id == 1027 }
            assertEquals(1027, VoiceCatalog.displayProfile(lite).id)
        }
    }
    @Test fun sharedNamesAliasesAndFavoritePairs() {
        val all = VoiceCatalog.items(true, VoiceCatalog.replicas)
        val kokoro = VoiceCatalog.forFamily(all, "kokoro")
        assertEquals("悬疑解说", kokoro.single { it.id == 1027 }.name)
        for ((role, id) in QwenRoles.shared) {
            assertEquals(setOf(role, id), VoiceCatalog.roleIds(id))
            assertEquals(VoiceCatalog.roleIds(id), VoiceCatalog.roleIds(role))
        }
        assertEquals(setOf(50), VoiceCatalog.roleIds(50))
        for (family in listOf("neutts", "qwen", "qwen-clone", "kokoro")) {
            val items = VoiceCatalog.forFamily(all, family)
            val found = VoiceCatalog.browse(items, VoiceCategory.ALL, emptySet(), family, "Brayan")
            assertEquals(if (family == "kokoro") 1025 else 6139, found.single().id)
            assertTrue(VoiceCatalog.browse(items, VoiceCategory.ALL, emptySet(), family,
                "甜心小美（多情感）").isNotEmpty())
        }
    }

    @Test fun onlyGpuProcessStartRetriesOnCpu() = runBlocking {
        var fallbacks = 0
        val cpu = renderWithFallback(true, { fallbacks++ }) { gpu ->
            launchQwenBackend(gpu) {
                if (gpu) throw java.io.IOException("Vulkan launch")
                "cpu"
            }
        }
        assertEquals("cpu", cpu)
        assertEquals(1, fallbacks)
        assertThrows(java.io.IOException::class.java) {
            launchQwenBackend(false) { throw java.io.IOException("CPU launch") }
        }
        Unit
    }

    @Test fun previewAndBatchOptionsKeepFullExportCache() = runBlocking {
        val cache = QwenAudioCache()
        var generated = 0
        suspend fun render(tuning: SpeechTuning) {
            cache.configure(true, QwenSampling.B, tuning)
            cache.resolve(SpeechModel.BASE06, 6100, listOf("明天见。")) {
                generated++
                listOf(byteArrayOf(1))
            }
        }
        render(SpeechTuning())
        render(SpeechTuning(fastPreview = true, streamPreview = true, batch = 1))
        assertEquals(1, generated)
        render(SpeechTuning(seed = 37))
        assertEquals(2, generated)
    }

    @Test fun conversionHasOwnProgressAndCancelLabel() {
        assertEquals("取消精简 32%", ModelDownload(320, 1000, false, true).pauseLabel(true))
        assertEquals("暂停下载 99%", ModelDownload(99, 100, false).pauseLabel(true))
    }
    @Test fun halfPrecisionRoundToNearestEven() {
        for ((value, bits) in listOf(0f to 0, -0f to 0x8000, 1f to 0x3c00, -2f to 0xc000,
            65504f to 0x7bff, 1.00048828125f to 0x3c00, 1.00146484375f to 0x3c02,
            Math.scalb(1f, -24) to 1, Math.scalb(1f, -25) to 0, Math.scalb(1f, -14) to 1024)) {
            assertEquals(bits, CompactBase.half(value.toRawBits()).toInt() and 65535)
        }
    }

    @Test fun previewOptionsPersistAndOldPreferencesKeepFullReference() {
        val quick = SpeechTuning(fastPreview = true, streamPreview = true, seed = 31)
        assertEquals(quick, SpeechTuning.decode(quick.encode()))
        val legacy = SpeechTuning.decode(quick.encode().split(',').take(12).joinToString(","))
        assertEquals(SpeechTuning(seed = 31), legacy)
    }

    @Test fun unsupportedCompactInputIsPreserved() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("compact").toFile()
        try {
            val file = File(root, "base.gguf").apply { writeText("not a complete model") }
            assertFalse(CompactBase.convert(root, CompactBase.SOURCE))
            assertEquals("not a complete model", file.readText())
            assertFalse(CompactBase.installed(root))
        } finally { root.deleteRecursively() }
    }
    @Test fun customVoiceSearchAndCategoryUseTheAudiblePreset() {
        val all = VoiceCatalog.items(true, VoiceCatalog.replicas)
        for (model in listOf(SpeechModel.Q06, SpeechModel.Q17)) {
            val choices = VoiceCatalog.forFamily(all, model.family)
            fun find(query: String) = VoiceCatalog.browse(choices, VoiceCategory.ALL, emptySet(), model.family, query).map { it.id }
            for (query in listOf("温柔淑女", "外婆家的小院", "赛琳娜", "Serena")) assertTrue(6100 in find(query))
            assertFalse(6100 in find("夜深了"))
            assertEquals(setOf(6132, 6107, 6122, 6129), VoiceCatalog.browse(choices,
                VoiceCategory.INTERNATIONAL, emptySet(), model.family).map { it.id }.toSet())
            for ((alias, preset) in QwenRoles.shared) {
                val role = VoiceCatalog.byId.getValue(alias)
                assertEquals(preset, role.demoFor(model.family).id)
                assertEquals(role.sampleAsset(model), role.demoFor(model.family).sampleAsset(model))
                assertEquals(alias, role.demoFor(SpeechModel.BASE06.family).id)
            }
        }
    }

    @Test fun roleAliasesRoundTripWithoutFallingBackForUnknownIds() {
        val all = VoiceCatalog.items(true, VoiceCatalog.replicas)
        val qwen = VoiceCatalog.forFamily(all, "qwen")
        val kokoro = VoiceCatalog.forFamily(all, "kokoro")
        for ((preset, alias) in listOf(1003 to 6120, 1011 to 6104, 50 to 50)) {
            assertEquals(alias, VoiceCatalog.equivalentVoice(qwen, preset))
            assertEquals(preset, VoiceCatalog.equivalentVoice(kokoro, alias))
        }
        assertNull(VoiceCatalog.equivalentVoice(qwen, -1))
        assertNull(VoiceCatalog.equivalentVoice(kokoro, 6100))
    }

    @Test fun seedOverridesAndPresetAliasesStayInSyncWithCache() = runBlocking {
        val model = SpeechModel.Q17
        val cache = QwenAudioCache()
        var calls = 0
        suspend fun render(voice: Int, mode: QwenSampling = QwenSampling.DEFAULT, settings: SpeechTuning = SpeechTuning()): Int {
            val line = VoiceCatalog.byId.getValue(voice).demoFor(model.family).sample
            cache.configure(false, mode, settings)
            return cache.resolve(model, voice, listOf(line)) { chunks ->
                calls++
                val seed = qwenRequests(model, chunks, voice, mode, settings).getJSONObject(0).getInt("seed")
                listOf(byteArrayOf(seed.toByte()))
            }.single().single().toInt()
        }
        assertEquals(73, render(6100))
        assertEquals(73, render(5001))
        assertEquals(1, calls)
        assertEquals(42, render(6100, QwenSampling.CUSTOM))
        assertEquals(42, render(50, QwenSampling.CUSTOM))
        assertEquals(73, render(50))
        val manual = SpeechTuning(useDemoSeed = false)
        assertEquals(42, render(50, settings = SpeechTuning.decode(manual.encode())))
        assertEquals(37, render(50, settings = SpeechTuning(seed = 37)))
        assertEquals(42, render(6111))
        assertEquals(42, render(6126))
        assertEquals(SpeechTuning(), SpeechTuning.decode("6,30,40,100,95,42,80,92,80,50,4"))
        assertEquals(QwenSampling.DEFAULT, QwenSampling.recommended(model))
        for (m in listOf(SpeechModel.Q06, SpeechModel.BASE06, SpeechModel.BASE17))
            assertEquals(QwenSampling.B, QwenSampling.recommended(m))
    }

    @Test fun neuIndexRejectsBrokenOrIncompletePackages() {
        val required = listOf("neutts-backbone-q8_0.gguf", "neutts-decoder-q8_0.gguf", "data/zh_g2p.bin",
            "data/base/acronyms.txt", "jun.mtv", "jun.txt", "lin.mtv", "lin.txt", "wei.mtv", "wei.txt")
        val hash = "a".repeat(64)
        val valid = JSONObject().apply { required.forEach { put(it, hash) } }
        assertEquals(required.toSet(), NeuWorker.parseIndex(valid.toString()).keys)
        for (bad in listOf("{", "{}", JSONObject(valid.toString()).put("jun.mtv", "bad").toString(),
            JSONObject(valid.toString()).put("../outside", hash).toString())) {
            assertTrue(runCatching { NeuWorker.parseIndex(bad) }.isFailure)
        }
    }

    @Test fun qwenCacheSeparatesAuditionSeedsInBothDirections() = runBlocking {
        val line = VoiceCatalog.byId.getValue(47).sample
        assertEquals(QwenRoles.speaker(47), QwenRoles.speaker(1000))
        for (order in listOf(listOf(1000, 47), listOf(47, 1000))) {
            val cache = QwenAudioCache()
            var calls = 0
            for (voice in order + order) {
                val bytes = cache.resolve(SpeechModel.Q17, voice, listOf(line)) { chunks ->
                    calls++
                    val seed = qwenRequests(SpeechModel.Q17, chunks, voice).getJSONObject(0).getInt("seed")
                    listOf(byteArrayOf(seed.toByte()))
                }
                assertEquals(if (voice == 47) 73 else 42, bytes.single().single().toInt())
            }
            assertEquals(2, calls)
        }
    }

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
        val samples = SpeechModel.downloads.flatMap { model ->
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

    @Test fun previewLinesAndSearchStayInsideTheSelectedFamily() {
        for (model in SpeechModel.entries) {
            val items = VoiceCatalog.forFamily(VoiceCatalog.items(true), model.family)
            val profiles = items.map { VoiceCatalog.byId.getValue(it.id) }
            assertEquals(items.size, profiles.map { it.sample }.toSet().size)
            profiles.forEach {
                assertTrue(it.sample.isNotBlank() && it.sample.length <= 24)
                assertTrue(File("src/main/assets", it.sampleAsset(model)).isFile)
            }
        }
        fun ids(query: String, family: String = "qwen") = VoiceCatalog.browse(
            VoiceCatalog.forFamily(VoiceCatalog.items(true), family), VoiceCategory.ALL,
            emptySet(), family, query).map { it.id }
        assertEquals(listOf(5004), ids("川味"))
        assertEquals(listOf(5004), ids("Eric 方言"))
        assertTrue(ids("Eric", "kokoro").isEmpty())
        assertEquals(listOf(1007), ids("带货 杯盖"))
        assertEquals(listOf(47), ids("海边 女声"))
        assertEquals(listOf(6000), ids("LIN", "neutts"))
        assertEquals(3, VoiceCatalog.count(SpeechModel.NEU))
        assertFalse(VoiceCatalog.supports(6000, "qwen"))
    }

    @Test fun polyphonesAndPreviewSettingsOnlyAffectRelevantPhrases() {
        assertEquals("杯盖就谈开了。", kokoroPronunciation("杯盖就弹开了。"))
        assertEquals("且听我谈完这一取。", kokoroPronunciation("且听我弹完这一曲。"))
        assertEquals("子弹划过一条曲线。", kokoroPronunciation("子弹划过一条曲线。"))
        val line = VoiceCatalog.byId.getValue(47).sample
        fun seed(text: String) = qwenRequests(SpeechModel.Q17, listOf(text), 47).getJSONObject(0).getInt("seed")
        assertEquals(73, seed(line))
        assertEquals(42, seed("你好，明天见。"))
    }

    @Test fun neuFloatWavIsConvertedToMonoPcmAndTruncationFails() {
        val input = java.nio.ByteBuffer.allocate(70).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        input.putInt(0, 0x46464952).putInt(16, 18).putInt(20, 65539).putInt(24, 24000)
        input.putInt(50, 0x61746164).putInt(54, 12).putFloat(58, -2f).putFloat(62, 0f).putFloat(66, 1f)
        val pcm = java.nio.ByteBuffer.wrap(NeuWorker.pcm(input.array())).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(6, pcm.getInt(40))
        assertEquals(-32767, pcm.getShort(44).toInt())
        assertEquals(0, pcm.getShort(46).toInt())
        assertEquals(32767, pcm.getShort(48).toInt())
        assertTrue(runCatching { NeuWorker.pcm(input.array().copyOf(66)) }.isFailure)
    }

    @Test fun neuPreviewsHaveDistinctAssetsOutsideTheSynthesisCatalog() {
        val samples = NeuPreview.Line.entries.flatMap { line ->
            NeuPreview.Speaker.entries.map { speaker -> NeuPreview(speaker, line) }
        }
        assertEquals(24, samples.size)
        val hashes = samples.map { sample ->
            val bytes = File("src/main/assets", sample.asset).readBytes()
            assertEquals("OggS", String(bytes, 0, 4, Charsets.US_ASCII))
            assertTrue(bytes.size > 4096)
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toList()
        }
        assertEquals(samples.size, hashes.distinct().size)
    }

    @Test fun recommendationsAccountForReservedRamAndPressure() {
        assertEquals(SpeechModel.NEU, SpeechModel.recommend(15100, 6200, 8, false, true, true))
        assertEquals(SpeechModel.NEU, SpeechModel.recommend(4100, 1900, 4, true, false, true))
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
        assertEquals(56, VoiceCatalog.voices.size)
        assertEquals(101, VoiceCatalog.byId.size)
        assertEquals(56, VoiceCatalog.voices.map { it.portrait }.distinct().size)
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

    @Test fun optionalVoicesNeedAllThreeFilesAndPreservePreferences() {
        val files = setOf("voice-6100.mtv", "voice-6100.txt", "voice-6101.mtv", "voice-6102.mtv", "voice-6102.txt")
        val extra = VoiceCatalog.availableReplicas(files, setOf("voice-6100.ogg", "voice-6101.ogg"))
        assertEquals(listOf(6100), extra.map { it.id })
        val items = VoiceCatalog.forFamily(VoiceCatalog.items(true, extra), "neutts")
        assertEquals(listOf(6100, 6000, 6001, 6002), items.map { it.id })
        assertEquals(6100, VoiceCatalog.resolveVoice(items, -1))
        assertEquals(6001, VoiceCatalog.resolveVoice(items, 6001))
        assertEquals(6000, VoiceCatalog.resolveVoice(items.drop(1), 6100))
        assertEquals("neutts-samples/voice-6100.ogg", extra.single().sampleAsset(SpeechModel.NEU))
        assertTrue(extra.single().matches(VoiceCategory.REPLICA, emptySet()))
        assertFalse(extra.single().matches(VoiceCategory.ORIGINAL, emptySet()))
        assertTrue(VoiceCatalog.supports(6100, "qwen"))
        assertEquals(45, VoiceCatalog.replicas.distinctBy { it.sample }.size)
    }

    @Test fun completePackSharesNamesFavoritesAndIdsAcrossSpeechModels() {
        val files = (6100..6144).flatMap { listOf("voice-$it.mtv", "voice-$it.txt") }.toSet()
        val samples = (6100..6144).map { "voice-$it.ogg" }.toSet()
        val extra = VoiceCatalog.availableReplicas(files, samples)
        val all = VoiceCatalog.items(true, extra)
        val neu = VoiceCatalog.forFamily(all, "neutts")
        assertEquals(48, neu.size)
        assertEquals(48, neu.map { VoiceCatalog.byId.getValue(it.id).portrait }.distinct().size)
        assertEquals(6100, VoiceCatalog.resolveVoice(neu, -1))
        assertEquals(6144, VoiceCatalog.resolveVoice(neu, 6144))
        assertEquals(samples, extra.map { it.sampleAsset(SpeechModel.NEU).substringAfterLast('/') }.toSet())
        assertEquals(45, VoiceCatalog.browse(neu, VoiceCategory.REPLICA, emptySet()).size)
        assertEquals(53, VoiceCatalog.forFamily(all, "qwen").size)
        assertEquals(45, QwenRoles.shared.values.toSet().size)
        val renamed = VoiceCatalog.forFamily(all, "qwen")
        QwenRoles.shared.forEach { (id, preset) ->
            assertEquals(id, VoiceCatalog.resolveVoice(renamed, preset))
        }
        assertEquals(45, VoiceCatalog.forFamily(all, "qwen-clone").size)
        assertEquals(extra.map { it.id }.toSet(), QwenRoles.shared.keys)
        for (model in SpeechModel.entries.filter { it.isQwen }) {
            val choices = VoiceCatalog.forFamily(all, model.family)
            assertEquals(6100, VoiceCatalog.resolveVoice(choices, -1))
            assertEquals(extra.map { it.zh }, choices.take(45).map { it.name })
            for (voice in extra) {
                assertEquals(voice.id, VoiceCatalog.resolveVoice(choices, voice.id))
                assertTrue(VoiceCatalog.supports(voice.id, model.family))
                assertTrue(QwenRoles.speaker(voice.id).isNotBlank())
                assertEquals(voice.id, VoiceCatalog.browse(choices, VoiceCategory.SAVED,
                    setOf(voice.id), model.family).single().id)
            }
        }
        assertEquals(44, VoiceCatalog.forFamily(all, "kokoro").size)
        assertEquals(3, VoiceCatalog.forFamily(VoiceCatalog.items(true), "neutts").size)
    }

    @Test fun initialVoiceMatchesFirstPreviewAndRespectsSavedChoices() {
        for (model in SpeechModel.entries) {
            val items = VoiceCatalog.forFamily(VoiceCatalog.items(true), model.family)
            if (model.isClone) {
                assertTrue(items.isEmpty())
                continue
            }
            val first = VoiceCatalog.browse(items, VoiceCategory.ALL, emptySet(), model.family).first()
            if (model == SpeechModel.NEU) {
                assertEquals(6000, first.id)
                assertEquals(6000, VoiceCatalog.resolveVoice(items, 47))
                assertEquals(6001, VoiceCatalog.resolveVoice(items, 6001))
                continue
            }
            assertEquals(47, first.id)
            assertEquals(first.id, VoiceCatalog.resolveVoice(items, -1))
            assertEquals(45, VoiceCatalog.resolveVoice(items, 45))
            assertEquals(1011, VoiceCatalog.resolveVoice(items.filterNot { it.id == 47 }, -1))
            assertEquals(48, VoiceCatalog.resolveVoice(items.filter { it.id == 48 }, -1))
        }
        assertNull(VoiceCatalog.resolveVoice(emptyList(), -1))
    }

    @Test fun categoryFiltersUseSpeakerIdentity() {
        val saved = setOf(45, 5003, 1006)
        val kokoro = VoiceCatalog.items(true).filter { it.family == SpeechModel.KOKORO.family }
        val all = VoiceCatalog.browse(kokoro, VoiceCategory.ALL, saved)
        assertEquals(kokoro.toSet(), all.toSet())
        assertEquals(setOf(45, 1006), VoiceCatalog.browse(kokoro, VoiceCategory.SAVED, saved).map { it.id }.toSet())
        fun ids(category: VoiceCategory) = VoiceCatalog.byId.values.filter { it.matches(category, saved) }.map { it.id }.toSet()
        assertEquals((6100..6144).toSet(), ids(VoiceCategory.REPLICA))
        assertEquals(saved, ids(VoiceCategory.SAVED))
        assertEquals(setOf(5003, 5004, 6132, 6133, 6141), ids(VoiceCategory.DIALECT))
        assertEquals(setOf(5003, 5004), VoiceCatalog.voices.filter {
            it.matches(VoiceCategory.DIALECT, emptySet())
        }.map { it.id }.toSet())
        assertEquals(VoiceCatalog.byId.keys, ids(VoiceCategory.MEN) + ids(VoiceCategory.WOMEN))
        assertTrue((ids(VoiceCategory.MEN) intersect ids(VoiceCategory.WOMEN)).isEmpty())
        VoiceCategory.entries.forEach { assertTrue(it.name, ids(it).isNotEmpty()) }
    }

    @Test fun qwenSamplingPreservesOriginalSettingsAndShortPromptGuard() {
        fun options(mode: QwenSampling, model: SpeechModel = SpeechModel.Q17, line: String = "这是一段试听。") =
            qwenRequests(model, listOf(line), 45, mode).getJSONObject(0).getJSONObject("options")
        assertEquals(QwenSampling.DEFAULT, QwenSampling.from("unknown"))
        assertFalse(options(QwenSampling.DEFAULT).has("temperature"))
        assertEquals("0.70", options(QwenSampling.A).getString("temperature"))
        assertEquals("0.80", options(QwenSampling.B).getString("temperature"))
        assertEquals("0.92", options(QwenSampling.B).getString("top_p"))
        assertEquals("0.80", options(QwenSampling.A).getString("subtalker_temperature"))
        assertEquals("0.5", options(QwenSampling.B, SpeechModel.Q06, "谢谢").getString("temperature"))
    }

    @Test fun chunksPreferPunctuationAndPreserveUnicode() {
        val text = "汉".repeat(89) + "🌷" + "字".repeat(50) + "！" + "你".repeat(60)
        val chunks = speechChunks(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 90 && !it.last().isHighSurrogate() })
        assertTrue(chunks[1].endsWith("！"))
    }

    @Test(timeout = 2000L) fun longPunctuationAfterAnInitialSurrogateAlwaysAdvances() {
        val spoken = "🌷" + "汉".repeat(11)
        for (limit in listOf(54, 90)) {
            val chunks = speechChunks(spoken + "。".repeat(120) + "末尾", limit)
            assertEquals(spoken + "末尾", chunks.joinToString("").replace("。", ""))
            assertTrue(chunks.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        }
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

    @Test fun customSettingsRoundTripAndNeverConfuseReferenceTextWithSpeech() {
        val value = SpeechTuning(steps = 8, temperature = 65, seed = 17, topK = 40)
        assertEquals(value, SpeechTuning.decode(value.encode()))
        assertEquals(SpeechTuning(), SpeechTuning.decode(value.encode().replaceFirst("8,", "9,")))
        val root = java.nio.file.Files.createTempDirectory("voice-pair").toFile()
        try {
            File(root, "voice-6100.txt").writeText("参考原文。")
            val ref = File(root, "references/voice-6100.wav")
            ref.parentFile!!.mkdirs()
            ref.writeBytes(byteArrayOf(1))
            for (model in listOf(SpeechModel.BASE06, SpeechModel.BASE17)) {
                val quick = qwenRequests(model, listOf("用户文案。"), 6100, referenceDir = root,
                    fastPreview = true).getJSONObject(0)
                assertTrue(quick.getJSONObject("options").getBoolean("x_vector_only_mode"))
                assertFalse(quick.has("reference_text"))
                val full = qwenRequests(model, listOf("用户文案。"), 6100,
                    tuning = SpeechTuning(fastPreview = true), referenceDir = root).getJSONObject(0)
                assertFalse(full.getJSONObject("options").has("x_vector_only_mode"))
                assertEquals("参考原文。", full.getString("reference_text"))
                val item = qwenRequests(model, listOf("用户文案。"), 6100, QwenSampling.CUSTOM,
                    value, root).getJSONObject(0)
                assertEquals("参考原文。", item.getString("reference_text"))
                assertEquals("用户文案。", item.getString("text"))
                assertEquals(ref.absolutePath, item.getString("voice_ref"))
                assertEquals(17, item.getInt("seed"))
                val options = item.getJSONObject("options")
                assertFalse(options.has("speaker"))
                assertEquals("0.65", options.getString("temperature"))
                assertEquals("40", options.getString("top_k"))
            }
            val custom = qwenRequests(SpeechModel.Q17, listOf("用户文案。"), 6100).getJSONObject(0)
            assertFalse(custom.has("voice_ref"))
            assertEquals(QwenRoles.speaker(6100), custom.getJSONObject("options").getString("speaker"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun allDownloadsUsePinnedModelScopeFiles() {
        val manifest = JSONObject(File("src/main/assets/tts-models.json").readText())
        assertEquals(SpeechModel.downloads.map { it.id }.toSet(), manifest.keys().asSequence().toSet())
        for (model in SpeechModel.downloads) {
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
