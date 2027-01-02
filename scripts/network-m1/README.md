# M1 局域网语音开发与回归

在仓库根目录使用 PowerShell。仅用专门的隔离数据目录、隔离签名和测试模拟器。服务源文件位于 `src/phone`，不依赖 M0 的 Python 服务。Windows 只从可执行文件旁的 `phone` 目录启动协同组件。

## LocalAI 独立入口

模型电脑可单独运行 BKCut.Phone.exe --localai，配置和授权在 %LOCALAPPDATA%/BK-CUT-LocalAI，监听专用网络 17425，与下文 17421 内置计算和 17423 文件同步分别授权。详见[语音交付标准](../../docs/prd/bk-cut-localai-sync-20270102/DELIVERY.md)。

独立模拟器测试使用带 syncProbe 的主包及其 AndroidTest 包。以本节专用的空白测试根目录启动 Loopback.exe <测试根目录> 18082 localai，向它的标准输入传入模型中心密钥一行，不能放在命令行参数、脚本文件或日志里。用已完成同步配对的专用模拟器执行如下命令。首次使用时仅在模拟器报告 compare 码与测试目录 pending 文件一致后，将相同码写入 action 允许该设备。结束后写入 stop。

~~~powershell
adb -s $serial shell am instrument -w -r -e localai all com.beyondchenlin.bkcut.synctest.test/app.concat.editor.ui.projects.SyncInstrumentation
~~~

all 模式用 OmniVoice 配音、SeACo 转文字及生成字幕。qwen 模式测试 Qwen 字词响应，tts 模式只测配音。真实模型与测试响应须分别记录。用 action 批准只存在于隔离测试宿主。不得将含设备授权、密钥或配对文件的测试根目录放进发给用户的包。

## Windows

1. 按项目原流程构建同一工作树的 Windows GUI，准备包含 `concat.exe` 及全部运行库的目录。必须包含支持 `original_segments` 的新版语音工作进程。
2. Windows x86_64 CI 在签名前执行 `stage-windows.ps1`，自包含打包并检查运行时文件。CI 默认只打包协同服务，不附带 AudioCpp 和权重。手工构建用 .NET 8 SDK 执行 `./scripts/network-m1/stage-windows.ps1 -Program <程序目录> -AudioCpp <已验证的 audiocpp_cli.exe>`。开发机已安装 .NET 8 Desktop 与 ASP.NET Core 运行时时可加 `-FrameworkDependent`。商用分发前核查许可。
3. 在 AppDirs.data 下按需准备多语种 `whisper-models/ggml-{small,base,tiny}.bin` 和 `tts-models/{qwen-17,qwen-06}/`。配音模型按 Android 资源 `tts-models.json` 的相对路径放置，包括 `qwen-17/q17.gguf`。校验值见该资源和 `src/phone/Engines.cs`。新 APK 的自动模式按上述顺序选取每一类中首个可用的模型。配音使用独立 CPU 进程，识别使用 GUI 的 transcribe worker。无须打开工程。
4. 在设置的自动化页点击「管理局域网设备」。开启「允许手机使用本机算力」后服务绑定第一张符合条件的专用 IPv4 网卡的 17421 端口。专用网卡来自 Windows Network List Manager。设置保存在 AppDirs.config/phone。桌面窗口关闭或开关停用即停止服务。保持原自动化端口配置。
5. 手机在模型配置或配音、字幕的「网络生成」中进入「网络服务」。选择发现的设备或手填专用 IPv4 与端口。人工核对双方相同的 16 位十六进制码，在电脑允许，再在手机确认。电脑端可逐台撤权。遇到陌生请求请拒绝。

## 模拟器回归

