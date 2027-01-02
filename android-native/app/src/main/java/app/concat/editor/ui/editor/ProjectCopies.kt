// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal data class CopyEntry(
    val source: String, val text: String, val ref: String = "",
    val group: String = "", val episode: Int = 0,
) {
    val ai get() = source == "AI"
    val automatic get() = ref.startsWith("ai:") || ref.startsWith("v:")
    val external get() = source in setOf("素材", "字幕", "文本", "文案包")
    val label get() = when (source) {
        "AI" -> "AI 生成"
        "导入", "文案包" -> "TXT 导入"
        "字幕", "文本" -> "工程$source"
        else -> if (source.startsWith("版本 ")) "工程版本" else source
    }
    // Legacy rows are unique by exact text. Keep only a fingerprint for deletions.
    val key by lazy { fingerprint(text) }
    val rowId by lazy { if (external) "external:" + fingerprint("$source\u0000$ref\u0000$text") else key }
    val mirrorKey by lazy { "mirror:" + fingerprint(text.withoutCopyWraps()) }
}

private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal const val COPY_LIMIT = 65536
internal const val COPY_SEPARATOR = "<<<下一稿>>>"

internal fun candidateCopies(id: String, value: String): List<CopyEntry> =
    value.split(Regex("(?m)^\\s*$COPY_SEPARATOR\\s*$")).mapIndexedNotNull { index, part ->
        part.trim().takeIf { it.isNotEmpty() }?.let { CopyEntry("AI", it, "ai:$id:$index") }
    }

