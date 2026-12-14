"""Run the selected project checks. Server tests use synthetic images on loopback only."""

import argparse
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
from zipfile import ZIP_STORED, ZipFile


ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
ABIS = {"arm64-v8a": 183, "armeabi-v7a": 40, "x86_64": 62}


def run(*command, cwd=ROOT):
    print("+", *command, flush=True)
    subprocess.run(command, cwd=cwd, check=True)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_native(apk, raw, abi, machine):
    name = f"lib/{abi}/libhongguosr_window.so"
    entry = apk.getinfo(name)
    require(entry.compress_type == ZIP_STORED, f"{name} must be loadable directly from the APK")
    raw.seek(entry.header_offset + 26)
    name_size, extra_size = struct.unpack("<HH", raw.read(4))
    offset = entry.header_offset + 30 + name_size + extra_size
    alignment = 4096 if abi == "armeabi-v7a" else 16384
    require(offset % alignment == 0, f"Unaligned native library in APK: {name}")
    elf = apk.read(name)
    require(elf[:4] == b"\x7fELF" and struct.unpack_from("<H", elf, 18)[0] == machine,
            f"Wrong ELF architecture for {abi}")
    require(b"Java_dev_hongguo_enhancer_OutputWindow_setBufferSize\0" in elf, f"Missing JNI entry in {abi}")
    if abi == "armeabi-v7a":
        return
    require(elf[4:6] == b"\x02\x01", f"Expected a little-endian 64-bit ELF for {abi}")
    start, = struct.unpack_from("<Q", elf, 32)
    step, count = struct.unpack_from("<HH", elf, 54)
    alignments = [struct.unpack_from("<Q", elf, pos + 48)[0]
                  for pos in range(start, start + step * count, step)
                  if struct.unpack_from("<I", elf, pos)[0] == 1]
    require(alignments and min(alignments) >= 16384, f"ELF LOAD alignment below 16 KiB for {abi}")


def check_apk(path):
    print("Checking", path, flush=True)
    with ZipFile(path) as apk, path.open("rb") as raw:
        require(apk.testzip() is None, "APK CRC failure")
        for asset in (ROOT / "app/src/main/assets").rglob("*"):
            if asset.is_file() and not asset.name.startswith("."):
                name = asset.relative_to(ROOT / "app/src/main").as_posix()
                require(apk.read(name) == asset.read_bytes(), f"Unexpected asset contents: {name}")
        entry = apk.read("assets/xposed_init").strip().replace(b".", b"/")
        classes = (entry, b"dev/hongguo/enhancer/OutputWindow", b"dev/hongguo/enhancer/SettingsActivity")
        missing = set(classes)
        for name in apk.namelist():
            if name.startswith("classes") and name.endswith(".dex"):
                dex = apk.read(name)
                missing = {cls for cls in missing if b"L" + cls + b";" not in dex}
        require(not missing, f"Missing DEX entry points: {missing}")
        for abi, machine in ABIS.items():
            check_native(apk, raw, abi, machine)


def verify_android():
    run(WRAPPER, ":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleCompact",
        ":app:assembleDebug", ":app:assembleDiagnostic", ":app:assembleDebugAndroidTest")
    for variant in ("compact", "debug", "diagnostic"):
        path = ROOT / "app/build/outputs/apk" / variant / f"app-{variant}.apk"
        check_apk(path)


def verify_server():
    for command in ("openssl", "java", "javac"):
        require(shutil.which(command), f"{command} is required for the TLS loopback tests")
    server = ROOT / "rtx-server"
    run(sys.executable, "-c", "import av, numpy", cwd=server)
    run(sys.executable, "server.py", "--diagnostic", "--check", cwd=server)
    run(sys.executable, "-m", "unittest", "discover", "-s", "tests", "-v", cwd=server)


def main():
    checks = {
        "android": verify_android,
        "server": verify_server,
        "wire": lambda: run("swift", "test", "--package-path", "mac-server"),
        "mac": lambda: run(ROOT / "mac-server/build-app.sh"),
        "device": lambda: run(WRAPPER, ":app:connectedDebugAndroidTest"),
    }
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checks", nargs="+", choices=list(checks))
    for name in parser.parse_args().checks:
        checks[name]()
        print(f"{name} checks passed", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Verification failed: {error}")
