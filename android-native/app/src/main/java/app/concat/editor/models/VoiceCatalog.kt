// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.api.VoiceItem
import app.concat.editor.models.VoiceCategory.*

enum class VoiceCategory(val zh: String, val en: String) {
    ALL("全部", "All"), SAVED("收藏", "Saved"), QWEN("千问原声", "Qwen originals"),
    EXPLAIN("解说", "Explain"), TALK("口播", "Hosting"),
    STORY("故事", "Story"), FILM("影视", "Film"), RADIO("播客", "Podcast"), NEWS("新闻", "News"),
    ROLE("角色", "Characters"), WOMEN("女声", "Female"), MEN("男声", "Male"),
    DIALECT("方言", "Dialect"), ORIGINAL("原声", "Original"), BLEND("混合音色", "Blends"),
    INTERNATIONAL("跨语种", "Multilingual")
}

data class VoiceProfile(
    val id: Int, val zh: String, val en: String, val female: Boolean,
    val portrait: Int, val category: VoiceCategory, val secondary: VoiceCategory,
) {
    val isBlend get() = id in 1000..1041
    val family get() = if (id >= 5000) SpeechModel.Q06.family else SpeechModel.KOKORO.family
    fun sourceFor(engineFamily: String?) = when {
        isBlend || (engineFamily == SpeechModel.Q06.family && family == SpeechModel.KOKORO.family) -> BLEND
        id >= 5005 -> INTERNATIONAL
        else -> ORIGINAL
    }
    fun matches(tab: VoiceCategory, saved: Set<Int>, engineFamily: String? = family) = when (tab) {
        ALL -> true
        SAVED -> id in saved
        QWEN -> family == SpeechModel.Q06.family
        WOMEN -> female
        MEN -> !female
        else -> tab == category || tab == secondary || tab == sourceFor(engineFamily)
    }
}

/** Native IDs are stable. The two Qwen sizes deliberately share speakers and favorites. */
object VoiceCatalog {
    private fun female(id: Int, zh: String, en: String, portrait: Int, a: VoiceCategory, b: VoiceCategory) =
        VoiceProfile(id, zh, en, true, portrait, a, b)
    private fun male(id: Int, zh: String, en: String, portrait: Int, a: VoiceCategory, b: VoiceCategory) =
        VoiceProfile(id, zh, en, false, portrait, a, b)

