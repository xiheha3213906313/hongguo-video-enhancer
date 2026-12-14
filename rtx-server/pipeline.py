"""Decode Android access units, apply an official RTX VSR mode, and encode the result."""

from fractions import Fraction

from wire import Codec, Model, ProtocolError, parameter_sets


MAX_PENDING = 8


class RtxVsr:
    def __init__(self, spec, device):
        import nvvfx
        import torch

        if not torch.cuda.is_available() or device >= torch.cuda.device_count():
            raise RuntimeError(f"CUDA device {device} is unavailable")
        self.torch = torch
        self.device = torch.device("cuda", device)
        self.output_shape = (3, spec.input_height * 2, spec.input_width * 2)
        with torch.cuda.device(self.device), torch.inference_mode():
            levels = getattr(nvvfx, "QualityLevel", None) or nvvfx.VideoSuperRes.QualityLevel
            quality = levels[spec.model.name]
            if int(quality) != spec.model.mode:
                raise RuntimeError(f"Incompatible NVIDIA Video Effects quality for {spec.model.label}")
            self.effect = nvvfx.VideoSuperRes(quality=quality, device=device)
            try:
                self.effect.output_width = self.output_shape[2]
                self.effect.output_height = self.output_shape[1]
                self.effect.load()
                test = torch.full((3, spec.input_height, spec.input_width), 0.5,
                                  device=self.device, dtype=torch.float32)
                result = self._run(test)
                if not torch.isfinite(result).all().item() or result.abs().max().item() == 0:
                    raise RuntimeError(f"The NVIDIA runtime returned an invalid warm-up image for {spec.model.label}")
            except Exception:
                self.effect.close()
                raise

    def _run(self, source):
        self.torch.cuda.current_stream(self.device).synchronize()
        output = self.torch.from_dlpack(self.effect.run(source).image).clone()
        self.torch.cuda.synchronize(self.device)
        if tuple(output.shape) != self.output_shape:
            raise RuntimeError(f"The NVIDIA runtime returned unexpected dimensions: {tuple(output.shape)}")
        return output

    def apply(self, rgb):
        with self.torch.cuda.device(self.device), self.torch.inference_mode():
            source = self.torch.from_numpy(rgb).to(device=self.device, dtype=self.torch.float32)
            source = source.permute(2, 0, 1).contiguous().div_(255)
            output = self._run(source)
            return (output.clamp_(0, 1).mul_(255).round_().to(self.torch.uint8)
                    .permute(1, 2, 0).contiguous().cpu().numpy())

    def close(self):
        with self.torch.cuda.device(self.device):
            self.effect.close()


class VideoPipeline:
    def __init__(self, spec, device):
        import av

        self.av = av
        self.spec = spec
        self.time_base = Fraction(1, spec.fps)
        self.config = None
        self.capture = {}
        self.enhanced = {}
        self.returned_config = None
        self.decoder = av.CodecContext.create(spec.codec.ffmpeg, "r")
        self.decoder.thread_count = 1
        software = spec.model == Model.PASSTHROUGH
        encoder_name = "libx264" if spec.codec == Codec.AVC else "libx265"
        self.encoder = av.CodecContext.create(encoder_name if software else spec.codec.ffmpeg + "_nvenc", "w")
        self.encoder.width = spec.output_width
        self.encoder.height = spec.output_height
        self.encoder.pix_fmt = "yuv420p"
        self.encoder.time_base = self.time_base
        self.encoder.framerate = Fraction(spec.fps)
        self.encoder.bit_rate = spec.bitrate
        self.encoder.gop_size = spec.fps
        self.encoder.max_b_frames = 0
        # FFmpeg color enums use 1 for BT.709 and limited (MPEG) range.
        self.encoder.color_primaries = 1
        self.encoder.color_trc = 1
        self.encoder.colorspace = 1
        self.encoder.color_range = 1
        if software:
            options = {"preset": "ultrafast", "tune": "zerolatency"}
            if spec.codec == Codec.HEVC:
                options["x265-params"] = "pools=none:frame-threads=1:log-level=error"
            self.encoder.options = options
        else:
            self.encoder.options = {
                "gpu": str(device), "preset": "p2", "tune": "ull", "rc": "cbr",
                "zerolatency": "1", "delay": "0", "rc-lookahead": "0",
            }
        self.encoder.open()
        self.effect = None if software else RtxVsr(spec, device)

    def configure(self, payload):
        if self.config is not None:
            raise ProtocolError("Unexpected upload codec configuration change")
        self.config = parameter_sets(payload, self.spec.codec)

    def process(self, source):
        if self.config is None:
            raise ProtocolError("Expected upload codec configuration before video")
        if len(self.capture) >= MAX_PENDING:
            raise ProtocolError("Upload decoder has accumulated too many frames")
        data = self.config + source.video if source.key else source.video
        packet = self.av.Packet(data)
        packet.pts = packet.dts = source.sequence
        packet.time_base = self.time_base
        self.capture[source.sequence] = source
        for decoded in self.decoder.decode(packet):
            metadata = self.capture.pop(decoded.pts, None)
            if metadata is None:
                raise ProtocolError("Missing metadata for decoded frame")
            if (decoded.width, decoded.height) != (self.spec.input_width, self.spec.input_height):
                raise ProtocolError("The phone changed input dimensions")
            yield from self._encode(decoded, metadata)

    def _encode(self, decoded, metadata):
        if self.effect is None:
            output = decoded
        else:
            rgb = decoded.to_ndarray(format="rgb24", src_colorspace="ITU709")
            output = self.av.VideoFrame.from_ndarray(self.effect.apply(rgb), format="rgb24")
        output = output.reformat(width=self.spec.output_width, height=self.spec.output_height,
                                 format="yuv420p", dst_colorspace="ITU709")
        output.pts = metadata.sequence
        output.time_base = self.time_base
        if len(self.enhanced) >= MAX_PENDING:
            raise ProtocolError("Return encoder has accumulated too many frames")
        self.enhanced[metadata.sequence] = metadata
        for packet in self.encoder.encode(output):
            source = self.enhanced.pop(packet.pts, None)
            if source is None:
                raise ProtocolError("Missing metadata for encoded frame")
            video = bytes(packet)
            new_config = None
            if self.returned_config is None:
                if not packet.is_keyframe:
                    raise ProtocolError("Expected a keyframe to start the return stream")
                new_config = parameter_sets(video, self.spec.codec)
                self.returned_config = new_config
            yield new_config, source.result(video, packet.is_keyframe, self.spec.model)

    def close(self):
        if self.effect is not None:
            self.effect.close()
            self.effect = None
