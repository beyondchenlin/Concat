# 素材库原片分析

2026-12-30 · Windows 和 Android 隔离测试版

## 操作

- Windows 在素材库选中已落盘的单个视频，在右侧切换「学习稿」「提取文案」「镜头分割」。本地导入和下载视频使用同一入口。
- Android 在已下载视频的「更多」或播放页学习稿中打开「提取文案 · 镜头分割」。仅有链接的清单项需先下载，图集不进入视频分析。
- 识别在本机完成。先在设置安装字幕识别模型，在分析页点模型名切换。未装模型时也可分镜。修改口播后逐段保存，再导出 TXT、SRT 或追加到学习稿。保存校对不会改写平台原始标题。
- 镜头表 CSV 按原片顺序列出毫秒起止位置和重叠口播。跨两个镜头的句子会出现在两行。建工程按点选顺序排列，重复点选会取消选择。单次最多 1023 段，默认使用原片宽高和 30 fps。
- Windows 工程直接引用原片，请保留源文件。安卓从分镜建工程时把原片复制到编辑器媒体目录，多个镜头共用一份。删除下载文件前仍会检查其他工程是否直接引用它。请预留一份原片的空间。

## 实现和边界

对照独立版 [AnalysisActivity.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/AnalysisActivity.java) 的原片分析、回放、导出入口和 StudySheet 的学习稿操作。Windows 采用 Slint，安卓采用 Compose，双方调用 `concat-footage/src/material.rs`。安卓通过现有 `EditorApi.call` 转发 `material.analyze`。未引入第二套识别运行时。

- `Transcriber` 直接读取默认音轨，不要求先建工程。识别结果按原片指纹和模型保存，校对额外按素材编号隔离。切换素材后过期回调不应写到新素材。回听与字幕时间均相对原片起点。
- 快速分镜使用 `Shots::find` 和编辑器已有的 `Shots` 缓存。最后的毫秒边界向下取整，防止精确剪辑超出原片。原片替换后需要重新打开。两端均通过 `batch` 和 `addMediaClipExact` 添加选中的片段，保留源入出点。
- 新建或追加时使用独立建轨与一次片段批处理。分析缓存命中会直接复用结果。

## 选镜、搜索与复用