- 使用带有 `.bkcut-sync-test` 标记的专用目录 `bkcut-sync-test-data`。本节测试宿主把该目录直接作为数据目录，生产 GUI 则通过 AppDirs 解析。设置 `$root` 为其绝对路径，`$exe` 指向已构建的隔离 GUI。放入上述两组模型，另在父目录放置 24 kHz 单声道 PCM16 普通话样本 `test.wav`。
- 执行 `dotnet run --project scripts/network-m1 -c Release --no-launch-profile -- "$root" "$exe" retention` 跑可控时钟、授权迁移、文件锁故障注入和 Windows 网卡映射测试。测试使用临时目录锁定单个授权文件和两份任务回执，检查撤权重启、其他设备保留及解除锁后的补写。
- 执行 `dotnet publish scripts/network-m1 -c Release -o <测试宿主目录>`，把验证过的 audiocpp_cli.exe 放在此目录。在该目录运行 `./Loopback.exe "$root" "$exe"`。宿主默认在 127.0.0.1 上启动同一份服务代码，独立 parallel 目录使用 127.0.0.2。允许测试脚本通过文件模拟电脑确认。正式组件不编入这一控制入口。
- 执行 `python scripts/network-m1/check.py "$root"`，在手机试验前完成。脚本撤销该测试宿主的全部授权。只在测试目录运行。
- 重新构建 x86_64 的 concat-mobile 并替换隔离 Android 构建副本中的对应 .so。仅在这个副本里将 Probe.kt 和 Acceptance.kt 放到 app/src/debug/java，并在 app/src/debug/AndroidManifest.xml 的 manifest 中声明 instrumentation，android:name 为 app.concat.editor.generation.Probe，android:targetPackage 为 com.beyondchenlin.bkcut.synctest。用 `-Pabis=x86_64 -PbkcutIdentity=isolated -PrequireQwenGpu=true :app:assembleDebug` 构建，安装到专用 API 35 模拟器。
- 执行 `adb -s emulator-5588 shell am instrument -w com.beyondchenlin.bkcut.synctest/app.concat.editor.generation.Probe`。首次配对时比较模拟器输出和测试目录 pending，相同才把核对码写入 action。期望结果为 PASS。设备内的测试项目保留供后续回归。
- 在以上命令的组件名前加 `-e phase lost` 模拟接单后手机未收到回执。等电脑计算完成后将 stop 写入 action，重启宿主，再用 `-e phase recover` 验证重启找回、改速、裁剪和撤销。加 `-e relay yes` 可配合 [M0 的转发模拟器](../network-m0/README.md) 测试虚拟 Wi-Fi 的发现和同证书换地址。转发端只透传 TLS 字节。实际 Windows 广播仍需同网设备复验。
- 结束时把 stop 写入 action，关闭专用模拟器。交付 APK 须用无 instrumentation 的正常源集重新构建。

## M1 扩展验收

所有命令限可丢弃的测试资料和模拟器。主机为 BKCutM0，第二台为 BKCutM0Relay。准备同目录下的 `package/concat.exe`、`testhost/Loopback.exe` 和 `bkcut-sync-test-data`。使用 M0 的 `voice.wav` 作为 `test.wav`。准备好真实服务配对，保留电脑侧身份。测试样本只用合成语音。

1. `./scripts/network-m1/prepare-fixtures.ps1 -Workspace .build/network-m1` 生成双轨中英文、独立 PCM 参考、60 秒和超长文件。需要 Windows SAPI Zira、ffmpeg、ADB。双轨使用 100 毫秒整包，避免把容器的毫秒取整误差计入逐字节比较。
2. 单独窗口执行 `python scripts/network-m1/fixtures.py .build/network-m1/qa/window.raw .build/network-m1/qa/stop`，依赖 Python cryptography。仅监听回环 17501–17509。需要新运行时先移走上次的 stop 标记。测试服务自动接受专用探针配对，临时证书仅在该进程内有效。完成后写入 stop 文件。
3. 使用前节的 instrumentation 命令，在组件名前加 `-e phase qa-dual`。依次执行 `qa-dual`、`qa-faults`、`qa-restore`。在同一测试服务运行期间执行 `qa-kill`，看到 process ready 后从另一终端执行 `adb -s emulator-5588 shell am force-stop com.beyondchenlin.bkcut.synctest`，再执行 `qa-fetch`。核对服务输出，同一请求只出现一次 POST。17503 和 17509 应有第二次 GET，17504 应有第二次 ACK，17507 不应访问跳转目标。
4. 使用真实 Loopback 依次执行 `qa-real`、`qa-bin`、`qa-track`、`qa-save`。中间两步预期主动终止进程，分别检查 `adb -s emulator-5588 shell run-as com.beyondchenlin.bkcut.synctest cat files/qa.checkpoint` 得到「已入库」「待保存」。最后一步在专属新工程临时阻塞保存日志，再解除并重试，必须只出现一个片段。另跑 `qa-guard` 和 `qa-minute`。停止宿主后用 `qa-offline` 检查错误提示。
5. 重建 [M0 Relay](../network-m0/build-probe.ps1)，按 [转发脚本](../network-m0/probe.py) 启动，附加 `-e repeat yes` 并指定宿主端口 17421。主模拟器执行 `-e phase discover`。每次重复均重新订阅 NSD 并核对证书及授权，虚拟网络可能缓存广播。服务名以 BKCutTest- 开头。
6. 在空闲的真实测试宿主上运行 `python scripts/network-m1/check.py "$root" --series`。收到重启提示并等宿主退出后，用原目录再次启动。另行执行 `--lifecycle`，该命令会停止测试宿主、重启并关闭它，不可与其他测试并行操作同一宿主。
7. `python scripts/network-m1/measure.py` 运行五轮每轮两次配音和转写。只测网络识别可用 `--asr-only`。已在隔离资料中准备 Whisper Tiny 和 files/minute.wav 时可用 `--local`，支持 `--serial emulator-5590`。统计每轮进程的 VmHWM。字错率参考文本为「清晨六点第一班列车穿过山谷」重复十次，去除标点，保留简繁差异。此样本用于重复段回归。
8. 移除构建副本的两个探针文件和 debug instrumentation 清单，重新构建。检查 APK 清单与安装行为。确认关闭测试监听器，并恢复专用模拟器的网络开关。

