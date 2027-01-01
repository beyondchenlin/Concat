# BK CUT｜素材库四平台下载、统一桌面登录与双引擎兜底方案

**产品需求文档 · v1.0 · 2027-01-01**

**状态**：已由用户确认整体方向，进入代码实现、单元测试、模拟器全链路实测与真机 `arm64-v8a` 安装包交付阶段。  
**适用范围**：Android 客户端（`android-native`），覆盖抖音（DY）、快手（KS）、小红书（XHS）、Instagram（IG）四个平台。

---

## 1. 背景与目标

当前素材库下载链路在真机和模拟器中暴露出四类核心痛点：

1. **Instagram 公开作品免登录失败**：`MaterialSourceParser` 发送安卓移动端 UA 且缺少桌面导航请求头，导致 IG 返回错误页或无视频的精简移动页；随后兜底请求已被封禁的匿名 `/api/v1/media/{id}/info/` 接口，最终报 `videos=0`。
2. **登录态与下载请求断层**：内置登录页默认使用桌面版浏览器拿桌面端 Cookie，但后台下载请求硬编码移动端 UA；同时登录页未开启第三方 Cookie、域名白名单过严，小红书访客态 `web_session` 还会引发登录状态误报。
3. **电脑版“浏览器识别”被 `blob:` 拦死**：电脑版网页播放四平台视频普遍采用 MSE/DASH，`video.currentSrc` 为 `blob:https://...`，而现有脚本强制要求 `https://` 开头，导致“能播却识别不到”。
4. **单引擎抗平台改版能力不足**：平台页面结构或流媒体格式一旦变化（例如 IG 仅下发 1080p DASH 音画分离流），纯手写解析器无法快速自愈。

### 交付目标

建立**“统一登录与 Cookie 中枢 + 方案 A（原生 Kotlin 秒下）+ 方案 B（内置 `yt-dlp` 兜底）+ 浏览器流嗅探”**四层闭环，满足日常单条链接秒下与偶尔主页批量下载，且所有模块均通过单元测试与模拟器实测后再交付真机 `arm64-v8a` APK。

---

## 2. 总体架构

```text
用户粘贴链接 / 主页探测批量队列 / 分享导入
                 │
                 ▼
┌──────────────────────────────────────────────────────────┐
│ M1 统一桌面登录与 Cookie 中枢                              │
│ · 统一桌面 Chrome UA（登录/嗅探/方案A/方案B 四处严格对齐）   │
│ · 开启第三方 Cookie + 扩展安全登录域 + 拦截外部 App 跳转     │
│ · 支持 WebView 登录、清除登录、剪贴板导入/自动导出 cookies.txt│
└──────────────────────────────────────────────────────────┘
                 │
                 ▼
┌──────────────────────────────────────────────────────────┐
│ M2 方案 A：原生 Kotlin 极速解析（主力，<1s 冷启动）          │
│ · IG：桌面导航头 + xig_polaris_media 直提 + 登录后详情兜底  │
│ · XHS：originVideoKey 无水印原片 + stream + 图集/实况图     │
│ · KS：APOLLO_STATE / visionVideoDetail / 图集增强           │
│ · DY：iesdouyin 分享页主力 + 桌面 Cookie 详情增强           │
└──────────────────────────┬───────────────────────────────┘
                           │ A 失败 / 无直链视频 / 需 DASH 合流
                           ▼
┌──────────────────────────────────────────────────────────┐
│ M3 方案 B：youtubedl-android（yt-dlp + FFmpeg 自动兜底）   │
│ · 覆盖 IG / XHS / DY（KS 由 A 与 M4 负责）                  │
│ · 自动透传同 UA 与临时 Netscape cookies.txt（用完即删）     │
│ · 支持 1080p DASH 音画合并与元数据回填 + 应用内热更新        │
└──────────────────────────┬───────────────────────────────┘
                           │ 仍受限（强人机验证 / 私密 / 特殊流）
                           ▼
┌──────────────────────────────────────────────────────────┐
│ M4 浏览器媒体嗅探（MaterialBrowserScreen）                 │
│ · 被动监听 shouldInterceptRequest 捕获真实 CDN 媒体直链     │
│ · 页面 DOM 水合状态提取（破除桌面端 blob: 限制）            │
│ · 用户手动确认候选源后送入统一校验与入库管线                 │
└──────────────────────────────────────────────────────────┘
```

所有方案下载得到的媒体文件，**必须统一进入现有的 `verifyVideo` / `verifyImage`、SHA-256 校验、缩略图生成与 `MaterialDownloads.publish()` 原子入库管线**，不绕过任何完整性与安全校验。

---

## 3. 模块详细需求

### 3.1 M1：统一桌面登录与 Cookie 管理（参考 YTDLnis + CatchSnap）

