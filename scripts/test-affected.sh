#!/usr/bin/env bash
# Run only the test suites whose inputs differ from a base revision.
set -euo pipefail
cd "$(dirname "$0")/.."
base=${1:-$(git merge-base HEAD origin/main)}
rust=false java=false notes=false device=false
while IFS= read -r path; do
    case $path in
        '' | *.md | LICENSE | .gitignore | .cleanup | .github/* | scripts/format-java.sh | scripts/test-affected.sh) ;;
        # A Rust test reads State.java to compare both lists of states.
        android/*/State.java) rust=true java=true device=true ;;
        android/*) java=true device=true ;;
        tests/java/* | scripts/test-java.sh) java=true ;;
        scripts/notes.sh | scripts/manifest.sh) notes=true device=true ;;
        scripts/test-notes.sh) notes=true ;;
        tests/device/* | scripts/test-device.sh | scripts/stored.sh | scripts/with-key.sh | scripts/apk-patch.sh) device=true ;;
        # Both suites read these, so that they agree on what a published file means.
        tests/patch/* | tests/encryption/*) rust=true java=true ;;
        tests/notes/*) rust=true java=true notes=true ;;
        tools/*) rust=true device=true ;;
        scripts/sdk.sh) java=true device=true ;;
        src/android.rs) echo "$path is covered by lint and by the apps that use it" ;;
        src/* | Cargo.*) rust=true ;;
        *)
            echo "$path has unknown impact"
            rust=true java=true notes=true device=true
            ;;
    esac
done < <({ git diff --name-only --no-renames "$base" --; git ls-files --others --exclude-standard; } | sort -u)
echo "Selected: rust=$rust java=$java notes=$notes"
if $rust; then just test-rust; fi
if $java; then just test-java; fi
if $notes; then just test-notes; fi
if $device; then echo "Also run: just test-device SERIAL"; fi