internal data class CopyBook(
    val rows: List<CopyEntry> = emptyList(),
    val groups: Map<String, Int> = emptyMap(),
    val excluded: Set<String> = emptySet(),
    val hidden: Set<String> = emptySet(),
) {
    fun create(name: String): CopyBook {
        require(name.isNotBlank() && name.length <= 24 && name !in listOf("全部分组", "未分组")) { "请换一个分组名" }
        require(name !in groups) { "已有同名分组" }
        return copy(groups = groups + (name to 0))
    }

    fun put(entry: CopyEntry, replace: CopyEntry? = null): CopyBook {
        require(entry.text.isNotBlank() && entry.text.length <= COPY_LIMIT) { "请填写 1 至 $COPY_LIMIT 字的文案" }
        require(!entry.external) { "请先复制文案" }
        val at = if (replace == null) -1 else rows.indexOf(replace)
        require(replace == null || at >= 0) { "文案已变动，请重新选择" }
        require(rows.none { it != replace && it.text == entry.text }) { "已有相同文案，请直接选择" }
        val group = entry.group
        require(group.isEmpty() || group in groups) { "找不到分组" }
        val number = when {
            group.isEmpty() -> 0
            replace?.group == group -> replace.episode
            else -> groups.getValue(group) + 1
        }
        val edited = replace != null && entry.text != replace.text
        val next = entry.copy(episode = number, ref = if (edited && entry.automatic) "" else entry.ref)
        val removed = if (replace == null) excluded else excluded + replace.key
        return copy(
            rows = if (at < 0) listOf(next) + rows else rows.toMutableList().apply { set(at, next) },
            groups = if (number == 0) groups else groups + (group to maxOf(number, groups.getValue(group))),
            excluded = removed - next.key - next.mirrorKey,
        )
    }

    fun saveExplicitly(entry: CopyEntry): CopyBook {
        val existing = rows.firstOrNull { it.text == entry.text }
        if (existing != null) {
            return if (existing.automatic) put(existing.copy(ref = ""), existing) else this
        }
        return if (entry.external) merge(listOf(entry.copy(source = "摘录")), false)
        else put(entry.copy(group = "", ref = if (entry.automatic) "" else entry.ref))
    }

    // A native history refresh must not undo a deletion or overwrite an edited copy.
    fun merge(items: List<CopyEntry>, history: Boolean): CopyBook {
        val seen = rows.mapTo(mutableSetOf()) { it.text }
        val added = items.filter {
            !it.external && it.text.isNotBlank() && it.text.length <= COPY_LIMIT &&
                (!history || it.key !in excluded) && seen.add(it.text)
        }.map { it.copy(group = "", episode = 0) }
        if (added.isEmpty()) return this
        return copy(rows = added + rows, excluded = excluded - added.flatMap { listOf(it.key, it.mirrorKey) }.toSet())
    }

    fun remove(entry: CopyEntry): CopyBook {
        if (entry.external) return copy(hidden = hidden + entry.rowId)
        require(entry in rows) { "文案已变动，请重新选择" }
        return copy(rows = rows - entry, excluded = excluded + entry.key + entry.mirrorKey)
    }

    fun restore(entry: CopyEntry, index: Int, external: List<CopyEntry> = emptyList()): CopyBook {
        if (entry.external) {
            // Migrate legacy text-only hides without restoring unrelated sources.
            val others = if (entry.key in hidden) external.filter { it.external && it.text == entry.text }
                .map { it.rowId } else emptyList()
            return copy(hidden = (hidden + others) - entry.key - entry.rowId)
        }
        require(rows.none { it.text == entry.text }) { "已有相同文案" }
        return copy(rows = rows.toMutableList().apply { add(index.coerceIn(0, size), entry) },
            excluded = excluded - entry.key - entry.mirrorKey)
    }

    fun encode(): String {
        val array = JSONArray()
        rows.forEach { array.put(JSONObject().put("text", it.text).put("source", it.source)
            .put("ref", it.ref).put("group", it.group).put("episode", it.episode)) }
        return JSONObject().put("format", 1).put("rows", array).put("groups", JSONObject(groups))
            .put("excluded", JSONArray(excluded)).put("hidden", JSONArray(hidden)).toString()
    }

    companion object {
        fun decode(raw: String): CopyBook {
            val legacy = raw.trimStart().startsWith("[")
            val obj = if (legacy) JSONObject() else JSONObject(raw).also { check(it.getInt("format") == 1) }
            val array = if (legacy) JSONArray(raw) else obj.getJSONArray("rows")
            val rows = List(array.length()) { index ->
                val item = array.getJSONObject(index)
                CopyEntry(item.getString("source"), item.getString("text"), item.optString("ref"),
                    item.optString("group"), item.optInt("episode"))
            }
            val groups = obj.optJSONObject("groups") ?: JSONObject()
            fun keys(name: String): Set<String> {
                val a = obj.optJSONArray(name) ?: return emptySet()
                return (0 until a.length()).mapTo(mutableSetOf()) { a.getString(it) }
            }
            // Older builds saved copies of some read-only sources without a source ID.
            return CopyBook(rows.map { if (it.external) it.copy(source = "摘录") else it }.distinctBy { it.text },
                groups.keys().asSequence().associateWith { groups.getInt(it) }, keys("excluded"), keys("hidden"))
        }
    }
}

// The renderer stores soft wraps as newlines in timeline titles. Collapse only
// their duplicate list representations, never mutate the original text or saved drafts.
internal fun String.withoutCopyWraps() = replace("\r", "").replace("\n", "")

// Only a timeline title can have soft wraps inserted by the renderer. A
// deliberate selection (or a filter change) must never fall back to another row.
internal fun timelineCopy(rows: List<CopyEntry>, text: String): CopyEntry? {
    if (text.isEmpty()) return null
    rows.firstOrNull { it.text == text }?.let { return it }
    val unwrapped = text.withoutCopyWraps()
    return rows.singleOrNull { !it.external && it.text.withoutCopyWraps() == unwrapped }
}

