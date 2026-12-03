# 红果视频增强

为红果免费短剧 Android 版提供实时视频超分的 LSPosed 模块。支持追剧页和首页推荐流，可选原画、FSR 1、FSRCNN，以及真人超分的均衡和高画质两档。默认使用 FSR 1，输入上限为 720p，输出为 1080p。也可将当前视频帧发送到 Apple 芯片 Mac，使用 RTX VSR 或 Apple VideoToolbox 超分后回显。

## 安装

1. 安装 APK，在 LSPosed 管理器中启用「红果视频增强」，勾选「红果免费短剧」。
2. 首次启用或更新后强制停止红果，再重新打开。
3. 在「红果视频增强」调整超分模型、分辨率和指示器样式，设置即时应用。

Debug 测试包在推荐流和追剧页显示「对比」悬浮球。展开后可以查看实际算法并实时切换模型，切换结果保留到红果进程退出。对比时原画直接显示解码帧，各档共用播放器的输出连接。

分辨率档位按视频短边计算。输入支持 540p、720p、1080p 和不低于 540p 的自定义值。源短边低于目标或超出不到 5% 时保留源尺寸，恰好高出 5% 也保留。输出支持 1080p、1440p、2160p 和屏幕上限。模块自动读取播放屏幕的物理像素和方向，按视频比例缩放。输出宽度受当前屏幕宽度限制，输出高度受屏幕长边限制。

「FSRCNN」根据实际输入和输出窗口自动选择能覆盖目标宽高的最小倍率。支持原生 2×、3× 和 4×。模型生成的尺寸超过窗口时下采样。输出仍受屏幕尺寸限制。

「真人超分」使用 LiveActionSR 2×，均衡为 16 通道，高画质为 32 通道，需要 OpenGL ES 3.1。模型在 GPU 上恢复亮度细节，并用双线性插值放大色度。片源尺寸已经覆盖播放窗口时直接显示解码画面。需要放大时，先按输入上限准备画面，再执行一次 2× 模型推理。窗口尺寸超过模型输出时使用 EASU 接续放大，状态角标会显示实际处理路径。

「超分遇到问题时」可选择「保持当前模型」「FSR 1」或「原画」。新配置默认保持当前模型，已有配置兼容此前的 FSR 1 回退。FSRCNN 选择保持时，超过 4× 的目标会将模块输出缓冲区限制到模型尺寸。模型无法渲染时保留当前窗口中最近提交的画面，并记录原因。真人超分遇到硬故障且当前窗口尚无可保留画面时恢复原画。

状态角标与模块渲染的视频画面写入同一帧，可在截图和录屏中看到。「简洁」显示该帧的实际处理路径。「详细」还显示实际经过的分辨率、提交帧率、估算丢帧数、平均和 P95 帧耗时。

## Mac 超分

Mac 伴侣程序支持 NVIDIA RTX VSR 1.8.2 的 High Bitrate Low（Mode 16）、Medium（Mode 2）、High（Mode 3）和 Ultra（Mode 4），也可选 Apple VideoToolbox 低延迟超分或直通。在手机设置页选择模型，播放角标显示实际回显路径。远程传输优先采用 HEVC 硬件编解码，连接或推理失败时回退到手机端 FSR 1。

### 构建与启动

在 Apple 芯片 Mac 上使用带 macOS 26 或更新 SDK 的 Xcode、Swift 6.2 或更新版本，并准备 CMake 和 Ninja 供 Metal 库构建使用。

```sh
./mac-server/build-app.sh
./mac-server/create-identity.sh
open -n 'mac-server/.build/Hongguo VSR.app' --args \
  --identity "$PWD/.local/hongguo-mac/identity.p12" \
  --secret-file "$PWD/.local/hongguo-mac/secret.hex"
```

在「超分服务器」填写地址、端口、证书 SHA-256 和 `.local/hongguo-mac/secret.hex` 中的配对密钥。证书指纹由身份生成脚本输出，Mac 启动时也会打印。重新配对可在手机撤销记录，在 Mac 使用新的密钥文件并重启服务。

| 连接 | Mac 启动选项 | 手机设置 |
| --- | --- | --- |
| USB 调试 | 默认监听 `127.0.0.1:45678`。在 Mac 运行 `adb -d reverse --no-rebind tcp:45678 tcp:45678` | 地址 `127.0.0.1`，端口 45678 |
| 局域网 | 增加 `--listen all --bonjour` | 选择「查找局域网 Mac」或输入 Mac 局域网地址 |
| Tailscale | 增加 `--listen <Mac 的 tailnet IP>`，tailnet 策略允许对应手机访问 TCP 45678 | 输入该 IP 或 MagicDNS 名称 |

### 导入 RTX VSR

