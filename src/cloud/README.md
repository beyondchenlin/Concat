# BK CUT 跨网络工程同步 · 开发与试跑

2027-01-02 · 开发版。以下流程需配套使用更新后的 Android 应用和中转程序。已发布的 Beta 6 和旧版中转仍使用核对码审批，历史记录见[上版复审](../../docs/prd/bk-cut-cloud-sync-20270101/CLIENT-REVIEW.md)。

## 两套连接分别管理

本页只介绍文件同步。Android 在「设置 → 同步连接」或首页「云同步」连接 17423。在同步目录选择工程、视频、BGM 或文案，逐项核对上传下载。视频默认只传资料，原片另选。素材页的单条文案上传只发送当前正文。

语音任务单独使用「设置 → 模型中心与网络服务」，在模型电脑运行 BKCut.Phone.exe --localai 并配置本机 LocalAI。语音连接器使用 17425，不能读写同步库。同步邀请不能调用语音。局域网和未来异地线路遵循[独立配置约定](../../docs/prd/bk-cut-localai-sync-20270102/SERVICES.md)。

## 新版怎么配对

电脑或服务器出码，手机打开「云同步 → 扫码配对」，核对地址后点「确认」。手机会加密保存连接并自动读取目录。配对不会自动传输工程。要传单个工程，点工程卡片「⋯ → 上传」或「⋯ → 下载」，预览后再确认。

**配对码相当于一次授权。** 首个成功兑换的设备可以新建、读写全部个人工程，以及出码前选中的私人库。仅对自己的手机展示，不要分享二维码、配对码或终端截图。一次只保留一个邀请，5 分钟后失效。重新生成或取消可以作废未用的码。已经配对的设备需单独撤销。

**公网服务器**需要安装新版 `relay.py`，使用可信 HTTPS 域名并转发 `/cloud/v1/`。在服务器管理终端操作，以下命令从仓库根目录运行。示例目录和域名仅供测试。老库先备份，`init` 可重复执行以补表。二维码依赖只装在管理端的 Python 虚拟环境内。缺少该依赖仍可手填。

```sh
python -m pip install -r src/cloud/requirements-pairing.txt
python src/cloud/relay.py /srv/bkcut-test init
python src/cloud/relay.py /srv/bkcut-test pair my-phone https://sync.example.org
```

手机扫码时会自动识别服务器和局域网电脑。相机不可用时选「手动输入配对码」，填写 HTTPS 地址和 22 位一次性码。断网后先检查原连接，避免重复使用一次性码。移除本机连接只清除本地记录。

上面的命令默认只授权工程。若需要文案、音乐和素材，可在 `pair` 命令后按需追加 `--library copies --library bgm --library materials`。若需保留逐台核对流程，出码时使用 `--review`，等手机显示核对码后再批准。此模式在批准时选择私人库。

```sh
python src/cloud/relay.py /srv/bkcut-test pair another-phone https://sync.example.org --review
python src/cloud/relay.py /srv/bkcut-test approve another-phone --library copies
```

管理端可按库调整权限，`copies` 是文案，`bgm` 是音乐，`materials` 是素材，包含该库的私人内容。以下是独立操作。撤销后已下载的副本仍保留在设备上。恢复旧数据库后需复核设备授权。

```sh
python src/cloud/relay.py /srv/bkcut-test library my-phone copies allow
python src/cloud/relay.py /srv/bkcut-test library my-phone bgm deny
python src/cloud/relay.py /srv/bkcut-test cancel-pair
python src/cloud/relay.py /srv/bkcut-test revoke my-phone
```

代理应对 `POST /cloud/v1/projects/pair` 单独按来源限速，禁止记录请求体、Authorization 和配对内容。应用内计数按进程生效。老版本的设备码仍可用，私库权限与审批能力以原授权为准。试点服务不支持新版配对时不会自动降级。

### 在同一 Wi-Fi 下继续剪原工程

