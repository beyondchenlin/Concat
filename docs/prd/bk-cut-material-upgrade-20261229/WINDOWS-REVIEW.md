# Windows 素材库两轮独立审查

2026-12-30。两个独立窗口分别做源码审查。参考基线为 [material-library-android 3cb30c3](https://github.com/beyondchenlin/material-library-android/tree/3cb30c3/android/material-library/src/main/java/cn/dongfangqi/material)。下载实测条件和结果见[下载记录](DOWNLOADS.md)。表内“已改”指当前 Windows 工作区代码。账号登录和交互界面仍需分别验收。

## 第一轮 · 按参考仓库的真实行为核对

| 参考位置 | 影响 | BK CUT Windows |
|---|---|---|
| ShareSource.java 97–127 | 元数据读取追到失败页后，收录条目失去已确认的笔记编号 | 已改。国内短链识别在首个可信作品跳转时停止，正式下载仍核对同一编号 |
| ShareSource.java 408–439、PostMedia.java 90–123 | 相对规范地址被拒绝，单图摘要覆盖视频，轮播缺页仍可能保存封面 | 已改。基于当前页解析规范地址，按媒体类型选源，按最大声明页数验收 |
| AlbumFiles.java 28–55 | 新图集只校验总大小会漏掉相互抵消的逐页损坏 | 已改。新记录逐张保存大小，拒绝单像素占位图。GIF、HEIC、AVIF 仍有解码兼容差距 |
| StudySheet.java 322–358 | 学习稿编辑过程中，后台刷新或切换作品可能丢失未保存文字 | 已改。后台同项刷新保留输入，切换作品、筛选、送快剪和一键剪辑前保存。仍无参考版 400 毫秒自动保存 |
| AnalysisActivity.java 193–208、333–477 | 素材库内还不能逐句回听、修订、检索口播、选镜头和导出片段 | 待接入。保留现有工程级工具，见下方建议 |
| PreviewExport.java 57–59、156–159、ImportActivity.java 62 | CSV 跨设备传递作品清单时没有封面预览 | 待接入带预览的 ZIP 导入和导出 |

## 第二轮 · 按操作顺序查找数据丢失和范围错误

| 复现方法 | 处理结果 |
|---|---|
| 长链下载失败，再粘贴同一笔记的短链，分别立即下载和等编号识别完成 | 已改。保留安全的补下载入口，合并缺失记录及收藏和学习稿。文件发布后恢复也使用相同合并逻辑 |
| 下载时重贴同编号的另一种路径 | 已改。以任务编号和作品键验证回调，不再因地址文本变化丢弃文件 |
| 预取时返回限流，用户立即点补下载 | 已改。写入等待截止时间，入队和出队均检查。登录或验证中止该平台队列 |
| 用博主主页短链打开平台窗口，再跳转至其他人的主页 | 已改。只在初次导航链绑定原主页，后续切换不能重新绑定。未做登录态实测 |
| 原版 CSV 长编号带英文单引号 | 已改。按原版 WorkTable.java 242–249 的保护规则还原编号，验证生成的链接与去重键 |
| 选中另一平台后筛选再导出 | 已改。列表、详情和导出共用筛选条件，导出提示条数。参考 TableActivity.java 116–120 |
| 素材未下载或本地已缺页，点击详情里的快剪、剪辑 | 已改。触发时再次检查可用性，提示先下载，不覆盖当前文案或创建空工程 |

## 后续接入顺序

1. 素材口播复用 [concat-speech 的 transcribe](../../../src/crates/concat-speech/src/transcribe.rs#L1146)。按原片和模型版本缓存时间段，分开保存平台文案、识别文本和人工学习稿。
2. 分镜复用 [concat-footage 的 Shots::of](../../../src/crates/concat-footage/src/shots.rs#L118)。用源时间范围关联口播，按选中顺序送入快剪。需要独立文件时再导出。
3. 补带预览的跨端清单，复用已有 CSV 映射，验证预览和作品编号一致，限制解包路径和总容量。

Windows 代码入口见[工作台及队列](../../../src/crates/concat/src/panes/bkcut_workbench.rs)、[解析与媒体校验](../../../src/crates/concat/src/panes/bkcut_workbench/download.rs)和[平台窗口](../../../src/crates/concat/src/panes/bkcut_workbench/material_browser.rs)。