本轮对照独立版 [ShotAnalysis.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/ShotAnalysis.java)、[AnalysisModels.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/AnalysisModels.java) 和 [ClipExport.java](https://github.com/beyondchenlin/material-library-android/blob/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material/ClipExport.java)。两端共用 Rust 的推理、区间导出、口播检索和引用检查。

| 操作 | 行为与范围 |
| --- | --- |
| 选择分镜方式 | 在「镜头分割」点「快速分镜」切换到 TransNetV2，再开始分割。首次使用下载约 31 MB 的 ONNX 模型并验证 SHA-256，之后可离线使用。快速分镜无需该模型。 |
| 批量 MP4 | 按点选顺序逐镜输出，选目录后每镜一个文件。安卓通过系统目录选择器授权写入。取消后保留已经完成的文件。 |
| 送快剪 | 用所选源区间创建快剪工程并进入编辑器。保留原声与可编辑的入出点，无需中间 MP4。默认原片直剪，也可选用四种内置样式或已保存的快剪配置，详见[素材工具与快剪配置](MATERIAL-TOOLS.md)。 |
| 追加工程 | Windows 选择含 project.concat 的目录，安卓从工程列表选择。新建轨道并从原工程末尾接排，原有片段不移动。 |
| 搜口播 | Windows 在素材库右栏点「搜口播」，安卓从素材库右上角「更多」进入「全库口播搜索」。搜索已提取及已保存校对的句子，点结果定位原片。 |
| 编辑器字幕 | 同一原片、音轨、模型和兼容的语言设置可复用口播。按源区间截断时间并转换为片段内时间。通过分镜入口关联的工程可读取该素材的校对。若素材识别使用自动语言，建议编辑器也选「自动」。显式指定不兼容语言会重新识别。 |
| 删除保护 | 删除前核对默认工程目录、已登记工程和快剪工程中直接引用的媒体路径，含已打开的恢复文件与上一版备份。命中或检查出错时保留素材。未登记且移出工程目录的工程不在检查范围内。 |

## 本轮实测（2026-12-30）

- Windows 工作台 56 项通过，含真实模型推理、逐镜导出与取消、校对搜索、子段缓存、引用检查、快剪登记、追加与重开。第 4、1、3 镜建成 9 秒工程，追加第 2 镜后为 12 秒，仍只有一份媒体。隔离版启动器通过启动检查。Windows 验收采用工作台测试和启动检查，尚未逐个点击桌面按钮。
- Android 15 x86_64 模拟器安装隔离包并操作界面。实测搜索校对词、定位、下载模型、分镜、系统目录写入、送快剪、追加、编辑器字幕和删除保护。第 3、2 镜生成 6 秒快剪，追加第 4、1 镜后，读回工程确认源起点依次为 6、3、9、0 秒，时间线起点为 0、3、6、9 秒，共用一份媒体。对另一个仍直接引用下载原片的工程执行素材删除，看到引用提示并确认原片还在。ARM64 已构建并核对包内原生库，未做真机验收。
- 两端对 12 秒测试片的 TransNetV2 切点均为 3、6、9 秒。Windows 输出第 4、1、3 镜，Android 输出第 3、2 镜。用 ffprobe 核对 5 份 H.264/AAC 均从零开始，音视频各 3 秒。逐个解码均有 90 帧，首尾帧缩至 96×64 RGB 后与对应原片帧的通道平均绝对误差不超过 3（满量程 255）。单声道 16 kHz 互相关峰值均在 0 毫秒，相关系数为 0.9965 至 0.9999。这些数字仅描述本次样片。
- 模型 [TransNetV2 ONNX](https://www.modelscope.cn/xiaoxiaolyc/transnetv2-onnx/resolve/b891848a0e6d93a3c477c31963581f355e1b09f2/transnetv2.onnx) 的 SHA-256 为 `336870e6f49bf6aaefacbc1277dcc03ef20dda4ce6377b28df92f26d7a1645b2`。

## 回归方法

Windows 在 `src` 目录运行 `cargo test -p concat --lib bkcut_workbench::analysis`。完整用例需设置 `BK_CUT_STUDY_CLIP` 和 `BK_CUT_STUDY_MODEL` 为绝对路径，并把 `BK_CUT_STUDY_OUTPUT` 指向独立的测试输出目录。首次运行模型分镜需联网。命令末尾加 `-- --include-ignored`。输入为带英语旁白的 480×320、30 fps、12 秒 H.264/AAC 测试片，每 3 秒切换测试图、白色、彩条、黑色，模型为本机 Whisper tiny。测试在隔离目录验证无模型分镜、音频窗口解码、整片识别、校对隔离、过期原片拒绝、导出文本以及按 4、1、3 镜顺序建工程并重开。

## 前一轮基础功能实测

Windows 工作台在隔离目录运行了 54 个用例，全部通过。网络下载实测未在本轮重复。测试片识别到 6 段口播，切点为 3000、6000、9000 毫秒。回听窗口从 2350 到 3560 毫秒，检查了解码采样长度。工程重开后 3 段的源起点依次为 9000、0、6000 毫秒，工程全长 9 秒。Windows 隔离启动器的启动检查通过。未进行人工听感测试。

Android 隔离 APK 包含 arm64-v8a 和 x86_64 两种 ABI。核对了包内两份原生库的 Build ID 并通过 APK 签名校验。ARM64 仅做编译、打包和签名检查。ARM 转译下 ONNX Runtime 初始化异常，模拟器验收使用原生 x86_64 路径。

在 Android 15、x86_64 全新模拟器上使用主机显卡，实际从素材列表打开分析页。通过调试环境预置了同一原片、素材索引及模型，未连接平台。识别得到 6 句，首句从 110 到 2350 毫秒。为核对保留效果，给首句末尾追加 OK 并保存，追加到学习稿后在学习稿记录中读到该句。回放第 2 镜出现白色画面。按 4、1、3 镜建立 9 秒工程，编辑器出现对应的三段缩略图。读取工程文件后确认只有一份带音频的原片，三段源起点分别为 9、0、6 秒，时间线起点为 0、3、6 秒。

返回素材、再次打开分析页，已校对的文字和镜头表仍在。经系统文件选择器导出并读回 TXT、SRT、CSV，核对 6 行口播、6 条字幕、4 个区间及保存的修改，时间范围与 Windows 一致。本轮未在安卓真机上验证，也未覆盖中文准确率、长视频内存和多音轨场景。
