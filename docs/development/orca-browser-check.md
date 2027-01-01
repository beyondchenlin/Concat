# 在 Orca 里核对香港试点实例

2027-01-01 在 Windows、Orca 1.4.323 和本项目工作区验证。右侧页面由 Orca 管理，直接使用随软件提供的 `orca browser`。这里的命令只读，用于复查控制台，不登录服务器或改变资源。

## 找到已经登录的页面

在对应工作区使用 PowerShell。仅显示匹配的控制台页标题和指定界面文字，页面标识只保存在当前会话里。

```powershell
orca --version
$response = orca browser tab list --json | ConvertFrom-Json
if (-not $response.ok) { throw 'Orca 未返回标签页，请检查当前工作区。' }
$targets = @($response.result.tabs | Where-Object {
    ([uri]$_.url).Host -eq 'swasnext.console.aliyun.com'
})
if ($targets.Count -ne 1) { throw '请确认当前工作区中有且仅有一个目标控制台页，或按标题手动选择。' }
$page = $targets[0].browserPageId
$targets[0].title
orca browser snapshot --page $page --compact |
    Select-String 'tab "服务器概览"|tab "监控"|StaticText "中国香港"|StaticText "峰值公网带宽"'
```

如果已打开多个目标页，应根据当前任务核对所需标签页后再读取，不要默认选第一项。切换页面后重新获取快照，元素引用会变化。监控图没有文字数据时可在本机查看图表，避免把账号、地址、域名、会话标识或图像写入仓库。

## 怎样判断连接是否正常

- 能列出页面并读出目标控制台的界面文字，就已连接到 Orca。使用其他桌面应用的浏览器接口报错不能说明 Orca 失效。
- 能列出页面但找不到目标时，先核对 Orca 工作区和活动标签页。页面明确要求登录时再由用户在原标签页登录。
- 找不到命令时查看本机 Orca 的 CLI 安装情况与 `orca browser --help`。不要复制浏览器凭证、手工填写其他应用的连接参数或结束共享后台进程。

本次核验结论见[香港试点计划](../prd/bk-cut-cloud-sync-20270101/PILOT.md)。Orca 官方项目见 [stablyai/orca](https://github.com/stablyai/orca)。
