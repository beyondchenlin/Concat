# 独立代码评审报告 #2（Part B 局域网同步、并发与安全 + Part A 跨边界安全）

- **评审对象**：`D:\BK-CAT`（`dev` 分支工作区未提交代码）对照 `docs/prd/bk-cut-desktop-and-lan-20270101/PRD.md`（v1.2）
- **评审日期**：2027-01-01
- **总体裁决**：**Blockers Found（存在 4 个 P0 阻断缺陷与 6 个 P1 高危问题，修复后方可放行）**

单写者锁序、命名管道权限加固、双级取消、Android 全局锁序与 `xsec_token`/Cookie 隔离等安全地基实现扎实，但在**跨端数据完整性、管道队头阻塞、被引用素材软删批处理及预览批拉容错**上存在 4 个必须立即修复的 P0 缺陷。

---

## 一、P0 必须修复（数据损坏 / 死锁 / 协议失效）

### P0-1：同步公开字段覆写本机 `bytes`，导致双端独立下载的合法原片被误判为「文件缺失/损坏」
- **位置**：
  - `src/crates/concat/src/panes/bkcut_workbench/sync_meta.rs:98-109`
  - `src/crates/concat/src/panes/bkcut_workbench/bridge/apply.rs:251-268`
  - `src/crates/concat/src/panes/bkcut_workbench.rs:1813-1818`
  - `android-native/app/src/main/java/app/concat/editor/material/MaterialSync.kt:23-31, 135-138, 187`
  - `android-native/app/src/main/java/app/concat/editor/material/MaterialStore.kt:126-127`
- **代码证据**：`bytes` 属于 40 列 `WORKTABLE_KEYS`，未被 `sync_meta::clean()` 和 `syncPublic()` 过滤。合并 `public` 字段时，桌面 `bridge/apply.rs:265-267` 与安卓 `MaterialSync.kt:135-138` 均在 `publicRev` 更新时直接覆写 `bytes`。但双端强校验本机文件长度与 `bytes` 一致（桌面 `MaterialRecord::available()` `bkcut_workbench.rs:1816-1818`、安卓 `MaterialStore.reload()` `MaterialStore.kt:127` → `MaterialModels.kt:162`）。当电脑下载 1080p（12 MB）、手机独立下载 720p（5 MB）时，一次元数据同步会把另一端合法原片瞬间打成 `available() == false` / `isMissingOriginal == true`。对比 `MaterialStore.kt:316` 的 `protectedItemKeys` 保护了 `bytes`/`duration`/`width`/`height`，但同步路径遗漏。
- **修复建议**：本机已有完整原片时（桌面 `row.available()`、安卓 `existing?.downloaded == true`），合并远端 `public` 字段必须跳过本地媒体技术属性（至少保护 `bytes`、`width`、`height`、`duration`、`bitrate`、`fps`、`mime`、`pageCount`、`imageCount`、`time`、`elapsed`），仅在替换本机原片文件时更新。

### P0-2：单实例同步管道 + C# 单锁在热路径执行 512 MiB 全盘哈希/解码，造成队头阻塞、`lease_renew` 超时断流与全设备租约清空
- **位置**：
  - `src/crates/concat/src/panes/bkcut_workbench/bridge/pipe.rs:18, 30-59, 72-74`
  - `src/crates/concat/src/panes/bkcut_workbench/bridge/apply.rs:56-68, 96-97, 466`
  - `src/crates/concat/src/panes/bkcut_workbench/bridge/projects.rs:106`
  - `src/phone/Bridge.cs:18, 31-59`
  - `src/phone/Sync.cs:120-124`
- **代码证据**：`pipe.rs:18` 仅创建 1 个同步管道实例且 `serve()` 单线程串行；`Bridge.cs:18` 用单一 `SemaphoreSlim(1,1)` 串行化全部 IPC。`sync.commit`（512 MiB 哈希 + FFmpeg 解码）、`project.manifest`（512 MiB 哈希）以及 `bridge/apply.rs:64`（`lookup()` 命中 `s.assets` 仍重复全文件 `hash_file()`）均在 `serve()` 同步耗时（超时 180s），而 `sync.lease_renew` 与 `sync.status` 超时仅 10s（`Bridge.cs:31`）。当一端提交大文件超 10s 时，另一端续约超时触发 `Sync.cs:124` `c.Abort()` 掐断在途下载、`RefreshStatus()` 超时将 `/v1/capabilities` 的 `materialSync` 置 `null`，且 `Bridge.cs:58` 重置连接会触发 `pipe.rs:72-74` `l.clear()` 清空所有设备租约。
- **修复建议**：
  1. `pipe.rs` 支持多实例并发或按请求异步/线程池分发，将快路径（`sync.status`/`sync.changes`/`sync.lease_*`）与重任务（`sync.commit`/`sync.apply`/`project.*`）拆分为独立连接通道（`Bridge.cs` 对应拆分连接池）；
  2. `bridge/apply.rs:56-64` 命中 `s.assets` 且 `stamp` 一致时直接复用已索引摘要，避免 `sync.apply` 重复全盘哈希。

