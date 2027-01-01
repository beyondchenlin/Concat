# 独立代码评审报告 #1（Part A Windows 桌面下载、WebView2、DASH、Tier-3 与跨平台构建）

- **评审对象**：`D:\BK-CAT`（`dev` 分支工作区未提交代码）对照 `docs/prd/bk-cut-desktop-and-lan-20270101/PRD.md`（v1.2）
- **评审日期**：2027-01-01
- **总体裁决**：**Blockers Found（存在 3 个 P0 阻断缺陷与 7 个 P1 高危问题，修复后方可合并）**

---

## 一、P0 必须修复（崩溃 / 安全 / 架构违约 / 功能失效 / CI 必挂）

### P0-1：非 Windows CI（Ubuntu `clippy -p concat --lib --profile test -- -D warnings`）必然因 `dead_code` 失败
- **位置与证据**：`.github/workflows/ci.yml:188` 在 `ubuntu-24.04` 对 `concat` 执行 `-D warnings`，以下仅在 `#[cfg(target_os = "windows")]` 分支使用的符号缺少条件编译或 `allow(dead_code)`：
  - `src/crates/concat/src/lib.rs:217`：`fn phone_binary()` 仅被 Windows 专属 `phone_service()`（`lib.rs:229`）调用。
  - `src/crates/concat/src/panes/bkcut_workbench/download.rs:39, 51`：`Failure::Runtime` 与 `Failure::Tools` 仅在 Windows 模块中构造。
  - `src/crates/concat/src/panes/bkcut_workbench/storage.rs:155`：`pub(super) fn cache_index()` 仅在 Windows 专属 `bridge.rs:487` 调用。
  - `src/crates/concat/src/panes/bkcut_workbench/bridge.rs:13`：`const FRAME: u64 = 8 << 20;` 仅在 Windows 专属 `bridge/pipe.rs` 使用。
  - 非测试的 macOS/Linux 构建（`ci.yml:413` `cargo check -p concat --bins`）中，`download::capture::*` 与 `download::{browser_source, captured_source}` 也会产生大量 `dead_code` 警告。
- **修复建议**：为 `phone_binary`、`storage::cache_index`、`bridge::FRAME` 加 `#[cfg(target_os = "windows")]`；对 `Failure::{Runtime, Tools}` 及 `capture` / `captured_source` 加 `#[cfg_attr(not(target_os = "windows"), allow(dead_code))]` 或条件编译。

### P0-2：Tier-3 `yt-dlp` 音画分离同扩展名输出文件名碰撞，静默产出无声视频
- **位置与证据**：`src/crates/concat/src/panes/bkcut_workbench/download/tier3.rs:217, 244-250, 289-297`。
  - 第 1 步选中 `fmt_v+fmt_a` 后，第 2 步以逗号拼接 `-f "fmt_v[protocol=https],fmt_a[protocol=https]"` 下载两轨，但 `-o` 模板为 `%(autonumber)03d.%(ext)s`（`autonumber` 恒为 `001`，不随逗号格式递增）。
  - 一旦视频轨与音频轨同扩展名（如 IG DASH 均为 `.mp4` 或 `vp09+opus` 均为 `.webm`），两轨均映射为 `001.mp4` / `001.webm`，第二轨被判定“already downloaded”跳过并返回退出码 `0`。随后 `tier3.rs:289-297` 看到 `audio = None` 跳过 `mux_dash()`，**静默入库无声视频**。
- **修复建议**：将 `-o` 改为 `%(autonumber)03d-%(format_id)s.%(ext)s`（`format_id` 已在 `tier3.rs:238` 通过严格白名单校验）；当 `formats.contains('+')` 时强制要求 `audio.is_some()`，缺失则返回 `Err(Invalid)`。

### P0-3：Tier-3 移除 `--proto https` 后存在 SSRF / `generic` 提取器暴露，且 SOCKS5 远端 DNS 与 TUN Fake-IP 下载工具双双失效
- **位置与证据**：
  - **SSRF / 提取器暴露**（`tier3.rs:94-119, 224-250`）：`[protocol=https]` 仅筛格式列表，`yt-dlp` 仍开启全量提取器（含 `generic`）且 Python `urllib` 自动跟随 30x 重定向（含 HTTPS→HTTP 降级及跳向 `127.0.0.1:17421` `BKCut.Phone.exe` / RFC1918 私网），不受 `allowed()`/`routable()` 约束且携带 `--cookies`。
  - **SOCKS5 本地 DNS 泄露**（`tier3.rs:188-190`）：`network.rs:59` 规范化为 `"socks5"`，但 `tier3.rs:189` 直接给 `yt-dlp` 传 `socks5://`（`PySocks` `rdns=False` 走本地 DNS），大陆经本地 SOCKS5 访问 IG 会被 DNS 污染击穿；必须传 `socks5h://`。
  - **TUN Fake-IP 无法安装 Tier-3 工具**（`tools.rs:69`）：`tools::fetch()` 已做官方域名白名单校验，但传 `network::agent(&url, false)`，导致 Clash/sing-box TUN Fake-IP（`198.18.x.x`）用户下载 Python/PySocks/yt-dlp 必被 `routable()` 拒绝。
- **修复建议**：
  1. `tier3.rs` 按站点锁定 `--ies`（严禁 `generic`），优先改为 Step 1 仅导出 `%(url)s`/`%(requested_formats)j` 后由 Rust 校验 `download::allowed()` 再交 Tier-1 `ureq`/`dash::fetch` 拉取（或至少锁定单站 extractor 并校验导出 URL 域名）。
  2. `tier3.rs:189` 在 `p.scheme == "socks5"` 时输出 `socks5h://`。
  3. `tools.rs:69` 改为 `network::agent(&url, true)`。

