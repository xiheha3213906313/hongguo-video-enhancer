#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [[ "$(uname -s)" != Darwin || "$(uname -m)" != arm64 ]]; then
    echo 'HongguoMac requires Apple Silicon and the macOS 26 SDK. Use swift test for wire tests on Linux.' >&2
    exit 1
fi
# The wire package stays on Swift 6.2. The pinned mlx-swift 0.33.0 manifest needs 6.3.
swift_version="$(swift --version | sed -nE 's/^.*Swift version ([0-9]+\.[0-9]+).*/\1/p' | head -n 1)"
if ! awk -v v="$swift_version" 'BEGIN {split(v,n,"[.]"); exit !(n[1]>6 || (n[1]==6 && n[2]>=3))}'; then
    echo "mlx-swift 0.33.0 requires Swift 6.3 or newer (found ${swift_version:-unknown}). Check xcode-select." >&2
    exit 1
fi
sdk_version="$(xcrun --sdk macosx --show-sdk-version)"
if [[ "${sdk_version%%.*}" -lt 26 ]] || ! xcrun --sdk macosx --find metal >/dev/null 2>&1; then
    echo 'Install the macOS 26+ SDK and Metal Toolchain in Xcode before building.' >&2
    exit 1
fi
swift build --package-path "$root" -c release --product HongguoMac
bin="$(swift build --package-path "$root" -c release --show-bin-path)"
app="$root/.build/Hongguo VSR.app"
executables="$app/Contents/MacOS"
mkdir -p "$executables"
cp "$bin/HongguoMac" "$executables/"
cp "$root/Info.plist" "$app/Contents/Info.plist"
mkdir -p "$app/Contents/Resources"
cp "$root"/licenses/MLX-DLSS-*.txt "$app/Contents/Resources/"

metallib="$bin/mlx-swift_Cmlx.bundle/Contents/Resources/default.metallib"
if [[ ! -s "$metallib" ]]; then
    if ! command -v cmake >/dev/null || ! command -v ninja >/dev/null; then
        echo 'Install CMake and Ninja to compile the MLX Metal shaders.' >&2
        exit 1
    fi
    source_dir="$root/.build/checkouts/mlx-swift/Source/Cmlx/mlx"
    metal_build="$root/.build/metal"
    cmake -S "$source_dir" -B "$metal_build" -G Ninja \
        -DMLX_BUILD_TESTS=OFF -DMLX_BUILD_EXAMPLES=OFF -DMLX_BUILD_BENCHMARKS=OFF \
        -DMLX_BUILD_PYTHON_BINDINGS=OFF -DMLX_BUILD_GGUF=OFF -DMLX_BUILD_SAFETENSORS=OFF \
        -DCMAKE_BUILD_TYPE=Release -DCMAKE_OSX_DEPLOYMENT_TARGET=26.0
    cmake --build "$metal_build" --target mlx-metallib --parallel 2
    metallib="$metal_build/mlx/backend/metal/kernels/mlx.metallib"
fi
if [[ ! -s "$metallib" ]]; then
    echo "Missing compiled Metal library at $metallib" >&2
    exit 1
fi
cp "$metallib" "$executables/mlx.metallib"
cp "$metallib" "$bin/mlx.metallib"
codesign --force --sign "${HONGGUO_CODESIGN_IDENTITY:--}" "$app"
codesign --verify --strict "$app"
printf '%s\n' "$app"
