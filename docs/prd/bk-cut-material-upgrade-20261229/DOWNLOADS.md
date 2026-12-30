# 下载源移植与 Git 修复记录

2026-12-29 · BK CUT Android 与 Windows 开发版 · 配套[总方案](PLAN.md)

独立版基线为 `codex/classic` 的 [3cb30c3](https://github.com/beyondchenlin/material-library-android/commit/3cb30c3)，构建版本 0.9.26。该分支共 209 次提交。按 ShareSource.java、TransferService.java、WorkBrowserActivity.java 三个文件筛出 51 次提交，另查 PostMedia.java 和 AlbumFiles.java。以下按故障归类，列出影响本轮行为的关键提交。一个修复经历多次修改时以最终代码为准。

## 本轮实现

| 独立版提交 | 失败场景 | BK CUT Android 行为 |
|---|---|---|
| [86d37ec](https://github.com/beyondchenlin/material-library-android/commit/86d37ec) [94e0a05](https://github.com/beyondchenlin/material-library-android/commit/94e0a05) [521818c](https://github.com/beyondchenlin/material-library-android/commit/521818c) | 抖音首选地址失效，直连又被高画质候选挤掉 | 收集同作品的多段数据，保留原始查询参数并按完整地址去重。每组最多 96 个来源并给直连保留位置，另可补同一播放标识缺少的 1080p 线路 |
| [3486190](https://github.com/beyondchenlin/material-library-android/commit/3486190) [186a0d7](https://github.com/beyondchenlin/material-library-android/commit/186a0d7) [d6fd9cd](https://github.com/beyondchenlin/material-library-android/commit/d6fd9cd) | 分享页清晰度低，分辨率藏在嵌套结构或编码脚本中 | 解析 RENDER_DATA、多种字段和播放器档位。已登录时可从同作品官方页补充。按声明短边、请求或档位提示确定优先级，再比较像素面积和码率。保留各自来源页 |
| [d4419ef](https://github.com/beyondchenlin/material-library-android/commit/d4419ef) [ff71cac](https://github.com/beyondchenlin/material-library-android/commit/ff71cac) | 可选详情页不可用，或某个版本超时、过大、过期或损坏 | 可选详情失败时保留分享页可用地址。抖音视频可在限定状态码、超时、单版本超限、媒体无效时换线。每个地址仅尝试一次。拒绝访问、验证、限流、Retry-After、存储错误停止 |
| [f9099d2](https://github.com/beyondchenlin/material-library-android/commit/f9099d2) [c02aa36](https://github.com/beyondchenlin/material-library-android/commit/c02aa36) | 抖音两条失败作品的最终分发域名不在普通视频域内，后来又发现嵌套子域 | 仅接受指定 VOD 子域的 302 委派，限定 HTTPS、默认端口、域名及标签层级。仅处理最后一次视频响应。不能当输入、页面、图片或视频候选，不附加平台会话，不继续跳转 |
| [1bfd275](https://github.com/beyondchenlin/material-library-android/commit/1bfd275) [6314513](https://github.com/beyondchenlin/material-library-android/commit/6314513) | 快手返回不可独立播放的流，页面请求档位与实际尺寸不符 | 快手优先前四个候选，另保留一条直连。核对容器、长度、时长、宽高和解码帧。卡片显示实测尺寸，进度显示线路序号，日志区分声明和实测值 |
| [521818c](https://github.com/beyondchenlin/material-library-android/commit/521818c) [9c8dec9](https://github.com/beyondchenlin/material-library-android/commit/9c8dec9) | Instagram 分享令牌被当作作品 ID，或从不相关内容猜测归属 | 先跟随分享链接确认最终作品。拒绝冲突的编号、错误规范页及登录验证页。合并视频只读取已匹配作品的播放字段 |
| [7306a14](https://github.com/beyondchenlin/material-library-android/commit/7306a14) [9c8dec9](https://github.com/beyondchenlin/material-library-android/commit/9c8dec9) [d6fd9cd](https://github.com/beyondchenlin/material-library-android/commit/d6fd9cd) | 自动解析没有拿到视频，原站仍可播放 | 单条失败后有明确视频编号时，以及作品表未下载的视频条目，可打开「浏览器识别」。用户主动播放，识别单一可见播放器，核对归属并确认。再次核对后只下载该地址。受保护媒体和禁止下载的播放器不进入候选 |
| [1d0d216](https://github.com/beyondchenlin/material-library-android/commit/1d0d216) [8b1a318](https://github.com/beyondchenlin/material-library-android/commit/8b1a318) [13dc56f](https://github.com/beyondchenlin/material-library-android/commit/13dc56f) | 图集缺页、多个 CDN 被当作多页、图文和视频混合 | 支持四平台的多种图片字段、快手 atlas 与 Instagram 轮播。按快照核对页数，保持顺序和重复页，单页至多八个镜像。验证图片和视频页，失败清理本次文件，最多 100 页 |
| [0542efc](https://github.com/beyondchenlin/material-library-android/commit/0542efc) [1cf40cb](https://github.com/beyondchenlin/material-library-android/commit/1cf40cb) | 旧文件没有长度字段，单条下载误触发整批队列 | 已有预期字节数时核对长度，旧记录兼容可读非空文件。作品表「下载此条」单独执行，不启动整个补下载队列。完整旧原片保留原路径 |

## 原生代码和验证入口

- [链接与请求](../../../android-native/app/src/main/java/app/concat/editor/material/MaterialSourceParser.kt)、[视频源排序](../../../android-native/app/src/main/java/app/concat/editor/material/MaterialVideoRoutes.kt)、[图集解析](../../../android-native/app/src/main/java/app/concat/editor/material/MaterialAlbum.kt)、[传输与解码](../../../android-native/app/src/main/java/app/concat/editor/material/MaterialTransferService.kt)均为 Kotlin。
- [浏览器识别](../../../android-native/app/src/main/java/app/concat/editor/ui/material/MaterialBrowserScreen.kt)使用 BK CUT 现有 Compose 导航、颜色、按钮和受限 WebView。仅在点击时读取当前页面公开的播放器信息。播放器临时地址不写入作品表。
- [本地回归测试](../../../android-native/app/src/test/java/app/concat/editor/material/MaterialDownloadTest.kt)通过模拟 HTTP 响应驱动真实的 Kotlin 解析和传输代码。未声明的请求会使测试失败。在 android-native 下执行 `./gradlew -Pabis=arm64-v8a :app:testDebugUnitTest :app:assembleDebug`。需要项目已有的生成绑定、Android SDK 和原生库。

## 任务与原片管理

| 对照依据 | BK CUT 实现 |
|---|---|
| [单条下载](https://github.com/beyondchenlin/material-library-android/commit/c83fc25)、[状态恢复](https://github.com/beyondchenlin/material-library-android/commit/9b37bbc) | Android 的[下载队列](../../../android-native/app/src/main/java/app/concat/editor/material/MaterialDownloads.kt)按作品编号保留一份任务。短链先按公开路径登记，确认编号后绑定。提交时保留有时效的原始链接用于本次请求，重试记录只存公开路径。浏览器确认过的播放地址只用一次。 |
| [保存中断处理](https://github.com/beyondchenlin/material-library-android/commit/c4fa5e5) | [文件保存](../../../android-native/app/src/main/java/app/concat/editor/material/DownloadFiles.kt)先写任务专用目录。逐页解码成功后登记校验信息，同卷重命名整个目录，再一次写入作品、媒体索引和队列变更。进程重新启动时，只清理有归属的未验证临时文件。已验证的文件会核对目录、作品、页数和字节数，不覆盖旧工程引用的原片。 |
| [列表下载](https://github.com/beyondchenlin/material-library-android/commit/1cf40cb)、[进度与重试](https://github.com/beyondchenlin/material-library-android/commit/2b7a4bc) | [任务面板](../../../android-native/app/src/main/java/app/concat/editor/ui/material/DownloadQueueButton.kt)显示逐条进度和原因，按批次暂停、继续或只重试失败项。手动暂停让当前作品先完成。登录、验证和限流暂停同批同平台后续条目，网络不可用或存储不足暂停本批。失败项可单独移除，素材与作品资料保留。 |
| [主页选择](https://github.com/beyondchenlin/material-library-android/blob/3cb30c37473210e3b04cde8a90f756d1caa304ac/android/material-library/src/main/java/cn/dongfangqi/material/ProfileActivity.java) | [主页采集](../../../android-native/app/src/main/java/app/concat/editor/material/MaterialProfileScan.kt)核对原主页账号与作品平台，每批最多新增 50 条，同编号去重，连续 6 次无新增暂停。全选排除已有原片，随选择收录作者及卡片资料。 |

重试以作品为单位。重新启动后不会自动联网下载，点击继续时从头获取媒体数据。原始分享链接包含的时效参数不会写入任务记录，平台如果要求它们，需要重新粘贴有效链接。已有完整文件仍沿用原路径。

## Windows 下载

- [Rust 下载模块](../../../src/crates/concat/src/panes/bkcut_workbench/download.rs)对四平台公开作品页、视频、图片分别校验 HTTPS 域名，每跳重新检查。按作品提取多档地址，处理抖音分享页、快手候选及图集、小红书图片和 Instagram 混合轮播。单条最多 512 MiB、100 页。视频通过 concat-media 解码首帧，图片通过 image 实际解码。
- [工作台](../../../src/crates/concat/src/panes/bkcut_workbench.rs)和 [Slint 入口](../../../src/crates/concat/ui/bkcut-workbench.slint)提供单条「下载原片」和按当前平台筛选的「补下载」。收录链接只补资料，下载由用户触发。队列按提交时的作品范围处理，暂停后可以继续，重开工作台后待用户主动恢复。多页作品按原顺序送快剪或一键剪辑。
- 支持一次粘贴多条分享文案，最多提取 50 条有效链接。临时查询参数仅在本次运行中用于原站请求，写盘和 CSV 导出使用公开地址。手动重试时可重新粘贴含有效参数的同一作品链接。
- [平台窗口](../../../src/crates/concat/src/panes/bkcut_workbench/material_browser.rs)使用独立的 WebView2 InPrivate 窗口。在输入栏粘贴链接或选中作品后打开。使用「下载当前作品」解析当前页，「保存正在播放的视频」只接受能确认作品归属的单个可见播放器。打开博主主页后，点击「探测 50 条 / 暂停」，自动滚动读取候选，再勾选「收录所选」或「下载所选」。详见[任务中心与实测范围](TASKS.md)。窗口[读取脚本](../../../src/crates/concat/src/panes/bkcut_workbench/material-page.js)在用户发起下载或点击工具栏时读取页面，不拦截网络，也不导出账号凭据。
- 两端对齐作品归属、同源地址去重、清晰度优先、保留直连、图集完整性和真实解码规则。Android 已登录时可在后台补详情。Windows 普通任务使用公开页，用户主动在平台窗口打开抖音视频详情时，可补同一作品的公开分享页来源，各线路使用各自来源页。登录态留在窗口内。主页扫描为手动分批，队列按平台筛选，未移植安卓的自动滚动和独立批次管理弹窗。
- 进度包括页数、已写入数据量和已知总长时的百分比。只在同次下载内，来源支持强 ETag 时，允许最多两次 Range 续传。只追加匹配 ETag、Content-Range 和长度的 206 数据。提交前逐页校验，写入临时回执，整目录改名后提交工作台索引。异常退出时，根据在途任务编号、作品、逐页 SHA-256 和总长度恢复已验证文件。未完成的传输需要手动继续，重新从头下载。
- 登录、验证、限流停止该平台的后续任务。单个媒体文件的普通 403 停止该作品，连续三个普通失败暂停该平台，其他平台可继续。服务器提供的 Retry-After 支持相对秒数和 HTTP 日期，截止时间保存在工作台，重启后仍有效。保存失败时暂停队列。点击「重试失败」只处理当前筛选范围内符合重试条件的失败及暂停项。

### GitHub 实现依据

| 代码与历史 | 用于 BK CUT 的行为 |
|---|---|
| AutoReachFlow [下载调度](https://github.com/beyondchenlin/auto-reachflow/blob/b6190175abb7f0e87eb7c45c13282bc5749c873e/internal/collection/providers/ytdlp/adapter.go#L658)与[平台解析](https://github.com/beyondchenlin/auto-reachflow/blob/b6190175abb7f0e87eb7c45c13282bc5749c873e/integrations/media-download/worker.py#L283)，提交 [e42c3f3b7a](https://github.com/beyondchenlin/auto-reachflow/commit/e42c3f3b7a)、[a6037c46f5](https://github.com/beyondchenlin/auto-reachflow/commit/a6037c46f5) | 核对分享页、主备地址、来源拒绝后停止回退。沿用 Rust 请求和解码，不依赖 Python、yt-dlp 和外部浏览器账号。 |
| Content OPS 的 dev 分支[原片请求](https://github.com/beyondchenlin/content-ops-platform/blob/5869e9b09f8aed68136149ea557879bf3a28ead0/internal/collection/media_transfer.go)、[分平台暂停](https://github.com/beyondchenlin/content-ops-platform/blob/5869e9b09f8aed68136149ea557879bf3a28ead0/internal/platform/agent_download_circuit.go)及[恢复逻辑](https://github.com/beyondchenlin/content-ops-platform/blob/5869e9b09f8aed68136149ea557879bf3a28ead0/internal/platform/download_http_recovery.go)，提交 [bb17ae46db](https://github.com/beyondchenlin/content-ops-platform/commit/bb17ae46db)、[2dae2b23a8](https://github.com/beyondchenlin/content-ops-platform/commit/2dae2b23a8) | 区分文件受限、平台拒绝和磁盘异常，保留至少 128 MiB 余量，验证实际连接地址，避免重启丢失等待期限。桌面版到期由用户重试。 |
| CreatorHub [分享链接](https://github.com/beyondchenlin/creatorhub/blob/74bcbc512c6ebb157c149ba223d6270f1bfee689/app/engine/share_downloader.py#L270)、[快手作品](https://github.com/beyondchenlin/creatorhub/blob/74bcbc512c6ebb157c149ba223d6270f1bfee689/app/platforms/kuaishou/extract.py#L60)及[传输](https://github.com/beyondchenlin/creatorhub/blob/74bcbc512c6ebb157c149ba223d6270f1bfee689/app/engine/downloader.py#L71) | 处理多链接和粘贴转义、快手 photoH265Url、mainMvUrl、videoResource、图集 CDN 列表及中断续传。 |
| [link-downloader](https://github.com/beyondchenlin/link-downloader/blob/7d517bfe8cdf2f321fc946cbd7d3fec5ff2fb0fe/app/extractors.py#L301)与[多平台发布入口](https://github.com/beyondchenlin/autuofabu/blob/d2c6f397731586de6cdcfed2e325fa68e74e3959/services/publisher/publish_video.py) | 对照抖音短链、主页弹窗地址和发布工作流。保持 BK CUT 的四平台范围，不引入发布任务。 |

## 本轮验证与真机验收

Android 的 37 项单元测试全部通过。[队列用例](../../../android-native/app/src/test/java/app/concat/editor/material/MaterialQueueTest.kt)覆盖多入口并发、短链归属、跨平台暂停、过期重试、进程中断、索引提交失败和混合图集。[主页用例](../../../android-native/app/src/test/java/app/concat/editor/material/MaterialProfileScanTest.kt)覆盖分批、归属与停止条件。

Android 15 x86_64 模拟器上执行了[前台服务测试](../../../android-native/app/src/downloadTest/java/app/concat/editor/material/DownloadInstrumentation.kt)。模拟 HTTP，实际调用系统解码器，坏视频自动切换到 320×180 的有效视频，两页相同图片按顺序分别保存。另用两个进程测试恢复，确认已完成 45% 的中断任务不会自动联网，已验证的原片可恢复入库。调试包为 0.2.14，使用独立包名 `com.beyondchenlin.bkcut.synctest`，同时含 ARM64、x86_64 原生库，APK v2 签名已验证。

Windows 完成包含 Slint 的 concat 库测试构建。在隔离目录运行 `bkcut_workbench --include-ignored --skip public_work_survives_index_interruption`，35 项通过，包含真实 WebView2 离线页面、工作台队列与文件恢复。视频测试通过 `BK_CUT_DOWNLOAD_TEST_CLIP` 使用与 Android 相同的 320×180 测试片。另有独立的公开链接用例，需显式提供 `BK_CUT_PUBLIC_TEST_LINK` 和 `BK_CUT_PUBLIC_TEST_ID`，不会在普通单测时联网。

Windows x64 隔离测试版已通过启动器的 --smoke 检查，使用独立数据目录，主窗口完成初始化后正常退出。测试未自动操作真实平台账号，也未覆盖安装向导或手动点击的完整流程。

### 2026-12-29 实际短链回归

用户提供的两个公开抖音分享样本均由 Android 模拟器的前台服务完成下载、解码并入库。Windows 用完整工作台测试程序下载同样两条短链，使用 concat-media 解码，并在原片目录改名后、作品索引提交前模拟中断。两例均在重新打开工作台时通过摘要核对，第二次打开仍能找到原文件。测试随后清理临时样本。下表记录本次响应，分发节点和可用清晰度可能变化。

| 样本 | 两端实测宽高 | 时长 | 字节数 | 观察结果 |
|---|---|---|---|---|
| A | 1080×1920 | 97.867 秒 | 19,192,296 | 分享页把作品尺寸写成 1080×1920，默认播放请求只有 720p。修复桌面端的排序，只有具体版本的尺寸参与排序，默认请求不会继承外层尺寸。 |
| B | 720×1280 | 26.700 秒 | 2,501,008 | 首条线路跳转到未允许的地址。两端都停止跟随这次跳转，在备用线路完成下载。请求的档位为 1080p，入库按实际解码结果记录。 |

Android 另用文件系统工具计算两份已保存 MP4 的 SHA-256，分别与索引中的摘要一致。重新提交两条短链后，两条记录均找到了已有原片，没有新增媒体线路请求。解析短链本身仍会访问作品页。

## 2026-12-30 Windows 公开作品复测

Windows x64 工作台本地回归 45 项通过。另用同一份测试程序运行 7 条真实公开链接，全部通过。每条都从粘贴解析开始，实际下载并解码，模拟文件发布后、素材库索引提交前退出，然后两次重新载入工作台，核对文件与索引。多图尺寸取首张，字节数取整组文件之和。

| 来源 | 类型 | 实测宽高 | 时长或文件数 | 字节 |
|---|---|---|---|---:|
| 快手短链 | 视频 | 720×1280 | 67.133 秒 | 9,255,371 |
| 快手短链 | 图集 | 1080×1712 | 16 张 | 2,926,480 |
| 小红书 RedNote 中文页 | 视频 | 720×1280 | 165.567 秒 | 27,785,135 |
| 小红书 RedNote 英文页 | 图集 | 1080×810 | 9 张 | 3,803,379 |
| Instagram Reel | 视频 | 720×1280 | 63.572 秒 | 12,241,227 |
| Instagram 帖子 | 单图 | 1440×1459 | 1 张 | 296,501 |
| Instagram 帖子 | 轮播 | 1080×1080 | 3 张 | 1,359,337 |

- 快手补充识别 `v.kuaishouapp.com`。竖版图集使用 `atlas.size` 核对预期页数，缺页时拒绝入库。
- 小红书支持 `xhslink.cn`、RedNote 公开笔记的语言路径和图片、视频域名。根据笔记编号读取详情映射，其他字段含 `new Map()` 时仅解析映射中的 JSON。保存后保留去除查询参数的原始作品路径，避免把已验证的 RedNote 地址覆盖成另一站点的链接。
- Instagram 的静态网页有时返回 HTTP 200 错误页。Windows 下载任务使用单独的 WebView2 InPrivate 目录加载公开作品，核对导航前后的作品编号，遇到登录、验证或限流就停止。媒体传输可使用本机已有的 `HTTPS_PROXY`，仅限无认证的本机 HTTP 代理，遵循 `NO_PROXY`。不修改系统网络配置。
- 首轮国内小红书短链样本能定位笔记编号，随后原站返回暂时不可访问、登录或验证页。后续国内公开分享实测单独记录如下。
- 公开链接测试可额外指定 `BK_CUT_PUBLIC_TEST_PAGES` 和 `BK_CUT_PUBLIC_TEST_KIND`（`video` 或 `album`，单图也按图片集合检查），分别断言文件数、视频时长和媒体类型。测试在隔离目录执行，验证索引中断恢复后清理文件。

## 国内小红书分享链接

2026-12-30 在 Windows 上用公开分享文案复测。三个短链均经原站 302 跳转至 `www.xiaohongshu.com/discovery/item/`，从国内页面返回的媒体地址下载。未登录，未使用 RedNote、第三方解析服务或其他应用的账户数据。

| 分享入口 | 文件 | 解码尺寸 | 时长或页数 | 合计字节 |
|---|---|---|---|---:|
| xhslink.cn | 视频 | 1280×608 | 102.483 秒 | 3,299,168 |
| xhslink.cn | 图集 | 1080×1440（首张） | 7 张 | 826,181 |
| xhslink.com | 图集 | 1080×1440（首张） | 18 张 | 7,531,398 |

图集按原页面的图片顺序计数。含实况照片的笔记本次校验静态图片，未验证实况动图导出。针对另一个失效样本，实测能在第一次跳转确认编号，正式下载遇到原站不可用提示时中止，不保存文件。

测试入口为 `public_work_survives_index_interruption`。对国内短链设置 `BK_CUT_PUBLIC_TEST_IDENTIFY=1` 可先执行收录时的编号识别，不设置则模拟立即下载。测试使用隔离目录，校验成功后清理。仅身份识别时停止在首个确认的笔记地址。下载使用原分享短链重新取得完整参数。索引保留无查询参数的分享地址，避免补下载丢失入口。

本轮完整 Windows 工作台回归 51 项通过，另跑 10 条不同公开作品，共 58 个文件。其中 3 条为国内小红书短链，7 条为上表的跨平台回归样本。国内视频分别在刚粘贴和已识别作品编号两种条件下验证，时长和字节数一致，汇总仅计一次。未登录，未把不可用样本计入成功数。

### 两轮独立审查

[审查记录与后续差距](WINDOWS-REVIEW.md)包含引用的 Java 源码位置、触发条件、Windows 修改范围及文案、分镜、预览包接入建议。

1. 对照参考仓库 [44e4fcf](https://github.com/beyondchenlin/material-library-android/commit/44e4fcf)、[8b1a318](https://github.com/beyondchenlin/material-library-android/commit/8b1a318)、[13dc56f](https://github.com/beyondchenlin/material-library-android/commit/13dc56f) 的识别和图集逻辑。修正了短链后紧跟中文文案、相对规范地址、视频被单图摘要覆盖、Instagram 轮播丢页及不同计数字段冲突。新增国内页面的第二种状态脚本解析。主页短链绑定限于首次导航链。
2. 从工作台操作复查。重贴短链时合并同编号的缺失作品，保留收藏和学习稿。下载回调按任务编号及作品键核对，避免重贴不同路径丢弃已保存的文件。预取收到限流后保存截止时间，出队复查。后台刷新同一条目不覆盖正在输入的学习稿。新图集逐页记录长度，旧索引仍按原有方式校验。

Windows 目前只接收 JPEG、PNG 和 WebP 图片，其他格式仍需补充。登录后的主页收录、手动切换页面和剪辑时间轴的可视化验收仍在下面的检查范围内。

不在仓库中记录分享口令、作品原片、带签名的媒体地址和平台会话。以下是剩余的真机与界面验收清单。

| 场景 | 真机检查方法 | 通过条件 |
|---|---|---|
| 抖音分享短链、多个清晰度、分发跳转 | 用同一作品分别从分享入口和详情页收录，优先复测曾下载失败的作品 | 同一作品只留一条记录，实测宽高与文件相符。首选地址失效时可换线，遇到验证或限流时停止 |
| 快手多码率、直连与图集 | 选择首个版本不能独立播放的作品和含重复页的图集 | 可切换到能解码的版本，导入时间轴后能预览、拖动和听到原声。图集页数与顺序符合原作 |
| 小红书图文、Instagram 分享与轮播 | 对照原帖逐页点开，检查视频页、重复页和不同 CDN 的同一张图片 | 没有串作品或把镜像计为新页。任一页失败时不会发布残缺图集 |
| 自动解析失败 | 打开浏览器识别，播放当前作品，先取消再重试确认，同时测试切换作品 | 取消不入库，页面变更后需重新识别。只保存确认过的作品 |
| 单条补下载与旧工程 | 在有多条待下载的作品表中补一条，重新打开引用已有素材的旧工程 | 其余条目未被启动，工程仍能从原路径播放完整素材 |

新修复应先保留能复现问题的脱敏样例和预期结果，再修改平台解析或重试规则。不要把带令牌的分发地址、Cookie 或完整页面内容提交到仓库。
