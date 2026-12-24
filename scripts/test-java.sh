#!/usr/bin/env bash
# Run the Java tests on the desktop and require 90% coverage of every class
# that does not depend on Android. scripts/test-device.sh covers the rest.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/sdk.sh
fetch
mkdir -p .tmp
work=$(mktemp -d "$PWD/.tmp/java.XXXXXX")
trap 'rm -rf "$work"' EXIT

# Compile everything against Android, with warnings as errors.
javac --release 11 -g -Xlint:all,-options -Werror -classpath "$platform" -d "$work/all" "$sources"/*.java
portable=("$sources"/{Encryption,Engine,Http,Note,Patch,Release,State,UpdateException}.java)
javac --release 11 -g -classpath .cache/json.jar -d "$work/main" "${portable[@]}"
javac --release 21 -Xlint:-options -classpath "$work/main:.cache/json.jar:.cache/junit.jar" -d "$work/test" \
    $(find tests/java -name '*.java')
java "-javaagent:.cache/jacoco-agent.jar=destfile=$work/jacoco.exec" -jar .cache/junit.jar execute \
    --classpath "$work/main:$work/test:.cache/json.jar" --scan-classpath "$work/test" \
    --disable-banner --details "${DETAILS:-tree}" --fail-if-no-tests "$@"
[[ $# -eq 0 ]] || exit 0
java -jar .cache/jacoco-cli.jar report "$work/jacoco.exec" --classfiles "$work/main" --sourcefiles android/java \
    --csv "$work/coverage.csv" --quiet
awk -F, 'NR > 1 { lm += $8; lc += $9; mm += $12; mc += $13 }
    END { l = 100 * lc / (lm + lc); m = 100 * mc / (mm + mc)
          printf "Java coverage: %.1f%% of lines, %.1f%% of methods\n", l, m
          exit l < 90 || m < 90 }' "$work/coverage.csv"
