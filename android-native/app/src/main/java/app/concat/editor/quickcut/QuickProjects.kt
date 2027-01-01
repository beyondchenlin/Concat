// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.quickcut

import app.concat.editor.ConcatApplication
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal const val QUICK_WIDTH = 1080
internal const val QUICK_HEIGHT = 1920

internal fun quickTextStyle(text: String, big: Boolean) =
    Commands.textStyle(text, if (big) 0.057 else 0.033, if (big) "#ffdf62" else "#ffffff", fontWeight = 900.0)
        .put("fontFamily", "BK Heavy").put("strokeWidth", if (big) 0.005 else 0.003)
        .put("strokeColor", "#172432").put("align", "center")

data class QuickEntry(
    val project: ProjectInfo,
    val pinned: Boolean = false,
    val favorite: Boolean = false,
    val sampleId: String = "",
) {
    val builtIn get() = sampleId == "initialized" || sampleId == "initialized-seven"
}

internal fun List<QuickEntry>.withoutQuick(path: String) =
    filterNot { it.project.path == path && !it.builtIn }

/** Match stored and incoming paths off the UI thread, including alias paths
 * supplied by intents or by the material library. Fail closed on IO errors. */
internal fun List<QuickEntry>.findProject(path: String): QuickEntry? {
    firstOrNull { it.project.path == path }?.let { return it }
    val actual = File(path).canonicalFile
    return firstOrNull { File(it.project.path).canonicalFile == actual }
}

internal fun projectCards(recent: List<ProjectInfo>, quick: List<QuickEntry>): List<ProjectInfo> =
    (recent + quick.map { it.project }).distinctBy { it.path }

internal fun quickCopyName(project: ProjectInfo, taken: Set<String>): String {
    val title = project.name.trim().replace(Regex("""( · 项目 [0-9]+)+$"""), "")
    val base = title.take(48).trimEnd { it.isHighSurrogate() }
        .map { if (it.isISOControl() || it in """<>:"/\|?*""") '-' else it }.joinToString("")
        .trim('.', ' ').ifBlank { "快剪" }
    return generateSequence(1) { it + 1 }.map { "$base · 项目 $it" }
        .first { it !in taken && !File(File(project.path).parentFile, it).exists() }
}

// The original installer wrote no type tag. Validate its media before claiming
// an old row, so a user project called 快剪一 remains removable.
internal fun isLegacySample(dir: File, title: String, oldTitle: String, media: String): Boolean {
    if (dir.name != oldTitle && dir.name != title &&
        !(dir.name.startsWith("$title ") && dir.name.removePrefix("$title ").toIntOrNull() != null)) return false
    return listOf("project.concat", "concat.json", "wolfcut.json").any { file ->
        val doc = File(dir, file)
        doc.isFile && doc.bufferedReader().use { reader ->
            val prefix = CharArray(128 * 1024)
            val length = reader.read(prefix)
            length > 0 && String(prefix, 0, length).contains("/quick-demo/$media")
        }
    }
}

internal fun readQuickEntries(raw: String): List<QuickEntry> {
    val array = JSONArray(raw)
    val seen = HashSet<String>()
    return buildList {
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            if (row.isNull("path")) continue
            val info = ProjectInfo.from(row)
            if (info.path.isBlank() || !seen.add(info.path)) continue
            add(QuickEntry(info, row.optBoolean("pin"), row.optBoolean("fav"), row.optString("sampleId")))
        }
    }.sortedByDescending { it.pinned }
}

internal fun hasProjectManifest(folder: File) =
    File(folder, "concat.json").isFile || File(folder, "wolfcut.json").isFile

// Check the bundled file once per profile and again if the file changes.
// Preview requests can arrive on every keystroke.
internal class ManagedFonts {
    private val checked = mutableMapOf<File, Pair<Long, Long>>()

