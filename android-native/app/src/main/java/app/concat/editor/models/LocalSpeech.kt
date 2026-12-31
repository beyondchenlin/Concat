// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import app.concat.editor.api.ModelInfo
import app.concat.editor.api.ModelsInfo
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private data class Part(val path: String, val bytes: Long, val sha256: String, val url: URL)

/** A cancelled Job alone cannot wake a blocking HTTP read. Disconnect off the UI thread. */
internal suspend fun <T> cancellableTransfer(disconnect: () -> Unit, read: () -> T): T =
    coroutineScope {
        val transfer = currentCoroutineContext()
        val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!transfer.isActive) runCatching { disconnect() }
            }
        }
        try {
            transfer.ensureActive()
            read()
        } catch (failure: Exception) {
            transfer.ensureActive() // A disconnect caused by Pause is not a network failure.
            throw failure
        } finally {
            watcher.cancel()
            if (transfer.isActive) disconnect()
        }
    }

// Previous processes may have been killed without running finally. Only remove
// the specific scratch files we create, never follow links or touch model data.
internal fun cleanSpeechScratch(root: File) {
    val take = Regex("""speech--?[0-9]+\.wav""")
    for (file in root.listFiles().orEmpty()) {
        if (take.matches(file.name) && !java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isFile) file.delete()
    }
    val temporary = Regex("""(?:render|qwen)-[0-9]+""")
    val artifact = Regex("""input.txt|requests\.json|load\.log|part(?:-[0-9]+)?\.wav|mix\.bin""")
    for (model in SpeechModel.entries) {
        val dir = File(root, model.id)
        if (java.nio.file.Files.isSymbolicLink(dir.toPath())) continue
        for (work in dir.listFiles().orEmpty()) {
            if (!temporary.matches(work.name) || java.nio.file.Files.isSymbolicLink(work.toPath()) || !work.isDirectory) continue
            for (file in work.listFiles().orEmpty()) {
                if (artifact.matches(file.name) && file.isFile) file.delete()
            }
            work.delete() // succeeds only when empty
        }
    }
}

class LocalSpeech(private val context: Context) {
    private val root by lazy {
        File(context.noBackupFilesDir, "speech").apply {
            mkdirs()
            cleanSpeechScratch(this)
        }
    }
    private val lock = Mutex()
    internal fun newTake(): File = File.createTempFile("speech-", ".wav", root)
    private val qwenAudio = QwenAudioCache()
    private val gpuWorker get() = File(context.applicationInfo.nativeLibraryDir, "libbkqwenvk.so")
    private val probeLock = Mutex()
    private var gpuDetected: Boolean? = null
    private var cacheUsesGpu = false
    private var cachedSampling = QwenSampling.DEFAULT
    // Access and handoff to the first uncached batch are serialized with render/delete.
    private var pending: QwenWorker? = null
    private fun worker(gpu: Boolean) = if (gpu) gpuWorker else File(context.applicationInfo.nativeLibraryDir, "libbkqwen.so")

    private fun releasePending() {
        val old = pending
        pending = null
        old?.close()
    }

