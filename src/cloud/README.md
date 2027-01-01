# BK CUT 跨网络工程同步 · 开发与试跑

2027-01-01 · 香港个人试点已部署，只签发了本人电脑和手机的两份设备码。每次处理一个已保存、已关闭的原生工程。产品验收以 [PRD](../../docs/prd/bk-cut-cloud-sync-20270101/PRD.md) 和 [香港试点计划](../../docs/prd/bk-cut-cloud-sync-20270101/PILOT.md) 为准。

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

1. 管理员在自己的服务器初始化服务，给手机和电脑分别签发所有者设备码。设备码是长期凭据，泄露后立即按标签撤销，勿发到群里或放入 URL。
2. 手机上保存后返回工程首页，打开「云同步」。Windows 的入口是「云端工程」。输入可信的 HTTPS 地址和本机设备码，点连接并刷新。关闭窗口后需要重新输入。移动端使用计费网络需勾选允许。
3. 选「发布」并核对素材路径、文件数量和总量。确认会上传工程引用的原片，包括工程目录外的文件。仅用可以分享的测试素材。服务器管理员可读工程和原片。未提交的本地修改无法被别的设备取回。
4. 另一台设备点「下载」，确认后在最近工程列表里打开。修改、保存并退出，选「检查同步」。首次发布后始终按云工程编号关联，工程名相同也不会自动合并。仅改变预览视图不会产生新版。
5. 有「更新」时核对版本。两边都改了会明确询问，确认后先创建独立的「本机冲突副本」，再把云端版本应用到已绑定工程。取消则保持本机内容。副本使用原来的素材引用，不能当作素材备份。
6. 断网后重新连接并选择同一工程。客户端重新查询服务端已接收的偏移，下载端复用本机完整分块。保持应用在前台，当前没有后台自动重试。

## 开发机验证

从仓库根执行。第二条测试需要已配置好项目的 Windows 原生构建环境、Python 和已有依赖。测试程序自行创建临时库、分配回环端口、签发测试设备码，结束时关闭子进程。

```powershell
python -B -m unittest discover -s src/cloud -v
Push-Location src
cargo test --locked -p concat-host --lib projects::cloud -- --include-ignored --nocapture
Pop-Location
```

[服务端测试](test_relay.py) 覆盖并发提交、断点、错误哈希、重放、范围读取、历史权限、撤权、配额和空工程。客户端[往返测试](../crates/concat-host/src/projects/cloud/tests.rs) 使用仓库内 MP4、内置字体、两个独立的应用数据目录和真实 HTTP 服务。它验证预览过期、跨端路径重建、同一工程更新、冲突保留和工程锁。回环测试无法验证公网证书、真机沙盒、系统休眠或视频导出。

### 2027-01-01 本地验证记录

本节保留第一版的基线数据。后续两次独立审查的缺陷、修复方式和复测结果见[云同步审查记录](../../docs/prd/bk-cut-cloud-sync-20270101/REVIEW.md)。

| 检查 | 结果 | 能说明什么 |
| --- | --- | --- |
| Python 中转服务 | 9 项通过 | 含备份后在另一个目录继续提交、检测损坏素材、授权前历史隔离和两个同时写入的请求 |
| Rust 共享客户端 | 2 项通过 | 以 `assets/quickcut/shot-1.mp4` 和 BK Heavy 建工程，3 次提交只有 1 次素材 PUT、1 次 206 下载，共下载 161564 字节。冲突后两份编辑各自保留 |
| Windows | 隔离开发版 0.2.15 编译通过，`--version` 与 `--smoke` 通过 | 能加载依赖并启动主窗口。尚未在窗口内完整操作 HTTPS 流程 |
| Android | 196 项现有 JVM 单元测试通过，ARM64 调试包签名验证通过 | 已比对打包前后原生库 SHA-256，检查 JNI 导出符号和 DEX 内的调用入口。未安装到实体设备 |

本次试验产物在仓库本机的 `.build/cloud-pilot/` 下。Windows 使用 `windows/BK-CUT-cloud.cmd` 指向独立数据目录。Android 为 `BK-CUT-cloud-arm64-debug.apk`，包名 `com.beyondchenlin.bkcut.synctest`，与已有同包名测试版共用应用身份。这些本机构建产物不随源码提交。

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

下表路径统一以 `/cloud/v1/projects` 开始。设备码通过 `Authorization: Bearer …` 传入。所有版本从 1 开始，首次提交的 `base` 为 0。

| 请求 | 约定 |
| --- | --- |
| `GET` 根路径 | 返回服务 ID、身份、创建权限和可见工程的最新版本、作者及时间 |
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
2. 增加系统凭据存储、短期邀请与成员列表、历史恢复、空间预检、取消与进度，再做多工程勾选和「全部同步」。现有手工设备码只适合受控试点。
3. 完成限流、备份恢复、实际线路与迁移演练后再使用真实工程。
