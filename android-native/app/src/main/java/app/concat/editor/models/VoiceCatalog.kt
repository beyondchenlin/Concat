// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.api.VoiceItem
import app.concat.editor.models.VoiceCategory.*

enum class VoiceCategory(val zh: String, val en: String) {
    ALL("全部", "All"), SAVED("收藏", "Saved"), RECOMMENDED("推荐", "Picks"),
    EXPLAIN("知识解说", "Explainers"), TALK("口播", "Hosting"), SHOP("带货", "Shopping"),
    LIFE("生活", "Lifestyle"), DIALOGUE("对白", "Dialogue"),
    STORY("故事", "Story"), FILM("影视", "Film"), RADIO("播客", "Podcast"), NEWS("新闻", "News"),
    ROLE("角色", "Characters"), WOMEN("女声", "Female"), MEN("男声", "Male"),
    DIALECT("方言", "Dialect"), QWEN("千问原声", "Qwen originals"), ORIGINAL("原声", "Original"), BLEND("混合音色", "Blends"),
    INTERNATIONAL("跨语种", "Multilingual"), REPLICA("复刻音色", "Cloned voices")
}

data class VoiceProfile(
    val id: Int, val zh: String, val en: String, val female: Boolean,
    val portrait: Int, val category: VoiceCategory, val secondary: VoiceCategory,
    val sample: String, val scene: VoiceCategory? = null,
) {
    val isBlend get() = id in 1000..1041
    val isReplica get() = id in 6100..6199
    val family get() = when (id) {
        in 6000..6002, in 6100..6199 -> SpeechModel.NEU.family
        in 5000..5008 -> SpeechModel.Q06.family
        else -> SpeechModel.KOKORO.family
    }
    fun sampleAsset(model: SpeechModel): String {
        require(VoiceCatalog.supports(id, model.family))
        if (model.isClone) return "neutts-samples/voice-$id.ogg"
        if (model.isQwen && isReplica) return "speech-samples/${model.id}-${QwenRoles.shared.getValue(id)}.ogg"
        if (model != SpeechModel.NEU) return "speech-samples/${model.id}-$id.ogg"
        if (isReplica) return "neutts-samples/voice-$id.ogg"
        val speaker = NeuPreview.Speaker.forVoice(id)
        return NeuPreview(speaker, speaker.demo).asset
    }
    /** The role keeps its name, but a CustomVoice portrait plays the underlying preset. */
    fun demoFor(engineFamily: String?): VoiceProfile =
        if (isReplica && engineFamily == SpeechModel.Q06.family)
            VoiceCatalog.byId.getValue(QwenRoles.shared.getValue(id)) else this

    fun sourceFor(engineFamily: String?): VoiceCategory = when {
        isReplica && engineFamily == SpeechModel.Q06.family -> demoFor(engineFamily).sourceFor(engineFamily)
        isReplica -> REPLICA
        isBlend || (engineFamily == SpeechModel.Q06.family && family == SpeechModel.KOKORO.family) -> BLEND
        id in 5005..5008 -> INTERNATIONAL
        else -> ORIGINAL
    }
    fun matches(tab: VoiceCategory, saved: Set<Int>, engineFamily: String? = family) = when (tab) {
        ALL -> true
        SAVED -> id in saved
        RECOMMENDED -> id in VoiceCatalog.featured || id in VoiceCatalog.neuPicks
        QWEN -> family == SpeechModel.Q06.family || (engineFamily == "qwen" && isReplica && QwenRoles.mix(id) == null)
        WOMEN -> female
        MEN -> !female
        else -> tab == scene || tab == category || tab == secondary || tab == sourceFor(engineFamily)
    }
}

