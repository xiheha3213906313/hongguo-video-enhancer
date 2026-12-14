"""Exercise the Android wire and TLS implementation against a real CPU-only server."""

from fractions import Fraction
import hashlib
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import unittest

from server import Server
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
    encoder = av.CodecContext.create("libx264" if codec == Codec.AVC else "libx265", "w")
    encoder.width, encoder.height = 96, 160
    encoder.pix_fmt = "yuv420p"
    encoder.framerate, encoder.time_base = Fraction(30), Fraction(1, 30)
    options = {"preset": "ultrafast", "tune": "zerolatency"}
    if codec == Codec.HEVC:
        options["x265-params"] = "pools=none:frame-threads=1:log-level=error"
    encoder.options = options
    encoder.open()
    with (directory / "input.bin").open("wb") as raw:
        stream = PacketFile(raw)
        for index in range(4):
            image = av.VideoFrame(96, 160, "yuv420p")
            for plane, level in zip(image.planes, (40 + 50 * index, 128, 128)):
                plane.update(bytes([level]) * plane.buffer_size)
            image.pts = index
            packet, = encoder.encode(image)
            if not index:
                send_packet(stream, Kind.CONFIG, parameter_sets(bytes(packet), codec))
            send_packet(stream, Kind.FRAME, bytes([packet.is_keyframe]) + bytes(packet))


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
        cert = cls.directory / "cert.pem"
        key = cls.directory / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=localhost", "-keyout", str(key), "-out", str(cert)],
                       capture_output=True, check=True, timeout=30)
        fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
        cls.secret = bytes(range(32))
        (cls.directory / "pin").write_text(fingerprint)
        (cls.directory / "secret").write_text(cls.secret.hex())
        cls.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.context.load_cert_chain(cert, key)

    def test_tls_video_round_trip(self):
        for codec in Codec:
            with self.subTest(codec=codec):
                write_samples(self.directory, codec)
                self.exchange(codec)
                self.check_video(codec)

    def exchange(self, codec):
        service = Server(self.context, self.secret, device=0, diagnostic=True)
        workers = []
        stopped = threading.Event()
        with socket.create_server(("127.0.0.1", 0)) as listener:
            listener.settimeout(0.2)

            def accept():
                while not stopped.is_set():
                    try:
                        peer, _ = listener.accept()
                    except TimeoutError:
                        continue
                    service.limit.acquire()
                    worker = threading.Thread(target=service._connection, args=(peer,), daemon=True)
                    workers.append(worker)
                    worker.start()

            accepting = threading.Thread(target=accept, daemon=True)
            accepting.start()
            try:
                subprocess.run(["java", "-cp", str(self.directory), "dev.hongguo.enhancer.RemoteLoopback",
                                str(listener.getsockname()[1]), str(codec.value), str(self.directory)],
                               check=True, timeout=45)
            finally:
                stopped.set()
                accepting.join(2)
                for worker in workers:
                    worker.join(6)
        self.assertFalse(accepting.is_alive() or any(worker.is_alive() for worker in workers))
        self.assertIsNone(service.media)
        self.assertIsNone(service.control)
        self.assertIsNone(service.ticket)

    def check_video(self, codec):
        decoder = av.CodecContext.create(codec.ffmpeg, "r")
        with (self.directory / "output.bin").open("rb") as raw:
            source = PacketFile(raw)
            kind, config = receive_packet(source)
            self.assertEqual(kind, Kind.CONFIG)
            self.assertEqual(parameter_sets(config, codec), config)
            for index in range(4):
                kind, payload = receive_packet(source)
                self.assertEqual(kind, Kind.FRAME)
                seq, pts, _, _, model = FRAME.unpack_from(payload)
                self.assertEqual((seq, pts, model), (index + 1, index * 33_333, Model.PASSTHROUGH))
                frame, = decoder.decode(av.Packet(payload[FRAME.size:]))
                self.assertEqual((frame.width, frame.height), (192, 320))
                self.assertAlmostEqual(frame.to_ndarray(format="yuv420p")[:320].mean(), 40 + 50 * index, delta=3)
            self.assertEqual(raw.read(1), b"")
