# BK CUT｜桌面端下载升级与局域网全素材打通 — 四窗口独立审查综合裁决

**文档版本**：v1.0 · 2027-01-01  
**审查来源**：4 个完全独立子代理审查窗口（桌面端下载架构 #1、桌面端下载风险对抗 #2、局域网同步架构 #1、局域网同步风险对抗 #2）。

---

## 一、总体推进顺序（明确决策）

1. **先做「需求 A：Windows 桌面端素材下载与内置浏览器升级」**  
   理由：桌面端当前存在代理/Fake-IP 断链、WebView2 无条件 InPrivate 清登录、小红书 `xsec_token` 被剥离等硬伤；必须先让桌面端具备高成功率、低风控的独立下载与登录能力，后续局域网“手机发链接给电脑代下载”与双端素材互通才有可靠基础。
2. **再做「需求 B：局域网手机 ↔ 电脑全套素材与能力打通」**  
   理由：严格按「前置并发/时间戳修补 → 本地命名管道单写者控制面 → 元数据双向增量同步 → 4 MiB 分块断点原片同步与远程代下载 → 剪辑工程接力」递进落地，确保零数据损坏、零误删归档原片。

---

## 二、需求 A 最终架构裁决：Windows 桌面端素材下载与内置浏览器

### 核心原则：桌面端绝不照搬移动端，绝不把登录 Cookie 塞进 `ureq`

- **移动端 vs 桌面端本质差异**：桌面端 `download.rs` 使用 `ureq`（`rustls` + HTTP/1.1），与 Windows Edge Chromium（BoringSSL + HTTP/2）TLS 指纹完全不同；同时 Windows 已有真 Edge `WebView2` 与已打包的 FFmpeg 8.1 LGPL 共享库（含进程内无损合流 `concat_media::audio::mux()`）。
- **四条被独立审查否决的错误路线**：
  1. 禁止把 WebView2 登录态 Cookie 注入 `ureq` 发网页请求（高风控触发源）。
  2. 禁止打包官方 PyInstaller 单文件 `yt-dlp.exe`（解压未签名 DLL 到 `%TEMP%\_MEI*`，会被 Win11 Smart App Control `0xC0E90002` 拦截、触发杀软误报且违背 `isa-scan.sh`）。
  3. 禁止使用 `yt-dlp --cookies-from-browser chrome/edge`（Chrome/Edge v127+ App-Bound Encryption 已彻底封死非提权读取，且触发安全软件窃密告警）。
  4. 禁止在桌面端引入 GPL `ffmpeg.exe` 或 `yt-dlp -U` 覆盖 `Program Files`（违背 `LICENSING.md` 与 UAC 权限）。

### 桌面端最终三层方案

1. **第一层（极速免登 + 纯 CDN 传输）：修复后的 `download.rs`（匿名、零账号 Cookie）**
   - 接入 Windows 系统代理（WinHTTP/WinINET + `HTTPS_PROXY` 兜底，覆盖全部四平台）；放行活跃 TUN 虚拟网卡下的 `198.18.0.0/15` Fake-IP（保持内网 SSRF 拦截）。
   - 专责抖音 `iesdouyin.com` / 快手移动分享页的毫秒级免登直解，以及所有平台无 Cookie 签名 CDN 的大文件断点续传下载与解码校验。
   - 修补现有字段缺失：保留小红书 `xsec_token`/`xsec_source`（仅内部请求使用，不写 CSV）、新增小红书 `originVideoKey` 无水印直链、补齐快手 `fw/long-video`。
2. **第二层（防检测核心主力）：升级现有 `WebView2`（`material_browser.rs` + `material-page.js`）**
   - 交互与登录态改用持久目录 `platform-window/session-{site}`（`InPrivate = false`），配「清除登录态」按钮与单窗口互斥聚焦；匿名公开抓取继续用独立 `InPrivate` 目录 `public-{site}`；收窄 `WEBVIEW2_*` 环境变量拦截至 5 个安全覆写键。
   - 放行登录 SSO 跳转域（IG：`facebook.com`/`meta.com`/`accountscenter.meta.com`；DY：`bytedance.com`）。
   - **原生被动捕获破除 `blob:` 死穴**：不向网页注入容易被检测的 JS `fetch/XHR` Hook，改用 COM `ICoreWebView2_2::add_WebResourceResponseReceived` 被动捕获白名单 JSON API（4 MiB 上限）与渐进式视频流，配合 `material-page.js` 放行 `blob:` `<video>` 检测；对 IG/KS 音画分离 DASH 流（`video_dash_manifest` / `adaptationSet`）在进程内直接调用 `concat_media::audio::mux()` 无损合流。
