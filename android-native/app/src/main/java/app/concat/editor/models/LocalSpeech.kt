// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import app.concat.editor.api.ModelInfo
import app.concat.editor.api.ModelsInfo
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    val artifact = Regex("""tuned\.gguf|ready|complete|preview\.pcm|input\.txt|requests\.json|load\.log|part(?:-[0-9]+)?\.wav|mix\.bin""")
    for (model in SpeechModel.entries) {
        val dir = File(root, model.id)
        if (java.nio.file.Files.isSymbolicLink(dir.toPath())) continue
        if (model == SpeechModel.BASE06) File(dir, "base.fp16.tmp").delete()
        for (work in dir.listFiles().orEmpty()) {
            if (!temporary.matches(work.name) || java.nio.file.Files.isSymbolicLink(work.toPath()) || !work.isDirectory) continue
            for (file in work.listFiles().orEmpty()) {
                if (artifact.matches(file.name) && file.isFile) file.delete()
            }
            work.delete() // succeeds only when empty
        }
    }
}

// A cold render may still run on a small device. Only keep its native model
// between requests when the device can also afford a speculative session.
internal fun canKeepQwenSession(total: Long, available: Long, threshold: Long, lowMemory: Boolean) =
    qwenIdleMs(total, available, threshold, lowMemory) > 0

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
    // Access and handoff to the first uncached batch are serialized with render/delete.
    private var pending: QwenWorker? = null
    private data class Panel(val model: SpeechModel, val gpu: Boolean) {
        var readAhead: Job? = null
    }
    private var panel: Panel? = null
    internal suspend fun activeWorker() = lock.withLock { pending?.takeIf { it.alive }?.work?.name }
    internal suspend fun readingWeights() = lock.withLock { panel?.readAhead?.isActive == true }
    internal suspend fun streamedBeforeCompletion() = lock.withLock { pending?.pcmBeforeCompletion == true }

    private fun worker(gpu: Boolean) = if (gpu) gpuWorker else File(context.applicationInfo.nativeLibraryDir, "libbkqwen.so")

    private fun releasePending() {
        val old = pending
        pending = null
        old?.close()
    }

    private fun canPreload(model: SpeechModel): Boolean {
        val ram = memory()
        return ram.canKeepSession() && (ram.availMem shr 20) >= model.freeMiB + 512
    }

    // Only the speculative path waits for sequential I/O. A foreground request
    // cancels it under the lock and can start a worker without waiting for the read.
    private suspend fun prepareWorker(owner: Panel) = coroutineScope {
        val model = owner.model
        val task = lock.withLock {
            if (panel !== owner || pending != null || !installed(model) || !canPreload(model)) return@coroutineScope
            val files = parts.getValue(model).filter { it.bytes >= (16L shl 20) }
                .map { File(folder(model), it.path) }
            launch {
                val start = SystemClock.elapsedRealtime()
                try {
                    val bytes = withTimeoutOrNull(15_000L) {
                        readQwenWeights(files, canContinue = { canPreload(model) })
                    }
                    val outcome = if (bytes == null) "timedOut" else "bytes=$bytes"
                    android.util.Log.d("LocalSpeech", "Read ahead ${model.id} $outcome ms=${SystemClock.elapsedRealtime() - start}")
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    android.util.Log.d("LocalSpeech", "Skipping optional weight read", e)
                }
            }.also { owner.readAhead = it }
        }
        task.join()
        lock.withLock {
            owner.readAhead = null
            if (!task.isCancelled && panel === owner && pending == null && installed(model) && canPreload(model)) {
                pending = QwenWorker.start(model, owner.gpu, folder(model), worker(owner.gpu), cores.coerceIn(1, 4))
            }
        }
    }

    // Keep the lease scoped to the visible sheet. An edit can re-arm an evicted
    // session, but an untouched sheet must never reload in an eviction loop.
    internal suspend fun preload(model: SpeechModel, gpu: Boolean, debounceMs: Long = 0, onIdle: () -> Unit = {},
                                 lastEdit: () -> Long = { 0L },
                                 onReady: () -> Unit = {}) = withContext(Dispatchers.IO) {
        if (!model.isQwen || (gpu && !gpuAvailable())) return@withContext
        val owner = Panel(model, gpu)
        try {
            lock.withLock {
                if (!installed(model)) return@withContext
                panel?.readAhead?.cancel()
                if (pending?.let { it.model != model || it.gpu != gpu || !it.alive } == true) releasePending()
                panel = owner
            }
            // A render during debounce can populate this lease. Never replace its worker.
            delay(debounceMs)
            prepareWorker(owner)
            var observed = lastEdit()
            var attempted = SystemClock.elapsedRealtime()
            var ready: QwenWorker? = null
            while (true) {
                delay(if (ready == null) 300L else 800L)
                val retry = lock.withLock {
                    if (panel !== owner) return@withContext
                    val child = pending
                    val now = SystemClock.elapsedRealtime()
                    val edit = lastEdit()
                    if (child != null) {
                        observed = edit
                        val ram = memory()
                        val loaded = child.loaded()
                        if (loaded && ready !== child) child.markReady()
                        val idle = ram.idleMs()
                        val expired = if (loaded) now - maxOf(child.lastUsed, edit) >= idle
                            else now - child.lastUsed >= 120_000L
                        if (!child.alive || idle == 0L || expired) releasePending()
                        else if (loaded && ready !== child) {
                            ready = child
                            onReady()
                        }
                    }
                    if (pending == null && ready != null) {
                        ready = null
                        onIdle()
                    }
                    child == null && edit > observed && now - attempted >= 5_000L
                }
                if (retry) {
                    prepareWorker(owner)
                    observed = lastEdit()
                    attempted = SystemClock.elapsedRealtime()
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (panel === owner) {
                        panel = null
                        releasePending()
                    }
                }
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
    private fun ActivityManager.MemoryInfo.idleMs() =
        qwenIdleMs(totalMem, availMem, threshold, lowMemory || activity.isLowRamDevice)
    private fun ActivityManager.MemoryInfo.canKeepSession() =
        canKeepQwenSession(totalMem, availMem, threshold, lowMemory || activity.isLowRamDevice)
    private val cores get() = Runtime.getRuntime().availableProcessors()

    fun recommendation(): SpeechModel {
        val ram = memory()
        return SpeechModel.recommend(ram.totalMem shr 20, ram.availMem shr 20, cores, activity.isLowRamDevice,
            qwenSupported, hasNeu)
    }

    private val parts by lazy {
        val catalog = JSONObject(context.assets.open("tts-models.json").bufferedReader().use { it.readText() })
        SpeechModel.downloads.filter {
            (!it.isQwen || qwenSupported) && (!it.isClone || hasReferences)
        }.associateWith { model ->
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

    private val hasReferences get() = neuPack?.let { pack ->
        pack.extras.isNotEmpty() && pack.extras.all { "references/voice-${it.id}.wav" in pack.index }
    } == true

    private fun folder(model: SpeechModel) = File(root, model.id)
    private fun stamp(files: List<Part>) = files.joinToString("\n") { it.path + " " + it.sha256 }
    @Volatile private var installingBase = false
    private fun installed(model: SpeechModel): Boolean {
        if (model == SpeechModel.BASE06 && installingBase) return false
        if (model == SpeechModel.NEU) return hasNeu
        val files = parts.getValue(model)
        val dir = folder(model)
        val marker = File(dir, ".ready")
        val saved = try { marker.readText() } catch (_: java.io.FileNotFoundException) { return false }
        if (saved != stamp(files)) return false
        return (model == SpeechModel.BASE06 && files.single().sha256 == CompactBase.SOURCE && CompactBase.installed(dir)) ||
            files.all { File(dir, it.path).length() == it.bytes }
    }

    internal suspend fun compactBase(progress: (Float) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val model = SpeechModel.BASE06
        changes.getValue(model).withLock {
            lock.withLock {
                check(installed(model))
                val dir = folder(model)
                if (panel?.model == model) panel?.readAhead?.cancel()
                if (pending?.model == model) releasePending()
                if (CompactBase.installed(dir)) true else {
                    qwenAudio.clear()
                    CompactBase.convert(dir, parts.getValue(model).single().sha256, progress)
                }
            }
        }
    }

    suspend fun append(info: ModelsInfo, zh: Boolean) = withContext(Dispatchers.IO) {
        val recommended = recommendation()
        val shared = neuPack?.extras?.size ?: 0
        val models = parts.entries.sortedByDescending { it.key.isClone }.map { (model, files) ->
            val hint = if (model.isQwen && !model.isClone && shared > 0) {
                if (zh) "预设音色 · $shared 款同名近似，其余保留原名"
                else "Presets with $shared approximate role matches"
            } else when (model) {
                SpeechModel.KOKORO -> if (zh) "轻量 · 8 款原声 + 36 款混合音色" else "Light · 8 original + 36 blended voices"
                SpeechModel.BASE06, SpeechModel.BASE17 ->
                    if (zh) "与 NeuTTS 共用录音和原文 · 音色复刻" else "Voice cloning with the same recordings as NeuTTS"
                SpeechModel.Q06 -> if (zh) "均衡 · 9 款原声 + 44 款混合音色" else "Balanced · 9 originals + 44 blends"
                SpeechModel.NEU -> error("Bundled model")
                SpeechModel.Q17 -> if (zh) "高性能手机 · 9 款原声 + 44 款混合音色" else "High-end · 9 originals + 44 blends"
            }
            val prefix = if (model != recommended) "" else if (zh) "本机推荐 · " else "Recommended · "
            val ready = installed(model)
            val compact = ready && model == SpeechModel.BASE06 && CompactBase.installed(folder(model))
            val label = if (compact) model.label + " · FP16" else model.label
            ModelInfo(model.id, label, prefix + hint, model.family, false,
                if (compact) CompactBase.SIZE else files.sumOf { it.bytes }, ready,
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
                if (panel?.model == model) panel?.readAhead?.cancel()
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
        if (model == SpeechModel.BASE06) File(dir, ".mixed-ready").delete()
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
        if (model == SpeechModel.BASE06) {
            lock.withLock {
                // Keep a recovery stamp for the verified original across process death,
                // but do not publish the model in this process until conversion ends.
                installingBase = true
                try {
                    File(dir, ".ready").writeText(stamp(files))
                    try {
                        CompactBase.convert(dir, files.single().sha256) { fraction ->
                            progress(ModelDownload((fraction * 1000).toLong(), 1000, false, compacting = true))
                        }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        android.util.Log.w("LocalSpeech", "Keeping original Base 0.6B pack", e)
                    }
                } finally {
                    installingBase = false
                }
            }
        } else File(dir, ".ready").writeText(stamp(files))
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
                       sampling: QwenSampling = QwenSampling.recommended(model), tuning: SpeechTuning = SpeechTuning(),
                       preview: Boolean = false, onPcm: (suspend (ByteArray) -> Unit)? = null,
                       progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(installed(model)) { if (zh) "请先下载模型" else "Download the model first" }
            panel?.readAhead?.cancel()
            val requestGpu = model.isQwen && (useGpu ?: gpuAvailable())
            renderWithFallback(requestGpu, onFallback) { gpu ->
                pending?.let {
                    if (it.model != model || it.gpu != gpu || !it.alive || !memory().canKeepSession()) releasePending()
                }
                if (gpu && !gpuAvailable()) throw QwenGpuFailure(IllegalStateException("Vulkan unavailable"))
                if (model.isQwen) qwenAudio.configure(gpu, sampling, tuning)
                val neuDir = folder(SpeechModel.NEU)
                if (model == SpeechModel.NEU || model.isClone) {
                    NeuWorker.prepare(context.assets, neuDir, checkNotNull(neuPack).index)
                }
                val program = if (model == SpeechModel.NEU) neuWorker else worker(gpu)
                val prepared = pending
                var reported = false
                val runtime = SpeechRuntime(folder(model), program, cores.coerceIn(1, 4), qwenAudio, gpu,
                    { actual ->
                        val fromPreload = actual.fromPreload && prepared != null && pending === prepared
                        if (fromPreload && !reported) { reported = true; onWarmStart() }
                        onExecution(actual.copy(fromPreload = fromPreload))
                    }, sampling, tuning, neuDir, preview && tuning.fastPreview && model.isClone,
                    if (preview && model.isQwen) onPcm else null,
                    takeWarm = { pending },
                    onStart = { pending = it }, onFailure = { releasePending() }) {
                    // A cache hit runs only Sonic and does not need RAM for the model.
                    val ram = memory()
                    check(!ram.lowMemory && (ram.availMem shr 20) >= model.freeMiB) {
                        if (zh) "当前可用内存不足，请关闭其他应用或选用更轻量的模型" else "Free up memory or select a lighter model"
                    }
                }
                var success = false
                try {
                    runtime.render(model, voice, text, speed, pitch, output, progress)
                    success = true
                } finally {
                    if (!success || panel != Panel(model, gpu) || !memory().canKeepSession()) releasePending()
                }
            }
        }
    }
}
