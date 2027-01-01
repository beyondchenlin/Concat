# Windows x64 Beta 离线语音包

公开 Beta 安装包包含 NeuTTS Mini 1、3 个内置音色、45 个扩展音色、SenseVoice Small 和对应许可说明。离线材料、权重、录音和生成的可执行文件均保存在版本库之外。

## 准备运行库

在 x64 Visual Studio Developer PowerShell 中使用 Python 3.11+ 和 FFmpeg。构建编辑器需在 Windows 启用桌面版既有语音功能。

- `--neu` 指向受控的 NeuTTS Mini 1 资源目录，含 2.1.0 的 `neutts.h`、安装了同版本 Windows x64 wheel 的 `.venv`、与安卓使用同一索引的 `stage45/assets` 和许可材料。
- `--native` 放置 sherpa-onnx v1.12.40 的 `c-api.h`、NuGet 包 `org.k2fsa.sherpa.onnx.runtime.win-x64` 同版本的两个 DLL、`sherpa-LICENSE.txt`、`SenseVoice-MODEL_LICENSE.md`、`ONNXRuntime-LICENSE.txt` 和 `ONNXRuntime-ThirdPartyNotices.txt`。
- `--sense` 包含 `sensevoice.int8.onnx` 与 `sensevoice.tokens.txt`。版本、来源和校验值见 `concat-speech/src/chinese_transcribe.rs`。
- `--output` 选择含本次 Windows 编辑器的暂存目录。运行库和资源放在 `concat.exe` 同级的 `speech` 子目录。不要把该子目录内的 ONNX Runtime 放到编辑器目录。

```powershell
python scripts/windows-speech/stage.py --neu $neu --native $native --sense $sense --output $payload
```

## 启动与验证

启动器同时编译 `SenseSeed.cs`。仅在新建并校验通过的独立资料目录里调用 `SenseSeed.Install(baseDir, profile, OrdinaryDir)`，旧资料目录保持原样。用户删除模型后可以在设置内重新下载。语音引擎各自用子进程执行，文本及 PCM 走匿名管道。长文本分段，识别使用已有的 24 秒分块和真实字级时间。

```powershell
python -X utf8 scripts/windows-speech/check.py $payload
```

此命令调用 Beta 启动器的 `--smoke` 并在本次新建的诊断目录内测试读写、裁剪、损坏文件与非法音色。诊断目录保留录音和字幕结果。
