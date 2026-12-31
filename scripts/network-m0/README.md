# BK CUT 网络生成 M0 复现实验

[验收记录](../../docs/prd/bk-cut-network-generation-20261231/M0.md) · [产品需求](../../docs/prd/bk-cut-network-generation-20261231/PRD.md)

本目录只用于隔离实验，未接入发行应用。Windows 上的 Python 进程仅监听回环地址，任务为同步固定样例，不实现通用编辑、上传任意路径、长期密钥或外部计费。不得把这个测试服务开放到局域网或公网。

## 环境

- Windows，Python 3.10，`cryptography`、`zeroconf`。本次分别用 51.0.1、0.152.1。安装依赖使用独立环境。
- 一套可运行的 Windows BK CUT 0.2.15 隔离应用与配套动态库，支持 `concat.exe --worker transcribe`。DLL 必须在程序旁或当前进程的 PATH 中。只使用专用模型目录，工作进程可写入锁及内置 VAD。
- 一个经验证的 Windows audio.cpp CLI 和完整 Qwen3-TTS-12Hz-0.6B-CustomVoice 文件夹。探针按仓库中 `tts-models.json` 的 qwen-06 条目检查 SHA-256。Whisper Tiny 多语言权重放在 `<模型目录>/whisper-models/ggml-tiny.bin`。
- JDK 17、Android SDK 35、Build Tools 35.0.0、Emulator 37.3.10。两台独立可丢弃的 API 35 AndroidWifi 模拟器，ADB 序列号示例为 `emulator-5588` 和 `emulator-5590`。主机应已完成开机并启动过 0.2.15 隔离 Debug APK，应用 ID 为 `com.beyondchenlin.bkcut.synctest`。只给新建的测试模拟器装包。禁止使用生产密钥。
- 可选图片测试需要有足够显存的 CUDA GPU，PyTorch 2.9.0+cu128、torchvision 0.24.0、diffusers 0.35.2、transformers 4.56.2、huggingface-hub 0.35.3、accelerate 1.10.1、safetensors 0.6.2。准备 [SD 1.5 仓库](https://huggingface.co/stable-diffusion-v1-5/stable-diffusion-v1-5/tree/451f4fe16113bff5a5d2269ed5ad43b0592e9a14)的 model_index.json、tokenizer、scheduler、feature_extractor、text_encoder、unet、vae、safety_checker 的配置及 fp16 safetensors 权重。核对模型来源与许可，并在模型根目录的 revision.txt 保存上述提交号。仅从本地加载，保留安全检查器。

## 运行

从仓库根目录执行。按本机路径设置 JAVA_HOME、ANDROID_HOME、PATH、测试专用 Debug keystore 和下方各输入。使用同一 Debug keystore 签名探针和主模拟器里的隔离 APK。每次指定新的输出目录。

```powershell
$work = Join-Path $PWD '.build/network-m0'
$client = 'emulator-5588'
$relay = 'emulator-5590'
adb -s $client shell getprop sys.boot_completed
adb -s $relay shell getprop sys.boot_completed
# 等两者均返回 1，且 wlan0 有不同的 10.0.2.x 地址。
& ./scripts/network-m0/build-probe.ps1 -DebugStore $DebugStore -OutputDir "$work/probe"
adb -s $client install -r "$work/probe/probe.apk"
adb -s $relay install -r "$work/probe/probe.apk"
$inputs = @('--serial',$client,'--desktop',$DesktopExe,'--models',$ModelData,
            '--tts',$AudioCppExe,'--qwen',$QwenDir)
python scripts/network-m0/probe.py @inputs --out "$work/direct"
python scripts/network-m0/probe.py @inputs --relay $relay --withdraw --out "$work/voice"
python scripts/network-m0/probe.py @inputs --relay $relay --image --sd $SdDir --out "$work/image"
```

- 直连测试使用宿主地址 10.0.2.2。Windows 回环广播可能无法穿过虚拟网络，直连成功不可据此判定自动发现成功。
- 双模拟器测试不把可用端口交给主模拟器。Relay 在 AndroidWifi 发布临时服务，并仅向指定模拟器转发 TLS 密文。它只模拟局域网可达的服务入口。实际推理仍然在 Windows 完成。试验结束后停止转发组件。
- `--withdraw` 在临时目录复制约 2.5 GB 的测试权重，生成后将副本的主权重移出模型目录。要求查询变为不可用，陈旧的合成请求收到 HTTP 409。不会改动输入模型。
- 通过 ADB 只投递本次测试的信任锚和临时邀请，不使用 adb reverse 或共享目录搬运结果。每次试验新建隔离工程，使用固定的普通话样本和风景提示词。主模拟器只做 24 kHz PCM 样本裁切。对任意视频、原生校对页面和后台重连均无覆盖。
- 检查退出码、result.json 中的 probe=PASS、nsd、reopened、实际模型返回与预期时长。成功只适用于本次探针。保存该目录的 voice.wav、可选 frame.png、frame.json 及回执。生成文件名在测试目录中固定，旧输出目录不可复用。
- 图片进程使用本地模型、离线环境变量和 Python 审计钩子，无法据此证明原生代码完全无外网。正式断网复验应在仅局域网可达的测试环境中完成。
