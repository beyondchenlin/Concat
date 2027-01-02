// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

/** Only explicit choices are persisted. Uninstalled or incompatible models fall back to the local ranking. */
internal var android.content.Context.captionModelChoice: String?
    get() = getSharedPreferences("local-caption-model", android.content.Context.MODE_PRIVATE).getString("chosen", null)
    set(value) {
        getSharedPreferences("local-caption-model", android.content.Context.MODE_PRIVATE).edit().putString("chosen", value).apply()
    }

// Shared by on-device and LAN caption recognition. Readiness is checked
// again for every new draft, so a missing credential is never a sticky opt-out.
internal const val DEFAULT_CAPTION_REVIEW = true
internal var android.content.Context.autoCaptionReview: Boolean
    get() = getSharedPreferences("local-caption-model", android.content.Context.MODE_PRIVATE)
        .getBoolean("auto-review", DEFAULT_CAPTION_REVIEW)
    set(value) {
        getSharedPreferences("local-caption-model", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("auto-review", value).apply()
    }

// Map stable built-in identifiers only; unknown and user-provided text stays unchanged.

fun MobileLocale.captionStageText(stage: String): String = when (stage) {
    "starting" -> this.text("export.preparing")
    "reading" -> this.text("captions.readingTheSound")
    "loading" -> this.text("captions.loadingTheModel")
    "hearing" -> this.text("captions.transcribing")
    else -> stage
}

fun MobileLocale.speechStageText(stage: String): String = when (stage) {
    "starting" -> this.text("export.preparing")
    "loading" -> this.text("speech.loadingTheModel")
    "reading" -> this.text("speech.generatingVoice")
    else -> stage
}

fun MobileLocale.exportStageText(stage: String): String = when (stage) {
    "starting" -> this.text("export.preparing")
    "rendering" -> this.text("export.renderingVideo")
    "rendering in software" -> this.text("export.renderingInSoftware")
    "mixing audio" -> this.text("export.mixingAudio")
    "muxing" -> this.text("export.finalisingFile")
    "cutout" -> this.text("clipInspector.removeBackground")
    "stabilize" -> this.text("clipInspector.stabilize")
    else -> stage
}

fun MobileLocale.modelBlurbText(id: String, fallback: String): String = when (id) {
    "sensevoice-small-int8" -> if (code.startsWith("zh")) "离线多语言识别，实验版。请校对分句和时间。" else fallback
    "paraformer-zh-timed-int8" -> when (code) {
        "zh-Hans" -> "本地识别中文和英文，逐字时间定位，自动标点与智能断句。"
        "zh-Hant" -> "本機辨識中文和英文，逐字時間定位，自動標點與智慧斷句。"
        else -> fallback
    }
    "tiny.en" -> this.text("settings.transcriberTinyEnglishHint")
    "tiny" -> this.text("settings.transcriberTinyMultilingualHint")
    "base.en" -> this.text("settings.transcriberBaseEnglishHint")
    "base" -> this.text("settings.transcriberBaseMultilingualHint")
    "small.en" -> this.text("settings.transcriberSmallEnglishHint")
    "small" -> this.text("settings.transcriberSmallMultilingualHint")
    "chatterbox-turbo-q8" -> this.text("settings.voiceStudioHint")
    "system-voice" -> this.text("settings.voiceSystemHint")
    else -> fallback
}

fun MobileLocale.modelLabelText(id: String, fallback: String): String = when (id) {
    "paraformer-zh-timed-int8" -> when (code) {
        "zh-Hans" -> "Paraformer 中文 · 推荐"
        "zh-Hant" -> "國產中文精準字幕"
        else -> fallback
    }
    "tiny.en" -> this.text("settings.transcriberEnglishModel", "Tiny")
    "tiny" -> this.text("settings.transcriberMultilingualModel", "Tiny")
    "base.en" -> this.text("settings.transcriberEnglishModel", "Base")
    "base" -> this.text("settings.transcriberMultilingualModel", "Base")
    "small.en" -> this.text("settings.transcriberEnglishModel", "Small")
    "small" -> this.text("settings.transcriberMultilingualModel", "Small")
    "chatterbox-turbo-q8" -> this.text("settings.voiceStudioModel")
    "system-voice" -> this.text("settings.voiceSystemModel")
    else -> fallback
}

fun MobileLocale.captionPlacementText(value: String): String = when (value) {
    "top" -> this.text("common.top")
    "middle" -> this.text("captions.centre")
    "bottom" -> this.text("common.bottom")
    else -> value
}

fun MobileLocale.clipKindText(value: String): String = when (value) {
    "Video" -> this.text("common.video")
    "Audio" -> this.text("common.audio")
    "Image" -> this.text("clipInspector.still")
    "Text" -> this.text("common.text")
    "Shape" -> this.text("shapePanel.shape")
    "Layer" -> this.text("common.layer")
    "Transition" -> this.text("clipInspector.transition")
    else -> value
}
