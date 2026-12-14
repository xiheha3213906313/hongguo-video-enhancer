from fractions import Fraction
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from pipeline import VideoPipeline
from selftest import LEVELS, check_stream
from wire import Codec, FRAME, Frame, Model, StreamSpec, parameter_sets

try:
    import av
    import numpy
except ImportError:
    av = None


def software_options(codec):
    options = {"preset": "ultrafast", "tune": "zerolatency"}
    if codec == Codec.HEVC:
        options["x265-params"] = "pools=none:frame-threads=1:log-level=error"
    return options


class SoftwareEncoder:
    def __init__(self, codec):
        object.__setattr__(self, "codec", codec)
        object.__setattr__(self, "context", av.CodecContext.create(
            "libx264" if codec == Codec.AVC else "libx265", "w"))

    def __getattr__(self, name):
        return getattr(self.context, name)

    def __setattr__(self, name, value):
        setattr(self.context, name, software_options(self.codec) if name == "options" else value)


@unittest.skipIf(av is None, "PyAV wheel is needed for codec integration tests")
class PipelineTests(unittest.TestCase):
    def test_diagnostic_returns_real_pictures_without_gpu_dependencies(self):
        for codec in Codec:
            with self.subTest(codec=codec):
                spec = StreamSpec(codec, Model.PASSTHROUGH, 96, 160, 192, 320, 30, 2_000_000)
                with patch("pipeline.RtxVsr") as gpu:
                    levels = check_stream(spec, device=0)
                    gpu.assert_not_called()
                self.assertEqual(len(levels), len(LEVELS))
                for actual, expected in zip(levels, LEVELS):
                    self.assertAlmostEqual(actual, expected, delta=4)

    def exercise(self, codec, model):
        input_width, input_height = 80, 64
        source_codec = SoftwareEncoder(codec)
        source_codec.width, source_codec.height = input_width, input_height
        source_codec.pix_fmt = "yuv420p"
        source_codec.framerate, source_codec.time_base = Fraction(30), Fraction(1, 30)
        source_codec.options = {}
        source_codec.open()
        packets = []
        for index in range(3):
            image = av.VideoFrame(input_width, input_height, "yuv420p")
            for plane, level in zip(image.planes, (128 + index * 8, 128, 128)):
                plane.update(bytes([level]) * plane.buffer_size)
            image.pts = index + 1
            packets.extend(source_codec.encode(image))
        self.assertEqual(len(packets), 3)

        def create(name, mode):
            if name.endswith("_nvenc"):
                return SoftwareEncoder(codec)
            return av.CodecContext.create(name, mode)

        mock_av = SimpleNamespace(CodecContext=SimpleNamespace(create=create),
                                  VideoFrame=av.VideoFrame, Packet=av.Packet)
        spec = StreamSpec(codec, model, input_width, input_height, 160, 128, 30, 2_000_000)
        with patch.dict("sys.modules", {"av": mock_av}), patch("pipeline.RtxVsr") as engine:
            effect = engine.return_value
            effect.apply.side_effect = lambda image: numpy.repeat(numpy.repeat(image, 2, axis=0), 2, axis=1)
            pipeline = VideoPipeline(spec, device=0)
            pipeline.configure(parameter_sets(bytes(packets[0]), codec))
            returned = []
            for index, packet in enumerate(packets, start=1):
                returned.extend(pipeline.process(Frame(index, index * 32_000, index * 100,
                                                       packet.is_keyframe, 0, bytes(packet))))
            pipeline.close()

        self.assertEqual(effect.apply.call_count, 3)
        effect.close.assert_called_once()
        self.assertEqual(len(returned), 3)
        decoder = av.CodecContext.create(codec.ffmpeg, "r")
        for index, (config, payload) in enumerate(returned, start=1):
            self.assertEqual(FRAME.unpack_from(payload)[:3], (index, index * 32_000, index * 100))
            self.assertEqual(FRAME.unpack_from(payload)[4], model)
            if index == 1:
                self.assertEqual(parameter_sets(config, codec), config)
            else:
                self.assertIsNone(config)
            frame, = decoder.decode(av.Packet(payload[FRAME.size:]))
            self.assertEqual((frame.width, frame.height), (160, 128))

    def test_avc_medium_and_high(self):
        for mode in (Model.MEDIUM, Model.HIGH):
            with self.subTest(mode=mode):
                self.exercise(Codec.AVC, mode)

    def test_hevc_ultra(self):
        self.exercise(Codec.HEVC, Model.ULTRA)


if __name__ == "__main__":
    unittest.main()