/** Native IDs are stable. The two Qwen sizes deliberately share speakers and favorites. */
object VoiceCatalog {
    private fun female(id: Int, zh: String, en: String, portrait: Int, a: VoiceCategory, b: VoiceCategory, sample: String, scene: VoiceCategory? = null) =
        VoiceProfile(id, zh, en, true, portrait, a, b, sample, scene)
    private fun male(id: Int, zh: String, en: String, portrait: Int, a: VoiceCategory, b: VoiceCategory, sample: String, scene: VoiceCategory? = null) =
        VoiceProfile(id, zh, en, false, portrait, a, b, sample, scene)

    // Portrait indices 0..15 are in the original atlas, 16..40 in the women's and 41..65 in the men's.
    val voices = listOf(
        female(45, "小贝", "Xiaobei", 0, RADIO, TALK, "用你的声音，让更多人听见你。", LIFE),
        female(46, "小妮", "Xiaoni", 1, STORY, ROLE, "小兔子把月亮装进了口袋。"),
        female(47, "晓晓", "Xiaoxiao", 2, TALK, EXPLAIN, "今天带你去海边看日落。", LIFE),
        female(48, "小艺", "Xiaoyi", 3, TALK, EXPLAIN, "今天这道菜，十分钟就能上桌。", LIFE),
        male(49, "云健", "Yunjian", 4, FILM, NEWS, "天刚亮，渔船就出海了。"),
        male(50, "云希", "Yunxi", 5, TALK, RADIO, "能一起撑伞不？这雨突然就大了！", DIALOGUE),
        male(51, "云夏", "Yunxia", 6, STORY, ROLE, "等等，地图上没有这条路啊！", DIALOGUE),
        male(52, "云扬", "Yunyang", 7, EXPLAIN, NEWS, "飞机的窗户为什么是圆的？"),

        female(1003, "暖心播客", "Warm host", 16, RADIO, STORY, "忙了一天，坐下来歇一会儿吧。"),
        male(1016, "深夜旁白", "Midnight", 61, FILM, RADIO, "那天晚上，整条街只亮着一盏灯。"),
        female(1006, "轻声细语", "Whisper", 33, STORY, RADIO, "轻一点，猫咪刚睡着。", DIALOGUE),
        male(1011, "清朗解说", "Clear guide", 42, EXPLAIN, TALK, "一分钟教你拍出好看的夜景。"),
        female(1002, "元气小鹿", "Sunny", 19, TALK, ROLE, "快看，第一朵花开了！", LIFE),
        male(1019, "老派绅士", "Gentleman", 50, STORY, FILM, "多年以后，我又回到了这间茶馆。"),
        female(1038, "灵动阿梨", "Lively", 32, ROLE, TALK, "猜猜看，礼物藏在哪儿？", DIALOGUE),
        male(1024, "纪实男声", "Documentary", 46, NEWS, FILM, "每年秋天，候鸟从这里飞向南方。"),
        female(1000, "知性科普", "Insight", 17, EXPLAIN, NEWS, "为什么下过雨，空气就变清新了？"),
        male(1012, "邻家阿哲", "Next door", 52, RADIO, STORY, "周末有空吗？一起去爬山吧。", LIFE),
        female(1030, "晚间女播", "Evening", 26, NEWS, RADIO, "今晚开始，北方将迎来降雪。"),
        male(1013, "科技小周", "Tech", 64, EXPLAIN, NEWS, "一部手机，怎么拍出星空？"),
        female(1020, "晴日小满", "Breeze", 23, TALK, RADIO, "阳光正好，带上相机出门吧。", LIFE),
        male(1014, "热血队长", "Captain", 55, ROLE, FILM, "最后十秒，咱们一起冲过去！", DIALOGUE),
        female(1004, "穿搭小雅", "City life", 18, TALK, EXPLAIN, "这件衬衫，搭牛仔裤就很好看。", SHOP),
        male(1015, "晨间主播", "Daybreak", 47, NEWS, TALK, "早上好，先来关注今天的天气。"),
        female(1022, "轻甜桃子", "Peach", 36, ROLE, STORY, "这颗草莓糖，分你一半好不好？", DIALOGUE),
        male(1017, "夜话电台", "Bass radio", 43, RADIO, FILM, "夜深了，陪你聊聊今天的心事。"),
        female(1007, "好物推荐", "Showcase", 24, TALK, EXPLAIN, "轻轻一按，杯盖就弹开了。", SHOP),
        male(1018, "喜剧小哥", "Comic", 58, ROLE, TALK, "说好只吃一口，结果盘子空了。", DIALOGUE),
        female(1023, "旅行日记", "Travel", 39, STORY, TALK, "拐过这条小巷，就能看见大海。", LIFE),
        male(1025, "故事学长", "Campus", 51, STORY, EXPLAIN, "毕业那天，教室里特别安静。"),
        female(1008, "沉静书声", "Book club", 20, STORY, RADIO, "翻开这本书，里面夹着一片秋叶。"),
        male(1026, "剧场大叔", "Theater", 60, ROLE, STORY, "这封信，我等了整整十年。", DIALOGUE),
        female(1010, "清晨小语", "Morning", 29, RADIO, TALK, "早安，窗台上的薄荷又发芽了。", LIFE),
        male(1027, "悬疑旁白", "Mystery", 57, FILM, STORY, "凌晨两点，门外又响起了脚步声。"),
        female(1031, "俏皮可可", "Coco", 38, ROLE, TALK, "说好了，最后一块蛋糕归我！", DIALOGUE),
        male(1029, "赛事解说", "Sports", 44, EXPLAIN, TALK, "漂亮！这一球直接追平了比分。"),
        female(1032, "人文讲述", "Culture", 28, FILM, EXPLAIN, "一座老桥，连起了两岸的烟火。"),
        male(1033, "财经观察", "Business", 63, NEWS, EXPLAIN, "存钱之前，先看看钱都花在哪儿。"),
        female(1035, "星光影评", "Cinema", 34, FILM, EXPLAIN, "直到片尾，我才看懂她的笑容。"),
        male(1034, "冒险家", "Adventurer", 56, ROLE, FILM, "翻过这座山，我们就到营地了。", DIALOGUE),
        female(1039, "动漫小葵", "Aoi", 37, ROLE, FILM, "魔法准备好了，你敢试试吗？", DIALOGUE),
        male(1036, "经典说书", "Classics", 48, STORY, RADIO, "话说那天，城里来了个怪人。"),
        female(1040, "古风阿月", "Moonlight", 30, FILM, STORY, "公子留步，且听我弹完这一曲。", DIALOGUE),
        male(1041, "热心阿翔", "Friendly", 41, TALK, RADIO, "别着急，我带你走条近路。", DIALOGUE),

        female(5000, "薇薇安", "Vivian", 8, TALK, RADIO, "今天教你一个收纳的小窍门。", SHOP),
        female(5001, "赛琳娜", "Serena", 9, STORY, NEWS, "夏天的风，吹过了外婆家的小院。"),
        male(5002, "福叔", "Uncle Fu", 10, FILM, STORY, "在这片沙漠里，水比黄金还珍贵。"),
        male(5003, "京腔迪伦", "Dylan", 11, DIALECT, TALK, "走，今儿带您逛逛北京的胡同。", LIFE),
        male(5004, "川味艾瑞克", "Eric", 12, DIALECT, ROLE, "这碗面吃起巴适得很！", LIFE),
        male(5005, "瑞安", "Ryan", 49, NEWS, EXPLAIN, "这趟列车，即将抵达终点站。"),
        male(5006, "艾登", "Aiden", 53, EXPLAIN, RADIO, "一杯咖啡，要经过多少道工序？"),
        female(5007, "安奈", "Ono Anna", 31, ROLE, STORY, "欢迎光临，今天想喝点什么？", DIALOGUE),
        female(5008, "素熙", "Sohee", 21, FILM, TALK, "灯光亮起，她走上了舞台。"),

        female(6000, "小林", "Lin", 22, TALK, RADIO, NeuPreview.Speaker.Lin.demo.text),
        male(6001, "阿伟", "Wei", 45, EXPLAIN, TALK, NeuPreview.Speaker.Wei.demo.text),
        male(6002, "阿俊", "Jun", 54, STORY, FILM, NeuPreview.Speaker.Jun.demo.text),
    )
    // These profiles are selectable only when the private pack contains the matching
    // voice, transcript and audition. Keep existing IDs stable across pack updates.
    internal val replicas = listOf(
        female(6100, "温柔淑女", "Gentle", 25, TALK, RADIO, "夜深了，早点休息，明天见。"),
        male(6101, "悬疑解说", "Mystery", 59, EXPLAIN, STORY, "门开了，可走廊里一个人也没有。"),
        male(6102, "深夜播客", "Late night", 62, RADIO, STORY, "今晚，想和你聊聊回家的路。"),
        female(6103, "TVB女声", "TV drama", 27, DIALOGUE, FILM, "先别着急，我们还有一次机会！"),
        male(6104, "译制片男", "Dubbing", 65, FILM, TALK, "各位，精彩的旅程才刚刚开始。"),
        female(6105, "黑猫侦探社咪仔", "Mizai", 35, STORY, EXPLAIN, "仔细看，照片里少了一把椅子。"),
        female(6106, "春日部姐姐", "Big sister", 40, ROLE, DIALOGUE, "快来帮忙，饼干马上就要出炉啦！"),
        male(6107, "开朗弟弟", "Cheerful", 13, DIALOGUE, LIFE, "周末一起去海边骑车吧！"),
        male(6108, "擎苍", "Qingcang", 14, STORY, FILM, "穿过这片山谷，就能看见大海。"),
        female(6109, "佩奇猪", "Little pig", 15, ROLE, STORY, "下雨啦，穿上雨靴去踩水吧！"),
        female(6110, "直率英子", "Candid", 16, TALK, LIFE, "这家小店我常来，面好吃，分量也足。"),
        male(6111, "四郎", "Silang", 41, ROLE, FILM, "这盘棋，朕想再下一局。"),
        male(6112, "儒雅青年", "Scholar", 42, RADIO, STORY, "一杯清茶，半卷闲书，正好消磨午后时光。"),
        male(6113, "熊二", "Forest", 43, ROLE, DIALOGUE, "俺刚摘的果子，咋就少了两个呢？"),
        female(6114, "樱桃丸子", "Maruko", 17, ROLE, DIALOGUE, "今天放学，咱们一起去买冰淇淋吧！"),
        male(6115, "奶气萌娃", "Little", 44, ROLE, LIFE, "妈妈，月亮怎么一直跟着我呀？"),
        female(6116, "婆婆", "Granny", 18, STORY, LIFE, "饺子刚出锅，趁热吃，别烫着。"),
        male(6117, "霸气青叔", "Command", 46, FILM, TALK, "都准备好了吧？那咱们出发！"),
        male(6118, "磁性解说男声", "Resonance", 47, EXPLAIN, FILM, "潮水退去，礁石上露出了另一片世界。"),
        male(6119, "鲁班七号", "Gear", 48, ROLE, DIALOGUE, "目标就在前方，准备出发！"),
        female(6120, "娇喘女声", "Breathy", 19, ROLE, DIALOGUE, "刚爬到山顶，风景真好啊。"),
        female(6121, "林潇", "Linxiao", 20, TALK, LIFE, "早上好，今天陪你逛逛这座小城。"),
        female(6122, "玲玲姐姐", "Lingling", 21, EXPLAIN, LIFE, "把纸对折，再沿着这条线剪开。"),
        male(6123, "庄周", "Dreamer", 49, ROLE, STORY, "清晨醒来，窗边停着一只蝴蝶。"),
        male(6124, "猪八戒", "Bajie", 50, ROLE, STORY, "师兄，咱们歇会儿，吃块西瓜吧！"),
        female(6125, "感冒电音姐姐", "Electro", 23, ROLE, TALK, "戴好耳机，听一听城市的声音。"),
        female(6126, "谄媚女声", "Flattery", 24, ROLE, DIALOGUE, "这件事啊，还是您想得周到。"),
        female(6127, "女雷神", "Thunder", 26, ROLE, FILM, "乌云散去，天空又亮了起来。"),
        female(6128, "武则天", "Empress", 28, ROLE, FILM, "今日之事，朕自有决断。"),
        female(6129, "顾姐", "Gu", 29, TALK, DIALOGUE, "坐下来慢慢说，我听着呢。"),
        male(6130, "广告解说", "Ad", 51, SHOP, TALK, "一口清甜，尝尝刚摘下的鲜桃。"),
        female(6131, "甜心小美", "Xiaomei", 30, ROLE, DIALOGUE, "猜猜看，我给你带了什么礼物？"),
        male(6132, "广州德哥", "De", 52, DIALECT, LIFE, "得闲一起去喝早茶吧。"),
        male(6133, "京腔侃爷", "Beijing", 53, DIALECT, TALK, "您瞧，这胡同口又热闹起来了。"),
        female(6134, "邻居阿姨", "Neighbor", 31, LIFE, DIALOGUE, "我多做了点儿，给你也带了一份。"),
        male(6135, "优柔公子", "Poet", 55, STORY, ROLE, "雨落在屋檐下，一声接着一声。"),
        male(6136, "儒雅男友", "Elegant", 56, RADIO, DIALOGUE, "晚饭后，一起去湖边散个步吧。"),
        male(6137, "俊朗男友", "Bright", 57, DIALOGUE, LIFE, "你先选座位，我去买两杯热饮。"),
        male(6138, "渊博小叔", "Mentor", 58, EXPLAIN, STORY, "为什么日落时，天空会变成红色？"),
        male(6139, "少年梓辛", "Zixin", 60, TALK, LIFE, "校门口的那棵树，又开花了。"),
        male(6140, "双节棍小哥", "Street", 61, TALK, LIFE, "这段路很熟，我带你抄个近道。"),
        female(6141, "妹坨洁儿", "Jie", 32, DIALECT, LIFE, "来了长沙，先去吃碗热乎的米粉。"),
        female(6142, "魅力女友", "Charm", 33, DIALOGUE, LIFE, "你看，街角那家花店又开门了。"),
        female(6143, "柔美女友", "Soft", 34, RADIO, DIALOGUE, "今天辛苦了，给你留了一盏灯。"),
        female(6144, "撒娇学妹", "Playful", 36, ROLE, DIALOGUE, "再陪我逛一会儿，好不好？"),
    )
    val byId = (voices + replicas).associateBy { it.id }
    internal fun availableReplicas(files: Set<String>, samples: Set<String>) = replicas.filter {
        val stem = "voice-${it.id}"
        "$stem.mtv" in files && "$stem.txt" in files && "$stem.ogg" in samples
    }
    // Keep the first audition and the initial selection in sync across engines.
    internal val neuPicks = setOf(6000, 6100, 6101, 6102, 6106, 6110, 6112, 6118, 6130, 6138)
    internal val featured = listOf(47, 1011, 1003, 49, 45, 50, 1016, 1002)

