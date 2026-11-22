#!/usr/bin/env fish
# suite.fish — which test clips can this device decode, and how fast?
#
# For each file: probes the first video stream, then times ffmpeg decoding (decode only, no
# scaling or encoding) with the hardware MediaCodec decoder, if ffmpeg has one for the codec,
# and with ffmpeg's software decoder on all cores. Then checks that every audio stream decodes.
# The summary gives fps and x realtime per path, or FAIL with the error; full failure reasons
# are listed under it. The "MediaCodec" column is whatever decoder Android hands ffmpeg's
# *_mediacodec wrapper: hardware for most codecs, but on a device without hardware AV1 it is
# Android's own software AV1 decoder (c2.android.av1).
#
# usage: fish suite.fish [-t SECONDS] [-s N] [-y] DIR_OR_FILE...   (default: first 10 s of each file)
#   -s N starts at file number N (to carry on after an interruption; earlier files are skipped).
#   A directory is searched (with subfolders) for every file except manifests and checksums.
#   Get the clips with tools/bench/getclips.fish. -y skips the start prompt.
# Disk: writes nothing. Decoded frames are discarded and ffmpeg's output is parsed from memory.
# CPU: timings are only meaningful with the device otherwise idle (see the preflight notes).

argparse h/help 't/seconds=' 's/start=' y/yes -- $argv; or exit 2
if set -q _flag_help; or test (count $argv) -lt 1
    echo "usage: fish suite.fish [-t SECONDS] [-s N] [-y] DIR_OR_FILE..."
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
set -g failures
set -g start 1
set -q _flag_start; and set start $_flag_start
set -g wakelock 0
# stderr lines that are not errors: timestamp warnings, and dav1d's notice on 32-bit ARM that it
# lowers ffmpeg's frame-size limit (logged at error level, harmless).
set -g noise 'monotonically|^\s*$|Frame size limit reduced'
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

# MemAvailable in MiB (what the kernel could still hand out without killing something).
function mem_free
    set -l kb (string match -r -g 'MemAvailable:\s+(\d+)' (cat /proc/meminfo 2>/dev/null))
    test -n "$kb"; and math "floor($kb / 1024)"; or echo "?"
end

# time_decode ARGS... : runs one decode, prints a live progress line on stderr, and prints
# "fps" (or "FAIL: reason") on stdout. Nothing is written to disk: ffmpeg's -progress output
# is read from the pipe as it arrives. A watchdog (timeout) turns a hang into a FAIL, and a
# kill or crash (e.g. out of memory) becomes a FAIL naming the signal, so the suite carries on.
function time_decode
    set -l limit (math "$secs * 40 + 60")
    # A hardware decoder that does not support the stream (e.g. 10-bit H.264) can wait forever for
    # its first frame, so hardware runs get a short limit: a healthy one needs a few seconds.
    string match -q '*_mediacodec' -- $argv; and set limit (math "max(30, $secs * 3)")
    set -l args -hide_banner -nostdin -loglevel error -nostats -progress pipe:2 $argv
    set_color brblack >&2; echo "    ffmpeg $args   (watchdog $limit s, free RAM "(mem_free)" MiB)" >&2; set_color normal >&2
    set -l frame 0
    set -l vtime 0
    set -l errs
    set -l t0 (date +%s.%N)
    timeout -k 5 $limit ffmpeg $args 2>&1 >/dev/null | while read -l line
        switch $line
            case 'frame=*'
                set frame (string sub -s 7 -- $line)
            case 'out_time=*'
                set vtime (string sub -s 10 -- $line)
            case 'speed=*'
                printf '\r    frame %-6s video time %-16s' $frame $vtime >&2
            case 'fps=*' 'stream_*' 'bitrate=*' 'total_size=*' 'out_time_*' 'dup_frames=*' 'drop_frames=*' 'progress=*'
                # other progress keys: ignored
            case '*'
                test -n "$line"; and not string match -qr $noise -- $line; and set -a errs $line
        end
    end
    set -l code $pipestatus[1]
    set -l rt (math (date +%s.%N) - $t0)
    printf '\r%60s\r' '' >&2
    switch $code
        case 124
            echo "FAIL: HUNG (watchdog $limit s) at frame $frame"
            return
        case 137
            # timeout -k exits 137 when the watchdog had to follow TERM with KILL (a hung ffmpeg
            # ignores TERM), so a 137 at the limit is a hang; earlier it is a real kill (memory).
            if test (math "floor($rt)") -ge $limit
                echo "FAIL: HUNG (watchdog $limit s, needed KILL) at frame $frame"
            else
                echo "FAIL: KILLED (signal 9 after "(math -s0 $rt)" s, probably out of memory) at frame $frame; free RAM "(mem_free)" MiB"
            end
            return
        case 134 139 132 135
            echo "FAIL: CRASHED (signal "(math $code - 128)") at frame $frame"
            return
    end
    if test $code -ne 0; or test "$frame" = 0
        echo "FAIL: "(string sub -l 60 -- "$errs[-1]")" (exit $code)"
        return
    end
    math -s1 "$frame / max($rt, 0.001)"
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
    test $n -lt $start; and continue
    set -l name (path basename -- $f)
    banner "[$n/"(count $files)"] $name   (free RAM "(mem_free)" MiB)"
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
            echo "  MediaCodec ($hwdec):"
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
        set -l errs (ffmpeg $args 2>&1 | string match -v -r $noise)
        if test $pipestatus[1] -ne 0; or test (count $errs) -gt 0
            set audio "FAIL: "(string sub -l 60 -- "$errs[1]")
        else
            set audio "ok x$naudio"
        end
        echo "    -> $audio"
    end
    string match -q 'FAIL*' -- $hw; and set -a failures "$name  MediaCodec: $hw"
    string match -q 'FAIL*' -- $sw; and set -a failures "$name  software: $sw"
    string match -q 'FAIL*' -- $audio; and set -a failures "$name  audio: $audio"
    set -l row (printf '%-34s %-40s %-18s %-18s %s' (string sub -l 34 -- $name) (string sub -l 40 -- $desc) (string sub -l 18 -- $hw) (string sub -l 18 -- $sw) $audio)
    set -a results $row
    set_color green; echo "result [$n]: $row"; set_color normal   # kept in the scrollback if the shell dies later
    sleep 3   # let the device cool between files
end

banner "Summary (decode only, first $secs s of each file)"
printf '%-34s %-40s %-18s %-18s %s\n' file video "MediaCodec fps" "software fps" audio
printf '%s\n' $results
if test (count $failures) -gt 0
    echo
    echo "Failures (full reasons):"
    printf '  %s\n' $failures
end
echo
echo "Paste this summary into the chat."
release_wakelock
