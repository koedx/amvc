#!/usr/bin/env fish
# getclips.fish — download amvc's test clips into <repo>/testclips, with a storage preflight.
#
# usage: fish getclips.fish [-y] [ID_PREFIX...]   e.g. D0 D10 E  (default: every clip)
#        fish getclips.fish --remove              delete the downloaded clips
#   Any prefix starting with E selects the whole edge-case set (one tar). -y answers prompts yes.
#
# Storage: D clips download as NAME.part (resumable after an interruption) and are renamed when
# complete. The E clips are unpacked straight from the download stream, so the tar never sits on
# disk. Peak use is the size of what is selected (about 270 MB for everything) plus a 64 MiB
# margin. The preflight checks free space before downloading anything and stops if it is short.
# Network: the repo is private, so downloads use your gh login (pkg install gh; gh auth login).

argparse h/help y/yes remove -- $argv; or exit 2
if set -q _flag_help
    echo "usage: fish getclips.fish [-y] [ID_PREFIX...] | --remove"
    exit 0
end

set -g repo koedx/amvc
set -g root (path dirname (path dirname (path dirname (path resolve (status filename)))))
set -g dir $root/testclips
set -g edge_dir $dir/amvc-testclips-edge
set -g margin (math "64 * 1048576")

function banner
    set_color --bold cyan
    echo
    echo "=== $argv ==="
    set_color normal
end

function mib --argument-names bytes
    math -s1 "$bytes / 1048576"
end

# ask QUESTION : red question on its own line, short prompt; returns 0 for yes. Default no.
function ask
    if set -q _flag_yes
        return 0
    end
    set_color red
    echo $argv
    set_color normal
    read -P "[y/N] " answer
    string match -qi 'y*' -- $answer
end

function free_bytes --argument-names path
    set -l fields (string split -n ' ' -- (df -Pk $path | tail -n 1))
    math "$fields[4] * 1024"
end

for tool in gh curl tar sha256sum df stat
    if not command -q $tool
        echo "missing $tool — install with: pkg install gh curl tar coreutils"
        exit 1
    end
end

if set -q _flag_remove
    banner "Removing downloaded clips"
    if not test -d $dir
        echo "nothing to remove: $dir does not exist"
        exit 0
    end
    echo "$dir holds "(du -sh $dir | string split \t)[1]
    if ask "Delete $dir and everything in it?"
        rm -rfv -- $dir
    end
    exit 0
end

banner "Preflight"
echo "repo:        $root"
echo "destination: $dir"
if not gh auth status >/dev/null 2>&1
    echo "gh is not logged in; starting gh auth login"
    gh auth login; or exit 1
end
mkdir -pv $dir; or exit 1

# An earlier version of the download script used ~/amvc-testclips.
if test -d ~/amvc-testclips
    echo "old clip folder found: ~/amvc-testclips ("(du -sh ~/amvc-testclips | string split \t)[1]")"
    if ask "Delete the old ~/amvc-testclips folder to free its space?"
        rm -rfv -- ~/amvc-testclips
    end
end

echo "listing release assets"
set -l rows (gh api repos/$repo/releases/tags/testclips --jq '.assets[] | "\(.id)\t\(.size)\t\(.name)"'); or exit 1
set -l want_edge (test (count $argv) -eq 0; and echo y)
for p in $argv
    string match -qi 'e*' -- $p; and set want_edge y
end