3. **第三层（安全可热更新兜底）：`%LOCALAPPDATA%` 下的 PSF 嵌入式 Python + 纯 Python `yt-dlp` zipapp**
   - 存放于 `%LOCALAPPDATA%\app.concat.editor\tools\yt-dlp\`（绝不进 `Program Files`），采用 PSF 官方 Authenticode 签名嵌入式 CPython + 3 MB 纯 Python `yt-dlp` zipapp；通过 BK CUT 自有 SHA-256 清单更新（禁 `yt-dlp -U`），使用 `python.exe -I --ignore-config` 硬隔离启动，复用现有 LGPL FFmpeg。
   - 仅在第一、二层失败时对 IG / XHS / DY 触发（快手禁用）；登录 Cookie 仅从 BK CUT 自己的 `ICoreWebView2CookieManager` 导出至带 Windows 属主 ACL、退出覆写删除且启动强制清扫的 `.ephemeral-cookies\`（防 `panic = "abort"` 遗留）。

---

## 三、需求 B 最终架构裁决：局域网手机 ↔ 电脑整套素材与能力打通

### 核心原则：复用端口 `17421` 底座，但坚持 5 条不可妥协的工程红线

1. **红线 1 — 严禁 C# 直碰 `workbench.json`（控制面与数据面分离）**
   - `concat.exe` 永久独占 `index.lock` 并对 `workbench.json` 做 SHA-256 CAS。`BKCut.Phone.exe` 仅做 TLS/配对/鉴权/流式边界代理：
   - **控制面**：通过每轮随机 256-bit 令牌鉴权 + 当前用户 SID 限制的 **本地 Windows 命名管道** 与 `concat.exe` 通信；下载大文件前向 `concat` 申请 `active_read_leases` 读租约（防止桌面清理误删正在传输的文件）。
   - **数据面**：大文件不走命名管道、不进内存；`BKCut.Phone.exe` 直接以 `64 KiB` 缓冲在同卷 `sync-stage/` 与 Kestrel Socket 间流式读写，校验完成后由 `concat` 原子 `rename()` 入库并刷新桌面 UI。
2. **红线 2 — 不拿 `.bkmat` 当局域网传输协议，新增 `/v2/sync/*` 分块内容寻址协议**
   - 保持 `/v1/*` 语音/字幕接口 100% 兼容，仅在 `/v1/capabilities` 追加 `materialSync` 能力与 `cursor`（复用 Android `Reconnect.kt` 现有心跳，零新增轮询）。
   - `/v2/sync/changes` 分页增量同步元数据；`/v2/sync/previews/batch` 批量拉缩略图/封面；`/v2/sync/uploads` 采用 **4 MiB 分块 + `X-Chunk-Sha256` 断点续传**（无需暴力放开全局 32 MB 内存缓冲，免疫 Kestrel 5 秒低速断流）；`/v2/sync/blobs/{sha256}` 支持 HTTP `Range` 断点下载。
   - 重构 `Service.cs` 的 `Auth` 为微秒级鉴权（绝不在持锁状态做磁盘/网络 I/O），并绑定每设备 `CancellationTokenSource`（吊销设备 1 秒内硬中断传输与清理暂存）。
3. **红线 3 — 严禁同步设备本地存储态，绝不误删电脑原片**
   - `noMedia`（手机「已清理」）、`noCover`、本地路径等**严格限定为设备本地字段，永不上链同步**。手机清空间绝不删除电脑归档原片，手机端默认采用「自动同步资料/封面/学习稿 + 原片按需从电脑取回或手动推回电脑释放手机空间」。
   - 回收站（`trashed`）在目标端未被剪辑工程引用时可同步软删除；彻底删除（`purge`）**绝不静默毁灭对端原片**，仅写 30 天墓碑防回流并由对端用户确认。
   - 个人文本（`studyDraft`/`note`）采用侧边栏 `sync-meta.json` / `bkcut-v1-material-sync` 的 3-Way 基准哈希 + HLC 合并，离线双端并发编辑时保留双份冲突块并标记「待核对」，永不静默丢稿。
4. **红线 4 — 先修现有并发死锁/孤儿 Bug，且默认关闭旧配对设备的同步权限**
   - Phase 0 先修补 Android `PersonalPackage.kt` 未遵循 `downloads -> store` 锁序、未避让下载中 `workKey` 及提前 `files.clear()` 的现有 Bug，以及桌面端导入未拦截活跃下载的问题。
   - 既有 TTS/ASR 已配对设备默认 `允许同步素材库 = false`，需在桌面端显式勾选授权；平台 Cookie、登录态与带签名的 CDN 查询串**绝对禁止跨设备同步**。
5. **红线 5 — 远程代下载与剪辑工程接力**
   - 新增独立 `/v2/material/downloads`（不挤占 `/v1/jobs` 的单槽位语音算力），直接入队桌面端下载队列；桌面端遇登录墙时提示在电脑平台窗口登录。
   - 剪辑工程通过 `/v2/projects/handoff` 复用双端一致的 `concat.json` 格式，按素材 `sha256` 去重只传工程 JSON 与新增配音/本地片段，目标工程正打开时自动另存副本防破坏时间线。

---

## 四、实施排期总览

1. **阶段 A1（桌面端核心下载修复）**：修通 Windows 系统代理 + Clash/TUN Fake-IP 放行 + WebView2 持久会话/单窗互斥/登录域放行 + 小红书 `xsec_token`/`originVideoKey` + 快手 `fw/long-video`。
2. **阶段 A2（桌面端原生嗅探与合流）**：WebView2 `WebResourceResponseReceived` 被动捕获 API/媒体流 + `material-page.js` 兼容 `blob:` + `concat_media::audio::mux()` 进程内 DASH 1080p 合流 + 桌面端实测验收。
3. **阶段 A3（桌面端安全 `yt-dlp` 兜底）**：`%LOCALAPPDATA%` 嵌入式 PSF CPython + 纯 Python `yt-dlp` zipapp + WebView2 `CookieManager` 临时安全导出与启动清扫。
4. **阶段 B0–B1（局域网同步底座）**：修双端现有并发锁序与时间戳侧边栏；拆解 `Service.cs` `Auth` 锁与设备级取消；建立 `concat` ↔ `BKCut.Phone` 本地命名管道控制面与 `sync` 授权开关。
5. **阶段 B2–B4（局域网同步全链路）**：上线元数据/封面/学习稿双向增量同步 → 4 MiB 断点续传原片与远程代下载 → Android 前台同步服务与工程接力 → 断网/吊销/并发/冲突故障注入验收。
