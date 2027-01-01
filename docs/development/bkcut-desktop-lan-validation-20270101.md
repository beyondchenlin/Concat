# BK CUT 桌面下载与局域网同步验证记录

基准为 [PRD v1.2](../prd/bk-cut-desktop-and-lan-20270101/PRD.md)。本记录只覆盖开发环境，不能作为签发安装包或解除发布阻断的凭据。测试使用 Windows x64、隔离身份和标记过的测试数据根目录。

## Part A 评审追踪

| §5 项 | 实现与本地验证 | 尚需验证 |
|---|---|---|
| R1-P0-1、R2-P1-5 | network.rs 的 WinHTTP、PAC、SOCKS5 远端解析、代理排除项、虚拟路由判断和私网拒绝。回环 PAC 和 SOCKS5 用例通过 | 实际 TUN 路由切换、四站 CDN |
| R1-P0-2、R2-P0-7 | public_link 和 internal_fetch_link 分离。任务链接按 24 小时过期，导出另行脱敏。临时 Cookie 在取得写锁后清扫，过滤 SSO 域并限制 DACL | 用户账号登录后检查浏览器持久化、退出和多窗口 |
| R1-P0-3 | 仅合成的 XHS 原始视频路由在 401、403、404 受控回退。KS 空 manifest 与长视频有解析测试 | 真实作品可用性 |
| R1-P0-4、5 | 站点 STA 复用环境，保留事件源等候 BrowserProcessExited。两项本机 WebView2 离线测试单独执行。捕获按导航代际、ID、范围和大小筛选 | OAuth、四站 SPA 真实连续切页与并发关窗 |
| R1-P0-6 | 工作台、账号、工具均由 AppDirs.data 派生，Windows 专用实现按目标编译 | 未进行 macOS、Linux 构建 |
| R1-P0-7 | concat-media 固定夹具覆盖非零时间戳、静音单轨、WebM。分片归入 Batch 所有权范围 | IG DhhibISSGAL 实际分辨率、播放、取消 |
| R1-P0-8、R2-P0-7 | 固定归档散列、Windows 签名、Ed25519 篡改拒绝、Job 退出、锁和临时文件测试。更新第三方清单 | 生产签名、真实 SOCKS5 下载和低指令集硬件 |

### 离线复测

在 src 工作区加载本地原生依赖路径，使用 BK_CUT_BUILD_IDENTITY=isolated、RUST_TEST_THREADS=1 和测试数据根。

```powershell
cargo test --offline --locked -p concat --lib
cargo test --offline --locked -p concat-media --lib mux_dash
cargo test --offline --locked -p concat --lib bkcut_workbench
cargo test --offline --locked -p concat --lib webview2_offline -- --ignored
cargo test --offline --locked -p concat --lib offline_runtime -- --ignored
cargo build --offline --locked -p concat --bin concat
```

A1 全库 646 通过、11 忽略。A2 合流 1 通过，工作台 82 通过、12 忽略，WebView2 另跑 2 通过。A3 自查后工作台 85 通过、14 忽略，WebView2 另跑 2 通过，运行时另跑 1 通过。运行时夹具由 BKCUT_TOOL_FIXTURES 指向目录，包含与 tools.rs 固定哈希匹配的 python.zip、socks.whl 和 yt-dlp。测试不安装到正式用户目录。

固定版 yt-dlp 实测拒绝 --proto，选择与下载两步均用 [protocol=https] 格式筛选。该筛选约束媒体格式，不能替代对工具内部网络请求的独立审计。热更新从 tools/yt-dlp/update.json 读取 version、sha256、signature。构建时 BKCUT_YTDLP_ED25519_PUBLIC_KEY 需为 32 字节公钥的小写十六进制。签名消息是 UTF-8 编码的 `BKCut-yt-dlp-v1\n{version}\n{sha256}\n`，换行按 LF。没有生产公钥时拒绝更新，仍可使用固定版本。测试密钥不用于发布。


