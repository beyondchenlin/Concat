# BK CUT｜Windows 桌面端四平台下载升级与局域网全素材打通

**产品需求文档 · v1.2（两轮独立评审修订版） · 2027-01-01**

**状态**：已通过两轮独立源码对抗性评审并全部完成 P0/P1/P2 修订闭环，具备进入阶段 A1 编码条件。  
**前置依据**：[四窗口独立架构与风险审查裁决书](DECISION-AND-ROADMAP.md)  
**评审记录**：[第一轮评审（桌面下载与构建契约）](PRD-REVIEW-1.md) ｜ [第二轮评审（局域网同步、并发与安全）](PRD-REVIEW-2.md)  
**适用范围**：Windows 桌面端（`src/crates/concat`、`src/crates/concat-media`、`src/crates/concat-host`、`src/phone`）与 Android 客户端（`android-native`）。

> **全篇路径与跨平台约定**：
> 1. 本文所有桌面运行态目录统一记作 `{dirs.data}`，实现时**必须**由 `concat_host::AppDirs::locate()?.data` 派生（自动适配正式版 `com.beyondchenlin.bkcut`、便携版 `portable/` 与隔离测试 `$BK_CUT_SYNC_TEST_ROOT`），严禁硬编码 `%LOCALAPPDATA%\app.concat.editor`。
> 2. 所有 Windows 专属 API（WinHTTP/IP Helper/WebView2 COM/DACL/Job Object/Named Pipe）必须包裹在 `#[cfg(target_os = "windows")]` 下并提供非 Windows 编译桩，确保 macOS 与 Linux CI 构建零回归。

---

## 1. 交付目标与排期顺序

本次规划覆盖两条互为上下游的核心能力，严格按 **先 A 后 B** 顺序推进：

1. **第一阶段（Part A：Windows 桌面端素材下载与内置浏览器升级）**
   - 解决桌面端因系统代理/SOCKS5/TUN Fake-IP 缺失、WebView2 强制无痕清登录、小红书 `xsec_token` 在内部队列丢失、SPA 切页与 MSE `blob:` 无法捕获导致的下载失败与反爬风险。
   - 建立符合 Windows 桌面原生特征的 **「匿名极速 + 真实 Edge WebView2 防检测主力 + 嵌入式 CPython/yt-dlp 安全兜底」** 三层架构，绝不照搬移动端把登录 Cookie 塞进裸 HTTP 客户端的做法。
2. **第二阶段（Part B：局域网手机 ↔ 电脑整套素材与能力打通）**
   - 在已跑通的 `BKCut.Phone.exe`（端口 `17421`，RSA-3072 TLS 证书固定 + 16 位配对码 + Bearer 鉴权）基础上，建立 **「本地命名管道单写者控制面 + 4 MiB 内容寻址分块数据面」**。
   - 实现手机与电脑的素材元数据/封面/学习稿/标签/收藏双向增量同步（多设备 3-Way 零丢稿合并）、原片按需拉取与手机空间释放、远程托管电脑下载、以及现代双文件原生剪辑工程（`concat.json` + `project.concat`）内容去重交接。

---

## 2. Part A：Windows 桌面端素材下载与内置浏览器

### 2.1 三层架构总览、降级决策矩阵与硬性禁令

```text
粘贴链接 / 平台窗口主页采集 / 局域网远程下载任务
                       │
                       ▼
┌─────────────────────────────────────────────────────────────┐
│ Tier 1：匿名 ureq（download.rs，零账号 Cookie）               │
│ · 抖音 iesdouyin / 快手 H5 分享页秒解                         │
│ · 全四平台无 Cookie 签名 CDN 大文件断点续传 + 解码校验        │
│ · 统一 Windows 系统代理（HTTP/SOCKS5/PAC）+ TUN Fake-IP 放行  │
└──────────────────────────┬──────────────────────────────────┘
                           │ IG / XHS / 登录墙 / 403 / 桌面页
                           ▼
┌─────────────────────────────────────────────────────────────┐
│ Tier 2：真实 Edge WebView2（单站点单 STA Host，防检测主力）   │
│ · 交互/登录：持久目录 {dirs.data}/.../session-{site}          │
│ · 匿名公开：独立无痕目录 {dirs.data}/.../public-{site}        │
│ · 原生 COM WebResourceResponseReceived（含 SPA/206/nav_gen）  │
│ · 音画分离 DASH → 进程内 concat_media::audio::mux_dash() 合流 │
└──────────────────────────┬──────────────────────────────────┘
                           │ Tier 1+2 失败且符合降级条件
                           ▼
┌─────────────────────────────────────────────────────────────┐
│ Tier 3：安全可热更新兜底（{dirs.data}/tools/yt-dlp/）         │
│ · PSF 签名嵌入式 CPython + 纯 Python yt-dlp zipapp + PySocks  │
│ · 绝不打包 ffmpeg.exe（音画分离统一走进程内 mux_dash() 合流）  │
│ · Cookie 仅导 page_allowed 域至受控 .ephemeral-cookies/       │
└─────────────────────────────────────────────────────────────┘
```

**三层降级与熔断决策表**：

| 失败/场景类型 | 平台 | Tier 1 行为 | Tier 2 行为 | Tier 3 行为 | 用户反馈 |
| --- | --- | --- | --- | --- | --- |
| 断网 / DNS / 代理不可达 | 全平台 | 立即终止 | 不降级 | 不降级 | 提示检查网络或系统代理 |
| HTTP `429` / 验证码类 `Gate` | 全平台 | 按站点熔断暂停批次 | 按站点熔断暂停批次 | **严禁降级** | 提示平台限流，建议稍后重试或平台窗口验证 |
| 未登录引发的 `Gate` | IG / XHS / DY / KS | 尝试转 Tier 2（已登录态或公开页） | 未登录则停止并提示登录 | **严禁盲试** | 引导打开「平台窗口」完成登录 |
| 正常解析失败 / `Unavailable`（非 404 作品不存在） | IG / XHS / DY | 自动降级 Tier 2 | 失败则自动降级 Tier 3 | 自动触发（已登录则附 `page_allowed` Cookie） | 完成后正常入库；仍失败给出清晰原因 |
| 正常解析失败 / 图集 | KS / 图集 | 自动降级 Tier 2 | Tier 2 主力完成 | **不触发 Tier 3** | 提示使用平台窗口手动打开保存 |

**桌面端 4 条不可违背的硬性禁令**：
1. **严禁向 `ureq` 注入登录态 Cookie**：`ureq` 为 `rustls` + HTTP/1.1，混用 Edge 登录 Cookie 会直接暴露 TLS/HTTP2 指纹错配。
2. **严禁打包 PyInstaller 单文件 `yt-dlp.exe`**：其解压未签名 DLL 到 `%TEMP%\_MEI*` 会被 Win11 Smart App Control（`0xC0E90002`）拦截，且破坏 CI `isa-scan.sh`。
3. **严禁使用 `--cookies-from-browser chrome/edge`**：Windows Chrome/Edge 127+ 已启用 App-Bound Encryption（ABE），非提权读取必败且触发安全软件窃密告警。
4. **严禁打包 `ffmpeg.exe` 或在安装目录调用 `yt-dlp -U`**：遵守 `THIRD_PARTY_NOTICES.md:7-8`（不派生 `ffmpeg` 进程）、`scripts/ci/isa-allow.txt` 零回归、`LICENSING.md` LGPL 基线与 `Program Files` 只读约束。

