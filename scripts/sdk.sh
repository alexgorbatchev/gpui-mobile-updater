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
    if [[ -f $file ]] && echo "$sum  $file" | sha256sum -c --status -; then
        return 0
    fi

    mkdir -p .cache
    local download
    download=$(mktemp "$file.XXXXXX")
    if ! curl -fsSL --retry 3 "https://repo.maven.apache.org/maven2/$path" -o "$download" ||
        ! echo "$sum  $download" | sha256sum -c --quiet -; then
        rm -f "$download"
        return 1
    fi
    mv "$download" "$file"
}
fetch() {
    jar json org/json/json/20261213/json-20261213.jar a7c05b8479650a14f0cd84efc117682b942d911306960c078f4c4d2cfec31a5c
    jar junit org/junit/platform/junit-platform-console-standalone/6.1.3/junit-platform-console-standalone-6.1.3.jar e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec
    jar jacoco-agent org/jacoco/org.jacoco.agent/0.8.16/org.jacoco.agent-0.8.16-runtime.jar 37ae2f374ad77e85c59c6e5b46565226c3ac3cb460ac19de0bcb844ac2f43e33
    jar jacoco-cli org/jacoco/org.jacoco.cli/0.8.16/org.jacoco.cli-0.8.16-nodeps.jar 1f2a806225623fbd9f53d1ee0e42a6975323de0adebe01c12fc464ed147d756a
    jar format com/google/googlejavaformat/google-java-format/2.0.0/google-java-format-2.0.0-all-deps.jar c78feb48c549fa7114b7ea11db3b456808f7b371ffe84e6643a44dd2f9588639
}
