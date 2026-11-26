# BK CUT 上游同步：冲突预估与实际处理台账（1.3版配套）

日期：2026年11月25日。本文件是 [专项需求](PRD.md) 与 [本次执行单](SYNC-PLAN.md) 的辅助调查材料，不改变1.3版的产品、安全、迁移、阶段或发行门禁，不单独授权任何代码操作。长期规则见 [上游同步规范](../../UPSTREAM-CONTRACT.md)。

## 1. 基线、证据边界和优先级

| 对象 | 当前调查基线 |
| --- | --- |
| 自有开发提交 | be00e27ac2d11c98f0c3dc73e671ad088a32ff03（文档提交前；包含最新图标和模型设置） |
| 自有远端跟踪引用 | 5736242f2f755d683ba782931888e04e8af64289 |
| 固定上游目标 | c0a87a239677deded9bdc2147c3b15c4c8751d0e |
| 此前核验的共同祖先 | 995b205492f2da908cc8aa8c83812008b10ae22f；G0获取目标后重新计算 |
| 本地上游跟踪引用 | cf9e4eeea93ceee029c0f1e9159ff9417a629d7a |
| 实际合并证据 | 尚未获取目标提交对象，未执行真实合并预演或合并；实际冲突数未知 |

此前另一智能体提交的模拟调查将风险文件粗分为旧安卓4、翻译26、常规9、复杂8，共47个。这是未独立复核的候选数量，不是本地真实合并结果，也不是完整风险范围；不得据此宣称其余文件均可安全自动合并。原调查中665、576及“2000多”等统计与前置751、114、98、72等数字统计口径不一致，均不能代替G0按冻结自有提交、实际共同祖先及固定上游目标重新取得全树差异。文档提交或后续合法修改形成新自有基线后须再记录实际提交；G1前置词库收敛完成后重新预演G2候选。

优先级：P0为相应阶段的强制门禁，P1为可独立安排的优化，P2为长期优化。以下文件与处理方向全部是待核实的调查线索；是否发生文本冲突、两侧实际变更、测试结果和最终解决提交均须在G0–G3/G3I/G4执行时填写。禁止整文件无条件选择某一侧、无条件删除、因自动合并成功跳过语义检查，或把尚未执行的测试标为通过。

## 2. 旧安卓：候选删除/修改风险（原调查4项）

- src/crates/concat-android/Cargo.toml
- src/crates/concat-android/build.rs
- src/crates/concat-android/java/ConcatFiles.java
- src/crates/concat-android/src/lib.rs

处理原则（M02/S06、T14a1/T14a2/T29）：接受上游淘汰旧Slint安卓宿主及旧构建/发行入口，但先保护冻结旧版代码标签、已有安装包、签名指纹/安全存储、测试样本和自有功能/图标/模型设置清单。核查包括be00e27在内的自有改动、资源和新旧脚本引用；迁移价值须逐项登记，不因删除旧目录而丢弃。原测试保留或等价迁移，不删断言。G2/G3通过新安卓真实核心编译、启动及基础导入/编辑/真实导出，禁止以模拟引擎替代；G4再独立完成产品能力与真机验收。禁止直接执行整目录删除命令作为冲突策略。旧版紧急维护仅从冻结标签创建临时分支。

## 3. 翻译：候选重叠风险（原调查26份原语言文件）