### P0-3：桌面 `merge()` 对被引用素材返回 `Err("referenced")` 中止整批 `sync/push`，导致手机同步永久死锁（持续 409）且在 UI 线程扫盘
- **位置**：
  - `src/crates/concat/src/panes/bkcut_workbench/bridge/apply.rs:385-387, 492-505`
  - `android-native/app/src/main/java/app/concat/editor/material/MaterialSync.kt:253-305`
- **代码证据**：`merge()` 遇到桌面工程/BGM 引用中的素材收到远端 `trashed: true` 时返回 `Err("referenced")`，在 `push()` 循环中通过 `?` 中止整批 `ops` 返回 HTTP 409。手机端 `MaterialSync.kt` 未按条处理 409，导致此后每次同步都在该条目上永久卡死。此外，`catalog::can_trash()` 在 Slint UI 线程中扫盘检查工程引用，易引发 UI 卡顿和超时。
- **修复建议**：将「被引用拒绝软删」改为**单条合并结果**（桌面保持 `trash = false` 并升 `lifecycle_rev` 且回执返回 `rejectedKeys` 提示，不中止整批）；`can_trash()` 磁盘扫描移出 UI 线程前置执行。

### P0-4：`POST /v2/sync/previews/batch` 任意单张封面缺失会返回 404 或中途 `c.Abort()`，永久阻断全库元数据同步
- **位置**：
  - `src/phone/Sync.cs:60, 88-93, 115-166`
  - `android-native/app/src/main/java/app/concat/editor/material/MaterialSyncClient.kt:163-177`
  - `android-native/app/src/main/java/app/concat/editor/material/MaterialSync.kt:66-90`
  - `src/crates/concat/src/panes/bkcut_workbench/bridge.rs:253-256`
- **代码证据**：`MaterialSync.apply()` 在落库每页元数据前强制按 64 张一批拉预览；桌面 64 张中任意 1 张缺失导致 `sync.lease_acquire` 返回 `Err("missing")` 时，`Sync.cs` 首张报 404、后续张因 `HasStarted == true` 触发 `Sync.cs:60` `c.Abort()` 截断流，导致整页 `pull()` 永久失败，直至桌面下次重建快照。
- **修复建议**：预览批拉帧协议对缺失 `sha256` 写 `len = 0` 空帧 `[u32(0)][64-hex sha]`，`Sync.cs` 捕获 `BridgeError("missing")` 写空帧继续流式输出；Android 遇 `size == 0` 跳过该预览，绝不阻断元数据落库。

---

## 二、P1 强烈建议修复（并发 / 边界 Bug / PRD 偏差）

