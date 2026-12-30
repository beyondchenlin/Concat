# BK CUT 0.2.15 发行验收复核

2026-12-30 · 同步分支 `sync/upstream-88fbda887f9e` · 已合入上游 `88fbda88` · 候选 `1f802ea2b82248bc3c2f41e4dd8fb390a0121045`

**暂不正式发行。** 本次复验基于[上轮发行前验证](upstream-sync-20261230-88fbda88-prerelease.md)和[Windows 打开工程修复](upstream-sync-20261230-88fbda88-windows-project-open.md)。本次随报告提交的是验收材料和合入补丁，应用代码未变。未合入开发区、签署正式包、上传或分发。下文的日志与构建产物在同步工作树的 `.build/verify/accept/`，不随 Git 分发。

## 候选与升级

- 工作树干净时锁定源码。上游是候选的祖先。分别将上游、已提交的 `dev`（`c5873ddf`）与候选预合并，树均为 `6c48d5a81ced62331aa74cead4b88f1e9f7b9cbb`，与候选一致。开发区未提交改动仅在单独工作树验证。
- Windows 采用 `8f2fc23c` 优化构建。与候选之间只有验收文档变更。Inno 测试安装器使用独立 AppId 和临时用户目录。验证 0.2.14 安装、原目录升级至 0.2.15、卸载保留工程标记、重新安装 0.2.14、最终卸载。三次运行均正常退出，逐阶段核对 22 个文件。非空目标目录和变更升级目录均被拒绝，原文件未变。回退验证不涵盖正式身份或新版工程降级。
- Android 按正式包名重编两个 ABI，生成并比对 Kotlin 绑定，校验本地输入回执，离线构建未签名 Release。核对 `com.beyondchenlin.bkcut`、版本码 16777743、最低 API 26、目标 API 35、主入口、备份禁用、无调试或测试入口、许可证、ZIP 完整性和 16 KB 对齐。两个 ABI 各 6 个动态库，验证 ELF 加载段、目标架构和打包前后字节一致性。与上轮 APK 逐项比较，206 项中仅两份 `libconcat_mobile.so` 内容变化，清单一致。
- 36 项 Python 脚本测试通过。基础分支 3116 处源码清单精确匹配，语言与历史凭据标记检查无新增发现。禁发脚本按预期返回 1。

## Windows 多轨工程

合成工程使用 96 份路径各异的短片，4 轨各 24 个片段，共 48 秒。沿用上轮 `WM_NULL` 采样法，测量预览就绪后至关闭前的最长消息等待。每次使用新工程副本，核对 `project.concat` 的完整 JSON。日志见 `multi1` 至 `multi3` 和 `{cardapp2,workopen}-*`。

| 无工程缓存，交替运行三组 | 打开耗时（毫秒） | 就绪后最长消息等待（毫秒） | 等待中位数 |
|---|---|---|---:|
| 修复前 | 317、114、109 | 964、744、553 | 744 |
| 修复后 | 355、186、207 | 348、294、232 | 294 |

新版的就绪后等待缩短，打开耗时中位数从 114 增至 207 毫秒。另三次新版压力样本与大量文件扫描和编译并行，前两次无工程缓存，第三次复用首次缓存，最长等待依次为 649、303、1056 毫秒。停止文件扫描后的交替测试中仍有编译任务，不能据此确定单一原因。另在本轮编译、模拟器和文件扫描退出后，交替运行新版无缓存和有缓存工程各三次。预览就绪后最长消息等待分别为 494、245、240 毫秒和 242、337、264 毫秒。首次无缓存运行在预览就绪前有 1016 毫秒内部告警，同阶段测得一条 901 毫秒的消息等待。该告警与就绪后的指标分开记录。

合计 15 次均正常关闭，工程内容不变，新版均完成四个面板绘制且无回退。仍有偶发秒级停顿风险。未验证网络盘、真实长片或其他显卡。

## 自动化回归

| 范围 | 结果 |
|---|---|
| Windows 桌面 `concat --lib` | 648 项全量枚举，637 通过，11 项显式忽略。其中 7 项通过下述离线补跑，合计通过 644 项 |
| Windows 宿主 `concat-host --lib` | 469 项全量枚举，464 通过，5 项显式忽略，其中 3 项已补跑通过，合计通过 467 项 |
| `concat-mobile --lib` | 32 通过 |
| `concat-effects --lib` | 84 通过 |
| Android 基础和语音联合 JVM | 分别通过 72 和 92 项，无跳过 |

