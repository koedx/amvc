#!/usr/bin/env fish
# suite.fish — which test clips can this device decode, and how fast?
#
# For each file: probes the first video stream, then times ffmpeg decoding (decode only, no
# scaling or encoding) with the hardware MediaCodec decoder, if ffmpeg has one for the codec,
# and with ffmpeg's software decoder on all cores. Then checks that every audio stream decodes.
# The summary gives fps and x realtime per path, or FAIL with the error.
#
# usage: fish suite.fish [-t SECONDS] [-y] DIR_OR_FILE...   (default: first 10 s of each file)
#   A directory is searched (with subfolders) for every file except manifests and checksums.
#   Get the clips with tools/bench/getclips.fish. -y skips the start prompt.
# Disk: writes nothing. Decoded frames are discarded and ffmpeg's output is parsed from memory.
# CPU: timings are only meaningful with the device otherwise idle (see the preflight notes).

argparse h/help 't/seconds=' y/yes -- $argv; or exit 2
if set -q _flag_help; or test (count $argv) -lt 1
    echo "usage: fish suite.fish [-t SECONDS] [-y] DIR_OR_FILE..."
    exit 2
end

set -g secs 10
set -q _flag_seconds; and set secs $_flag_seconds
if not string match -qr '^[0-9]+$' -- $secs
    echo "seconds must be a whole number: $secs"
    exit 2
end
for tool in ffmpeg ffprobe
    if not command -q $tool
        echo "missing $tool — install with: pkg install ffmpeg"
        exit 1
    end
end

set -g results
set -g wakelock 0
set -g decoders (ffmpeg -hide_banner -decoders 2>/dev/null | string match -r -g '^ \S+ (\S+_mediacodec) ')

function banner
    set_color --bold cyan
    echo
    echo "=== $argv ==="
    set_color normal
end

function release_wakelock
    if test $wakelock = 1
        echo "releasing the Termux wake lock (termux-wake-unlock)"
        termux-wake-unlock
        set -g wakelock 0
    end
end

function on_interrupt --on-signal INT --on-signal TERM
    echo
    echo "interrupted"
    release_wakelock
    exit 130
end

# The MediaCodec decoder ffmpeg offers for an ffprobe codec name, if any.
function hw_decoder --argument-names codec
    set -l name {$codec}_mediacodec
    switch $codec
        case mpeg2video
            set name mpeg2_mediacodec
    end
    contains -- $name $decoders; and echo $name
end

# time_decode ARGS... : runs one decode and prints "fps" or "FAIL: reason".
# ffmpeg's stderr is captured in memory (no log file); its \r-redrawn stats become lines.
function time_decode
    set -l args -hide_banner -nostdin -benchmark $argv
    set_color brblack >&2; echo "    ffmpeg $args" >&2; set_color normal >&2
    set -l lines (ffmpeg $args 2>&1 >/dev/null | string split \r)
    set -l status_code $pipestatus[1]
    set -l frames (string match -r -g 'frame=\s*(\d+)' -- $lines)[-1]
    set -l rt (string match -r -g 'rtime=([\d.]+)s' -- $lines)[-1]
    if test $status_code -ne 0; or test -z "$frames"; or test "$frames" = 0; or test -z "$rt"
        set -l why (string match -r -i -v 'frame=|bench|^\s*$|Stream mapping|Press|^\s+Stream|Output|Metadata|encoder|Input|Duration|^\s+[a-z_]+\s+:' -- $lines)[-1]
        echo "FAIL: "(string sub -l 60 -- "$why")
        return
    end
    math -s1 "$frames / max($rt, 0.001)"
end

set -g files
for arg in $argv
    if test -d $arg
        for f in (find $arg -type f | sort)
            switch (path basename -- $f)
                case '*.tar' '*.md' '*.json' '*.txt' '*.fish' '*.part' SHA256SUMS '.*'
                    continue
            end
            set -a files $f
        end
    else if test -f $arg
        set -a files $arg
    else
        echo "not found: $arg"
    end
end
if test (count $files) -eq 0
    echo "no files to test"
    exit 1
end

banner "Preflight"
echo "files:    "(count $files)", first $secs s of each"
echo "disk:     nothing is written (decode output is discarded); only the clips themselves take space"
echo "time:     roughly 10-20 min for the full clip set (estimate: 2160p software decodes dominate)"
echo "hardware decoders in ffmpeg: "(string join ' ' -- $decoders; or echo none)
set -l cores (nproc 2>/dev/null; or echo 4)
if test -r /proc/loadavg
    set -l load (string split ' ' -- (cat /proc/loadavg))[1]
    echo "cpu load: $load (1-minute average, $cores cores)"
    if test (math "floor($load * 100)") -gt 100
        set_color yellow
        echo "          something else is using the CPU; results will read low"
        set_color normal
    end
