# BK CUT 全量同步上游升级手册

2026-12-30 · 适用于 `beyondchenlin/Concat` 的 `dev` 开发线

**每次升级完整合入开发者选定的 Concat 官方主线节点。开发者决定升级时间和目标，所有尚未纳入的上游变化持续跟踪。** 可以把多次更新合为一批。检查到新提交不会自动合并、签名或发布。

本手册补充[长期同步规范](UPSTREAM-CONTRACT.md)，沿用其分支、数据、权限、验收和发布要求。当前实例及两轮架构复核见[审查记录](reviews/upstream-architecture-20261230.md)。执行新一轮时重新取数，历史 PRD 中的提交、冲突数和验收结果仅供追溯。

## 1. 怎样判断一次全量同步完成

先固定四个提交。**O** 为本轮实际产品起点，**U** 为开发者选定的上游完整提交，**B** 为两者唯一共同基点，**C** 为最终待合入或已合入的产品提交。另记上次通过验收的上游节点 **L**，以识别上次合并后又被回退的内容。

| 检查 | 完成条件 |
|---|---|
| 范围 | 上游为 `jub0t/Concat` 官方主线。可选主线快照或主线上的正式标签所指提交。从 L 到 U 的全部提交、文件、删除与改名均有处置记录，包含构建、依赖、许可、资源和非主交付平台。未合并的 PR 和旁支不自动纳入 |
| 历史 | 集成分支保留真实合并父节点。U 和 O 都是 C 的祖先，进入 dev 后再次验证。只有应急补丁、挑选提交、压缩合并或仅修改版本号都不能代替本轮同步 |
| 内容 | 核对 U 与 C 的全部差异，逐项说明自有增量和必要适配。原功能、修复、测试及删除意图都有去向。不能用整树偏向本地、空合并或仅保留提交历史来消除冲突 |
| 产品 | 上游通用实现优先。保留独立安装身份、签名、数据目录、更新源、权限与自有功能。同步新渠道的代码时，单独决定是否启用该渠道。不得因同步自动接管用户数据、开放助手命令或启动发行 |
| 验收 | 使用实际候选执行适用回归与两轮代码审查。未经验证或仍缺失的必要功能标为待解决，不能登记为已完成。记录本轮之后的上游新提交，下轮从已验收节点继续 |

**选版本的例子。** 若 U 取 v0.2.15，就完整接入截至该标签的历史，标签后的主线变化继续留在待同步清单。若 U 取其后的 main，商店打包、目录逻辑、文档等也要处理。可暂缓整个升级批次。紧急单项修复须记录来源、依赖和回归，后续仍做完整合并。主线继续前进时保持本轮 U 不变，改选目标则重新预演。

## 2. 日常二开的架构边界

**每个需求先查上游现有入口、命令和测试，再决定差异写在哪里。** 优先让 BK CUT 负责产品流程，让 Concat 继续维护通用算法和工程语义。以下是职责划分，具体依赖以 Cargo 和实际调用链为准。

| 职责 | 代码放置与边界 |
|---|---|
| 界面与设备 | Windows 的 Slint、`panes/bkcut_workbench/` 和 Android 的 Compose、`quickcut/`、`material/` 负责交互、文件选择、权限、后台服务与进度。生命周期留在对应平台。两端使用同一套业务输入、结果与错误语义 |
| 自有业务 | 快剪方案、文案、选镜、素材校对、批量任务放在自有模块。共享编排先做无界面的 Rust 函数，输入不可变快照，输出可校验的计划。只有跨端复用确有需要时再建独立 crate。独立模块也要有依赖和测试记录 |
| 适配与执行 | 用窄接口连接桌面、移动桥和现有 API。输入路径、时间单位、轨道、取消和错误显式定义。平台私有操作单独声明，可用性与对外授权分别判断。新增命令不能因 API、MCP 或 UI 可见就自动获得助手写入权限 |
| 上游核心 | 复用 `concat-doc` 的文档、命令与撤销，`concat-host` 的会话、保存与恢复，`concat-footage`、`concat-speech` 的分析，以及原渲染、导出链。每个打开的工程仅由所属原生会话提交。保留锁轨、工程身份、版本、取消、回执和备份校验 |

