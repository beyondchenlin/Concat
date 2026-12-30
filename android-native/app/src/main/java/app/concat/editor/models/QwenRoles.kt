// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

/** Shared role IDs and portraits, with independent CustomVoice presets.
 * A+B averages the two speaker embeddings. A+B+35 uses 35% of B.
 * Tempo and pitch offsets describe the baseline style, before user adjustments.
 */
internal object QwenRoles {
    data class Mix(val speaker: String, val tempo: Float, val semitones: Float)

    val mixes = mapOf(
        45 to Mix("Vivian+Ono_Anna", 1.02f, 0f),
        46 to Mix("Serena+Ono_Anna", 0.98f, 1.1f),
        47 to Mix("Vivian+Sohee", 1.06f, -0.3f),
        48 to Mix("Serena+Ono_Anna+35", 1.09f, 0.8f),
        49 to Mix("Uncle_Fu+Eric", 1.04f, -0.8f),
        50 to Mix("Aiden+Dylan", 1.04f, 0.6f),
        51 to Mix("Uncle_Fu+Dylan+65", 1.02f, 1.2f),
        52 to Mix("Uncle_Fu+Ryan+35", 1.08f, 0f),
        1003 to Mix("Vivian+Serena", 0.97f, -0.3f),
        1016 to Mix("Uncle_Fu+Aiden", 0.93f, -0.7f),
        1006 to Mix("Serena+Ono_Anna", 0.89f, -0.8f),
        1011 to Mix("Aiden+Dylan", 1.11f, 0f),
        1002 to Mix("Serena+Sohee", 1.12f, 1.5f),
        1019 to Mix("Uncle_Fu+Dylan", 0.96f, -0.9f),
        1038 to Mix("Vivian+Ono_Anna", 1.1f, 1.2f),
        1024 to Mix("Uncle_Fu+Ryan", 1.08f, -0.6f),
        1000 to Mix("Vivian+Sohee", 1.03f, -1.2f),
        1012 to Mix("Ryan+Dylan+65", 1.09f, 0.6f),
        1030 to Mix("Vivian+Serena", 0.98f, -1.5f),
        1013 to Mix("Uncle_Fu+Aiden+35", 1.13f, 0.5f),
        1020 to Mix("Vivian+Sohee+65", 1.03f, 0.5f),
        1014 to Mix("Uncle_Fu+Dylan+65", 1.11f, -0.6f),
        1004 to Mix("Serena+Aiden+35", 1.05f, 0.4f),
        1015 to Mix("Uncle_Fu+Eric", 1.09f, 0.9f),
        1022 to Mix("Serena+Ono_Anna+35", 1.01f, 1.9f),
        1017 to Mix("Uncle_Fu+Aiden", 0.96f, -1.7f),
        1007 to Mix("Serena+Sohee", 1.17f, 0.4f),
        1018 to Mix("Uncle_Fu+Dylan", 1.12f, 1.6f),
        1023 to Mix("Vivian+Ono_Anna", 1.02f, -1.1f),
        1025 to Mix("Aiden+Dylan+35", 1.02f, 1.1f),
        1008 to Mix("Serena+Sohee+65", 0.94f, -0.6f),
        1026 to Mix("Uncle_Fu+Aiden+35", 0.95f, -1.2f),
        1010 to Mix("Vivian+Serena", 1.06f, 1f),
        1027 to Mix("Uncle_Fu+Ryan", 0.96f, -1.4f),
        1031 to Mix("Vivian+Sohee+65", 1.14f, 1.8f),
        1029 to Mix("Aiden+Dylan+35", 1.19f, 0.5f),
        1032 to Mix("Serena+Aiden", 0.97f, -1f),
        1033 to Mix("Uncle_Fu+Ryan+35", 1.12f, -1.1f),
        1035 to Mix("Vivian+Sohee", 1.14f, 0.7f),
        1034 to Mix("Ryan+Dylan", 1.06f, -1.3f),
        1039 to Mix("Serena+Ono_Anna", 1.08f, 2.1f),
        1036 to Mix("Uncle_Fu+Eric+35", 0.94f, -1.3f),
        1040 to Mix("Serena+Sohee", 0.93f, -0.5f),
        1041 to Mix("Aiden+Dylan", 1.09f, 1.6f),
    )

    fun speaker(id: Int): String = mixes[id]?.speaker
        ?: requireNotNull(SpeechModel.speakers.getOrNull(id - 5000)) { "Unknown Qwen voice: $id" }
}
