# PRD 对抗性技术评审报告（Reviewer #1：Part A 深度审计 + Part B 桌面端/CI 交叉核查）

- **评审对象**：`docs/prd/bk-cut-desktop-and-lan-20270101/PRD.md`（v1.0 初稿）
- **评审日期**：2027-01-01
- **评审视角**：Windows 桌面下载引擎（`download.rs` / `material_browser.rs` / `concat-media` / Tier-3 `yt-dlp`）、CI/ISA/法务基线，以及 Part B 桌面侧启动与文件边界
- **总体裁决**：**Blockers Found（存在 9 项 P0 硬阻塞缺陷，修订闭环后方可进入编码）**

---

## 一、P0 必须修改（会导致实现受阻、崩溃、安全或架构违约）

### P0-1：`ureq 2.12` 未开启 `socks-proxy` 且不支持 `socks5h://`，WinINET `ProxyServer` 多协议/无 scheme/PAC 格式未定义
- **PRD 章节**：`2.2(1) Windows 代理统一解析`
- **代码证据**：
  - `src/crates/concat/Cargo.toml:97`：`ureq = { version = "2.12", default-features = false, features = ["tls"] }`，未启用 `socks-proxy`。
  - `ureq 2.12`：`connect_socks()` 在未启用 `socks-proxy` 时直接返回 `Err("SOCKS feature disabled.")`；且 `Proxy::new` 不识别 `socks5h://`（返回 `InvalidProxyUrl`）。
  - `src/crates/concat/Cargo.toml:153-161`：`windows` crate 未启用 `Win32_Networking_WinHttp`、`Win32_NetworkManagement_IpHelper`、`Win32_System_Registry`。
  - `src/crates/concat/src/panes/bkcut_workbench/download.rs:2298`：现有单测显式断言 `socks5://localhost:1234` 被拒绝。
- **问题影响**：直接传 `socks5://` 或 `socks5h://` 运行期必败；Windows `ProxyServer` 常见裸 `host:port`、分协议 `http=...;https=...;socks=...` 与 `AutoConfigURL`（PAC），且 `ProxyOverride` 为分号 `;` 分隔并含 `<local>`，PRD 未定义规范与本地回环限制。
- **修订建议**：
  - `Cargo.toml` 为 `ureq` 启用 `socks-proxy`，并在 `windows` crate 补齐 `Win32_Networking_WinHttp` 与 `Win32_NetworkManagement_IpHelper`。
  - 明确 `ProxyServer` 解析规范：支持裸 `host:port`（默认 `http://`）、分协议列表（优先 `https=`，其次 `socks=`，再其次默认项）；`socks5h://` 规范化为 `socks5://`；解析 `ProxyOverride` 的 `;` 与 `<local>`；遇到 `AutoConfigURL` 时调用 `WinHttpGetProxyForUrl`（限时）解析或显式降级。
  - 默认仅放行回环代理（`127.0.0.1` / `localhost` / `::1`），同步更新 `download.rs:2298` 单测。

### P0-2：修改 `download.rs:1872`（`public_link`）保留 `xsec_token` 会击穿 CSV、`.bkmat` 与 Part B 同步的脱敏红线
- **PRD 章节**：`2.2(2) 小红书（XHS）` 对照 `3.1 红线 4`、`3.4(2)`
- **代码证据**：
  - `src/crates/concat/src/panes/bkcut_workbench.rs:1779, 1938-1949, 2241-2243`：当前已在内存 `st.downloads.links` 保留原始链接，丢失原因是未持久化且 `save()`（`:2565`）每次用 `download::public_link()` 覆盖 `fields["url"]`。
  - `download::public_link()`（`download.rs:1865-1879`）被 `encode_worktable_csv`（`bkcut_workbench.rs:1117`）、`catalog/portable.rs:42`（`safe_meta()`）与 `set_download` 全局复用。