set -l todo        # rows still to download
set -l need 0      # bytes still to download
set -l total 0     # bytes of everything selected
for r in $rows
    set -l f (string split \t -- $r)
    set -l name $f[3]
    set -l size $f[2]
    set -l want
    if test $name = amvc-testclips-edge.tar
        set want $want_edge
    else if string match -q -r '^(SHA256SUMS|testclips\.(md|json))$' -- $name
        set want y
    else if test (count $argv) -eq 0
        string match -q 'files.txt' -- $name; or set want y
    else
        for p in $argv
            string match -q -- "$p*" $name; and set want y
        end
    end
    test -n "$want"; or continue
    set total (math $total + $size)
    if test $name = amvc-testclips-edge.tar
        if test -f $edge_dir/SHA256SUMS; and begin; pushd $edge_dir; sha256sum --quiet -c SHA256SUMS >/dev/null 2>&1; set -l ok $status; popd; test $ok -eq 0; end
            echo "edge clips already unpacked and verified, skipping"
            continue
        end
        set need (math $need + $size)
    else if test -f $dir/$name; and test (stat -c %s $dir/$name) -eq $size
        continue
    else if test -f $dir/$name.part
        set need (math $need + $size - (stat -c %s $dir/$name.part))
    else
        set need (math $need + $size)
    end
    set -a todo $r
end

set -l free (free_bytes $dir)
echo "selected:    "(mib $total)" MiB"
echo "to download: "(mib $need)" MiB in "(count $todo)" files (+ "(mib $margin)" MiB margin)"
echo "free space:  "(mib $free)" MiB on the destination"
if test $need -ge 1073741824
    set_color yellow
    echo "This needs "(math -s1 "$need / 1073741824")" GiB of free space."
    set_color normal
end
if test (math $need + $margin) -gt $free
    set_color red
    echo "Not enough free space: need "(mib (math $need + $margin))" MiB, have "(mib $free)" MiB."
    echo "Free some space, or select fewer clips (for example: fish getclips.fish D02 D06 D10 D11)."
    set_color normal
    exit 1
end
if test (count $todo) -eq 0
    echo "everything selected is already here"
end

set -l token (gh auth token)
set -l n 0
for r in $todo
    set -l f (string split \t -- $r)
    set -l name $f[3]
    set n (math $n + 1)
    banner "[$n/"(count $todo)"] $name ("(math -s1 "$f[2] / 1000000")" MB)"
    set -l url https://api.github.com/repos/$repo/releases/assets/$f[1]
    if test $name = amvc-testclips-edge.tar
        # Unpack while downloading: no copy of the tar on disk.
        echo "streaming into $dir (unpacked on the fly)"
        curl -fL -H "Authorization: Bearer $token" -H "Accept: application/octet-stream" $url | tar -x -C $dir
        set -l ps $pipestatus
        if test $ps[1] -ne 0; or test $ps[2] -ne 0
            set -e token
            echo "download or unpack failed; run the script again to retry"
            exit 1
        end
        ls -1 $edge_dir | string replace -r '^' '  unpacked: '
    else
        # -C - resumes a partial download; the meter shows %, speed and time left.
        curl -fL -C - -H "Authorization: Bearer $token" -H "Accept: application/octet-stream" -o $dir/$name.part $url
        if test $status -ne 0
            set -e token
            echo "download failed; the partial file is kept, run the script again to resume"
            exit 1
        end
        mv -v -- $dir/$name.part $dir/$name
    end
end
set -e token

banner "Verifying checksums"
set -l bad
pushd $dir
for line in (sha256sum -c --ignore-missing SHA256SUMS 2>&1)
    echo "  $line"
    set -l m (string match -r -g '^(.*): FAILED' -- $line)
    test -n "$m"; and set -a bad $dir/$m
end
popd
if test -d $edge_dir
    pushd $edge_dir
    for line in (sha256sum -c SHA256SUMS 2>&1)
        echo "  edge/$line"
        set -l m (string match -r -g '^(.*): FAILED' -- $line)
        test -n "$m"; and set -a bad $edge_dir/$m
    end
    popd
end
if test (count $bad) -gt 0
    set_color red
    echo "checksum failures; deleting the bad files so the next run downloads them again"
    set_color normal
    rm -fv -- $bad
    exit 1
end

banner "Done"
echo "clips:      "(du -sh $dir | string split \t)[1]" in $dir"
echo "free space: "(mib (free_bytes $dir))" MiB"
echo "next:       fish $root/tools/bench/suite.fish $dir"
echo "remove with: fish $root/tools/bench/getclips.fish --remove"