1. 在电脑打开 `BK-CUT-LAN/BK-CUT-LAN.exe`，选手机能访问的本机内网 IPv4，点「开启同步」。仅在可信家庭或工作网络使用，保持窗口打开。选择「允许附近设备发现」会在所选网卡发布 `_bkcut-sync._tcp`。只允许专用网络访问 TCP 17423，不做公网端口映射。
2. 按需勾选文案、BGM、素材，点「生成手机配对码」。手机点「云同步 → 扫码配对」，核对地址后点「确认」。电脑会自动显示已配对。在窗口底部可撤销手机授权。
3. 无法扫码时，手机点「手动输入配对码 → 改连电脑」，选择自动发现的电脑或手填显示的 HTTPS 地址，再输入证书指纹前 12 位和 22 位一次性码。扫码会携带完整指纹。网络隔离时请先检查路由器是否允许设备互访。
4. 在同一窗口生成本次电脑设备码，显示后全选复制。在 Windows 编辑器「云同步 → 本机局域网中转」粘贴并连接。设备码仅供自己的电脑使用，使用后清理剪贴板。停止服务或重启会使临时电脑码和未完成邀请失效，手机授权保留。
5. 首次用工程卡片上传，另一端从目录下载，以后在同一目标上更新原卡片。手机可分别保存一个公网和一个局域网连接，切换不会转移数据。电脑内网 IP 或证书变化后须重新配对。地址变化会建立新的同步绑定，请核对目标和工程。

本地中转的数据、证书和私钥保存在 `%LOCALAPPDATA%/BK-CUT-LAN`，请保护好此目录。公网试点和家庭中转各有独立的库与授权。旧「手机协同」仍用于生成任务和发送工程副本，其素材同步开关可能涉及整库和远程下载。

源码运行可在仓库根执行以下命令。命令行模式可用 `python src/cloud/lan.py 本机内网IPv4`，加 `--no-discovery` 关闭广播。图形窗口和命令行只需启动一种。

```sh
python -m pip install -r src/cloud/requirements-lan.txt
python src/cloud/lan_panel.py
```

## 为什么选独立的版本服务

在家改完工程后，电脑可能立即关机。手机和朋友要能随时读到同一份完整工程，必须有一台持续在线的机器保存已发布的版本。客户端负责剪辑和导出，服务器只管授权、收发、校验与保存。

| 方案 | 改一行字幕时发生什么 | 两人同时改 | 取舍 |
| --- | --- | --- | --- |
| 沿用现有局域网交接，借助组网工具连接 | 发端要在线，接收端仍然另存新工程 | 留下多份工程，需人判断新旧 | 保留给当面传输。现有网关继续仅供局域网使用 |
| ZIP 整包放 WebDAV 或网盘 | 整包重新上传下载，包括原片 | 要额外设计锁、基准版本和冲突副本 | 适合作为手动归档 |
| **HTTPS 版本服务 + 项目内按内容去重** | 重新提交工程描述，已有视频传输量为零 | 一次只接受一个基于当前版本的提交，另一方保留本机稿 | **本轮实现**。客户端离线可剪，发布后可关机 |
| 版本服务 + OSS 等对象存储 | 同样可复用素材 | 仍由版本服务裁决 | 容量、出网或并发成为瓶颈时迁移素材层，保留工程编号和版本语义 |

两端都已经使用 Rust 原生引擎。复用 `concat-host` 的工程读取、锁、另存副本和成对写入，可以只维护一套更新规则。服务端选 Python 3.11 标准库 + SQLite，方便在开发机和 Debian 上运行同一组测试。4 MiB 分块和版本记录放在同一个数据库里，试点备份只需一致的数据库快照。写事务会串行，最后一块还要重读整份素材做校验。2 GiB 逻辑配额内先测单路传输，记录写锁等待、磁盘占用、峰值内存及原服务延迟。出现持续写阻塞或容量吃紧时再拆分文件存储。更换后端语言也需通过相同的协议测试。

## 用起来是什么样

