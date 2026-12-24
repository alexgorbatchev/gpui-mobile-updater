#!/usr/bin/env bash
# Run tools/apk-patch, or only build it if the argument is "build".
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
# Build from this repository, so that the settings of the calling app do not apply.
folder=$(
    cd "$root"
    unset CARGO_BUILD_TARGET
    cargo build --quiet --release --locked --features release-tool --bin apk-patch >&2
    cargo metadata --locked --no-deps --format-version 1 | jq -r .target_directory
)
[[ ${1:-} == build ]] || exec "$folder/release/apk-patch" "$@"
