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

    // CustomVoice cannot accept a reference. Approximate each shared role using
    // the one-to-one assignments from scripts/fit-voice-roles.py.
    // Base variants bypass this table and consume the recording and transcript.
    val shared = mapOf(
        6100 to 5001, // 温柔淑女
        6101 to 1027, // 悬疑解说
        6102 to 1034, // 深夜播客
        6103 to 5000, // TVB女声
        6104 to 1011, // 译制片男
        6105 to 47, // 黑猫侦探社咪仔
        6106 to 1040, // 春日部姐姐
        6107 to 5006, // 开朗弟弟
        6108 to 1026, // 擎苍
        6109 to 1022, // 佩奇猪
        6110 to 1039, // 直率英子
        6111 to 1016, // 四郎
        6112 to 1018, // 儒雅青年
        6113 to 1029, // 熊二
        6114 to 46, // 樱桃丸子
        6115 to 1017, // 奶气萌娃
        6116 to 45, // 婆婆
        6117 to 49, // 霸气青叔
        6118 to 1015, // 磁性解说男声
        6119 to 1012, // 鲁班七号
        6120 to 1003, // 娇喘女声
        6121 to 1031, // 林潇
        6122 to 5007, // 玲玲姐姐
        6123 to 1019, // 庄周
        6124 to 1036, // 猪八戒
        6125 to 1007, // 感冒电音姐姐
        6126 to 1002, // 谄媚女声
        6127 to 1020, // 女雷神
        6128 to 1000, // 武则天
        6129 to 5008, // 顾姐
        6130 to 1033, // 广告解说
        6131 to 1030, // 甜心小美
        6132 to 5005, // 广州德哥
        6133 to 1014, // 京腔侃爷
        6134 to 1023, // 邻居阿姨
        6135 to 1024, // 优柔公子
        6136 to 5003, // 儒雅男友
        6137 to 1013, // 俊朗男友
        6138 to 5002, // 渊博小叔
        6139 to 1025, // 少年梓辛
        6140 to 5004, // 双节棍小哥
        6141 to 1038, // 妹坨洁儿
        6142 to 1035, // 魅力女友
        6143 to 1010, // 柔美女友
        6144 to 1004, // 撒娇学妹
    )

    fun mix(id: Int): Mix? = mixes[shared[id] ?: id]

    fun speaker(id: Int): String = mix(id)?.speaker
        ?: requireNotNull(SpeechModel.speakers.getOrNull((shared[id] ?: id) - 5000)) { "Unknown Qwen voice: $id" }
}