### 2.2 模块 A1：代理、Fake-IP 与四平台基础解析修复（`download.rs`）

1. **Windows 代理统一解析（替代现有 `download.rs:235-303`）**
   - **Cargo 依赖补齐**：在 `src/crates/concat/Cargo.toml` 为 `ureq` 启用 `socks-proxy` feature，并为 `windows` crate 启用 `Win32_Networking_WinHttp`、`Win32_NetworkManagement_IpHelper`。
   - **解析优先级与格式规范**：环境变量 `HTTPS_PROXY` 作为显式覆写；否则调用 `WinHttpGetIEProxyConfigForCurrentUser` 读取当前用户系统代理（作用于**全部四平台**及 CDN，不再限定仅 `IG`）：
     - `ProxyServer` 支持三种 Windows 真实格式：裸 `host:port`（默认补 `http://`）、分协议列表 `http=...;https=...;socks=...`（按 `https=` → `socks=` → 无前缀默认项取值）、以及显式带 scheme 的 URL。
     - 统一将 `socks5h://` 规范化为 `socks5://`（`ureq 2.12` SOCKS5 默认远端解析 `TargetAddr::Domain`）。
     - 正确解析 `ProxyOverride` 的分号 `;` 分隔与 `<local>` 规则（区分于 `NO_PROXY` 的逗号规则）。
     - 存在 `AutoConfigURL`（PAC）时，调用限时 `WinHttpGetProxyForUrl`（单次上限 2 秒）获取目标代理；超时或不可解析时安全降级直连并记录诊断日志。
     - **安全边界**：默认仅接受本机回环代理（`127.0.0.1`、`localhost`、`::1`），防止恶意系统代理劫持流量；同步更新 `download.rs:2298` 单测以验证合法本地 `socks5://` 放行与非回环代理拦截。
   - **Clash / sing-box TUN Fake-IP 放行**：
     - 通过 `GetIpForwardTable2` 检查系统路由表是否存在指向 `198.18.0.0/15`（或覆盖它的活跃非回环虚拟接口路由），不依赖脆弱的网卡名称匹配。
     - 在 `agent()` 构造自定义 `resolver` 时直接传入当前已通过 `allowed()` 或 `delegated()`（含 DY 302 边缘节点 `pkoplink.com` 等）校验的 `allow_fake_ip: bool` 标志，仅在 `allow_fake_ip == true` 且存在活跃 TUN 路由时放行 `198.18.0.0/15`。
     - 严格保持 `127.0.0.0/8`、`10.0.0.0/8`、`169.254.0.0/16`、`172.16.0.0/12`、`192.168.0.0/16`、`::1`、`fc00::/7`、`fe80::/10` 的 SSRF 拦截；同步更新 `download.rs:2596` 单测。
2. **四平台解析与字段补齐**
   - **小红书（XHS）——严格双轨脱敏，绝不污染 `public_link()`**：
     - 保持 `download::public_link()`（`download.rs:1865-1879`）与 `workbench.json` 中的 `fields["url"]` **100% 剥离所有 query/fragment**（确保 CSV、`.bkmat`、Part B `/v2/sync/changes` 与诊断日志永不泄漏签名参数）。
     - 新增独立 `download::internal_fetch_link(site, raw)`，仅对 XHS 白名单保留经长度与字符集校验的 `xsec_token`、`xsec_source`，存入**纯本地、不同步的短效抓取缓存**（内存 `st.downloads.links` + 带 24 小时 TTL 的本地侧车文件 `{dirs.data}/bkcut-workbench/index/local-fetch-links.json`，下载完成或移除任务后立即删除）；`material_browser::Selection` 同步透传主页 Layer A 捕获到的 `(note_id, xsec_token)` 到该本地缓存。
     - **无水印 `originVideoKey` 路由**：校验其为非空字符串（屏蔽 `null`/非字符串）、去除前导 `/` 且严格校验字符集（禁 `..`/`?`/`#`/`@`/控制字符）后拼接 `https://sns-video-bd.xhscdn.com/{key}`。为 `Route` 增加 `synthetic_origin: bool` 标记，在 `Part::sort` 中强制排首位；在 `fetch_part()` 中仅对 `synthetic_origin == true` 的路由将 HTTP `401/403/404` 降级视为 `Unavailable` 以平滑回退 `video.media.stream`，**绝不触发 `Gate` 平台级熔断**。
   - **快手（KS）**：
     - 在 `download::work()` 补齐 `/fw/long-video/{id}`（并核对与 `/fw/photo/` 一致的 `forwarded` 语义）；`bkcut_workbench.rs:1030-1036` 废弃只能识别单段前缀的 `extract_segment_after`，统一复用 `download::work()` 解析 KS `/fw/long-video/`、`/fw/photo/` 与 XHS `/discovery/item/`。
     - 修复 `download.rs:817` 在 `"manifest": null` 时吞掉 `videoResource` 的缺陷（显式判非 Null 再取值），在 `Part::gather` 字段列表补齐 `"json"` 与 `"hevc"`；明确 `photoUrl`（H.264）排序优先于 `videoResource` 中的 HEVC 路由；将 `coverUrl` 归入元数据提取而非 `variants()` 视频路由。
   - **抖音（DY）**：保持匿名 `iesdouyin.com/share/{video|slides}/{id}/` 为 Tier 1 主力，`v.douyin.com` / `v.kuaishou.com` 短链维持移动 UA 跳转。
   - **Instagram（IG）**：直接路由至 Tier 2 WebView2（已登录走 `session-IG`，未登录走 `public-IG` InPrivate），不走匿名 `ureq` 硬撞 `instagram.com`。

### 2.3 模块 A2：WebView2 单 STA 持久会话、防检测被动捕获与进程内 DASH 合流