1. 完成上述配对，或由管理员分别签发所有者设备码。Windows 云同步仍用 HTTPS 地址和设备码，关闭窗口即清空设备码。Android 在「手动输入配对码 → 连接旧版服务器」中可勾选验证后保存。设备码是长期凭据，泄露后立即按标签撤销，勿发到群里或放入 URL。
2. 保存关闭工程。手机点工程卡片「⋯」里的上传或下载。移动端使用计费网络需勾选允许。首次在另一台设备接收时，从首页云同步目录选远端工程下载。
3. 上传前核对素材路径、文件数量和总量。确认会上传工程引用的原片，包括工程目录外的文件。仅用可以分享的测试素材。服务器管理员可读工程和原片。未提交的本地修改无法被别的设备取回。
4. 下载后从最近工程列表打开。首次发布后始终按云工程编号关联，工程名相同也不会自动合并。仅改变预览视图不会产生新版。选错方向时停止并提示。
5. 有「更新」时核对版本。两边都改了会明确询问，确认后先创建独立的「本机冲突副本」，再把云端版本应用到已绑定工程。取消则保持本机内容。副本使用原来的素材引用，不能当作素材备份。
6. 断网后重新连接并选择同一工程。客户端重新查询服务端已接收的偏移，下载端复用本机完整分块。保持应用在前台，当前没有后台自动重试。

### 批量与分库

- 首页云同步连接后可选批量上传、下载全部工程、双向补齐。上传和双向只处理已绑定的工程，下载包含远端未取回项。预览后再确认。未发布的本机稿需单独上传，冲突及目录恢复需单独处理。服务器工程目录上限为 500 项，超过会阻止列举。
- Android 文案面板与常用 BGM 分别选本机上传或浏览远端，可多选后核对。文案仅含正文、分组和集数，下载到当前工程，同组集数冲突跳过。BGM 含音频、名称、收藏、默认音量和淡出，单曲最大 512 MiB。重复内容跳过，变更保存新副本。每库最多 500 条。单素材入口与原有导出并存。
- 两端的全量同步可以勾选工程、文案、常用 BGM、素材，预览上传、下载或双向补齐。默认仅工程。私人库只添加缺少的条目，不镜像删除。素材默认传资料，另选「素材原片」可补传或补下缺少的原片。双边已有原片时不会自动替换。清单变化时按提示重新预览，失败项可重试，已成功项保留。
- Android 批量上传文案只读取最近工程列表中的本机文案，排除外部、隐藏和排除项。批量下载先放入「文案 → 云同步 → 待导入」，选择目标工程后再导入。待导入内容不会自动转发。Windows 在云同步窗口分库查看单边条目，文案下载到工作台文案包。按库操作不会触发旧手机协同的整库同步。

## 开发机验证

从仓库根执行。第二条测试需要已配置好项目的 Windows 原生构建环境、Python 和已有依赖。测试程序自行创建临时库、分配回环端口、签发测试设备码，结束时关闭子进程。

```powershell
python -B -m unittest discover -s src/cloud -v
Push-Location src
cargo test --locked -p concat-host --lib projects::cloud -- --include-ignored --nocapture
Pop-Location
```

[服务端测试](test_relay.py) 覆盖并发提交、断点、错误哈希、重放、范围读取、历史权限、撤权、配额和空工程。客户端[往返测试](../crates/concat-host/src/projects/cloud/tests.rs) 使用仓库内 MP4、内置字体、两个独立的应用数据目录和真实 HTTP 服务。它验证预览过期、跨端路径重建、同一工程更新、冲突保留和工程锁。回环测试无法验证公网证书、真机沙盒、系统休眠或视频导出。

### 2027-01-02 v1.2 回归记录

| 环境 | 本轮结果 |
| --- | --- |
| 中转与局域网 | Python 26 项通过，含回环 TLS、权限分离、临时电脑码失效及手机授权保留。Windows 局域网工具的独立包通过无监听自检，使用 ZXing 3.5.3 解码窗口绘制的二维码矩阵并核对载荷 |
| 共享同步引擎 | 4 项通过，含 Python 实际中转、跨端工程更新、四类预览确认、变更后重新预览和只补素材原片 |
| Windows | 隔离编辑器构建、版本和启动检查通过。工作台新增导入、草稿排除及回收站保护测试通过 |
| Android | ARM64 测试包签名和原生库摘要通过，JVM 测试 229 项通过。x86_64 模拟器通过局域网邀请解析、配对、加密保存、下载、三类私人库落地以及第一版更新至第二版，目录和本地工程 ID 未变 |
| 验收边界 | 香港试点使用已有两份设备码在电脑上验证，详见 [PILOT](../../docs/prd/bk-cut-cloud-sync-20270101/PILOT.md)。尚未验收实体手机相机、真实路由器发现、移动网络切换及两端界面内完整剪辑导出 |