    private val roleByPreset = QwenRoles.shared.entries.associate { (role, preset) -> preset to role }
    private val directoryAliases = (6131..6137).associateWith { byId.getValue(it).zh + "（多情感）" } +
        (6139 to "少年梓辛/Brayan")

    fun roleIds(id: Int): Set<Int> {
        val role = roleByPreset[id] ?: id
        return setOfNotNull(role, QwenRoles.shared[role])
    }

    // Keep the original Kokoro synthesis id and sample. Only show a shared
    // name if the matching profile is present in this installation.
    fun sharedName(items: List<VoiceItem>, preset: Int): VoiceItem? =
        roleByPreset[preset]?.let { role -> items.firstOrNull { it.id == role && it.family == "neutts" } }

    // Resolve an exact selection or its preset alias without silently choosing a different role.
    fun equivalentVoice(items: List<VoiceItem>, preferred: Int): Int? =
        items.firstOrNull { it.id == preferred }?.id
            ?: items.firstOrNull { QwenRoles.shared[it.id] == preferred }?.id
            ?: items.firstOrNull { it.id == QwenRoles.shared[preferred] }?.id

    fun resolveVoice(items: List<VoiceItem>, preferred: Int): Int? =
        equivalentVoice(items, preferred)
            ?: items.firstOrNull { it.id in QwenRoles.shared }?.id
            ?: featured.firstOrNull { id -> items.any { it.id == id } }
            ?: items.firstOrNull()?.id