1. **单站点单 STA Host 架构与并发安全（`material_browser.rs`、`bkcut_workbench.rs`）**
   - **Profile 隔离**：交互登录、认证后台解析与 Cookie 导出共用 `{dirs.data}/bkcut-workbench/platform-window/session-{site}`（`SetIsInPrivateModeEnabled(false)`）；匿名公开解析使用独立 `{dirs.data}/bkcut-workbench/platform-window/public-{site}`（`SetIsInPrivateModeEnabled(true)`）。
   - **单站点单 STA Host（根治 `0x800700AA` 锁冲突）**：每个 `site` 至多存在一个独占 `session-{site}` 的 STA 线程（复用 `embedded/windows.rs` 命令通道模式），持有唯一的 `ICoreWebView2Environment`。可见交互窗口、后台 `Mode::Resolve` 与 `CookieManager` 导出均作为该 STA 线程上、同一 `Environment` 下的 Controller 或串行命令运行，严禁第二个 STA 线程挂载同一 `session-{site}`；重复点击「平台窗口」时直接 `SetForegroundWindow` 聚焦已有可见窗口。
   - **安全「退出/清除登录态」时序**：取消该站点在途后台解析 → 关闭全部 Controller 并释放 `Environment` → 通过 `ICoreWebView2Environment5::add_BrowserProcessExited` 等待 `msedgewebview2.exe` 彻底退出（超时 5 秒）→ 再调用 `DeleteAllCookies` / 递归删除 `session-{site}` 目录，根治 `ERROR_SHARING_VIOLATION`。
   - **隐藏窗口形态与静音规范**：后台 `Mode::Public` / `Mode::Resolve` 窗口不调用 `ShowWindow`，带 `WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW` 与 `WS_POPUP | WS_DISABLED`（不进任务栏、不抢焦点），但**必须调用 `ctrl.SetIsVisible(true)` + 固定视口 `1280×800` + `ICoreWebView2_8::SetIsMuted(true)`**，防止 Chromium 后台节流停摆播放器 XHR，同时保证绝不发出声音。消息循环采用 `MsgWaitForMultipleObjectsEx` 支持取消令牌，严禁传 `--headless` 或 CDP/WebDriver 参数。
   - **收窄 `WEBVIEW2_*` 拦截与运行库检测**：将 `material_browser.rs:318-325` 收窄至与 `embedded/windows.rs:176-188` 一致的 5 个安全覆写环境变量且非空才拦；检测到 WebView2 Runtime 缺失或接口过旧（`0x80070002`/`E_NOINTERFACE`）时给出明确提示与微软 Evergreen 安装引导。
2. **SSO 登录域放行、弹窗原地导航与账号管理 UI**
   - 拆分 `login_allowed(site, url)` 与 `page_allowed(site, url)`：
     - IG 登录放行：`instagram.com`、`facebook.com`、`meta.com`、`accountscenter.meta.com`
     - DY 登录放行：`douyin.com`、`bytedance.com`
     - KS 登录放行：`kuaishou.com`、`gifshow.com`、`chenzhongtech.com`
     - XHS 登录放行：`xiaohongshu.com`、`rednote.com`
   - **`NewWindowRequested` 修正**：目标 URL 属于 `login_allowed` 时改为当前 WebView 原地导航（放行 Meta/Facebook 等 OAuth 弹窗登录），非白名单外链继续拦截。
   - **登录态检测与管理 UI 落点**：通过 `ICoreWebView2_2::CookieManager()` 展示各平台登录态（IG `sessionid`、DY `sessionid`/`sessionid_ss`、KS `passToken`/`kuaishou.server.web_st`、XHS `id_token` 或 `web_session` + `a1`，不硬编码脆弱前缀），提供「清除登录态」与 Netscape/Header Cookie 导入（严格按 `page_allowed` 过滤域名）。**UI 落在主 Slint 工作台「素材库 → 平台账号与下载工具」弹窗中**，不往拥挤的 Win32 平台窗口顶栏硬塞按钮。
3. **原生 COM 被动响应捕获（SPA + `nav_gen` + HTTP 206 + `blob:` 全打通）**
   - **导航代际号与 SPA 清理**：同时监听 `NavigationStarting`、`SourceChanged` 与 `HistoryChanged`。每当主文档 URL 变化即递增 `nav_gen`、**动态重算当前 `bound`**（作品页更新为新 `work_id`，主页置 `None`，修复 `material_browser.rs:555` `get_or_insert` 锁死首个作品 ID 的缺陷）并清空 Layer B 缓冲。
   - 注册 `ICoreWebView2_2::add_WebResourceResponseReceived`（零 JS 注入、不 Hook `fetch`/`XHR`）：
     - **Layer A（白名单 JSON API）**：`status == 200`、`Content-Type` 含 `json`、匹配白名单接口（DY `aweme/detail` & `aweme/post`；XHS `sns/web/v1/feed` & `sns/web/v1/user_posted`；KS `/graphql`；IG `/graphql/query` & `/api/graphql` & `/api/v1/media/`）时调用异步 `GetContent()`。回调先校验 `captured_gen == current_gen`，再以 64 KiB 循环 `IStream::Read`（累计超 4 MiB 立即中止丢弃，禁止按 `Stat().cbSize` 一次性分配），对 `GetContent()` 错误静默忽略；正文送入 `download.rs::Scan::walk()`，主页扫描同步提取 XHS `(note_id, xsec_token)`。
     - **Layer B（渐进式 CDN 视频，零正文拷贝）**：放行 **`status == 200 || status == 206`**、`allowed(site, Kind::Video, url)`、`Content-Type` 为 `video/*` 且排除 `bytestart=`/`byteend=` DASH 分片、纯音频与水印 URL；对 `206 Partial Content` 从 `Content-Range` 解析完整总长度。
   - **升级 `material-page.js` 与 `browser_source()`**：放行 `video.currentSrc.startsWith('blob:')` 并豁免播放器默认的 `controlsList="nodownload"`（仍校验可见、正在播放、`readyState >= 2`、非 DRM `mediaKeys`、单视频唯一）。当 `source.startsWith("blob:")` 时，Rust `browser_source()` 放宽 `data["declared"] == src` 字面相等校验，改用主文档当前 `work_id` 校验身份，并按 **直链 HTTPS → Layer A（按 `work_id` 绑定） → Layer B（按 `nav_gen` 绑定）** 唯一确定媒体源。
4. **进程内无损 DASH 1080p 合流（`concat_media::audio::mux_dash`）**
   - 扩展 `download.rs` 路由支持成对 `(video_url, audio_url)`（用已链接 `roxmltree` 解析 IG `video_dash_manifest` XML，以及 KS/DY `adaptationSet`）。
   - **编解码器与容器选流优先级**：优先 **`avc1` (H.264) + `mp4a` (AAC)**（目标 `.mp4`）→ 次选 `av01`/`hev1` + `mp4a`（`.mp4`）→ 兜底 `vp09 + opus`（目标 `.webm`，合流时不注入 `movflags=+faststart`）。无音轨静音视频（`audio_url` 为空）跳过合流直接校验视频单文件入库。
   - 在 `src/crates/concat-media/src/audio.rs` 新增 `mux_dash()`（基于既有 `mux()`）：补齐 fMP4 非零起始 DTS/PTS 归零归一化与异常 `codec_tag` 清理；扩展 `Batch::drop`（`download.rs:1581-1593`）确保取消/失败时彻底清理 `.pending-<ticket>/` 下全部 `video.part`/`audio.part`/`mux.part`。
   - **节流与取消**：WebView2 后台批量解析保持单并发 + **1.5–3.5 秒随机抖动**；为下载工作线程引入取消令牌（`AtomicBool`），允许用户即时中断在途 `ureq`/WebView2/Tier-3 任务。

### 2.4 模块 A3：桌面端 Tier-3 `yt-dlp` 安全兜底（`{dirs.data}/tools/yt-dlp/`）

