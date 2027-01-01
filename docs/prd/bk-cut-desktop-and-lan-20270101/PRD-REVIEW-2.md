# PRD 对抗性技术评审报告（Reviewer #2：Part B 深度审查 + Part A 安全与边界交叉核验）

- **评审对象**：`docs/prd/bk-cut-desktop-and-lan-20270101/PRD.md`（v1.0 初稿）
- **评审日期**：2027-01-01
- **评审视角**：局域网同步协议、Named Pipe IPC、`concat.exe` / `BKCut.Phone.exe` / Android 并发与锁模型、安全/DoS，以及 Part A 安全与状态机交叉核查
- **总体裁决**：**Blockers Found（存在 7 项 P0 级实现阻断/数据损坏/崩溃/安全缺口，修订闭环后方可进入开发）**

---

## 一、P0 必须修改（会导致实现受阻、数据损坏、死锁、崩溃或安全漏洞）

### P0-1：剪辑工程交接选错底层引擎——`project_import::ImportContext` 显式拒绝现代原生工程且禁止复用 `persistent_project_id`
- **PRD 章节**：`3.3`、`3.4(5)`、`4 B-6`
- **代码证据**：
  - `src/crates/concat-host/src/projects/paired_save.rs:8,22`、`QuickProjects.kt:154-201`：现代工程均为双文件原生格式（`concat.json` 含 `"bkCutNativeDocument": 1` + 真实时间线 `project.concat`）。
  - `src/crates/concat-host/src/project_import.rs:402-415,489-496`：`ImportContext` 见 `project.concat` 或 `bkCutNativeDocument` 即返回 `UnsupportedDocument`；`:880-889,1074-1099` 禁止改写已有 `persistent_project_id` 且见同 ID 即报 `IdentityConflict`；安卓内置字体路径（`fonts/quick-v1-*.otf`）会被误当外部资产。
- **修订建议**：废弃经 `ImportContext` 导入的设计，新建原生工程交接管线（复用 `projects::duplicate` / `paired_save` 语义），传输 `{ manifest: concat.json, nativeDoc: project.concat, assets: [...] }`，桌面按 `sha256` 命中 `materials/` 去重、将内置快剪字体重映射为桌面 `install_quick_fonts` 路径、重写 `project.concat` 路径后原子发布；若目标工程已存在或已打开，必须重新签发独立 `persistent_project_id` 并另存为「工程名 (来自手机)」。

### P0-2：`concat.exe` 主线程 `RefCell` 重入崩溃（`panic = "abort"`）+ 未保存学习稿被覆写 + 进程启动时序倒置
- **PRD 章节**：`3.3`
- **代码证据**：
  - `src/crates/concat/src/lib.rs:212-216,228-249`：`phone_service(false)` 早于 `bkcut_workbench::wire()` 获取 `index.lock`；`Program.cs:20-23` 单例仅绑定首个 `owner` PID。
  - `bkcut_workbench.rs:2879` + `catalog.rs:653,759,1061`：UI 线程 `DESKTOP_WB_STATE` 为 `Rc<RefCell<...>>`，在持有 `RefMut` 期间同步弹 `rfd::FileDialog` 模态框（泵 Win32 消息），Named Pipe 经 `invoke_from_event_loop` 重入 `borrow_mut()` 会直接触发 `BorrowMutError` + `panic = "abort"` 闪退。
  - `bkcut_workbench.rs:2439-2456`（`capture_draft`）与 `catalog.rs:626`（独立 `View`）；`Desktop.kt:125` `/v1/capabilities` 心跳 `readTimeout` 仅 `2500 ms`。
- **修订建议**：
  1. `phone_service(false)` 后移至成功拿 `index.lock` 并监听 Named Pipe 之后，副窗口禁止启动桥接；支持 `BKCut.Phone.exe` 开关重连。
  2. 桌面维护线程安全 `Arc<RwLock<SyncReadSnapshot>>`，使 `sync.status`/`sync.changes`/`sync.lease_*` 全在后台 IPC 线程无 UI 阻塞响应（保住 2.5s 心跳）。
  3. 先修复 `catalog.rs:653,759,1061` 弹框前释放 `RefMut`；`sync.apply` 仅在最终提交时进 UI 线程用 `try_borrow_mut()`（忙则回 `503/BUSY`），提交前调用 `capture_draft(&app)`，提交后同步刷新 `publish(&app)`、`SyncReadSnapshot` 与 `catalog::View`。