### 2027-01-01 本地验证记录

本节保留第一版的基线数据。后续两次独立审查的缺陷、修复方式和复测结果见[云同步审查记录](../../docs/prd/bk-cut-cloud-sync-20270101/REVIEW.md)。

| 检查 | 结果 | 能说明什么 |
| --- | --- | --- |
| Python 中转服务 | 9 项通过 | 含备份后在另一个目录继续提交、检测损坏素材、授权前历史隔离和两个同时写入的请求 |
| Rust 共享客户端 | 2 项通过 | 以 `assets/quickcut/shot-1.mp4` 和 BK Heavy 建工程，3 次提交只有 1 次素材 PUT、1 次 206 下载，共下载 161564 字节。冲突后两份编辑各自保留 |
| Windows | 隔离开发版 0.2.15 编译通过，`--version` 与 `--smoke` 通过 | 能加载依赖并启动主窗口。尚未在窗口内完整操作 HTTPS 流程 |
| Android | 196 项现有 JVM 单元测试通过，ARM64 调试包签名验证通过 | 已比对打包前后原生库 SHA-256，检查 JNI 导出符号和 DEX 内的调用入口。未安装到实体设备 |

复审版在本机 `.build/sync13-preview/` 下。Windows 从 `Windows/BK-CUT-cloud.cmd` 启动，指向独立数据目录。Android 包名 `com.beyondchenlin.bkcut.synctest`，与已有同包名测试版共用应用身份。两端均为开发包。本机构建产物不随源码提交。

回归时可用 `python src/cloud/lan_panel.py --smoke` 在临时库验证出码、手机确认授权和会话清理，无需开放内网监听。Android 使用专门的一次性 x86_64 模拟器和 `-PsyncProbe=true` 构建的测试应用及 instrumentation，安装后执行 `python src/cloud/android_probe.py emulator-端口`。加 `--lost-reply` 可模拟中转已受理但网关返回 502。两次测试分别使用空白测试包数据，模拟器须已连接模拟 Wi-Fi。此用例验证邀请解析、证书、设备凭据、四类下载及第二版覆盖同一工程目录，不覆盖实体摄像头或路由器广播。

如需单独调试服务协议，在 Linux 上运行以下命令。数据目录与代码目录分开，使用专用非特权账号。每次签发仅打印一次设备码，数据库只存其摘要。

```sh
cd src/cloud
umask 077
DATA="$HOME/bkcut-pilot"
python3 relay.py "$DATA" init
python3 relay.py "$DATA" issue phone --owner
python3 relay.py "$DATA" issue home-pc --owner
python3 relay.py "$DATA" local --port 8765
```

`local` 只在 127.0.0.1 上提供开发用 HTTP。普通客户端只接受 HTTPS 域名，可带端口，不带路径、用户名或查询参数。仅 Rust 测试编译允许回环 HTTP。不要直接开放 8765 或局域网网关。

## 受控 HTTPS 试点

香港实例使用 Nginx、独立目录中的 Waitress 和 systemd，内存上限 160 MiB、逻辑配额 128 MiB。实际环境和回滚方式见 [PILOT](../../docs/prd/bk-cut-cloud-sync-20270101/PILOT.md)。下文 Gunicorn 配置仅供另建环境时参考，勿在香港实例重复部署。使用已安装 Gunicorn 的隔离环境，停止上面的开发进程，从同一代码目录启动一个后台服务，由进程管理器托管。

```sh
export BKCUT_CLOUD_DIR="$HOME/bkcut-pilot"
gunicorn --bind 127.0.0.1:8765 --workers 1 --threads 2 --timeout 120 relay:application
```

