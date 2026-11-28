#!/usr/bin/env bash
# Checks the native downscale (engine/src/main/cpp/scale.c) with scale_check.c:
#   - on this host (scalar code against a double-precision reference), and
#   - per Android ABI, built with the NDK and run under qemu-user (also NEON against scalar,
#     byte for byte).
# Usage: check-scale.sh [ABI...]   (default: armeabi-v7a arm64-v8a)
# Needs: a C compiler, the NDK (ANDROID_NDK_HOME) and qemu-user for the ABIs. Writes only to a
# temporary directory, removed at exit.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../../.." && pwd)"
source "$repo/engine/ffmpeg/versions.env"
abis=("$@")
[ ${#abis[@]} -gt 0 ] || abis=(armeabi-v7a arm64-v8a)

banner() { printf '\n==== %s ====\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
emulator() {
  local arch; case "$1" in armeabi-v7a) arch=arm ;; arm64-v8a) arch=aarch64 ;; *) return 1 ;; esac
  command -v "qemu-$arch-static" || command -v "qemu-$arch" || fail "qemu-$arch is not installed"
}

src=("$repo/engine/src/main/cpp/scale.c" "$here/scale_check.c")
inc="-I$repo/engine/src/main/cpp"
work="$(mktemp -d)"
trap 'rm -rf "$work" && echo "Removed $work"' EXIT

banner "host: build and run (scalar)"
cc -O2 -Wall -Wextra -Werror $inc "${src[@]}" -o "$work/check-host" -lm
"$work/check-host"

ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_HOME:+$ANDROID_HOME/ndk/$NDK_VERSION}}}"
[ -n "$ndk" ] && [ -f "$ndk/source.properties" ] || fail "NDK not found; set ANDROID_NDK_HOME"
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
for abi in "${abis[@]}"; do
  case "$abi" in
    armeabi-v7a) triple=armv7a-linux-androideabi ;;
    arm64-v8a)   triple=aarch64-linux-android ;;
    *) fail "unsupported ABI $abi" ;;
  esac
  banner "$abi: build (NDK, as in libamvc.so) and run under $(emulator "$abi")"
  "$tc/$triple$ANDROID_API-clang" -O2 -Wall -Wextra -Werror -static $inc "${src[@]}" -o "$work/check-$abi" -lm
  log="$("$(emulator "$abi")" "$work/check-$abi")" || { printf '%s\n' "$log"; fail "$abi: checks failed"; }
  printf '%s\n' "$log"
  grep -q 'NEON built' <<< "$log" || fail "$abi: the NEON pass was not built"
done
banner "Native downscale checks passed"
