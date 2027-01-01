// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal enum class DownloadKind(val label: String) {
    SINGLE("单条"), PROFILE("主页"), TABLE("补下载"), PLAYER("浏览器")
}

internal enum class DownloadPhase {
    QUEUED, RUNNING, PAUSED, INTERRUPTED, FAILED, PUBLISHING
}

internal data class DownloadJob(
    val id: String,
    val group: String,
    val kind: DownloadKind,
    val key: String,
    val link: String,
    val phase: DownloadPhase = DownloadPhase.QUEUED,
    val percent: Int = -1,
    val message: String = "",
    val ready: String? = null,
    val origin: String = "",
    // group belongs to the service invocation. Keep the original batch through retries.
    val batch: String = group,
    val trace: String = id,
    val position: Int = 1,
    val attempt: Int = 0,
) {
    val platform get() = key.substringBefore('-').takeIf { s -> MaterialSite.entries.any { it.code == s } }
        ?: runCatching { MaterialSourceParser(link).site.code }.getOrDefault("ALL")
    val live get() = phase == DownloadPhase.QUEUED || phase == DownloadPhase.RUNNING
    val retryable get() = !live && ready == null && link.isNotBlank()
    val slot get() = key.ifBlank { link.ifBlank { id } }
    val status get() = when (phase) {
        DownloadPhase.QUEUED -> "排队中"
        DownloadPhase.RUNNING -> message.ifBlank { "正在解析" }
        DownloadPhase.PAUSED -> message.ifBlank { "已暂停" }
        DownloadPhase.INTERRUPTED -> "下载中断"
        DownloadPhase.FAILED -> message.ifBlank { "下载失败" }
        DownloadPhase.PUBLISHING -> "待核对原片"
    }

    fun encode() = JSONObject().put("id", id).put("group", group).put("kind", kind.name)
        .put("key", key).put("link", link).put("phase", phase.name).put("percent", percent)
        .put("message", message).put("ready", ready).put("origin",origin)
        .put("batch",batch).put("trace",trace).put("position",position).put("attempt",attempt).toString()

    companion object {
        fun decode(raw: String): DownloadJob {
            val o = JSONObject(raw)
            val id = o.getString("id")
            require(UUID.fromString(id).toString() == id)
            val key = o.getString("key")
            val link = o.getString("link")
            if (link.isNotEmpty()) {
                val parser = MaterialSourceParser(link)
                require(parser.publicDownloadLink() == link && parser.workKey == key)
            } else require(key.isEmpty())
            val phase = DownloadPhase.valueOf(o.getString("phase"))
            val ready = if (o.has("ready")) o.getString("ready") else null
            require((phase == DownloadPhase.PUBLISHING) == (ready != null))
            return DownloadJob(id, o.getString("group"), DownloadKind.valueOf(o.getString("kind")),
                key, link, phase, o.optInt("percent", -1), o.optString("message"), ready,o.optString("origin"),
                o.optString("batch",o.getString("group")),o.optString("trace",id),
                o.optInt("position",1),o.optInt("attempt",if (phase == DownloadPhase.QUEUED) 0 else 1))
        }
    }
}

// Never persist a playback URL, cookies, query parameters, a raw paste or a profile.
internal fun MaterialSourceParser.publicDownloadLink(): String {
    val path = page.path
    if (workKey.isNotBlank()) {
        if (site == MaterialSite.KS && path.startsWith("/fw/long-video/")) {
            return "https://v.m.chenzhongtech.com/fw/long-video/$workId"
        }
        if (site == MaterialSite.IG && path.matches(Regex(".*/(?:reels?|tv)/.*"))) {
            val type = if (path.contains("/tv/")) "tv" else "reel"
            return "https://www.instagram.com/$type/$workId/"
        }
        return site.canonicalWorkUrl(workId, path.contains("/note/") || path.contains("/slides/"))
    }
    val host = page.host.lowercase()
    val safe = when (host) {
        "v.kuaishou.com", "v.douyin.com" -> "/[A-Za-z0-9_-]{3,80}/?"
        "xhslink.com", "www.xhslink.com" -> "/(?:[a-z]/)?[A-Za-z0-9_-]{3,80}/?"
        "www.instagram.com", "instagram.com" -> "/share/(?:(?:reel|p)/)?[A-Za-z0-9_-]{3,80}/?"
        else -> return ""
    }
    return if (path.matches(Regex(safe))) "https://$host$path" else ""
}