给测试域名配置有效证书和访问范围限制。如果现有入口使用 Nginx，可在专用测试虚拟主机中加入以下路径。先核实路径无冲突，检查配置并准备回滚。外层还需设置访问频率和连接数限制，避免记录授权头和正文。

```nginx
location ^~ /cloud/v1/ {
    client_max_body_size 8m;
    proxy_pass http://127.0.0.1:8765;
    proxy_set_header Authorization $http_authorization;
    proxy_set_header Host $host;
    proxy_read_timeout 120s;
    proxy_cache off;
}
```

客户端填写形如 `https://sync.example.org` 的实际测试地址。先确认无设备码请求 `/cloud/v1/projects` 得到 401，再让两台设备分别连接，按试点计划传合成素材。禁止把数据库目录挂到静态站点。

### 给朋友只开一个工程

```sh
python3 relay.py "$DATA" projects
# 从上一条输出第一列复制目标工程的 32 位 ID
read -r PROJECT_ID
python3 relay.py "$DATA" issue friend-pc --project "$PROJECT_ID"
# 需要撤销时再执行下一行
python3 relay.py "$DATA" revoke friend-pc
```

执行 `read` 后粘贴工程 ID 并回车。**只给自己的设备使用 `--owner`**，命令强制指定权限。朋友可读取签发当时的版本、其中的全部素材和后续版本，也可提交新版本。禁止读此前版本、用哈希重挂旧素材或创建其他工程。撤销阻止后续请求，无法收回已经下载的内容。按设备分别签发，标签会作为提交人显示。当前受邀身份按设备分配，换码后需重新下载，先保留未同步的本地修改。

### 运维与迁移

以下命令用 SQLite 在线备份接口生成一致副本并校验版本、素材引用和完整文件哈希。目标必须是新目录，命令成功后输出工程、版本和素材数量。将校验成功的整份副本妥善保存在机外。迁移到另一台机器后，先对接收目录再执行一次 `verify`。失败的副本不能投入使用。

```sh
SNAPSHOT="$HOME/bkcut-backups/$(date -u +%Y%m%dT%H%M%SZ)"
python3 relay.py "$DATA" backup "$SNAPSHOT"
python3 relay.py "$SNAPSHOT" verify
```

- 服务器保存 `relay.sqlite3`，采用 WAL。备份含原片、历史和设备授权记录，需要单独保护。恢复演练在隔离环境进行，核对版本与文件哈希，确认设备撤销状态，避免旧备份恢复已撤销权限。
- 迁到内地时先停写，做最后一次备份，保留数据库中的服务 ID，尽量沿用同一个 HTTPS 地址。客户端绑定按服务地址、服务 ID 和访问身份隔离。若更换域名，本版会视作新服务。旧机只作回滚保留，避免两边同时接收写入。
- 试点只收合成素材。持续监控真实剩余空间。2 GiB 仅计算素材预留和版本正文，数据库页、索引、日志和备份会额外占用磁盘。历史不会自动清理。暂停试点时先停入口和写入，保留本机原稿和可恢复备份。

## 代码与协议

| 位置 | 职责 |
| --- | --- |
| [Windows](../crates/concat/src/cloud_sync.rs) · [Slint](../crates/concat/ui/cloud-sync.slint) | 接收用户确认，后台执行，刷新最近工程 |
| [Android](../../android-native/app/src/main/java/app/concat/editor/ui/projects/CloudProjects.kt) · [JNI](../crates/concat-mobile/src/jni.rs) | 检查计费网络、准备内置字体、调用同一 Rust 入口 |
| [同步判断](../crates/concat-host/src/projects/cloud.rs) | 本机绑定、基准版本、预览凭证、并发保护、冲突副本 |
| [工程转换](../crates/concat-host/src/projects/cloud/pair.rs) · [传输](../crates/concat-host/src/projects/cloud/http.rs) | 转换媒体引用和字体、校验、续传、缓存、成对写入 |
| [中转服务](relay.py) | 管理授权、配额预留、分块、版本及依赖关系 |