**依赖方向。** 开发快照中的 `concat-api → concat-footage → concat-host → concat-doc` 是实际存在的一条依赖链。若让 `concat-host` 反向引用 `concat-footage` 就会成环。需要同时调用分析与宿主的编排放在二者的调用方，或由桌面和移动端共同依赖的自有模块中。若由 API 引用该模块，模块不能反向依赖 API。禁止把平台界面类型传进文档层。新增 workspace 成员和平台条件依赖均用两端 Cargo 元数据核实。

### 最先收敛的三条路径

1. **快剪踩点。** 两端现有快剪生成路径调用 `setMediaBeats`，只写标记。复用 `concat_speech::beats::analyse_file` 和 `concat_footage::beat_edit::{paced, lay}`，明确目标音轨、画面轨、素材范围和帧率。参照桌面 `studio/beats.rs` 的 `arrange_on_beats`，在所属会话验证后用 `LayPieces` 提交一次排片。耗时分析完成后复核项目、会话、修订号和锁轨。无节拍或失败要提示，允许用户选顺序拼接。当前助手受控命令未开放 `LayPieces`，不得降级到普通脚本写入。
2. **素材分析。** 快速分镜沿用 `Shots` 和 `Store`。上游逐词结果 `Said` 与产品字幕 `Heard` 语义不同。共享前比较原片指纹、流、模型及版本、语言、覆盖区间和时间精度，仅复用可证明等价的部分。保留作品级校对和高级分镜。用识别调用次数和时间戳验证复用，禁止将句级估时当成精确逐词数据。
3. **工程与接口。** 先为旧工程重开、并发保存、关闭重试、助手拒绝、素材替换建立行为测试，再从 `projects.rs`、`session.rs`、`concat-api/src/lib.rs`、`concat-mobile/src/api.rs` 提取产品适配。将移动端 `material.analyze` 的方法分发收敛到显式类型和错误处理。保留原保存时序、原生写入校验和单一撤销历史。不要在同步提交里顺手重写这些模块。

这是后续开发顺序，尚未实施。需要先行收敛才能合并时，单独提交、验证，更新 O 并重新预演。其余重构放在同步之后。

### 上游覆盖自有功能时

- **完全等价**　用同一问题样本在纯上游和候选中复验，覆盖正常、拒绝、失败、撤销、旧数据和双端行为。验证通过后单独移除重复实现，保留或迁移断言，记录替代提交和回退方式。
- **部分等价**　复用共同部分，保留差异。例如上游 `ReplaceClipMedia` 负责替换，自有代码继续准备过短素材和处理分离音画关系。
- **无等价实现**　独立保留产品扩展。必须修改上游文件时，把接入点缩到必要范围，登记原因、负责人、测试、退出条件。若上游删除或改名，先查替代入口与迁移路径，避免直接恢复旧架构。

## 3. 从检查到合入

以下 PowerShell 示例从仓库根目录开始，同一会话分段执行。第一段只更新本地上游跟踪引用并预演，统计工具会写候选 Git 对象和证据文件。第二段开始才修改本地分支或建立隔离目录。发布、推送和签名始终另行决定。

### A. 固定范围，核对证据