    // The card describes the shared role, but audio, sample text and source
    // filters belong to the preset that will actually be played.
    fun displayProfile(item: VoiceItem) = byId.getValue(item.sharedRoleId ?: item.id)

    fun matches(item: VoiceItem, tab: VoiceCategory, saved: Set<Int>, engine: String?): Boolean {
        val preset = byId[item.id] ?: return false
        val role = displayProfile(item)
        return when (tab) {
            SAVED -> item.id in saved || role.id in saved
            ORIGINAL, BLEND, INTERNATIONAL, REPLICA, QWEN -> preset.matches(tab, saved, engine)
            else -> role.matches(tab, saved, engine)
        }
    }

    private val spaces = Regex("""\s+""")
    fun browse(items: List<VoiceItem>, tab: VoiceCategory, saved: Set<Int>, family: String? = null,
               query: String = ""): List<VoiceItem> {
        val terms = query.trim().split(spaces).filter { it.isNotEmpty() }
        val matches = items.filter { item ->
            val voice = byId[item.id] ?: return@filter false
            val engine = family ?: item.family
            val demo = voice.demoFor(engine)
            val shared = displayProfile(item)
            matches(item, tab, saved, engine) && terms.all { term ->
                shared.zh.contains(term, true) || shared.en.contains(term, true) ||
                    directoryAliases[shared.id]?.contains(term, true) == true ||
                    demo.zh.contains(term, true) || demo.en.contains(term, true) ||
                    demo.sample.contains(term, true) || VoiceCategory.entries.any {
                        matches(item, it, saved, engine) && (it.zh.contains(term) || it.en.contains(term, true))
                    }
            }
        }
        return matches.sortedBy {
            if (it.id in QwenRoles.shared) -1 else featured.indexOf(it.id).takeIf { rank -> rank >= 0 } ?: featured.size
        }
    }

