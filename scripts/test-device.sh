#!/usr/bin/env bash
# Drive real updates of a small test app on an emulator or a test phone. Covers
# the Java that depends on Android: verification, permission, confirmation and
# installation. Set PORT if 8099 is taken.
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
build() { # name, version, manifest, key, optional file to add
    "$tools/aapt2" link -I "$platform" --manifest "$work/$3.xml" --version-code "$2" --version-name "$2.0" -o "$work/$1.raw"
    (cd "$work" && zip -q -0 "$1.raw" classes.dex ${5:+"$5"})
    "$tools/zipalign" -f 4 "$work/$1.raw" "$work/www/$1.apk"
    "$tools/apksigner" sign --v4-signing-enabled false --ks "$work/$4" --ks-pass pass:android "$work/www/$1.apk"
}
build old 1 asking ours &
build next 2 quiet ours &
build last 3 quiet ours &
build foreign 2 quiet theirs &
build large 4 quiet ours assets/padding.bin &
build huge 5 quiet ours assets/padding.bin &
wait
echo '- Better' >"$work/notes"
publish() { # apk name, optional jq edit
    scripts/manifest.sh --notes "$work/notes" --base-url "http://localhost:$port" --output "$work/new.json" "$work/www/$1.apk"
    jq -e '.minSdk == 26' "$work/new.json" >/dev/null || { echo "Wrong minSdk in the manifest" >&2; return 1; }
    jq "${2:-.}" "$work/new.json" >"$work/www/update.json"
}

# `python3 -m http.server` looks up its own host name before it listens, which takes 35 seconds on some Macs.
python3 -I - "$port" "$work/www" >/dev/null 2>"$work/requests" <<'PYTHON' &
import functools, http.server, os, socketserver, sys, time

class Handler(http.server.SimpleHTTPRequestHandler):
    def copyfile(self, source, out):
        # The file "pace" next to the served folder spreads each package over that many seconds.
        try:
            pace = float(open(os.path.join(self.directory, "../pace")).read())
        except FileNotFoundError:
            pace = 0
        if not pace or not self.path.endswith(".apk"):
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

step "An update without a confirmation, keeping saved data"
publish last
open
see 'RUNNING 2 since 1'
look
see AVAILABLE
order install
if (($("${device[@]}" shell getprop ro.build.version.sdk) < 31)); then press 'Update|UPDATE|Install|INSTALL'; fi
installed 3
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
sent() { # apk name
    for _ in {1..200}; do
        if grep -q "SENT /$1.apk" "$work/requests"; then return; fi
        sleep 0.1
    done
    echo "The download stopped while the app was away" >&2
    return 1
}
back() { # version; returns to the app, which installs what arrived meanwhile
    "${device[@]}" logcat -c
    "${device[@]}" shell am start -n "$package/.Probe" >/dev/null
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

step "A download continues while Android has frozen the app"
leave large
for _ in {1..30}; do
    notices=$("${device[@]}" shell dumpsys notification --noredact | grep -cE 'NotificationRecord.*pkg=com\.(google\.)?android\.providers\.downloads' || true)
    if ((notices)); then break; fi
    sleep 0.1
done
((notices)) || { echo "Android shows no download notification" >&2; exit 1; }
if (($("${device[@]}" shell getprop ro.build.version.sdk) >= 34)); then
    "${device[@]}" shell am freeze --sticky "$package"
    sent large
    "${device[@]}" shell am unfreeze --sticky "$package"
else
    sent large
fi
back 4

step "A download continues after Android ended the app"
leave huge
sleep 1
"${device[@]}" shell am kill "$package"
if "${device[@]}" shell pidof "$package" >/dev/null; then
    echo "The app is still running" >&2
    exit 1
fi
sent huge
back 5
if (($(grep -c 'GET /huge.apk' "$work/requests") != 1)); then
    echo "The download started over" >&2
    exit 1
fi
echo "All device checks passed"
