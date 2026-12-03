#!/usr/bin/env bash
# Builds static dav1d and FFmpeg libraries for libamvc.so, one prefix per ABI:
#   engine/ffmpeg/out/<abi>/{include,lib}
# plus a test-only static ffmpeg program (out/<abi>/bin/ffmpeg) for check-encoders.sh.
# CMake (engine/src/main/cpp/CMakeLists.txt) links them into libamvc.so.
#
# Usage: engine/ffmpeg/build.sh [ABI...]       (default: armeabi-v7a arm64-v8a)
# Needs: an NDK (ANDROID_NDK_HOME, ANDROID_NDK_ROOT, or $ANDROID_HOME/ndk/<NDK_VERSION>),
#        meson, ninja, make, pkg-config, curl (only when a tarball is not already present).
# Runs on the CI runner (Linux x86_64); the tablet cannot build it.
#
# Space: about 0.5 GiB while building (sources plus one ABI's objects), then about
# 60 MB of results. Build trees are deleted as each ABI finishes. Downloaded tarballs
# (about 14 MB) stay in out/src so later runs work offline.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=versions.env
source "$here/versions.env"
# shellcheck source=components.sh
source "$here/components.sh"

out="${AMVC_NATIVE_OUT:-$here/out}"
jobs="$(nproc)"
abis=("$@")
[ ${#abis[@]} -gt 0 ] || abis=(armeabi-v7a arm64-v8a)

banner() { printf '\n==== %s ====\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
join() { local IFS=,; echo "$*"; }

# ---- Inputs -----------------------------------------------------------------------
ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_HOME:+$ANDROID_HOME/ndk/$NDK_VERSION}}}"
[ -n "$ndk" ] && [ -f "$ndk/source.properties" ] || fail "NDK not found; set ANDROID_NDK_HOME (want $NDK_VERSION)"
ndk_rev="$(sed -nE 's/^Pkg.Revision *= *([^ ]+).*/\1/p' "$ndk/source.properties")"
[ "$ndk_rev" = "$NDK_VERSION" ] || fail "NDK at $ndk is $ndk_rev, versions.env pins $NDK_VERSION"
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
for tool in meson ninja make pkg-config; do
  command -v "$tool" >/dev/null || fail "$tool is not installed"
done

# A hash of everything that shapes the output; an ABI whose stamp matches is skipped.
stamp="$(cat "$here/versions.env" "$here/components.sh" "$here/build.sh" | sha256sum | cut -d' ' -f1)"

banner "amvc native build: FFmpeg $FFMPEG_VERSION, dav1d $DAV1D_VERSION, NDK $NDK_VERSION, API $ANDROID_API"
echo "ABIs: ${abis[*]}  jobs: $jobs  output: $out"

todo=()
for abi in "${abis[@]}"; do
  if [ -f "$out/$abi/.stamp" ] && [ "$(cat "$out/$abi/.stamp")" = "$stamp" ]; then
    echo "$abi: up to date, skipped"
  else
    todo+=("$abi")
  fi
done
[ ${#todo[@]} -gt 0 ] || { echo "Nothing to build."; exit 0; }

mkdir -pv "$out/src"
free_mib=$(( $(df -Pk "$out" | awk 'NR==2 {print $4}') / 1024 ))
echo "Free space at $out: $free_mib MiB (needs about 512 MiB)"
[ "$free_mib" -ge 512 ] || fail "not enough free space"

work="$(mktemp -d "$out/.work.XXXXXX")"
cleanup() { rm -rf "$work" && echo "Removed work directory $work"; }
trap cleanup EXIT

# ---- Sources: reuse a verified tarball, download only when missing or wrong -------
fetch() { # name url sha256
  local file="$out/src/$1"
  if [ -f "$file" ] && echo "$3  $file" | sha256sum -c --status; then
    echo "$1: present, SHA-256 OK"
    return
  fi
  echo "$1: downloading $2"
  rm -fv "$file" "$file.part"
  curl -fL --retry 3 --progress-bar -o "$file.part" "$2"
  if ! echo "$3  $file.part" | sha256sum -c --status; then
    rm -fv "$file.part"
    fail "$1: SHA-256 mismatch (expected $3)"
  fi
  mv -v "$file.part" "$file"
  echo "$1: SHA-256 OK"
}

banner "Sources"
fetch "ffmpeg-$FFMPEG_VERSION.tar.xz" "$FFMPEG_URL" "$FFMPEG_SHA256"
fetch "dav1d-$DAV1D_VERSION.tar.xz" "$DAV1D_URL" "$DAV1D_SHA256"
tar -xf "$out/src/ffmpeg-$FFMPEG_VERSION.tar.xz" -C "$work"
tar -xf "$out/src/dav1d-$DAV1D_VERSION.tar.xz" -C "$work"
ffsrc="$work/ffmpeg-$FFMPEG_VERSION"
d1src="$work/dav1d-$DAV1D_VERSION"
echo "Unpacked into $work"

# ---- Per ABI ----------------------------------------------------------------------
for abi in "${todo[@]}"; do
  case "$abi" in
    armeabi-v7a)
      triple=armv7a-linux-androideabi; meson_family=arm; meson_cpu=armv7
      ff_arch=arm; ff_cpu=armv7-a; extra_cflags="-mfpu=neon -mfloat-abi=softfp" ;;
    arm64-v8a)
      triple=aarch64-linux-android; meson_family=aarch64; meson_cpu=aarch64
      ff_arch=aarch64; ff_cpu=armv8-a; extra_cflags="" ;;
    *) fail "unsupported ABI $abi" ;;
  esac
  cc="$tc/$triple$ANDROID_API-clang"
  prefix="$out/$abi"
  rm -rf "$prefix" && mkdir -pv "$prefix"
  common_cflags="-fPIC -ffunction-sections -fdata-sections -fvisibility=hidden $extra_cflags"

  banner "$abi: dav1d $DAV1D_VERSION"
  cat > "$work/cross-$abi.ini" <<EOF