---

## 二、P1 强烈建议修复（边界 Bug / 资源泄漏 / PRD 偏差）

1. **P1-1（`.ephemeral-cookies` 残留一次即永久锁死 Tier-3）**：`tier3.rs:65-71`、`win_guard.rs:101-103` `CreateDirectoryW` 遇前次杀软短暂占用残留目录会返 `ERROR_ALREADY_EXISTS` → `Err(Storage)` 直到重启。建议对已存在目录校验 `plain(&dir)` 并重设独占 DACL，或每次建独立子目录并在 `cleanup()` 递归清扫。
2. **P1-2（清除登录态 5 秒超时后重试永久死锁）**：`material_browser/host.rs:225-242` 超时丢弃 `event_source` 后 `self.exit` 永不变 `true`，后续重试每次白等 5 秒失败。建议超时将 `event_source` 放回 `self.session`，或在 `event_source.is_none()` 时直接尝试 `remove_dir_all`。
3. **P1-3（带密码框登录墙误判为 `Gate` 而非 `Login`）**：`material-page.js:13,19` 把 `input[type=password]` 与验证码 iframe 合并为 `visible-dialog`，且 `read_post()`（`material_browser.rs:298-304`）未调 `download::work(site, &url)` 识别 `/accounts/login` 重定向，导致未登录不返 `Failure::Login`（连带影响远程入队 `gate_login_required` 判断）。
4. **P1-4（交互窗开启期后台 `Resolve` 吞按钮点击并冻缩放最多 16 秒）**：`material_browser.rs:274-283, 855` 与 `host.rs:163-175` 中 `read_post()` 的 `PeekMessageW` 吞掉 `ACTION`（`WM_APP + 30`）与 `WM_TIMER(73)` 且阻塞 `SetBounds`。建议统一消息泵或非阻塞驱动 `Resolve`。
5. **P1-5（`blob:` 保存正在播放的视频时丢弃已解析的 SSR HTML 路由）**：`download.rs:2197-2209` 丢弃了 `parse_work_page()` 的 `Ok(parts)`，导致无额外 Layer A XHR 且 MSE 走分片的页面误报 `Unavailable`。建议改为 `captured().or(html_parts)`。
6. **P1-6（PAC 并发 `try_lock` 静默降级直连 & 手动 `ProxyOverride` 误拦 PAC）**：`download/network.rs:114-115, 178-183` 应将手动 `bypassed()` 移入 `if config.is_empty()` 分支，并为 PAC 增短时缓存避免并发静默直连。
7. **P1-7（Tier-3 缺弹窗 UI 入口、`run-*` 异常残留未清扫）**：`bkcut-workbench.slint:1547-1583` 弹窗标题含「下载工具」但缺少工具状态与手动安装/重试按钮；`tools.rs:203-207` 的 `tools/yt-dlp/run-*` 应在持 `index.lock` 的 `tier3::cleanup()` 中同步清扫。

---

## 三、P2 细节优化

1. `download/network.rs:214`（`tun()`）：`if n > 15` 误筛 Clash/Mihomo 默认 `198.18.0.0/16` 路由，建议放行 `n > 15 && (ip & 0xfffe_0000) == 0xc612_0000`。
2. `download.rs:869-877`：XHS `originVideoKey` 的 `.find_map(|v| v.as_str())` 遇 `""` 会提前截断，应过滤空串。
3. `bkcut_workbench.rs:4001`：`ks_cover()` 写入 `"coverUrl"`，但 `WORKTABLE_KEYS` 与全局消费 `"cover"`。
4. `download/dash.rs:14-26`：音轨仅声明 `mimeType: "audio/mp4"` 而省 `codecs` 时会误弃整份视频清单。
5. `material_browser/host.rs:212-214`：`Command::Resolve` 应在 `self.folder(false).exists()` 为真时才启动已登录账号环境，避免无会话目录时多拉一次 `msedgewebview2.exe`。

---

## 四、已验证通过项（Verified Clean）

- `Cargo.toml` 依赖特性与 `THIRD_PARTY_NOTICES.md` 声明完整，零 `ffmpeg.exe` / PyInstaller 违规。
- XHS `xsec_token` 双轨隔离（`public_link()` / `workbench.json` / CSV / `.bkmat` / `/v2/sync/changes` / 诊断日志全脱敏；`fetch_links.rs` 24h TTL 与完成即删）。
- XHS `originVideoKey` 严格字符集校验 + `synthetic_origin` 置顶受控降级不触 `Gate`；KS `manifest: null`、`/fw/long-video/`、`json`/`hevc`、H.264 优先准确。
- `network.rs` 回环代理限制、私网 SSRF 拦截、302 `delegated()` 单跳限制及本地 TCP SOCKS5 / PAC 实测均真实有效。
- WebView2 单 STA 隔离、隐藏窗 `SetIsVisible(true)` + `1280×800` + `SetIsMuted(true)`、`WEBVIEW2_*` 收窄 5 键、`SourceChanged`/`HistoryChanged`/`nav_gen`/动态 `bound`/64 KiB–4 MiB `IStream`/HTTP 206 捕获均合规。
- `concat_media::audio::mux_dash()` 选流优先级、静音跳过、非零 PTS/DTS 归零、无 FFmpeg 资源泄漏、`Batch::drop` 清理完整。
- `win_guard.rs` `CREATE_SUSPENDED` + `KILL_ON_JOB_CLOSE`、`WinVerifyTrust`、Ed25519 验签（无旁路）、`page_allowed` Cookie 过滤与 `index.lock` 后启动清扫均严谨。
