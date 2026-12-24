#!/usr/bin/env bash
# Write the release manifest that installed apps check.
#
#   scripts/manifest.sh --notes NOTES.md --base-url URL --output update.json
#       [--previous OLD.apk]... [--stored COPY.apk]... [--key KEY] APK...
#
# Pass the signed APKs exactly as they will be published. URL is the folder they
# are downloaded from, such as
# https://github.com/OWNER/REPO/releases/download/v1.4.0
#
# Each --previous APK, as it was published, gets a patch that updates it to the
# new APK for the same ABIs. The patches are written next to the manifest, and
# their paths are printed. Attach them to the release too. This needs Rust, and
# for each patch about 20 times the unpacked size of the APK in memory.
#
# If the new APK compresses its native libraries, also pass the copy that
# scripts/stored.sh makes of it. Do not publish the copy.
#
# With --key, everything to download is encrypted with that file of 32 bytes.
# The encrypted APKs and patches are written next to the manifest, and their
# paths are printed. Attach only those to the release. This needs Rust. Apps get
# the key from a build that scripts/with-key.sh makes.
#
# NOTES.md may be the Markdown release notes. Headings and inline markup are
# removed, because apps show the notes as plain text.
set -euo pipefail

usage() {
    sed -n '2,/^$/s/^# \{0,1\}//p' "$0" >&2
    exit 2
}
fail() {
    echo "manifest.sh: $1" >&2
    exit 1
}

notes='' base='' output='' key='' apks=() previous=() stored=()
while (($#)); do
    case $1 in
        --notes | --base-url | --output | --previous | --stored | --key)
            (($# > 1)) || usage
            case $1 in
                --notes) notes=$2 ;;
                --base-url) base=${2%/} ;;
                --output) output=$2 ;;
                --previous) previous+=("$2") ;;
                --stored) stored+=("$2") ;;
                --key) key=$2 ;;
            esac
            shift 2
            ;;
        -*) usage ;;
        *)
            apks+=("$1")
            shift
            ;;
    esac