    // Portrait indices 0..15 are in the original atlas, 16..40 in the women's and 41..65 in the men's.
    val voices = listOf(
        female(45, "小贝", "Xiaobei", 0, RADIO, TALK),
        female(46, "小妮", "Xiaoni", 1, STORY, ROLE),
        female(47, "晓晓", "Xiaoxiao", 2, NEWS, EXPLAIN),
        female(48, "小艺", "Xiaoyi", 3, TALK, EXPLAIN),
        male(49, "云健", "Yunjian", 4, NEWS, FILM),
        male(50, "云希", "Yunxi", 5, TALK, RADIO),
        male(51, "云夏", "Yunxia", 6, STORY, ROLE),
        male(52, "云扬", "Yunyang", 7, EXPLAIN, NEWS),

        female(1003, "暖心播客", "Warm host", 16, RADIO, STORY),
        male(1016, "深夜旁白", "Midnight", 61, FILM, RADIO),
        female(1006, "耳语轻声", "Whisper", 33, STORY, RADIO),
        male(1011, "清朗解说", "Clear guide", 42, EXPLAIN, TALK),
        female(1002, "元气小鹿", "Sunny", 19, TALK, ROLE),
        male(1019, "老派绅士", "Gentleman", 50, STORY, FILM),
        female(1038, "灵动阿梨", "Lively", 32, ROLE, TALK),
        male(1024, "纪实男声", "Documentary", 46, NEWS, FILM),
        female(1000, "知性讲解", "Insight", 17, EXPLAIN, NEWS),
        male(1012, "邻家阿哲", "Next door", 52, RADIO, STORY),
        female(1030, "晚间女播", "Evening", 26, NEWS, RADIO),
        male(1013, "科技小周", "Tech", 64, EXPLAIN, NEWS),
        female(1020, "晴日小满", "Breeze", 23, TALK, RADIO),
        male(1014, "热血队长", "Captain", 55, ROLE, FILM),
        female(1004, "都市丽人", "City life", 18, TALK, EXPLAIN),
        male(1015, "晨间主播", "Daybreak", 47, NEWS, TALK),
        female(1022, "轻甜桃子", "Peach", 36, ROLE, STORY),
        male(1017, "低音电台", "Bass radio", 43, RADIO, FILM),
        female(1007, "活力带货", "Showcase", 24, TALK, EXPLAIN),
        male(1018, "喜剧小哥", "Comic", 58, ROLE, TALK),
        female(1023, "旅行日记", "Travel", 39, STORY, TALK),
        male(1025, "故事学长", "Campus", 51, STORY, EXPLAIN),
        female(1008, "沉静书声", "Book club", 20, STORY, RADIO),
        male(1026, "剧场大叔", "Theater", 60, ROLE, STORY),
        female(1010, "清晨小语", "Morning", 29, RADIO, TALK),
        male(1027, "悬疑旁白", "Mystery", 57, FILM, STORY),
        female(1031, "俏皮可可", "Coco", 38, ROLE, TALK),
        male(1029, "赛事解说", "Sports", 44, EXPLAIN, TALK),
        female(1032, "人文讲述", "Culture", 28, FILM, EXPLAIN),
        male(1033, "财经观察", "Business", 63, NEWS, EXPLAIN),
        female(1035, "星光影评", "Cinema", 34, FILM, EXPLAIN),
        male(1034, "冒险家", "Adventurer", 56, ROLE, FILM),
        female(1039, "动漫小葵", "Aoi", 37, ROLE, FILM),
        male(1036, "经典说书", "Classics", 48, STORY, RADIO),
        female(1040, "古风阿月", "Moonlight", 30, FILM, STORY),
        male(1041, "热心阿翔", "Friendly", 41, TALK, RADIO),

        female(5000, "Vivian", "Vivian", 8, TALK, RADIO),
        female(5001, "Serena", "Serena", 9, STORY, NEWS),
        male(5002, "福叔", "Uncle Fu", 10, FILM, STORY),
        male(5003, "Dylan · 北京", "Dylan", 11, DIALECT, TALK),
        male(5004, "Eric · 四川", "Eric", 12, DIALECT, ROLE),
        male(5005, "瑞安", "Ryan", 49, NEWS, EXPLAIN),
        male(5006, "艾登", "Aiden", 53, EXPLAIN, RADIO),
        female(5007, "安奈", "Ono Anna", 31, ROLE, STORY),
        female(5008, "素熙", "Sohee", 21, FILM, TALK),
    )
    val byId = voices.associateBy { it.id }
    // Mix familiar and new voices on the first screen without changing stored IDs or defaults.
    private val featured = listOf(45, 1011, 1003, 49, 1016, 47, 50, 1002)
    fun browse(items: List<VoiceItem>, tab: VoiceCategory, saved: Set<Int>, family: String? = null): List<VoiceItem> =
        if (tab == ALL) items.sortedBy { featured.indexOf(it.id).takeIf { rank -> rank >= 0 } ?: featured.size }
        else items.filter { byId[it.id]?.matches(tab, saved, family ?: it.family) == true }

    fun supports(id: Int, family: String?) = byId[id]?.let {
        it.family == family || (family == SpeechModel.Q06.family && id in QwenRoles.mixes)
    } == true

    fun forFamily(items: List<VoiceItem>, family: String?) = items.filter {
        it.family == family || (family == SpeechModel.Q06.family &&
            it.family == SpeechModel.KOKORO.family && it.id in QwenRoles.mixes)
    }

    fun items(zh: Boolean) = voices.map { VoiceItem(it.id, if (zh) it.zh else it.en, it.family) }
    fun count(model: SpeechModel) = voices.count { supports(it.id, model.family) }
}
