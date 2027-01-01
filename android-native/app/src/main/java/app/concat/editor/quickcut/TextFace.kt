// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.quickcut

/** The family must match the fontdb name inside the asset. The renderer does not alias it. */
internal enum class TextFace(val label: String, val family: String, val file: String, val weight: Double) {
    Regular("默认", "Noto Sans CJK SC", "", 400.0),
    Bold("粗黑", "BK Bold", "bold.otf", 700.0),
    Heavy("特粗黑", "BK Heavy", "black.otf", 900.0),
    Song("宋体", "BK Song", "song.otf", 700.0),
    Kai("楷体", "BK Kai", "kai.ttf", 400.0),
    Smiley("得意黑", "Smiley Sans", "fonts/smiley.otf", 400.0),
    Yuanmo("荆南缘默", "KN Yuanmo SC", "fonts/yuanmo.ttf", 900.0),
    Huangyou("站酷黄油", "ZCOOL QingKe HuangYou", "fonts/huangyou.ttf", 400.0),
    Lubri("滑油字", "WDXL Lubrifont SC", "fonts/lubri.ttf", 400.0),
    Kuaile("站酷快乐", "ZCOOL KuaiLe", "fonts/kuaile.ttf", 400.0),
    Assorted("猫啃什锦黑", "MaokenAssortedSans-Lite", "fonts/assorted.otf", 400.0),
    Marker("霞鹜漫黑", "LXGW Marker Gothic", "fonts/marker.ttf", 400.0),
    ChillRound("寒蝉全圆", "ChillRoundF", "fonts/chillround.ttf", 400.0),
    Tangyuan("猫啃糖圆", "MaoKenTangYuan (beta)", "fonts/tangyuan.ttf", 400.0),
    Xiaowei("站酷小薇", "站酷小薇体", "fonts/xiaowei.ttf", 400.0),
    Mashan("马善政", "Ma Shan Zheng", "fonts/mashan.ttf", 400.0),
    Longcang("龙藏体", "Long Cang", "fonts/longcang.ttf", 400.0),
    Zhimang("志莽行书", "Zhi Mang Xing", "fonts/zhimang.ttf", 400.0),
    MaoCao("流江毛草", "Liu Jian Mao Cao", "fonts/maocao.ttf", 400.0),
    Pixel("缝合像素", "Fusion Pixel 12px Prop zh-Hans", "fonts/pixel.ttf", 400.0);

    val fixedWeight get() = this != Regular && this != Bold && this != Heavy
}