桌面先做 225 项针对性验证，再对同一测试二进制使用隔离用户目录串行执行全套。定向结果不重复计数。额外七项用隔离副本、合成短片、离线 Whisper 与 TransNet 模型执行，覆盖镜头检测与批量导出、语音识别与片段重排、历史库导入重开、图集原件配对、跨设备私有包、WebView2 离线页、音频及风格化镜头。结果见 `suite.log` 和 `extended.log`。未执行的四项是 `interactive_profile_check`、`live_profile_probe`、`live_task_center_callbacks` 和 `public_work_survives_index_interruption`。

宿主单独补跑双输出端点静音切换、全部 134 张特效卡片绘制、12 秒合成片在 6 秒处的音频切分。未使用个人 CapCut 草稿，也未提供独立的 Real-ESRGAN 模型给增强计时探针，相关专项不计为通过。套件计数沿用 Rust 测试器口径，依赖模型、设备等条件的内部可选路径未必全部执行。

## Android 真引擎运行

重新编译两种架构的隔离引擎，比较生成的 Kotlin 绑定。运行包为带自动冒烟入口的 `com.beyondchenlin.bkcut.synctest` 调试包，正式未签名 APK 仅做静态验收。测试使用独立的 API 35 AVD。设备名、页大小、包名、目标 ABI 及安装后 `primaryCpuAbi` 分别核对。对每个成功样本执行以下验证。

1. 将合成短片 `picture-starts-late.mov` 放入隔离包私有目录，回读核对字节。
2. 实际导入、写入时间线、保存关闭、重新打开并比较片段，生成 180×320 预览。
3. 导出后从私有目录回读原生运行报告，确认成片字节数一致。用 FFmpeg 完整解码，核对 2 秒素材、720×1280、60 帧、H.264 和 AAC。各成功样本的媒体及预览文件摘要一致。

| API 35 测试路径 | 基础版 | 本轮语音联合版 |
|---|---|---|
| 4096 字节页，x86_64 | 通过 | 通过 |
| 16384 字节页，x86_64 | 通过 | 通过 |
| 4096 字节页，强制 ARM64 转译 | 3 核通过，4 核启动失败 | 3 核单独安装通过，覆盖启动有异常，4 核启动失败 |

### 异常与复测

- 4 KB 环境下原模拟器配置两次在导出期间退出，第二次有宿主崩溃转储。后续用 `-gpu swiftshader -feature -Vulkan -skin 540x1080` 完成复测。多项环境参数同时变化，未确认单一原因。没有修改应用图形后端。
- 两次异常退出后的模拟器保留了旧应用 UID 的工程目录。重装首次运行遇到一次目录权限拒绝，同一包原地重启成功。另建干净 4 KB AVD，首次安装与卸载重装各完成一轮，均通过。未绕过目录身份检查，保留异常退出后恢复的风险。
- 强制 ARM64 采用 `libndk_translation.so`。同一 4 核 AVD 下，基础版两次、本轮联合版和历史 `joint3-arm.apk` 各一次在 `libonnxruntime.so` 初始化期间崩溃，位置均为 `0x9caedc`。三个包的 ARM64 ONNX 库摘要完全相同。仅将该 AVD 改为 3 核后，基础版和历史包完成全流程。本轮联合版覆盖安装启动时出现过一次 `libandroidfw.so` 的 `AssetManager2::GetBag` 崩溃。在另一台 3 核 AVD 中先卸载原隔离包，重新安装联合版，再保留数据重启。两轮均完成全流程。日志见 `arm-4cores.log`、`3-joint-crash.log`、`3-fresh.log` 和 `3-again.log`。尚未证明覆盖安装崩溃的根因。
- 常规 x86_64 模拟器安装应保留其原生 ABI。强制转译仅用于补充测试，未证明物理 ARM64 的运行稳定性，也没有据此替换 ONNX 库或取消任一架构。

## 语音开发区合入预演

另建 `D:/BK-CAT-accept-1f802ea2`，只在该工作树对齐换行后完成三方合并。核对 195 个开发输入和四份 CPU / Vulkan 原生库，`joint4-input.json` 摘要为 `2ffae0b72089157acc6903fd31e1251cca70fec7d79fa1f1f0c161efd41488fc`。验收中再次计算，199 项保持一致。第三方声明、ConcatApplication、API Model、EditorScreen、EditorViewModel 五个共同修改文件自动合并成功。

