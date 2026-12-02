#!/usr/bin/env fish
# getclips.fish — get amvc's test clips into <project>/testclips (beside the repo/ clone). Offline first.
#
# usage: fish getclips.fish [-y] [--update] [ID_PREFIX...]   e.g. D0 D10 E  (default: every clip)
#        fish getclips.fish --remove                         delete the downloaded clips
#   Any prefix starting with E selects the whole edge-case set (it ships as one tar).
#   -y answers prompts yes. --update also replaces clips you have when the release has a newer build.
#
# Offline: the script first checks the clips already on disk against the local manifest
# (testclips.json sizes, SHA256SUMS checksums). If everything selected is there and intact it
# stops, without touching the network. It goes online only to fetch missing or damaged clips, or
# with --update.
# Storage: downloads go to NAME.part (resumable) and are renamed when complete; the E tar is
# unpacked while downloading, so it never sits on disk. Free space is checked before downloading.
# Network: the repo is private, so downloads use your gh login (pkg install gh; gh auth login).

argparse h/help y/yes remove update -- $argv; or exit 2
if set -q _flag_help
    echo "usage: fish getclips.fish [-y] [--update] [ID_PREFIX...] | --remove"
    exit 0
end

set -g repo koedx/amvc
set -g root (path dirname (path dirname (path dirname (path resolve (status filename)))))
# Test data is not part of the clone: beside it in the project folder (<project>/repo + <project>/testclips),
# or inside the clone's own folder when the clone is not named "repo" (the old layout).
if test (path basename $root) = repo
    set -g dir (path dirname $root)/testclips
else
    set -g dir $root/testclips
end
set -g edge_dir $dir/amvc-testclips-edge
set -g edge_tar amvc-testclips-edge.tar
set -g margin (math "64 * 1048576")
set -g prefixes $argv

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

# selected TIER FILE : is this clip selected by the prefixes on the command line?
function selected --argument-names tier file
    test (count $prefixes) -eq 0; and return 0
    for p in $prefixes
        if test $tier = E; and string match -qi 'e*' -- $p
            return 0
        end
        string match -q -- "$p*" $file; and return 0
    end
    return 1
end

# local_entries : "tier<TAB>bytes<TAB>file" for every clip in the local testclips.json.
function local_entries
    test -f $dir/testclips.json; or return 1
    set -l file
    set -l tier
    for line in (cat $dir/testclips.json)
        set -l v (string match -r -g '^\s*"file": "(.*)",$' -- $line); and set file $v; and continue
        set -l v (string match -r -g '^\s*"tier": "(.*)",$' -- $line); and set tier $v; and continue
        set -l v (string match -r -g '^\s*"bytes": (\d+),?$' -- $line)
        and printf '%s\t%s\t%s\n' $tier $v $file
    end
end

function clip_path --argument-names tier file
    if test $tier = E
        echo $edge_dir/$file
    else
        echo $dir/$file
    end
end

function file_size --argument-names path
    stat -c %s -- $path 2>/dev/null; or echo -1
end

# Release asset download to stdout or to a file (curl's meter shows %, speed and time left).
function fetch_asset --argument-names id out
    set -l args -fL -H "Authorization: Bearer $token" -H "Accept: application/octet-stream"
    if test -n "$out"
        curl $args -C - -o $out https://api.github.com/repos/$repo/releases/assets/$id
    else
        curl $args -s https://api.github.com/repos/$repo/releases/assets/$id
    end
end

for tool in sha256sum stat df
    if not command -q $tool
        echo "missing $tool — install with: pkg install coreutils"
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

banner "Checking the clips on disk (offline)"
echo "repo:        $root"
echo "destination: $dir"
mkdir -pv $dir; or exit 1
if test -d ~/amvc-testclips
    echo "old clip folder found: ~/amvc-testclips ("(du -sh ~/amvc-testclips | string split \t)[1]")"
    if ask "Delete the old ~/amvc-testclips folder to free its space?"
        rm -rfv -- ~/amvc-testclips
    end
end