- **问题影响**：若改动 `public_link()` 保留 `xsec_token`，CSV、`.bkmat` 和 Part B `/v2/sync/changes` 都会泄漏带签名查询串，并污染 `workbench.json`。
- **修订建议**：保持 `download::public_link()` 100% 剥离全部 query/fragment；新增独立 `download::internal_fetch_link(site, raw)` 仅对 XHS 白名单保留经字符集/长度校验的 `xsec_token`/`xsec_source`，存入纯本地、不同步的短效缓存（内存 `st.downloads.links` + 带 TTL 的本地侧车文件 `{dirs.data}/bkcut-workbench/index/local-fetch-links.json`，下载完成或清理后立即移除），并明确 `material_browser::Selection` 透传 `(note_id, xsec_token)` 到该本地缓存。

### P0-3：XHS `originVideoKey` 无水印路由遇 401/403 降级在现行 `fetch_part` 控制流下根本不会触发，反而触发熔断
- **PRD 章节**：`2.2(2) 小红书（XHS）`
- **代码证据**：
  - `download.rs:368-380`：403 返回 `Restricted`/`Gate`，401 返回 `Gate`。
  - `download.rs:1794-1803`：`fetch_part()` 仅对 `Err(Unavailable | Invalid)` 尝试下一条路由，遇到 `Restricted`/`Gate` 直接终止，并在 `bkcut_workbench.rs:2188` 熔断整个 XHS 批次。
  - `download.rs:456-468, 770`：无分辨率信息的 `originVideoKey` 路由默认 `Quality(0, 0)`，排序后反而垫底。
- **修订建议**：为 `Route` 增加显式标记（如 `synthetic_origin: bool`），在 `Part::sort` 中排在首位，并在 `fetch_part()` 中仅对 `synthetic_origin == true` 的路由将 401/403/404 降级为 `Unavailable` 继续回退 `video.media.stream`，绝不触发 `Gate` 熔断；同时对 `originVideoKey` 做非空、去前导 `/` 与严格字符集校验。

### P0-4：同一 `session-{site}` 的交互窗口与后台 `Mode::Resolve` 并发使用 WebView2 `UserDataFolder` 存在必发锁冲突与清除登录态失败
- **PRD 章节**：`2.3(1)`、`2.3(2)`、`2.4(3)`
- **代码证据**：
  - `material_browser.rs:403-440`：每次 `run()` 独立起新 STA 线程创建 Environment。
  - `embedded/windows.rs:386-387`：使用 `SetExclusiveUserDataFolderAccess(true)`。
- **问题影响**：交互窗口占用 `session-IG` 时，后台 `Mode::Resolve` 或 Tier-3 导出 Cookie 再起第二个 STA 线程必撞 `0x800700AA`/`0x8007139F`；另起新目录则丢失登录态。退出清除登录态若 `Close()` 后立即删目录，因 `msedgewebview2.exe` 异步退出必然报 `ERROR_SHARING_VIOLATION`。
- **修订建议**：改为**单站点单 STA Host 架构**——每个站点至多一个常驻/按需的 STA 线程独占 `session-{site}` 并持有唯一 `ICoreWebView2Environment`，交互窗口、后台 `Mode::Resolve` 与 `CookieManager` 导出均复用同一 STA 与同一 `Environment`；退出清除登录态时先取消在途任务 → 关闭全部 Controller 并释放 Environment → 通过 `ICoreWebView2Environment5::add_BrowserProcessExited` 等待子进程彻底退出（超时 5s）→ 再删除目录。

### P0-5：`WebResourceResponseReceived` 捕获缺少导航代际绑定、SPA 软路由（`HistoryChanged`）清理与 `IStream` 安全上限，会导致跨作品串源
- **PRD 章节**：`2.3(3)`
- **代码证据**：`material_browser.rs:534-563` 仅监听 `NavigationStarting`，且 `work.borrow_mut().get_or_insert(id)` 只写一次不随后续切页更新。
- **问题影响**：DY/XHS/IG 大量使用 SPA `history.pushState` 切页，不触发 `NavigationStarting`，会导致旧视频渐进 CDN 地址串源及 `bound` 锁死；`GetContent()` 异步回调无导航代际号会污染新页面，且渐进视频普遍为 HTTP `206 Partial Content`。
- **修订建议**：同时监听 `NavigationStarting` 与 `SourceChanged`/`HistoryChanged`，每次主文档 URL 变化递增 `nav_gen`、重算当前 `bound` 并清空 Layer B 缓存；`GetContent()` 回调必须核验 `captured_gen == current_gen`，且按 64 KiB 分块读取 `IStream`、累计超 4 MiB 立即丢弃；Layer B 放行 `200` 与 `206`（解析 `Content-Range` 总长，剔除带 `bytestart=`/`byteend=` 的 DASH 分片与纯音频），对 `GetContent()` 错误静默忽略。

