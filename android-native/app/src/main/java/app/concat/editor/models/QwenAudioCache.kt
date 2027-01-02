// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Avoid splicing a partial word or a quoted clause into the full narration.
private fun previewBoundary(text: String): Int? {
    if (text.length <= 32) return null
    return (minOf(31, text.lastIndex - 8) downTo 11).firstOrNull {
        text[it] in "。？！!?" && (text[it + 1].isLetterOrDigit() || text[it + 1].isWhitespace())
    }?.plus(1)
}

internal fun speechPreviewText(model: SpeechModel, text: String): String {
    val boundary = if (model.isQwen) previewBoundary(text) else null
    val prefix = text.take(boundary ?: 32).trimEnd { it.isHighSurrogate() }
    if (hasSpeechContent(prefix)) return prefix
    return text.dropWhile { !it.isLetterOrDigit() && !it.isHighSurrogate() }
        .take(32).trimEnd { it.isHighSurrogate() }
}

/**
 * Unadjusted, validated PCM WAVs. LocalSpeech serializes cache access with rendering
 * and deletion. Never write user text or cached previews to persistent storage.
 */
internal class QwenAudioCache(private val limitBytes: Int = 8 * 1024 * 1024) {
    private var usesGpu = false
    private var sampling = QwenSampling.DEFAULT
    private var tuning = SpeechTuning()

    fun configure(gpu: Boolean, mode: QwenSampling, settings: SpeechTuning) {
        // Preview transport and batching do not change offline synthesis.
        val offline = settings.copy(fastPreview = false, streamPreview = false, batch = 4)
        if (usesGpu == gpu && sampling == mode && tuning == offline) return
        clear()
        usesGpu = gpu
        sampling = mode
        tuning = offline
    }

    private data class Key(val model: SpeechModel, val speaker: String, val text: String, val seed: Int)
    private fun key(model: SpeechModel, voice: Int, text: String) =
        Key(model, if (model.isClone) "base-$voice" else QwenRoles.speaker(voice), text,
            qwenSeed(model, voice, text, sampling, tuning))
    private val entries = LinkedHashMap<Key, ByteArray>(32, 0.75f, true)
    private var bytes = 0

    fun chunks(model: SpeechModel, voice: Int, text: String): List<String> {
        val parts = speechChunks(text)
        val first = parts.firstOrNull() ?: return parts
        val end = previewBoundary(text) ?: return parts
        if (first.length < end + 8 || entries.containsKey(key(model, voice, first))) return parts
        val prefix = first.take(end)
        if (!entries.containsKey(key(model, voice, prefix))) return parts
        val tail = first.drop(end).trim()
        if (speechChunks(tail).isEmpty()) return parts
        return listOf(prefix, tail) + parts.drop(1)
    }

    fun clear() {
        entries.clear()
        bytes = 0
    }

    private fun remember(key: Key, wav: ByteArray) {
        if (wav.size > limitBytes) return
        while (bytes + wav.size > limitBytes) {
            val oldest = entries.entries.iterator()
            bytes -= oldest.next().value.size
            oldest.remove()
        }
        entries[key] = wav
        bytes += wav.size
    }

    suspend fun resolve(
        model: SpeechModel, voice: Int, chunks: List<String>,
        synthesize: suspend (List<String>) -> List<ByteArray>,
    ): List<ByteArray> {
        val keys = chunks.map { key(model, voice, it) }
        val unique = keys.distinct()
        val available = mutableMapOf<Key, ByteArray>()
        for (key in unique) entries[key]?.let { available[key] = it }
        val missing = unique.filterNot { it in available }
        if (missing.isNotEmpty()) {
            val result = synthesize(missing.map { it.text })
            currentCoroutineContext().ensureActive()
            check(result.size == missing.size && result.none { it.isEmpty() })
            missing.forEachIndexed { index, key ->
                available[key] = result[index]
                remember(key, result[index])
            }
        }
        return keys.map { available.getValue(it) }
    }
}
