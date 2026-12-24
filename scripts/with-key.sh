#!/usr/bin/env bash
# Copy a signed APK and add the key for encrypted releases to the copy.
#
#   scripts/with-key.sh KEY APP.apk COPY.apk APKSIGNER-OPTION...
#
# KEY is a file of 32 random bytes: openssl rand 32 >update.key
#
# Install the copy by hand once, over the app if it is there already. The app
# keeps the key for later versions. Never publish the copy, because anyone who
# has it can read every encrypted release.
#
# Sign the copy with the key of the APK. The options are those of `apksigner
# sign`, for example --ks release.p12 --ks-pass env:PASSWORD. Without any, the
# copy is left unsigned, so that you can sign it another way.
set -euo pipefail
(($# > 2)) && [[ $1 != -* && $2 != -* && $3 != -* ]] || {
    sed -n '2,/^set/s/^# \{0,1\}//p' "$0" >&2
    exit 2
}
key=$1 apk=$2 copy=$3
shift 3
fail() {
    echo "with-key.sh: $1" >&2
    exit 1
}
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
[[ -x $tools/apksigner && -x $tools/zipalign ]] || fail "Install the Android build tools or set ANDROID_HOME"
[[ -f $key && $(wc -c <"$key") -eq 32 ]] || fail "$key is not a file of 32 bytes"
[[ -f $apk ]] || fail "No such file: $apk"

umask 077
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/assets"
cp "$key" "$work/assets/update.key"
cp "$apk" "$work/copy.apk"
(cd "$work" && zip -q -0 -X copy.apk assets/update.key)
"$tools/zipalign" -f -P 16 4 "$work/copy.apk" "$copy"
if (($#)); then "$tools/apksigner" sign --v4-signing-enabled false "$@" "$copy"; fi
