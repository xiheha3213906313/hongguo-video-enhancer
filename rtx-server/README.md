# NVIDIA RTX 主机

此服务通过 NVIDIA Video Effects SDK 执行三个标准网络视频超分档位。模型随 NVIDIA 官方 `nvidia-vfx 0.2.0.0` wheel 安装。Windows 或 Linux x86-64 主机需要兼容的 NVIDIA RTX GPU、驱动和支持 CUDA 的 PyTorch。Mac 的 MLX-DLSS 本机移植提供 Mode 16。

| 手机选项 | NVIDIA SDK |
| --- | --- |
| NVIDIA RTX VSR Medium | `QualityLevel.MEDIUM`，Mode 2 |
| NVIDIA RTX VSR High | `QualityLevel.HIGH`，Mode 3 |
| NVIDIA RTX VSR Ultra | `QualityLevel.ULTRA`，Mode 4 |

[官方档位说明](https://docs.nvidia.com/maxine/vfx/latest/Filters/VideoSuperResolution.html) · [NVIDIA 官方 wheel](https://pypi.nvidia.com/nvidia-vfx/) · [NVIDIA Python API](https://docs.nvidia.com/maxine/vfx-python/latest/api.html)

## 安装和显卡自检

在 RTX 主机的 Python 3.12 虚拟环境中安装依赖。以下命令采用 PyTorch CUDA 12.8 wheel。驱动及 CUDA 版本请参照 [NVIDIA SDK 要求](https://docs.nvidia.com/maxine/vfx/latest/index.html)。

```sh
python -m pip install --index-url https://download.pytorch.org/whl/cu128 torch
python -m pip install --extra-index-url https://pypi.nvidia.com -r rtx-server/requirements.txt
python rtx-server/server.py --check
```

`--check` 为三个档位分别启动 HEVC NVENC 和显卡推理，依次输入 4 帧不同亮度的 540×960 测试画面。自检解码返回视频，核对 1080×1920 尺寸、模型编号、帧序、时钟和亮度变化。多卡机器使用 `--gpu INDEX` 选择 CUDA 设备。

## 无显卡时排查传输问题

在项目根目录执行下列命令。诊断模式只接收手机的「远程直通（诊断）」，经 CPU 解码、缩放和编码后返回。它不会调用 RTX 模型，也不能用于推断显卡性能。

```sh
python -m pip install av==17.0.1 'numpy>=1.26,<3'
python rtx-server/server.py --diagnostic --check
```

自检对 AVC 和 HEVC 各跑一轮。每轮应输出 `Verified 4 decoded frames`，亮度接近 40、90、140、190。自检无需配对或开放端口。

首次按下文生成证书和密钥。将启动命令中的 `server.py` 改为 `server.py --diagnostic`。在手机端先「测试配对」，再保存设置并选直通。切回 RTX 时重启服务并去掉 `--diagnostic`，手机同时改选 Medium、High 或 Ultra。普通服务和诊断服务都会拒绝不匹配的请求，防止误把直通当成超分。

## 配对和播放

第一次启动时用 OpenSSL 生成此服务器的独立证书和配对密钥。后续只执行启动命令，重复生成会覆盖已有配对。以下命令可在 Linux 终端或 Windows 的 Git Bash 中运行。

```sh
umask 077
mkdir -p .local/hongguo-rtx
openssl req -x509 -newkey rsa:3072 -nodes -sha256 -days 3650 -subj "/CN=Hongguo RTX VSR" \
  -keyout .local/hongguo-rtx/key.pem -out .local/hongguo-rtx/cert.pem
openssl rand -hex 32 > .local/hongguo-rtx/secret.hex
python rtx-server/server.py --listen 0.0.0.0 \
  --cert .local/hongguo-rtx/cert.pem --key .local/hongguo-rtx/key.pem \
  --secret-file .local/hongguo-rtx/secret.hex
```

在手机「超分服务器」填 RTX 主机的局域网或 Tailscale IP、端口 `45678`、启动日志里的证书 SHA-256 和 `secret.hex` 中的配对密钥。再选 Medium、High 或 Ultra。手机角标取自实际回显帧，断线后沿用本地回退。服务接受单个活动播放会话，默认只监听本机。局域网或 Tailscale 启动时也可将 `--listen` 设为对应接口的 IP。

服务器用 PyAV 解码上传流，按选中档位在 CUDA 上推理，经 NVENC 编码回传。模型执行 2× 超分后，再缩放到手机协商的输出尺寸。内置测试验证了 AVC/HEVC 编解码、帧时间戳和档位编号，实际 RTX 推理和帧率应在目标显卡上用 `--check` 及手机播放验证。