下表路径统一以 `/cloud/v1/projects` 开始。除一次性登记外，设备码通过 `Authorization: Bearer …` 传入。所有版本从 1 开始，首次提交的 `base` 为 0。素材目录使用 `/library/materials`，单素材使用 `/library/materials/{key}/…`，与工程媒体清单分开授权。香港试点沿用工程反代前缀。

| 请求 | 约定 |
| --- | --- |
| `POST /pair` | 传 `code, digest`，最多 512 字节。服务端在同一事务中消费邀请并按出码权限授权。仅旧邀请或 `--review` 返回待批准状态。设备长期密钥由手机生成并加密保存 |
| `GET` 根路径 | 返回服务 ID、身份、创建权限和可见工程的最新版本、作者及时间。只有所有者设备能看到待批准申请和核对码 |
| `POST /pairing` | 仅所有者设备。传 `request, approve`，批准或拒绝该次申请。服务器本地批准另走管理命令 |
| `POST /{id}/estimate` | 只读比较 `base, baseTag, assets`，返回新增媒体字节。无此能力的旧服务按素材总量提示 |
| `GET /library/{kind}` 与 `GET /library/{kind}/{id}` | 个人文案和音乐目录或单份内容，分类为 `copies` 或 `bgm` |
| `POST /library/{kind}/save` | 保存不可变副本，返回内容编号和是否已存在。音乐先调用 `POST /library/bgm/prepare` |
| `PUT` 或 `GET /library/bgm/audio/{sha256}` | 与工程共用分块大小，上传校验偏移及摘要，下载最终核对完整音频摘要 |
| `POST /{id}/prepare` | 传 `base, baseTag, assets, projectBytes`，核对版本内容标识和素材、正文合计空间，返回 `chunkBytes, missing[{sha256,offset}]`。每次提交完整引用清单，同设备同工程下不再引用的暂存将释放 |
| `PUT /{id}/uploads/{sha256}` | 传 `Upload-Offset`、`Chunk-Sha256` 和二进制正文。每块 4 MiB，末块可以更小。收齐后验证整文件 |
| `POST /{id}/commits` | 传 `base, baseTag, requestId, project{manifest,nativeDoc,assets}`。同一事务验证依赖、版本号和内容标识，返回 `revision, revisionTag`。重复请求返回原结果 |
| `GET /{id}/versions/{rev}` | 取固定版本，媒体路径只保留引用编号，内置字体按字体族映射 |
| `GET /{id}/versions/{rev}/files/{sha256}` | 只读该版本引用的素材。按 4 MiB 对齐的单块 Range 下载，校验 206、Content-Range、ETag 及最终哈希 |

- 支持 MP4、WebM、WAV、M4A、MP3、AAC、FLAC，每份最多 512 MiB。JPG/JPEG、PNG、WebP 最多 48 MiB。工程请求体最多 7 MiB、4096 个引用、每实例 500 个工程。只同步内置字体引用，未支持的字体或素材会阻止同步。
- 新建工程使用空 `baseTag`，后续使用列表中的 `revisionTag`。旧客户端只传版本号时仍可连接，无法识别备份恢复导致的同号分叉。请同时更新两端测试包。
- 401/403 检查设备授权，409 刷新版本或继续原设备的传输，410/416 重新协商偏移，413 检查大小，422 重新核对素材，507 检查配额。24 小时无活动的暂存不能继续写入或提交，在后续成功准备或提交时清理。
- 本机 `config/cloud-sync` 保存绑定与基准摘要，`data/cloud-sync/media` 存放下载的素材，工程可能直接引用这些文件，不能当普通临时缓存删除。

## 下一个开发批次

1. 在真机和 Windows 上用合成素材完成双向剪辑、导出、断网及重启恢复，核对工程列表和字体。对授权范围、跨平台路径、损坏媒体和磁盘耗尽继续做异常测试。
2. 补齐 Windows 凭据存储、历史恢复、空间预检、取消与进度。现有手工设备码只适合受控试点。
3. 完成限流、备份恢复、实际线路与迁移演练后再使用真实工程。