    fun supports(id: Int, family: String?) = byId[id]?.let {
        it.family == family || (family == SpeechModel.BASE06.family && it.isReplica) ||
            (family == SpeechModel.Q06.family && (id in QwenRoles.mixes || id in QwenRoles.shared))
    } == true

    fun forFamily(items: List<VoiceItem>, family: String?): List<VoiceItem> {
        if (family == SpeechModel.KOKORO.family) return items.filter { it.family == family }.map { preset ->
            sharedName(items, preset.id)?.let { preset.copy(name = it.name, sharedRoleId = it.id) } ?: preset
        }
        if (family != "qwen" && family != "qwen-clone") return items.filter { it.family == family }
        val roles = items.filter { it.family == "neutts" && it.id in QwenRoles.shared }
        if (family == "qwen-clone") return roles
        // Each matched preset is displayed once, under its shared role name.
        val renamed = roles.map { QwenRoles.shared.getValue(it.id) }.toSet()
        return roles + items.filter {
            it.id !in renamed && (it.family == "qwen" ||
                (it.family == "kokoro" && it.id in QwenRoles.mixes))
        }
    }

    fun items(zh: Boolean, extra: List<VoiceProfile> = emptyList()) =
        (extra + voices).map { VoiceItem(it.id, if (zh) it.zh else it.en, it.family) }
    fun count(model: SpeechModel) = voices.count { supports(it.id, model.family) }
}
