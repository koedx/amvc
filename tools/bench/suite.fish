#!/usr/bin/env fish
# suite.fish — which test clips can this device decode, and how fast?
#
# For each file: probes the first video stream, then times ffmpeg decoding (decode only, no
# scaling or encoding) with the hardware MediaCodec decoder, if ffmpeg has one for the codec,
# and with ffmpeg's software decoder on all cores. Then checks that every audio stream decodes.
# The summary gives fps and x realtime per path, or FAIL with the error.
#
# usage: fish suite.fish [-t SECONDS] DIR_OR_FILE...   (default: first 10 s of each file)
#   A directory is searched (with subfolders) for every file except the manifests.
#   Get the clips from the "testclips" pre-release (see tools/testclips/).
# Logs go to a private folder under $TMPDIR, deleted at the end.

argparse h/help 't/seconds=' -- $argv; or exit 2
if set -q _flag_help; or test (count $argv) -lt 1
    echo "usage: fish suite.fish [-t SECONDS] DIR_OR_FILE..."
    exit 2
end

set -g secs 10
set -q _flag_seconds; and set secs $_flag_seconds
if not string match -qr '^[0-9]+$' -- $secs
    echo "seconds must be a whole number: $secs"
    exit 2
end
for tool in ffmpeg ffprobe mktemp
    if not command -q $tool
        echo "missing $tool — install with: pkg install ffmpeg coreutils"
        exit 1
    end
end

set -l tmpbase /tmp
set -q TMPDIR; and set tmpbase $TMPDIR
set -g workdir (mktemp -d "$tmpbase/amvc-suite.XXXXXX"); or exit 1
set -g results
set -g decoders (ffmpeg -hide_banner -decoders 2>/dev/null | string match -r -g '^ \S+ (\S+_mediacodec) ')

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

# The MediaCodec decoder ffmpeg offers for an ffprobe codec name, if any.
function hw_decoder --argument-names codec
    set -l name {$codec}_mediacodec
    switch $codec
        case mpeg2video
            set name mpeg2_mediacodec
    end
    contains -- $name $decoders; and echo $name
end

# time_decode LOG ARGS... : runs one decode and prints "fps" or "FAIL: reason".
function time_decode --argument-names log
    set -l args -hide_banner -nostdin -benchmark $argv[2..-1]
    set_color brblack >&2; echo "    ffmpeg $args" >&2; set_color normal >&2
    ffmpeg $args 2>$log
    set -l status_code $status
    set -l lines (tr '\r' '\n' < $log)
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
    rm -rfv -- $workdir
    exit 1
end
banner "Testing "(count $files)" files, first $secs s of each"
echo "hardware decoders in ffmpeg: "(string join ' ' -- $decoders; or echo none)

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
            set hw (time_decode $workdir/hw.log -t $secs -c:v $hwdec -i $f -map 0:v:0 -an -sn -dn -f null -)
        else
            set hw "none"
        end
        echo "    -> $hw"
        echo "  software (all cores):"
        set sw (time_decode $workdir/sw.log -t $secs -threads 0 -i $f -map 0:v:0 -an -sn -dn -f null -)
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
    rm -f -- $workdir/hw.log $workdir/sw.log $workdir/a.log
    set -a results (printf '%-34s %-40s %-18s %-18s %s' (string sub -l 34 -- $name) (string sub -l 40 -- $desc) (string sub -l 18 -- $hw) (string sub -l 18 -- $sw) $audio)
    sleep 3   # let the device cool between files
end

banner "Summary (decode only, first $secs s of each file)"
printf '%-34s %-40s %-18s %-18s %s\n' file video "hardware fps" "software fps" audio
printf '%s\n' $results
echo
echo "Paste this summary into the chat."

banner "Cleaning up"
rm -rfv -- $workdir