set -g have_manifest 0
set -g missing     # "tier<TAB>bytes<TAB>file" of selected clips absent, short or damaged
set -l present 0
set -l entries (local_entries)
if test (count $entries) -gt 0
    set have_manifest 1
    for e in $entries
        set -l f (string split \t -- $e)
        selected $f[1] $f[3]; or continue
        set -l path (clip_path $f[1] $f[3])
        # Where a checksum file covers the clip, presence is enough here (the checksum pass
        # below catches damage); otherwise the size must match the manifest.
        set -l sums $dir/SHA256SUMS
        test $f[1] = E; and set sums $edge_dir/SHA256SUMS
        if test -f $path; and begin; test -f $sums; or test (file_size $path) = $f[2]; end
            set present (math $present + 1)
        else
            set -a missing $e
        end
    end
    echo "local manifest: "(count $entries)" clips listed; selected present $present, missing or incomplete "(count $missing)

    # Checksums of what is present: D clips against SHA256SUMS, E clips against the tar's own
    # SHA256SUMS (clip sets downloaded before it existed are checked by size only).
    set -l failed
    if test -f $dir/SHA256SUMS
        echo "verifying D clips (sha256sum)"
        pushd $dir
        for line in (sha256sum -c --ignore-missing SHA256SUMS 2>&1)
            echo "  $line"
            set -l m (string match -r -g '^(.*): FAILED' -- $line); and set -a failed $m
        end
        popd
    end
    if test -f $edge_dir/SHA256SUMS
        echo "verifying E clips (sha256sum)"
        pushd $edge_dir
        for line in (sha256sum -c --ignore-missing SHA256SUMS 2>&1)
            echo "  edge/$line"
            set -l m (string match -r -g '^(.*): FAILED' -- $line); and set -a failed $m
        end
        popd
    else if test -d $edge_dir
        echo "E clips: no checksum file in this older set; checked by size only"
    end
    for e in $entries
        set -l f (string split \t -- $e)
        if contains -- $f[3] $failed; and selected $f[1] $f[3]
            echo "damaged: $f[3]"
            contains -- $e $missing; or set -a missing $e
        end
    end
else
    echo "no local manifest (testclips.json): nothing downloaded yet"
end

if test $have_manifest = 1; and test (count $missing) -eq 0; and not set -q _flag_update
    banner "Done (no network used)"
    echo "every selected clip is on disk and intact: "(du -sh $dir | string split \t)[1]" in $dir"
    echo "next:  fish $root/tools/bench/suite.fish $dir"
    echo "newer release build, if any: fish $root/tools/bench/getclips.fish --update  (needs internet)"
    exit 0
end

banner "Going online"
if test (count $missing) -gt 0
    echo "needed for: "(count $missing)" missing or damaged clips"
else if set -q _flag_update
    echo "needed for: --update (checking the release for a newer build)"
else
    echo "needed for: first download"
end
for tool in gh curl tar
    if not command -q $tool
        echo "missing $tool — install with: pkg install gh curl tar"
        exit 1
    end
end
set -l rows (gh api repos/$repo/releases/tags/testclips --jq '.assets[] | "\(.id)\t\(.size)\t\(.name)"' 2>&1)
if test $status -ne 0
    set_color red
    echo "cannot reach the release: $rows[-1]"
    echo "Offline, or gh not logged in (gh auth login). The clips already here still work offline."
    set_color normal
    exit 1
end
set -g token (gh auth token)

# Release asset ids and sizes by name.
set -l names
set -l ids
set -l sizes
for r in $rows
    set -l f (string split \t -- $r)
    set -a ids $f[1]; set -a sizes $f[2]; set -a names $f[3]
end
set -l i (contains -i -- SHA256SUMS $names); or begin; echo "release has no SHA256SUMS"; set -e token; exit 1; end
set -l remote_sums (fetch_asset $ids[$i]); or begin; echo "could not read the release's SHA256SUMS (offline?). The clips already here still work offline."; set -e token; exit 1; end
set -l local_sums
test -f $dir/SHA256SUMS; and set local_sums (cat $dir/SHA256SUMS)
set -l newbuild 0
test $have_manifest = 1; and test "$remote_sums" != "$local_sums"; and set newbuild 1
if test $newbuild = 1
    echo "the release has a newer build than the clips on disk"
    if not set -q _flag_update
        echo "Fetching only the missing clips would mix two builds."
        if ask "Bring every clip you have up to date with the new build?"
            set _flag_update 1
        else
            set -e token
            exit 1
        end
    end
end

