#!/usr/bin/env bash
# Drive real updates of a small test app on an emulator or a test phone. Covers
# the Java that depends on Android: verification, permission, confirmation and
# installation, of whole packages and of patches, encrypted or not. Set PORT if 8099 is taken.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/sdk.sh
serial=${1:?Give the serial number of an emulator or test phone}
port=${PORT:-8099}
package=io.github.alexgorbatchev.updater.probe
device=(adb -s "$serial")
"${device[@]}" get-state >/dev/null
if "${device[@]}" shell pm path "$package" | grep -q package:; then
    echo "$package is already installed on $serial" >&2
    exit 1
fi
mkdir -p .tmp
work=$(mktemp -d "$PWD/.tmp/device.XXXXXX")
server=''
finish() {
    status=$?
    trap - EXIT
    if ((status)); then "${device[@]}" logcat -d -s probe updater PackageInstaller | tail -30 >&2; fi
    [[ -z $server ]] || kill "$server" 2>/dev/null || true
    "${device[@]}" reverse --remove "tcp:$port" 2>/dev/null || true
    "${device[@]}" uninstall "$package" >/dev/null 2>&1 || true
    rm -rf "$work"
    exit "$status"
}
trap finish EXIT

mkdir "$work"/{classes,www}
javac --release 11 -Xlint:-options -classpath "$platform" -d "$work/classes" "$sources"/*.java tests/device/Probe.java 2>"$work/javac" ||
    { cat "$work/javac" >&2; exit 1; }
find "$work/classes" -name '*.class' -print0 |
    xargs -0 "$tools/d8" --release --min-api 26 --lib "$platform" --output "$work"
for key in ours theirs; do
    keytool -genkeypair -keystore "$work/$key" -storepass android -alias key -dname "CN=$key" \
        -keyalg EC -validity 2 2>/dev/null
done
sed "s/localhost:8099/localhost:$port/" tests/device/AndroidManifest.xml >"$work/quiet.xml"
sed '/UPDATE_PACKAGES_WITHOUT_USER_ACTION/d' "$work/quiet.xml" >"$work/asking.xml"
# Too large to sit in socket buffers while the app is away.
mkdir -p "$work/assets"
dd if=/dev/urandom of="$work/assets/padding.bin" bs=1048576 count=24 2>/dev/null
abi=$("${device[@]}" shell getprop ro.product.cpu.abi)
case $abi in
    arm64-v8a) target=aarch64-linux-android ;;
    x86_64) target=x86_64-linux-android ;;
    *) echo "No native library for $abi" >&2; exit 1 ;;
esac
signed() { # apk, key
    "$tools/apksigner" sign --v4-signing-enabled false --ks "$work/$2" --ks-pass pass:android "$1"
}
build() { # name, version, manifest, key, optional file to add
    "$tools/aapt2" link -I "$platform" --manifest "$work/$3.xml" --version-code "$2" --version-name "$2.0" -o "$work/$1.raw"
    (cd "$work" && zip -q -0 "$1.raw" classes.dex ${5:+"$5"})
    "$tools/zipalign" -f 4 "$work/$1.raw" "$work/www/$1.apk"
    signed "$work/www/$1.apk" "$4"
}
build_native() { # name, version, zip option for the library, manifest
    local folder=$work/native-$1
    mkdir -p "$folder/lib/$abi"
    PADDING=$work/assets/padding.bin VERSION=$2 rustc --edition 2024 --crate-type cdylib --crate-name probe \
        --target "$target" -O -C panic=abort -C linker=rust-lld -C linker-flavor=ld.lld \
        -C link-args='-z max-page-size=16384 -soname libprobe.so' \
        -o "$folder/lib/$abi/libprobe.so" tests/device/library.rs
    "$tools/aapt2" link -I "$platform" --manifest "$work/$4.xml" --version-code "$2" --version-name "$2.0" -o "$folder/app.raw"
    (cd "$work" && zip -q "$folder/app.raw" classes.dex)
    (cd "$folder" && zip -q "$3" -r app.raw lib)
    "$tools/zipalign" -f -P 16 4 "$folder/app.raw" "$work/www/$1.apk"
    signed "$work/www/$1.apk" ours
}
sed 's/<application /&android:extractNativeLibs="false" /' "$work/quiet.xml" >"$work/packed.xml"
build old 1 asking ours &
build next 2 quiet ours &
build last 3 quiet ours &
build foreign 2 quiet theirs &
build large 4 quiet ours assets/padding.bin &
# These compress their native library, as an app with android:extractNativeLibs="true" does.
build_native huge 5 -6 quiet &
build_native squeezed 6 -6 quiet &
build_native squeezed-again 7 -6 quiet &
# These do not, which is the default of the Android Gradle plugin.
build_native mapped 8 -0 packed &
build_native mapped-again 9 -0 packed &
build unlocked 10 quiet ours &
build locked 11 quiet ours &
build locked-again 12 quiet ours &
wait
echo '- Better' >"$work/notes"
describe() { # apk name, more options; writes its manifest next to the published files
    local name=$1
    shift
    mkdir -p "$work/made/$name"
    scripts/manifest.sh --notes "$work/notes" --base-url "http://localhost:$port" \
        --output "$work/made/$name/update.json" "$@" "$work/www/$name.apk" >"$work/made/$name/patches"
    jq -e '.minSdk == 26' "$work/made/$name/update.json" >/dev/null || { echo "Wrong minSdk in the manifest" >&2; return 1; }
}
publish() { # apk name, optional jq edit
    [[ -f $work/made/$1/patches ]] || describe "$1"
    jq "${2:-.}" "$work/made/$1/update.json" >"$work/www/update.json"
}
describe_patched() { # apk name, previous apk name, --stored if the patch gives an uncompressed copy
    local options=(--previous "$work/www/$2.apk")
    if [[ ${3:-} == --stored ]]; then
        scripts/stored.sh "$work/www/$1.apk" "$work/$1-copy.apk" --ks "$work/ours" --ks-pass pass:android
        options+=(--stored "$work/$1-copy.apk")
    fi
    describe "$1" "${options[@]}"
    mv "$work/made/$1/"*.patch "$work/www/"
}
openssl rand 32 >"$work/key"
openssl rand 32 >"$work/other-key"
describe_encrypted() { # apk name, more options
    local name=$1
    describe "$@" --key "$work/key"
    [[ -z $(find "$work/made/$name" -name '*.patch' -o -name '*.apk') ]] ||
        { echo "Something is left to publish without encryption" >&2; return 1; }
    mv "$work/made/$name/"*.enc "$work/www/"
}
scripts/apk-patch.sh build
for key in key other-key; do
    scripts/with-key.sh "$work/$key" "$work/www/unlocked.apk" "$work/with-$key.apk" \
        --ks "$work/ours" --ks-pass pass:android
done
if scripts/manifest.sh --notes "$work/notes" --base-url "http://localhost:$port" \
    --output "$work/leak.json" "$work/with-key.apk" 2>/dev/null; then
    echo "An APK with the key could be published" >&2
    exit 1
fi
pids=()
describe_encrypted locked & pids+=($!)
describe_encrypted locked-again --previous "$work/www/locked.apk" & pids+=($!)
describe_patched last next & pids+=($!)
describe_patched squeezed huge --stored & pids+=($!)
describe_patched squeezed-again squeezed --stored & pids+=($!)
describe_patched mapped squeezed-again & pids+=($!)
describe_patched mapped-again mapped & pids+=($!)
for pid in "${pids[@]}"; do wait "$pid"; done

# `python3 -m http.server` looks up its own host name before it listens, which takes 35 seconds on some Macs.
python3 -I - "$port" "$work/www" >/dev/null 2>"$work/requests" <<'PYTHON' &
import functools, http.server, os, socketserver, sys, time

class Handler(http.server.SimpleHTTPRequestHandler):
    def copyfile(self, source, out):
        # The file "pace" next to the served folder spreads each package or patch over that many seconds.
        try:
            pace = float(open(os.path.join(self.directory, "../pace")).read())
        except FileNotFoundError:
            pace = 0
        if not pace or not self.path.endswith((".apk", ".patch")):
            return super().copyfile(source, out)
        pieces = 100
        size = os.fstat(source.fileno()).st_size // pieces + 1
        while piece := source.read(size):
            out.write(piece)
            out.flush()
            time.sleep(pace / pieces)
        self.log_message("SENT %s", self.path)

class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

handler = functools.partial(Handler, directory=sys.argv[2])
Server(("127.0.0.1", int(sys.argv[1])), handler).serve_forever()
PYTHON
server=$!
for _ in {1..100}; do
    if (: <"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then break; fi
    kill -0 "$server" 2>/dev/null || { cat "$work/requests" >&2; exit 1; }
    sleep 0.1
done
"${device[@]}" reverse "tcp:$port" "tcp:$port" >/dev/null

step() { echo "== $1"; "${device[@]}" logcat -c; }
see() { # pattern
    for _ in {1..100}; do
        if "${device[@]}" logcat -d -v raw -s probe | grep -Eq "$1"; then return; fi
        sleep 0.1
    done
    echo "Never saw $1" >&2
    return 1
}
order() { "${device[@]}" shell am start -n "$package/.Probe" --es do "$1" >/dev/null; }
open() { # extra arguments for the launch
    "${device[@]}" shell am force-stop "$package"
    "${device[@]}" logcat -c
    "${device[@]}" shell am start -W -n "$package/.Probe" "$@" >/dev/null
}
look() { # open the app and have it check
    open
    see RUNNING
    "${device[@]}" logcat -c
    order check
}
requests() { grep -c 'GET /update.json' "$work/requests" || true; }
expect() { # number of checks so far
    sleep 1
    if (($(requests) != $1)); then
        echo "Expected $1 checks, saw $(requests)" >&2
        return 1
    fi
}
fetched() { # file, how often
    local times
    times=$(grep -c "GET /$1 " "$work/requests" || true)
    if ((times != $2)); then
        echo "Expected $2 downloads of $1, saw $times" >&2
        return 1
    fi
}
press() { # text of the control on an Android screen
    local at
    for _ in {1..10}; do
        "${device[@]}" shell uiautomator dump /data/local/tmp/window.xml >/dev/null 2>&1 || true
        at=$("${device[@]}" shell cat /data/local/tmp/window.xml | tr '>' '\n' |
            sed -nE "s/.* text=\"($1)\".* bounds=\"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]\".*/\2 \3 \4 \5/p" | head -1)
        if [[ -n $at ]]; then
            read -r a b c d <<<"$at"
            "${device[@]}" shell input tap $(((a + c) / 2)) $(((b + d) / 2))
            return
        fi
    done
    echo "No control named $1" >&2
    return 1
}
installed() {
    for _ in {1..100}; do
        if "${device[@]}" shell dumpsys package "$package" | grep -q "versionCode=$1 "; then return; fi
        sleep 0.1
    done
    echo "Version $1 was not installed" >&2
    return 1
}