## 模型与重连回归

保留上述第 8 步前的隔离探针。先在测试宿主的资料目录放齐五个模型，确认已将双轨样本和 60 秒样本放入主模拟器。按前述步骤配对 `10.0.2.2:17421`，保留授权。

1. 等待 Loopback 输出 Ready。在宿主空闲时执行 `python scripts/network-m1/check.py "$root" --models`，核对能力列表、旧版自动模式、新版质量优先策略、错误模型和文字选项。此命令会提交并取消测试任务。
2. 主模拟器执行 `-e phase qa-quality`，观察自动转写、手动 Base 和 Tiny 以及自动配音的实际模型。用 `-e phase qa-minute` 检查长音频字幕覆盖。
3. 将 stop 写入宿主的 action 文件，等它退出。启动已安装 M0 Relay 探针的第二台专用模拟器。确保 adb 在 PATH 中，两个模拟器编号依次为 5588 和 5590。执行 `python scripts/network-m1/reconnect.py .build/network-m1 --host .build/network-m1/testhost/Loopback.exe`，按实际发布目录替换可执行文件路径。脚本自行启停宿主，切换专用主模拟器网络，通过第二台模拟器广播新地址，最后恢复网络。仅在这两台测试机上运行。
4. 完成上节第 8 步。详见[回归记录](../../docs/prd/bk-cut-network-generation-20261231/M1-QUALITY.md)。

## 正常 APK 的界面响应回归

使用没有 instrumentation 的隔离 APK。启动 API 35 的 BKCutM0，编号 5588，分辨率 1080×2400，密度 420，简体中文，保持默认显示和字号。测试会停止并冷启动隔离应用，先保存测试工程，确保没有首次使用提示或恢复弹窗。要检查自动连接，先完成配对并运行 Loopback。

```powershell
python scripts/network-m1/settings-smoke.py --runs 3 --gap 0.95
```

每轮确认首页出现后连续点「我 → 设置 → 模型供应商 → 网络服务」。脚本检查目标页、进程存活、WebView 加载日志、系统 ANR 和崩溃日志。online 单独报告，离线也能验证页面响应。max_ui_ms 为 gfxinfo 有效帧中从 HandleInputStart 到 SyncQueued 的最大间隔，覆盖 UI 线程处理和调度等待。采样数量受系统缓冲区限制，该值不能代表完整点击延时。若出现超时，保留本轮系统错误记录并检查主线程栈。

另从网络服务页返回「我」，打开「平台账号」。确认弹窗列出四个平台、能关闭，首次 WebView 初始化发生在打开弹窗之后。无须登录或提交数据。

## 慢帧与崩溃回归

同一工作树构建 `:app:assembleDebug` 和 `:app:assemblePerformance`，使用隔离身份与 x86_64。后者按项目配置执行 R8 优化，保留测试签名。两者分别测量，避免将不同构建的耗时直接对比。安装后先跑首开，再单独测试已编译配置的情况。模拟器刚安装后先 `adb -s emulator-5588 shell sync`，避免立即断电导致文件未落盘。

```powershell
python scripts/network-m1/settings-smoke.py --runs 1 --history
python scripts/network-m1/settings-smoke.py --runs 3 --direct --cycles 2 --gap 0.6
```

`--direct` 走设置中的「网络服务」入口，省略「模型供应商」表单。`--history` 打开任务记录，`--cycles` 额外滚动、返回和重进。每轮均核对目标页和进程存活。另用 API 36 的 BKCutM1Api36（5592，1080×2400、420 dpi）时加 `--api36`。未配对的空白设备应能访问手动连接和空历史，此时 online 为 False。

