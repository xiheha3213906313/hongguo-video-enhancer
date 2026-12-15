"""Exercise the Android wire and TLS implementation against a real CPU-only server."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from loopback import identity, serve
from selftest import LEVELS, samples
from wire import Codec, FRAME, Kind, Model, parameter_sets, receive_packet, send_packet

try:
    import av
    import numpy
except ImportError:
    av = None


ROOT = Path(__file__).resolve().parents[2]
ANDROID = ROOT / "app/src/main/java/dev/hongguo/enhancer"


class PacketFile:
    def __init__(self, file):
        self.sendall = file.write
        self.recv_into = file.readinto


def write_samples(directory, codec):
    with (directory / "input.bin").open("wb") as raw:
        stream = PacketFile(raw)
        for frame in samples(codec, 96, 160, 30):
            if frame.sequence == 1:
                send_packet(stream, Kind.CONFIG, parameter_sets(frame.video, codec))
            send_packet(stream, Kind.FRAME, bytes([frame.key]) + frame.video)


@unittest.skipUnless(av and all(shutil.which(tool) for tool in ("openssl", "java", "javac")),
                     "Requires PyAV, NumPy, OpenSSL and JDK 17")
class AndroidLoopbackTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.directory = Path(temporary.name)
        sources = ("RemoteTls", "RemoteWire", "RemoteSpec", "Resolution", "RemoteFrames", "VideoAlgorithm")
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(cls.directory),
                        *(str(ANDROID / f"{source}.java") for source in sources),
                        str(ROOT / "protocol/tests/RemoteLoopback.java")], check=True, timeout=90)
        cls.context, fingerprint, cls.secret = identity(cls.directory)
        (cls.directory / "pin").write_text(fingerprint)
        (cls.directory / "secret").write_text(cls.secret.hex())

    def test_tls_video_round_trip(self):
        for codec in Codec:
            with self.subTest(codec=codec):
                write_samples(self.directory, codec)
                self.exchange(codec)
                self.check_video(codec)

    def exchange(self, codec):
        with serve(self.context, self.secret) as port:
            subprocess.run(["java", "-cp", str(self.directory), "dev.hongguo.enhancer.RemoteLoopback",
                            str(port), str(codec.value), str(self.directory)], check=True, timeout=45)

    def check_video(self, codec):
        decoder = av.CodecContext.create(codec.ffmpeg, "r")
        decoder.thread_count = 1
        with (self.directory / "output.bin").open("rb") as raw:
            source = PacketFile(raw)
            kind, config = receive_packet(source)
            self.assertEqual(kind, Kind.CONFIG)
            self.assertEqual(parameter_sets(config, codec), config)
            for index, level in enumerate(LEVELS):
                kind, payload = receive_packet(source)
                self.assertEqual(kind, Kind.FRAME)
                seq, pts, _, _, model = FRAME.unpack_from(payload)
                self.assertEqual((seq, pts, model), (index + 1, index * 33_333, Model.PASSTHROUGH))
                frame, = decoder.decode(av.Packet((config if not index else b"") + payload[FRAME.size:]))
                self.assertEqual((frame.width, frame.height), (192, 320))
                self.assertAlmostEqual(frame.to_ndarray(format="yuv420p")[:320].mean(), level, delta=3)
            self.assertEqual(raw.read(1), b"")