[binaries]
c = '$cc'
ar = '$tc/llvm-ar'
strip = '$tc/llvm-strip'
pkg-config = 'pkg-config'

[built-in options]
c_args = [$(printf "'%s', " $common_cflags)]

[host_machine]
system = 'android'
cpu_family = '$meson_family'
cpu = '$meson_cpu'
endian = 'little'
EOF
  meson setup "$work/dav1d-$abi" "$d1src" \
    --cross-file "$work/cross-$abi.ini" \
    --prefix "$prefix" --libdir lib \
    --buildtype release -Db_ndebug=true \
    -Ddefault_library=static -Denable_asm=true -Dbitdepths=8,16 \
    -Denable_tools=false -Denable_tests=false -Denable_examples=false
  ninja -C "$work/dav1d-$abi" -j "$jobs" install
  rm -rf "$work/dav1d-$abi"

  # Arguments shared by the library build and the test-only command-line build.
  ff_common=(
    --target-os=android --arch="$ff_arch" --cpu="$ff_cpu" --enable-cross-compile
    --cc="$cc" --cxx="$cc++"
    --ar="$tc/llvm-ar" --nm="$tc/llvm-nm" --ranlib="$tc/llvm-ranlib" --strip="$tc/llvm-strip"
    --extra-cflags="$common_cflags"
    --enable-static --disable-shared
    --disable-doc --disable-debug --disable-avdevice --disable-network
    --disable-autodetect --enable-pthreads
    --enable-asm --enable-inline-asm --enable-neon
    --disable-everything
    --enable-encoder="$(join "${ENCODERS[@]}")"
  )

  banner "$abi: FFmpeg $FFMPEG_VERSION configure"
  mkdir -p "$work/ffmpeg-$abi"
  (
    cd "$work/ffmpeg-$abi"
    PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig" "$ffsrc/configure" "${ff_common[@]}" \
      --prefix="$prefix" \
      --pkg-config=pkg-config --pkg-config-flags=--static \
      --enable-pic --disable-programs --disable-avfilter --disable-swscale \
      --enable-zlib --enable-libdav1d \
      --enable-decoder="$(join "${DECODERS[@]}")" \
      --enable-demuxer="$(join "${DEMUXERS[@]}")" \
      --enable-parser="$(join "${PARSERS[@]}")" \
      --enable-bsf="$(join "${BSFS[@]}")" \
      --enable-protocol="$(join "${PROTOCOLS[@]}")"

    # Fail early if configure quietly dropped something amvc depends on.
    # Features are in config.h, components (codecs, formats) in config_components.h.
    for want in HAVE_NEON HAVE_PTHREADS CONFIG_ZLIB CONFIG_SWRESAMPLE; do
      grep -q "^#define $want 1" config.h || fail "$abi: $want is not enabled"
    done
    for want in CONFIG_LIBDAV1D_DECODER CONFIG_AMV_ENCODER CONFIG_ADPCM_IMA_AMV_ENCODER \
                CONFIG_H264_MP4TOANNEXB_BSF CONFIG_HEVC_MP4TOANNEXB_BSF; do
      grep -q "^#define $want 1" config_components.h || fail "$abi: $want is not enabled"
    done
    grep -q '^#define FFMPEG_LICENSE "LGPL' config.h || fail "$abi: license is not LGPL"
    grep -E '^#define (HAVE_NEON|HAVE_PTHREADS|FFMPEG_LICENSE) ' config.h

    banner "$abi: FFmpeg $FFMPEG_VERSION build"
    make -j "$jobs"
    make install
  )
  rm -rf "$work/ffmpeg-$abi"

  # Test-only static ffmpeg program: the reference for engine/ffmpeg/check-encoders.sh.
  banner "$abi: ffmpeg command line (test only)"
  mkdir -p "$work/cli-$abi"
  (
    cd "$work/cli-$abi"
    "$ffsrc/configure" "${ff_common[@]}" \
      --extra-ldflags=-static \
      --disable-ffprobe --disable-ffplay \
      --enable-decoder="$(join "${CLI_DECODERS[@]}")" \
      --enable-demuxer="$(join "${CLI_DEMUXERS[@]}")" \
      --enable-muxer="$(join "${CLI_MUXERS[@]}")" \
      --enable-filter="$(join "${CLI_FILTERS[@]}")" \
      --enable-protocol=file,pipe > configure.log || { cat configure.log; fail "$abi: command-line configure failed"; }
    tail -n 3 configure.log
    make -j "$jobs" ffmpeg
    mkdir -pv "$prefix/bin"
    install -v -m 755 ffmpeg "$prefix/bin/ffmpeg"
  )
  rm -rf "$work/cli-$abi"
  rm -rf "$prefix/share" "$prefix/lib/pkgconfig"
  echo "$stamp" > "$prefix/.stamp"

  banner "$abi: done"
  ls -l "$prefix/lib" "$prefix/bin"
  du -sh "$prefix"
done

banner "Native build finished"
