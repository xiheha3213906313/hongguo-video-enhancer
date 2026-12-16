# 红果视频增强

为红果免费短剧 Android 版提供实时视频超分的 LSPosed 模块。支持追剧页和首页推荐流，可选原画、FSR 1、FSRCNN，以及真人超分的均衡和高画质两档。默认使用 FSR 1，输入上限为 720p，输出为 1080p。远程模式可连接 Apple 芯片 Mac 或 Windows、Linux RTX 主机。本地模型不需要服务器。

## 先验证本机播放

建议先使用 **Compact 普通版**。使用 Android 9 或更新系统，手机端需要 OpenGL ES 3.0。要增强红果内的画面，还需要已正常工作的 LSPosed 和兼容的红果播放页面。

1. 按[构建说明](#构建)生成并安装 `app-compact.apk`，先打开一次「红果视频增强」，保留 FSR 1，点「本机渲染自检」。正常时显示「已验证测试帧」。这一步用合成图检查像素明暗、算法和输出窗口，无需红果或服务器。
2. 在 LSPosed 中启用「红果视频增强」，作用域只勾选「红果免费短剧」`com.phoenix.read`。首次启用或更新后强制停止红果，再重新打开。
3. 在推荐流和追剧页各播放一段普通 SDR 视频，查看视频上的实际算法角标。切回设置页可查最近 5 分钟的记录，模块进程被系统回收后记录会重置。持久诊断日志仍可在「诊断日志」查看。
4. 确认本机正常后，再逐项测试模型、转屏、切集和远程播放。修改设置会尝试实时应用。Debug 对比球的临时选择优先于设置页。

| 现象 | 下一步检查 |
| --- | --- |
| 自检超时、黑帧或失败 | 先选 FSR 1 重试，查看日志中的 EGL、着色器和模型错误。远程选项的本机自检只测手机端 FSR 1 |
| 自检通过，没收到红果记录 | 检查安装的版本、作用域和红果主进程是否重新启动。有 ADB 时用 `adb logcat -v threadtime -s HongguoSR` 查找 `module loaded` |
| 显示「红果已加载」，没有算法记录 | 加载模块并不保证播放器已接入。查找 `playback classes`、`binding`、`firstFrame`、`original` 和 `restored original surface`，排除仅记录接口的 Diagnostic 版 |
| 有角标，显示「原尺寸」「缩放」或「锐化」 | 打开「详细」查看处理尺寸。输出无需放大时可能没有超分阶段 |
| 选了远程，仍显示「手机」 | 在「超分服务器」测试配对。再确认所选模型与服务器模式匹配，并查看 SDR 确认、编解码和回退日志。若出现「回传帧超时」，先降到 360p，用 USB 直通排查网络和模型耗时 |

接入只针对红果主进程的推荐流和横竖屏追剧页。模块分别查找 TTVideoEngine、TTPlayer、TextureRender 和 TTWindowClient，组件晚加载时会重试。系统 MediaCodec 兜底只尝试已启动、具备视频尺寸、能识别到播放窗口且没有其他路径接管的解码器。对于没有视频标签的小窗口会等待符合播放尺寸。受保护画面、安全窗口和已识别的 HDR 视频保留原播放路径。未确认源尺寸时可以按窗口尺寸在本机尝试渲染。

部分设备首次创建 EGL 环境较慢。此时先保持原画，等渲染线程就绪并重新核对当前窗口、设置和视频状态后再切换。后台准备超过 4 秒仍未完成时保留原画，可在诊断日志中查找 `EGL initialization unavailable`。切换视频或关闭增强后，已失效的窗口不会再接收这次准备的结果。

切集时，如果同一个 SurfaceTexture 正在转移到另一个 TextureView，模块会暂停提交画面和远程传输，最多等待新窗口布局 1.2 秒。回到原画时，先让出显示窗口，等播放器切回原窗口后再释放解码器原先使用的输入表面。

## 本地模型与状态

Debug 测试包在推荐流和追剧页显示「对比」悬浮球。展开后可以查看实际算法并实时切换模型，切换结果保留到红果进程退出。对比时原画直接显示解码帧，各档共用播放器的输出连接。

分辨率档位按视频短边计算。输入支持 540p、720p、1080p 和不低于 540p 的自定义值。源短边低于目标或超出不到 5% 时保留源尺寸，恰好高出 5% 也保留。输出支持 1080p、1440p、2160p 和屏幕上限。模块自动读取播放屏幕的物理像素和方向，按视频比例缩放。输出宽度受当前屏幕宽度限制，输出高度受屏幕长边限制。

「FSRCNN」根据实际输入和输出窗口自动选择能覆盖目标宽高的最小倍率。支持原生 2×、3× 和 4×。模型生成的尺寸超过窗口时下采样。输出仍受屏幕尺寸限制。

「真人超分」使用 LiveActionSR 2×，均衡为 16 通道，高画质为 32 通道，需要 OpenGL ES 3.1。模型在 GPU 上恢复亮度细节，并用双线性插值放大色度。片源尺寸已经覆盖播放窗口时直接显示解码画面。需要放大时，先按输入上限准备画面，再执行一次 2× 模型推理。窗口尺寸超过模型输出时使用 EASU 接续放大，状态角标会显示实际处理路径。

「超分遇到问题时」可选择「保持当前模型」「FSR 1」或「原画」。新配置默认保持当前模型，已有配置兼容此前的 FSR 1 回退。FSRCNN 选择保持时，超过 4× 的目标会将模块输出缓冲区限制到模型尺寸。「保持当前模型」只用于温度、性能和倍率等限制。无法继续渲染时会记录原因并尝试恢复原画，避免停在最后一帧。等待首帧超时也会尝试恢复原画。

状态角标与模块渲染的视频画面写入同一帧，可在截图和录屏中看到。「简洁」显示该帧的实际处理路径。「详细」还显示实际经过的分辨率、提交帧率、估算丢帧数、平均和 P95 帧耗时。

## 远程播放

先在「超分服务器」填写服务器地址、端口、证书 SHA-256 和独立的 64 位十六进制配对密钥，点「测试配对」后保存。测试只验证 TLS 证书和密钥。实际播放还需双方编解码器、模型、网络时延和视频源都满足条件。只有选用远程模型、红果在前台且视频可见、已运行的解码器明确报告 SDR 时，才允许上传画面。撤销配对会关闭当前转发连接。请勿提交密钥、证书私钥或个人日志。

| 主机 | 手机端先选 | 验证范围 |
| --- | --- | --- |
| Mac | 远程直通（诊断） | 验证手机与 Mac 的传输及编解码，再切换 Apple 或已安装权重的 RTX 模型 |
| 普通电脑 | 远程直通（诊断） | 使用 [Python 诊断服务器](rtx-server/README.md#无显卡时排查传输问题)，无需显卡 |
| Windows 或 Linux RTX 主机 | Medium、High 或 Ultra | [安装 NVIDIA 依赖并运行显卡自检](rtx-server/README.md)，服务启动时去掉 `--diagnostic` |

**Android Diagnostic 安装包**只探测播放器接口。要验证远程直通，请安装 Compact 或 Debug，在模型选项中选择「远程直通（诊断）」。

## Mac 超分

Mac 伴侣程序支持 NVIDIA RTX VSR 1.8.2 的 High Bitrate Low（Mode 16）、Medium（Mode 2）、High（Mode 3）和 Ultra（Mode 4），也可选 Apple VideoToolbox 低延迟超分或直通。在手机设置页选择模型，播放角标显示实际回显路径。远程传输优先采用 HEVC 硬件编解码，连接或推理失败时回退到手机端 FSR 1。

### 构建与启动

在 Apple 芯片 Mac 上使用带 macOS 26 或更新 SDK 的 Xcode、Swift 6.3 或更新版本（固定依赖 mlx-swift 0.33.0 要求），并准备 CMake 和 Ninja 供 Metal 库构建使用。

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

- 先用「远程直通（诊断）」对照红果原画，再选 RTX VSR。用同一片段验证 USB、局域网和 Tailscale，观察实际角标、显示帧率、Mac 推理耗时和 Android 诊断。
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

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 NDK 27.0.12077973，设置 `JAVA_HOME` 和 `ANDROID_HOME`，或在 `local.properties` 中填写 `sdk.dir`。APK 包含 arm64-v8a、armeabi-v7a、x86_64 三种原生库。64 位版本支持 16 KB 内存页。原生库无法载入时会尝试使用系统窗口尺寸。

Windows 下，若 NDK 在中文路径中报找不到 `stddef.h`，请从纯英文路径的项目副本构建，SDK 和 NDK 也使用纯英文访问路径。

在项目根目录运行。安装示例需要连接已授权的调试设备，也可以把 APK 复制到手机上手动安装。Windows 使用 `.\gradlew.bat` 替换 `./gradlew`。

```sh
./gradlew :app:testDebugUnitTest :app:assembleCompact
adb install -r app/build/outputs/apk/compact/app-compact.apk
```

| 构建任务 | `app/build/outputs/apk/` 下的安装包 | 用途 |
| --- | --- | --- |
| `:app:assembleCompact` | `compact/app-compact.apk` | 日常播放，R8 压缩，无调试悬浮球 |
| `:app:assembleDebug` | `debug/app-debug.apk` | 对比模型，调试播放 |
| `:app:assembleDiagnostic` | `diagnostic/app-diagnostic.apk` | 仅探测接口，不增强视频 |

三个构建共用应用 ID 和本机调试签名。只有签名一致才能覆盖安装。不同电脑的默认调试密钥通常不同，卸载会清除设置、配对和日志。

### 分项验收

可按机器条件分别运行以下命令。验收脚本使用 Python 3，支持一次指定多项，例如 `python3 tools/verify.py android server`。

| 命令 | 依赖与检查内容 |
| --- | --- |
| `python3 tools/verify.py android` | 上述 Android 构建环境。运行单元测试、Lint，构建三个 APK 和设备测试包，检查入口、资源、架构、JNI、对齐及签名一致性 |
| `python3 tools/verify.py device` | 已连接的 Android 设备或模拟器，需支持 OpenGL ES 3.0。启动设置页，验证本机合成图、H.264 编码器启动、解码器切换到 FSR 1、首帧超时后恢复原画。无需安装红果。Gradle 会安装并在结束后卸载调试应用和测试包，请使用测试设备 |
| `python3 tools/verify.py server` | JDK 17、OpenSSL、PyAV 和 NumPy。运行 CPU 自检及 Java 客户端与 Python 服务端的 TLS 回环，覆盖 AVC、HEVC、错误证书与错误密钥 |
| `python3 tools/verify.py device-server` | 同时具备上述设备与服务端环境，`adb` 在 PATH，连接一台测试设备。安装 Debug 和设备测试 APK，用临时证书及 ADB 反向转发，把合成 AVC 帧发到本机 Python 服务，使用 Android MediaCodec 解码回传视频，验证 FSR 1 和原画恢复。保留 Debug 安装，结束后移除本次转发，不修改配对设置 |
| `python3 tools/verify.py wire` | Swift 6.2 以上可在 Linux 测协议。macOS 同时解析 MLX 依赖，需要 Swift 6.3 以上 |
| `python3 tools/verify.py mac` | Apple 芯片 Mac 和上述 Xcode 工具链。构建并检查应用签名 |

`device-server` 使用连接服务的本地通道和 TLS 转发代码。收到全部测试帧后，从主线程触发与撤销配对相同的断开流程，检查播放器通道结束、TLS 在后台释放，再解码播放。测试使用临时配置，不绑定真实红果进程，不写入配对信息。它适合速度较慢的模拟器，不检查硬件编码器和 100 ms 回显时限。请按[诊断与验收](#诊断与验收)在真机上核实实际播放、回退和切集。

## 模型与许可

FSR 1 使用 [AMD FidelityFX FSR 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR)。FSRCNN 的 2× 使用 [FSRCNNX 1.1 的 8 通道模型](https://github.com/igv/FSRCNN-TensorFlow/releases/tag/1.1)，3× 和 4× 使用 [Saafke 的 FSRCNN-small 权重](https://github.com/Saafke/FSRCNN_Tensorflow/tree/cbd81f25d0c54a57da541957a6c64eb0e40eea25/models)。对应资源和许可见 `app/src/main/assets/`。

重新生成 3×、4× 资源时，把固定版本的两个 `FSRCNN-small_x*.pb` 下载到同一目录，然后运行 `node tools/convert-fsrcnn-small.mjs <模型目录> app/src/main/assets/models`。转换器核对上游文件的 SHA-256。构建 APK 直接使用已转换资源。

真人超分使用 [LiveActionSR-2x 固定版本](https://huggingface.co/PianoNic/LiveActionSR-2x/tree/323758788f666034f36e1d7e6628db7816e31ef3) 的 `balanced.json` 和 `quality.json`。重新打包权重时，将两份文件下载到同一目录并运行 `node tools/convert-live-action-sr.mjs <模型目录> app/src/main/assets/models`。转换器核对上游文件的 SHA-256。权重、MIT 许可和训练素材归属随 APK 一起分发。
