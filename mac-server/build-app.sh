#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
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
    source_dir="$root/.build/checkouts/mlx-swift/Source/Cmlx/mlx"
    metal_build="$root/.build/metal"
    cmake -S "$source_dir" -B "$metal_build" -G Ninja \
        -DMLX_BUILD_TESTS=OFF -DMLX_BUILD_EXAMPLES=OFF -DMLX_BUILD_BENCHMARKS=OFF \
        -DMLX_BUILD_PYTHON_BINDINGS=OFF -DMLX_BUILD_GGUF=OFF -DMLX_BUILD_SAFETENSORS=OFF \
        -DCMAKE_BUILD_TYPE=Release -DCMAKE_OSX_DEPLOYMENT_TARGET=26.0
    cmake --build "$metal_build" --target mlx-metallib --parallel 2
    metallib="$metal_build/mlx/backend/metal/kernels/mlx.metallib"
fi
cp "$metallib" "$executables/mlx.metallib"
cp "$metallib" "$bin/mlx.metallib"
codesign --force --sign "${HONGGUO_CODESIGN_IDENTITY:--}" "$app"
printf '%s\n' "$app"