1. **运行态布局、供应链验签与法务基线**
   - 存放目录：`{dirs.data}/tools/yt-dlp/`（严禁放 `Program Files`），包含：
     - **PSF 官方签名嵌入式 CPython（`python-3.12.x-embed-amd64.zip`）**：确切版本号与 SHA-256 硬编码在客户端二进制中；运行期解压后额外调用 Windows **`WinVerifyTrust`** 验证 `python.exe` 与 `python312.dll` 的 PSF Authenticode 签名。
     - **纯 Python `yt-dlp` zipapp（~3 MB）+ 纯 Python `PySocks`**（无任何原生 `.pyd` 二进制，既打通 SOCKS5 代理又不触发 SAC / `isa-scan.sh`）。热更新清单必须通过客户端内置 **Ed25519 公钥** 验签后校验 SHA-256 并原子替换（严禁调用 `yt-dlp -U`）。
   - **合流路线定稿（零 `ffmpeg.exe`）**：绝不打包 `ffmpeg.exe`；Tier-3 传 `-S "vcodec:h264,acodec:aac,ext:mp4"` 优先单流 MP4，若遇必须音画分离场景则分别输出音视频轨并交由进程内 `concat_media::audio::mux_dash()` 合流，再进入统一 `verify()`。
   - 首次自动安装（约 15 MB）复用 A1 已解析的 Windows 系统代理，在工作台显示明确进度、剩余磁盘检查（需 ≥ 100 MiB）与失败重试提示；同步在 `THIRD_PARTY_NOTICES.md` 补充 CPython（PSF + 内置 OpenSSL/zlib 等）、`PySocks`（BSD-3）与 `yt-dlp`（Unlicense）声明。
2. **启动加固与进程树强杀**
   - 启动参数：`Command::new(&python_exe)` + `CREATE_NO_WINDOW`（`0x08000000`）+ `.env_clear()`（仅保留最小 `SYSTEMROOT`/`WINDIR`/`TEMP`/`TMP`/`LOCALAPPDATA`）+ `-I` + `--ignore-config` + `--no-exec` + `--no-playlist` + `--playlist-items 1` + `--proto https` + `--no-cache-dir` + `--no-write-info-json` + `--no-part` + `--socket-timeout 20` + `--retries 2` + `--max-filesize 512M` + `-S "vcodec:h264,acodec:aac,ext:mp4"` + 显式 `--proxy` + `-P <pending_dir>` + `-o %(autonumber)03d.%(ext)s` + `--` + `<rust_validated_url>`。
   - 进程绑定 Windows **Job Object（`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`）**，单次解析上限 60 秒、媒体下载上限 180 秒，响应用户取消令牌或超时后立即结束整棵进程树，杜绝孤儿 `python.exe`。
3. **临时 Cookie 零泄漏保障**
   - 仅当站点已登录 WebView2 且需走 Tier 3 时，经该站点单 STA Host 调 `ICoreWebView2CookieManager`，**严格仅导出匹配 `page_allowed` 域的 Cookie**（绝不导出 `facebook.com`/`meta.com`/`bytedance.com` 等 SSO 域），按 Netscape 规范序列化（会话 Cookie `Expires == -1.0` 映射为 `0`，保留 HttpOnly 与子域前导 `.`）写入 `{dirs.data}/bkcut-workbench/.ephemeral-cookies/<rand>.txt`（目录在创建期即设当前用户独占、禁继承的 Windows DACL）。
   - Job Object 关闭、确认子进程树完全退出后，立即零覆写并删除临时 Cookie 文件。
   - **启动清扫锁保护**：桌面端仅在 `storage::writer(&dirs.data)` **成功获取 `index.lock` 之后**才清空 `.ephemeral-cookies/` 目录，防止多开副窗口误删第一窗口活跃的 Tier-3 Cookie，同时彻底兜底 `panic = "abort"` / 断电残留。

---

## 3. Part B：局域网手机 ↔ 电脑整套素材与能力打通

### 3.1 总体架构：控制面 / 数据面分离 + 单写者权威

```text
Android 客户端（前台协程轻量同步 + 前台/显式大文件 MaterialSyncService + WifiLock）
   │  HTTPS (Port 17421, RSA-3072 Cert Pin, Bearer Token, Private RFC1918 LAN)
   ▼
BKCut.Phone.exe（边缘网关：TLS / 双级取消令牌 / 64 KiB 磁盘流式代理）
   ├── 控制面（本地 Windows Named Pipe：单实例 + 拒远端 + CurrentUserOnly + 256-bit 令牌）
   │      └──► concat.exe（唯一持有 index.lock 的主窗口进程）
   │              · 后台 IPC 线程直读 Arc<RwLock<SyncReadSnapshot>>（零 UI 阻塞）
   │              · 写提交经 capture_draft + try_borrow_mut 刷新主库与 catalog::View
   │              · 原生工程交接（concat.json + project.concat + 内置字体重映射）
   └── 数据面（零 IPC 传大文件、零 LOH 内存缓冲）
          · 上传：4 MiB 分块流式写入同卷 {dirs.data}\bkcut-workbench\sync-stage\{deviceId}\
          · 下载：持有 concat 读租约（20s 续期）后，FileStream(FileShare.Read) + Range 直出
```

**局域网同步 5 条不可妥协的工程红线**：
1. **`concat.exe` 主窗口是 `workbench.json` 与 `materials/` 的唯一写者**：`BKCut.Phone.exe` 绝不直接打开或修改 `workbench.json` / `index.lock`；未持 `index.lock` 的副窗口绝不创建管道。
2. **绝不把 `.bkmat` 当作局域网同步协议**：`.bkmat`（`BKMT1`）保持离线迁移；局域网使用独立 `/v2/sync/*` 分面增量清单 + 4 MiB 内容寻址分块续传协议；**全协议 `sha256` 统一 64 位小写 HEX**。
3. **严格隔离设备本地存储态与外部路径**：`noMedia`（手机「已清理」）、`noCover`、`offline`、本地路径、下载队列、诊断日志**永不同步**；手机释放空间绝不删电脑原片；桌面 `LOCAL-*` 外链素材默认标 `externalLocalOnly: true`（同步元数据/封面，不暴露外部盘路径；仅用户主动触发「纳管副本」后才受控拷入 `materials/`），同步流过滤所有未解析短链键 `*-url:*`。
4. **默认关闭旧配对同步权限 + 绝对禁止同步平台凭据**：旧配对 `grants/*.json` 缺省反序列化 `allowMaterialSync = false`；严禁同步任何平台 Cookie、登录态、带签名 CDN 查询串（仅 `/v2/material/downloads` 内存队列允许接收经正则校验的 XHS `xsec_token`/`xsec_source`，不入库不回传）。
5. **绝对不阻塞原有语音/字幕服务**：`/v1/*` 100% 向后兼容；独立信号量隔离同步（最多 2 条流、每设备 1 条），IPC 读路径不经 Slint UI 线程，确保 `/v1/capabilities`（2.5s 超时）与 `/v1/jobs` 零卡顿。

### 3.2 阶段 B0：前置并发与数据完整性修复（零同步代码前必须先修）