1. **四处 UA 严格对齐**
   - 在 `PlatformSession` 中定义统一的桌面端 Chrome UA（如 `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36`）。
   - `MaterialLoginScreen`（电脑版）、`MaterialBrowserScreen`（电脑版）、`MaterialSourceParser`（桌面请求模式）及 `YtDlpFallbackEngine` 共用同一份 UA，消除“桌面 Cookie + 手机 UA”错配。

2. **WebView 兼容性与防拉起 App 增强**
   - 在登录页、浏览器识别页与主页探测页统一启用 `CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)`。
   - 放行各平台合法登录/验证子域（HTTPS-only）：
     - IG：`instagram.com`、`facebook.com`、`meta.com`
     - DY：`douyin.com`、`bytedance.com`
     - KS：`kuaishou.com`、`gifshow.com`
     - XHS：`xiaohongshu.com`
   - 拦截所有外部 App 唤起协议（`intent://`、`snssdk://`、`xhsdiscover://`、`kwai://`、`instagram://` 等），在状态栏明确提示“已阻止跳转外部 App，请继续在网页内登录”。
   - 桌面登录页给出简明提示：“电脑版默认扫码，可点击页面切换手机号/验证码或密码登录”。

3. **登录态准确识别与 Cookie 运维能力**
   - **修正小红书登录态判断**：小红书访客打开页面就会种下访客态 `web_session`；判断登录态时区分游客与真实登录（存在 `id_token`，或同时具备 `web_session` 且满足已登录凭据特征/非空 `a1`+`webId` 与用户显式登录标记，避免未登录误报）。
   - **平台账号弹窗升级**：在「平台账号」面板为每个平台提供状态展示、进入网页登录、「导入 Cookie」（支持粘贴 Netscape `cookies.txt` 或 `name=value;` 文本，严格过滤至该平台合法域名）和「清除登录」操作；同时提供「更新解析引擎（yt-dlp）」按钮。
   - **Netscape `cookies.txt` 导出器（`PlatformCookieCodec`）**：供方案 B 按需把 `CookieManager` 中的平台 Cookie 导出为私有缓存目录临时文件，任务结束立即删除，日志永不打印 Cookie 值。

---

### 3.2 M2：方案 A — 纯 Kotlin 四平台极速解析升级

1. **Instagram 公开页与登录态双通路**
   - 请求 IG 页面时自动附带桌面 Chrome UA、`Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8`、`Accept-Language: en-US,en;q=0.8`、`Sec-Fetch-Mode: navigate`。
   - 针对 `<script ... data-sjs>` 定向扫描并解析 `xig_polaris_media` -> `if_not_gated_logged_out`（及登录后可能出现的 `xdt_api__v1__media__shortcode__web_info`），**不受通用 40,000 节点上限截断**。
   - 提取 `video_versions`（渐进式完整 MP4）、`carousel_media`（多图/混合轮播）、`image_versions2`、作者昵称/用户名、文案与互动数据。
   - 当用户已登录 IG 时，兜底查询 `i.instagram.com/api/v1/media/{id}/info/` 允许携带登录态 Cookie 与 `X-IG-App-ID: 936619743392459`。

2. **小红书解析增强（参考 XHS-Downloader）**
   - 解析 `window.__INITIAL_STATE__` 时，优先提取 `video.consumer.originVideoKey`，拼装 `https://sns-video-bd.xhscdn.com/{originVideoKey}` 作为高优先级无水印原片候选（仅限已允许的 `xhscdn.com` 域名）。
   - 保留 `video.media.stream`（`h264` / `h265` / `av1`）及 `backupUrls` 作为多线路备选。
   - 增强图集与 LivePhoto 实况图兼容：识别 `imageList` 中的高清原图（`urlDefault` / `WB_DFT`）及携带实况视频流（`livePhoto` + `stream`）的页面项。

3. **快手解析增强（参考 KS-Downloader）**
   - 在 `APOLLO_STATE` / `INIT_STATE` 中增强识别 `visionVideoDetail`、`photo`、`photoH265Url`、`photoUrl`、`mainMvUrls`、`manifest.adaptationSet` 与图集 `atlas`，覆盖 `v.kuaishou.com` 短链与 `/short-video/`、`/f/`、`/fw/photo/`、`/fw/long-video/`。

4. **抖音解析保持与增强**
   - 保持免登录已验证稳定的 `iesdouyin.com/share/video/{id}/` 与 `/share/slides/{id}/` 主通路；当用户已登录抖音并触发详情补全时，统一携带桌面 UA 与导航头以匹配登录 Cookie。

---

### 3.3 M3：方案 B — 内置 `yt-dlp` 兜底引擎（参考 Seal / YTDLnis）

