# BK CUT 全量同步方案的两轮架构复核

2026-12-30 · [升级手册](../UPSTREAM-UPGRADE.md) · [同步规范](../UPSTREAM-CONTRACT.md)

**结论**　修订后的方案可作为后续开发、同步和验收依据。继续保留 Git 上游祖先，按开发者选定的节点全量集成。现有代码仍有需要收敛的接口和重复逻辑，不能承诺未来零冲突。本记录是同一作者的两轮设计复核，不能代替实施时的独立代码审查、构建、真机测试或发布批准。

## 第一轮　复核依赖方向、功能等价与写入边界

对照 `dev@24c42165`、上游共同基点 `842761d0`、`upstream/main@81012e14` 和正在开发的工作区。检查 workspace 清单、两个目标的 Cargo 依赖图、两端快剪入口、分析缓存、原生会话和受控命令。

| 问题 | 复核证据 | 方案修订与后续验收 |
|---|---|---|
| 原四层图没有明确谁能依赖谁 | 开发工作区的 API 和 mobile 都依赖 footage，footage 依赖 host。Android 条件依赖还包括 agent 和 MCP。上游使用 `crates/*`，自有清单显式列成员，footage 虽未逐项列出，Cargo 实际仍纳入了它 | 不在 host 直接调用 footage。共享计划放在上层调用方。每轮检查新增 crate、平台依赖及真实 workspace 成员 |
| 标记与实际剪辑容易混淆 | [桌面生成](../../src/crates/concat/src/panes/bkcut_workbench.rs)、[移动端生成](../../android-native/app/src/main/java/app/concat/editor/quickcut/QuickCutEngine.kt) 设置标记。[桌面编辑器](../../src/crates/concat/src/studio/beats.rs) 调用 `lay` 后提交 `LayPieces` | 手册区分标记与编排。后续以切点时间和一次撤销验收，单测开关值不足 |
| 共用操作可能越过助手权限 | [API 受控转换](../../src/crates/concat-api/src/wire.rs) 的 `to_guarded_doc` 和[原生目标检查](../../src/crates/concat-doc/src/commands/guarded.rs) 的 `check_targets` 均有明确允许范围。当前未允许 `LayPieces` | 共用算法不自动开放命令。分别测试人工操作、助手授权、过期会话、锁轨、取消及错误时无副作用 |
| 共享缓存的语义不完全相同 | [上游逐词结果](../../src/crates/concat-footage/src/words.rs) 带覆盖区间和精度。开发中的 `material.rs` 另存完整字幕与作品校对。快速分镜已共享 `Shots` | 按音轨、语言、模型、范围和时间精度匹配。保留独立校对。以重复识别次数、不同音轨、局部缺失和时间戳验证 |
| 一次性拆分可能扩大合并风险 | [会话](../../src/crates/concat-host/src/session.rs)、[工程存储](../../src/crates/concat-host/src/projects.rs) 和移动桥有产品级校验。工作区移动桥的 `material.analyze` 单独分发 | 先补回归，再分离产品适配，尽量与同步分开提交。不得删除身份、锁轨、审批、失败恢复或原测试 |

工作区在 `src` 下执行 `cargo metadata --locked --offline --format-version 1 --filter-platform`，分别指定 `x86_64-pc-windows-msvc` 和 `aarch64-linux-android`。两个目标均成功，各自识别 26 个 workspace 成员。仅验证依赖解析。

## 第二轮　复核完整性、自动合并、发布与回退

使用 Git 2.49.0.windows.1 与[仓库统计工具](../../scripts/bkcut-upstream-stats.py)。工具自测 3 项通过。用临时对象目录重新预演下列固定提交。此表针对已提交树，不含工作区变更，也不将最近合并点认定为已通过全部验收的 L。

| 产品起点 | 上游目标 | 上游变更文件 | 同改路径 | 冲突文件 |
|---|---|---:|---:|---:|
| `2cd33e5c` | `842761d0` | 548 | 141 | 73 |
| `24c42165` | [v0.2.15](https://github.com/jub0t/Concat/commit/00d2365aeb0efbd77ac02a5229e46b8ea7546773) | 44 | 9 | 2 |
| `24c42165` | [当时的 main](https://github.com/jub0t/Concat/commit/81012e14545df3854928043e831df9d190dc02ff) | 66 | 13 | 3 |

1. **范围不能由版本号推断。** 上次合并 `25722fa3` 的第二父节点为 `842761d0`。到正式版还有 5 个提交，到本次主线共 11 个。若分两次升级，后 6 个要列入下一批。若一次选主线，完整处理商店适配与文档更新。开发者尚未为实际实施选定节点。
2. **零文本冲突也会漏改。** 两个候选都在 `assets/linux/nfpm.yaml` 和 `assets/windows/concat.wxs` 冲突，主线还涉及 `concat-host/src/dirs.rs`。两个候选的 `Cargo.lock` 均自动合并，但 `concat-agent`、`concat-ui` 仍锁在 0.2.14，主包已为 0.2.15。因此增加自有包版本核对和双目标依赖检查。
3. **全量接入要保留产品约束。** 预演中发布和构建工作流仍有禁发脚本，但发布流程查询 main 的 CI，产品线为 dev。商店工作流匹配 Concat 文件名。首次推送前须确认分支、制品身份、触发条件和更新权限。不能仅凭保留禁发脚本认定通过。
4. **反例验证。** 在独立临时仓库真实合并两个分支后撤销合并。此时 `merge-base --is-ancestor` 仍成功，重合相同上游提示已是最新，但上游新增文件已经消失。手册因此要求保留 L、撤销项、U 到候选的差异和行为测试，不能只依靠祖先关系。
5. **步骤可执行性。** 从手册提取四段 PowerShell 并解析通过。在独立样例仓库用本地模拟上游试跑 A、B 和 D 的命令，成功取得固定目标、预演、建立镜像与隔离分支、形成双亲合并并检查双方差异。C 段属于真实项目检查，在本次复核中只执行了实际工作区的两端 Cargo 元数据检查。未对真实产品执行合并、签名或发布。

**仍需在实施时关闭的事项**　固定开发中的代码与资源，查明上次合格验收点，处理品牌和源码审查清单遗留、锁文件、渠道身份与自动化流程，按[现行门禁](../UPSTREAM-CONTRACT.md)完成实际候选验证。此次文档修订不改变任何测试结果或发布资格。