按[同步规范第 3 节](UPSTREAM-CONTRACT.md#3-每周检查内容触发与分级门禁)每周检查，严重数据或兼容问题优先评估。记录开发者决定、候选目标和复查日期。先核对远端地址、当前分支、关联工作树、未推送提交、暂存、未跟踪源码与必要资源。保护原包、用户工程副本、签名材料和回归样本，不把密钥或用户数据加入仓库。若有进行中的开发，预演仅代表所选提交。正式集成前按范围保存改动并重新固定起点。

```powershell
git remote -v
git status --short --branch --untracked-files=all
git worktree list
git branch -vv
git fetch --no-tags upstream main
if ($LASTEXITCODE -ne 0) { throw '获取上游失败，不能使用过期引用' }
$own = git rev-parse --verify 'dev^{commit}'
if ($LASTEXITCODE -ne 0) { throw '无法解析产品起点' }
$tip = git rev-parse --verify 'upstream/main^{commit}'
if ($LASTEXITCODE -ne 0) { throw '无法解析上游主线' }
$target = $tip
# 若开发者选定更早的正式版，在这里改用已核实的完整提交 SHA。
$target = git rev-parse --verify "$target^{commit}"
if ($LASTEXITCODE -ne 0) { throw '目标必须是本地已获取的提交' }
git merge-base --is-ancestor $target $tip
if ($LASTEXITCODE -ne 0) { throw '目标不在本次核实的官方主线历史中' }
$evidence = Join-Path $env:TEMP ("bkcut-sync-" + [guid]::NewGuid())
python scripts/bkcut-upstream-stats.py --repo . --own $own --target $target --out $evidence
if ($LASTEXITCODE -ne 0) { throw '预演未成功生成，检查基点及 Git 版本' }
$summary = Get-Content (Join-Path $evidence 'summary.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$summary | Select-Object own,target,base,exclusive_commits,overlapping_paths,preview_exit,conflict_count,conflicts
git log --oneline "$own..$target"
git diff --find-renames --name-status $summary.base $target
git log --oneline "$target..$tip"
Write-Output $evidence
```

正式标签用 `git ls-remote --tags upstream refs/tags/<标签> 'refs/tags/<标签>^{}'` 核对远端，附注标签取剥离后的提交。勿将同名本地产品标签当官方目标。记录完整 SHA，不把浮动分支名传到后续合并。工具返回成功仅表示预演成功生成，`preview_exit=1` 表示有冲突。查看 `own.json`、`upstream.json`、`merge-preview.txt`、`conflict-ledger.json`。在项目证据区归档，避免只保存在临时目录。

再核实 L 是 O 和 U 的祖先，检查 L 之后的回退、移植和未结项。若 B 已前移，补查 L 到 B 的处置记录。目标已是 O 的祖先时先审内容及回退，不能靠再合一次同一节点恢复被撤销的代码。历史改写、多基点、镜像非快进时保留原引用并查明原因。

### B. 在独立目录集成

只在确认本轮进入实施且起点固定后执行。镜像跟踪本次核实的主线 tip，只快进。产品合并只使用 U，允许选取早于镜像的正式版。若已有镜像被其他工作树使用，先检查其状态，在所属目录按规范快进。以下示例用于镜像尚未建立或已经指向 tip 的情况。

```powershell
if ((git rev-parse dev) -ne $own) { throw 'dev 已变化，重新固定起点' }
$pending = git status --porcelain --untracked-files=all
if ($LASTEXITCODE -ne 0 -or $pending) { throw '先核对并保存工作区，重新预演' }
git show-ref --verify --quiet refs/heads/upstream-mirror
if ($LASTEXITCODE -eq 1) {
    git branch upstream-mirror $tip
    if ($LASTEXITCODE -ne 0) { throw '建立镜像失败' }
}
if ((git rev-parse --verify refs/heads/upstream-mirror) -ne $tip) {
    throw '先核实镜像并仅快进到本轮主线快照'
}
$short = $target.Substring(0,12)
$branch = "sync/upstream-$short"
$wt = Join-Path (Split-Path (Get-Location).Path -Parent) "BK-CAT-sync-$short"
git worktree add -b $branch $wt $own
if ($LASTEXITCODE -ne 0) { throw '隔离目录或分支创建失败，检查同名工作' }
git -C $wt config --get-regexp '^rerere\.'
if ((git -C $wt config --bool --get rerere.enabled) -ne 'true' -or
    (git -C $wt config --bool --get rerere.autoupdate) -ne 'false') {
    throw '按同步规范第 1 节复核仓库级冲突记录设置'
}
git -C $wt merge --no-ff --no-commit $target
$mergeExit = $LASTEXITCODE
if ($mergeExit -notin 0,1 -or (git -C $wt rev-parse --verify MERGE_HEAD) -ne $target) {
    throw '没有进入预期合并，核对错误、目标和已有历史'
}
git -C $wt diff --name-only --diff-filter=U
git -C $wt status --short
```

若已有未检出的镜像落后，在本段命令前先执行 `git merge-base --is-ancestor upstream-mirror $tip`，成功后用独立临时工作树检出镜像并在该目录执行 `git merge --ff-only $tip`。保留原开发目录。复用已有集成分支前核实起点、目标和未完成工作，不能强制覆盖。

### C. 处理冲突和自动合并的文件

按上游意图、产品约束、最终行为逐项记录。检查删除、改名、二进制、生成绑定及同一功能跨文件的变化。复用历史冲突解法后也要人工核实。解决后在隔离目录执行 `git rerere`，按路径手动暂存，核对 `git diff --cached` 和 `git diff --cached --check`，确保无未解决路径、无漏加文件。未经审查不得整批选择任一侧。

| 重点 | 每次检查的内容 |
|---|---|
| Cargo 和原生桥 | 对照上游新增 crate、自有 workspace 成员、路径补丁、功能开关、锁文件和 Android 生成绑定。版本升级后检查 `concat-agent`、`concat-ui` 等自有包。需要刷新锁文件时在隔离目录按目标重新解析并审核差异，避免无关依赖升级 |
| 安装与发布 | 核对 Linux 包名、Inno AppId、MSI UpgradeCode、MSIX 标识与别名、数据目录、更新源、Android 三种身份和版本号。检查 CI 默认分支、触发器、缓存、签名、下载源和禁发脚本。新增工作流在推送前审查，避免自动运行未经认可的任务 |
| 品牌和资源 | 上游原词库与 U 保持一致。自有覆盖、占位符、历史兼容标识、外部服务名称分别复核。运行品牌和源码清单检查，保留许可、归属与模型来源。基线已有失败也要记录和处置 |
| 工程与权限 | 测旧工程、锁轨、迟到保存、关闭重开、成对备份、跨会话拒绝和一次撤销。新增命令覆盖原生端、API、移动桥、助手与 MCP 的正反向用例。失败、取消、超时及重复调用不得造成重复写入 |

以下为候选检查的一部分。Cargo 命令在隔离目录的 `src` 下执行。离线缓存不足时按项目流程补齐依赖后重试。品牌源码扫描读取索引中的路径，先核实新增文件已纳入。

```powershell
Push-Location (Join-Path $wt 'src')
try {
    foreach ($platform in @('x86_64-pc-windows-msvc','aarch64-linux-android')) {
        cargo metadata --locked --offline --format-version 1 --filter-platform $platform > $null
        if ($LASTEXITCODE -ne 0) { throw "依赖校验失败 $platform" }
    }
} finally {
    Pop-Location
}
python "$wt/scripts/bkcut-brand-check.py" --repo $wt
$localeExit = $LASTEXITCODE
$inventory = Join-Path $evidence ("brand-" + [guid]::NewGuid() + ".json")
python "$wt/scripts/bkcut-brand-source-inventory.py" --repo $wt --registry "$wt/scripts/bkcut-brand-source-review.json" --strict --out $inventory
if ($localeExit -ne 0 -or $LASTEXITCODE -ne 0) { throw '品牌或源码清单尚未通过' }
```

### D. 双轮复核、回归与合入

**第一轮查功能。** 按 L 到 U 的变更清单，核对接入、删除、数据格式、跨端依赖与自有功能等价。对照纯上游和候选的同一组样本，登记新增与可退出的产品补丁。

**第二轮查失败路径。** 按修复后的实际提交检查并发、权限、数据恢复、身份隔离、安装升级与回退。复查第一轮结论。记录审查者、问题、修复提交、复验依据和遗留风险。关键改动重新审查。两轮架构设计复核不能替代真实升级时的独立代码审查。

按[同步规范第 3 节](UPSTREAM-CONTRACT.md#3-每周检查内容触发与分级门禁)及[原执行单](prd/bk-cut-upstream-sync-20261125/SYNC-PLAN.md)确定完整测试范围。未建立合格基线或影响未知时使用重大同步流程。以下是重点样本，不能替代原门禁。

- **桌面和共享核心**　旧工程导入、编辑、撤销、字幕、保存重开、渲染导出。播放中切换同名设备、耳机和默认麦克风。测试失败后恢复、原文件保全。
- **Android**　真实 ARM64 原生桥、旋转、前后台、关闭重开、素材权限、导入到导出。按适用条件执行 T14a1、T14a2 和真机专项。记录复用的历史证据及适用理由。
- **BK CUT 差异功能**　快剪使用同一批有已知节拍的素材，核对实际切点、顺序、锁轨、撤销和重开。素材校对只对目标作品生效。助手过期会话、未批准工具和越界写入均须被拒绝。

在隔离分支形成真实合并提交，核对 `git -C $wt rev-list --parents -n 1 HEAD` 的两个父节点依次为 O、U。后续修复单独提交。以最后候选 C 重新核对下列命令，保留完整差异和测试结果。

```powershell
$candidate = git -C $wt rev-parse HEAD
foreach ($ancestor in @($own,$target)) {
    git merge-base --is-ancestor $ancestor $candidate
    if ($LASTEXITCODE -ne 0) { throw "缺少原始祖先 $ancestor" }
}
git diff --find-renames --name-status $own $candidate
git diff --find-renames --name-status $target $candidate
git -C $wt status --porcelain --untracked-files=all
```

逐项解释第一份差异带来的变化，第二份差异留下的产品改动。候选目录须干净。dev 前移时将最新 dev 正常整合进候选，复算差异并重跑受影响检查。通过对应合入要求后，采用保留祖先的合并方式进入 dev，复核最终 dev 的祖先、内容与测试状态。将新验收节点和剩余队列写入台账。正式签名、分发和自动更新使用独立发布流程。

## 4. 失败与下一次同步

- 合并尚未提交时，先确认隔离目录、`MERGE_HEAD` 和需要留存的手工修改，再在该目录决定是否执行 `git merge --abort`。若仅候选失败，保留证据，dev 继续使用合格版本。
- 已合入后，在修复分支查明应撤销的具体提交和父节点。普通合并、外层集成合并和后续修复分别评估。用可审查的反向提交处理，不重写公开历史。数据按兼容性从副本验证恢复，不能仅靠回退程序恢复工程。
- **撤销合并后，原上游提交仍在祖先链中。** 将撤销范围标为待恢复。重新接入时评估撤销该回退或显式恢复修复，重跑 U 与候选差异及样本。仅凭祖先检查通过不能销账。

## 5. 每轮升级记录模板

复制到本轮独立记录，附统计工具生成的文件。每条上游提交和每个产品偏差均可追溯，相关项可以合并记录但要列出覆盖的提交与路径。

| 项目 | 填写内容 |
|---|---|
| 决策 | 日期、开发者、同步或延期原因、下次复查时间、上游 tip、目标之后的待同步范围 |
| 起点 | L、O、B、U 完整 SHA，标签及对应提交，工作区和备份状态，历史回退与未结项 |
| 处置 | 提交、路径、责任人、增删行、上游意图、自有约束、最终实现、退出条件、关联测试 |
| 风险 | 自动合并重点、冲突、复用解法、身份、依赖、授权、数据、回退方案 |
| 验证 | 两轮审查记录、测试命令、设备、结果、未执行项、失败原因、证据路径及复验提交 |
| 结论 | 合并提交及父节点、C、最终 dev、祖先与差异复核、遗留问题、下一轮 L、发行状态 |