    internal suspend fun preload(model: SpeechModel, gpu: Boolean, onReady: () -> Unit = {}) =
        withContext(Dispatchers.IO) {
            if (!model.isQwen || (gpu && !gpuAvailable())) return@withContext
            var owned: QwenWorker? = null
            try {
                // Give the previous selection a moment to stop its worker. Never queue
                // a speculative load behind a long render.
                val child = withTimeoutOrNull(2_000) {
                    lock.withLock {
                        if (!installed(model)) return@withLock null
                        releasePending()
                        currentCoroutineContext().ensureActive()
                        val ram = memory()
                        if (ram.lowMemory || (ram.availMem shr 20) < model.freeMiB + 256) return@withLock null
                        QwenWorker.start(model, gpu, folder(model), worker(gpu), cores.coerceIn(1, 4)).also {
                            pending = it
                            owned = it
                        }
                    }
                } ?: return@withContext
                var loaded = false
                var deadline = android.os.SystemClock.elapsedRealtime() + 120_000
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    delay(if (loaded) 800L else 150L)
                    lock.withLock {
                        if (pending !== child || !child.alive || memory().lowMemory) return@withContext
                        if (!loaded && child.loaded()) {
                            loaded = true
                            deadline = android.os.SystemClock.elapsedRealtime() + 60_000
                            onReady()
                        }
                    }
                }
            } catch (_: Exception) {
                // Preloading is optional. A normal render still has its own launch and fallback.
                currentCoroutineContext().ensureActive()
            } finally {
                if (owned != null) withContext(NonCancellable) {
                    lock.withLock { if (pending === owned) releasePending() }
                }
            }
        }

    suspend fun gpuAvailable(): Boolean = withContext(Dispatchers.IO) {
        probeLock.withLock {
            gpuDetected ?: try {
                (qwenSupported && probeVulkan(gpuWorker, context.cacheDir)).also { gpuDetected = it }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                false
            }
        }
    }
    private val changes = SpeechModel.entries.associateWith { Mutex() }
    private val qwenSupported = Build.VERSION.SDK_INT >= 28
    private val activity = context.getSystemService(ActivityManager::class.java)
    private fun memory() = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }
    private val cores get() = Runtime.getRuntime().availableProcessors()

    fun recommendation(): SpeechModel {
        val ram = memory()
        return SpeechModel.recommend(ram.totalMem shr 20, ram.availMem shr 20, cores, activity.isLowRamDevice,
            qwenSupported, hasNeu)
    }

    private val parts by lazy {
        val catalog = JSONObject(context.assets.open("tts-models.json").bufferedReader().use { it.readText() })
        SpeechModel.downloads.filter { !it.isQwen || qwenSupported }.associateWith { model ->
            val items = catalog.getJSONArray(model.id)
            List(items.length()) { index ->
                val item = items.getJSONObject(index)
                val url = URL(item.getString("modelscope"))
                require(url.protocol == "https" && url.host == "modelscope.cn")
                Part(item.getString("path"), item.getLong("bytes"), item.getString("sha256"), url)
            }
        }
    }

    private val neuWorker get() = File(context.applicationInfo.nativeLibraryDir, "libbkneu.so")
    private class NeuPack(val index: Map<String, String>, val extras: List<VoiceProfile>)
    private val neuPack by lazy {
        if (!neuWorker.canExecute()) null else try {
            val index = NeuWorker.readIndex(context.assets)
            val samples = context.assets.list("neutts-samples").orEmpty().toSet()
            NeuPack(index, VoiceCatalog.availableReplicas(index.keys, samples))
        } catch (e: Exception) {
            android.util.Log.w("LocalSpeech", "Skipping invalid optional NeuTTS pack", e)
            null
        }
    }
    private val hasNeu get() = neuPack != null

    private fun folder(model: SpeechModel) = File(root, model.id)
    private fun stamp(files: List<Part>) = files.joinToString("\n") { it.path + " " + it.sha256 }
    private fun installed(model: SpeechModel): Boolean {
        if (model == SpeechModel.NEU) return hasNeu
        val files = parts.getValue(model)
        val dir = folder(model)
        val marker = File(dir, ".ready")
        val saved = try { marker.readText() } catch (_: java.io.FileNotFoundException) { return false }
        return saved == stamp(files) && files.all { File(dir, it.path).length() == it.bytes }
    }

    suspend fun append(info: ModelsInfo, zh: Boolean) = withContext(Dispatchers.IO) {
        val recommended = recommendation()
        val models = parts.map { (model, files) ->
            val hint = when (model) {
                SpeechModel.KOKORO -> if (zh) "轻量 · 8 款原声 + 36 款混合音色" else "Light · 8 original + 36 blended voices"
                SpeechModel.Q06 -> if (zh) "均衡 · 9 款原声 + 44 款混合音色" else "Balanced · 9 originals + 44 blends"
                SpeechModel.NEU -> error("Bundled model")
                SpeechModel.Q17 -> if (zh) "高性能手机 · 9 款原声 + 44 款混合音色" else "High-end · 9 originals + 44 blends"
            }
            val prefix = if (model != recommended) "" else if (zh) "本机推荐 · " else "Recommended · "
            val ready = installed(model)
            ModelInfo(model.id, model.label, prefix + hint, model.family, false, files.sumOf { it.bytes }, ready,
                model == recommended, if (ready) 0L else files.sumOf { File(folder(model), it.path).length() })
        }
        val voices = VoiceCatalog.items(zh, neuPack?.extras.orEmpty()).filter { hasNeu || it.family != SpeechModel.NEU.family }
        val count = voices.count { it.family == SpeechModel.NEU.family }
        val bundled = if (hasNeu) listOf(ModelInfo(SpeechModel.NEU.id, SpeechModel.NEU.label,
            if (zh) "本机推荐 · 内置 $count 款中文音色 · CPU 离线生成" else "Recommended · $count Mandarin voices · Offline CPU",
            SpeechModel.NEU.family, false, 0L, true, recommended == SpeechModel.NEU)) else emptyList()
        info.copy(speech = bundled + models + info.speech, voices = info.voices + voices)
    }

    suspend fun delete(model: SpeechModel) = withContext(Dispatchers.IO) {
        changes.getValue(model).withLock {
            lock.withLock {
                if (pending?.model == model) releasePending()
                if (model.isQwen) qwenAudio.clear()
                check(folder(model).deleteRecursively())
            }
        }
    }

    suspend fun download(model: SpeechModel, zh: Boolean, progress: (ModelDownload) -> Unit) = withContext(Dispatchers.IO) {
        changes.getValue(model).withLock { install(model, zh, progress) }
    }

    private suspend fun install(model: SpeechModel, zh: Boolean, progress: (ModelDownload) -> Unit) {
        val files = parts.getValue(model)
        val dir = folder(model)
        if (installed(model)) return
        dir.mkdirs()
        File(dir, ".ready").delete()
        val total = files.sumOf { it.bytes }
        val pending = files.sumOf { (it.bytes - File(dir, it.path).length()).coerceAtLeast(0L) }
        check(dir.usableSpace > pending + (128L shl 20)) { if (zh) "存储空间不足，请清理后重试" else "Insufficient storage" }
        var done = 0L
        for (file in files) {
            val target = File(dir, file.path)
            target.parentFile!!.mkdirs()
            fetch(file, target) { bytes -> progress(ModelDownload(done + bytes, total, false)) }
            done += file.bytes
        }
        currentCoroutineContext().ensureActive()
        File(dir, ".ready").writeText(stamp(files))
    }

    // The directory is unusable until every file matches the bundled manifest.
    // Rehash any partial prefix on resume, including files completed before a process restart.
    private suspend fun fetch(part: Part, target: File, progress: (Long) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        if (target.length() > part.bytes) target.delete()
        var offset = target.length()
        val coroutine = currentCoroutineContext()
        if (offset > 0) target.inputStream().use { input ->
            while (true) {
                coroutine.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        progress(offset)
        if (offset < part.bytes) {
            coroutine.ensureActive()
            val connection = part.url.openConnection() as HttpsURLConnection
            cancellableTransfer(connection::disconnect) {
                connection.connectTimeout = 20000
                connection.readTimeout = 45000
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-")
                when (val status = connection.responseCode) {
                    200 -> { offset = 0; digest.reset() }
                    206 -> check(connection.getHeaderField("Content-Range")?.startsWith("bytes " + offset + "-") == true)
                    else -> throw IOException("ModelScope HTTP " + status + " · " + part.path)
                }
                connection.inputStream.use { input ->
                    java.io.FileOutputStream(target, offset > 0).buffered(buffer.size).use { out ->
                        var reported = offset
                        while (true) {
                            coroutine.ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            offset += n
                            check(offset <= part.bytes)
                            out.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            if (offset - reported >= 512 * 1024) { progress(offset); reported = offset }
                        }
                    }
                }
            }
        }
        if (offset != part.bytes) throw IOException("ModelScope · " + part.path + " · " + offset + "/" + part.bytes)
        if (digest.digest().joinToString("") { "%02x".format(it) } != part.sha256) {
            target.delete()
            throw IOException("ModelScope SHA-256 · " + part.path)
        }
        progress(offset)
    }

    suspend fun render(model: SpeechModel, voice: Int, text: String, speed: Float, pitch: Float,
                       output: File, zh: Boolean, useGpu: Boolean? = null, onFallback: () -> Unit = {},
                       onWarmStart: () -> Unit = {}, onExecution: (SpeechExecution) -> Unit = {},
                       sampling: QwenSampling = QwenSampling.DEFAULT,
                       progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(installed(model)) { if (zh) "请先下载模型" else "Download the model first" }
            val requestGpu = model.isQwen && (useGpu ?: gpuAvailable())
            renderWithFallback(requestGpu, onFallback) { gpu ->
                pending?.let {
                    if (it.model != model || it.gpu != gpu || !it.alive || memory().lowMemory) releasePending()
                }
                if (gpu && !gpuAvailable()) throw QwenGpuFailure(IllegalStateException("Vulkan unavailable"))
                if (model.isQwen && (cacheUsesGpu != gpu || cachedSampling != sampling)) {
                    qwenAudio.clear()
                    cacheUsesGpu = gpu
                    cachedSampling = sampling
                }
                val program = if (model == SpeechModel.NEU) {
                    NeuWorker.prepare(context.assets, folder(model), checkNotNull(neuPack).index)
                    neuWorker
                } else worker(gpu)
                val runtime = SpeechRuntime(folder(model), program, cores.coerceIn(1, 4), qwenAudio, gpu, onExecution, sampling,
                    takeWarm = {
                        pending?.let { child ->
                            // Check pressure again at handoff. The resident weights already
                            // count against availMem, so only cold starts need the full budget.
                            if (memory().lowMemory) {
                                releasePending()
                                null
                            } else {
                                onWarmStart()
                                pending = null
                                child
                            }
                        }
                    }) {
                    // A cache hit runs only Sonic and does not need RAM for the model.
                    val ram = memory()
                    check(!ram.lowMemory && (ram.availMem shr 20) >= model.freeMiB) {
                        if (zh) "当前可用内存不足，请关闭其他应用或选用更轻量的模型" else "Free up memory or select a lighter model"
                    }
                }
                runtime.render(model, voice, text, speed, pitch, output, progress)
            }
        }
    }
}
