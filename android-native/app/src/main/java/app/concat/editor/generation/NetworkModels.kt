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
    "omnivoice" -> "OmniVoice"
    "qwen3-asr" -> "Qwen3-ASR"
    "fun-asr-nano-2512" -> "Fun-ASR Nano 2512"
    "seaco-paraformer" -> "SeACo 中文分段"
    "whisper-large-v3" -> "Whisper Large v3"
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

internal fun JSONObject.localAi() = str("execution")=="localai"
internal fun JSONObject.speechService() =
    optInt("version")==1 && (localAi() || str("execution")=="desktop-local")

internal fun JSONObject.installed(speech:Boolean,kind:String=if(speech)"tts" else "text"):List<String> {
    if(preparing())return emptyList()
    val key=if(speech)"tts" else "asr"
    if(!optBoolean(key))return emptyList()
    if(localAi()) {
        val supported=when(kind) {
            "tts" -> listOf("omnivoice")
            "captions", "text" -> listOf("qwen3-asr","fun-asr-nano-2512","seaco-paraformer","whisper-large-v3")
            else -> return emptyList()
        }
        val ids=optJSONArray(key+"Models") ?: return emptyList()
        return supported.filter { id -> (0 until ids.length()).any { ids.optString(it)==id } }
    }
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