1. **P1-1（冷启动 `materialSync: null` 与游标滞后一拍）**：`bridge.rs:356-365, 448, 493` 与 `Sync.cs:17-33` 首次 `sync.status` 返 `busy` 使 `status = null`，且异步 `RefreshStatus()` 令 `/v1/capabilities` 总是晚一轮心跳。建议 `bridge::start()` 用 `Meta::load()` 填充初始轻量快照，且 `Capabilities()` 短超时（如 300ms）等待首次/刷新状态并在 `sync/push` 成功后刷新 `cursor`。
2. **P1-2（缺失 `baseLabel` 致手机删标签被还原）**：`bridge/apply.rs:187-193, 270-290` 与 `MaterialSync.kt:262-279` 未随 `op` 发送拉取基线 `baseLabel`/`baseOrigins`，导致手机删除桌面已有标签推回后被并集还原。建议 `op` 携带 `baseLabel`/`baseOrigins` 参与三方集合差集。
3. **P1-3（软删条件误伤同批编辑/新建后移入回收站）**：`bridge/apply.rs:380-391` 用 `!changed` 把本 `op` 自身字段变动当成了冲突，导致手机编辑+移入回收站一并推送被桌面复活。应仅以桌面晚于发送方基线的变动（`old.change_seq > rev || old.lifecycle_rev > life`）判定。
4. **P1-4（大文件推后补拉 2.5s 与 `waitForDownload` 1s 易误失败/漏拉）**：`MaterialSync.kt:258-260`、`MaterialSyncService.kt:70`、`bridge.rs:95, 476-491` 转正大文件未写入 `meta.content` 引发二次全盘哈希，而客户端仅等 2.5s/1s。建议转正时预填 `meta.content`，客户端退避轮询放宽至 15–30s 并确认目标 `pages[]` 非空再完工。
5. **P1-5（`catalog::owned()` 漏含 `bkcut-workbench/bgm`）**：`catalog.rs:415-427` 与 `bridge/projects.rs:77-94` 导致含桌面快剪 BGM 的原生工程拉往手机时必报 `external_local_only`。建议将 `bkcut-workbench/bgm` 加入受管目录白名单（保持重解析点校验）。
6. **P1-6（Android 15 `autoPull` FGS 后台异常 + `lanes` 零等待撞 429）**：`MaterialSyncPane.kt:64-69` 在网络请求后直启 FGS 未捕获 `ForegroundServiceStartNotAllowedException` 落盘 `pending`；`Sync.cs:51-54` `lane.WaitAsync(0)` 令长数据传输期并发心跳/远程下载立刻报 429。建议捕获后台 FGS 异常延后恢复，数据流与短控制请求分池并在 FGS 运行期抑制心跳并发拉取。

---

## 三、P2 细节优化

1. **`410 full_resync_required` 误清三方基准**：`MaterialSync.kt:224` 清空 `bases` 会令离线超 30 天重连后电脑端已改稿件全部触发假冲突；应对仍存在的条目保留旧 `baseDraftSha`/`baseNoteSha`。
2. **`origins` 类型不一致与本地文本重复推送**：`MaterialSync.kt:166` 应写 `JSONArray(origins).toString()` 与 `Intake.kt:64` 对齐；`MaterialSync.kt:208-211` 在 `draftLocalOnly`/`noteLocalOnly`/`privateText` 场景避免每次重复推送。
3. **预览覆盖 `noCover` / 冲突文件名碰撞 / `sendOriginal` 扩展名过滤**：`bridge/apply.rs:370-372` 跳过 `noCover == "1"`；`bridge/apply.rs:343` 加随机后缀防同毫秒冲突；`MaterialSync.kt:375` 补 `ext in setOf("jpg","png","webp")` 校验。
4. **原生工程文本过度拦截与 Android 内置字体安装**：`bridge/projects.rs:24-31` 与 `ProjectHandoff.kt:13` 仅针对路径字段做协议/根路径拦截，勿误伤字幕正文含 `https://` 或 `/`；`ProjectHandoff.kt:101-104` 先确保内置字体已安装解压。
5. **其余小项**：`MaterialSync.kt:119` 用 `HybridClock.read()` 比对 `tombstoneAcked`；`Service.cs:146` 替换 `Sync` CTS 前 `Dispose()` 旧实例；`lib.rs:227` 副窗口点「手机协同」给出提示而非静默返回。

---

## 四、已核验通过项（Verified Clean）

- 桌面单写者启动顺序（`index.lock` → `tier3::cleanup` → `bridge::start` → `phone_service`）、副窗口隔离。
- `workbench.json` 保持 `schema_version = 1` + `#[serde(deny_unknown_fields)]` 与 `sync-meta.json` `workbenchSha256` 崩溃对账。
- `catalog.rs` 弹框前释放 `RefMut`、`try_borrow_mut()`、`capture_draft(&app)` 与 `catalog::redraw()`。
- 管道 `FILE_FLAG_FIRST_PIPE_INSTANCE`、`PIPE_REJECT_REMOTE_CLIENTS`、用户 SID DACL、`CurrentUserOnly` 与启动清环境变量防子进程继承。
- `Service.cs` 零 I/O 鉴权、`deviceCts`/`syncCts` 分离、旧配对默认 `false`、`403` 不调 `revoked()`、`Transfers.cs` 分块 4 MiB 硬限与 `0x400` 重解析点校验。
- Android `WorkbenchStorage` 未改动、`SyncState` 走 `noBackupFilesDir`、`Generation.kt` 剥离 `cursor`、`WAKE_LOCK` + `onTimeout()`、全局 `downloads -> store` 锁序、`review="conflict"` 兼容、100 页图集 `ImportJournal` 原子提交、`xsec_token` 与 `win_guard.rs` DACL/Job Object 隔离。
