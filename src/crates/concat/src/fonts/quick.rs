// SPDX-License-Identifier: AGPL-3.0-or-later
//! Project fonts shared with Android. Only the family crosses the device
//! boundary. The path and the bytes always come from this build.

pub(crate) struct Face {
    pub family: &'static str,
    pub label: &'static str,
    pub file: &'static str,
    pub data: &'static [u8],
}

macro_rules! face {
    ($label:literal, $family:literal, $dir:literal, $file:literal) => {
        Face {
            family: $family,
            label: $label,
            file: concat!("quick-v1-", $file),
            data: include_bytes!(concat!("../../../../../assets/quickcut/", $dir, $file)),
        }
    };
}

// Same order and same local filenames as TextFace and QuickProjects.fontCommand.
pub(crate) static FACES: &[Face] = &[
    face!("粗黑", "BK Bold", "", "bold.otf"),
    face!("特粗黑", "BK Heavy", "", "black.otf"),
    face!("宋体", "BK Song", "", "song.otf"),
    face!("楷体", "BK Kai", "", "kai.ttf"),
    face!("得意黑", "Smiley Sans", "fonts/", "smiley.otf"),
    face!("荆南缘默", "KN Yuanmo SC", "fonts/", "yuanmo.ttf"),
    face!(
        "站酷黄油",
        "ZCOOL QingKe HuangYou",
        "fonts/",
        "huangyou.ttf"
    ),
    face!("滑油字", "WDXL Lubrifont SC", "fonts/", "lubri.ttf"),
    face!("站酷快乐", "ZCOOL KuaiLe", "fonts/", "kuaile.ttf"),
    face!(
        "猫啃什锦黑",
        "MaokenAssortedSans-Lite",
        "fonts/",
        "assorted.otf"
    ),
    face!("霞鹜漫黑", "LXGW Marker Gothic", "fonts/", "marker.ttf"),
    face!("寒蝉全圆", "ChillRoundF", "fonts/", "chillround.ttf"),
    face!(
        "猫啃糖圆",
        "MaoKenTangYuan (beta)",
        "fonts/",
        "tangyuan.ttf"
    ),
    face!("站酷小薇", "站酷小薇体", "fonts/", "xiaowei.ttf"),
    face!("马善政", "Ma Shan Zheng", "fonts/", "mashan.ttf"),
    face!("龙藏体", "Long Cang", "fonts/", "longcang.ttf"),
    face!("志莽行书", "Zhi Mang Xing", "fonts/", "zhimang.ttf"),
    face!("流江毛草", "Liu Jian Mao Cao", "fonts/", "maocao.ttf"),
    face!(
        "缝合像素",
        "Fusion Pixel 12px Prop zh-Hans",
        "fonts/",
        "pixel.ttf"
    ),
];

pub(crate) fn find(family: &str) -> Option<&'static Face> {
    FACES.iter().find(|face| face.family == family)
}

#[test]
fn desktop_picker_matches_android_file_backed_faces_in_order() {
    let android = include_str!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../../android-native/app/src/main/java/app/concat/editor/quickcut/TextFace.kt"
    ));
    let entries = android.lines().filter_map(|line| {
        let mut fields = line.split('"').skip(1).step_by(2);
        let (label, family, file) = (fields.next()?, fields.next()?, fields.next()?);
        (!file.is_empty()).then_some((label, family, file.rsplit('/').next()?))
    });
    assert_eq!(
        entries.collect::<Vec<_>>(),
        FACES
            .iter()
            .map(|f| (f.label, f.family, f.file.trim_start_matches("quick-v1-")))
            .collect::<Vec<_>>()
    );
}