"${device[@]}" install "$work/www/old.apk" >/dev/null

step "No checks unless the app asks"
publish old
open
see 'RUNNING 1 since 1'
expect 0

step "Up to date and unreachable are reported"
look
see CURRENT
expect 1
rm "$work/www/update.json"
look
see UNREACHABLE
expect 2
if "${device[@]}" logcat -d -v raw -s probe | grep -q AVAILABLE; then exit 1; fi

step "A weekly schedule checks once and remembers the offer"
"${device[@]}" shell pm clear "$package" >/dev/null
publish next
for _ in 1 2; do
    open --el every 604800000
    see AVAILABLE
    expect 3
done

step "Permission refused, then granted on the settings screen"
publish foreign
look
see AVAILABLE
order install
see PERMISSION
order install
sleep 1
"${device[@]}" shell input keyevent BACK
order install
press 'Allow from this source'
"${device[@]}" logcat -c
"${device[@]}" shell input keyevent BACK

# Android may restart an app when its permission changes, so the update
# continues either by itself or from the button.
if ! see 'FAILED REJECTED' 2>/dev/null; then
    order install
fi
see 'FAILED REJECTED'
echo "Another signer is rejected"

step "A package that does not match its checksum"
publish next '.apks.universal.sha256 = ("0" * 64)'
look
see AVAILABLE
order install
see 'FAILED DAMAGED'

