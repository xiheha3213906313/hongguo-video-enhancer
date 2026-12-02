# 红果视频增强

为红果免费短剧 Android 版提供实时视频超分的 LSPosed 模块。首版支持追剧页、首页推荐流和三种播放模式。默认使用 GPU 超分，输入上限为 720p，输出为 1080p。

## 安装

1. 安装 APK，在 LSPosed 管理器中启用「红果视频增强」，勾选「红果免费短剧」。
2. 首次启用或更新后强制停止红果，再重新打开。
3. 在「红果视频增强」调整模式、分辨率和指示器样式，设置即时应用。

分辨率档位按视频短边计算。输入支持 540p、720p、1080p 和不低于 540p 的自定义值。源短边低于目标或超出不到 5% 时保留源尺寸，恰好高出 5% 也保留。输出支持 1080p、1440p、2160p 和屏幕上限。模块自动读取播放屏幕的物理像素和方向，按视频比例缩放。输出宽度受当前屏幕宽度限制，输出高度受屏幕长边限制。

「FSRCNN」根据实际输入和输出窗口自动选择能覆盖目标宽高的最小倍率。支持原生 2×、3× 和 4×。模型生成的尺寸超过窗口时下采样。输出仍受屏幕尺寸限制。

「超分遇到问题时」可选择「保持当前模型」「FSR 1」或「原画」。新配置默认保持当前模型，已有配置兼容此前的 FSR 1 回退。保持当前模型时，超过 4× 的目标会将模块输出缓冲区限制到模型尺寸。模型无法渲染时保留最近提交的画面，并在诊断日志记录原因。

「简洁」显示实际算法和倍率。「详细」还显示实际经过的分辨率、提交帧率、估算丢帧数、平均和 P95 帧耗时。

## 诊断与验收

- 打开「红果视频增强」→「诊断日志」，可以复制当前日志或清空后重新采集。日志保存在应用私有目录中，会循环保留最近约 192 KiB。
- 有 ADB 时可以用 `adb logcat -v threadtime -s HongguoSR` 实时读取。诊断 APK 只记录播放器接口，视频保留原画。
- 建议先在 GPU 档分别播放推荐流和追剧页各 15 秒。需要定位时打开详细模式，记录是否看到了角标和分辨率。再验证滑动、暂停、前后台切换以及实验 AI 档。测试不同模式的性能时，每档用同一片段连续播放 60 秒。
- `submittedFps` 统计提交到 Android Surface 的帧。`estimatedDropped` 根据可用的视频时间戳间隔估算。原画与增强的实际显示帧率可用 SurfaceFlinger 帧时间线对比。

## 构建

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 NDK 27.0.12077973，设置 `JAVA_HOME` 和 `ANDROID_HOME`，或在 `local.properties` 中填写 `sdk.dir`。APK 包含 ARM64 输出缓冲区桥接。

Windows 下，若 NDK 在中文路径中报找不到 `stddef.h`，请从纯英文路径的项目副本构建，SDK 和 NDK 也使用纯英文访问路径。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDiagnostic
```

可安装包位于 `app/build/outputs/apk/debug/`，诊断包位于 `app/build/outputs/apk/diagnostic/`。两个构建使用同一个应用 ID，可以用同一个调试签名互相覆盖安装。

GPU 实现使用 [AMD FidelityFX FSR 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR)。AI 的 2× 使用 [FSRCNNX 1.1 的 8 通道模型](https://github.com/igv/FSRCNN-TensorFlow/releases/tag/1.1)，3× 和 4× 使用 [Saafke 的 FSRCNN-small 权重](https://github.com/Saafke/FSRCNN_Tensorflow/tree/cbd81f25d0c54a57da541957a6c64eb0e40eea25/models)。对应资源和许可见 `app/src/main/assets/`。

重新生成 3×、4× 资源时，把固定版本的两个 `FSRCNN-small_x*.pb` 下载到同一目录，然后运行 `node tools/convert-fsrcnn-small.mjs <模型目录> app/src/main/assets/models`。转换器核对上游文件的 SHA-256。构建 APK 直接使用已转换资源。
