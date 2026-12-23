# Locate the Android SDK and fetch the pinned Java tools. Source this from the
# repository root.
set -euo pipefail
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
latest() { find "$1" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1; }
tools=$(latest "$ANDROID_HOME/build-tools")
platform=$(find "$ANDROID_HOME/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-[0-9]*' | sort -V | tail -1)/android.jar
[[ -x $tools/d8 && -f $platform ]] || {
    echo "Install the Android SDK platform and build tools, or set ANDROID_HOME" >&2
    exit 1
}
sources=android/java/io/github/alexgorbatchev/updater

jar() {
    local file=.cache/$1.jar path=$2 sum=$3
    if [[ ! -f $file ]]; then
        mkdir -p .cache
        curl -fsSL --retry 3 "https://repo.maven.apache.org/maven2/$path" -o "$file.$$"
        mv "$file.$$" "$file"
    fi
    echo "$sum  $file" | sha256sum -c --quiet -
}
fetch() {
    jar json org/json/json/20250517/json-20250517.jar 3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796
    jar junit org/junit/platform/junit-platform-console-standalone/1.13.4/junit-platform-console-standalone-1.13.4.jar 3fdfc37e29744a9a67dd5365e81467e26fbde0b7aa204e6f8bbe79eeaa7ae892
    jar jacoco-agent org/jacoco/org.jacoco.agent/0.8.13/org.jacoco.agent-0.8.13-runtime.jar 47e700ccb0fdb9e27c5241353f8161938f4e53c3561dd35e063c5fe88dc3349b
    jar jacoco-cli org/jacoco/org.jacoco.cli/0.8.13/org.jacoco.cli-0.8.13-nodeps.jar 8f748683833d4dc4d72cea5d6b43f49344687b831e0582c97bcb9b984e3de0a3
    jar format com/google/googlejavaformat/google-java-format/1.25.2/google-java-format-1.25.2-all-deps.jar 25157797a0a972c2290b5bc71530c4f7ad646458025e3484412a6e5a9b8c9aa6
}
