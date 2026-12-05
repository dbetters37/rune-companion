#!/usr/bin/env bash
# Builds the native libraries of the on-phone model engine (module :brain) from the pinned
# llama.cpp commit and puts them where the module ships them from:
#
#   brain/src/main/jniLibs/arm64-v8a/     the phone (every build type)
#   brain/src/debug/jniLibs/x86_64/       the emulator (debug builds only, so a release carries arm64 alone)
#   brain/src/main/assets/licences/       the licences of everything that is linked in
#   tools/brain/native-manifest.txt       file, bytes and SHA-256 of every library, with commit, NDK and flags
#
# The libraries are committed. Run this again only to change the pinned commit, the NDK or a flag;
# then commit the new libraries together with the new manifest (a unit test compares the two).
#
# Usage:  tools/brain/build-native.sh [arm64-v8a] [x86_64]        (no argument: both)
# Needs:  LLAMA_DIR   a checkout of github.com/ggml-org/llama.cpp at the pinned commit
#                     (default /home/user/ggml-org/llama.cpp-new; the script never changes it)
#         ANDROID_NDK the NDK (default /opt/android-sdk/ndk/29.0.14206865), cmake >= 3.22, ninja
#         BRAIN_BUILD_DIR  where the build trees go (default ${TMPDIR:-/tmp}/aicc-brain-native; about 1 GB per ABI,
#                     deleted after a successful build unless KEEP_BUILD=1)
#         JOBS        parallel compile jobs (default 3)
# Network: the arm64 configure step downloads Arm's KleidiAI sources (pinned and hash-checked by
#          llama.cpp's own build files). Nothing else is fetched: the web chat page is left out.
set -euo pipefail

PINNED_COMMIT="a105b192467c08611c1a00aec4f322bb947275ee"
ANDROID_PLATFORM="android-28"          # the app's minSdk
X86_64_VARIANTS="x64 sse42 sandybridge haswell"   # the emulator needs no more; arm64 ships every variant

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LLAMA_DIR="${LLAMA_DIR:-/home/user/ggml-org/llama.cpp-new}"
NDK="${ANDROID_NDK:-/opt/android-sdk/ndk/29.0.14206865}"
BUILD_ROOT="${BRAIN_BUILD_DIR:-${TMPDIR:-/tmp}/aicc-brain-native}"
JOBS="${JOBS:-3}"
TOOLS="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
MANIFEST="$REPO/tools/brain/native-manifest.txt"
LICENCES="$REPO/brain/src/main/assets/licences"
JNI_SOURCE="$REPO/brain/src/main/cpp/brain_jni.cpp"

die() { echo "build-native: $*" >&2; exit 1; }

[ -e "$LLAMA_DIR/.git" ] || die "no llama.cpp checkout at $LLAMA_DIR (set LLAMA_DIR)"
[ -f "$NDK/build/cmake/android.toolchain.cmake" ] || die "no NDK at $NDK (set ANDROID_NDK)"
HEAD_COMMIT="$(git -C "$LLAMA_DIR" rev-parse HEAD)"
[ "$HEAD_COMMIT" = "$PINNED_COMMIT" ] || die "llama.cpp is at $HEAD_COMMIT, the pinned commit is $PINNED_COMMIT"
NDK_VERSION="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties")"

# The flags every ABI is configured with (spike notes of 2026-12-01, plus: one shared C++ runtime for
# the six C++ libraries, as Android asks for when several libraries use it, and no web chat page).
COMMON_FLAGS=(
  -DCMAKE_BUILD_TYPE=Release
  -DBUILD_SHARED_LIBS=ON
  -DANDROID_STL=c++_shared
  -DLLAMA_BUILD_APP=OFF
  -DLLAMA_BUILD_COMMON=ON
  -DLLAMA_BUILD_TESTS=OFF
  -DLLAMA_BUILD_EXAMPLES=OFF
  -DLLAMA_BUILD_TOOLS=ON
  -DLLAMA_BUILD_SERVER=ON
  -DLLAMA_BUILD_UI=OFF
  -DLLAMA_USE_PREBUILT_UI=OFF
  -DLLAMA_OPENSSL=OFF
  -DGGML_NATIVE=OFF
  -DGGML_BACKEND_DL=ON
  -DGGML_CPU_ALL_VARIANTS=ON
  -DGGML_LLAMAFILE=OFF
  -DGGML_OPENMP=ON
)