A3 再次运行全库测试 656 通过、14 忽略。第一次扫描发现原开发载荷 ggml-cpu.dll 超标，第一次冒烟缺少 VC 运行库。用本次构建的 whisper.cpp 源以 GGML_CPU_ALL_VARIANTS=ON、GGML_BACKEND_DL=ON、GGML_NATIVE=OFF、GGML_AVX2/FMA/BMI2/F16C=OFF 重建 CPU 分版，补入 VS 2022 VC143 CRT。未修改门禁与允许表。测试目录未包含 Vulkan 语音模块和发布签名，只用于隔离验证。下列三个命令全部返回 0，concat.exe 的 BMI 为 20，脚本预警线为 1000。启动与四种导出条件通过，未运行 SDE。

    bash scripts/ci/isa-scan.sh .build/prd-a3/verified/concat.exe
    bash scripts/ci/isa-scan.sh .build/prd-a3/verified/*.dll .build/prd-a3/verified/BK-CUT-Test.exe
    pwsh -NoProfile -File scripts/ci/smoke-windows.ps1 -Bundle .build/prd-a3/verified

## Part B 本地验证

### B0

- 桌面工作台以 index.lock 为写入前提。先准备两个临时文件，再替换 workbench.json 和 sync-meta.json。主库替换后不能因第二次替换失败回滚已被主库引用的原片。重新打开时用文件字节哈希恢复分面。旧测试模拟整个索引目录丢失时，需同时移除测试侧车。
- Android 仅在 noBackupFilesDir/sync/sync-state.json 存同步状态。沿用原 ImportJournal。复用下载校验时将 hasCompleteOriginal 提取为包内扩展函数。
- Rust 工作台 86 通过、14 忽略。Android 173 通过。网关构建无警告，独立测试程序使用临时目录、回环 TLS 和本机证书固定，核查旧授权、403 不影响 v1、撤权、独立令牌及 12 个并发心跳。

### 复测入口

在仓库根目录运行 .NET 命令，Rust 测试在 src 目录，Gradle 在 android-native 目录。使用隔离身份和本地 SDK、JDK 17 与真实 arm64-v8a 引擎。跨进程测试要先构建 Phone.Tests，测试进程需要回环 17421 端口空闲。

    dotnet build src/phone --no-restore
    dotnet run --project src/phone-tests
    cargo test --offline --locked -p concat --lib bkcut_workbench
    cargo test --offline --locked -p concat --lib phone_bridge_process -- --ignored --nocapture
    .\gradlew.bat --offline --console=plain --no-configuration-cache --max-workers=4 -Pabis=arm64-v8a :app:testDebugUnitTest

### B1

工作台 88 通过、15 忽略，另跑 phone_bridge_process 通过。真实 Windows 管道跨进程 CurrentUserOnly 客户端发起 32 个并发请求。测试覆盖环境变量清除、单实例、断开重连、模拟时间续期至 80 秒、超时释放和目录外路径拒绝。Slint 回调用模拟嵌套事件检验四种文件选择操作与未失焦草稿。未在实体手机慢网同时打开真实文件对话框。网关重新构建与回环测试通过。

### B2 至 B4 与最终复测

- B2 工作台测试 91 通过、15 忽略，另跑 Windows 管道用例通过。B2 与 B3 Android 单测均为 175 通过。B4 增加了原生工程、资产清单和联测，工作台测试 92 通过、16 忽略，独立管道用例通过。最终全库 663 通过、16 忽略，Windows 隔离身份可执行文件构建成功。两次 Windows 冒烟均启动成功且通过四种导出条件。
- .NET 8 网关和独立测试项目构建无警告。8 MiB 模式验证错误偏移、错误块哈希、非 identity、chunked 超长、块中断回滚、重开会话和双级取消。300 MiB 模式使用独立的客户端进程、随机夹具、真实回环 HTTPS 和替代 Rust 的 IBridge 测试实现。上传 80% 时注入断流，下载 80% 后关闭连接再用 Range 与 If-Range 恢复。最终 SHA-256 一致，续租 4 次，通过 184 次 2.5 秒限时心跳。测试网关宿主峰值工作集为 84,135,936 字节，不含负载发生器。未测正式 WinForms 进程与实机 Wi-Fi。
- 真实三端联测使用 Windows 进程内 Slint 测试事件循环、真实工作台写锁、命名管道、.NET 测试宿主、回环 Kestrel 与 Android 15 x86_64 模拟器。测试在独立只读 AVD 的临时数据中安装隔离调试包；通过 instrumentation 通道比对一次性核对码。第一次泄漏断言误匹配 privateRev，改为检测实际签名参数。原始 DASH 分片在 Android 上没有有效时长，联测改由 mux_dash 生成成片。Android 原生引擎按 prepareNative、prepareProfileStartup 顺序初始化。
- 此链路已验证设备配对、未失焦学习稿与手机稿冲突、手机端从 80% 部分文件续传、合流成片解码、元数据回推、100 页混合图集、预览批拉、相同内容去重、逐页哈希与索引发布、仅清理手机原片后电脑仍有 100 页。图集使用重复 JPEG 和视频，独立测试 300 MiB 大传输。未模拟 100 份不同的大文件。

复测使用仓库原有 Android 调试隔离身份、JDK 17 和 SDK 35。先构建两个测试宿主，独立 AVD 需要空白测试数据和 AndroidWifi。BKCUT_LAN_AVD 模式由 Phone.Tests 从 ANDROID_HOME 调用 adb，实际执行 am instrument -w -e phase lan com.beyondchenlin.bkcut.synctest.test/app.concat.editor.material.DownloadInstrumentation。避免同时运行两个占用 17421 的测试。下列 Gradle 命令在 android-native 运行，.NET 在仓库根运行，cargo 在 src 运行。

    dotnet build src/phone --no-restore --nologo
    dotnet build src/phone-tests --no-restore --nologo
    dotnet run --project src/phone-tests --no-restore
    $env:BKCUT_LARGE_TRANSFER='1'
    dotnet run --project src/phone-tests --no-build
    Remove-Item Env:BKCUT_LARGE_TRANSFER
    .\gradlew.bat --offline --console=plain --no-configuration-cache --max-workers=4 -Pabis=arm64-v8a :app:testDebugUnitTest :app:assembleDebug
    .\gradlew.bat --offline --console=plain --no-configuration-cache --max-workers=4 -Pabis=x86_64 -PdownloadProbe=true :app:assembleDebug :app:assembleDebugAndroidTest
    adb -s emulator-5592 install -r app/build/outputs/apk/debug/app-debug.apk
    adb -s emulator-5592 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    $env:BKCUT_LAN_AVD='emulator-5592'
    cargo test --offline --locked -p concat --lib lan_end_to_end -- --ignored --nocapture

不设置 BKCUT_LAN_AVD 时只跑 Windows 两进程联测。后续迭代也直接运行 cargo 刚构建的 concat-f0fce1071c114e1a.exe lan_end_to_end --ignored --nocapture。测试包要求全新临时实例，端口号按实例调整。勿对已有数据的设备执行清空操作。

### Part B 评审追踪与验收边界

| §5 项和验收号 | 已检查内容 | 边界 |
|---|---|---|
| R1-P0-9、R2-P0-2，B-1 | index.lock 后才启动单实例管道。受管文件打开时禁止共享删除，退出管道清理租约。读走后台快照，写走 Slint 并先捕获编辑区 | 模态重入、长流和真实写入分别执行，还需真实文件对话框与大传输同场 |
| R2-P0-4，B-2 | 取得同步许可后按需启用 SHA 索引。所有者路径检查拒绝盘外路径和重解析点。网关使用 data 下暂存，块校验、总哈希和解码后同卷转正。图集先验证所有页，再用 ImportJournal 切换索引 | 未切换 Windows 用户的实际漫游目录和本地盘，未实测物理断网 |
| R2-P0-3、P1，B-3 | 不修改 WorkbenchStorage.groups，旧授权默认不允许同步。拒绝同步与撤销设备分离。管道环境变量在启动时清除。模拟器获 403 后配对仍然有效且 v1 心跳继续，获 401 才标记撤权 | 尚未和完整 TTS/ASR 模型推理一起跑长时负载 |
| R2-P0-5、6，B-4 | 双文件漂移对账、分面时钟钳位、每设备基线、固定分页上界、补拉后推进游标、410、墓碑确认和显式编辑后的恢复。两设备逻辑用例检查双份稿及完整冲突备份。手机清理后重新从电脑拉取成功 | 过期用模拟时钟，未使用两台实体手机同时离线 30 天 |
| R2-P0-4、7、P1，B-5 | 审查下载队列到索引的单向锁序。模拟器真实队列处于 RUNNING 时同键同步跳过且无待发布目录，任务结束后可重试。用户操作启动 dataSync FGS 并成功取回已清理的图集。过滤短链键、签名串、凭据及本地状态，核对解密后测试响应 | 未对生产网络抓包，未触发 Android 系统六小时配额或真机移动流量切换 |
| R2-P0-1、7，B-6 | 真实网关拒绝夹带 Cookie、非许可查询和 CDN 地址，带测试 xsec_token 的已收录作品返回 already_downloaded，响应无令牌。Android 原生引擎新建视频、静音 WAV 与 BK Heavy 时间线，源工程打开期间向电脑连续交接两次。两个 ID 不同，回传手机后重新打开检查素材与剪辑，原文件哈希不变 | 尚需真实平台登录、实录配音与桌面打开同源工程播放、编辑验证 |

工程统一生成独立 ID 并加“(来自手机)”后缀，持久字段沿用现有 bkCatProjectId。工程目录在 data 下，快剪字体沿用 install_quick_fonts 管理的 AppDirs.config/fonts。同步数据只走 v2，未改变离线包格式。多次交接时发现 Android 逐请求创建 Network 和证书验证器导致 TLS 连接关闭，改为复用同一 Wi-Fi 网络对象和校验器，每次请求前核验当前网络及设备身份。修改后完整往返通过。

最终重跑 Rust 工作台 92 通过、16 忽略。全库 663 通过、16 忽略，其中另行执行 WebView2 两项、运行时一项、管道一项和 lan_end_to_end 一项均通过。concat-media 的 mux_dash 一项通过。Android arm64-v8a 编译成功，177 单测通过，无失败、错误或跳过。Windows 最终复测使用重新构建的可执行文件和 Part A 已验证的隔离开发依赖，未签发安装包，以下两条命令均返回 0。

    bash scripts/ci/isa-scan.sh .build/prd-a3/final
    pwsh -NoProfile -File scripts/ci/smoke-windows.ps1 -Bundle .build/prd-a3/final

验证日志在本机 .build 目录，主要包括 bfull.log、bfinal.log、bfinalexe.log、bfinalisa.log、bfinalsmoke.log、bfinalLarge.log、finalArm.log、lanprobe.log 和 lanAndroid.log。开发机的本地环境辅助脚本不作为发布入口。仍保留仓库发布阻断、许可和安全要求。

## 2027-01-01 独立代码评审修复复测

### Part A

| 范围 | 修复与复核结果 |
| --- | --- |
| A-1、A-2 | PAC 对同一配置和目标共用进行中的 WinHTTP 查询。手动例外只影响手动配置。Fake-IP 以解析地址匹配有效路由，安装器逐跳校验官方域。XHS 空 origin key 继续选取下一候选。KS 公开封面写入 cover。public_link 仍移除查询与片段，ureq 不使用登录凭据。 |
| A-3、A-4 | 登录与验证分流，超时保留 BrowserProcessExited 事件来源。嵌套 STA 消息泵保留按钮与定时器，窗口大小变化即时调整。blob 捕获不可用时只接受同作品的单条 HTML 视频。DASH 兼容省略 codec 的 MP4/WebM 音轨，保留解码校验。 |
| A-5 | 同扩展名冲突在锁定版未复现。文件名追加 format_id，双轨缺音频拒绝入库。显式指定 socks5h，锁定版原已将 socks5 规范化。嵌入式入口限定站点提取器，逐跳校验 HTTPS 域名并核对套接字目的地。保留工具验签、Job Object 与站点 Cookie 限制，文件创建时独立设置 DACL，仅持写锁清扫。 |
| 跨平台 | Windows 专用符号收窄编译范围，非 Windows 保留无同步服务时的租约和快照通知桩。 |

Windows 在 src 下执行以下命令，使用本机隔离身份和固定夹具。忽略项另外按名称运行，未将整组忽略项计入通过数。

    cargo test --offline --locked -p concat --lib bkcut_workbench::download    # A1 42 通过，1 忽略
    cargo test --offline --locked -p concat --lib bkcut_workbench              # A2 93 通过，A3 94 通过，各 16 忽略
    cargo test --offline --locked -p concat --lib webview2_offline -- --ignored  # 2 通过
    cargo test --offline --locked -p concat-media --lib mux_dash                # 1 通过
    cargo test --offline --locked -p concat --lib offline_runtime -- --ignored --nocapture  # 1 通过
    cargo build --offline --locked -p concat --bin concat                      # 通过

仓库根目录用本次构建的 concat.exe 替换隔离验证目录中的主程序。该目录只用于本机测试。

    pwsh -NoProfile -File scripts/ci/smoke-windows.ps1 -Bundle .build/prd-a3/review  # 通过

    bash scripts/ci/isa-scan.sh .build/prd-a3/review                               # 通过，主程序 4757 / 24 / 20 / 310 / 3253

### Part B

| 阶段 | 复核与修复 |
| --- | --- |
| B0 | 原片长度和图集分项大小由资产清单管理，手机和桌面兼容过滤旧版本传来的 bytes 与 albumSizes。保留 schema v1、单写锁、独立侧车和 Android AtomicFile。 |
| B1 | 单个本地命名管道继续验证令牌，慢任务由有界队列处理，C# 在查询结果间释放帧锁。租约走快速路径，断线清租约。已索引资产先核对路径、长度及时间戳，提交过的资产可直接查找。状态从修订侧车更新，心跳只做有上限的异步等待。BGM 只对工程交接开放读取，未扩展素材清理权限。 |
| B2 | 桌面在工作线程查工程引用，在 Slint 提交时复核修订，按条返回 trashRefused。手机按生命周期时钟消化拒绝。显式传 baseLabel 和 baseOrigins，支持三方删除。同库 410 保留仍存在的条目的稿件及备注基线。 |
| B3 | 预览批量接口对缺图返回零长度帧，保留请求序和摘要。单图在写帧前验证，手机仍校验顺序、长度和哈希。元数据请求和文件流分开限流，保留单设备一条文件流、全局两条文件流。 |
| B4 | 代下载按真实原片清单就绪状态取回。后台不强启 FGS，保存待取回任务并提示用户返回面板。Android 自动元数据拉取避开在途 FGS。工程交接仍经现代原生配对文档管线。 |

以下为本轮本地命令。Rust 在 src 下运行，Gradle 在 android-native 下运行，其余命令从仓库根目录运行。构建使用隔离身份与本地固定依赖，不是发布构建。

    cargo test --offline --locked -p concat --lib bkcut_workbench   # B0 95、B1 96、B2–B4 97 通过，每轮另外 16 忽略
    cargo test --offline --locked -p concat --lib phone_bridge_process -- --ignored --nocapture  # 1 通过，含 32 并发和慢任务中续租
    dotnet build src/phone-tests --no-restore --nologo               # 通过，含 BKCut.Phone
    dotnet run --project src/phone-tests --no-restore                # 通过，8 MiB、首张及中间预览缺失、401/403、取消和心跳
    $env:BKCUT_LARGE_TRANSFER='1'
    dotnet run --project src/phone-tests --no-build                  # 300 MiB 通过，4 次续租、184 次心跳，网关进程峰值 84,144,128 字节
    Remove-Item Env:BKCUT_LARGE_TRANSFER
    .\gradlew.bat --offline --console=plain --no-configuration-cache --max-workers=4 -Pabis=arm64-v8a :app:testDebugUnitTest :app:assembleDebug
    .\gradlew.bat --offline --console=plain --no-configuration-cache --max-workers=4 -Pabis=x86_64 -PdownloadProbe=true :app:assembleDebug :app:assembleDebugAndroidTest
    cargo test --offline --locked -p concat --lib lan_end_to_end -- --ignored --nocapture

Windows 两进程联测通过，补加持租约原片与另一条新建并软删素材同批推送的断言后再次通过。使用上文的隔离只读模拟器步骤，Android 配对、冲突、Range 续传、100 页图集、FGS、原生工程往返、403、v1 心跳及 401 联测通过。正式真机和真实大文件在慢磁盘上的表现仍需人工核验。

### 复核与复测对照

下表列出故障点及相应验证。离线夹具只验证可控的输入，登录态变化、真实设备和不同网络环境仍需实测。

| 评审编号 | 代码及验证依据 |
| --- | --- |
| A P0-1 | lib.rs、storage.rs、download.rs、bridge.rs、tasks.rs 收窄 Windows 编译范围，并给设置页提供非 Windows 的 phone_binary 空实现。Ubuntu 严格检查结果见下文。 |
| A P0-2、P0-3 | tier3.rs、tier3_guard.py、tools.rs。split_selection_cannot_become_a_silent_clip、offline_runtime 与 mux_dash 覆盖双轨完整性、固定运行时及离线合流。真实站点返回的提取器和 CDN 组合还需验证。 |
| A P1-1、P1-7 | tier3.rs、win_guard.rs、bkcut-workbench.slint。secondary_writer_does_not_clean_active_secret 覆盖残留目录、副窗口隔离和写锁清扫。再次安装和校验可从弹窗进入。 |
| A P1-2 至 P1-5 | material_browser、material-page.js、download.rs。运行 webview2_offline 两项、同作品绑定与浏览器来源单测。五秒后退出、拖动窗口及真实登录墙仍需交互复核。 |
| A P1-6 | download/network.rs。在本地 PAC 脚本和代理例外测试之外，还需真实系统 PAC 和 TUN 验证。 |
| B P0-1 | sync_meta.rs、MaterialSync.kt。rendition_lengths_are_not_public_metadata 和 localRenditionSizesCannotBeReplacedByPublicMetadata 双端验证尺寸隔离。 |
| B P0-2 | pipe.rs、Bridge.cs、apply.rs。phone_bridge_process 验证慢命令期间续租。300 MiB 是单独的网关回环测试，未模拟 512 MiB 慢盘。真实管道断开仍按规范清理租约。 |
| B P0-3、P1-2、P1-3 | apply.rs、MaterialSync.kt。refusal_is_per_row_and_edit_plus_trash_is_not_concurrent 和 lan_end_to_end 验证按条拒绝、独立编辑、标签及同批软删。 |
| B P0-4 | Sync.cs、MaterialSyncClient.kt。网关首张和中间张缺失用例以及 missingPreviewDoesNotBlockFollowingFrames 验证后续帧仍可用。 |
| B P1-1、P1-4、P1-6 | Service.cs、Sync.cs、MaterialSyncService.kt、MaterialSyncPane.kt。刷新状态最多等 120 ms，桥接不可用且无缓存时允许暂缺能力。网关心跳、前台服务和续传已联测。长时间后台配额需真机复测。 |
| B P1-5 | catalog.rs、projects.rs。bgm_is_available_to_projects_but_not_material_purge 限定 BGM 权限，independent_native_handoff 验证原生工程。 |
| B P2-1 | expiredCursorRetainsSameLibraryMergeBase 验证同库过期游标保留基线。lan_end_to_end 验证 410。 |

工程交接保留对本地路径、签名链接和凭据的保守过滤。未采纳评审 B P2-4 里只检查路径字段的建议，字幕正文包含网址或以斜杠开头时仍可能被拦截。Android 内置字体继续由 QuickProjects.fontCommand 准备。

Android 最终强制重跑单测并校验 ARM64 调试构建，20 个测试套件共 191 项，零失败、零错误、零跳过。

    .\gradlew.bat --offline --console=plain --no-configuration-cache --max-workers=4 -Pabis=arm64-v8a :app:testDebugUnitTest --rerun :app:assembleDebug

### Ubuntu 检查边界

在 WSL Ubuntu 下使用 Rust 1.95.0，从 src 执行。使用短诊断输出便于收集结果。未放宽仓库的告警等级。

    cargo clippy --message-format short --keep-going -p concat --lib --profile test -- -D warnings
    cargo clippy --message-format short --no-deps -p concat --lib --profile test -- -D warnings

第一条在 concat-host 报 114 条，主要为公开接口缺少文档、未使用符号与条件分支告警。第二条单独检查 concat，最后剩 7 条，分布在 agent/window.rs、embedded/mod.rs、panes/start.rs、panes/script.rs 和 studio/publish.rs。上述报错文件均与 HEAD 一致，工作台无剩余诊断。修复期间补充了 concat-host/build.rs、concat-doc 的 initial_format.rs 和 concat-text 的 lib.rs 的文档注释。未修改其他模块的运行逻辑或添加告警豁免。严格 Clippy 仍失败，不可据此宣称 CI 全绿。

另行运行 Linux 编译检查，退出码 0，耗时 10 分钟。concat 测试目标存在 6 条编译告警，未在 Linux 执行测试二进制。该结果不能替代上面的严格检查。

    cargo check -p concat --lib --profile test --locked --offline --message-format short

### Windows 最终回归

最后一次跨平台整理后，使用相同的隔离构建环境、固定运行时夹具与单线程 Rust 测试配置。以下为最后一轮命令，前六条在 src 运行。

    cargo build --offline --locked -p concat --bin concat --message-format short
    cargo test --offline --locked -p concat --lib --message-format short
    cargo test --offline --locked -p concat --lib --message-format short webview2_offline -- --ignored
    cargo test --offline --locked -p concat --lib --message-format short offline_runtime -- --ignored --nocapture
    cargo test --offline --locked -p concat --lib --message-format short phone_bridge_process -- --ignored --nocapture
    cargo test --offline --locked -p concat --lib --message-format short lan_end_to_end -- --ignored --nocapture
    pwsh -NoProfile -File scripts/ci/smoke-windows.ps1 -Bundle .build/prd-a3/audit-final
    bash scripts/ci/isa-scan.sh .build/prd-a3/audit-final

构建成功。Rust 库测试 668 通过、0 失败、16 忽略。以上四个过滤器分别额外执行 2、1、1、1 项，全部通过。最后一次 lan_end_to_end 使用 Windows 本机网关和桌面进程。Android 模拟器联测为前述单独轮次。启动与各导出场景冒烟通过。

ISA 扫描和 Windows 冒烟退出码均为 0。最终 concat.exe 的 AVX2、FMA、BMI、MULX/RORX、AVX-512 计数依次为 4757、24、20、310、3254。AVX-512 比上一轮 review-final 多计 1 条。用同一 llvm-objdump 对比两版所有匹配 %zmm 或 %k0 至 %k7 的行，唯一新增助记符为 vpackuswb，地址 0x14c059148。最终二进制的 0x14c055316 以 4 字节索引读取 RVA 0x0c058f20 处跳转表，加映像基址后间接跳转。该命中位于表中索引 138，表项值 0x0c057962。属于线性反汇编把地址数据解释成指令。未变更脚本和阈值。

    llvm-objdump -d --no-show-raw-insn --start-address=0x14c055310 --stop-address=0x14c055322 .build/prd-a3/audit-final/concat.exe
    python -c "import struct; f=open('.build/prd-a3/audit-final/concat.exe','rb'); f.seek(0xc058548); print(hex(struct.unpack('<I', f.read(4))[0]))"

git diff --check 通过。未提交、签名或执行发布打包。本机调试验证不能替代真实登录、真机网络与磁盘压力、正式热更新签名和发布门禁。

## 2027-01-01 严格 Clippy 后续修复

本轮使用工作区 dev 的实际文件，依据 .github/workflows/ci.yml 检查两个 Rust 目标。上节的 114 条与 7 条为修复前的记录。工具链为 Rust 1.95.0，Ubuntu 使用 WSL 和仓库固定的原生依赖，Windows 使用既有的本机隔离构建身份。

- concat-host 补全工程导入、目录标识、配置切换、迁移、字幕、会话快照 API 文档。Windows 的目录句柄继续在原作用域持有。CapCut 测试改为直接断言导入后时间线的真实帧宽。两个示例仅共享双方均使用的辅助函数。
- concat 的 Slint 测试声明 1.19 版语义。收窄平台专用方法和导入，清理没有消息生产者的启动分支。桌面与测试仍可使用共享运行时邮箱。
- concat-doc、concat-import、concat-export 修正测试断言、初始化和测试文件文档。concat-speech、concat-footage 整理分段条件和语言匹配，补齐识别后端文档。concat-api 和 concat-server 记录视图及 RPC 错误接口。
- 语言层只删除产品 overlay 中界面已不再引用的 bkcut.material.oneTapEdit、bkcut.material.toEdit 和 bkcut.material.toQuickCut，保留上游翻译源。

### 已完成的验证

以下 Rust 命令从 src 运行。脚本从仓库根运行。所有比较使用原项目设置，未添加 lint 豁免。

    cargo fmt --check
    python scripts/locales.py --check
    python scripts/bkcut-brand-check.py
    python scripts/test-bkcut-brand-check.py
    python scripts/models.py --check

以上均通过。语言检查会提示部分翻译仍与英文相同。未将该提示计为失败。

    cargo test --locked --offline -p concat-host --test project_identity -- --test-threads=2
    cargo test --locked --offline -p concat-host --lib -- --test-threads=2
    cargo test --locked --offline -p concat-doc --test commands --test guarded --test single_main --test initial_format -p concat-import -- --test-threads=3
    cargo test --locked --offline -p concat-export --lib -- --test-threads=2
    cargo test --locked --offline -p concat-speech -p concat-footage --lib -- --test-threads=2
    cargo check --locked --offline -p concat-host --examples

Windows 分组运行结果依次为 11 通过、465 通过且 5 忽略、105 通过、76 通过且 2 忽略、131 通过且 4 忽略、示例编译通过。期间工作区有并行开发，新增 projects/cloud 代码。最初的 Windows 主机库回归早于该模块进入工作区。

### 补充回归及检查条件

以下两条命令在 WSL Ubuntu 24.04 上连续退出 0，均保留依赖检查和原有的告警等级。Slint 生成器仍提示部分旧属性已弃用。前文“严格 Clippy 仍失败”记录的是修复前的结果。

    cargo clippy --workspace --exclude concat --all-targets --message-format short -- -D warnings
    cargo clippy -p concat --lib --profile test --message-format short -- -D warnings

回归还发现了几个与运行平台及测试数据有关的问题。

- CI 使用 scripts/ci/isolated-test-roots.py 在每个作业的临时目录创建带标记的隔离数据和迁移夹具。未更改产品的目录校验。只有成功取得工程锁的进程可以清扫链接，锁文件本身不参与清扫。
- CLI、服务端和素材用例检查导出后的残留文件时，核验持久租约文件的文件类型、标记和摘要格式，并实际尝试获取独占锁。临时输出或未释放的锁仍会使测试失败。
- unknown 用例写入 c900 和 fx901 时一并更新 mint 到 901。原有的未知片段、效果、字段保留断言和导出基准不变。原生工程保存时，若有读取提示，重新编码后只容许 JSON 的布局、对象键顺序和等价字符串转义不同。重复键、数值文本差异、数组顺序变化和计数修复仍需显式处理。事务日志和工程身份校验保持原样。

Windows 与 Ubuntu 分别运行以下命令，文档测试各通过 114 项。Windows 的工程身份用例通过 11 项，主机库通过 466 项、忽略 6 项。

    cargo test --locked -p concat-doc --lib --test file -- --test-threads=3
    cargo test --locked -p concat-host --test project_identity -j 1 -- --test-threads=2
    cargo test --locked -p concat-host --lib -j 1 -- --test-threads=2

Ubuntu 上另两组分别通过 11 项和 461 项，主机库另有 5 项忽略。Windows 另跑 cargo test --offline --locked -p concat --lib --message-format short，通过 672 项，忽略 16 项。各轮构建间工作区新增了云同步测试，数量随版本变化。Windows 命令未限制构建作业数，Ubuntu 主机库使用单作业构建。

    cargo test --workspace --doc -j 1
    cargo nextest run --workspace --exclude concat --exclude concat-ui --build-jobs 3 --profile ci -E 'package(concat-corpus)'
    cargo test --workspace --lib -j 1 chat_native_wheel_intent_precedes_layout_and_respects_hit_test -- --nocapture

Ubuntu 文档示例通过 19 项。素材套件在独立目标目录使用 Nextest 0.9.148，116 项通过，2 项跳过。首次包含界面的工作区测试有一项失败，Linux 上 Slint 的惯性速度估算需要更多连续移动样本。聊天滚动测试改为每 16 毫秒发送一次位移，共 4 次，保留释放前距离下界大于 20、释放后 200 毫秒内到达下界且误差小于 1 的断言。单独测试及重复运行三次均通过。修改后严格 Clippy 和格式检查均通过。

WSL 的终端报告宽度为 1，Rust 1.95.0 在渲染诊断时发生内部错误。完整测试和文档构建本地设置 rustc --diagnostic-width=160。此选项仅设置诊断显示宽度，未写入 CI。普通库构建仍报告部分仅在测试中使用的符号及上游构建脚本提示。

### Ubuntu 完整工作区复跑

以下命令均使用 ci 配置，CONCAT_REQUIRE_GPU=1。分开运行时沿用整个工作区解析的依赖特性。

    cargo nextest run --workspace --build-jobs 1 --profile ci -E 'not package(concat-corpus)' --test-threads 5
    cargo nextest run --workspace --build-jobs 1 --profile ci -E 'package(concat-corpus)'

| 测试范围 | 通过 | 失败 | Nextest 报告跳过 | 测试耗时 |
| --- | ---: | ---: | ---: | ---: |
| 工作区，排除素材套件 | 3077 | 0 | 44 | 378.712 秒 |
| 素材套件 | 116 | 0 | 2 | 774.033 秒 |

首轮工作区测试的唯一失败为聊天滚动惯性测试，已在本次完整复跑中通过。素材套件两次运行覆盖相同测试，不重复计数。未用忽略标记、改动超时、改动图像基准或降低检查等级来消除失败。

### Windows 10 完整工作区复跑

本机为 Windows 10 专业版 19045。使用 Nextest 0.9.148、离线 Cargo 缓存、隔离构建身份和上述带标记的临时数据目录。首轮单作业预编译主动中止以释放共享目录，随后本机仅将第一条命令的构建并行度改为 4。工作流文件仍为 1。以下命令均退出 0。

    cargo nextest run --workspace --no-run --build-jobs 4 --bins --test '*' --examples
    cargo nextest run --workspace --no-run --build-jobs 1 --lib
    cargo nextest run --workspace --build-jobs 1 --profile ci -E 'not test(=every_edit_still_exports) and not package(concat-corpus)' --test-threads 5
    cargo nextest run --workspace --build-jobs 1 --profile ci -E 'package(concat-corpus)'
    cargo nextest run -p concat-host --test export --build-jobs 1 --profile ci --no-capture -E 'test(=every_edit_still_exports)'

| 测试范围 | 通过 | 失败 | Nextest 报告跳过 | 测试耗时 |
| --- | ---: | ---: | ---: | ---: |
| 工作区，排除以下两组 | 3143 | 0 | 61 | 483.763 秒 |
| 素材套件 | 116 | 0 | 2 | 464.221 秒 |
| 连续编辑导出 | 1 | 0 | 27 | 75.125 秒 |

跳过数按各条命令的 Nextest 摘要原样记录，包含过滤器未选中的用例，不能直接累加。Windows 完整工作区也验证了修改后的滚动惯性用例、windows_encoder_is_measured 和 unknown。

另在同一台 Windows 10 机器上按声音作业的命令单独验证。编码器测量 1 项通过，单包复跑 197 项通过、3 项跳过。独立验证与上面的工作区结果有重叠。

    cargo nextest run -p concat-media --build-jobs 2 --profile ci --no-capture -E 'test(windows_encoder_is_measured)'
    cargo nextest run -p concat-media --build-jobs 2 --profile ci

本轮 cargo fmt --check、语言表、品牌检查及其自测、模型清单和 git diff --check 均通过。结果适用于当前本地工作区。未提交、推送或触发 GitHub Actions，未验证 macOS 15 或托管的 Windows Server 2022、2025 环境。未签名或发布。