1. **双端侧边栏同步元数据、HLC 时钟与双文件崩溃对账（保持 `schema_version = 1`）**
   - **桌面端**：`{dirs.data}/bkcut-workbench/index/sync-meta.json`（与 `workbench.json` 同锁同提交，绝不向 `#[serde(deny_unknown_fields)]` 的 `workbench.json` 注入新字段）。内含 `workbenchSha256`（对应 `storage.rs` revision）、每设备同步基准、30 天 `tombstones`、`minRetainedCursor`，以及懒加载内容索引 `(path, size, mtime) -> sha256`。**启动崩溃/旧版降级对账**：加载时若 `sync_meta.workbench_sha256 != current_workbench_sha256`，自动全量哈希比对补写分面 HLC、`cursor` 与消失键墓碑。
   - **安卓端**：**唯一采用** `noBackupFilesDir/sync/sync-state.json`（`AtomicFile` 原子写，天然隔离云备份）；**严禁**往 `WorkbenchStorage.kt` 的 `groups` 添加新组（避免存量用户启动 `check(STAMP == 1)` 崩溃）。
   - **HLC 规范**：格式 `{ physicalMs: u64, logical: u32, nodeId: string }`，接收远端时间戳强制钳位最大超前偏移 `<= 300_000 ms`（防异常系统时钟永久劫持 LWW），并定义确定性 `nodeId` 字典序平局规则。
   - **补齐漏改时间戳路径**：桌面 `catalog.rs:994-1015`、`catalog.rs:492-533` 与安卓 `MaterialStore.kt:216-235`、`Catalog.kt:194-207` 全部更新对应分面 HLC（`publicRev`、`privateRev`、`draftRev`、`lifecycleRev`）。
2. **修复双端现有并发、UI 重入崩溃与孤儿文件 Bug**
   - **桌面 `catalog.rs` 模态框 `RefMut` 修复**：修复 `catalog.rs:653,759,1061`，在弹出 `rfd::FileDialog` 之前释放 `DESKTOP_WB_STATE` 的 `RefMut`，彻底消除 `invoke_from_event_loop` 引发 `BorrowMutError` + `panic = "abort"` 闪退；同时在 `catalog.rs:1078` `op == "import"` 时检查活跃下载队列。
   - **安卓全局锁序与事务完整性**：全工程严格遵循 **`synchronized(store.downloads)` → `synchronized(store)`**；补齐 `MaterialStore.kt:438-450`（`recordWork`）与 `509-515`（`recordAudio`）的 `@Synchronized`，同步关键写操作用 `.commit()`；批量同步提交复用 `ImportJournal`（`MaterialStore.kt:773-813`）两阶段重放机制防三个 `SharedPreferences` 跨文件撕裂。
   - 修复 `PersonalPackage.Batch.commit()`（`PersonalPackage.kt:84-99`）：在 `(downloads, store)` 双锁下检查活跃任务（`RUNNING`/`PUBLISHING` 则跳过/延后），仅在 `commitImported` 成功后才 `files.clear()`；修复 `MaterialTransferService` / `commitDownloadEdit()` 发布前双锁复查防覆盖与孤儿 `asset-*.mp4`。
   - **安卓 `review = "conflict"` 与 `403` 兼容前置**：双端 `needs_review`（桌面 `intake.rs:901-902`、安卓 `MaterialModels.kt:284`）兼容 `"1"` 与 `"conflict"` 并区分展示文案；`MaterialStore.kt:487` 下载发布仅移除 `review == "1"` 绝不清 `"conflict"`；`Recovery.kt:15-16` 与 `MaterialSyncClient` 严格分离 `401`（配对吊销）与 `403 { code: "material_sync_disabled" }`（仅提示开开关，**绝不调用 `Generation.revoked()`**）。
3. **重构 `Service.cs` 锁、双级取消令牌与 Kestrel 边界**
   - `Service.cs:124-131` 拆分为微秒级 `TryAuthenticate(ctx) -> (deviceId, deviceCts, syncCts)`，`lock(gate)` 内零 I/O；`Device` 列表查找与比较统一按 `Id`（防止 `AllowMaterialSync` 可变导致 `record` 值失配）。
   - **双级取消令牌**：每设备独立维护 `deviceCts`（吊销设备时 1 秒内中断 `/v1/*` + `/v2/*`、清租约与暂存）与 `syncCts`（桌面取消勾选「允许同步素材库」时 1 秒内中断所有在途 `/v2/*` 并清暂存，**不影响 `/v1/*` 语音/字幕服务**）。
   - Kestrel 连接上限提至 `32`，`KeepAliveTimeout` 提至 `60s`，`/v2/sync/*` 放宽 `MinRequestBodyDataRate`/`MinResponseDataRate` 宽限期至 `30s`，全局维持 `MaxRequestBodySize = 32 MB`。

### 3.3 阶段 B1：本地命名管道控制面 + 读快照/读租约 + 权限门控

- **启动时序与管道安全规格**：
  - 将 `src/crates/concat/src/lib.rs:212-216` 的 `phone_service(false)` 自动拉起后移至 `bkcut_workbench::wire()` **成功获取 `index.lock` 并绑定管道监听之后**；未持锁或 `load_error.is_some()` 的副窗口严禁建管道或传令牌；管道服务端支持 `BKCut.Phone.exe` 关闭/重开时的循环重连。
  - 管道名 `\\.\pipe\BKCut-Workbench-{sha256(dirs.data)[..16]}`，服务端启用 **`FILE_FLAG_FIRST_PIPE_INSTANCE`** + **`PIPE_REJECT_REMOTE_CLIENTS`** + 当前登录用户 SID 独占 DACL；C# 客户端使用 **`PipeOptions.CurrentUserOnly`**。
  - `concat.exe` 生成 256-bit 随机令牌经环境变量（`BKCUT_BRIDGE_PIPE`、`BKCUT_BRIDGE_TOKEN`）传给 `BKCut.Phone.exe`；**`BKCut.Phone.exe` 启动读入内存后立即从进程环境变量中删除这两项**，严防继承泄漏给 `Engines.cs` 拉起的 `audiocpp_cli.exe` / `transcribe` 子进程。
  - NDJSON 协议单帧上限 `8 MiB`，带 `reqId` 串行化/连接池避免 32 并发交错；管道 EOF/断开时 `concat.exe` 立即回收全部 `active_read_leases`。
- **无 UI 阻塞读快照 + 安全写提交**：
  - `concat.exe` 维护后台线程安全 `Arc<RwLock<SyncReadSnapshot>>`，使 `sync.status`、`sync.changes`、`sync.lease_acquire / renew / release` **完全在 IPC 后台线程响应，绝不依赖 Slint UI 线程**。
  - `sync.apply` 在后台线程完成所有 SHA-256 校验与媒体解码，仅在最终落盘提交时通过 `invoke_from_event_loop` 进入 UI 线程：先用 `try_borrow_mut()`（遇忙返回可重试 `503/BUSY`），提交前调用 **`st.capture_draft(&app)`** 保护用户正在输入的未保存学习稿，合并落盘后同步刷新 `st.publish(&app)`、`SyncReadSnapshot` 与 `catalog::View`（素材整理页）。
