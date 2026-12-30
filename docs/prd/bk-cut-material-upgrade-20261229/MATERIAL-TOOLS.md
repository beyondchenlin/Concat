# BK CUT 素材工具与快剪配置

2026-12-30 · Windows 和 Android 隔离测试版

## 操作

| 任务 | Windows | Android |
| --- | --- | --- |
| 分离音频 | 选中本地视频，在「学习稿」点「分离音频」。结果进入「本地 / 音频」，可打开目录或存入常用 BGM。 | 在视频的「更多」点「分离音频」。写入 Music/BK CUT 和编辑器本地副本。再次选择「打开音频」可试听、另存 M4A、存入常用 BGM 或送快剪。 |
| 图集选页 | 在图集详情用上一页、下一页预览，点「选此页」。可导出原件、送快剪或一键剪辑。 | 素材库「更多」进入「图集选页 · 导出原件」，依次点页，再选择导出原件、送快剪或创建剪辑。 |
| 学习稿 | 在作品详情生成、编辑或保存学习稿，点「配音剪辑」创建含独立语音轨道的新工程。 | 从播放页进入「作品文案」的「学习稿」，点「送去配音」。在手机语音面板复核内容、选择语速，点「朗读并放在播放头处」。 |
| 快剪配置 | 「镜头分割」里按「切换快剪配置」轮换，选好镜头后点「送快剪」。 | 「镜头分割」里点「快剪配置」，选用保存的配置或内置样式，点「送快剪」。 |

分离音频保留第一条 AAC 音轨的编码数据。没有音轨或没有 AAC 时提示原因。图集默认全选原顺序，点选后只按点选顺序处理，再点同一页可取消。导出保留原始文件，文件名前加排序号。

学习稿按照作品原文的首句、中段、尾句生成，剔除链接和话题，已有内容需要确认才替换。Windows 使用本机已安装的中文或英文系统语音，通过标准输入传递学习稿，缺少语音包时给出提示。Android 使用 BK CUT 的文字转语音面板和手机语音引擎。语音与原声分轨，保留原声，音量可在编辑器调整。

「原片直剪」继续保留原尺寸和原声。选用样式时，内置四种文字样式默认竖屏，常用配置沿用其画布、文字外观、偏移和可用配乐。选镜直接使用原片区间，配乐超长时在画面末尾截断，短配乐不循环。优先使用学习稿，空稿回退到作品文字。文案按三行一张分到多个可编辑文字片段，最长 120 张，按帧分配时间。文字卡按片长平均分配，逐句对口型请使用编辑器自动字幕。此次快剪配置指 BK CUT 内置样式和用户保存的常用配置，未实现任意第三方工程模板的槽位映射。

## 源码依据

对照 [AudioTrackExport.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/AudioTrackExport.java)、[AlbumFiles.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/AlbumFiles.java)、[StudySheet.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/StudySheet.java)、[LibraryActivity.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/LibraryActivity.java) 的实现。BK CUT 在 Rust 和 Slint、Kotlin 和 Compose 中接入，使用现有编辑、配乐、字幕和工程接口。

## 实测记录

- 测试素材为 12 秒 480×320、30 fps 的测试片和从中取出的三张 JPG。测试时预置素材索引、学习稿、原片和快剪配置，不依赖平台账号。下载链路的回归范围另见 [下载记录](DOWNLOADS.md)。
- Windows 工作台和 Android 15 x86_64 模拟器都按第 3、1 页生成 10 秒工程。两端导出原件的 SHA-256 与原图逐一相同。两端分离后的 M4A 各有 219 个 AAC 包，逐包与输入匹配。安卓公共音乐目录与本地副本的 SHA-256 也相同。
- Windows 验证中英文系统语音，英文样例生成 4.32 秒语音并进入图集工程。安卓在界面取消覆盖学习稿，确认校对文字进入配音面板，生成约 9.21 秒的独立 WAV 轨道。两次配音使用不同长度的稿子。
- 快剪以同一原片第 3、1 镜测试。工程源入点依次为 6、0 秒，画面共 6 秒，画布为 1080×1080。配乐来自测试片旁白，超过 10 秒，入轨后为 6 秒。检查文字卡的源文字及 0、2、4 秒三个起点。
- 两端实际导出了 H.264/AAC MP4，ffprobe 读回均为 1080×1080、180 帧、音视频各 6 秒。两份成片均已用 FFmpeg 完整解码，工程中三张文字卡各 2 秒，核对六句稿件均保留。Windows 工作台 59 项通过，含真实导出。
- Windows 验证使用工作台集成测试和隔离启动检查，未对全部桌面控件逐一实点。安卓通过系统目录选择器和编辑界面操作，已校验调试签名和安装包哈希。ARM64 仅做构建及原生库核对，未做真机测试。长视频、大图集、超大字号与极端偏移另需实机回归。
- Windows 在 `src` 下运行 `cargo test -p concat --lib bkcut_workbench -- --include-ignored --skip public_work_survives_index_interruption --test-threads=1`。先按 [原片分析](ANALYSIS.md) 设置测试环境，在 `BK_CUT_STUDY_OUTPUT` 放入 `page1.jpg` 和 `page3.jpg`。本轮跳过需要实时平台链接的网络测试。
