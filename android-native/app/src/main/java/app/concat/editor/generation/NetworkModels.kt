// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import org.json.JSONObject

internal fun modelName(id:String) = when(id) {
    "auto" -> "自动 · 质量优先"
    "qwen-17" -> "Qwen3-TTS 1.7B"
    "qwen-06" -> "Qwen3-TTS 0.6B"
    "small" -> "Whisper Small"
    "base" -> "Whisper Base"
    "tiny" -> "Whisper Tiny"
    else -> "未识别的模型"
}

internal fun JSONObject.preparing() = optBoolean("checking") || optBoolean("checkFailed")

internal fun JSONObject.preparationHint():String {
    if(optBoolean("checkFailed"))return "电脑模型校验失败，请检查电脑上的模型文件后重启协同服务"
    val total=optInt("totalModels")
    val done=optInt("checkedModels",-1)
    val id=str("checkingModel")
    val detail=if(total in 1..100 && done in 0 until total && modelName(id)!="未识别的模型")
        "正在校验 "+modelName(id)+"（第 ${done+1}/$total 项）"
    else "正在校验模型文件"
    return "电脑模型预热中 · $detail\n首次启动可能较慢，完成后会自动刷新。"
}

internal fun JSONObject.installed(speech:Boolean):List<String> {
    if(preparing())return emptyList()
    val key=if(speech)"tts" else "asr"
    if(!optBoolean(key))return emptyList()
    val supported=if(speech)listOf("qwen-17","qwen-06") else listOf("small","base","tiny")
    // Early v1 services only supplied booleans and a single, fixed route.
    if(!has(key+"Models"))return listOf(supported.last())
    val models=optJSONArray(key+"Models") ?: return emptyList()
    val available=(0 until models.length()).map {models.optString(it)}.toSet()
    return supported.filter {it in available}
}

internal fun List<String>.resolveModel(requested:String) =
    if(requested=="auto")firstOrNull() else requested.takeIf {it in this}

internal fun JSONObject.expectedModel():String {
    val requested=str("model")
    if(requested!="auto")return requested
    return optString("resolved",if(str("kind")=="tts")"qwen-06" else "tiny")
}
