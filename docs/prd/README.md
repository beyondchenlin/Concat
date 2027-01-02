# BK CUT（智能剪辑软件）需求文档索引

> [同步与模型中心独立配置约定](bk-cut-localai-sync-20270102/SERVICES.md) · 两端分开配对、分开授权，后续中转按服务独立配置。原合并向导设计作废。

## LocalAI 语音、异地连接与单项同步（2027年1月2日，局域网联调）

- **实施与验证**　[手机与电脑传什么、返回什么](bk-cut-localai-sync-20270102/DELIVERY.md) · [语音模型选型和验证状态](bk-cut-localai-sync-20270102/SERVICES.md#语音模型选型) · [一期局域网 PRD 与页面说明](bk-cut-localai-sync-20270102/LAN-PRD.md) · [手机和 Windows 可点击 Demo](bk-cut-localai-sync-20270102/lan-demo.html)
- [整体方案与后续异地访问](bk-cut-localai-sync-20270102/PRD.md) · [切网概念原型](bk-cut-localai-sync-20270102/preview.html)

## 自建服务器与跨网络工程同步（2027年1月2日，个人试点）

- [扫码配对、按工程和分库同步 v1.1 评审修订稿](bk-cut-cloud-sync-20270101/PAIRING-AND-SCOPE.md) · [离线交互原型](bk-cut-cloud-sync-20270101/sync-preview.html)
- [两次独立评审与修订记录](bk-cut-cloud-sync-20270101/PAIRING-REVIEW.md) · [实施约束与验收用例](bk-cut-cloud-sync-20270101/SYNC-CONTRACT.md)
- [跨网络工程同步 PRD v1.0](bk-cut-cloud-sync-20270101/PRD.md)
- [云同步方案对比、服务代码与双端试跑](../../src/cloud/README.md)
- [香港实例评估、14 项验收与迁往中国内地的步骤](bk-cut-cloud-sync-20270101/PILOT.md)
- [现有局域网同步与工程交接基线](bk-cut-desktop-and-lan-20270101/PRD.md)

## 网络生成与桌面协同计算（2026年12月31日）

- [Android、Windows 和兼容服务 PRD](bk-cut-network-generation-20261231/PRD.md)
- [独立评审、修订对照与待实测项](bk-cut-network-generation-20261231/REVIEW.md)
- [M0 技术验证、样本与未通过项](bk-cut-network-generation-20261231/M0.md)
- [M1 局域网语音开发与模拟器验收](bk-cut-network-generation-20261231/M1.md)
- [M1 两次独立代码评审、修复与回归](bk-cut-network-generation-20261231/M1-REVIEW.md)
- [M1 模拟器扩展验收和逐轮计时](bk-cut-network-generation-20261231/M1-EMULATOR.md)
- [M1 模型质量与设备自动重连回归](bk-cut-network-generation-20261231/M1-QUALITY.md)
- [M1 慢帧与偶发崩溃调查、双模拟器回归](bk-cut-network-generation-20261231/M1-FRAMES.md)
- [M1 整体稳定性验收与未关闭项](bk-cut-network-generation-20261231/M1-STABILITY.md)
- [M1 原生启动、崩溃和预热提示回归](bk-cut-network-generation-20261231/M1-STARTUP.md)
- [M1 双模拟器长时间稳定性压力测试](bk-cut-network-generation-20261231/M1-ENDURANCE.md)
- [M1 服务资源、首次导航与重连回归](bk-cut-network-generation-20261231/M1-PERFORMANCE.md)
- [M1 开机首次导航与界面重建](bk-cut-network-generation-20261231/M1-RELAUNCH.md)
- [M1 原生启动和本地语音按需加载](bk-cut-network-generation-20261231/M1-NATIVE-STARTUP.md)

从手机的模型选择和模型配置进入，默认发现局域网电脑，也可选择独立部署或云服务。M0 已在隔离模拟器验证图音字幕联合回写，真机与 Windows 候选包仍待验收。

## 快剪工程与素材替换（2026年12月29日）

- [双端 PRD](bk-cut-quick-projects-20261229/PRD.md)
- [两轮交付复查和剩余验证项](bk-cut-quick-projects-20261229/DELIVERY-REVIEW.md)
- [Windows 实操、五轨时长和原片导出对照](bk-cut-quick-projects-20261229/WINDOWS-LIVE-QA.md)
- [双窗口独立复审、修复验证与最新测试 APK](bk-cut-quick-projects-20261229/INDEPENDENT-REVIEW.md)
- [双示例测试 APK、时间轴全览、替换顺延及双端实测](bk-cut-quick-projects-20261229/TIMELINE-WINDOWS-QA.md)
- [12 月 30 日两轮代码复审与中间测试包](bk-cut-quick-projects-20261229/IMPLEMENTATION-REVIEW.md)
- [两轮审查记录](bk-cut-quick-projects-20261229/REVIEW.md)
- [单示例版本双端验收记录](bk-cut-quick-projects-20261229/ACCEPTANCE.md)
- [示例工程和字体来源](bk-cut-quick-projects-20261229/ASSETS.md)

## 素材库升级方案（2026年12月29日，Android 与 Windows 下载功能验收中）

- [从独立素材库 0.9.26 到 BK CUT 的全量移植方案](bk-cut-material-upgrade-20261229/PLAN.md)
- [独立版源码、BK CUT 现状与验收对照表](bk-cut-material-upgrade-20261229/SOURCE-MAP.md)
- [下载相关 Git 修复、原生实现与回归用例](bk-cut-material-upgrade-20261229/DOWNLOADS.md)

在 12 月 27 日融合需求的基础上，补充候选作品管理、任务恢复、清理保护、清单互通，以及口播和分镜如何直接用于剪辑。

## 轻量级 AI 剪辑工作台 × 素材库融合专项（v1.2，2026年12月27日）

- [轻量级 AI 剪辑工作台 × 素材库融合产品需求文档](bk-cut-workbench-material-fusion-20261227/PRD.md)

定义 Windows + Android 双端轻量级 AI 剪辑工作台总需求，涵盖上游同步前置、独立「快剪」与 4 套透明文字样式/批量文案能力、`material-library-android` 全量能力以 BK CUT 技术栈全新原生融合、移动端四栏架构（剪辑 / 快剪 / 素材库 / 我）与「原版设置页保持不变」约束，附模拟器参考效果图、纠偏清单及两轮源码与契约自查记录（已闭环，无遗留阻断项）。

## 上游全量升级 1.5（2026 年 12 月 30 日）

- [全量同步上游升级手册 1.5](../UPSTREAM-UPGRADE.md)
- [长期上游同步规范 1.5](../UPSTREAM-CONTRACT.md)
- [1.5 版两轮复核、里程碑验证与回退实验](../reviews/upstream-1.5-20261230.md)
- [1.4 版架构复核与 Git 预演](../reviews/upstream-architecture-20261230.md)
- [统一架构专项 2.1](bk-cut-upstream-sync-20261202/PRD.md)

开发者决定升级时点和目标，按选定官方节点全量合并。1.5 版要求分端核实源码、安装包和数据快照，增加[双端回归矩阵](../UPSTREAM-UPGRADE.md#双端回归矩阵)与[恢复步骤](../UPSTREAM-UPGRADE.md#数据快照与试恢复)。下方历史专项的产品、数据、权限及验收要求继续沿用，实际进度以每轮提交和验证记录为准。

## 上游同步专项历史基线（1.3版，2026年11月25日）

- [上游同步与架构收敛产品需求文档](bk-cut-upstream-sync-20261125/PRD.md)
- [本次同步执行单](bk-cut-upstream-sync-20261125/SYNC-PLAN.md)
- [冲突预估与实际处理台账（未核验，待G0/G2）](bk-cut-upstream-sync-20261125/CONFLICTS.md)
- [自查与外部评审记录](bk-cut-upstream-sync-20261125/REVIEW.md)
- [长期上游同步规范](../UPSTREAM-CONTRACT.md)

1.3 版吸收三批外部评审（15 条、12 条、9 项编号及 2 项附加意见）。该专项规定上游同步 G3、独立产品身份 G3I、安卓迁移 G4 分段验收，保护历史凭据和旧安装路径，明确两步词库收敛、纯上游镜像、冲突记录、工具建设及日常安卓测试范围。中间版本仅限隔离测试，禁止发行。

[历史同步规范（2026年11月13日，仅归档）](../UPSTREAM-CONTRACT-20261113.md)

## 当前开发基线

[1.3.2版完整产品需求文档](bk-cut-20261123/PRD.md)，日期：2026年11月24日。

正式品牌和标志按用户最新确认统一为 BK CUT（智能剪辑软件，全大写，中间一个空格），沿用原图图形、绿色配色和原有文字。本版继承原九项功能，补充品牌、多语言、模型服务与低门槛新建工程的七项已确认调整；包含46项新增验收及12项实施任务。

已重新完成用户要求的两轮作者文档自查，第一轮10项问题均已修订并复核关闭，第二轮未发现阻断项。问题、修订及对应验收记录在第16章。

产品行为以 1.3.2 版及继承条款为准，后续同步遵循[现行同步规范](../UPSTREAM-CONTRACT.md)，未修改的原有要求继续有效。11月24日实机反馈明确双端启动保留项目首页，新建跳过参数表单，取消普通回复语言限制，模型供应商进入同一设置导航并全量本地化，升级后核查实际启动图标；产品实现和全部验收仍以实际提交、测试和安装证据为准。

## 历史基线

[原1.2版需求文档](bk-cat-20261113/PRD.md)保留作历史依据，不删除或覆盖旧记录。
