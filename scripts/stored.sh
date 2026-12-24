#!/usr/bin/env bash
# Copy a signed APK without compression, for scripts/manifest.sh to make patches.
#
#   scripts/stored.sh APP.apk COPY.apk APKSIGNER-OPTION...
#
# Sign the copy with the key of the APK. The options are those of `apksigner
# sign`, for example --ks release.p12 --ks-pass env:PASSWORD. Without any, the
# copy is left unsigned, so that you can sign it another way.
#
# The copy differs from the APK only in how its files are stored. If there are
# native libraries, it also has android:extractNativeLibs="false", so Android
# loads them from the APK instead of unpacking them.
set -euo pipefail
(($# > 1)) && [[ $1 != -* && $2 != -* ]] || {
    sed -n '2,/^set/s/^# \{0,1\}//p' "$0" >&2
    exit 2
}
apk=$1 copy=$2
shift 2
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
[[ -x $tools/apksigner && -x $tools/zipalign ]] || {
    echo "stored.sh: Install the Android build tools or set ANDROID_HOME" >&2
    exit 1
}
"$(dirname "$0")/apk-patch.sh" store "$apk" "$copy"
if (($#)); then "$tools/apksigner" sign --v4-signing-enabled false "$@" "$copy"; fi
"$tools/zipalign" -c -P 16 4 "$copy" || {
    echo "stored.sh: $copy is not aligned to 16 KB pages" >&2
    exit 1
}
