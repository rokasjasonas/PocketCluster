#!/usr/bin/env bash
# Cross-compiles llama.cpp's llama-server and ggml-rpc-server (+ scripts/native/pcsqueeze.c) for Android and drops them,
# with every shared library they need, into app/src/main/jniLibs/<abi>/.
#
# Why jniLibs: apps targeting API 29+ may not exec() files they wrote themselves (W^X).
# Files under the app's nativeLibraryDir are installed by the system and ARE executable,
# so the two executables are shipped renamed as lib*.so and the app runs them from there
# (useLegacyPackaging = true makes the installer extract them to disk).
#
# CPU backends are built as runtime-loadable variants (GGML_BACKEND_DL + GGML_CPU_ALL_VARIANTS):
# one APK picks the fastest variant per phone (armv8.0 … armv9.2 with i8mm/SVE/SME), instead
# of one baseline that is either too new for old phones or too slow for new ones.
#
# Usage: scripts/build-llama.sh [abi ...]      (default: arm64-v8a x86_64)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA_TAG="$(tr -d '[:space:]' < "$ROOT/llama.cpp.version")"
CACHE="${POCKETCLUSTER_CACHE:-$HOME/.cache/pocketcluster}"
SRC="$CACHE/llama.cpp-$LLAMA_TAG"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
[ -d "$SDK/ndk" ] || SDK="$HOME/Android/Sdk"
NDK="${ANDROID_NDK:-$(ls -d "$SDK"/ndk/* | sort -V | tail -1)}"
CMAKE_BIN="$(ls -d "$SDK"/cmake/*/bin | sort -V | tail -1)"
export PATH="$CMAKE_BIN:$PATH"
ABIS=("$@"); [ ${#ABIS[@]} -gt 0 ] || ABIS=(arm64-v8a x86_64)

if [ ! -d "$SRC" ]; then
  mkdir -p "$CACHE"
  git clone -q --depth 1 --branch "$LLAMA_TAG" https://github.com/ggml-org/llama.cpp "$SRC"
fi

# Our patches on top of the tag (scripts/llama-patches/*.patch, see the README there). They go into a
# separate copy named after the patches' hash, so the pristine clone stays reusable and a changed patch
# never meets a half-patched tree or a stale build.
PATCHES=("$ROOT"/scripts/llama-patches/*.patch)
SUFFIX=""
if [ -e "${PATCHES[0]}" ]; then
  SUFFIX="-p$(cat "${PATCHES[@]}" | sha256sum | cut -c1-8)"
  if [ ! -d "$SRC$SUFFIX" ]; then
    rm -rf "$SRC$SUFFIX.tmp"
    cp -a "$SRC" "$SRC$SUFFIX.tmp"
    for p in "${PATCHES[@]}"; do
      echo "==> patch $(basename "$p")"
      git -C "$SRC$SUFFIX.tmp" apply "$p"
    done
    mv "$SRC$SUFFIX.tmp" "$SRC$SUFFIX"
  fi
  SRC="$SRC$SUFFIX"
fi

STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

for ABI in "${ABIS[@]}"; do
  case "$ABI" in
    arm64-v8a) TRIPLE=aarch64-linux-android ;;
    x86_64)    TRIPLE=x86_64-linux-android ;;
    *) echo "unsupported ABI $ABI" >&2; exit 1 ;;
  esac
  BUILD="$CACHE/build-$LLAMA_TAG$SUFFIX-$ABI"
  OUT="$ROOT/app/src/main/jniLibs/$ABI"
  echo "==> llama.cpp $LLAMA_TAG for $ABI"
  cmake -S "$SRC" -B "$BUILD" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=ON \
    -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF \
    -DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON \
    -DGGML_RPC=ON \
    -DLLAMA_OPENSSL=OFF \
    -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_APP=OFF \
    -DLLAMA_BUILD_TOOLS=ON -DLLAMA_BUILD_SERVER=ON >/dev/null
  # Backend variants are MODULE libraries nothing links against, so build everything
  # rather than only the two executables.
  cmake --build "$BUILD" -j"$(nproc)"

  rm -rf "$OUT" && mkdir -p "$OUT"
  cp "$BUILD/bin/llama-server"    "$OUT/libllama-server.so"
  cp "$BUILD/bin/ggml-rpc-server" "$OUT/libggml-rpc-server.so"
  # Every shared library except the other tools' *-impl.so (llama-cli, llama-bench, …).
  find "$BUILD/bin" -maxdepth 1 -name 'lib*.so' \( ! -name '*-impl.so' -o -name 'libllama-server-impl.so' \) \
    -exec cp {} "$OUT/" \;
  cp "$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$TRIPLE/libc++_shared.so" "$OUT/"
  # pcsqueeze: the host's memory pulse before a load (plain C, libc only, so adb can run it from the
  # app's lib dir without LD_LIBRARY_PATH).
  "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${TRIPLE}28-clang" -O2 -Wall -o "$OUT/libpcsqueeze.so" \
    "$ROOT/scripts/native/pcsqueeze.c"
  "$STRIP" --strip-unneeded "$OUT"/*.so
  echo "    $(ls "$OUT" | wc -l) files, $(du -sh --apparent-size "$OUT" | cut -f1) in $OUT"
done
