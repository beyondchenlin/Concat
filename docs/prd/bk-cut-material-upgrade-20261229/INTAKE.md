# 批量采集、来源、旧库迁移与存储恢复

2026-12-30 · Windows 与 Android 隔离测试版

## 哪些功能来自参考项目

以 [material-library-android 0.9.26 的源码](https://github.com/beyondchenlin/material-library-android/tree/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material) 为基准。下表区分参考应用的实际行为和 BK CUT 的实现选择。

| 功能 | 参考应用 | BK CUT |
| --- | --- | --- |
| 批量采集 | ProfileActivity、ProfileCards 和 TransferService 实现主页批选，确认后收录或进入队列。[46c9ee2](https://github.com/beyondchenlin/material-library-android/commit/46c9ee2) 和 [99c8874](https://github.com/beyondchenlin/material-library-android/commit/99c8874) 处理选区与确认 | 沿用已有平台窗口、主页扫描和下载队列，新增批量粘贴预览、来源记录、安卓主页仅收录 |
| 来源管理 | WorkList、ListImport 和 CatalogFilter 保存来源字段，按同一条来源筛推荐、批次和关键词。[3f24a5e](https://github.com/beyondchenlin/material-library-android/commit/3f24a5e) 和 [bdf7f87](https://github.com/beyondchenlin/material-library-android/commit/bdf7f87) | 多来源合并、批量标记、组合查询、随个人包跨端迁移。来源与学习稿不进入公开 CSV |
| 旧库迁移 | LegacyLibrary 与 LibraryDatabase 升级本应用 0.9.6 的索引、原件、学习稿和旧任务。[28f2974](https://github.com/beyondchenlin/material-library-android/commit/28f2974) 和 [af59030](https://github.com/beyondchenlin/material-library-android/commit/af59030) | 用户选择导出的旧库副本与原件，离线迁入 BK CUT。兼容工作台 JSON、旧版偏好 XML 和参考库的 SQLite 表结构 |
| 存储恢复 | StoragePanel、ResourcesLocal 和 LibraryIndex 处理存储分类、清理日志及中断对账。[477f6cd](https://github.com/beyondchenlin/material-library-android/commit/477f6cd)、[d0e93f4](https://github.com/beyondchenlin/material-library-android/commit/d0e93f4)、[c4fa5e5](https://github.com/beyondchenlin/material-library-android/commit/c4fa5e5) | 现有下载恢复之外，增加清理未完成记录、未归档文件统计、工程引用复查及手动确认重试 |

跨应用文件选择、BK CUT 个人包、Windows 工程保护是这次结合剪辑工作流设计的扩展。参考应用的历史归档浏览和本应用内部升级是不同的流程。

## 操作

Windows 进入「素材库 → 素材管理」。Android 从「素材库 → … → 素材管理 · 回收站」进入，部分按钮可左右滑动。

1. **批量采集**　粘贴分享文字，可填写批次、关键词和来源排序，先预览再确认。每次最多处理前 50 个不同链接。Windows 收录后选中并点下载。Android 可离线收录编号已明确的作品，含待解析短链时需另选联网处理。博主主页仍在平台窗口选作品。不同短链可能在解析后才识别为同一作品。
2. **来源管理**　选择作品后可追加标记。直接在搜索框输入 `批次=spring 关键词=travel 推荐=是`。也可用 `文件=`、`任务=`、`方案=`、`排序=`、`评分=`、`原因=`、`来源时间=`。多条件必须同时命中一条来源。无自定义批次的清单以文件摘要区分。摘要较长时界面显示前 12 位。来源概览只展示部分分组，筛选查全部。
3. **清单与旧库**　可多选 CSV、含 manifest.json 的清单 ZIP、完整的 materials.db 副本、library.xml 与 study_drafts.xml、BK CUT workbench.json。数据库应使用一致的离线副本，单独复制仍有未合并 WAL 的数据库可能缺少最近记录。程序不直接访问其他应用沙箱。每份索引不超过 32 MiB，合计不超过 64 MiB，单批最多 10,000 条记录。
4. **携带原件**　选择索引时同时选视频或图集的所有页。按旧记录中的文件名或旧应用的命名规则匹配，检查字节数，有单文件摘要时再校验摘要。单批原件最多 8 GiB，重名文件分批迁移。缺少字节数、未选原件、页不全的作品只保留资料。已清理的作品不会自动补回原件。已有文件或学习稿优先，回收站里的作品跳过。旧任务留待核对，导入不自动联网。
5. **存储恢复**　检查未归档数量、待核对数及清理日志。再次确认时复查文件与项目引用。只重试曾批准清理、已在本机日志中且现在可清理的文件。重试会永久删除对应文件。无日志的未归档文件保留。该功能不能找回已永久删除且没有备份的原件。

## 实测记录

- Windows 工作台运行 68 项测试，包括原生 Slint 回调、旧索引读取、跨来源筛选、取消与重复迁移、重开和清理日志恢复。隔离应用启动检查退出码为 0。未手工逐项操作 Windows 文件选择器。与外站实时下载相关的特定中断测试未运行。
- 安卓运行 43 项素材单元测试，在 Android 15 x86_64 模拟器覆盖安装后，通过界面选择六份合成样本，合并、重复导入、搜索、打开学习稿、批量粘贴、导出和重启。未在 ARM 真机验证。
- 两端首次均新增 6 条，重复 2 行，跳过旧回收记录 1 条，待核对 3 条。重复导入新增 0 条。两端个人包中的 6 条记录逐项核对来源、学习稿、收藏和待核对状态。
- 使用另一份 SQLite 样本和三个实际文件，迁入一条视频和一组两页图集。Android 实际播放、翻页、重启后按来源导出，Windows 回读。三个附件与源文件的 SHA-256 一致。
- 模拟中断后，两端各核销一条已完成日志、重试一个测试副本、保护一份仍在使用的原件。安卓使用隔离测试包注入清理日志，验证后移除测试标记。未对用户真实库做破坏性验证。
- 解压验证材料后运行 `python verify.py` 可离线重验迁移样本、来源关系、稿件及附件顺序与摘要。

## 本轮边界

本轮验证覆盖上述主流程。未重做参考项目全部分卷交付、自动连续翻页、每批独立回执与诊断界面、旧归档浏览和分析数据库升级。未实测超大库断点续迁、写满磁盘或真实断电。旧库导入不迁移登录态、原应用分析缓存或剪辑工程。公开平台实时联网批量下载仍受原站权限及链接有效性影响，本轮批采实测使用离线样本。