### P0-3：Android `WorkbenchStorage` 新增组会令存量用户启动崩溃，且 `403` 会误触发旧配对永久吊销
- **PRD 章节**：`3.2(1)`、`3.3`
- **代码证据**：
  - `WorkbenchStorage.kt:16-19,138-147`：已升级用户启动遍历 `groups` 强断言 `STAMP == 1`，新增 `bkcut-v1-material-sync` 组会导致所有存量安装启动崩溃。
  - `Recovery.kt:15-16` & `Desktop.kt:48`：将 `401` 和 `403` 等价触发 `Generation.revoked()`，会直接废掉 TTS/ASR 配对。
- **修订建议**：唯一使用 `noBackupFilesDir/sync/sync-state.json`（`AtomicFile`）；分离 `401`（令牌吊销）与 `403 { code: "material_sync_disabled" }`（开关未开，仅 UI 引导，绝不调用 `Generation.revoked()`）。

### P0-4：图集/封面缺少内容寻址 `sha256`、`LOCAL` 外链与 `owned()` 冲突、短链 `*-url:*` 键跨端非法
- **PRD 章节**：`3.3`、`3.4(3)`
- **代码证据**：`MaterialTransferService.kt:279,291-295,309` 与 `bkcut_workbench.rs:1845-1900` 均缺图集逐页与封面 `sha256`；`bkcut_workbench.rs:3970-4020` `LOCAL-*` 存外部绝对路径不在 `owned()` 白名单内，且 `catalog.rs:389` 未检父目录 NTFS 重解析点（`0x400`）；`bkcut_workbench.rs:1018-1022` `DY-url:<sha256>` 被双端校验拒绝且下载后会改名。
- **修订建议**：建立双端 `(path, size, mtime) -> sha256` 懒索引，规范 `media.pages[]` 与 `previews` 清单且图集全页校验后一次性原子提交；明确 `LOCAL-*` 策略（开启同步拉取时受控拷贝纳管或显式标 `externalLocalOnly` 仅同步元信息，绝不放宽 `owned()`），`owned()` 逐级拒绝重解析点 `0x400`；同步流过滤掉未解析短链键 `*-url:*`。