### P0-6：硬编码 `%LOCALAPPDATA%\app.concat.editor\...` 违反仓库生产身份与隔离测试目录契约
- **PRD 章节**：`2.3(1)`、`2.4(1)`、`2.4(3)`
- **代码证据**：`src/crates/concat-host/src/dirs.rs:40-49, 204-205, 270-292` 与 `build.rs:8-15`（生产构建为 `com.beyondchenlin.bkcut`，隔离测试走 `$BK_CUT_SYNC_TEST_ROOT`，便携版走 exe 同级目录）。
- **修订建议**：PRD 中所有路径统一由 `concat_host::AppDirs::locate()?.data`（即 `{dirs.data}`）派生，禁止硬编码 `%LOCALAPPDATA%\app.concat.editor`。

### P0-7：`concat_media::audio::mux()` 直接用于 IG/KS/DY DASH 合流存在 4 项硬缺陷
- **PRD 章节**：`2.3(4)`
- **代码证据**：`src/crates/concat-media/src/audio.rs:1499-1611`（无音频流必报 `NoAudioStream`、固定对非 ProRes 注入 `movflags=+faststart`、未归一化非零起始 PTS/DTS）；`download.rs:1412-1418`（仅允许 `ftyp`/EBML）；`download.rs:1581-1593`（`Batch::drop` 不清理 DASH 中间文件）。
- **修订建议**：明确 MPD 选流优先级 **`avc1` (H.264) + `mp4a` (AAC)** > `av01`/`hev1` + `mp4a` > 兜底 `vp09 + opus`（输出 `.webm` 且不设 `movflags`）；无音轨时跳过 `mux()` 直接校验视频入库；新增 `mux_dash` 处理起始 DTS/PTS 归一化与 `codec_tag` 清理；扩展 `Batch::drop` 清理 `.pending-<ticket>/` 下所有中间分片文件。

### P0-8：Tier-3 嵌入式 Python + 纯 Python `yt-dlp` 存在 SOCKS5 不可用、打包 `ffmpeg.exe` 击穿 `isa-scan.sh`、及运行期下载缺失验签信任根三大阻断
- **PRD 章节**：`2.4(1)-(2)`
- **代码证据**：`scripts/ci/isa-scan.sh:74, 82, 137` 与 `scripts/ci/isa-allow.txt:13-20`（不含 `ffmpeg.exe`）；`THIRD_PARTY_NOTICES.md:7-8`（声明不派生 `ffmpeg` 进程）；`SECURITY.md:39-40`（禁止无防篡改校验的运行期下载）。
- **修订建议**：
  - 坚决**不打包 `ffmpeg.exe`**；Tier-3 优先选单流（`-S "vcodec:h264,acodec:aac,ext:mp4"`），若确需音画分离则分别下载交由进程内 `concat_media::audio::mux_dash()` 合流。
  - 在 `tools/yt-dlp/` 中随 zipapp 一并打包纯 Python `PySocks`（无原生 `.pyd`），打通 SOCKS5 代理透传。
  - 嵌入式 CPython 的确切版本 + SHA-256 硬编码在客户端，解压后追加 Windows `WinVerifyTrust` 校验 PSF Authenticode 签名；`yt-dlp` 热更新清单采用客户端内置 Ed25519 公钥验签 + 原子替换；同步更新 `THIRD_PARTY_NOTICES.md`。

