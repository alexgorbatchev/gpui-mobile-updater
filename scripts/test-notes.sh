#!/usr/bin/env bash
# Test how Markdown release notes become the text of a manifest. The Rust and Java
# tests read the same expected text.
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
diff tests/notes/notes.txt <(scripts/notes.sh tests/notes/notes.md)
# The text is its own plain form, whatever the line ends.
sed $'s/$/\r/; G' tests/notes/notes.txt >"$work/again.md"
diff tests/notes/notes.txt <(scripts/notes.sh "$work/again.md")
for empty in '' $'\n \n' $'# 1.4.0\n\n## Changes\n' $'- \n---\n***\n' '<!-- Write the notes -->'; do
    printf '%s' "$empty" >"$work/empty.md"
    if scripts/notes.sh "$work/empty.md" >"$work/out" 2>&1; then
        printf 'Accepted notes without text: %q\n' "$empty" >&2
        exit 1
    fi
    grep -q 'says nothing' "$work/out"
    # The manifest is refused before anything else is looked at.
    if scripts/manifest.sh --notes "$work/empty.md" --base-url https://example.test --output "$work/update.json" \
        "$work/missing.apk" 2>"$work/out"; then exit 1; fi
    grep -q 'says nothing' "$work/out"
    [[ ! -e $work/update.json ]]
done
echo "Notes checks passed"
