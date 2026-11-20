#!/usr/bin/env fish
# baseline.fish — time the ffmpeg-based AMV pipeline on this device, as a baseline for amvc.
#
# Runs six short tests on one video and prints a summary table:
#   A  the original setup_sh_v2 command (its first filter chain)
#   B  the same with fps=25 moved to the front of the filter chain
#   C  amvc's geometry at 160x128 done in software by ffmpeg (the planned software fallback)
#   D  decode only, no scaling or encoding (what decoding alone costs through ffmpeg)
#   E  AMV encode only at 160x128 (a synthetic picture, no decoding)
#   F  AMV encode only at 320x256
# Compare the numbers with the in-app "Decode benchmark" on the same file.
#
# usage: fish baseline.fish [-t SECONDS] VIDEO      (default 30 s per test)
# Temporary output goes to a private folder under $TMPDIR and is deleted at the end.

argparse h/help 't/seconds=' -- $argv; or exit 2
if set -q _flag_help; or test (count $argv) -ne 1
    echo "usage: fish baseline.fish [-t SECONDS] VIDEO"
    exit 2
end

set -g src $argv[1]
set -g secs 30
set -q _flag_seconds; and set secs $_flag_seconds
if not string match -qr '^[0-9]+$' -- $secs
    echo "seconds must be a whole number: $secs"
    exit 2
end
if not test -f "$src"
    echo "not a file: $src"
    exit 1
end
for tool in ffmpeg ffprobe mktemp
    if not command -q $tool
        echo "missing $tool — install with: pkg install ffmpeg coreutils"
        exit 1
    end
end

set -l tmpbase /tmp
set -q TMPDIR; and set tmpbase $TMPDIR
set -g workdir (mktemp -d "$tmpbase/amvc-bench.XXXXXX"); or exit 1
set -g results

function banner
    set_color --bold cyan
    echo
    echo "=== $argv ==="
    set_color normal
end

function cleanup --on-signal INT --on-signal TERM
    banner "Cleaning up"
    rm -rfv -- $workdir
    exit 130
end

# run_test LABEL FFMPEG-ARGS... ; the word OUT in the arguments is replaced by a temp file path.
function run_test --argument-names label
    set -l out $workdir/test.amv
    set -l args (string replace -- OUT $out $argv[2..-1])
    banner $label
    set_color brblack
    echo "ffmpeg $args"
    set_color normal

    # ffmpeg redraws its stats line with carriage returns; turn them into lines to parse.
    set -l log (ffmpeg -hide_banner -nostdin -y -benchmark $args 2>&1 | string replace -a \r \n)
    set -l rc $pipestatus[1]

    set -l frames (string match -r -g 'frame=\s*(\d+)' -- $log)[-1]
    set -l t (string match -r -g 'time=(\d+):(\d+):([\d.]+)' -- $log)
    set -l bench (string match -r -g 'bench: utime=([\d.]+)s stime=([\d.]+)s rtime=([\d.]+)s' -- $log)

    if test $rc -ne 0; or test -z "$frames"; or test (count $bench) -ne 3
        set_color red
        echo "FAILED (exit $rc). Last lines:"
        printf '  %s\n' $log[-5..-1]
        set_color normal
        set -a results (printf '%-36s %s' $label FAILED)
    else
        set -l media (math "$t[-3] * 3600 + $t[-2] * 60 + $t[-1]")
        set -l rtime $bench[3]
        set -l fps (math -s1 "$frames / $rtime")
        set -l speed (math -s2 "$media / $rtime")
        set -l cores (math -s2 "($bench[1] + $bench[2]) / $rtime")
        echo "frames $frames · wall $rtime s · $fps fps · "$speed"x realtime · $cores cores busy"
        set -a results (printf '%-36s %7s %8s %8s %7s' $label $frames $fps "$speed"x $cores)
    end
    test -e $out; and rm -fv -- $out
    # Let the device cool briefly so tests don't heat each other.
    sleep 5
end

banner "Probing source"
set -l vcodec (ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of default=nw=1:nk=1 -- $src)
set -l vinfo (ffprobe -v error -select_streams v:0 -show_entries stream=width,height,r_frame_rate,pix_fmt -of default=nw=1:nk=1 -- $src)
set -l acount (count (ffprobe -v error -select_streams a -show_entries stream=index -of default=nw=1:nk=1 -- $src))
echo "file   $src"
echo "video  $vcodec $vinfo (width, height, pixel format, frame rate)"
echo "audio  $acount stream(s)"

# Same hardware decoder choice as setup_sh_v2.
set -l hw
switch $vcodec
    case h264 hevc vp8 vp9
        set hw -c:v {$vcodec}_mediacodec
        echo "decoder $vcodec""_mediacodec (hardware, as in the original script)"
    case '*'
        echo "decoder software (no MediaCodec wrapper for $vcodec)"
end

# AMV needs exactly one audio stream; add silence when the source has none.
set -l silence
set -l amap
if test $acount -eq 0
    set silence -f lavfi -i anullsrc=r=22050:cl=mono
    set amap -shortest
end

set -l amv -c:v amv -pix_fmt yuvj420p -c:a adpcm_ima_amv -ac 1 -ar 22050 -block_size 882
set -l vf1 'scale=320:320:flags=bicubic:force_original_aspect_ratio=decrease,crop=256:in_h:32:0,pad=320:ih:64:-1:color=black'
set -l vfc "fps=25,crop='if(gt(iw/ih,64/45),ih*64/45,iw)':ih,scale=128:128:flags=bicubic:force_original_aspect_ratio=decrease:force_divisible_by=2,pad=160:128:32+(128-iw)/2:(128-ih)/2:color=black"

run_test "A original script (320 wide)" $hw -i $src $silence -t $secs $amv -vstrict -1 -r 25 -vf $vf1 $amap OUT
run_test "B original + fps=25 first" $hw -i $src $silence -t $secs $amv -vstrict -1 -r 25 -vf "fps=25,$vf1" $amap OUT
run_test "C amvc geometry 160x128 (software)" $hw -i $src $silence -t $secs $amv -vf $vfc $amap OUT
run_test "D decode only" $hw -i $src -t $secs -an -f null -
run_test "E AMV encode only 160x128" -f lavfi -i testsrc2=s=160x128:r=25 -f lavfi -i anullsrc=r=22050:cl=mono -t $secs $amv OUT
run_test "F AMV encode only 320x256" -f lavfi -i testsrc2=s=320x256:r=25 -f lavfi -i anullsrc=r=22050:cl=mono -t $secs $amv OUT

banner "Summary ($secs s per test)"
printf '%-36s %7s %8s %8s %7s\n' test frames fps speed cores
printf '%s\n' $results
echo
echo "Copy the summary above into the chat, together with the app's benchmark report."

banner "Cleaning up"
rm -rfv -- $workdir