仅在已安装性能版的专用模拟器上，用以下命令验证预编译配置。将设备编号换成实际的测试机编号。先核对安装结果，再以系统报告的实际编译状态为准。仅打印 Success 仍可能是 verify 模式。测试命令不属于用户操作流程。

```powershell
$pkg = "com.beyondchenlin.bkcut.synctest"
adb -s emulator-5588 shell am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n "$pkg/androidx.profileinstaller.ProfileInstallReceiver"
adb -s emulator-5588 shell cmd package compile -f -m speed-profile $pkg
adb -s emulator-5588 shell pm art dump $pkg
```

各页数字按模拟器 uptime 记录的点击窗口归类，仅作定位线索。窗口边界可能跨帧，缺少采样显示 NA。将事件日志中的包名和 PID 与当前进程比对，避免将其他应用或先前进程的错误计入本轮。

### 模型预热和启动

在主模拟器保留一台已配对、已启用、已装齐五个模型的测试电脑，先退出 Loopback，使用无探针的隔离 APK。在仓库根目录执行以下命令。

```powershell
python -u scripts/network-m1/settings-smoke.py --runs 1 --direct --gap 1.2 --history --warmup
```

看到 `waiting_for_host` 后在另一终端启动同一份 Loopback。测试只读页面，观察设备在线、预热、模型列表自动出现，然后打开记录。若完成得太快，脚本报告未观察到预热，需要在冷启动条件下重测。旧服务仅提供 checking，仍应显示预热提示。新宿主还应显示型号和当前校验项。

首屏时间来自 `am start -S -W` 的 TotalTime，包含加载页。home_observed_ms 从启动命令前到自动化读到首页文字为止，包含 ADB 和抓取界面的开销。测首页完整绘制另查同次启动、同包名的 ActivityTaskManager Fully drawn 记录。不能用上一次启动的日志补缺。

用 `python scripts/network-m1/settings-smoke.py --startup-only --runs 5` 单独采集进程冷启动至首页可见的有效帧。分别安装旧包和新包，保持数据、预编译模式、网络和显示配置相同。只统计每轮真实采样，缺帧视为无效。

## 稳定性验收

使用上文的隔离探针、样本和已配对测试宿主。先记下测试起点，保留时区。请勿清除应用数据。以下命令在仓库根目录执行，adb 在 PATH 中。

```powershell
$since = Get-Date -Format o
$w = ".build/network-m1"
$pkg = "com.beyondchenlin.bkcut.synctest"
$probe = "$pkg/app.concat.editor.generation.Probe"
python scripts/network-m1/stability.py flaps
adb -s emulator-5588 shell am instrument -w -e phase qa-traffic $probe
adb -s emulator-5588 shell am instrument -w -e phase qa-soak $probe
python scripts/network-m1/audit-stability.py $w --since $since
```

- flaps 关闭移动数据，反复开关专用模拟器 Wi-Fi，结束时恢复开关。另在测试宿主已退出时执行 `python scripts/network-m1/stability.py restarts --host "$w/testhost/Loopback.exe"`。脚本使用同一个授权和地址，启动和关闭自己的宿主。两项都让设备页监控处于活跃状态，分别记录 10 次恢复。计时从发出恢复指令开始，直到手机核验服务上线。单独统计 5 秒内的次数。PASS 仅表示恢复、授权和任务数断言通过。
- 保持测试宿主运行，另启动装有 M0 Relay 的 BKCutM0Relay（5590），用 `python scripts/network-m1/stability.py moves` 验证地址迁移。主模拟器起始地址为 10.0.2.2:17421。每轮在第二台模拟器启动新的转发监听器，主机探针订阅发现并核验 10 次，最后验证可以切回直连。一共 10 轮。按首个 NSD 样本统计时间，允许系统缓存。仅在这两台模拟器专用的虚拟网络中运行。
- qa-traffic 交替提交 10 次真实全文和字幕，qa-soak 连跑 5 轮配音、取消、全文和字幕。宿主需要 5 个模型。确认每项都有 `result=PASS`，仅凭 adb 退出码会漏掉进程崩溃。混合测试的生成等待上限为 960 秒，覆盖单次服务计算上限，不代表达成性能指标。
- 在夹具运行时执行 `python scripts/network-m1/stability.py recovery`。脚本会在部分下载写入后强停隔离应用，重启并核对原任务。联合检查夹具端 17509 的 POST、GET 和 ACK 次数。不要与其他用例共用同一组活动夹具。
- 对账脚本需要可调试探针和 BKCutM0。它按电脑回执更新时间筛选仍配对的账号，检查状态、确认、清理、配音文件摘要，并抽查对应 QA 工程和应用日志。用例未结束、正在写文件或变更授权时不要对账。它不能发现手机尚未发出的请求，需与每轮计数一同核对。
- 要用预编译对照，在隔离构建副本的 `android.buildTypes` 中临时加 `getByName("debug") { isDebuggable = false }`，仍使用隔离身份，保留探针。执行 `adb -s emulator-5588 shell cmd package compile -f -m speed $pkg` 并检查 `pm art dump`。结束后恢复构建副本，换回同签名可调试探针进行对账。最后安装不带探针的 performance 包，按上节核查配置并跑界面回归。