done
[[ -n $notes && -n $base && -n $output && ${#apks[@]} -gt 0 ]] || usage
[[ $base == https://* || $base == http://localhost:* ]] || fail "The base URL must use HTTPS"
[[ -f $notes ]] || fail "No such file: $notes"
[[ -z $key || (-f $key && $(wc -c <"$key") -eq 32) ]] || fail "$key is not a file of 32 bytes"

sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
[[ -x $tools/aapt2 && -x $tools/apksigner ]] || fail "Install the Android build tools or set ANDROID_HOME"

# Sets signer, package, code, name, minimum and abis.
identify() {
    local badging names
    [[ -f $1 ]] || fail "No such file: $1"
    names=$(unzip -Z1 "$1")
    [[ $'\n'$names$'\n' != *$'\nassets/update.key\n'* ]] ||
        fail "$1 contains the key for encrypted releases. Pass the APK without it"
    badging=$("$tools/aapt2" dump badging "$1")
    signer=$("$tools/apksigner" verify --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: //p' | sort)
    package=$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging")
    code=$(sed -n "s/^package: .*versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
    name=$(sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" <<<"$badging")
    minimum=$(sed -nE "s/^(minSdkVersion|sdkVersion):'([^']*)'.*/\2/p" <<<"$badging")
    minimum=${minimum:-1}
    [[ -n $signer && -n $package && -n $code && -n $name ]] || fail "Cannot identify $1"
    abis=$(sed -n "s/^native-code: //p" <<<"$badging" | tr -d "'")
    abis=${abis:-universal}
}
describe() { # file; prints its entry for the manifest
    jq -n --arg url "$base/$(basename "$1")" --arg sum "$(sha256sum "$1" | cut -c1-64)" \
        --argjson size "$(wc -c <"$1")" '{url: $url, size: $size, sha256: $sum}'
}
publish() { # file; sets file to what apps download instead, and entry to its description
    file=$1
    if [[ -n $key ]]; then
        file=$folder/$(basename "$1").enc
        "$tool" encrypt "$key" "${release[1]}" "$1" "$file"
    fi
    entry=$(describe "$file")
    [[ -z $key ]] || entry=$(jq '.encryption = "ANDAPK1"' <<<"$entry")
}
find_apk() { # ABIs; sets n to the number of the APK for them
    for n in "${!apks[@]}"; do [[ ${supports[n]} != "$1" ]] || return 0; done
    return 1
}

# For each APK, the ABIs it supports, what a patch produces and where patches start.
supports=() targets=() patches=()
for i in "${!apks[@]}"; do
    identify "${apks[i]}"
    ((i)) || release=("$package" "$code" "$name" "$minimum" "$signer")
    [[ "$package $code $name $minimum $signer" == "${release[*]}" ]] ||
        fail "${apks[i]} has another package, version, minimum SDK or signer than the first APK"
    for abi in $abis; do
        [[ " ${supports[*]-} " != *" $abi "* ]] || fail "Two APKs support $abi"
    done
    supports+=("$abis")
    targets+=("${apks[i]}")
    patches+=('{}')
done

tool=$(dirname "$0")/apk-patch.sh
folder=$(dirname "$output")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/jobs"
[[ -z $key ]] || "$tool" build
for copy in ${stored[@]+"${stored[@]}"}; do
    identify "$copy"
    [[ "$package $code $name $minimum $signer" == "${release[*]}" ]] ||
        fail "$copy has another package, version, minimum SDK or signer than the APKs"
    find_apk "$abis" || fail "$copy is for other ABIs than any APK"
    "$tool" same "${apks[n]}" "$copy"
    targets[n]=$copy
done

make_patch() { # old APK; prints the number of the new one, the old version and the patch
    local kind=contents patch
    identify "$1"
    [[ $package == "${release[0]}" && $signer == "${release[4]}" ]] ||
        fail "$1 has another package or signer than the APKs"
    ((code < release[1])) || fail "$1 is not older than the APKs"
    find_apk "$abis" || {
        echo "manifest.sh: No patch from $1, because no APK is for the same ABIs" >&2
        return
    }
    [[ ${targets[n]} != "${apks[n]}" ]] || kind=apk
    # Keep a patch that has to be encrypted first away from the files to publish.
    patch=$([[ -n $key ]] && echo "$work" || echo "$folder")/$(basename "${apks[n]}" .apk)-from-$code.patch
    "$tool" diff "$kind" "$1" "${targets[n]}" "$patch"
    if (($(wc -c <"$patch") >= $(wc -c <"${apks[n]}"))); then
        rm "$patch"
        echo "manifest.sh: No patch from $1, because it would be larger than ${apks[n]}" >&2
        [[ $kind == contents ]] ||
            echo "manifest.sh: If that compresses its native libraries, see scripts/stored.sh" >&2
        return
    fi
    printf '%s\t%s\t%s\n' "$n" "$code" "$patch"
}
if ((${#previous[@]})); then
    "$tool" build
    jobs=() failed=0
    for i in "${!previous[@]}"; do
        make_patch "${previous[i]}" >"$work/jobs/$i" &
        jobs+=($!)
    done
    for job in "${jobs[@]}"; do wait "$job" || failed=1; done
    ((!failed)) || fail "Not every patch could be made"
    while IFS=$'\t' read -r n code patch; do
        publish "$patch"
        patches[n]=$(jq --arg code "$code" --argjson patch "$entry" '.[$code] = $patch' <<<"${patches[n]}")
        echo "$file"
    done < <(cat "$work"/jobs/*)
fi

packages='{}'
for i in "${!apks[@]}"; do
    publish "${apks[i]}"
    if [[ -n $key ]]; then
        entry=$(jq --argjson apk "$(describe "${apks[i]}")" '.apk = ($apk | del(.url))' <<<"$entry")
        echo "$file"
    fi
    if [[ ${patches[i]} != '{}' ]]; then
        kind=contents
        [[ ${targets[i]} != "${apks[i]}" ]] || kind=apk
        entry=$(jq --arg base "$kind" --argjson target "$(describe "${targets[i]}")" --argjson from "${patches[i]}" \
            '.patches = {base: $base} + ($target | del(.url)) + {from: $from}' <<<"$entry")
    fi
    for abi in ${supports[i]}; do
        packages=$(jq --arg abi "$abi" --argjson entry "$entry" '.[$abi] = $entry' <<<"$packages")
    done
done

text=$(sed -E -e '/^#+ /d' -e 's/\*\*|`//g' -e 's/\[([^]]*)\]\([^)]*\)/\1/g' -e 's/^[*-] /• /' "$notes" |
    sed -e '/./,$!d')
jq -n --argjson code "${release[1]}" --arg name "${release[2]}" --argjson min "${release[3]}" --arg notes "$text" --argjson apks "$packages" \
    '{schema: 1, versionCode: $code, versionName: $name, minSdk: $min, notes: $notes, apks: $apks}' >"$output"
