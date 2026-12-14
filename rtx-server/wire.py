"""Hongguo remote video protocol v1."""

from dataclasses import dataclass
from enum import IntEnum
import re
import struct


MAGIC = b"HGSR\x01"
CONTROL = 1
MEDIA = 2
MAX_PACKET = 4 * 1024 * 1024
MAX_CONTROL = 64 * 1024
LENGTH = struct.Struct(">I")
START = struct.Struct(">8I")
FRAME = struct.Struct(">QQQBB")
ANNEX_B = re.compile(rb"\x00\x00\x00?\x01")


class ProtocolError(ValueError):
    pass


class Kind(IntEnum):
    START = 1
    CONFIG = 2
    FRAME = 3
    READY = 4
    ERROR = 5


class Codec(IntEnum):
    AVC = 1
    HEVC = 2

    @property
    def ffmpeg(self):
        return "h264" if self is Codec.AVC else "hevc"

    @property
    def parameter_types(self):
        return (7, 8) if self is Codec.AVC else (32, 33, 34)

    def nal_type(self, unit):
        return unit[0] & 31 if self is Codec.AVC else (unit[0] >> 1) & 63


class Model(IntEnum):
    PASSTHROUGH = 3
    MEDIUM = 5
    HIGH = 6
    ULTRA = 7

    @property
    def mode(self):
        if self == Model.PASSTHROUGH:
            return None
        return self.value - 3

    @property
    def label(self):
        if self == Model.PASSTHROUGH:
            return "Diagnostic passthrough (software)"
        return f"NVIDIA RTX VSR {self.name.title()} (Mode {self.mode})"


@dataclass(frozen=True)
class StreamSpec:
    codec: Codec
    model: Model
    input_width: int
    input_height: int
    output_width: int
    output_height: int
    fps: int
    bitrate: int

    @classmethod
    def parse(cls, payload, *, diagnostic=False):
        if len(payload) != START.size:
            raise ProtocolError("Invalid START message")
        codec, model, *fields = START.unpack(payload)
        try:
            codec = Codec(codec)
        except ValueError:
            raise ProtocolError("Unsupported video codec") from None
        try:
            model = Model(model)
        except ValueError:
            raise ProtocolError("Choose NVIDIA RTX VSR Medium, High or Ultra on the phone") from None
        if diagnostic and model != Model.PASSTHROUGH:
            raise ProtocolError("Diagnostic server: choose passthrough on the phone")
        if not diagnostic and model == Model.PASSTHROUGH:
            raise ProtocolError("Start the server with --diagnostic to use software passthrough")
        width, height, out_width, out_height, fps, bitrate = fields
        if (
            any(value < 2 or value > 4096 or value % 2 for value in fields[:4])
            or max(width, height) > 2048
            or width * height > 1920 * 1080
            or out_width * out_height > 3840 * 2160
            or not 10 <= fps <= 30
            or not 1_000_000 <= bitrate <= 64_000_000
        ):
            raise ProtocolError("Invalid stream dimensions, frame rate or bitrate")
        return cls(codec, model, *fields)


@dataclass(frozen=True)
class Frame:
    sequence: int
    pts: int
    capture_ns: int
    key: bool
    model: int
    video: bytes

    @classmethod
    def upload(cls, payload, previous):
        if len(payload) <= FRAME.size:
            raise ProtocolError("Empty upload frame")
        sequence, pts, capture_ns, key, model = FRAME.unpack_from(payload)
        if sequence <= previous or not capture_ns or key > 1 or model or (not previous and not key):
            raise ProtocolError("Invalid upload frame sequence or metadata")
        return cls(sequence, pts, capture_ns, bool(key), model, payload[FRAME.size:])

    def result(self, video, key, model):
        return FRAME.pack(self.sequence, self.pts, self.capture_ns, bool(key), model) + video


def receive_exact(sock, count):
    data = bytearray(count)
    view = memoryview(data)
    while view:
        received = sock.recv_into(view)
        if not received:
            raise EOFError("Peer closed the connection")
        view = view[received:]
    return bytes(data)


def receive_packet(sock):
    size, = LENGTH.unpack(receive_exact(sock, LENGTH.size))
    if not 0 < size <= MAX_PACKET:
        raise ProtocolError("Invalid packet length")
    try:
        kind = Kind(receive_exact(sock, 1)[0])
    except ValueError:
        raise ProtocolError("Unknown message type") from None
    if kind != Kind.FRAME and size > MAX_CONTROL:
        raise ProtocolError("Control message is too large")
    return kind, receive_exact(sock, size - 1)


def send_packet(sock, kind, payload=b""):
    size = len(payload) + 1
    if size > (MAX_PACKET if kind == Kind.FRAME else MAX_CONTROL):
        raise ProtocolError("Packet is too large")
    sock.sendall(LENGTH.pack(size) + bytes([kind]) + payload)


def parameter_sets(video, codec):
    units = ANNEX_B.split(video)
    if len(units) < 2 or units[0]:
        raise ProtocolError("Expected Annex B video")
    params = {}
    for unit in units[1:]:
        if len(unit) <= (1 if codec == Codec.AVC else 2) or unit[0] & 0x80:
            raise ProtocolError("Truncated or invalid video NAL unit")
        kind = codec.nal_type(unit)
        if kind in codec.parameter_types:
            params[kind] = unit
    try:
        return b"".join(b"\x00\x00\x00\x01" + params[tag] for tag in codec.parameter_types)
    except KeyError:
        raise ProtocolError("Missing video parameter set") from None
