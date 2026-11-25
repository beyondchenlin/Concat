# G1 前置收敛：词条提取检查点

- 日期：2026-11-25；状态：部分完成，不通过 G1 全阶段门禁。
- 冻结自有提交：3506d9de30734e663340c67f50c96fdc61fbcf8e
- 固定上游：c0a87a239677deded9bdc2147c3b15c4c8751d0e
- 实际共同祖先：995b205492f2da908cc8aa8c83812008b10ae22f
- 新增脚本：scripts/bkcut-extract-locales.py；测试：scripts/test-bkcut-extract-locales.py。
- 只读提取共同祖先与冻结自有版本的差异；读取目标上游只用于冲突检测和品牌候选统计，不复制未来词库。
- 26 种语言各有 574 个新增自有键；新增和覆盖合计 16182 条；每种语言有 1 个原有键删除（start.chooseWhereProjectFolder）。
- 26/26 语言词库重建后与冻结自有版本完全相等；新增键与固定上游没有碰撞；新增和覆盖词条占位符与自有英文库存一致，覆盖词条与共同祖先占位符多重集一致。
- 上游新增 hu.json（匈牙利语）；上游删除了自有覆盖过的 start.lastRunClosed、start.lastRunClosedTitle、start.safeModePhone；仍保留自有版本删除的 start.chooseWhereProjectFolder。后续须结合真实调用点审查，不直接删除或覆盖。
- 932 条上游词库品牌匹配记录仅为候选，不代表已确认品牌缺陷，也不代表全仓品牌检查。
- 测试命令：python scripts/test-bkcut-extract-locales.py；两次实际执行均 5 通过、0 失败。第一轮自审覆盖重建、重复键、碰撞、元数据；第二轮自审增加原有覆盖词条的祖先占位符检查，并重新运行测试及完整提取。不是独立代码评审。
- 本机证据目录：D:\BK-CAT-sync-evidence-20261125\G1\locale-extraction-reviewed；包含 overlay-candidate.json、extraction-report.json、target-brand-candidates.json。初次执行的证据另行保留。
- 执行助手负责当前实施与自审；产品身份审批、正式签名、真机及独立审查仍未落实。不得虚构完成时间或实际工时。
- 当前没有接入运行时叠加加载器，没有恢复原词库，没有执行正式合并；未运行产品编译、产品回归或发行测试。完整品牌白名单、模型脱敏回放、历史凭据兼容回归仍未完成。
- 下一步：先实现并测试叠加加载器、检查现有调用和上述删除键，完善品牌与隔离回归门禁，验证冻结版本行为等价后才恢复祖先词库。G1 验收通过后再重新预演 G2，逐项更新冲突台账。
