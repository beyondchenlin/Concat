// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

/** All builds can compare the same lines. Only builds with the local worker offer synthesis. */
data class NeuPreview(val speaker: Speaker, val line: Line) {
    enum class Speaker(val id: Int, val demo: Line) {
        Lin(6000, Line.TRAVEL), Wei(6001, Line.GUIDE), Jun(6002, Line.STORY);

        companion object {
            fun forVoice(id: Int) = entries.single { it.id == id }
        }
    }

    enum class Line(val id: String, val text: String) {
        TRAVEL("travel", "今天带你去海边看日落。"),
        GUIDE("guide", "一分钟教你拍出好看的夜景。"),
        PODCAST("podcast", "忙了一天，坐下来歇一会儿吧。"),
        DOCUMENTARY("documentary", "天刚亮，渔船就出海了。"),
        HOST("host", "用你的声音，让更多人听见你。"),
        DIALOGUE("dialogue", "能一起撑伞不？这雨突然就大了！"),
        STORY("story", "那天晚上，整条街只亮着一盏灯。"),
        BRIGHT("bright", "快看，第一朵花开了！"),
    }

    val asset get() = "neutts-samples/${speaker.name.lowercase()}-${line.id}.ogg"
}
