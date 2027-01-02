// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.api.VoiceItem

enum class SpeechModel(val id: String, val label: String, val family: String, val freeMiB: Int) {
    KOKORO("kokoro-zh", "Kokoro v1.0", "kokoro", 512),
    Q06("qwen-06", "Qwen3-TTS 0.6B · CustomVoice", "qwen", 3584),
    Q17("qwen-17", "Qwen3-TTS 1.7B · CustomVoice", "qwen", 4096),
    BASE06("qwen-base-06", "Qwen3-TTS 0.6B · Base", "qwen-clone", 4352),
    BASE17("qwen-base-17", "Qwen3-TTS 1.7B · Base", "qwen-clone", 5120),
    NEU("neutts-mini-1", "NeuTTS Mini 1", "neutts", 512);

    val isClone get() = family == "qwen-clone"
    val isQwen get() = family == "qwen" || isClone

    companion object {
        val downloads = entries.filterNot { it == NEU }
        fun find(id: String?) = entries.firstOrNull { it.id == id }

        // Android reports usable RAM after hardware reservations. Leave room for the video editor.
        fun recommend(totalMiB: Long, availableMiB: Long, cores: Int, lowRam: Boolean, qwen: Boolean,
                      neuAvailable: Boolean = false) = when {
            neuAvailable -> NEU
            lowRam || !qwen -> KOKORO
            totalMiB >= 14 * 1024 && availableMiB >= 5120 && cores >= 8 -> Q17
            totalMiB >= 10 * 1024 && availableMiB >= 4096 && cores >= 6 -> Q06
            else -> KOKORO
        }

        val speakers = listOf("Vivian", "Serena", "Uncle_Fu", "Dylan", "Eric", "Ryan", "Aiden", "Ono_Anna", "Sohee")
        fun voices(zh: Boolean): List<VoiceItem> = VoiceCatalog.items(zh)
    }
}
