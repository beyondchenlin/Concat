# G1 前置收敛检查点（尚未通过阶段门禁）

- 隔离工作区：D:\BK-CAT-sync-20261125；分支：sync/upstream-20261125-desktop。
- 冻结产品：3506d9de30734e663340c67f50c96fdc61fbcf8e；固定上游：c0a87a239677deded9bdc2147c3b15c4c8751d0e；共同祖先：995b205492f2da908cc8aa8c83812008b10ae22f。
- 翻译收敛提交：d35dc813a3b466d358c4b2fa2210b4f37336ca0e。
- 证据根：D:\BK-CAT-sync-evidence-20261125\G1。

## B02 实际结果

- 26 个语言全部从共同祖先与冻结产品逐键提取；574 个新增键/语言；新增及覆盖合计 16182 条；26 条原有键删除。26/26 有效词库在品牌专项修复前逐键等于冻结产品。
- 独立 Rust 加载器 7 项通过（实际编译），包括重复 JSON 键拒绝、原值冲突、占位符、品牌保护和语言回退。原词库已经按两步收敛第一步恢复共同祖先；26 个文件与祖先相等，没有预先复制目标上游。
- scripts/locales.py --check：通过；每种语言 1674 个有效键、零缺失、零废弃，704 条非英文词库字符串与英文相同仍为质量提示。旧键 modelSettings.verification 精确登记保留，而非删除历史词条。
- i18n.rs 实际接入加载器；fonts.rs 保留原有字库断言并附加有效词库字符覆盖。完整原生编译与测试尚在核验，不能将独立加载器测试视为真实界面验收。
- G2 目标新增 hu.json；目标移除 start.lastRunClosed、start.lastRunClosedTitle、start.safeModePhone，但当前产品源代码仍有调用，必须随真实调用点迁移；目标 start.chooseWhereProjectFolder 存在实际调用，不能机械沿用旧产品删除记录。

## B03 实际结果

- scripts/bkcut-brand-check.py 对所有有效词库与三条历史凭据源码标识实施精确检查；5 项正反例测试通过。
- scripts/bkcut-brand-exceptions.json：76 条冻结来源的逐语言/键/值摘要例外，限定真实上游模型镜像、声音来源及 CONCAT_LOG 环境变量；历史凭据摘要域、目标前缀、用户名各精确要求一次。
- 六条历史安装和数据身份标识登记为 G3I 待核查，明确不是发行例外。
- brand-before.json：实际发现 26 处 settings.servesConcatApiWhile 旧显示品牌；brand-repair-fixture-result.json：在隔离样本精确修复后零发现，其他词条不变。运行中原生编译的源码不改变，样本修复待应用到工作树。
- scripts/bkcut-brand-source-inventory.py：源代码与安装身份候选库存 422 条（android 72、identity 60、desktop-rust 265、desktop-ui 25），不是 422 项已确认缺陷，不能视为品牌全范围验收。逐项人工处置与实际界面、安装产物检查待完成。

## B04/B05 实际结果

- scripts/bkcut-replay-runtime.py：可复用隔离回放，使用固定本地 Pi 参考和合成数据，Node 24.12.0。实际复跑 123 通过、0 失败、0 跳过、0 取消；证据 runtime-replay-reusable/result.json。首轮外层统计器不兼容默认测试输出（实际 Node 测试退出 0），已改用 TAP 并重新验证。
- 新增 src/crates/concat-agent/tests/historical_credentials.rs，独立固定摘要向量及旧写新读、新写旧读、回退、作用域隔离、删除测试凭据。随机独立命名空间，不读真实用户密钥。实际原生契约与 Windows 凭据测试尚在核验。
- 未获付费真实模型调用授权，T05b 未执行；T05a 当前仅已证实运行时回放部分，不能代替原生测试。

## 实际合并预演

- locale-checkpoint-preview/summary.json 与 conflict-ledger.json：在 d35dc813 上实际三方预演，61 -> 35 个冲突，减少 26 个；原词库侵入文件数及行数均为零。剩余 workflow 2、android_resource 15、old_android 4、other 14。
- 此为只读诊断，不是 G2 正式合并。G1 完整验收后，对最终前置提交重算冲突，逐项更新台账。

## 状态边界

- 本地隔离分支检查点，不推送、不合入 dev、不安装或发布。
- 独立两轮代码审查、原生测试结果、后续合并及真实安卓设备、独立产品身份和正式签名仍待验收；没有声明 G1 或后续阶段通过。