abi_flags() {
  case "$1" in
    arm64-v8a) echo "-DGGML_CPU_KLEIDIAI=ON" ;;
    x86_64)    echo "-DGGML_CPU_KLEIDIAI=OFF" ;;
    *) die "unknown ABI $1" ;;
  esac
}

abi_triple() {
  case "$1" in
    arm64-v8a) echo "aarch64-linux-android" ;;
    x86_64)    echo "x86_64-linux-android" ;;
  esac
}

abi_clang_arch() {
  case "$1" in
    arm64-v8a) echo "aarch64" ;;
    x86_64)    echo "x86_64" ;;
  esac
}

abi_out() {
  case "$1" in
    arm64-v8a) echo "$REPO/brain/src/main/jniLibs/arm64-v8a" ;;
    x86_64)    echo "$REPO/brain/src/debug/jniLibs/x86_64" ;;
  esac
}

build_abi() {
  local abi="$1" build="$BUILD_ROOT/$abi" out triple variants targets
  out="$(abi_out "$abi")"
  triple="$(abi_triple "$abi")"
  echo "== $abi: configure in $build"
  mkdir -p "$build"
  # shellcheck disable=SC2046
  cmake -S "$LLAMA_DIR" -B "$build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM="$ANDROID_PLATFORM" \
    "${COMMON_FLAGS[@]}" $(abi_flags "$abi") > "$build/configure.log" 2>&1 || { tail -n 30 "$build/configure.log" >&2; die "$abi: configure failed"; }

  # Every processor variant the build offers for this ABI; for x86_64 only the ones the emulator can use.
  variants="$(ninja -C "$build" -t targets all | sed -n 's/^\(ggml-cpu-[A-Za-z0-9_.]*\): phony$/\1/p' | sort -u)"
  if [ "$abi" = "x86_64" ]; then
    variants="$(for v in $X86_64_VARIANTS; do echo "ggml-cpu-$v"; done)"
  fi
  [ -n "$variants" ] || die "$abi: the build offers no processor variant"
  targets="llama-server-impl $(echo "$variants" | tr '\n' ' ')"
  echo "== $abi: build $targets"
  # shellcheck disable=SC2086
  cmake --build "$build" --target $targets -j "$JOBS" > "$build/build.log" 2>&1 || { tail -n 40 "$build/build.log" >&2; die "$abi: build failed"; }

  echo "== $abi: collect into $out"
  rm -rf "$out"
  mkdir -p "$out"
  local lib
  for lib in libllama-server-impl.so libllama-common.so libllama.so libmtmd.so libggml.so libggml-base.so; do
    [ -f "$build/bin/$lib" ] || die "$abi: $lib was not built"
    cp "$build/bin/$lib" "$out/$lib"
  done
  for lib in $variants; do
    [ -f "$build/bin/lib$lib.so" ] || die "$abi: lib$lib.so was not built"
    cp "$build/bin/lib$lib.so" "$out/lib$lib.so"
  done
  # The two runtime libraries of the NDK the build links against.
  cp "$TOOLS/sysroot/usr/lib/$triple/libc++_shared.so" "$out/libc++_shared.so"
  cp "$TOOLS/lib/clang/"*"/lib/linux/$(abi_clang_arch "$abi")/libomp.so" "$out/libomp.so"

  # The engine process's own small library (brain/src/main/cpp).
  "$TOOLS/bin/clang++" --target="${triple}${ANDROID_PLATFORM#android-}" -std=c++17 -O2 -fPIC -shared \
    -fvisibility=hidden -Wall -Wextra -Werror \
    -Wl,-soname,libaicc_brain.so -Wl,-z,max-page-size=16384 -Wl,--no-undefined -Wl,--build-id=none \
    -o "$out/libaicc_brain.so" "$JNI_SOURCE" \
    -L"$out" -lllama-server-impl -lllama -lggml

  chmod 644 "$out"/*.so
  "$TOOLS/bin/llvm-strip" --strip-unneeded "$out"/*.so

  # Arm's KleidiAI (linked into the arm64 processor code) keeps its licences in LICENSES/.
  if [ "$abi" = "arm64-v8a" ]; then
    [ -d "$build/_deps/kleidiai_download-src/LICENSES" ] || [ -d "$build/_deps/kleidiai-src/LICENSES" ] \
      || die "arm64-v8a: KleidiAI's licences were not found in the build tree"
    mkdir -p "$LICENCES"
    for f in "$build"/_deps/kleidiai*-src/LICENSES/*.txt; do
      cp "$f" "$LICENCES/kleidiai-$(basename "$f")"
    done
  fi
  if [ "${KEEP_BUILD:-0}" != "1" ]; then rm -rf "$build"; fi
}

copy_licences() {
  mkdir -p "$LICENCES"
  cp "$LLAMA_DIR/LICENSE" "$LICENCES/llama.cpp-LICENSE.txt"
  cp "$LLAMA_DIR/licenses/LICENSE-jsonhpp" "$LICENCES/nlohmann-json-LICENSE.txt"
  cp "$LLAMA_DIR/vendor/cpp-httplib/LICENSE" "$LICENCES/cpp-httplib-LICENSE.txt"
  cp "$LLAMA_DIR/vendor/hash/sha256/LICENSE" "$LICENCES/hash-sha256-LICENSE.txt"
  cp "$LLAMA_DIR/vendor/hash/xxhash/LICENSE" "$LICENCES/hash-xxhash-LICENSE.txt"
  cp "$LLAMA_DIR/vendor/hash/rotate-bits/LICENSE.md" "$LICENCES/hash-rotate-bits-LICENSE.txt"
  # The NDK's notice covers libc++_shared.so and libomp.so (LLVM: Apache-2.0 with LLVM exceptions).
  cp "$NDK/NOTICE.toolchain" "$LICENCES/android-ndk-llvm-NOTICE.txt"
}

write_manifest() {
  {
    echo "# Native libraries of the on-phone model engine. Written by tools/brain/build-native.sh; do not edit."
    echo "# A unit test (brain: NativeLibrariesTest) compares this list with the committed files."
    echo "llama.cpp commit: $PINNED_COMMIT"
    echo "ndk: $NDK_VERSION"
    echo "platform: $ANDROID_PLATFORM"
    echo "flags: ${COMMON_FLAGS[*]}"
    echo "flags arm64-v8a: $(abi_flags arm64-v8a)"
    echo "flags x86_64: $(abi_flags x86_64) (processor variants: $X86_64_VARIANTS)"
    echo "strip: llvm-strip --strip-unneeded"
    echo "# abi  file  bytes  sha256"
    local abi dir f
    for abi in arm64-v8a x86_64; do
      dir="$(abi_out "$abi")"
      [ -d "$dir" ] || continue
      for f in "$dir"/*.so; do
        echo "$abi  $(basename "$f")  $(stat -c %s "$f")  $(sha256sum "$f" | cut -d' ' -f1)"
      done
    done
  } > "$MANIFEST"
}

ABIS=("$@")
[ ${#ABIS[@]} -gt 0 ] || ABIS=(arm64-v8a x86_64)
for abi in "${ABIS[@]}"; do build_abi "$abi"; done
copy_licences
write_manifest
echo "== done: $(grep -c '\.so  ' "$MANIFEST") libraries listed in $MANIFEST"
