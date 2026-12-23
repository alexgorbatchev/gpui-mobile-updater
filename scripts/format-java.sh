#!/usr/bin/env bash
cd "$(dirname "$0")/.."
source scripts/sdk.sh
fetch
find android tests -name '*.java' -print0 | xargs -0 java -jar .cache/format.jar --aosp "$@"
