import io
import unittest

from wire import Codec, FRAME, Frame, Kind, MAGIC, Model, ProtocolError, START, StreamSpec
from wire import parameter_sets, receive_packet, send_packet


class SocketBuffer(io.BytesIO):
    def sendall(self, data):
        self.write(data)

    def recv_into(self, target):
        return super().readinto(target[:3])


class WireTests(unittest.TestCase):
    def test_passthrough_requires_explicit_diagnostic_mode(self):
        direct = START.pack(2, 3, 540, 960, 1080, 1920, 30, 24_000_000)
        tier = START.pack(1, 5, 540, 960, 1080, 1920, 30, 24_000_000)
        with self.assertRaises(ProtocolError):
            StreamSpec.parse(direct)
        with self.assertRaises(ProtocolError):
            StreamSpec.parse(tier, diagnostic=True)
        spec = StreamSpec.parse(direct, diagnostic=True)
        self.assertEqual(spec.model, Model.PASSTHROUGH)
        self.assertIsNone(spec.model.mode)

    def test_invalid_parameter_sets_and_frame_sequence(self):
        for malformed in [b"\x00\x00\x01\x67a\x00\x00\x01\x68", b"\x00\x00\x01\xe7a\x00\x00\x01\x68b",
                          b"\x00\x00\x01\x67a\x00\x00\x01\x67b"]:
            with self.assertRaises(ProtocolError):
                parameter_sets(malformed, Codec.AVC)
        with self.assertRaises(ProtocolError):
            Frame.upload(FRAME.pack(3, 0, 100, 1, 0) + b"data", 3)
        with self.assertRaises(ProtocolError):
            Frame.upload(FRAME.pack(1, 0, 100, 0, 0) + b"data", 0)

    def test_real_rtx_modes_keep_distinct_ids(self):
        for model, wire_id, nvidia_mode in [(Model.MEDIUM, 5, 2), (Model.HIGH, 6, 3), (Model.ULTRA, 7, 4)]:
            with self.subTest(model=model):
                spec = StreamSpec.parse(START.pack(2, wire_id, 540, 960, 1080, 1920, 30, 24_000_000))
                self.assertEqual(spec.model, model)
                self.assertEqual(model.mode, nvidia_mode)
                source = Frame.upload(FRAME.pack(1, 10, 1300, 1, 0) + b"sample", 0)
                returned = source.result(b"video", True, model)
                self.assertEqual(FRAME.unpack_from(returned), (1, 10, 1300, 1, wire_id))

    def test_v1_encoding_handles_fragmented_reads(self):
        self.assertEqual(MAGIC, b"HGSR\x01")
        stream = SocketBuffer()
        send_packet(stream, Kind.CONFIG, b"\x67\x68")
        self.assertEqual(stream.getvalue(), b"\x00\x00\x00\x03\x02\x67\x68")
        stream.seek(0)
        self.assertEqual(receive_packet(stream), (Kind.CONFIG, b"\x67\x68"))

    def test_invalid_model_reserved_flags_and_size_are_rejected(self):
        with self.assertRaises(ProtocolError):
            StreamSpec.parse(START.pack(1, 1, 540, 960, 1080, 1920, 30, 24_000_000))
        with self.assertRaises(ProtocolError):
            Frame.upload(FRAME.pack(1, 10, 1000, 2, 0) + b"data", 0)
        with self.assertRaises(ProtocolError):
            receive_packet(SocketBuffer(b"\x00\x40\x00\x01"))

    def test_extracts_parameter_sets_only(self):
        access = b"\x00\x00\x01\x67a\x00\x00\x00\x01\x68b\x00\x00\x01\x65c"
        self.assertEqual(parameter_sets(access, Codec.AVC), b"\x00\x00\x00\x01\x67a\x00\x00\x00\x01\x68b")
        with self.assertRaises(ProtocolError):
            parameter_sets(access, Codec.HEVC)


if __name__ == "__main__":
    unittest.main()