step "Declining the confirmation, then accepting it"
publish next
look
see AVAILABLE
order install
see CONFIRMING
press 'Cancel|CANCEL'
see 'AVAILABLE NONE'
"${device[@]}" logcat -c
order install
see CONFIRMING
press 'Update|UPDATE'
installed 2

step "An update without a confirmation, keeping saved data, through a patch"
publish last
open
see 'RUNNING 2 since 1'
look
see AVAILABLE
order install
if (($("${device[@]}" shell getprop ro.build.version.sdk) < 31)); then press 'Update|UPDATE|Install|INSTALL'; fi
installed 3
fetched last-from-2.patch 1
fetched last.apk 0
open
see 'RUNNING 3 since 1'

leave() { # apk to update to; starts its download and goes to the home screen
    publish "$1"
    look
    see AVAILABLE
    order install
    see DOWNLOADING
    "${device[@]}" shell input keyevent HOME
}
sent() { # file
    for _ in {1..200}; do
        if grep -q "SENT /$1" "$work/requests"; then return; fi
        sleep 0.1
    done
    echo "The download stopped while the app was away" >&2
    return 1
}
back() { # version; returns to the app, which installs what arrived meanwhile
    "${device[@]}" logcat -c
    "${device[@]}" shell am start -n "$package/.Probe" >/dev/null
    arrive "$1"
}
arrive() { # version
    # Android asks after all when silent updates follow each other too quickly.
    for _ in {1..100}; do
        if "${device[@]}" shell dumpsys package "$package" | grep -q "versionCode=$1 "; then return; fi
        if "${device[@]}" logcat -d -v raw -s probe | grep -q CONFIRMING; then
            press 'Update|UPDATE'
            break
        fi
        sleep 0.1
    done
    installed "$1"
}
echo 8 >"$work/pace"