路径：src/crates/concat/locales/*.json。原调查声称部分品牌行冲突、自有574个词条未冲突及每文件冲突次数，均未取得本地真实目标对象及预演证据，不作为验收结论。

按1.3版L01a/L01b/L02/L06、B02/B03、T04/T19a执行：

1. G0获取并核验固定目标，重算实际共同祖先和双方原词库差异，建立旧自有键、显式覆盖、通用修复、占位符、语言及品牌上下文清单。
2. G1先完整提取自有词条到独立叠加文件，保留已有agent.*、modelSettings.*、script.*等键及调用点，新自有键使用bkcut.*；覆盖单列，未登记碰撞阻断。保留用户语言扩展、英文回退和占位符语义。验证旧行为等价后，恢复共同祖先已有的上游原词库；不提前复制目标上游未来词条，不在原词库逐行替换品牌。不能证明提取完整则停止并登记。
3. G2正常合并接收目标上游语言新增、改名、删除及修复。G3验证原词库与固定目标字节一致、直接改动数0、所有自有键/覆盖及原功能不丢失。仅对登记产品身份显示键使用受控品牌变量/规则，检查未授权Concat及旧名；真实归属、许可、用户内容、路径和兼容技术标识不替换。
4. 冲突与未冲突文件均执行引用、碰撞、占位符、回退及品牌门禁；历史凭据前缀/用户名及经核验旧安装路径仅按D01b/D06精确例外，不允许旧显示品牌。

## 4. 常规候选接入点（原调查9项）

| 候选文件 | 调查线索与处理原则 | 对应验证 |
| --- | --- | --- |
| src/Cargo.lock | 双方依赖变化；先核对工作区清单、功能、工具链及上游锁定版本，以受审依赖解析结果生成一致锁文件，禁止盲选上游或无关全面升级。审查差异及新增许可，确认锁定构建 | T18/T20 |
| .github/workflows/ci.yml | 上游检查和自有保存/安全检查均需追踪；适配新构建，保留原测试或等价迁移，检查权限、密钥隔离及实际门禁，不用跳过代替通过 | T20/T22/T29 |
| src/crates/concat-host/src/models.rs | 保留魔搭优先、已选来源、固定版本/摘要及可信回退；上游本地模型安装与网络下载为不同路径，不能强制本地导入走下载源；核对模型清单、缓存和校验 | T05/T17 |
| src/crates/concat-host/src/updates.rs | 适配错误类型、维持自有更新源及真实性验证；G3中间版本禁止自动更新/发行，G3I独立身份验收后仍待完整发行门禁 | T19a/T19b/T26 |
| src/crates/concat-mcp/src/schema.rs | 协议大小预算不能直接取自有258000或上游数值；依据真实序列化体积、协议约束、边界及客户端契约验证。安全白名单独立于自动生成定义 | T05a/T09/T24 |
| src/crates/concat/src/panes/mod.rs | 模块注册按新旧职责、依赖及可达性合并，消除重复注册，不直接拼接两侧 | T03/T06/T20 |
| src/crates/concat/src/panes/settings.rs | 保留原模型供应商、默认项目位置、语言、下载源及设置导航；上游服务器设置不得默认扩大权限或监听范围 | T03/T04/T05/T09/T24 |
| src/crates/concat/src/panes/monitor.rs | 采用上游预览机制前用原测试验证计数/刷新优化；避免额外轮询、重复刷新或卡顿，不能删回归断言 | T10/T13 |
| src/crates/concat/src/panes/start.rs | 保留桌面项目首页、主动新建、可保存草稿、文档目录解析及历史项目；移除失效旧安卓平台分支须验证原桌面行为，移动先选素材及目录逻辑由G4真实迁移 | T03/T16a/T14b |

## 5. 复杂候选接入点（原调查8项）

| 候选文件 | 调查线索与处理原则 | 对应验证 |
| --- | --- | --- |
| src/crates/concat/src/panes/export.rs | 优先上游独立导出进程、取消及恢复机制；保留自定义分辨率、当前设置、版本固定快照、防跨工程和安全成片语义。区分导出只读副本、安全试改草稿及撤销快照；仅等价证据通过才移除重复实现 | T11/T12/T25及原smoke_export测试 |
| src/crates/concat/src/lib.rs | 核查快捷键重排、侧栏窄屏、耗时统计、旧安卓退出等差异；优先上游结构，保留自有必要挂载和停止/回收，真实验证快捷键、输入框、窗口布局及静默 | T03/T08/T10/T13 |
| src/crates/concat-api/src/lib.rs | 上游接口/导出与自有当前窗口桥、会话和版本校验必须逐项对照；同一原生工程和安全提交边界不变，不能回退独立可写副本或旧式绕过接口。原生授权导出可验证，但现有内置智能体未开放导出，不得自动开放AI导出、保存或新增写工具；需单独产品授权与安全契约才新增 | T06/T07/T08/T09/T11/T24/T28a |
| src/crates/concat/src/host.rs | 任务调度/预览回调适配，保持窗口线程不等待自身、旧回调隔离、暂停/关闭/取消和界面刷新；G4另验移动真实运行，不把旧宿主当新安卓 | T08/T10/T13/T23 |
| src/crates/concat/src/platform.rs | 优先上游窗口调整及平台选择器结构，旧修复只在原测试等价后删除；桌面四边四角、窗口焦点、文件选择、平台权限，安卓独立迁移 | T03/T13/T14b |
| src/crates/concat/ui/app.slint | 按新上游界面挂载点接入助手/文案/审批，保留导航、布局、工具与真实状态，不复制整页或牺牲原始功能 | T03/T04/T06/T10/T13 |
| src/crates/concat/ui/primitives/select.slint | 合并实际样式语义，验证窄屏/长文本、键盘焦点、模型和导出设置，不能简单拼接两侧布局 | T04/T13 |
| .github/workflows/mobile.yml | 迁入新原生构建入口与自有包名、签名/资源及测试规则；旧模块退出但相关回归断言保留或等价迁移，G3新真实基础T14a1/T14a2必过，完整安卓产品测试G4；构建/测试不等于允许发行，中间版本不得自动发布 | T14a1/T14a2/T20/T29/T26 |

上述所有候选均待真实差异核查，表中“优先上游”不构成删除现有测试/安全机制的授权。T28a安全及原功能必须通过；T28b仅后置重构评估，不阻断上游合入。

## 6. 自动合并仍须核查的高风险范围

| 范围 | 必查事项 |
| --- | --- |
| 脚本和资源 | scripts/generate-brand-assets.py、scripts/ci/test-activate-agent-android.py、scripts/ci/smoke-android.sh 等是否仍引用旧安卓；检查旧图标路径assets/icons/concat.ico及实际安装资源。逐项核查、迁移功能和测试，不直接删脚本 |
| 共享构建和接口 | 全仓编译、原生绑定、锁文件、生成文件和实际依赖；新增自有文件虽无路径冲突，也可能接口或语义回归 |
| 安全提交与协议 | guard.rs、commands/single_main.rs、commands/mod.rs、editor.rs、初始格式/导入、session、live/window桥、MCP分发、异步作业/直接请求；保留白名单、工程身份、锁轨、版本、一次撤销及五个故障断点 |
| 历史凭据 | D01b冻结BKCAT:model-credential:v1:、scope.key_id()、连接身份/类型及BK CAT元数据；仅使用隔离测试凭据验证读取、更新、删除/回退，绝不读取真实用户密钥作测试 |
| 安装、数据和身份 | dirs.rs、enhance.rs历史路径，Inno AppId/UsePreviousAppDir、MSI UpgradeCode、组件、签名、目录、更新、卸载。G3仅隔离测试并明确禁发，不接触真实官方数据；G3I独立实现只读迁移及身份隔离，新装BK CUT、核验旧独立目录可保留；G4独立安卓身份 |
| 许可与发行 | 完整工作流、THIRD_PARTY_NOTICES.md、模型/字体/依赖许可、源代码义务、签名和发布权限；未经审查构建不接触发布密钥 |
| 原始回归 | 保留smoke_export、starts-at-1.4s.ts等样本与断言；原始A、纯上游B、候选C按相同条件测量，确证上游解决才移除重复修复 |
| 产品与性能 | 原九项和46项继承验收，首页、新建、模型、文案、模板、剪辑、保存、权限/恢复、导出、空闲性能；按PRD13章分阶段，G3/G3I/G4全部通过才正式双端发行 |

## 7. 正式台账与关闭条件（待执行）

G0按执行单第6.1节获取目标、验证祖先、保存全树差异及初次预演；G1完成叠加前置提交；G2按第6.3节重新预演实际前置提交与固定目标，记录真实未合并路径、改名/删除/二进制及自动合并后的语义风险。每条实际记录至少包含下列字段；不得把本表的空模板当实际结果。

| 实际文件/风险 | 基线/候选/目标提交、证据路径 | 冲突类型或语义风险 | 保留/采用/迁移决定及理由 | 关联T编号/原测试 | 责任岗/阶段/状态 | 解决提交与复核证据 |
| --- | --- | --- | --- | --- | --- | --- |
| 待G0/G2实际填入 | 未取得目标对象 | 未核验 | 待源码对照 | 待关联 | 未执行 | 未执行 |

状态区分未核验、未执行、通过、失败、阻塞、不适用和继承证据（未当次重跑）。实际数量、逐项结果及原始预演日志须可追溯。G2持久启用并显式记录rerere解法、禁自动暂存，逐项人工复核；任何重叠/无冲突都不代表业务通过。G3合入只建立受控中间基线，禁止发行/自动更新；G3I身份/数据和G4安卓独立验收合入，最终发布按完整门禁。此次仅修订及提交文档，不执行拉取、预演、合并或测试。

## 8. G0首次真实合并预演（2026-11-25）

冻结自有提交：`3506d9de30734e663340c67f50c96fdc61fbcf8e`；固定上游：`c0a87a239677deded9bdc2147c3b15c4c8751d0e`；共同祖先：`995b205492f2da908cc8aa8c83812008b10ae22f`。

本次真实执行 git merge-tree --write-tree --name-only，退出1（存在冲突）；实际61个冲突路径，非原47候选估算。前置收敛后G2必须重跑。本表是G0初次预演结果，不代表已解决或通过。

原始证据：D:\BK-CAT-sync-evidence-20261125\G0\final-stats，含完整差异、数值、改名/删除/二进制、冲突原始输出及JSON台账。

| 实际路径 | 冲突类别 | 责任岗 / 对应验收 | 处置及复核 |
| --- | --- | --- | --- |
| `.github/workflows/ci.yml` | 内容 | 集成/发布 / T18/T20/T29 | 未处理；G1后重算，G2逐项关闭 |
| `.github/workflows/mobile.yml` | 内容 | 集成/发布 / T18/T20/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-hdpi/bk_cut_launcher.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-hdpi/bk_cut_launcher_foreground.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-hdpi/ic_launcher.png` | 改名/删除 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-mdpi/bk_cut_launcher.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-mdpi/bk_cut_launcher_foreground.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-mdpi/ic_launcher.png` | 改名/删除 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xhdpi/bk_cut_launcher.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xhdpi/bk_cut_launcher_foreground.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xhdpi/ic_launcher.png` | 改名/删除 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xxhdpi/bk_cut_launcher.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xxhdpi/bk_cut_launcher_foreground.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xxhdpi/ic_launcher.png` | 改名/删除 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xxxhdpi/bk_cut_launcher.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xxxhdpi/bk_cut_launcher_foreground.png` | 目录改名/新增资源 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `android-native/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png` | 改名/删除 | 安卓/发布 / T14a1/T19a/T29 | 未处理；G1后重算，G2逐项关闭 |
| `src/Cargo.lock` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-android/Cargo.toml` | 修改/删除 | 安卓/共享 / T14a1/T29 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-android/build.rs` | 修改/删除 | 安卓/共享 / T14a1/T29 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-android/java/ConcatFiles.java` | 修改/删除 | 安卓/共享 / T14a1/T29 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-android/src/lib.rs` | 修改/删除 | 安卓/共享 / T14a1/T29 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-api/src/lib.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-host/src/models.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-host/src/updates.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat-mcp/src/schema.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/ar.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/az.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/bn.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/de.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/en.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/es.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/fa.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/fr.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/he.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/hi.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/hr.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/id.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/it.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/ja.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/ko.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/nl.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/pl.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/pt-BR.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/ru.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/th.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/tr.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/uk.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/ur.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/vi.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/zh-Hans.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/locales/zh-TW.json` | 内容 | 翻译/共享 / T04/T19a | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/lib.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/panes/export.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/panes/mod.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/panes/monitor.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/panes/settings.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/panes/start.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/src/platform.rs` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/ui/app.slint` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |
| `src/crates/concat/ui/primitives/select.slint` | 内容 | 集成/模块 / T02/T20及影响专项 | 未处理；G1后重算，G2逐项关闭 |

自动合并的路径仍需语义审查。历史候选内容保留，不作为现时冲突关闭证据。


## Actual G2 resolution evidence

See [G2-RESOLUTION.md](G2-RESOLUTION.md) and the local G2 evidence ledger. The actual 35-path merge has no unmerged index entries; this is conflict resolution, not the G2 acceptance gate.
