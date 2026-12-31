#!/usr/bin/env bash
# Checks the decode front ends (engine/src/main/cpp/decode.c) with decode_check.c, per ABI under
# qemu-user, on files generated here with the host's ffmpeg (encoders amvc's build lacks):
#   - probe fields (rotation, pixel shape, chroma, bit depth, field order, HDR, languages);
#   - software decoding: every picture's MD5 against the host ffmpeg's framemd5 (bit-exact codecs);
#   - resuming: after a seek to any picture, in every container, the pictures of an uninterrupted
#     decode, starting at a key packet;
#   - packets for hardware decoding: Annex B parameter sets and packets for H.264 and HEVC;
#   - each added pixel layout through the downscale (NEON against scalar);
#   - audio: downmix matrix, resampled length, late start, trim, gap, seek, pre-rolled resume, limiter.
# Usage: check-decode.sh [ABI...]   (default: armeabi-v7a arm64-v8a)
# Needs: build.sh's output, the NDK, qemu-user, and an ffmpeg with libx264, libx265, libvpx,
# libaom, mjpeg, mpeg2video, mpeg4, libopus, ac3 and flac encoders on the host. Writes only to a temporary
# directory (about 30 MB), removed at exit.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../../.." && pwd)"
source "$repo/engine/ffmpeg/versions.env"
out="${AMVC_NATIVE_OUT:-$repo/engine/ffmpeg/out}"
abis=("$@")
[ ${#abis[@]} -gt 0 ] || abis=(armeabi-v7a arm64-v8a)

banner() { printf '\n==== %s ====\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
emulator() {
  local arch; case "$1" in armeabi-v7a) arch=arm ;; arm64-v8a) arch=aarch64 ;; *) return 1 ;; esac
  command -v "qemu-$arch-static" || command -v "qemu-$arch" || fail "qemu-$arch is not installed"
}
command -v ffmpeg >/dev/null || fail "ffmpeg is not installed on the host"

ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_HOME:+$ANDROID_HOME/ndk/$NDK_VERSION}}}"
[ -n "$ndk" ] && [ -f "$ndk/source.properties" ] || fail "NDK not found; set ANDROID_NDK_HOME"
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"

work="$(mktemp -d)"
trap 'rm -rf "$work" && echo "Removed $work"' EXIT
media="$work/media"
mkdir -p "$media"

failures=0
check() { # description, then a command that must succeed
  local what="$1"; shift
  if "$@"; then printf 'ok    %s\n' "$what"; else printf 'FAIL  %s\n' "$what"; failures=$((failures + 1)); fi
}

# ---- Test files (host ffmpeg) ----------------------------------------------------------------
banner "test files: $(ffmpeg -hide_banner -version | head -n1)"
ff() { ffmpeg -hide_banner -loglevel error -y "$@"; }
src="testsrc2=size=320x240:rate=25:duration=1.2"
# H.264 4:2:0 with B-frames, square pixels made 4:3, English, then turned 90 degrees clockwise for
# display (ffmpeg's -display_rotation counts anticlockwise), as a phone in portrait records.
ff -f lavfi -i "$src" -vf setsar=4/3 -c:v libx264 -pix_fmt yuv420p -bf 2 -metadata:s:v language=eng -metadata:s:v title="Main video" "$media/h264.mp4"
ff -display_rotation 270 -i "$media/h264.mp4" -c copy -metadata:s:v language=eng "$media/h264_rot.mp4"
# H.264 High 4:2:2 10-bit, interlaced (the container says top field first; x264 codes bottom first).
ff -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1.2" -c:v libx264 -pix_fmt yuv422p10le -flags +ildct+ilme -field_order tt "$media/h264_422_10_tt.mkv"
# H.264 4:4:4 at an odd size, and grey.
ff -f lavfi -i "testsrc2=size=319x241:rate=25:duration=1" -c:v libx264 -pix_fmt yuv444p "$media/h264_444_odd.mkv"
ff -f lavfi -i "$src" -c:v libx264 -pix_fmt gray "$media/h264_gray.mkv"
# RGB (set aside by the downscale).
ff -f lavfi -i "testsrc2=size=160x120:rate=25:duration=0.4" -c:v libx264rgb -pix_fmt bgr0 "$media/h264_rgb.mkv"
# HEVC 4:2:0 in Matroska (packets), HEVC Main 10 HDR10 with metadata.
ff -f lavfi -i "$src" -c:v libx265 -pix_fmt yuv420p -x265-params log-level=error "$media/hevc.mkv"
ff -f lavfi -i "testsrc2=size=320x240:rate=25:duration=0.6" -c:v libx265 -pix_fmt yuv420p10le \
   -color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc \
   -x265-params "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:hdr10=1:master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(40000000,50):max-cll=1000,400" \
   "$media/hevc_hdr10.mkv"
