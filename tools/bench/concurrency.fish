#!/usr/bin/env fish
# concurrency.fish — does decoding several streams at once raise total throughput on this device?
#
# Decode-only tests (no scaling or encoding), each for a fixed time:
#   1  hardware x1
#   2  software x1, all cores
#   3  software x1, 2 threads
#   4  hardware x2 at once
#   5  hardware + software (3 threads) at once
#   6  hardware x2 + software (2 threads) at once
# Streams in one test start at different points in the file so they don't share cached data.
# The summary gives each stream's fps and the combined fps and x realtime.
#
# usage: fish concurrency.fish [-t SECONDS] [-H DECODER] VIDEO   (default 20 s per test)
#   -H overrides the hardware decoder name (for debugging on other machines).
# Logs go to a private folder under $TMPDIR, deleted at the end.

argparse h/help 't/seconds=' 'H/hw=' -- $argv; or exit 2
if set -q _flag_help; or test (count $argv) -ne 1
    echo "usage: fish concurrency.fish [-t SECONDS] [-H DECODER] VIDEO"
    exit 2
end

set -g src $argv[1]
set -g secs 20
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
set -g workdir (mktemp -d "$tmpbase/amvc-conc.XXXXXX"); or exit 1
set -g results

function banner
    set_color --bold cyan
    echo
    echo "=== $argv ==="
    set_color normal
end

function cleanup --on-signal INT --on-signal TERM
    banner "Cleaning up"
    kill (jobs -p) 2>/dev/null
    rm -rfv -- $workdir
    exit 130
end

banner "Probing source"
set -g vcodec (ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of default=nw=1:nk=1 -- $src)
set -l rate (string split / -- (ffprobe -v error -select_streams v:0 -show_entries stream=r_frame_rate -of default=nw=1:nk=1 -- $src))
set -g srcfps (math "$rate[1] / $rate[2]")
set -l dur (ffprobe -v error -show_entries format=duration -of default=nw=1:nk=1 -- $src)
# Start offsets for up to three streams: start, 35% and 70% of the file (all 0 for short files).
set -g offsets 0 0 0
if test (math "floor($dur)") -gt (math "$secs * 4")
    set offsets 0 (math -s0 "$dur * 0.35") (math -s0 "$dur * 0.70")
end
echo "file      $src"
echo "codec     $vcodec · "(math -s3 $srcfps)" fps · "(math -s0 $dur)" s"

set -g hwdec
if set -q _flag_hw
    set hwdec $_flag_hw
else
    switch $vcodec
        case h264 hevc vp8 vp9 av1 mpeg4
            set hwdec {$vcodec}_mediacodec
        case mpeg2video
            set hwdec mpeg2_mediacodec
    end
end
if test -n "$hwdec"; and not ffmpeg -hide_banner -decoders 2>/dev/null | string match -q -r -- " $hwdec "
    echo "ffmpeg has no $hwdec decoder; hardware tests will be skipped"
    set hwdec
end
echo "hardware  "(test -n "$hwdec"; and echo $hwdec; or echo none)
echo "software  $vcodec (ffmpeg built-in)"

# run_group LABEL SPEC... ; each SPEC is hw or sw:THREADS. Streams run in parallel.
function run_group --argument-names label
    set -l specs $argv[2..-1]
    if test -z "$hwdec"; and string match -q 'hw*' -- $specs
        set -a results (printf '%-34s %s' $label "skipped (no hardware decoder)")
        return
    end
    banner $label
    set -l i 0
    for spec in $specs
        set i (math $i + 1)
        set -l parts (string split : -- $spec)
        set -l dec
        if test $parts[1] = hw
            set dec -c:v $hwdec
        else
            set dec -c:v $vcodec -threads $parts[2]
        end
        set -l args -hide_banner -nostdin -benchmark -ss $offsets[$i] -t $secs $dec -i $src -an -sn -f null -
        set_color brblack; echo "[$i] ffmpeg $args"; set_color normal
        ffmpeg $args 2>$workdir/p$i.log &
    end
    wait

    set -l total 0
    set -l maxrt 0
    set -l per
    set -l failed 0
    for n in (seq $i)
        set -l log (tr '\r' '\n' < $workdir/p$n.log)
        set -l frames (string match -r -g 'frame=\s*(\d+)' -- $log)[-1]
        set -l rt (string match -r -g 'rtime=([\d.]+)s' -- $log)[-1]
        if test -z "$frames"; or test -z "$rt"
            set failed 1
            set_color red; echo "[$n] failed:"; printf '    %s\n' $log[-4..-1]; set_color normal
            set -a per FAIL
            continue
        end
        set -l fps (math -s1 "$frames / $rt")
        echo "[$n] $specs[$n]: $frames frames in $rt s = $fps fps"
        set -a per $fps
        set total (math "$total + $frames")
        set maxrt (math "max($maxrt, $rt)")
        rm -f -- $workdir/p$n.log
    end
    if test $failed -eq 1; or test $maxrt = 0
        set -a results (printf '%-34s %-22s %s' $label (string join ' + ' -- $per) FAILED)
    else
        set -l sum (math -s1 "$total / $maxrt")
        set -l xrt (math -s2 "$total / $maxrt / $srcfps")
        set -a results (printf '%-34s %-22s %8s %7sx' $label (string join ' + ' -- $per) $sum $xrt)
    end
    sleep 5   # let the device cool between tests
end

run_group "1 hardware x1" hw
run_group "2 software x1 (all cores)" sw:0
run_group "3 software x1 (2 threads)" sw:2
run_group "4 hardware x2" hw hw
run_group "5 hardware + software(3)" hw sw:3
run_group "6 hardware x2 + software(2)" hw hw sw:2

banner "Summary ($secs s per test, decode only)"
printf '%-34s %-22s %8s %8s\n' test "fps per stream" total realtime
printf '%s\n' $results
echo
echo "Paste this summary into the chat."

banner "Cleaning up"
rm -rfv -- $workdir