旧版补丁把新增记录放在品牌清单末尾。`94bba8bf` 增加三条 Windows 记录后，旧上下文已无法匹配。本次将插入位置移到稳定的清单项之间。两份旧补丁应用到历史基线的记录集合与修订前完全一致。三份补丁分别在 `df7071eb` 与 `1f802ea2` 完成应用检查及实际应用，保留当前分支新增的 Windows 记录。另复现了 Windows 将补丁检出成 CRLF 后导致三份补丁全部无法应用的问题。通过 `.gitattributes` 将 `docs/reviews/*.patch` 固定为 LF。用 `git -c core.autocrlf=true checkout-index` 重新检出，三个文件与原补丁逐字节相同，分别通过 `git apply --check`。选择匹配输入的**一份**补丁，不能叠加。

| 语音快照 | 对应的清单补丁 |
|---|---|
| 早期 52 文件快照 | [离线语音](upstream-sync-20261230-88fbda88-tts.patch) |
| 62 份试听 | [音色目录](upstream-sync-20261230-88fbda88-voice-catalog.patch) |
| 本轮 150 份试听及 Vulkan | [本轮合入补丁](upstream-sync-20261230-88fbda88-voice-vulkan.patch) |

本轮先逐项检查相对基础清单的 48 处新增和 1 处失效记录。相对 62 份试听版本，新增的七处为四个内部包声明、两项 Kotlin 导入和一处语言读取。临时合入后严格检查的 3163 处源码全部匹配，语言检查无新增发现。150 份 OGG 在两个单架构联合包内逐个比对，FFmpeg 完整解码为单声道 24 kHz PCM 后 150 份摘要均不同，时长约 2.47 至 6.39 秒。此项覆盖打包和试听文件，未验证本轮新增 Vulkan 推理、真实语音合成的音质或耗时。

在含相应语音改动的临时合入分支上执行以下检查。若代码或清单已变，重新逐项复核差异，禁止把过期例外直接加入基础分支。使用未占用的输出文件名。

```powershell
New-Item -ItemType Directory -Force .build | Out-Null
git apply --check docs/reviews/upstream-sync-20261230-88fbda88-voice-vulkan.patch
if ($LASTEXITCODE) { throw "补丁与当前分支不匹配" }
git apply docs/reviews/upstream-sync-20261230-88fbda88-voice-vulkan.patch
if ($LASTEXITCODE) { throw "补丁应用失败" }
python scripts/bkcut-brand-source-inventory.py --repo . --registry scripts/bkcut-brand-source-review.json --strict --out .build/voice-inventory.json
if ($LASTEXITCODE) { throw "源码清单核对失败" }
python scripts/bkcut-brand-check.py --repo . --out .build/voice-locales.json
```

## 产物摘要

| 产物 | SHA-256 |
|---|---|
| Windows 隔离优化主程序 | `a5f245dad5a04024e3021d00761989af0d125a3821d473156b40b342a7a5462b` |
| 0.2.14 QA 安装器 | `cb76ef5a3afa44e79ee62319cac4edfa971d1da904a6f59bce3e0a36b2ad30fb` |
| 0.2.15 QA 安装器 | `8919dfd7bce664e52d154bb53fcfebb404f1fe99ae18bcb754597549803cad99` |
| `BK-CUT-0.2.15-1f802ea2-Release-unsigned.apk` | `efd55a53b0b278a153818c8516bb507295954d879c7af6e430e8bd0d194eff58` |
| `native-receipt.json` | `67bb48af02426b0253843c7a145ce445c67880e2cc145172abbb501127c93303` |
| `base.apk` | `59f2f325d5ac697ce612da0f0be0de95ffeb957651b060f2c546d6f5c1007318` |
| `joint4.apk` | `47f7ce9f93b4c9bcb5fe43cd3fc3a85d59b3584ea698cbf50a4ea6fad19d9dea` |
| `joint4-arm.apk` | `a30ffc6bb42ec085d7de3c6165534934921d9959b18cc7ca46499ed4ed43d60d` |
| 成功的 Android 冒烟成片 | `2822e01adb25c034cca283a4cc8f836e52d76ba4705875d7f88af6c7073b4c20` |

## 仍需完成的发行条件

按[同步规范](../UPSTREAM-CONTRACT.md)保持禁发。未来合入提交需要单独验收。上轮 Windows 长片导出记录仅供同一应用代码的对照，本轮未重跑该专项。

- 确定最终合入提交，执行 G3、G3I、G4 适用的完整原矩阵、全部必要的 P0 与两轮独立代码审查。联合语音快照尚未合入。
- 需要物理 ARM64 设备、硬件编解码与实际试听，以及 Windows 默认输入输出设备实际切换。未调整此机系统默认设备。
- 补齐经授权的公开样本和登录态四项、真实计费模型 T05b。本轮未使用用户会话或付费接口。
- 在具备正式签名材料和发布授权的环境中验证同身份安装、迁移、回退与渠道。测试身份、未签名包和模拟器证据均不能解除禁发。