### P0-5：`sync-stage/` 存在跨卷 `rename` 失败风险，且 `workbench.json` 与 `sync-meta.json` 缺双文件崩溃/降级对账
- **PRD 章节**：`3.1`、`3.2(1)`
- **代码证据**：`lib.rs:242-243` + `Program.cs:18` + `dirs.rs:9-12`（`%APPDATA%` 与 `%LOCALAPPDATA%` 可跨卷）；`storage.rs:54` 维持 `schema_version = 1` 允许旧版本直接改 `workbench.json`。
- **修订建议**：`sync-stage` 硬性建在 `{dirs.data}\bkcut-workbench\sync-stage\{deviceId}\`（`args[3]` 同卷）；`sync-meta.json` 记录 `workbenchSha256`，启动发现与 `workbench.json` 当前哈希不一致时执行全量哈希对账补写分面 HLC 与墓碑。

### P0-6：同步协议核心语义缺口：多手机 3-Way 基准污染、分页游标漏数据、超 30 天墓碑复活
- **PRD 章节**：`3.2(1)`、`3.3`、`3.4(2)`
- **问题影响**：单一全局 `baseDraftSha` 在 2 Phone → 1 PC 场景下会导致静默丢改；无上界快照分页与自身推送推游标会漏变更；无 `minRetainedCursor` 会导致离线 >30 天墓碑复活；用户拒绝清理本机后无 `tombstoneAcked` 会死循环弹窗；HLC 缺时钟偏移钳位。
- **修订建议**：拆分为 `GET /v2/sync/changes?sinceCursor=&toCursor=&afterSeq=&limit=`（单调 `changeSeq` 快照分页 + 下发 `minRetainedCursor`）与 `POST /v2/sync/push`（按发送方携带的 `baseRev`/`baseDraftSha` 或按 `deviceId` 基准做 3-Way 合并）；`sinceCursor < minRetainedCursor` 返回 `410 Gone { code: "full_resync_required" }`；拒绝清理记入 `tombstoneAcked[key] = purgedRev`；明确 HLC `{ physicalMs, logical, nodeId }` 与 `300_000 ms` 偏移钳位。

### P0-7：Part A 跨边界安全与状态机冲突：`xsec_token` 泄漏链、多窗口误删活跃 Cookie、STA 导出边界缺失
- **PRD 章节**：`2.2(2)`、`2.4(3)`、`3.1 红线 4`、`3.4(2)/(5)`
- **代码证据**：修改 `public_link()`（`download.rs:1872`）会令 `.bkmat` 与 Part B 同步泄漏签名查询串；未持 `index.lock` 就清 `.ephemeral-cookies\` 会误删第一窗口活跃 `yt-dlp` Cookie；SSO Cookie（`facebook.com`/`meta.com`/`bytedance.com`）不得导出给 `yt-dlp`；`python.exe` 未绑 Windows Job Object 强杀可能残留句柄。
- **修订建议**：保持 `public_link()` 彻底去 query，新增 `internal_fetch_link()` + 本地短效缓存，`/v2/material/downloads` 仅允许小红书内存队列收白名单 `xsec_token`/`xsec_source` 且不落盘不回传；`.ephemeral-cookies\` 清扫放获取 `index.lock` 之后且建目录即绑独占 DACL；导出严限 `page_allowed` 域、经单站点 STA 执行、`python.exe` 绑定 Job Object（`KILL_ON_JOB_CLOSE`）先停树再删文件。

---

## 二、P1 强烈建议补充（并发/断网/边缘场景或协议缺口）

- **P1-1（Android 15 FGS 与权限）**：`AndroidManifest.xml` 补 `WAKE_LOCK`；轻量元数据同步走前台协程不起 FGS；大文件 FGS 仅在前台/用户显式触发时启动，实现 Android 15 `onTimeout(startId, fgsType)` 优雅断点退出。
- **P1-2（`review = "conflict"` 兼容与副本落盘）**：双端 `needs_review` 兼容 `"1"` 与 `"conflict"` 并区分展示文案；下载完成仅清 `"1"` 不清 `"conflict"`；UTF-16 截断超长副本落盘 `{dirs.data}/bkcut-workbench/conflict-backups/`（安卓 `noBackupFilesDir/sync/conflict-backups/`）。
- **P1-3（Named Pipe 加固与子进程防泄漏）**：补 `FILE_FLAG_FIRST_PIPE_INSTANCE` + `PIPE_REJECT_REMOTE_CLIENTS` + `CurrentUserOnly`；`BKCut.Phone.exe` 读完 `BKCUT_BRIDGE_TOKEN` 即清进程环境变量，防泄漏给 `Engines.cs` 推理子进程；单帧硬限 `8 MiB` + `reqId` 串行/连接池，EOF 立即回收租约。
- **P1-4（SHA-256 口径、取消勾选断流与上传 DoS）**：全协议统一 64 位**小写 HEX**；`Device` 改按 `Id` 匹配；拆 `deviceCts`（吊销）与 `syncCts`（取消同步勾选 1 秒内中断 `/v2/*` 不影响 `/v1/*`）；分块上传流式硬限 `<= 4 MiB`、禁非 `identity` `Content-Encoding`、`uploadId` 由服务端签发 GUID 且强检 `offset == fileLength`。
- **P1-5（Part A 交叉项）**：`ureq` 启 `socks-proxy`；路径全改 `{dirs.data}`；`NewWindowRequested` 对 `login_allowed` 域原地导航；导航时动态更新 `bound`；KS/XHS 双段前缀解析统一复用 `download::work()`。
- **P1-6（Android `MaterialStore` 并发与事务）**：补 `recordWork`/`recordAudio` `@Synchronized`、关键同步写改 `.commit()`，批量同步复用 `ImportJournal` 两阶段重放并持 `(store.downloads, store)` 双锁。

---

## 三、P2 细节优化与验收标准缺口

- **P2-1**：`Generation.kt:174-186` 对比 `caps` 决定是否重写 `ledger.json` 时，必须剥离高频变化的 `materialSync.cursor`，防止频繁全量 `fsync` 写盘。
- **P2-2（验收矩阵 §4 增补）**：B-1 增补模态对话框/未失焦学习稿并发测试；B-3 增补取消「允许同步素材库」1 秒断流且不吊销配对测试；B-4 增补双手机并发编辑、离线 >30 天防复活与 100 页图集断网原子恢复测试；B-6 增补现代 `project.concat` + 快剪字体 + 同源工程已打开另存副本测试；A-5 增补双窗口 Cookie 不互删与 `yt-dlp` Job Object 零孤儿残留测试。