    private fun digest(input: InputStream): ByteArray = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        while (true) {
            val n = it.read(buf)
            if (n < 0) break
            hash.update(buf, 0, n)
        }
        hash.digest()
    }

    @Synchronized
    fun prepare(target: File, asset: () -> InputStream) {
        val path = target.toPath()
        val exists = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        if (exists) {
            check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            val stamp = target.length() to target.lastModified()
            if (checked[target] == stamp) return
            if (digest(target.inputStream()).contentEquals(digest(asset()))) {
                checked[target] = stamp
                return
            }
        }
        val dir = checkNotNull(target.parentFile)
        check(dir.isDirectory || dir.mkdirs())
        val temp = File.createTempFile("quick-", ".part", dir)
        try {
            asset().use { input -> temp.outputStream().use { out ->
                check(input.copyTo(out) > 0)
                out.fd.sync()
            } }
            Files.move(temp.toPath(), path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            checked[target] = target.length() to target.lastModified()
        } finally {
            temp.delete()
        }
    }
}

class QuickProjects(private val app: ConcatApplication) {
    private val managedFonts = ManagedFonts()

    /** Materialize only the faces used by this profile, never all display fonts on launch. */
    @Synchronized
    fun fontCommand(family: String): JSONObject? {
        val file = TextFace.entries.firstOrNull { it.family == family && it.file.isNotEmpty() }?.file
            ?: return null
        val dir = File(app.profileTransfers.selectedForEngine().config, "fonts")
        val target = File(dir, "quick-v1-${file.substringAfterLast('/')}")
        managedFonts.prepare(target) { app.assets.open("quickcut/$file") }
        return JSONObject().put("op", "addFont").put("family", family).put("path", target.absolutePath)
    }

    private val prefs = app.requireWorkbench().getValue("quick-projects")
    private val mutex = Mutex()
    private val state = MutableStateFlow(runCatching { read() }.getOrDefault(emptyList()))
    val entries = state.asStateFlow()

    private fun read() = readQuickEntries(prefs.getString("list", null) ?: "[]")

    @Synchronized
    private fun update(installed: Sample? = null, transform: (List<QuickEntry>) -> List<QuickEntry>) {
        val rows = transform(state.value).sortedByDescending { it.pinned }
        if (installed == null && rows == state.value) return
        val array = JSONArray()
        for ((p, pin, fav, sampleId) in rows) array.put(JSONObject()
            .put("path", p.path).put("name", p.name).put("width", p.width).put("height", p.height)
            .put("rateNum", p.rateNum).put("rateDen", p.rateDen).put("openedAt", p.openedAt)
            .put("pin", pin).put("fav", fav).put("sampleId", sampleId))
        val edit = prefs.edit().putString("list", array.toString())
        if (installed != null) {
            check(edit.putBoolean(installed.flag, true).remove(installed.pending).commit()) { "快剪列表保存失败" }
        } else edit.apply()
        state.value = rows
    }

    private val deleting = mutableSetOf<String>()

    suspend fun entry(path: String) = withContext(Dispatchers.IO) { entries.value.findProject(path) }

    @Synchronized
    fun add(p: ProjectInfo): Boolean {
        if (p.path in deleting) return false
        update { (it + QuickEntry(p)).distinctBy { e -> e.project.path } }
        return true
    }