end
set_color yellow
echo "For full CPU: close other apps (browser, players, sync, downloads), keep the screen on with"
echo "Termux in front, and let the tablet cool first. Charging warms it and can make it throttle."
set_color normal
if command -q termux-wake-lock
    echo "taking a Termux wake lock so the CPU does not sleep with the screen off (termux-wake-lock)"
    termux-wake-lock; and set -g wakelock 1
end
if not set -q _flag_yes
    set_color red
    echo "Start the decode tests now?"
    set_color normal
    read -P "[Y/n] " answer
    if string match -qi 'n*' -- $answer
        release_wakelock
        exit 0
    end
end

set -l n 0
for f in $files
    set n (math $n + 1)
    set -l name (path basename -- $f)
    banner "[$n/"(count $files)"] $name"
    set -l probe (ffprobe -v error -show_entries format=format_name -of default=nw=1:nk=1 -- $f 2>&1)
    if test $status -ne 0
        set -l why (string sub -l 60 -- (string replace -- "$f: " "" "$probe[-1]"))
        echo "unreadable: $why"
        set -a results (printf '%-34s %s' (string sub -l 34 -- $name) "UNREADABLE: $why")
        continue
    end
    # First video stream that is not cover art, as key=value pairs.
    set -l v
    for line in (ffprobe -v error -select_streams v -show_entries stream=codec_name,profile,pix_fmt,width,height,avg_frame_rate:stream_disposition=attached_pic -of compact=p=0 -- $f)
        if string match -q '*attached_pic=0*' -- $line
            set v $line
            break
        end
    end
    set -l desc "no video"
    set -l hw "-"
    set -l sw "-"
    if test -n "$v"
        set -l codec (string match -r -g 'codec_name=([^|]*)' -- $v)
        set -l prof (string match -r -g 'profile=([^|]*)' -- $v)
        set -l pix (string match -r -g 'pix_fmt=([^|]*)' -- $v)
        set -l wd (string match -r -g 'width=([^|]*)' -- $v)
        set -l ht (string match -r -g 'height=([^|]*)' -- $v)
        set -l rate (string split / -- (string match -r -g 'avg_frame_rate=([^|]*)' -- $v))
        set -l fps 0
        test (count $rate) -eq 2; and test "$rate[2]" != 0; and set fps (math "$rate[1] / $rate[2]")
        set desc "$codec $prof $pix "$wd"x$ht"
        echo "video     $desc @ "(math -s3 $fps)" fps"

        set -l hwdec (hw_decoder $codec)
        if test -n "$hwdec"
            echo "  hardware ($hwdec):"
            set hw (time_decode -t $secs -c:v $hwdec -i $f -map 0:v:0 -an -sn -dn -f null -)
        else
            set hw "none"
        end
        echo "    -> $hw"
        echo "  software (all cores):"
        set sw (time_decode -t $secs -threads 0 -i $f -map 0:v:0 -an -sn -dn -f null -)
        echo "    -> $sw"
        if test $fps != 0
            string match -qr '^[\d.]+$' -- $hw; and set hw "$hw ("(math -s1 "$hw / $fps")"x)"
            string match -qr '^[\d.]+$' -- $sw; and set sw "$sw ("(math -s1 "$sw / $fps")"x)"
        end
    end

    set -l audio "none"
    set -l naudio (ffprobe -v error -select_streams a -show_entries stream=index -of csv=p=0 -- $f 2>/dev/null | count)
    if test $naudio -gt 0
        echo "  audio ($naudio streams):"
        set -l args -hide_banner -nostdin -v error -t $secs -i $f -map 0:a -vn -sn -dn -f null -
        set_color brblack; echo "    ffmpeg $args"; set_color normal
        set -l errs (ffmpeg $args 2>&1 | string match -v -r 'monotonically|^\s*$')
        if test $pipestatus[1] -ne 0; or test (count $errs) -gt 0
            set audio "FAIL: "(string sub -l 60 -- "$errs[1]")
        else
            set audio "ok x$naudio"
        end
        echo "    -> $audio"
    end
    set -a results (printf '%-34s %-40s %-18s %-18s %s' (string sub -l 34 -- $name) (string sub -l 40 -- $desc) (string sub -l 18 -- $hw) (string sub -l 18 -- $sw) $audio)
    sleep 3   # let the device cool between files
end

banner "Summary (decode only, first $secs s of each file)"
printf '%-34s %-40s %-18s %-18s %s\n' file video "hardware fps" "software fps" audio
printf '%s\n' $results
echo
echo "Paste this summary into the chat."
release_wakelock
