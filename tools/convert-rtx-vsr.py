"""Extract the RTX VSR 1.8.2 FP16 Medium, High and Ultra 2x models for Mac."""
import argparse
import hashlib
import json
import math
import struct
import tempfile
from pathlib import Path

SOURCE_SHA256 = "c7f2387a565e41b77a624634c102c2254d5285d28f886bd5db7491df8b1b037e"

# OHWI weight offsets in the pinned Linux ELF. Each rb row is conv0, conv1,
# shortcut. Each tb row is upsample, conv0, conv1, shortcut. For the common
# layers the FP16 bias immediately precedes its weight. The 12-channel
# projection in sr_2x is the exception and has its bias offset recorded.
MODELS = {
    2: (
        "medium_2x", 16, (32, 64, 64, 64, 64), (64, 64, 64, 32), 64, 48,
        (
            (0x332780, 0x32DF20, 0x32DAC0),
            (0x324A60, 0x3129C0, 0x311920),
            (0x2FF880, 0x2ED7E0, 0x2EB740),
            (0x2D96A0, 0x2C7600, 0x2C5560),
            (0x2B34C0, 0x2A1420, 0x29F380),
        ), (
            (0x28D2E0, 0x269240, 0x2571A0, 0x253100),
            (0x241060, 0x21CFC0, 0x20AF20, 0x206E80),
            (0x1F4DE0, 0x1D0D40, 0x1BECA0, 0x1BAC00),
            (0x1B1B60, 0x1A8B00, 0x1A42A0, 0x1A3240),
        ), (0x19A1E0, 0x198940, 0x1988E0),
    ),
    3: (
        "high_2_3_4x", 8, (32, 32, 64, 64, 64), (64, 64, 32, 32), 16, 12,
        (
            (0x481760, 0x47CF00, 0x47CCA0),
            (0x478440, 0x473BE0, 0x473380),
            (0x46A320, 0x458280, 0x4571E0),
            (0x445140, 0x4330A0, 0x431000),
            (0x41EF60, 0x40CEC0, 0x40AE20),
        ), (
            (0x3F8D80, 0x3D4CE0, 0x3C2C40, 0x3BEBA0),
            (0x3ACB00, 0x388A60, 0x3769C0, 0x372920),
            (0x369880, 0x360820, 0x35BFC0, 0x35AF60),
            (0x356700, 0x34D6A0, 0x348E40, 0x347DE0),
        ), (0x345980, 0x3457C0, 0x345790),
    ),
    4: (
        "ultra_2_3_4x", 8, (32, 64, 128, 128, 128), (128, 128, 64, 32), 16, 12,
        (
            (0x92D8A0, 0x929040, 0x928DE0),
            (0x91FD80, 0x90DCE0, 0x90CC40),
            (0x8E8BA0, 0x8A0A80, 0x89C960),
            (0x854840, 0x80C720, 0x804600),
            (0x7BC4E0, 0x7743C0, 0x76C2A0),
        ), (
            (0x724180, 0x694060, 0x64BF40, 0x63BE20),
            (0x5F3D00, 0x563BE0, 0x51BAC0, 0x50B9A0),
            (0x4E7880, 0x4C37E0, 0x4B1740, 0x4AD6A0),
            (0x4A4600, 0x49B5A0, 0x496D40, 0x495CE0),
        ), (0x493880, 0x4936C0, 0x493690),
    ),
}


def convert(source: bytes, mode: int) -> bytes:
    family, channels, encoder, decoder, head, projection, rb, tb, sr = MODELS[mode]
    header = {"__metadata__": {
        "model": f"nvidia-rtx-vsr-1.8.2-mode-{mode}-2x",
        "family": f"Flatten_DLPP_{family}",
        "layout": "OHWI",
        "source_sha256": SOURCE_SHA256,
    }}
    data = bytearray()

    def tensor(name, shape, offset):
        length = math.prod(shape) * 2
        values = source[offset:offset + length]
        if len(values) != length:
            raise ValueError(f"Incomplete tensor {name}")
        header[name] = {"dtype": "F16", "shape": shape, "data_offsets": [len(data), len(data) + length]}
        data.extend(values)

    def layer(name, cin, cout, offset, size=3, bias_offset=None):
        tensor(name + ".weight", [cout, size, size, cin], offset)
        tensor(name + ".bias", [cout], offset - cout * 2 if bias_offset is None else bias_offset)

    def block(name, cin, cout, offsets):
        conv0, conv1, shortcut = offsets
        layer(name + ".conv0", cin, cout, conv0)
        layer(name + ".conv1", cout, cout, conv1)
        layer(name + ".shortcut", cin, cout, shortcut, size=1)

    for index, (width, offsets) in enumerate(zip(encoder, rb)):
        block(f"encoder{index}", channels, width, offsets)
        channels = width
    for index, (width, skip, offsets) in enumerate(zip(decoder, encoder[-2::-1], tb)):
        upsample, *residual = offsets
        layer(f"decoder{index}.upsample", channels, width, upsample)
        block(f"decoder{index}", width + skip, width, residual)
        channels = width
    layer("output.conv", channels, head, sr[0])
    layer("output.project", head, projection, sr[1], size=1, bias_offset=sr[2])

    encoded = json.dumps(header, sort_keys=True, separators=(",", ":")).encode("utf-8")
    encoded += b" " * (-len(encoded) % 8)
    return struct.pack("<Q", len(encoded)) + encoded + data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("library", type=Path, help="NVIDIA Linux libnvidia-ngx-vsr.so.1.8.2")
    parser.add_argument("output_dir", type=Path, help="Mac --vsr-model-dir directory")
    arguments = parser.parse_args()
    try:
        source = arguments.library.read_bytes()
        digest = hashlib.sha256(source).hexdigest()
        if digest != SOURCE_SHA256:
            raise ValueError(f"VSR library SHA-256 mismatch: {digest}; expected {SOURCE_SHA256}")
        arguments.output_dir.mkdir(parents=True, exist_ok=True)
        for mode in MODELS:
            output = arguments.output_dir / f"nvidia-rtx-vsr-1.8.2-mode-{mode}-2x.safetensors"
            weights = convert(source, mode)
            with tempfile.NamedTemporaryFile(dir=arguments.output_dir, delete=False) as temporary:
                pending = Path(temporary.name)
                try:
                    temporary.write(weights)
                    temporary.close()
                    pending.replace(output)
                finally:
                    pending.unlink(missing_ok=True)
            print(f"{hashlib.sha256(weights).hexdigest()}  {output}")
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