### P0-9：Part B 桌面端命名管道存在启动时序倒挂、多实例争抢与 `sync-stage` 跨卷风险
- **PRD 章节**：`3.1`、`3.3 阶段 B1`
- **代码证据**：`src/crates/concat/src/lib.rs:212-216, 228-249`（`phone_service(false)` 早于 `bkcut_workbench::wire()` 拉起且未校验 `index.lock`）；`Program.cs:18, 25`（`args[2]` 为 `dirs.config`，`args[3]` 为 `dirs.data`）。
- **修订建议**：将 `phone_service(false)` 自动拉起后移到 `bkcut_workbench::wire()` 成功获取 `storage::writer(&dirs.data)` 并监听命名管道（`FILE_FLAG_FIRST_PIPE_INSTANCE`）之后；副窗口不得建管道或注入令牌；管道服务端须支持 `BKCut.Phone.exe` 开关重连；`sync-stage` 明确建在 `{dirs.data}\bkcut-workbench\sync-stage\` 确保与 `materials/` 同卷。

---

## 二、P1 强烈建议补充（边界漏洞、体验或协议缺口）

- **P1-1**：`material-page.js` 放行 `blob:` 后与 `download.rs:1902-1914`（`data["declared"] == src`）死锁，且未处理 `controlsList="nodownload"`。建议 `blob:` 时放宽字面相等，改由主文档 `work_id` 与 Layer A/B 绑定校验，并豁免 `nodownload`。
- **P1-2**：后台隐藏 WebView2 窗口须显式要求 `ctrl.SetIsVisible(true)` + `1280×800` 视口 + `ICoreWebView2_8::SetIsMuted(true)`，防止 Chromium 节流阻断请求或后台突然放声。
- **P1-3**：TUN Fake-IP 检测明确采用 `GetIpForwardTable2` 路由判定（勿匹配网卡名）；`agent()` 传入 `allow_fake_ip` 标志以覆盖 `delegated()` 302 边缘节点；同步更新 `download.rs:2596` 单测。
- **P1-4**：快手补齐需修 `download.rs:817` `"manifest": null` 吞 `videoResource`、`Part::gather` 补 `"json"`/`"hevc"`、核实 `/fw/long-video/` `forwarded` 语义，并将 `coverUrl` 归入元数据而非 `variants()`。
- **P1-5**：SSO 登录域补齐 KS `chenzhongtech.com` 与 XHS `rednote.com`；Netscape `cookies.txt` 序列化须将会话 Cookie `Expires == -1.0` 映射为 `0`；XHS 登录态勿硬编码 `030037` 前缀。
- **P1-6**：补全 Tier 1→2→3 降级决策矩阵（`429`/验证码直接熔断，未登录不进 Tier-3）、下载任务取消令牌 + Windows Job Object `KILL_ON_JOB_CLOSE` + 超时强杀、首次自动安装 Tier-3 工具的 UX 与代理复用，并将「平台账号与工具」管理 UI 落在主 Slint 工作台弹窗而非拥挤的 Win32 顶栏。
- **P1-7**：Part B 补 `sync.lease_renew { leaseId }` 心跳（每 20s 续期防大文件传输超 60s 过期）、`sync-meta.json` 中 `sha256` 懒加载索引策略、扩展 `owned()` 覆盖受管子目录与祖先 Reparse Point 校验，以及 `Program.cs` 设备权限 UI 与旧 `grants/*.json` 缺省 `false` 兼容。

---

## 三、P2 细节优化

1. **跨平台条件编译**：明确所有 Windows 专属 API（WinHTTP/IP Helper/WebView2/DACL/Named Pipe）需包裹 `#[cfg(target_os = "windows")]` 并提供非 Windows 桩实现，保住 macOS/Linux CI。
2. **验收门禁可重复性**：A-4 补充离线 MPD + fMP4 合流固定夹具单测；A-5 注明本地/PR 独立执行 `isa-scan.sh` 与 `smoke-windows.ps1`。
3. **`studyDraft` 20,000 字符上限口径**：与 `catalog/portable.rs:104` 对齐按 UTF-16 code units 计数，并明确冲突副本不塞进 `MaterialRecord`（防触犯 `deny_unknown_fields`）。
4. **图片上限注释区分**：`3.4(1)` 明确注释 `maxImageBytes: 48 MiB`（图集原图）与 `3.4(3)` `10 MiB`（封面/头像）。
5. **Tier-3 参数微调**：补 `--no-exec --socket-timeout 20 --retries 2 --no-part`，并核验 `.env_clear()` 后保留 `SYSTEMROOT`/`WINDIR`/`TEMP`/`TMP`/`LOCALAPPDATA` 满足嵌入式 Python 初始化。