# VP9 profile 2, AV1, MPEG-2 interlaced in MPEG-TS, MJPEG 4:2:2 and odd 4:2:0.
ff -f lavfi -i "$src" -c:v libvpx-vp9 -pix_fmt yuv420p10le -deadline realtime -cpu-used 8 "$media/vp9_p2.webm"
ff -f lavfi -i "testsrc2=size=320x240:rate=25:duration=0.6" -c:v libaom-av1 -cpu-used 8 -pix_fmt yuv420p "$media/av1.mkv"
ff -f lavfi -i "testsrc2=size=720x480:rate=30000/1001:duration=1" -c:v mpeg2video -flags +ildct+ilme -top 1 -b:v 4M "$media/mpeg2_int.ts"
ff -f lavfi -i "$src" -c:v mjpeg -pix_fmt yuvj422p "$media/mjpeg422.avi"
ff -f lavfi -i "testsrc2=size=319x241:rate=25:duration=0.6" -c:v mjpeg -pix_fmt yuvj420p "$media/mjpeg_odd.avi"
# Resuming: key pictures every 40, B-frames, open groups of pictures, in containers with and
# without an index or display times.
long="testsrc2=size=320x240:rate=25:duration=6"
ff -f lavfi -i "$long" -c:v libx264 -bf 3 -g 40 -x264-params open-gop=1 "$media/r_h264.mp4"
for e in ts mkv flv; do ff -i "$media/r_h264.mp4" -c copy "$media/r_h264.$e"; done
# With wavefronts a resumed HEVC stream is decoded by rows; found in the header (MKV) or the first packet (TS).
for w in 1 0; do
  ff -f lavfi -i "$long" -c:v libx265 -x265-params "log-level=error:open-gop=1:keyint=40:min-keyint=40:wpp=$w" "$media/r_hevc_wpp$w.ts"
  ff -i "$media/r_hevc_wpp$w.ts" -c copy "$media/r_hevc_wpp$w.mkv"
done
ff -f lavfi -i "$long" -c:v mpeg2video -bf 2 -g 15 -b:v 2M "$media/r_mpeg2.mpg"
ff -f lavfi -i "$long" -c:v mpeg4 -bf 2 -g 40 -vtag XVID "$media/r_xvid.avi"
# Audio.
tone() { echo "sin(2*PI*440*t)*$1"; }
ff -f lavfi -i "aevalsrc=0|0|$(tone 0.25)|0|0|0:channel_layout=5.1(side):sample_rate=48000:duration=4" -c:a flac "$media/a_51_centre.flac"
ff -f lavfi -i "aevalsrc=0|0|$(tone 0.25)|0|0|0:channel_layout=5.1(side):sample_rate=48000:duration=4" -c:a ac3 -b:a 384k -center_mixlev 0.595 "$media/a_51_centre.ac3"
ff -f lavfi -i "aevalsrc=$(tone 0.5)|$(tone 0.5):channel_layout=stereo:sample_rate=48000:duration=10" -c:a flac "$media/a_stereo_10s.flac"
ff -f lavfi -i "aevalsrc=$(tone 0.5):sample_rate=44100:duration=2" -c:a flac "$media/a_mono.flac"
ff -f lavfi -i "aevalsrc=$(tone 0.5)|$(tone 0.5):channel_layout=stereo:sample_rate=48000:duration=10" -c:a aac -b:a 128k "$media/a_stereo_aac.m4a"
ff -i "$media/a_stereo_aac.m4a" -c copy "$media/a_stereo_aac.mkv"
ff -i "$media/a_stereo_10s.flac" -c:a libopus -b:a 128k "$media/a_stereo_opus.webm"
ff -i "$media/r_mpeg2.mpg" -i "$media/a_stereo_10s.flac" -map 0:v -map 1:a -t 6 -c:v copy -c:a ac3 -b:a 192k "$media/a_ac3.mpg"
ff -itsoffset 1 -i "$media/a_mono.flac" -c copy "$media/a_late.mka"
ff -f lavfi -i "aevalsrc=$(tone 0.5):sample_rate=44100:duration=2" -af "asetpts=PTS+gte(T\,1)*0.3/TB" -c:a flac "$media/a_gap.mka"
ff -f lavfi -i "aevalsrc=$(tone 1.0)|$(tone 1.0):channel_layout=stereo:sample_rate=48000:duration=2" -c:a pcm_s16le "$media/a_loud.wav"
ls -l "$media"

