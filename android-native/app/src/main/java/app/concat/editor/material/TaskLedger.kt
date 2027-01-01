// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import java.security.MessageDigest

internal enum class TaskEvent(val label: String, val receipt: Boolean = true) {
    QUEUED("排队中",false), RUNNING("下载中",false), PUBLISHING("核对原片",false),
    PAUSED("已暂停"), FAILED("失败"), INTERRUPTED("已中断"), DONE("已完成"),
    REMOVED("已移出"), CAPTURE("已收录"), PROBE("主页探测")
}

// Only this vocabulary can cross the diagnostic export boundary.
internal fun taskReason(text: String) = when {
    text.isBlank() || text == "-" -> "-"
    "仅显示公开作品" in text -> "仅显示公开作品"
    "未提供可下载" in text || "未提供视频地址" in text || "未解析到媒体" in text -> "未解析到媒体"
    "作品错误页" in text -> "作品错误页"
    "加载完成" in text || text == "加载超时" -> "加载超时"
    "网络" in text || "连接" in text || "超时" in text -> "网络异常"
    "HTTP 429" in text || "频繁" in text || "限流" in text || "要求稍后" in text -> "平台限流"
    "验证" in text || "登录" in text || "HTTP 401" in text -> "需登录或验证"
    "存储" in text || "空间" in text -> "检查存储"
    "主页已变化" in text || text == "主页变化" -> "主页变化"
    "未发现" in text || "新增" in text -> "无新增"
    "页尾" in text -> "到达页尾"
    "50 条" in text || text == "达到上限" -> "达到上限"
    "加载失败" in text -> "加载失败"
    "手动" in text -> "手动暂停"
    "离线导入" in text -> "离线导入"
    "主页收录" in text -> "主页收录"
    else -> "其他"
}

internal data class ImportCounts(val added:Int,val merged:Int,val duplicates:Int,val skipped:Int,val unresolved:Int) {
    fun encode() = JSONArray(listOf(added,merged,duplicates,skipped,unresolved))
    fun summary() = "新增 $added · 合并 $merged · 重复 $duplicates · 跳过 $skipped · 待解析 $unresolved"
}

internal fun traceId(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    .take(6).joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }

internal data class TaskRecord(
    val batch: String, val trace: String, val site: String, val position: Int,
    val attempt: Int, val event: TaskEvent, val reason: String, val time: Long = System.currentTimeMillis(),
    val counts: ImportCounts? = null
) {
    fun encode() = JSONArray(listOf(batch,trace,site,position,attempt,event.name,taskReason(reason),time,counts?.encode()))
    fun line() = listOf(time,traceId(batch),traceId(trace),site.takeIf { s -> MaterialSite.entries.any { it.code == s } }
        ?: "ALL",position,attempt,event.label,taskReason(reason)).joinToString("\t")
}

internal data class TaskLedger(
    val events: List<TaskRecord> = emptyList(),
    val receipts: List<TaskRecord> = events.asReversed().filter { it.event.receipt }.take(50),
) {
    fun export() = "BK CUT / Android / material-v1\ntime_ms\tbatch\ttask\tsite\tposition\tattempt\tstate\treason\n" +
        events.joinToString("\n") { it.line() }
    fun encode() = JSONArray().put(JSONArray(events.map { it.encode() }))
        .put(JSONArray(receipts.map { it.encode() })).toString()
    fun append(rows: List<TaskRecord>) = if (rows.isEmpty()) this else TaskLedger(
        (events+rows).takeLast(1000),
        (rows.asReversed().filter { it.event.receipt } + receipts).take(50)
    )
    fun edited(old: Map<String,DownloadJob>, edit: DownloadEdit): TaskLedger {
        fun DownloadJob.row(type: TaskEvent, note: String = "") =
            TaskRecord(batch,trace,platform,position,attempt,type,taskReason(note))
        val changes = buildList {
            for (job in edit.put) if (old[job.id]?.phase != job.phase) {
                add(job.row(TaskEvent.valueOf(job.phase.name),job.message))
            }
            for (id in edit.remove) {
                val job = old[id] ?: continue
                if (edit.put.any { it.trace == job.trace }) continue
                add(job.row(if (edit.complete || edit.publish != null) TaskEvent.DONE else TaskEvent.REMOVED))
            }
        }
        return append(changes)
    }
    companion object {
        const val KEY = "materialTaskEvents.v1"
        fun decode(raw: String?): TaskLedger {
            val arrays = JSONArray(raw ?: "[]")
            fun records(a: JSONArray) = (maxOf(0,a.length()-1000) until a.length()).map { i ->
                val r = a.getJSONArray(i)
                TaskRecord(r.getString(0),r.getString(1),r.getString(2),r.getInt(3),r.getInt(4),
                    TaskEvent.valueOf(r.getString(5)),taskReason(r.getString(6)),r.getLong(7),
                    r.optJSONArray(8)?.let { ImportCounts(it.getInt(0),it.getInt(1),it.getInt(2),it.getInt(3),it.getInt(4)) })
            }
            val first = arrays.optJSONArray(0)
            return if (first != null && (first.length() == 0 || first.optJSONArray(0) != null)) {
                require(arrays.length() == 2)
                TaskLedger(records(first), records(arrays.getJSONArray(1)).take(50))
            } else TaskLedger(records(arrays))
        }
    }
}
