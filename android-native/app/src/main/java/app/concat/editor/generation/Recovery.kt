// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal class LostAuthorization : IllegalStateException("原授权已失效，无法查询电脑上的任务。可删除本机记录。")
internal class InvalidResult(cause:Exception) : IllegalStateException(
    cause.message?.takeIf { cause is IllegalArgumentException || cause is IllegalStateException }
        ?: "电脑返回的结果格式无效",cause)

internal fun authorizationFailure(e:Exception) = e is LostAuthorization ||
    e is Refusal && e.status in listOf(401,403)

internal fun JSONObject.retire(pin:String, account:String) {
    optJSONObject("jobs")?.items()?.filter { it.str("pin")==pin && it.str("account")==account }?.forEach {
        it.remove("ack")
        if(it.unfinished())it.put("state","授权失效").put("error",LostAuthorization().message)
    }
}

internal fun JSONObject.checkApproved(current:JSONObject) {
    check(sameSource(current) && str("session")==current.str("session") && str("at")==current.str("at")) {
        "工程或片段已变动，请重新确认"
    }
}

// Never promote estimated/invalid timings. Full text is still useful to the caller.
internal fun receivedState(kind:String,payload:JSONObject?,duration:Double):String {
    if(kind=="tts")return "已接收"
    require(payload!=null && payload.opt("text") is String && payload.str("text").isNotBlank()) {
        "没有识别到语音，请检查选段"
    }
    if(kind=="text")return "全文"
    return try {
        validatedSegments(payload,duration)
        "待校对"
    } catch(_:Exception) {
        payload.remove("segments")
        "仅全文"
    }
}

// Called once, before any download can be dispatched in this process.
// A completed wave is retained only if its manifest was journaled.
internal fun cleanDownloads(dir:File,db:JSONObject) {
    dir.listFiles()?.forEach { f ->
        val id=f.nameWithoutExtension
        if(runCatching { UUID.fromString(id).toString()==id }.getOrDefault(false) && f.isFile) {
            val task=db.optJSONObject("jobs")?.optJSONObject(id)
            if(f.extension=="part" || f.extension=="wav" && task?.has("manifest")!=true) f.delete()
        }
    }
}

internal fun JSONObject.ids(key:String):Set<String> {
    val array=optJSONArray(key) ?: return emptySet()
    return (0 until array.length()).map { array.getString(it) }.toSet()
}

// A track may outlive the titles on it. IDs must all still refer to our
// captions on that track. Never complete on the strength of a lane ID alone.
internal fun recoverCaptionTrack(task:JSONObject, clips:List<Clip>):String? {
    val titles=task.ids("titles")
    val target=task.str("target")
    val existing=clips.filter { it.id in titles }
    if(existing.isNotEmpty()) {
        val lane=existing.map { it.trackId }.distinct().singleOrNull()
        check(lane!=null && existing.size==titles.size && (target.isEmpty() || lane==target)
            && existing.all { it.caption && it.kind==ClipKind.Text }) { "字幕已部分变更，请在时间线核对" }
        return lane
    }
    if(task.has("priorCaptions")) {
        val prior=task.ids("priorCaptions")
        check(clips.none { it.caption && it.id !in prior || target.isNotEmpty() &&
            it.trackId==target && it.kind==ClipKind.Text && it.id !in prior }) {
            "发现待核对的字幕或文字，请先检查时间线，避免重复添加"
        }
    } else check(target.isEmpty() && !task.has("tracks")) { "缺少原字幕回执，请先核对时间线" }
    return null
}

internal fun initialCaptionClip(ids:List<String>, selected:String?, previous:String?) =
    selected?.takeIf { it in ids } ?: previous?.takeIf { it in ids } ?: ids.firstOrNull()