## 长时间压力测试

两台模拟器分别配对同一个有五个模型的测试宿主。只使用合成样本和隔离应用。开始时开启 Wi-Fi，关闭其他控制这两台模拟器的自动化。下列命令在 PowerShell 7 执行，按上一节准备 `$w` 和 `$probe`。

1. 在 BKCutM0 安装含新版 Acceptance 的探针并准备 dual.mka。在独立终端执行以下命令，保留起始时间与原始输出。

   ```powershell
   $since = Get-Date -Format o
   python -u scripts/network-m1/stability.py endurance | Tee-Object "$w/endurance.log"
   ```

   单进程连跑至少 30 分钟且至少 5 轮。每轮生成配音、取消另一条配音、转写、生成字幕。每三轮尝试在已接单的配音中断网一次，等手机进入待查询，再保持断网 3 秒。其他轮次切到桌面 4 秒并返回。记录进程、内存、模型和任务计数。若意外离开应用，单列人工干预与该轮恢复时间。
2. 在 BKCutM1Api36 安装无探针 performance 包，1080×2400、420 dpi、中文、任务记录为空，停在仅有一台已配对电脑且显示在线的网络服务页。另一终端运行 `python -u scripts/network-m1/settings-smoke.py --api36 --sustain 28`。每轮检查任务记录、切后台、返回、检查在线。每三轮断网一次，等界面出现自动重连提示再恢复。两端计时口径不同。正常退出或 Python 异常时均尝试恢复网络。
3. 核对两端的 PASS、退出原因、崩溃和 ANR 事件。长测结束后保持手机数据，给 BKCutM0 换回同签名可调试探针，执行 `python scripts/network-m1/audit-stability.py $w --since $since --endurance-log "$w/endurance.log"`。此检查要求整个时间段只有 BKCutM0 在该宿主提交任务。
4. 另测双手机同时提交时，重新记录起始时间，给两台都安装可调试探针并准备 dual.mka。两个终端各执行一次 `adb -s <序列号> shell am instrument -w -e phase qa-traffic $probe`。分别检查十条回执和 result=PASS，再按新起点用 `--expect 10` 对账，第二台加 `--api36`。恢复无探针包后复测任务列表。

### Windows 独立压力测试

在新的 `parallel` 目录下单独准备 package、testhost、test.wav、qa/minute.wav、带标记文件的 bkcut-sync-test-data 和 Tiny、Qwen 0.6B 两个模型。不要复制已有身份、授权或任务。应确认新进程只监听 127.0.0.2:17421。将 `$pr` 设为这个新数据目录，按需逐项运行 `python scripts/network-m1/check.py "$pr" <参数>`。串行执行，单独保留 Loopback 标准输出。

- `--burst` 用两个授权复用同一请求号，丢弃首次回执正文，八路同步提交并检查跨账号查询、取消、确认、冲突正文、并发重复确认和确认后重放。
- `--revoke-active` 只撤销正在计算、排队且另有待取结果的测试账号，校验另一个账号仍可领取结果。
- `--memory` 四路并发，每批新建 500 个 HTTPS 连接查询已授权能力，共四批，采样前后对照强制回收。加 `--natural` 改为连续二十批，仅观察自然回收。每种 GC 配置使用新进程。复测 2 万次时，在同一进程连续执行两次 `--memory --natural`，保留两组基线。记录运行时配置、句柄、专用内存、托管内存和 GC 计数。短连接会占用本机临时端口，组间等待释放。发布项目和 Loopback 默认均为工作站 GC，可用 `dotnet publish` 的 `-p:ServerGarbageCollection=true` 在独立测试目录复现旧配置。强制回收仅用于诊断。
- `--series` 和 `--lifecycle` 会停服务，详见上文。无参数运行会撤销该测试目录内全部授权。