    suspend fun cancel(path: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val row = state.value.findProject(path) ?: return@withLock
            check(!row.builtIn) { "内置快剪不能取消" }
            val stored = row.project.path
            // Native recents are capped. Restore the project there before
            // dropping its only other route back into the editor.
            if (hasProjectManifest(File(stored)) && app.api.listProjects().none { it.path == stored }) {
                app.api.refreshRecentName(stored)
                check(app.api.listProjects().any { it.path == stored }) { "无法恢复到项目列表，已保留快剪" }
            }
            update { rows -> rows.withoutQuick(stored) }
        }
    }

    /** Recheck membership when the confirmation is accepted, not just when its menu opened. */
    suspend fun deleteOrdinary(path: String) = withContext(Dispatchers.IO + NonCancellable) {
        synchronized(this@QuickProjects) {
            check(state.value.none { it.project.path == path }) { "请先取消快剪，再删除工程" }
            check(deleting.add(path)) { "正在删除工程" }
        }
        try {
            val folder = File(path)
            val canonical = folder.canonicalFile.toPath()
            check(entries.value.none { File(it.project.path).canonicalFile.toPath().startsWith(canonical) }) {
                "快剪工程受到保护"
            }
            runCatching { app.api.close(path, save = false) }
            check(folder.deleteRecursively()) { "无法删除工程，请重试" }
        } finally {
            synchronized(this@QuickProjects) { deleting.remove(path) }
        }
    }

    /** All editor routes, including appending material, must fork before the first edit. */
    suspend fun editablePath(path: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val row = state.value.findProject(path) ?: return@withLock path
            val names = app.api.listProjects().map { it.name }.toSet()
            val copy = app.api.duplicateProject(row.project.path, quickCopyName(row.project, names))
            check(copy.path.isNotBlank() && state.value.findProject(copy.path) == null) { "新建快剪项目失败" }
            copy.path
        }
    }
    fun refresh(list: List<ProjectInfo>) = update { rows ->
        rows.map { e -> list.find { it.path == e.project.path }?.let { e.copy(project = it) } ?: e }
    }
    fun change(entry: QuickEntry) = update { rows ->
        rows.map { if (it.project.path == entry.project.path) it.copy(pinned = entry.pinned, favorite = entry.favorite) else it }
    }
    fun move(entry: QuickEntry, delta: Int) = update { rows ->
        val i = rows.indexOf(entry)
        if (i < 0 || rows.getOrNull(i + delta)?.pinned != entry.pinned) rows
        else rows.toMutableList().apply { add(i + delta, removeAt(i)) }
    }

    // Retain the original install keys and recover missing built-ins in a new folder.
    private enum class Sample(val title: String, val oldTitle: String, val flag: String, val pending: String) {
        Single("快剪一", "晴日 · 快剪示例", "initialized", "pending"),
        Seven("快剪二", "晴日 · 七镜头", "initialized-seven", "pending-seven"),
    }

    suspend fun initialize() = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            for (sample in Sample.entries) {
                val previous = state.value.firstOrNull { it.sampleId == sample.flag }
                if (previous != null && hasProjectManifest(File(previous.project.path))) continue
                val legacy = if (previous == null && prefs.getBoolean(sample.flag, false)) {
                    state.value.firstOrNull {
                        !it.builtIn && File(it.project.path).parentFile == app.projectsDir &&
                            isLegacySample(File(it.project.path), sample.title, sample.oldTitle,
                                if (sample == Sample.Single) "day.mp4" else "shot-1.mp4")
                    }
                } else null
                if (legacy != null) {
                    update(installed = sample) { rows ->
                        rows.map { if (it.project.path == legacy.project.path) it.copy(sampleId = sample.flag) else it }
                    }
                } else install(sample)
            }
            if (!prefs.getBoolean("short-names-v1", false)) {
                for (sample in Sample.entries) migrateName(sample)
                prefs.edit().putBoolean("short-names-v1", true).apply()
            }
        }
    }

    private suspend fun migrateName(sample: Sample) {
        val path = File(app.projectsDir, sample.oldTitle).absolutePath
        val entry = state.value.firstOrNull {
            it.project.path == path && it.project.name == sample.oldTitle
        } ?: return
        if (!hasProjectManifest(File(path))) return
        val current = app.api.open(path)
        try {
            if (current.name != sample.oldTitle ||
                current.media.none { File(it.path).parentFile == File(app.filesDir, "quick-demo") }) return
            app.api.rename(path, sample.title)
        } finally {
            app.api.close(path, save = false)
        }
        app.api.refreshRecentName(path)
        refresh(listOf(entry.project.copy(name = sample.title)))
    }

    private suspend fun install(sample: Sample) {
        val api = app.api
        val seven = sample == Sample.Seven
        val duration = if (seven) 35.0 else 8.0
        val pictures = if (seven) (1..7).map { "shot-$it.mp4" } else listOf("day.mp4")
        val audio = if (seven) listOf("voice-35.m4a", "sun-35.m4a") else listOf("voice.m4a", "sun.m4a")
        val folder = File(app.filesDir, "quick-demo").apply { mkdirs() }
        for (name in pictures + audio) {
            val dest = File(folder, name)
            val temp = File(folder, "$name.tmp")
            app.assets.open("quickcut/$name").use { input ->
                temp.outputStream().use { input.copyTo(it) }
            }
            check(temp.renameTo(dest)) { "示例素材写入失败" }
        }
        val title = sample.title
        val pending = prefs.getString(sample.pending, null)?.let(::File)?.takeIf {
            it.parentFile == app.projectsDir && hasProjectManifest(it)
        }
        val name = pending?.name ?: generateSequence(1) { it + 1 }.map { if (it == 1) title else "$title $it" }
            .first { !File(app.projectsDir, it).exists() }
        val path = pending?.absolutePath ?: api.createProject(app.projectsDir.absolutePath, name, QUICK_WIDTH, QUICK_HEIGHT, 30)
        try {
            if (pending == null) check(prefs.edit().putString(sample.pending, path).commit())
            val current = api.open(path)
            // A crash may have happened after saving the document but before saving the list.
            // Never append the example again or overwrite work added during recovery.
            if (pending != null && (current.clips.isNotEmpty() || current.media.isNotEmpty() || current.name != name)) {
                api.close(path, save = false)
                val saved = ProjectInfo(path, current.name, current.width, current.height, current.rateNum, current.rateDen, 0)
                registerSample(sample, saved)
                return
            }
            api.apply(path, checkNotNull(fontCommand("BK Heavy")))
            suspend fun media(file: String) = checkNotNull(api.import(path, File(folder, file).path).createdId)
            suspend fun lane(bottom: Boolean) = checkNotNull(api.apply(path, Commands.addTrack(bottom)).createdId)
            val base = api.apply(path, Commands.addClipsInSequence(pictures.map { media(it) }, 0.0))
            // Trim only unused starter lanes in the newly created example.
            for (track in base.tracks.filter { t -> base.clips.none { it.trackId == t.id } }) {
                api.apply(path, JSONObject().put("op", "removeTrack").put("trackId", track.id))
            }
            for (file in audio) {
                val sound = api.apply(path, Commands.addClip(media(file), lane(true), 0.0, false))
                if (file == audio.last()) api.apply(path, Commands.updateClip(checkNotNull(sound.createdId), JSONObject().put("volume", 0.18)))
            }
            val title = api.apply(path, Commands.addTextClip(0.0, quickTextStyle("晴日漫游", true), duration, lane(false)))
            api.apply(path, Commands.setClipTransform(checkNotNull(title.createdId), 1.0, 0.0, -0.26, 0.0))
            val firstCut = if (seven) 10.0 else 2.4
            val secondCut = if (seven) 25.0 else 4.6
            fun cue(text: String, start: Double, end: Double) = JSONObject()
                .put("text", text).put("start", start).put("duration", end - start)
            val cues = JSONArray()
                .put(cue("留住今天的好心情", 0.0, firstCut))
                .put(cue("轻点画面，替换素材", firstCut, secondCut))
                .put(cue("再改一改标题，分享你的故事", secondCut, duration))
            val placed = api.apply(path, JSONObject().put("op", "placeCaptions")
                .put("cues", cues)
                .put("look", JSONObject().put("style", quickTextStyle("", false)).put("offsetY", 0.28)))
            check(placed.clips.count { it.caption } == 3) { "示例字幕创建失败" }
            runCatching {
                // The initial frames are known. Avoid opening two GPU preview
                // sessions on first launch. The editor refreshes cards on exit.
                val cover = if (seven) "cover-two.png" else "cover-one.png"
                app.assets.open("quickcut/$cover").use { input ->
                    File(path, ".concat-thumb.png").outputStream().use { input.copyTo(it) }
                }
                File(path, ".concat-card.json").writeText(JSONObject().put("duration", duration).toString())
            }
            api.close(path, save = true)
        } catch (e: Throwable) {
            runCatching { api.close(path, save = false) }
            throw e
        }
        registerSample(sample, ProjectInfo(path, name, QUICK_WIDTH, QUICK_HEIGHT, 30, 1, 0))
    }

    private fun registerSample(sample: Sample, info: ProjectInfo) {
        update(installed = sample) { rows ->
            rows.filterNot { it.sampleId == sample.flag || it.project.path == info.path } +
                QuickEntry(info, sampleId = sample.flag)
        }
    }
}