internal fun copyRows(book: CopyBook, external: List<CopyEntry>, group: String, source: String, query: String): List<CopyEntry> {
    val needle = query.trim()
    val saved = if (source.isEmpty()) book.rows.mapTo(HashSet()) { it.text.withoutCopyWraps() } else emptySet()
    val hiddenOnly = source == "已隐藏"
    fun isHidden(row: CopyEntry) = book.hidden.isNotEmpty() && (row.key in book.hidden || row.rowId in book.hidden)
    val items = if (hiddenOnly) external.asSequence().filter(::isHidden)
        else book.rows.asSequence() + external.asSequence().filter {
            !isHidden(it) && (source.isNotEmpty() ||
                ((book.excluded.isEmpty() || it.mirrorKey !in book.excluded) &&
                    (it.source != "文本" || it.text.withoutCopyWraps() !in saved)))
        }
    val filtered = items.filter {
        (group.isEmpty() || (if (group == "未分组") it.group.isEmpty() else it.group == group)) &&
            (source.isEmpty() || hiddenOnly || source == it.label) &&
            it.text.isNotBlank() && it.text.contains(needle, ignoreCase = true)
    }.distinctBy { if (hiddenOnly) it.rowId else it.text }.toList()
    return if (group.isEmpty()) filtered else filtered.sortedBy { it.episode }
}

internal data class UndoCopy(val row: CopyEntry, val index: Int, val chosen: Boolean)

/** All list mutations are serialized and become visible only after the atomic write. */
internal class ProjectCopies(path: String, private val scope: CoroutineScope) {
    private val file = AtomicFile(File(path, ".bkcut-copy-recent.json"))
    private val lock = Mutex()
    private var read = false
    private val data = MutableStateFlow(CopyBook())
    val book = data.asStateFlow()
    val problem = MutableStateFlow("")

    private var retired = false
    private val jobs = mutableSetOf<Job>()
    private val pendingUndo = MutableStateFlow<UndoCopy?>(null)
    val undo = pendingUndo.asStateFlow()
    private var expiry: Job? = null

    // Owned by the project rather than by a transient composition.
    fun offerUndo(action: UndoCopy?) {
        expiry?.cancel()
        pendingUndo.value = action
        expiry = if (action == null) null else scope.launch {
            delay(6000)
            pendingUndo.value = null
        }
    }

    private fun submit(action: suspend () -> Unit): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { action() }
        synchronized(jobs) { jobs.add(job) }
        job.invokeOnCompletion { synchronized(jobs) { jobs.remove(job) } }
        job.start()
        return job
    }

    suspend fun retire() {
        synchronized(jobs) { jobs.toList() }.joinAll()
        lock.withLock {
            retired = true
            data.value = CopyBook()
            offerUndo(null)
        }
    }

    fun load() = submit { change { it } }
    fun remember(entry: CopyEntry) = submit {
        if (!entry.external) change { it.merge(listOf(entry), history = true) }
    }
    suspend fun save(entry: CopyEntry): Boolean = change { it.saveExplicitly(entry) }
    fun merge(entries: List<CopyEntry>) = submit { change { it.merge(entries, history = true) } }

    suspend fun change(edit: (CopyBook) -> CopyBook): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                if (retired) return@withLock false
                if (!read) {
                    if (file.baseFile.isFile || File(file.baseFile.path + ".bak").isFile) {
                        data.value = CopyBook.decode(file.readFully().toString(Charsets.UTF_8))
                    }
                    read = true
                }
                val next = edit(data.value)
                if (next != data.value) {
                    val bytes = next.encode().toByteArray()
                    val out = file.startWrite()
                    try {
                        out.write(bytes)
                        file.finishWrite(out)
                    } catch (error: Exception) {
                        file.failWrite(out)
                        throw error
                    }
                    data.value = next
                }
                problem.value = ""
                true
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) {
                problem.value = e.message ?: "请检查输入的文案"
                false
            } catch (_: Exception) {
                problem.value = "无法读写工程文案，请检查存储空间"
                false
            }
        }
    }
}
