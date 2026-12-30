# 示例工程和字体

随包资源在 `assets/quickcut/`。Android 由 Gradle 暂存到 quickcut 资源目录，桌面端在编译时嵌入。示例项目在首次初始化时复制媒体至应用持久目录，后续打开无须下载。

| 文件 | 来源与用途 |
| --- | --- |
| day.mp4 | 本次用程序生成的竖版日出、山峦和水面动画，8 秒，540 × 960，30 fps。工程画布 1080 × 1920 |
| cover-one.png、cover-two.png | Android 首次安装时使用的示例工程封面，预先从两套工程生成，避免首次启动同时渲染。后续编辑仍可更新封面 |
| voice.m4a | 本地 Windows 语音合成生成的中文示例配音 |
| sun.m4a | 本次使用 Sound 生成的原创器乐背景音乐，示例中混音音量为 18% |
| shot-1.mp4 至 shot-7.mp4 | 为「快剪二」编程绘制的七段山湖动画，清晨到夜晚，每段 5 秒、540 × 960、30 fps。文件独立，首尾相接 |
| voice-35.m4a | 从项目已有的中文合成配音分出三句话，分别与 0、10、25 秒开始的字幕对齐，保留单条可替换的 35 秒音轨 |
| sun-35.m4a | 用 Sound 为山湖画面新生成的 35 秒纯音乐，以木吉他和钢琴为主。独立于旁白，响度调整后转 AAC，时间线上音量 18% |
| bold.otf、black.otf | [思源黑体简中子集](https://github.com/adobe-fonts/source-han-sans/tree/release/SubsetOTF/CN) 的 Bold 和 Heavy，改名 BK Bold 和 BK Heavy，附 OFL-hei.txt |
| song.otf | [思源宋体简中子集](https://github.com/adobe-fonts/source-han-serif/tree/release/SubsetOTF/CN)，改名 BK Song，附 OFL-song.txt |
| kai.ttf | [霞鹜文楷](https://github.com/lxgw/LxgwWenKai) 的 LXGWWenKai-Regular，改名 BK Kai，附 OFL-kai.txt |

没有使用外部歌曲录音。以上音频来源说明不代表公有领域或 CC0 声明。正式分发前应核对对应服务和合成语音的再分发条款。

附加字体采用 SIL Open Font License 1.1，许可证和原版权声明随包保留。以项目现有中文字体字符集和基础拉丁字符裁剪后重新命名。生僻字的覆盖由字体子集和系统回退能力决定。现有工程保留原来的字体选择。