internal data class DownloadRequest(
    val source: MaterialSourceParser,
    val expectedKey: String = "",
    val player: String? = null,
    val previousId: String? = null,
    val position: Int? = null,
    val batch: String? = null,
    val origin: String = "",
    val forceYtDlp: Boolean = false,
)

internal data class DownloadEdit(
    val put: List<DownloadJob> = emptyList(),
    val remove: Set<String> = emptySet(),
    val clearPending: String = "",
    val publish: JSONObject? = null,
    val complete: Boolean = false,
)

/** All admissions, binds and commits share one lock. No network or media decoding under the lock. */
internal class MaterialDownloads(
    private val root: () -> File,
    private val persist: (DownloadEdit) -> Unit,
) {
    private val state = MutableStateFlow<Map<String, DownloadJob>>(emptyMap())
    val jobs = state.asStateFlow()
    private val requests = mutableMapOf<String, DownloadRequest>()
    private val rows get() = state.value

    private fun change(edit: DownloadEdit) {
        persist(edit)
        val updated = rows.toMutableMap()
        for (id in edit.remove) {
            updated.remove(id)
            requests.remove(id)
        }
        for (job in edit.put) updated[job.id] = job
        state.value = updated
    }

    @Synchronized
    fun restore(previous: List<DownloadJob>) {
        check(rows.isEmpty())
        state.value = previous.associateBy { it.id }
        val interrupted = previous.filter { it.live }.map { job ->
            DownloadFiles(root(),job.id).discardStage()
            job.copy(phase = DownloadPhase.INTERRUPTED, message = "")
        }
        if (interrupted.isNotEmpty()) {
            runCatching { change(DownloadEdit(put = interrupted)) }.onFailure {
                state.value = rows + interrupted.associateBy { job -> job.id }
                MaterialDiagnostics.failure("download.interrupted", it)
            }
        }
        for (job in previous.filter { it.ready != null }) {
            runCatching { finishPublication(job) }.onFailure { MaterialDiagnostics.failure("download.recover", it) }
        }
    }

    @Synchronized
    fun admit(kind: DownloadKind, inputs: List<DownloadRequest>): List<DownloadJob> {
        val group = UUID.randomUUID().toString()
        val occupied = rows.values.associateBy { it.slot }
        val selected = hashSetOf<String>()
        val replaced = mutableSetOf<String>()
        val accepted = linkedMapOf<DownloadJob, DownloadRequest>()
        for ((index,input) in inputs.withIndex()) {
            val p = input.source
            if (input.expectedKey.isNotEmpty() && p.workKey != input.expectedKey)
                throw MaterialReasonException("补下载作品编号不一致")
            val job = DownloadJob(UUID.randomUUID().toString(), group, kind, p.workKey, p.publicDownloadLink(),origin=input.origin.ifEmpty { input.previousId?.let { rows[it]?.origin }.orEmpty() })
            val old = occupied[job.slot]
            if (input.previousId != null && (old?.id != input.previousId || old.link != job.link)) continue
            if (old != null && !old.retryable || !selected.add(job.slot)) continue
            if (old != null) replaced.add(old.id)
            val prior = old?.takeIf { input.previousId != null }
            accepted[job.copy(batch = prior?.batch ?: input.batch ?: group, trace = prior?.trace ?: job.id,
                position = prior?.position ?: input.position ?: (index+1), attempt = prior?.attempt ?: 0,
                kind = prior?.kind?.takeUnless { it == DownloadKind.PLAYER } ?: kind)] = input
        }
        if (accepted.isEmpty()) return emptyList()
        val jobs = accepted.keys.toList()
        change(DownloadEdit(put = jobs, remove = replaced))
        for ((job, input) in accepted) {
            requests[job.id] = input
            MaterialDiagnostics.event("download.queued", "batch=${traceId(job.batch)} task=${traceId(job.trace)} " +
                "attempt=${job.attempt+1} kind=${job.kind} work=${job.key} url=${input.source.diagnosticLink()}")
        }
        return jobs
    }

    @Synchronized
    fun begin(id: String): DownloadRequest? {
        val job = rows[id]?.takeIf { it.phase == DownloadPhase.QUEUED } ?: return null
        val input = requests[id] ?: return null
        change(DownloadEdit(put = listOf(job.copy(attempt = job.attempt + 1, phase = DownloadPhase.RUNNING))))
        return requests.remove(id) ?: input
    }

    @Synchronized
    fun bind(id: String, parser: MaterialSourceParser) {
        val job = active(id)
        val key = parser.workKey
        if (key.isEmpty() || job.key.isNotEmpty() && key != job.key)
            throw MaterialReasonException("作品编号不一致，已停止")
        if (job.key == key) return
        val other = rows.values.firstOrNull { it.key == key }
        if (other != null && !other.retryable) {
            change(DownloadEdit(remove = setOf(id)))
            throw MaterialReasonException("这条作品已在下载队列中")
        }
        change(DownloadEdit(put = listOf(job.copy(key = key, link = parser.publicDownloadLink())),
            remove = setOfNotNull(other?.id)))
    }

    @Synchronized
    fun progress(id: String, text: String, percent: Int) {
        val job = active(id)
        val next = job.copy(message = text, percent = percent)
        if (percent >= 0 && (job.percent < 0 || percent / 5 != job.percent / 5)) {
            change(DownloadEdit(put = listOf(next)))
        } else state.value = rows + (id to next)
    }

    @Synchronized
    fun pause(groups: Set<String>, site: MaterialSite? = null, reason: String = "", ids: Set<String>? = null) {
        val waiting = rows.values.filter {
            it.group in groups && (ids == null || it.id in ids) && it.phase == DownloadPhase.QUEUED &&
                (site == null || requests[it.id]?.source?.site == site)
        }
        if (waiting.isEmpty()) return
        change(DownloadEdit(put = waiting.map { it.copy(phase = DownloadPhase.PAUSED, message = reason) }))
        waiting.forEach { requests.remove(it.id) }
    }

    @Synchronized
    fun failed(id: String, reason: String) {
        val job = rows[id]?.takeIf { it.live } ?: return
        DownloadFiles(root(), id).discardStage()
        change(DownloadEdit(put = listOf(job.copy(phase = DownloadPhase.FAILED, message = reason))))
        requests.remove(id)
    }

    @Synchronized
    fun dismiss(id: String) {
        val job = rows[id]?.takeUnless { it.live || it.ready != null } ?: return
        change(DownloadEdit(remove = setOf(id), clearPending = job.key))
    }

    @Synchronized
    fun complete(id: String, key: String = "") {
        val job = active(id)
        require(job.key == key)
        change(DownloadEdit(remove = setOf(id), clearPending = key, complete = true))
    }

    @Synchronized
    fun publish(id: String, key: String, info: JSONObject) {
        val job = active(id)
        require(job.key == key && key.isNotEmpty())
        val ready = job.copy(phase = DownloadPhase.PUBLISHING, ready = info.toString(), message = "")
        // Keep observers in RUNNING until the index commit completes. Expose recovery
        // actions only if publication actually fails, never in the middle of a rename.
        persist(DownloadEdit(put = listOf(ready)))
        try {
            finishPublication(ready)
        } catch (failure: Exception) {
            state.value = rows + (id to ready)
            throw failure
        }
    }

    @Synchronized
    fun reconcile(id: String) {
        rows[id]?.takeIf { it.ready != null }?.let { finishPublication(it) }
    }

    private fun finishPublication(job: DownloadJob) {
        val info = JSONObject(requireNotNull(job.ready))
        val files = DownloadFiles(root(), job.id)
        files.publish(job.key, info)
        change(DownloadEdit(remove = setOf(job.id), clearPending = job.key, publish = info))
    }

    private fun active(id: String): DownloadJob =
        rows[id]?.takeIf { it.phase == DownloadPhase.RUNNING } ?: throw MaterialReasonException("下载任务已变化")
}