- **控制面指令集**：
  - `sync.status` → 返回 `libraryId`、`cursor`、`minRetainedCursor`、`workCount`、`trashCount`。
  - `sync.changes { sinceCursor, toCursor, afterSeq, limit }` → 按单调 `changeSeq` 快照分页返回规范化变更、资产 `sha256` 清单与墓碑。
  - `sync.apply { deviceId, ops, stagedBlobs }` → 按发送方基准 + 每设备同步基准执行 3-Way 合并、同卷原子 `rename()` `{dirs.data}\bkcut-workbench\sync-stage\{deviceId}\` 文件转正并写盘。
  - `sync.lease_acquire { sha256 }` / **`sync.lease_renew { leaseId }`**（每 20 秒续期一次，防大文件慢网超 60 秒过期）/ `sync.lease_release { leaseId }` → 扩展 `owned(path, dirs)` 覆盖受管原片/音频/封面子目录并**逐级校验所有祖先目录无 NTFS Reparse Point（`0x400`）**、拒绝 UNC 与设备路径；TTL 60 秒自动回收；`catalog::plan()`/`commit()` 遇活跃读租约视为占用拒绝删除。
  - `download.enqueue / status / cancel` → 接入 `DesktopWorkbenchState.downloads`。
  - `project.list / manifest / handoff_commit` → 接入新建的桌面原生工程交接管线。
- **桌面端授权 UI（`Program.cs`）**：将 `ListBox` 升级为支持每设备独立切换「允许同步素材库」的列表项，持久化 `grants/{id}.json` 的 `allowMaterialSync: bool`（旧文件缺省 `false`）；未勾选时所有 `/v2/*` 返回 `403 Forbidden { "code": "material_sync_disabled" }`。

### 3.4 阶段 B2–B4：`/v2/sync/*` 协议、多设备合并、远程代下载与原生工程交接

1. **能力发现（向后兼容扩展 `/v1/capabilities`）**
   - 保留 `version: 1` 及全部 TTS/ASR 字段，追加：
     ```json
     "materialSync": {
       "protocol": 2,
       "enabled": true,
       "libraryId": "<uuid>",
       "cursor": 482,
       "minRetainedCursor": 120,
       "maxWorkBytes": 536870912,
       "maxAlbumPageImageBytes": 50331648,
       "maxPreviewImageBytes": 10485760,
       "maxAlbumPages": 100,
       "chunkBytes": 4194304,
       "features": ["changes", "push", "previewsBatch", "chunkedUpload", "rangeBlob", "remoteDownload", "projects"]
     }
     ```
   - Android `Generation.kt:174-186` 在比对 `caps` 决定是否重写 `generation/ledger.json` 时**剥离高频变化的 `materialSync.cursor`**（游标仅写 `sync-state.json`），避免桌面每动一条素材都触发手机全量 `fsync`；`Reconnect.kt` 检测到 `cursor != lastSyncedCursor` 在前台协程自动拉取轻量增量元数据（不拉起 FGS）。
2. **推拉分离的增量同步协议与多设备 3-Way 零丢稿合并**
   - **拉取**：`GET /v2/sync/changes?sinceCursor=&toCursor=&afterSeq=&limit=`（单页 ≤ 500 条、≤ 4 MiB JSON）。首页未传 `toCursor` 时由服务端固定当前快照上界 `toCursor` 并按单调 `changeSeq` 分页，杜绝分页间隙并发写漏数据；若 `sinceCursor > 0 && sinceCursor < minRetainedCursor` 或 `libraryId` 变化，返回 **`410 Gone { "code": "full_resync_required" }`**，引导客户端执行全量清单元数据对账（严禁增量推送引发超 30 天墓碑复活）。
   - **推送**：`POST /v2/sync/push`（每条 op 显式携带发送方上次同步基线 `baseRev`/`baseDraftSha`/`baseNoteSha` 等，结合桌面按 `deviceId` 记录的同步基线判定并发，**彻底杜绝多手机共用单一全局 `base` 导致的静默覆写**）；推送成功后客户端**不直接用推送返回的新 cursor 跳过未拉取的远端变更**，而是立即补拉一次差量再推进 `lastSyncedCursor`。
   - **规范化资产清单**：每条同步记录携带 `media: { kind: "video"|"album"|"audio", externalLocalOnly?: bool, pages: [{ index, sha256, bytes, ext, isVideo }] }` 与 `previews: { cover?, thumb?, avatar? }`（含小写 64-hex `sha256` 与 `bytes`）；所有 `url`/`profile` 强制过 `safe_meta()`/`clean()` 去查询串。
   - **分面合并规则**：
     - `public`（40 列公开字段）：高 `publicRev` 优先，非空补全空值，绝不用 `"未识别博主"` 覆盖已知博主。
     - `studyDraft` & `note`：三方比对 `(local, remote, base)`；双端离线并发修改则保留双份内容（`<<<<<<< 本机` / `=======` / `>>>>>>> 另一端`）并标记 `review = "conflict"`。长度按 **UTF-16 code units ≤ 20,000**（与 `portable.rs:104`、`MaterialStore.kt:230` 对齐）安全截断防断字，同时将完整未截断冲突副本写入本地非同步目录 `{dirs.data}/bkcut-workbench/conflict-backups/{key}-{ts}.txt`（安卓 `noBackupFilesDir/sync/conflict-backups/`）并在编辑区提供查看入口。
     - `label` / `origins`：基于基准的集合并集；`favorite` / `category`：高 HLC 优先（平局 `favorite = true` 胜）。
     - `trashed`（回收站）：可逆软删除同步；桌面剪辑工程/BGM 引用中的素材拒绝远端移入回收站；编辑/恢复操作优先于离线移入回收站。
     - `purged`（彻底删除）：仅下发 30 天墓碑防回流，绝不静默删对端原片；对端提示「另一端已彻底删除 N 条，是否同步清理本机？」；若用户选择「保留本机」，客户端写入 `tombstoneAcked[key] = purgedRev`（不再弹窗、不回推，仅在用户后续主动编辑该条目时升版复活）。
3. **4 MiB 内容寻址分块传输、图集原子提交与缩略图批拉**
   - **缩略图/封面/头像批拉**：`POST /v2/sync/previews/batch`（最多 64 个小写 64-hex `sha256`），单次 Keep-Alive 连接返回长度前缀二进制流 `[u32 len][64-hex sha][jpg bytes]`。
   - **下载原片（电脑 → 手机）**：`GET /v2/sync/blobs/{sha256}` 支持 `Range` + `If-Range: "<sha256>"` + `Content-Encoding: identity`；传输期间 `BKCut.Phone` 每 20 秒调用 `sync.lease_renew`；手机流式写 `.sync-stage/{sha256}.part`，完工校验全量 SHA-256 + 解码入库；**多页图集必须待全部 `pages[]` 校验落盘后，再一次性在 `(downloads, store)` 锁与 `ImportJournal` 下原子切换索引**。
   - **上传原片（手机 → 电脑）**：
     - `POST /v2/sync/uploads { sha256, bytes, ext, role }` → 命中已有 `sha256` 秒传返回 `200 { exists: true }`；否则由服务端签发随机 GUID `uploadId` 返回 `201 { uploadId, offset, chunkSize: 4194304 }`（同 `(deviceId, sha256)` 续传）。
     - `PUT /v2/sync/uploads/{uploadId}?offset=N` 携带 `X-Chunk-Sha256`（小写 HEX）：严格按 `uploadId` 串行校验 `offset == fileLength`，**流式读取硬限 `<= 4 MiB`**（防范 `Transfer-Encoding: chunked` 绕过 `Content-Length`），拒绝非 `identity` `Content-Encoding`。
     - `POST /v2/sync/uploads/{uploadId}/commit` → 校验总长、全量 SHA-256、魔数与解码，经命名管道由 `concat.exe` 同卷原子 `rename()` 转正。
   - **空间与容量红线**：单作品 ≤ 512 MiB、图集 ≤ 100 页（单页原图 ≤ 48 MiB）、封面/头像 ≤ 10 MiB（像素 `2..=16384`）；剩余磁盘 `< 512 MiB` 返回 `507 Insufficient Storage`；`sync-stage/` 总上限 `2 GiB`、每设备最多 4 个并发上传会话、空闲超 2 小时由 `Service.Sweep()` 自动清理。
4. **Android 15（`targetSdk = 35`）前台同步服务与存储不对称交互**
   - 在 `AndroidManifest.xml` 补齐 `android.permission.WAKE_LOCK`；独立 `MaterialSyncClient.kt`（HTTP/1.1 Keep-Alive、`Long` 长度、64 KiB 流式缓冲、单块 30s 超时，不改动 `Desktop.kt`）。
   - **Android 15 FGS 合规**：轻量元数据与缩略图同步在应用前台协程完成（不起 FGS）；大文件原片传输仅在应用前台或用户显式点击时启动 `FOREGROUND_SERVICE_TYPE_DATA_SYNC` 的 `MaterialSyncService` + `WifiLock`（应用在后台时自动延后至回前台或交由受约束 `WorkManager`）；必须覆写 `Service.onTimeout(startId, fgsType)` 优雅保存断点并 `stopSelf()`，兼容 Android 15 的 6 小时配额限制。
   - 监听 `NetworkCallback` 在断网/切移动流量时自动暂停、回连局域网 Wi-Fi 自动断点续传。
   - 提供三种策略（默认第一种）：**「仅同步资料、封面与学习稿（原片按需拉取，推荐）」**、「仅推原片到电脑并释放手机空间」、「双向同步原片（仅 Wi-Fi）」。
5. **远程托管电脑下载（`/v2/material/downloads`）与现代原生工程交接（`/v2/projects/handoff`）**
   - **远程托管下载**：`POST /v2/material/downloads { url, origin?, autoPull?: bool }` 仅接收白名单公开作品/主页链接（严禁接收 Cookie 或签名 CDN 地址；对小红书链接额外允许经正则校验的 `xsec_token`/`xsec_source` 进入桌面内存下载队列，绝不入库也不回传）。桌面已有原片立即返回 `already_downloaded`；遇登录墙返回 `gate_login_required` 引导在电脑平台窗口登录。
   - **现代原生工程交接（废弃 `project_import::ImportContext`）**：
     - 鉴于双端现代工程均为双文件原生格式（`concat.json` 含 `"bkCutNativeDocument": 1` + 真实时间线 `project.concat`），`ImportContext` 会直接报 `UnsupportedDocument` 与 `IdentityConflict`。因此新建专用**原生工程交接管线**（复用 `concat-host::projects::duplicate` / `paired_save` 语义）：
     - `GET /v2/projects` 列出电脑可拉取工程；`POST /v2/projects/handoff` 由手机发送 `{ manifest: concat.json, nativeDoc: project.concat, assets: [{ refId, kind, sha256, bytes, ext, builtinFontFamily? }] }`。
     - 电脑先按小写 64-hex `sha256` 与本地 `materials/` 去重，仅让手机上传缺失素材（如手机实拍/新录配音）；将手机内置快剪字体（`BK Heavy/Bold/Song/Kai`）自动重映射为桌面 `install_quick_fonts` 路径；重写 `project.concat` 内媒体与字体路径后原子发布。
     - 若目标工程目录或 `persistent_project_id` 在电脑端已存在或正处于编辑会话，**必须重新签发独立 `persistent_project_id`** 并另存为 `「工程名 (来自手机)」`，绝不破坏桌面当前打开的时间线。

---

## 4. 验证与验收矩阵

### Part A（桌面端下载与内置浏览器）验收标准
| 编号 | 验收项 | 验证方式 | 通过标准 |
| --- | --- | --- | --- |
| A-1 | 系统代理（HTTP/SOCKS5/PAC）与 TUN Fake-IP | 单元测试 + Windows 实测 | 覆盖裸 `host:port`/分协议/`socks5h://`/`ProxyOverride`/PAC；`GetIpForwardTable2` 检测 TUN 放行白名单与 `delegated()` 边缘节点 `198.18.x.x`，仍拦截 `127.0.0.1`/`192.168.x.x` 与非回环代理；`download.rs:2298,2596` 单测更新通过 |
| A-2 | 单 STA 持久会话、SSO 登录与清除登录态 | Windows 实测 | 登录 IG/XHS 关窗重开保持登录；交互窗口开启期间触发后台 `Mode::Resolve` 或连点平台窗口零 `0x800700AA` 崩溃；OAuth 弹窗原地导航；「清除登录态」等 `BrowserProcessExited` 后彻底清目录零 `SHARING_VIOLATION` |
| A-3 | 被动响应捕获、SPA 切页与 `blob:` 识别 | 单测 + Windows 实测 | 在同一窗口内 SPA 连续切换多个 DY/XHS/IG/KS 作品，点击「保存正在播放的视频」均精准匹配当前 `work_id` 与 `206`/Layer A 流，零串源、`bound` 不锁死、`xsec_token` 不泄漏进 CSV/日志 |
| A-4 | 进程内 DASH 1080p 合流（含无音轨与 WebM） | 离线固定夹具单测 + IG 真链接实测 | 离线 MPD + fMP4 夹具（含非零 PTS/静音视频/`vp09+opus`）单测全过；`DhhibISSGAL` 产出 1080×1920 完整 MP4；取消/失败后 `.pending-*` 零中间分片残留 |
| A-5 | Tier-3 嵌入式 Python + `yt-dlp` + 安全隔离 | Windows 实测 + 独立执行 `isa-scan.sh` / `smoke-windows.ps1` | 位于 `{dirs.data}/tools/yt-dlp/`，通过 `WinVerifyTrust` 与 Ed25519 验签，SOCKS5 可用；无 `ffmpeg.exe` 与 PyInstaller 临时文件；双 `concat.exe` 窗口启动不误删活跃 `.ephemeral-cookies/`；超时强杀 Job Object 零孤儿进程、零临时 Cookie 残留；`isa-scan.sh` 全绿 |

### Part B（局域网全素材与能力打通）验收标准
| 编号 | 验收项 | 验证方式 | 通过标准 |
| --- | --- | --- | --- |
| B-1 | 单写者 IPC、读租约续期与 UI 防重入 | 集成 + 并发压测 | 传输 300 MB 视频（>60s 触发 `lease_renew`）期间桌面端同时打开 `rfd::FileDialog` 模态框、编辑标签、在输入框未失焦编辑 `studyDraft`、触发清理：`concat.exe` 零崩溃、在编草稿零丢失、`/v1/capabilities` 心跳不超时（<2.5s）、传输文件不被误删 |
| B-2 | 断网续传、同卷转正与零内存膨胀 | 故障注入测试 | 300 MB 上传/下载（含 100 页混合图集）在 80% 断 Wi-Fi，重连后精确续传，SHA-256 100% 一致，跨盘 `%APPDATA%`/`%LOCALAPPDATA%` 环境下同卷 `rename` 成功，`BKCut.Phone` 内存峰值 < 100 MB |
| B-3 | 双级取消、权限隔离与防误吊销 | 安全测试 | 旧配对默认 `allowMaterialSync=false` 调 `/v2/*` 返回 `403 { material_sync_disabled }`，手机不触发 `Generation.revoked()` 且 TTS/ASR 持续可用；取消勾选同步 1 秒内断 `/v2/*` 不影响 `/v1/*`；吊销设备 1 秒内断全部 Socket 并清暂存/租约 |
| B-4 | 存储不对称、多设备 3-Way 合并与墓碑底线 | 双端集成测试 | 手机点「清理原片（`noMedia`）」电脑原片完好；**2 手机 → 1 电脑**离线并发改同一 `studyDraft` 零静默覆盖并标 `review="conflict"`（超 20,000 UTF-16 字符安全截断并落盘副本）；离线 >30 天重连触发 `410 full_resync_required` 且不复活已彻底删除条目 |
| B-5 | 并发下载与同步无死锁 + 隐私抓包校验 | 压力 + 抓包测试 | 手机同步与 `MaterialTransferService` 同秒处理同一 `workKey` 零死锁/零覆盖/零孤儿；Android 15 `onTimeout` 优雅保存断点；抓包核验 `/v2/sync/*` 零 Cookie、零查询串、零本地路径、`*-url:*` 不外泄、桌面 `LOCAL-*` 外链不越权暴露 |
| B-6 | 远程代下载与现代原生工程交接 | 端到端实测 | 手机发含 `xsec_token` 小红书链接由电脑内存队列下载入库并同步封面；手机发包含 `project.concat` + 内置快剪字体 + 新录配音的现代工程，已有原片秒去重；当电脑正打开同源工程时自动另存独立 `persistent_project_id` 的「工程名 (来自手机)」，桌面直接可播可剪且原时间线无损 |

---

## 5. 评审修订追踪表（v1.0 → v1.2）

| 评审来源 | 核心缺陷摘要 | 修订落点 |
| --- | --- | --- |
| R1-P0-1 / R2-P1-5 | `ureq` 缺 `socks-proxy`、`socks5h://` 报错、WinINET 多格式/PAC 未定义 | §2.2(1) 补 Cargo feature、格式解析、PAC 与回环限制 |
| R1-P0-2 / R2-P0-7 | 改 `public_link()` 保留 `xsec_token` 会击穿 CSV/`.bkmat`/同步脱敏 | §2.2(2) 与 §3.4(5) 严格双轨隔离，新增 `internal_fetch_link()` 与本地 TTL 缓存 |
| R1-P0-3 | XHS `originVideoKey` 401/403 触发 `Gate` 熔断且排序垫底 | §2.2(2) 增 `synthetic_origin` 置顶与受控降级，不触熔断 |
| R1-P0-4 | 同 `session-{site}` 交互窗与后台解析撞锁 + 清除登录态 `SHARING_VIOLATION` | §2.3(1) 改为单站点单 STA Host + `BrowserProcessExited` 退出等待 |
| R1-P0-5 / R2-P1-5 | `WebResourceResponseReceived` 缺 SPA `HistoryChanged`/`nav_gen`/206/`IStream` 上限 + `bound` 锁死 | §2.3(3) 补 `SourceChanged`/`HistoryChanged`、`nav_gen`、动态 `bound`、64 KiB/4 MiB 限流与 206 支持 |
| R1-P0-6 / R2-P1-5 | 硬编码 `%LOCALAPPDATA%\app.concat.editor` 违背 `dirs.rs` 多身份契约 | 全文统一 `{dirs.data}`（`AppDirs::locate()?.data`） |
| R1-P0-7 | `audio::mux()` 无音轨报错、VP9/WebM `movflags`、非零 PTS、`Batch::drop` 漏清 | §2.3(4) 定稿选流优先级、静音跳过、`mux_dash()` 与分片清理 |
| R1-P0-8 | 打包 `ffmpeg.exe` 击穿 `isa-scan.sh`、缺 `PySocks`、运行期下载缺验签信任根 | §2.4(1)-(2) 禁打 `ffmpeg.exe`、捆纯 Python `PySocks`、`WinVerifyTrust` + Ed25519 验签 |
| R1-P0-9 / R2-P0-2 | `phone_service` 启动早于 `index.lock` + 多窗口抢管道 + `sync-stage` 跨卷 | §3.1 与 §3.3 后移拉起、单实例管道、副窗禁用、`sync-stage` 固定 `{dirs.data}` 同卷 |
| R2-P0-1 | `project_import::ImportContext` 拒绝现代 `project.concat` 且禁复 ID | §3.4(5) 改用原生工程交接管线（去重、重映射快剪字体、冲突签新 ID） |
| R2-P0-2 | `catalog.rs` 模态框持 `RefMut` 致 `RefCell` 重入 `abort` + 丢在编稿 + 心跳卡死 | §3.2(2) 与 §3.3 先修模态框释放锁、读走 `Arc<RwLock<SyncReadSnapshot>>`、写用 `try_borrow_mut` + `capture_draft` |
| R2-P0-3 | `WorkbenchStorage` 新增组致存量崩溃 + `403` 误调 `Generation.revoked()` | §3.2(1)/(2) 唯一用 `noBackupFilesDir/sync/sync-state.json`，分离 `401`/`403` |
| R2-P0-4 | 图集/封面缺 `sha256`、`LOCAL-*` 越权与 `*-url:*` 非法键 | §3.1、§3.2(1)、§3.3、§3.4(2)-(3) 建懒索引、资产清单、全页原子提交、`externalLocalOnly` 与短链过滤 |
| R2-P0-5 / R2-P0-6 | 双文件崩溃/旧版漂移、多手机 3-Way 基准污染、快照分页与超 30 天墓碑复活 | §3.2(1) `workbenchSha256` 对账；§3.4(2) 推拉分离、每设备基准、`410 full_resync_required`、`tombstoneAcked`、HLC 钳位 |
| R2-P0-7 | 未持锁清 `.ephemeral-cookies/`、SSO Cookie 过度导出、缺 Job Object | §2.4(2)-(3) 持 `index.lock` 后清扫、仅导 `page_allowed` 域、绑定 `KILL_ON_JOB_CLOSE` |
| R1-P1 / R2-P1 / P2 | `WAKE_LOCK` + Android 15 FGS `onTimeout`、`review="conflict"`、Named Pipe 环境变量防泄漏、小写 SHA-256、`lease_renew`、`Generation.kt` 防高频写盘、跨平台 `#[cfg]` | 已全部合入对应章节与 §4 验收矩阵 |
