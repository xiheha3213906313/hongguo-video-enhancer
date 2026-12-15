"""Run the selected project checks. Server tests use synthetic images on loopback only."""

import argparse
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
from zipfile import ZIP_STORED, ZipFile


ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
ABIS = {"arm64-v8a": 183, "armeabi-v7a": 40, "x86_64": 62}


def run(*command, cwd=ROOT, timeout=None):
    print("+", *command, flush=True)
    subprocess.run(command, cwd=cwd, check=True, timeout=timeout)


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


def build_tool(name):
    home = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    properties = ROOT / "local.properties"
    if not home and properties.is_file():
        for line in properties.read_text(encoding="utf-8").splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "sdk.dir":
                home = re.sub(r"\\([\\: ])", r"\1", value.strip())
                break
    if home:
        suffix = (".bat" if name == "apksigner" else ".exe") if os.name == "nt" else ""
        location = Path(home) / "build-tools/35.0.0" / (name + suffix)
        if location.is_file():
            return location
    tool = shutil.which(name)
    require(tool, f"Set ANDROID_HOME or add Build Tools 35.0.0 to PATH to find {name}")
    return tool


def check_signatures(paths):
    signer, align = build_tool("apksigner"), build_tool("zipalign")
    certs = set()
    for path in paths:
        run(align, "-c", "-P", "16", "4", path)
        result = subprocess.run([signer, "verify", "--print-certs", path], check=True,
                                stdout=subprocess.PIPE, encoding="utf-8", errors="replace")
        fingerprints = re.findall(r"certificate SHA-256 digest: ([0-9a-fA-F]{64})", result.stdout)
        require(len(fingerprints) == 1, f"Expected one signing certificate in {path}")
        certs.update(fingerprints)
    require(len(certs) == 1, "APK variants must share the same signing key to allow updates")
    print("Verified signing certificate SHA-256", certs.pop(), flush=True)


def verify_android():
    run(WRAPPER, ":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleCompact",
        ":app:assembleDebug", ":app:assembleDiagnostic", ":app:assembleDebugAndroidTest")
    apks = ROOT / "app/build/outputs/apk"
    paths = [apks / variant / f"app-{variant}.apk" for variant in ("compact", "debug", "diagnostic")]
    for path in paths:
        check_apk(path)
    check_signatures([*paths, apks / "androidTest/debug/app-debug-androidTest.apk"])


def verify_server():
    for command in ("openssl", "java", "javac"):
        require(shutil.which(command), f"{command} is required for the TLS loopback tests")
    server = ROOT / "rtx-server"
    run(sys.executable, "-c", "import av, numpy", cwd=server)
    run(sys.executable, "server.py", "--diagnostic", "--check", cwd=server)
    run(sys.executable, "-m", "unittest", "discover", "-s", "tests", "-v", cwd=server)


def verify_device_server():
    server = ROOT / "rtx-server"
    for command in ("openssl", "adb"):
        require(shutil.which(command), f"{command} is required for the Android loopback test")
    run(sys.executable, "-c", "import av, numpy", cwd=server)
    run("adb", "get-state", timeout=30)
    run(WRAPPER, ":app:assembleDebug", ":app:assembleDebugAndroidTest")
    apks = ROOT / "app/build/outputs/apk"
    for apk in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
        run("adb", "install", "-r", "-t", "--no-streaming", apks / apk, timeout=240)
    run(sys.executable, "loopback.py", cwd=server)


def main():
    checks = {
        "android": verify_android,
        "server": verify_server,
        "wire": lambda: run("swift", "test", "--package-path", "mac-server"),
        "mac": lambda: run(ROOT / "mac-server/build-app.sh"),
        "device": lambda: run(WRAPPER, ":app:connectedDebugAndroidTest"),
        "device-server": verify_device_server,
    }
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checks", nargs="+", choices=list(checks))
    for name in parser.parse_args().checks:
        checks[name]()
        print(f"{name} checks passed", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        sys.exit(f"Verification failed: {error}")
