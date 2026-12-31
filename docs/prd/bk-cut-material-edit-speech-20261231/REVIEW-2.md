# 第二轮评审｜工程恢复、语音交付与可验证性

2026-12-31 · v1.1 → v1.2 · 技术与验收自审

**结论**　[PRD](PRD.md) 已明确进入开发所需的行为和验收条件。文档评审通过，空工程根因、目标包实测和 SenseVoice 推荐结论仍需开发阶段验证。本轮没有运行构建或设备测试。

| 编号 | 实现证据或风险 | 修订后的决定 | 验收 |
| --- | --- | --- | --- |
| R2-01 | 现有分镜创建自行开关工程，而编辑器也管理会话。照搬可能覆盖已导入的原片 | 普通分割沿用当前会话，一次替换可撤销。分割并剪辑先分析，成功再建快剪二 | A04、A08 |
| R2-02 | 先创建工程再导入，保存后还有来源绑定和列表登记。失败阶段不同，后果不同 | 分开处理未完成写入和已保存后登记失败。保留有效内容，检查重开，不根据卡片大小删除 | A06、A07 |
| R2-03 | 两套示例是可编辑的真实工程，名称和文件都可能变化 | 从内置布局新建，不查找同名用户工程，不重新生成已移除的示例，时长与镜头数由素材决定 | A04、A05 |
| R2-04 | 快速识别可返回解码错误。现有自动创建路径有段数限制 | 明确无切点、失败、取消、过多镜头、短尾段。固定分段写入和真实检测分开测试 | A04、A08 |
| R2-05 | 有试听文件也可能完全缺少推理能力。可选资源曾仅打入隔离调试包 | 按最终 APK 和架构检查运行库、权重、3 个基础和 45 个扩展音色，断网用非样音文案验证 | A09 |
| R2-06 | 已有单句 SenseVoice 对照只能说明一个全文样例 | 分开判定全文和定时字幕，提出同机对照样本与误差目标。未达标保留原推荐 | A10 |
| R2-07 | 下载完成、换片和重复点击可能交错 | 记录原动作和作品标识，过期回调失效。多选不能漏掉未下载项 | A01、A03、A05 |

### 开发开始时要拿到的证据

1. 用同一源片复现高级选镜的「送快剪」与「创建剪辑」。记录每步是否成功、写入前后片段数、保存状态和重新打开结果。排除仅封面生成失败的情况。
2. 保留真实检测结果，另用固定时间区间测试写入。对照安卓与 Windows 的时间边界及重开结果，不把示例镜头数当识别准确率。
3. 对最终安装包验证首次初始化、离线实时合成和升级。准备校对音频与句段时间，比较两种识别引擎。分发授权与设备可用性分别记录。

### 核查位置

[分镜建工程](../../../android-native/app/src/main/java/app/concat/editor/ui/material/MaterialAnalysisScreen.kt) · [编辑器会话](../../../android-native/app/src/main/java/app/concat/editor/ui/editor/EditorViewModel.kt) · [快剪示例](../../../android-native/app/src/main/java/app/concat/editor/quickcut/QuickProjects.kt) · [原片分析](../../../src/crates/concat-footage/src/material.rs) · [批处理与区间](../../../src/crates/concat-api/src/wire.rs) · [打包配置](../../../android-native/app/build.gradle.kts) · [本机语音](../../../android-native/app/src/main/java/app/concat/editor/models/LocalSpeech.kt) · [字幕模型选择](../../../android-native/app/src/main/java/app/concat/editor/ui/editor/Captions.kt)