1. **依赖与打包策略**
   - 接入 Maven Central 正式组件：`io.github.junkfood02.youtubedl-android:library:0.18.1` 与 `io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1`。
   - 遵循工程既有 `abis` 过滤策略：模拟器测试打 `x86_64`（或双架构），真机交付打单架构 `arm64-v8a`，保持 `jniLibs.useLegacyPackaging = true` 压缩体积。
   - 引擎采用**后台懒加载初始化**，不影响 App 冷启动耗时。

2. **自动触发与协同规则**
   - 仅当方案 A 在 `MaterialTransferService` 中解析失败、未发现可用视频、或全部候选线路下载失败时自动触发方案 B。
   - 覆盖平台：`IG`、`XHS`、`DY`（快手不在 `yt-dlp` 支持列表内，直接跳过 B 进入明确提示或浏览器识别）。
   - 遇到断网（`UnknownHostException`）、存储空间不足、明确“仅水印版本”或“作品已存在”时不触发 B。
   - 调用参数：
     - 对齐桌面 UA（`--user-agent`）与 `Referer`
     - 若平台存在 Cookie，导出临时 Netscape `cookies.txt` 并传入 `--cookies`，`finally` 中彻底删除
     - 格式选择 `bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best`，通过内置 FFmpeg 合并为标准 MP4，输出至 `DownloadFiles.stage/video.mp4`
     - 同步写入 info JSON 回填标题、作者、点赞、评论与封面地址
   - 产物进入同一套 `verifyVideo()` + SHA-256 + 缩略图 + `downloads.publish()` 流程，任务日志中记录 `[ytdlp.start]` / `[ytdlp.done]` / `[ytdlp.error]` 便于排查。

3. **引擎在线热更新**
   - 在「平台账号」弹窗提供「更新解析引擎」按钮，后台调用 `YoutubeDL.getInstance().updateYoutubeDL(context, STABLE)` 并反馈更新状态（已是最新 / 已更新 / 失败原因）。

---

### 3.4 M4：浏览器媒体嗅探升级（参考 sleeve）

1. **三路融合识别（解决桌面端 `blob:` 死穴）**
   - **通路 1（被动网络嗅探）**：在 `MaterialBrowserScreen` 的 `WebViewClient.shouldInterceptRequest`（后台线程）中被动记录当前作品页发出的合法媒体请求（严格校验 `MaterialSite.permitted(url, site.mediaDomains)` 与 `!isWatermarked(url)`，过滤纯图片/脚本/样式与极短分片），不拦截或篡改网页正常加载。
   - **通路 2（DOM 水合状态提取）**：用户点击「识别当前视频」且 `video.currentSrc` 为 `blob:` 时，JS 尝试从当前已登录 DOM 的 `<script data-sjs>`（`xig_polaris_media`）、`window.__INITIAL_STATE__`、`window.__APOLLO_STATE__` 提取与当前 `workId` 匹配的视频直链。
   - **通路 3（直连 `<video>` 兜底）**：当 `video.currentSrc` 本身即为合法 `https://` 地址时，继续沿用直读逻辑。
2. **安全确认交互**
   - 点击「识别当前视频」后弹出确认对话框，显示平台、识别来源（页面数据 / 网络嗅探 / 播放器直链）与清晰度信息，用户确认后送入 `MaterialTransferService` 校验入库。

---

## 4. 验证与验收矩阵

每个模块均需完成**单元测试 + 模拟器实测**，并保留日志与截图证据：

| 验收项 | 验证方式 | 通过标准 |
| --- | --- | --- |
| M1 登录与 Cookie | 单元测试 + 模拟器实拍 | 桌面 UA 四处一致；第三方 Cookie 开启；外部 App 跳转拦截生效；导入/导出 Netscape `cookies.txt` 与清除登录无误；小红书未登录不误报 |
| M2 方案 A（IG） | 单元测试 + 模拟器真实链接实测 | 粘贴 `DhhibISSGAL` 链接免登录直接通过方案 A 下载原片入库并可解码播放 |
| M2 方案 A（XHS/KS/DY） | 单元测试 + 模拟器校验 | XHS 优先提取 `originVideoKey` 无水印直链与实况图；KS 提取 `visionVideoDetail`/图集；DY 分享页回归全部通过 |
| M3 方案 B（`yt-dlp`） | 单元测试 + 模拟器实测 | 方案 A 失败或强制走兜底时，自动拉起 `youtubedl-android` 完成真实 Ins 链接下载、FFmpeg 合并、校验并入库；引擎版本可读取 |
| M4 浏览器嗅探 | 单元测试 + 模拟器实测 | `blob:` 场景下可通过 DOM 水合状态或 `shouldInterceptRequest` 捕获合法视频候选并拉起确认弹窗 |
| 回归与真机包 | 全量单测 + `arm64-v8a` APK 构建 | 全部 JUnit 单测 100% 通过；模拟器安装运行无崩溃；输出真机可用的 `BK-CUT-arm64.apk` |