frozen() { # file; waits for its download while the app is frozen
    if (($("${device[@]}" shell getprop ro.build.version.sdk) >= 34)); then
        "${device[@]}" shell am freeze --sticky "$package"
        sent "$1"
        "${device[@]}" shell am unfreeze --sticky "$package"
    else
        sent "$1"
    fi
}

step "A download continues while Android has frozen the app"
leave large
for _ in {1..30}; do
    notices=$("${device[@]}" shell dumpsys notification --noredact | grep -cE 'NotificationRecord.*pkg=com\.(google\.)?android\.providers\.downloads' || true)
    if ((notices)); then break; fi
    sleep 0.1
done
((notices)) || { echo "Android shows no download notification" >&2; exit 1; }
frozen large.apk
back 4

step "A download continues after Android ended the app"
leave huge
sleep 1
"${device[@]}" shell am kill "$package"
if "${device[@]}" shell pidof "$package" >/dev/null; then
    echo "The app is still running" >&2
    exit 1
fi
sent huge.apk
back 5
fetched huge.apk 1

runs() { # version, file that has to be the installed package
    local path
    open
    see "RUNNING $1 since 1"
    see "LIBRARY $1"
    path=$("${device[@]}" shell pm path "$package" | sed 's/^package://')
    if [[ $("${device[@]}" shell sha256sum "$path" | cut -c1-64) != "$(sha256sum "$2" | cut -c1-64)" ]]; then
        echo "The installed package is not $2" >&2
        return 1
    fi
}
runs 5 "$work/www/huge.apk"

step "A patch arrives while Android has frozen the app"
leave squeezed
frozen squeezed-from-5.patch
back 6
fetched squeezed.apk 0
runs 6 "$work/squeezed-copy.apk"
rm "$work/pace"

step "A patch applies to a package that a patch made"
publish squeezed-again
look
see AVAILABLE
order install
arrive 7
fetched squeezed-again-from-6.patch 1
fetched squeezed-again.apk 0
runs 7 "$work/squeezed-again-copy.apk"

step "The whole package replaces a patch that does not apply"
# This patch is for the published package, and the last step installed its copy.
publish mapped
look
see AVAILABLE
order install
arrive 8
fetched mapped-from-7.patch 1
fetched mapped.apk 1
runs 8 "$work/www/mapped.apk"

step "A patch for an app that does not compress its library"
publish mapped-again
look
see AVAILABLE
order install
arrive 9
fetched mapped-again-from-8.patch 1
fetched mapped-again.apk 0
runs 9 "$work/www/mapped-again.apk"

refuse() { # expects the offered update to end without installing
    look
    see AVAILABLE
    order install
    see 'FAILED INCOMPATIBLE'
}
step "An encrypted package without a key"
publish locked
refuse
fetched locked.apk.enc 0
installed 9

step "An encrypted package with the wrong key"
"${device[@]}" install -r "$work/with-other-key.apk" >/dev/null
refuse
fetched locked.apk.enc 1
installed 10

step "An encrypted package with the key from a build installed by hand"
"${device[@]}" install -r "$work/with-key.apk" >/dev/null
look
see AVAILABLE
order install
arrive 11
fetched locked.apk.enc 2
open
see 'RUNNING 11 since 1'

step "An encrypted patch, with the key that an earlier version kept"
publish locked-again
look
see AVAILABLE
order install
arrive 12
fetched locked-again-from-11.patch.enc 1
fetched locked-again.apk.enc 0
open
see 'RUNNING 12 since 1'
echo "All device checks passed"
