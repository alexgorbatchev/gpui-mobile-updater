#!/usr/bin/env bash
# Write the release manifest that installed apps check.
#
#   scripts/manifest.sh --notes NOTES.md --base-url URL --output update.json APK...
#
# Pass the signed APKs exactly as they will be published. URL is the folder they
# are downloaded from, such as
# https://github.com/OWNER/REPO/releases/download/v1.4.0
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

notes='' base='' output='' apks=()
while (($#)); do
    case $1 in
        --notes | --base-url | --output)
            (($# > 1)) || usage
            case $1 in
                --notes) notes=$2 ;;
                --base-url) base=${2%/} ;;
                --output) output=$2 ;;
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

sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
[[ -x $tools/aapt2 && -x $tools/apksigner ]] || fail "Install the Android build tools or set ANDROID_HOME"

identity='' packages='{}' code='' name='' minimum=''
for apk in "${apks[@]}"; do
    [[ -f $apk ]] || fail "No such file: $apk"
    badging=$("$tools/aapt2" dump badging "$apk")
    signer=$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/.*certificate SHA-256 digest: //p' | sort)
    package=$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging")
    code=$(sed -n "s/^package: .*versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
    name=$(sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" <<<"$badging")
    minimum=$(sed -n "s/^\(minSdkVersion\|sdkVersion\):'\([^']*\)'.*/\2/p" <<<"$badging")
    [[ -n $signer && -n $package && -n $code && -n $name ]] || fail "Cannot identify $apk"
    current="$package $code $name ${minimum:=1} $signer"
    [[ -z $identity || $identity == "$current" ]] ||
        fail "$apk has another package, version, minimum SDK or signer than the first APK"
    identity=$current
    abis=$(sed -n "s/^native-code: //p" <<<"$badging" | tr -d "'")
    for abi in ${abis:-universal}; do
        jq -e --arg abi "$abi" 'has($abi) | not' <<<"$packages" >/dev/null || fail "Two APKs support $abi"
        packages=$(jq --arg abi "$abi" --arg url "$base/$(basename "$apk")" \
            --arg sum "$(sha256sum "$apk" | cut -c1-64)" --argjson size "$(wc -c <"$apk")" \
            '.[$abi] = {url: $url, size: $size, sha256: $sum}' <<<"$packages")
    done
done

text=$(sed -E -e '/^#+ /d' -e 's/\*\*|`//g' -e 's/\[([^]]*)\]\([^)]*\)/\1/g' -e 's/^[*-] /• /' "$notes" |
    sed -e '/./,$!d')
jq -n --argjson code "$code" --arg name "$name" --argjson min "$minimum" --arg notes "$text" --argjson apks "$packages" \
    '{schema: 1, versionCode: $code, versionName: $name, minSdk: $min, notes: $notes, apks: $apks}' >"$output"
