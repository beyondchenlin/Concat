// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor

import com.k2fsa.sherpa.onnx.*
import app.concat.editor.startup.StartupTrace
import org.json.JSONArray
import org.json.JSONObject

/** Private, local inference adapter. Does not open media, use the network,
 * retain an Activity, or load any model at startup. */
object ChineseCaptionRuntime {
    @JvmStatic fun available(): Boolean = try {
        StartupTrace.mark(StartupTrace.Event.CAPTION_LIBRARY_BEGIN)
        System.loadLibrary("sherpa-onnx-jni")
        StartupTrace.mark(StartupTrace.Event.CAPTION_LIBRARY_READY)
        true
    } catch (_: LinkageError) {
        StartupTrace.mark(StartupTrace.Event.CAPTION_LIBRARY_FAILED)
        false
    }

    @JvmStatic fun openRecognizer(model: String, tokens: String, threads: Int): ChineseCaptionRecognizer {
        val sense = model.endsWith("/sensevoice.int8.onnx")
        return ChineseCaptionRecognizer(OfflineRecognizer(config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                paraformer = OfflineParaformerModelConfig(model = if (sense) "" else model),
                senseVoice = if (sense)
                    OfflineSenseVoiceModelConfig(model = model, language = "auto", useInverseTextNormalization = true)
                    else OfflineSenseVoiceModelConfig(),
                tokens = tokens, modelType = if (sense) "sense_voice" else "paraformer", provider = "cpu", numThreads = threads.coerceIn(1,4),
                debug = false), decodingMethod = "greedy_search")))
    }

    @JvmStatic fun openPunctuation(model: String, threads: Int) =
        ChineseCaptionPunctuation(OfflinePunctuation(config = OfflinePunctuationConfig(
            OfflinePunctuationModelConfig(ctTransformer = model, provider = "cpu",
                numThreads = threads.coerceIn(1,4), debug = false))))
}

class ChineseCaptionRecognizer(private val engine: OfflineRecognizer) {
    private var closed = false
    @Synchronized fun recognize(samples: FloatArray): String {
        check(!closed)
        require(samples.isNotEmpty() && samples.size <= 24 * 16000)
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            engine.decode(stream)
            val result = engine.getResult(stream)
            return JSONObject().put("text",result.text)
                .put("tokens",JSONArray(result.tokens.toList()))
                .put("timestamps",JSONArray(result.timestamps.map { it.toDouble() })).toString()
        } finally { stream.release() }
    }
    @Synchronized fun close() {
        if (!closed) { closed = true; engine.release() }
    }
}

class ChineseCaptionPunctuation(private val engine: OfflinePunctuation) {
    private var closed = false
    @Synchronized fun restore(text: String): String {
        check(!closed)
        return engine.addPunctuation(text)
    }
    @Synchronized fun close() {
        if (!closed) { closed = true; engine.release() }
    }
}