# What to download. With --update, every clip already on disk counts as selected too.
set -l todo    # indexes into names/ids/sizes
set -l need 0
set -l largest 0
for k in (seq (count $names))
    set -l name $names[$k]
    string match -q -r '^(SHA256SUMS|files\.txt|testclips\.(md|json))$' -- $name; and continue
    set -l rhash (string match -r -g "^([0-9a-f]{64})  "(string escape --style=regex -- $name)'$' -- $remote_sums)
    if test $name = $edge_tar
        set -l want 0
        selected E x; and set want 1
        set -q _flag_update; and test -d $edge_dir; and set want 1
        test $want = 1; or continue
        set -l lhash (string match -r -g "^([0-9a-f]{64})  "(string escape --style=regex -- $name)'$' -- $local_sums)
        set -l e_missing (string match -r '^E\t' -- $missing)
        if test -d $edge_dir; and test "$lhash" = "$rhash"; and test (count $e_missing) -eq 0
            continue
        end
    else
        set -l want 0
        selected D $name; and set want 1
        set -q _flag_update; and test -f $dir/$name; and set want 1
        test $want = 1; or continue
        if test (file_size $dir/$name) = $sizes[$k]
            set -l h (string split -f1 ' ' -- (sha256sum -- $dir/$name))
            test "$h" = "$rhash"; and continue
        end
    end
    set -a todo $k
    set -l old 0
    if test $name = $edge_tar
        test -d $edge_dir; and set old (du -sb $edge_dir | string split -f1 \t)
    else if test -f $dir/$name.part
        set old (file_size $dir/$name.part)
    else if test -f $dir/$name
        set old (file_size $dir/$name)
    end
    set need (math "$need + $sizes[$k] - $old")
    test $sizes[$k] -gt $largest; and set largest $sizes[$k]
end

# Each file is written in full before the old copy is replaced, so the peak is the net growth
# plus the largest single file.
set -l peak (math "max($need, 0) + $largest + $margin")
set -l free (free_bytes $dir)
echo "to download: "(count $todo)" files; net growth "(mib $need)" MiB; peak need "(mib $peak)" MiB with margin"
echo "free space:  "(mib $free)" MiB"
if test $peak -ge 1073741824
    set_color yellow
    echo "This needs "(math -s1 "$peak / 1073741824")" GiB of free space."
    set_color normal
end
if test $peak -gt $free
    set_color red
    echo "Not enough free space: need "(mib $peak)" MiB, have "(mib $free)" MiB."
    echo "Free some space, or select fewer clips (for example: fish getclips.fish D02 D06 D10 D11)."
    set_color normal
    set -e token
    exit 1
end

set -l n 0
for k in $todo
    set -l name $names[$k]
    set n (math $n + 1)
    banner "[$n/"(count $todo)"] $name ("(math -s1 "$sizes[$k] / 1000000")" MB)"
    if test $name = $edge_tar
        # Unpack while downloading into a fresh folder, then swap it in: no tar on disk, and the
        # old edge clips stay usable if the download fails.
        set -l stage $dir/.edge-new
        rm -rf -- $stage; mkdir -pv $stage
        fetch_asset $ids[$k] | tar -x -C $stage
        set -l ps $pipestatus
        if test $ps[1] -ne 0; or test $ps[2] -ne 0; or not test -d $stage/amvc-testclips-edge
            rm -rfv -- $stage
            set -e token
            echo "download or unpack failed; the previous edge clips are untouched. Run again to retry."
            exit 1
        end
        test -d $edge_dir; and rm -rfv -- $edge_dir
        mv -v -- $stage/amvc-testclips-edge $edge_dir; and rmdir -v -- $stage
    else
        if not fetch_asset $ids[$k] $dir/$name.part
            set -e token
            echo "download failed; the partial file is kept, run again to resume"
            exit 1
        end
        mv -v -- $dir/$name.part $dir/$name
    end
end

banner "Updating the manifest"
for name in testclips.json testclips.md
    set -l k (contains -i -- $name $names); or continue
    fetch_asset $ids[$k] $dir/$name.part; and mv -v -- $dir/$name.part $dir/$name
end
printf '%s\n' $remote_sums > $dir/SHA256SUMS; and echo "wrote $dir/SHA256SUMS"
set -e token

banner "Verifying checksums"
set -l bad 0
pushd $dir
for line in (sha256sum -c --ignore-missing SHA256SUMS 2>&1)
    echo "  $line"
    string match -q '*: FAILED*' -- $line; and set bad (math $bad + 1)
end
popd
if test -f $edge_dir/SHA256SUMS
    pushd $edge_dir
    for line in (sha256sum -c --ignore-missing SHA256SUMS 2>&1)
        echo "  edge/$line"
        string match -q '*: FAILED*' -- $line; and set bad (math $bad + 1)
    end
    popd
end
if test $bad -gt 0
    set_color red
    echo "$bad checksum failures; run the script again to fetch those files once more"
    set_color normal
    exit 1
end

banner "Done"
echo "clips:      "(du -sh $dir | string split \t)[1]" in $dir"
echo "free space: "(mib (free_bytes $dir))" MiB"
echo "from here everything runs offline:"
echo "  fish $root/tools/bench/suite.fish $dir"
echo "remove with: fish $root/tools/bench/getclips.fish --remove"