### 首次导航与重连计时

- 先等待模拟器完整启动和测试宿主首次模型校验完成。两版无探针 performance 包均用同一 AVD、相同授权和账本，覆盖安装后核对 speed-profile。执行 `python scripts/network-m1/settings-smoke.py --direct --history --gap 1.0 --runs 4`。第二台加 `--api36`。保留第一轮和所有 NA，模拟器刚启动或另有编译任务时单列。首次导航计时与启动页 TotalTime 分开。
- 使用相同版本的 Acceptance 探针比较两版连接逻辑。`stability.py flaps` 的 ONLINE 取单调时钟，从发出恢复请求至原授权检测在线。LINK 记录系统默认网络可用回调前后的耗时，systemMs 含控制脚本和系统联网，verifyMs 含回调投递差异及应用核验。未收到有效回调时不生成 LINK，不据此推算分段耗时。重启服务另用 `stability.py restarts`，此时手机网络未变。

### 开机首次导航与系统资源重建

复用已配对的隔离 performance 包和 Loopback。API 35 使用 BKCutM0，API 36 使用 BKCutM1Api36 并在命令末尾加 `--api36`。仅在专用模拟器上执行，保持中文界面、1080×2400 和 420 dpi。记录开机阶段的系统锁屏、ANR 和应用事件，按进程区分。不要在两个测试之间清空配对或重置数据。

- 在模拟器关闭快照冷启动、sys.boot_completed 首次为 1 后解锁并立即执行 `python scripts/network-m1/settings-smoke.py --focused --runs 1`。按无障碍文字或描述查找每个入口，确认窗口有焦点，每个目标仅点击一次。等待值包含系统调度和 UI 层级抓取，不能当作渲染时间。脚本允许系统实际停止窗口引起的监控重启，检查原生和引擎只启动一次。
- 另一次独立开机用 `python scripts/network-m1/settings-smoke.py --direct --history --gap 1.0 --runs 1` 保留固定间隔压力测试。窗口不在前台或尚未完成绘制时也会按固定坐标点击。检查输出的 online 和各页状态，保留失败记录。零帧表示没有有效帧数据。
- 等模拟器稳定后执行 `python scripts/network-m1/settings-smoke.py --direct --history --runs 1 --gap 1.0 --recreate`。使用 Android 自带的 com.android.theme.font.notoserifsource 资源覆盖触发两次重建，要求初始为停用，脚本在 finally 中停用并复查。若运行被强制中断，可在对应测试机执行 `adb -s emulator-5588 shell cmd overlay disable --user 0 com.android.theme.font.notoserifsource`，API 36 端口为 5592。通过条件包括同一进程保存历史和网络页、监控未中断、切到后台后停止、回到前台只恢复一次。

### 原生启动和本地语音按需加载

需要同时更新原生库和 APK。旧版 libconcat_mobile.so 会在注册回调时主动检查 Sherpa。使用上节的隔离 performance 包、已配对模拟器和 Loopback，等模型预热完成。API 36 追加 `--api36`。

- `python scripts/network-m1/settings-smoke.py --focused --runs 1 --lazy-voice` 依次访问网络服务和任务记录，返回设置后检查应用日志及系统 nativeloader。先确认看到了主引擎加载事件，避免因设备不提供诊断日志而误报成功。随后两次打开字幕模型，检查中文模型出现在列表中、只校验一次动态库且不启动 Android TTS。最后打开朗读模型，检查 TTS 就绪。不会下载模型，也不提交推理任务。
- `python scripts/network-m1/settings-smoke.py --startup-only --runs 8` 启动独立进程并输出启动阶段计时。两版保持设备、编译模式、覆盖安装方式和样本数一致。bootstrap_ms 记录整个原生准备阶段，library_ms 只记录加载主库的区间，fully_drawn_ms 从进入 onCreate 计到首页报告就绪。NA 表示缺少事件。如果 loader_observed 为 False，就不能通过系统日志证明 Sherpa 没有被加载。
- 模拟器断电重启的样本另列。关掉快照，在 sys.boot_completed 为 1 后解锁并立即执行 `python scripts/network-m1/settings-smoke.py --focused --runs 1`，按进程保留 BKCutStartup、nativeloader 与系统 ANR 事件。区分首次原生加载、资料恢复、界面就绪和外部系统弹窗。
