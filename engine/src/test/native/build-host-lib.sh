#!/usr/bin/env bash
# Builds libamvc.so for this computer, plus a test clip, for the Convert tab's test
# (app/src/test/.../ConvertTabTest.kt, spec/04-engine.md, Checks). Same FFmpeg version and
# components as the app's, without dav1d (no AV1) and without assembly code (no nasm needed).
#
# Usage: build-host-lib.sh OUT        writes OUT/ffmpeg/, OUT/lib/libamvc.so and OUT/clip.mkv
# Needs: gcc, make, curl, xz, a JDK (JAVA_HOME or javac), zlib's headers, and an ffmpeg with libx264.
# OUT/ffmpeg is kept while versions.env, components.sh and this script stay the same.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../../.." && pwd)"
source "$repo/engine/ffmpeg/versions.env"
source "$repo/engine/ffmpeg/components.sh"
[ $# -eq 1 ] || { echo "Usage: build-host-lib.sh OUT" >&2; exit 2; }
mkdir -pv "$1"
out="$(cd "$1" && pwd)"
java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
[ -f "$java_home/include/jni.h" ] || { echo "ERROR: no jni.h under $java_home; set JAVA_HOME" >&2; exit 1; }

stamp="$(cat "$repo/engine/ffmpeg/versions.env" "$repo/engine/ffmpeg/components.sh" "${BASH_SOURCE[0]}" | sha256sum | cut -d' ' -f1)"
if [ "$(cat "$out/ffmpeg/.stamp" 2>/dev/null)" = "$stamp" ]; then
  echo "FFmpeg $FFMPEG_VERSION for this computer: up to date"
else
  work="$(mktemp -d)"
  trap 'rm -rf "$work" && echo "Removed $work"' EXIT
  tarball="$out/src/ffmpeg-$FFMPEG_VERSION.tar.xz"
  mkdir -pv "$out/src"
  if ! echo "$FFMPEG_SHA256  $tarball" | sha256sum -c --status 2>/dev/null; then
    echo "FFmpeg $FFMPEG_VERSION: downloading $FFMPEG_URL"
    curl -fL --retry 3 --progress-bar -o "$tarball" "$FFMPEG_URL"
    echo "$FFMPEG_SHA256  $tarball" | sha256sum -c -
  fi
  tar -xf "$tarball" -C "$work"
  rm -rf "$out/ffmpeg"
  args=()
  for x in "${DECODERS[@]}"; do [ "$x" = libdav1d ] || args+=(--enable-decoder="$x"); done
  for x in "${ENCODERS[@]}"; do args+=(--enable-encoder="$x"); done
  for x in "${DEMUXERS[@]}"; do args+=(--enable-demuxer="$x"); done
  for x in "${PARSERS[@]}"; do args+=(--enable-parser="$x"); done
  for x in "${BSFS[@]}"; do args+=(--enable-bsf="$x"); done
  for x in "${PROTOCOLS[@]}"; do args+=(--enable-protocol="$x"); done
  (cd "$work/ffmpeg-$FFMPEG_VERSION" &&
    ./configure --prefix="$out/ffmpeg" --enable-pic --disable-x86asm --disable-everything --disable-programs --disable-doc \
      --disable-avdevice --disable-avfilter --disable-swscale --disable-network --disable-autodetect --enable-zlib --extra-cflags=-w "${args[@]}" > /dev/null &&
    make -j"$(nproc)" > /dev/null && make install > /dev/null)
  echo "$stamp" > "$out/ffmpeg/.stamp"
fi

mkdir -pv "$out/lib"
src="$repo/engine/src/main/cpp"; ff="$out/ffmpeg/lib"
gcc -shared -fPIC -O2 -Wall -Wextra -I"$here/stub" -I"$out/ffmpeg/include" -I"$java_home/include" -I"$java_home/include/linux" \
  "$src"/{amvc_jni,media_jni,amv_encoders,storage,scale,decode}.c -o "$out/lib/libamvc.so" \
  -Wl,-Bsymbolic -Wl,--no-undefined -Wl,--version-script="$src/libamvc.map" \
  "$ff/libavformat.a" "$ff/libavcodec.a" "$ff/libswresample.a" "$ff/libavutil.a" -lz -lm -pthread
ls -l "$out/lib/libamvc.so"

# 2 min (a fast computer converts 30 s in one, too fast to press Pause), with key pictures only every 250 (10.4 s) and B-frames, so a resume has something to catch up.
ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc2=size=1280x720:rate=24000/1001:duration=120" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=120" -c:v libx264 -preset veryfast -crf 32 -bf 3 -g 250 -sc_threshold 0 \
  -pix_fmt yuv420p -c:a ac3 -metadata:s:a language=eng "$out/clip.mkv"
ls -l "$out/clip.mkv"