从 NVIDIA 官方 Linux `nvidia-vfx 0.1.0.1` 软件包解出 `nvvfx/libs/libnvidia-ngx-vsr.so.1.8.2`，按适用许可在本地使用。[官方软件包索引](https://pypi.nvidia.com/nvidia-vfx/)

**Medium、High、Ultra** 共用一次转换流程。转换器核对原始库的 SHA-256，逐档导出独立的 FP16 权重。High 和 Ultra 使用原始模型的 2× 输出头。Mac 通过 MLX 和 Metal 执行这三档推理。

```sh
mkdir -p .local
unzip -p /path/to/nvidia_vfx-0.1.0.1-cp312-abi3-manylinux_2_27_x86_64.manylinux_2_28_x86_64.whl \
  nvvfx/libs/libnvidia-ngx-vsr.so.1.8.2 > .local/libnvidia-ngx-vsr.so.1.8.2
python3 tools/convert-rtx-vsr.py .local/libnvidia-ngx-vsr.so.1.8.2 .local/vsr-models
```

启动 Mac 程序时增加 `--vsr-model-dir "$PWD/.local/vsr-models"`。服务会按手机选定的档位加载并核对对应权重。三档均可使用上面的 USB、局域网和 Tailscale 连接。

**High Bitrate Low（Mode 16）** 使用固定版转换器生成权重并计算哈希。[MLX-DLSS 转换文档](https://github.com/iamwavecut/MLX-DLSS/blob/e6e030caabe5f023bf367dd8328718f7ef8fcf3e/docs/super-resolution.md)

```sh
mlxdlss-weights extract-vsr libnvidia-ngx-vsr.so.1.8.2 .local/vsr.safetensors
shasum -a 256 .local/vsr.safetensors
```

启动 Mac 程序时增加 `--weights "$PWD/.local/vsr.safetensors" --weights-sha256 <上一步哈希>`。可同时提供三档模型目录与 Mode 16 权重。自动档优先选 Mode 16，随后尝试 Apple VideoToolbox。权重、证书和私有密钥保存在本地。

### 真机验证

- 先用「直通 · Mac」对照红果原画，再选 RTX VSR。用同一片段验证 USB、局域网和 Tailscale，观察实际角标、显示帧率、Mac 推理耗时和 Android 诊断。
- 当前回显采用低缓冲，限制返回帧的最大年龄为 100 ms。此值用于控制累积延迟。用外部闪光/提示音测试确认扬声器与蓝牙的实际音画偏差。诊断版可用 `adb logcat -s HongguoSR` 记录可观察的 `audioClock` 和 `videoClock`；验证音频可控且视频可提前提交后再开放 500–3000 ms 的缓冲模式。
- 用 Mac 二进制的 `--benchmark clip.mp4 --model rtx-medium --frames 300 --vsr-model-dir "$PWD/.local/vsr-models"` 测试竖屏样片。将模型改为 `rtx-high`、`rtx-ultra` 分别测高档和超高档。该命令报告串行帧率与推理耗时。Mac 真机持续帧率、同源画质和与 NVIDIA SDK 输出的一致性待实测。540p 到 1080p 优先验收，再测试 720p 到 1440p。
- 切集、暂停、拖动进度、退到后台和拔线时确认本地回退及旧帧隔离。诊断版只记录接口信息，受保护、HDR 及无法确认的播放路径保持本地播放。

协议定义与边界见 [远程视频协议](protocol/README.md)。

Windows 和 Linux 的 NVIDIA RTX 主机也可提供相同的三档模型。[RTX 主机说明](rtx-server/README.md)

## 诊断与验收

- 打开「红果视频增强」→「诊断日志」，可以复制当前日志或清空后重新采集。日志保存在应用私有目录中，会循环保留最近约 192 KiB。
- 有 ADB 时可以用 `adb logcat -v threadtime -s HongguoSR` 实时读取。诊断 APK 只记录播放器接口，视频保留原画。
- 建议先用 FSR 1 分别播放推荐流和追剧页各 15 秒。需要定位时打开详细指示器，记录是否看到了角标和分辨率。再验证滑动、暂停、前后台切换和 FSRCNN。测试不同档位的性能时，每档用同一片段连续播放 60 秒。
- `submittedFps` 统计提交到 Android Surface 的帧。`estimatedDropped` 根据可用的视频时间戳间隔估算。原画与增强的实际显示帧率可用 SurfaceFlinger 帧时间线对比。
- 真人超分用同一段 24–30 fps 的 540p、720p 竖屏片源分别测试原画、均衡和高画质。输出设为 1080p，每次连续播放 60 秒，并对照状态角标与日志确认模型正在运行。提交帧率达到原画基线的 95% 为通过。出现回退时，记录回退原因及回退后的帧率。

## 构建

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 NDK 27.0.12077973，设置 `JAVA_HOME` 和 `ANDROID_HOME`，或在 `local.properties` 中填写 `sdk.dir`。APK 包含 ARM64 输出缓冲区桥接。

Windows 下，若 NDK 在中文路径中报找不到 `stddef.h`，请从纯英文路径的项目副本构建，SDK 和 NDK 也使用纯英文访问路径。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDiagnostic
```

可安装包位于 `app/build/outputs/apk/debug/`，诊断包位于 `app/build/outputs/apk/diagnostic/`。两个构建使用同一个应用 ID，可以用同一个调试签名互相覆盖安装。

FSR 1 使用 [AMD FidelityFX FSR 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR)。FSRCNN 的 2× 使用 [FSRCNNX 1.1 的 8 通道模型](https://github.com/igv/FSRCNN-TensorFlow/releases/tag/1.1)，3× 和 4× 使用 [Saafke 的 FSRCNN-small 权重](https://github.com/Saafke/FSRCNN_Tensorflow/tree/cbd81f25d0c54a57da541957a6c64eb0e40eea25/models)。对应资源和许可见 `app/src/main/assets/`。

重新生成 3×、4× 资源时，把固定版本的两个 `FSRCNN-small_x*.pb` 下载到同一目录，然后运行 `node tools/convert-fsrcnn-small.mjs <模型目录> app/src/main/assets/models`。转换器核对上游文件的 SHA-256。构建 APK 直接使用已转换资源。

真人超分使用 [LiveActionSR-2x 固定版本](https://huggingface.co/PianoNic/LiveActionSR-2x/tree/323758788f666034f36e1d7e6628db7816e31ef3) 的 `balanced.json` 和 `quality.json`。重新打包权重时，将两份文件下载到同一目录并运行 `node tools/convert-live-action-sr.mjs <模型目录> app/src/main/assets/models`。转换器核对上游文件的 SHA-256。权重、MIT 许可和训练素材归属随 APK 一起分发。