# ---- Expectations ------------------------------------------------------------------------------
kv_is() { grep -qx "$2=$3" <<< "$1"; }
near() { awk -v a="$1" -v b="$2" -v t="$3" 'BEGIN { d = a - b; if (d < 0) d = -d; exit !(d <= t) }'; }
field() { sed -nE "s/^$2 (.*)/\1/p" <<< "$1" | head -n1; }
export -f near

# The host ffmpeg's framemd5 of every picture, decoded without frame-rate changes.
host_md5s() { ffmpeg -hide_banner -loglevel error -i "$1" -map 0:v:0 -fps_mode passthrough -f framemd5 - | awk -F', *' '!/^#/ {print $NF}'; }
same_frames() { # tool output, file
  local ours theirs
  ours="$(sed -nE 's/^frame .* md5 ([0-9a-f]+)$/\1/p' <<< "$1")"
  theirs="$(host_md5s "$2")"
  [ -n "$ours" ] && [ "$ours" = "$theirs" ] || { printf '  ours %s pictures, host %s\n' "$(wc -l <<< "$ours")" "$(wc -l <<< "$theirs")"; return 1; }
}

for abi in "${abis[@]}"; do
  case "$abi" in
    armeabi-v7a) triple=armv7a-linux-androideabi; cflags="-mfpu=neon -mfloat-abi=softfp" ;;
    arm64-v8a)   triple=aarch64-linux-android;     cflags="" ;;
    *) fail "unsupported ABI $abi" ;;
  esac
  prefix="$out/$abi"
  [ -f "$prefix/lib/libavcodec.a" ] || fail "$prefix: run build.sh first"
  banner "$abi: build decode_check (NDK, as in libamvc.so)"
  # shellcheck disable=SC2086
  "$tc/$triple$ANDROID_API-clang" -O2 -Wall -Wextra -Werror -static $cflags \
    -ffunction-sections -fdata-sections -Wl,--gc-sections -s \
    -I"$prefix/include" -I"$repo/engine/src/main/cpp" \
    "$repo/engine/src/main/cpp/decode.c" "$repo/engine/src/main/cpp/scale.c" "$here/decode_check.c" \
    -o "$work/decode_check-$abi" \
    "$prefix/lib/libavformat.a" "$prefix/lib/libavcodec.a" "$prefix/lib/libswresample.a" \
    "$prefix/lib/libavutil.a" "$prefix/lib/libdav1d.a" -lz -lm -pthread
  emu="$(emulator "$abi")"
  dc() { "$emu" "$work/decode_check-$abi" "$@"; }

  banner "$abi: probe"
  show() { grep -E '^s0\.(codec|chroma|bits|field_order|color_[a-z]+|hdr_peak|rotation|sar|language|channels|sample_rate)=' <<< "$1" | tr '\n' ' '; echo; }
  p="$(dc probe "$media/h264_rot.mp4")"; show "$p"
  check "H.264 rotation 90, pixel shape 4:3, English, 4:2:0 8-bit" \
    bash -c 'grep -qx "s0.rotation=90" <<< "$1" && grep -qx "s0.sar=4:3" <<< "$1" && grep -qx "s0.language=eng" <<< "$1" && grep -qx "s0.chroma=420" <<< "$1" && grep -qx "s0.bits=8" <<< "$1"' _ "$p"
  p="$(dc probe "$media/h264_422_10_tt.mkv")"; show "$p"
  # The field order is the container's or the stream's, which differ by ffmpeg version here.
  check "H.264 4:2:2 10-bit, interlaced" bash -c 'grep -qx "s0.chroma=422" <<< "$1" && grep -qx "s0.bits=10" <<< "$1" && grep -qxE "s0.field_order=(tt|bb|tb|bt)" <<< "$1"' _ "$p"
  p="$(dc probe "$media/hevc_hdr10.mkv")"; show "$p"
  check "HEVC HDR10: PQ, BT.2020" bash -c 'grep -qx "s0.color_trc=smpte2084" <<< "$1" && grep -qx "s0.color_space=bt2020nc" <<< "$1"' _ "$p"
  p="$(dc probe "$media/h264_rgb.mkv")"; show "$p"
  check "RGB video reported as rgb" bash -c 'grep -qx "s0.chroma=rgb" <<< "$1"' _ "$p"
  p="$(dc probe "$media/a_51_centre.ac3")"; show "$p"
  check "AC-3 5.1: six channels at 48 kHz" bash -c 'grep -qx "s0.channels=6" <<< "$1" && grep -qx "s0.sample_rate=48000" <<< "$1"' _ "$p"
  p="$(dc probe "$media/mpeg2_int.ts")"; show "$p"
  check "MPEG-TS: MPEG-2 video found" bash -c 'grep -qx "s0.codec=mpeg2video" <<< "$1" || grep -qx "s1.codec=mpeg2video" <<< "$1"' _ "$p"

  banner "$abi: software decoding against the host ffmpeg"
  # H.264, HEVC, VP9 and AV1 decoding is bit-exact everywhere: every picture must match.
  for f in h264.mp4 h264_422_10_tt.mkv h264_444_odd.mkv h264_gray.mkv hevc.mkv hevc_hdr10.mkv vp9_p2.webm av1.mkv; do
    o="$(dc frames "$media/$f" 4)"
    check "$f: $(tail -n1 <<< "$o"), every picture identical" same_frames "$o" "$media/$f"
  done
  # MPEG-2 and MJPEG use a per-CPU inverse DCT, so only the picture count is compared.
  for f in mpeg2_int.ts mjpeg422.avi mjpeg_odd.avi; do
    o="$(dc frames "$media/$f" 4)"
    n="$(sed -nE 's/^frames ([0-9]+) errors 0 .*/\1/p' <<< "$o")"
    check "$f: $(tail -n1 <<< "$o"), as many pictures as the host" bash -c '[ -n "$1" ] && [ "$1" -eq "$(ffmpeg -hide_banner -loglevel error -i "$2" -map 0:v:0 -fps_mode passthrough -f framemd5 - | grep -vc "^#")" ]' _ "$n" "$media/$f"
  done
  o="$(dc frames "$media/h264_422_10_tt.mkv")"
  check "interlaced flag on every 4:2:2 10-bit picture" bash -c '! grep "^frame " <<< "$1" | grep -qvE " flags (1|3|9|11) "' _ "$o"
  o="$(dc frames "$media/hevc_hdr10.mkv")"
  check "HDR10 peak 1000 nits from the stream's own metadata" bash -c '! grep "^frame " <<< "$1" | grep -qv " peak 1000 "' _ "$o"

  banner "$abi: resuming"
  for f in r_h264.mp4 r_h264.ts r_h264.mkv r_h264.flv r_hevc_wpp1.ts r_hevc_wpp1.mkv r_hevc_wpp0.ts r_hevc_wpp0.mkv r_mpeg2.mpg r_xvid.avi; do
    o="$(dc resume "$media/$f" 7 2>/dev/null || true)"
    case $f in r_hevc_wpp1.*) side="rows of a picture" ;; *) side="pictures" ;; esac
    check "$f: $(tail -n1 <<< "$o")" grep -q ": 0 wrong, 0 not from a key packet;.*; $side side by side\$" <<< "$o"
  done

  banner "$abi: packets for hardware decoding"
  o="$(dc packets "$media/h264.mp4")"
  check "H.264 in MP4: Annex B parameter sets and packets ($(tail -n1 <<< "$o"))" bash -c 'grep -q "^extradata [1-9][0-9]* annexb 1" <<< "$1" && grep -q "annexb 1 errors 0" <<< "$1"' _ "$o"
  o="$(dc packets "$media/hevc.mkv")"
  check "HEVC in Matroska: Annex B parameter sets and packets ($(tail -n1 <<< "$o"))" bash -c 'grep -q "^extradata [1-9][0-9]* annexb 1" <<< "$1" && grep -q "annexb 1 errors 0" <<< "$1"' _ "$o"
  o="$(dc packets "$media/vp9_p2.webm")"
  check "VP9: packets as they are ($(tail -n1 <<< "$o"))" bash -c 'grep -q "^packets 30 " <<< "$1"' _ "$o"

  banner "$abi: pixel layouts through the downscale"
  for f in h264.mp4 h264_422_10_tt.mkv h264_444_odd.mkv h264_gray.mkv vp9_p2.webm mpeg2_int.ts mjpeg422.avi mjpeg_odd.avi hevc_hdr10.mkv; do
    o="$(dc scale "$media/$f")"
    check "$f: $o" bash -c 'grep -q "NEON identical\|NEON not built" <<< "$1"' _ "$o"
  done
  check "RGB is refused by the downscale" bash -c '! dc_out="$("$@" 2>&1)" && grep -q "unsupported layout" <<< "$dc_out"' _ "$emu" "$work/decode_check-$abi" scale "$media/h264_rgb.mkv"

  banner "$abi: audio"
  o="$(dc matrix)"; printf '%s\n' "$o"
  check "downmix 5.1: C 0.707, L/R 0.5, surrounds 0.354, LFE 0" grep -q "^5.1(side) FL=0.500 FR=0.500 FC=0.707 LFE=0.000 SL=0.354 SR=0.354$" <<< "$o"
  check "downmix 7.1: each surround 0.25" grep -q "BL=0.250 BR=0.250 SL=0.250 SR=0.250$" <<< "$o"
  check "downmix with AC-3 levels: C 0.595, surrounds 0.25" grep -q "^5.1(side)+ac3.* 0.500 0.500 0.595 0.000 0.250 0.250$" <<< "$o"
  o="$(dc audio "$media/a_51_centre.flac" 0)"
  # Centre sine at amplitude 0.25 times 0.707: RMS 0.125.
  check "5.1 centre-only FLAC: level $(field "$o" rms) (0.125 expected), $(field "$o" samples) samples (88200)" \
    bash -c 'near "$(sed -nE "s/^rms //p" <<< "$1")" 0.125 0.003 && near "$(sed -nE "s/^samples //p" <<< "$1")" 88200 2' _ "$o"
  o="$(dc audio "$media/a_51_centre.ac3" 0)"
  check "AC-3 5.1 uses the file's levels: $(field "$o" downmix)" bash -c 'grep -q "file.s downmix levels" <<< "$1" && near "$(sed -nE "s/^rms //p" <<< "$1")" 0.105 0.006' _ "$o"
  o="$(dc audio "$media/a_stereo_10s.flac" 0)"
  check "48 kHz stereo, 10 s: $(field "$o" samples) samples (220500), not limited" \
    bash -c 'near "$(sed -nE "s/^samples //p" <<< "$1")" 220500 2 && grep -qx "limited 0" <<< "$1" && near "$(sed -nE "s/^rms //p" <<< "$1")" 0.3536 0.003' _ "$o"
  o="$(dc audio "$media/a_stereo_10s.flac" 0 5000000)"
  check "seek to 5 s: $(field "$o" samples) samples (110250)" bash -c 'near "$(sed -nE "s/^samples //p" <<< "$1")" 110250 2' _ "$o"
  # Resume (D-068): sample-exact, and after 500 ms of pre-roll the same samples as an
  # uninterrupted read (FLAC: lossless; AAC: MDCT overlap). 77910 = 106 blocks of 735 (30 fps).
  for f in a_stereo_10s.flac a_stereo_aac.m4a; do
    o="$(dc audio-resume "$media/$f" 0 77910 0)"
    printf '%s without pre-roll: %s differing, max %s\n' "$f" "$(field "$o" differ)" "$(field "$o" maxdiff)"
    o="$(dc audio-resume "$media/$f" 0 77910 11025)"
    check "$f resumed at 77910 with pre-roll: $(field "$o" tail), $(field "$o" differ) differing, max $(field "$o" maxdiff) (<= 2)" \
      bash -c 'grep -qE "^tail ([0-9]+) \(expected \1\)$" <<< "$1" && [ "$(sed -nE "s/^maxdiff //p" <<< "$1")" -le 2 ]' _ "$o"
  done
  # Matroska rounds timestamps to 1 ms: a resume must still continue on the first run's samples.
  for f in a_stereo_aac.mkv a_stereo_opus.webm; do
    for at in 77910 110250 200018; do
      o="$(dc audio-resume "$media/$f" 0 $at 11025)"
      check "$f resumed at $at: $(field "$o" tail), $(field "$o" differ) differing, max $(field "$o" maxdiff) (<= 4)" \
        bash -c 'grep -qE "^tail ([0-9]+) \(expected \1\)$" <<< "$1" && [ "$(sed -nE "s/^maxdiff //p" <<< "$1")" -le 4 ]' _ "$o"
    done
  done
  # A seek in MPEG-PS lands inside an AC-3 frame: its cut-off rest is not damage.
  for at in 1500000 3000000 4500000; do
    o="$(dc audio "$media/a_ac3.mpg" 540000 $at 2>/dev/null)"
    check "a_ac3.mpg from $at us: $(field "$o" errors) decode errors" test "$(field "$o" errors)" = 0
  done
  o="$(dc audio "$media/a_late.mka" 0)"
  check "audio starting 1 s late: onset at $(field "$o" onset) (22050), $(field "$o" samples) samples (66150)" \
    bash -c 'near "$(sed -nE "s/^onset //p" <<< "$1")" 22050 30 && near "$(sed -nE "s/^samples //p" <<< "$1")" 66150 30' _ "$o"
  o="$(dc audio "$media/a_mono.flac" 500000)"
  check "audio before the first picture trimmed: $(field "$o" samples) samples (33075)" bash -c 'near "$(sed -nE "s/^samples //p" <<< "$1")" 33075 2' _ "$o"
  o="$(dc audio "$media/a_gap.mka" 0)"
  check "300 ms gap filled: $(field "$o" gaps) input samples, $(field "$o" samples) samples (50715)" \
    bash -c 'grep -qE "^gaps 1 1[0-9]{4}$" <<< "$1" && near "$(sed -nE "s/^samples //p" <<< "$1")" 50715 300' _ "$o"
  o="$(dc audio "$media/a_loud.wav" 0)"
  check "full-scale stereo: limited, peak $(field "$o" peak) <= 29205 (-1 dBFS)" \
    bash -c '[ "$(sed -nE "s/^peak //p" <<< "$1")" -le 29205 ] && ! grep -qx "limited 0" <<< "$1"' _ "$o"
  o="$(dc limiter)"; printf '%s\n' "$o"
  check "limiter checks" grep -q "^limiter: 0 failed$" <<< "$o"
done

banner "Decode checks: $failures failed"
[ "$failures" -eq 0 ] || exit 1
