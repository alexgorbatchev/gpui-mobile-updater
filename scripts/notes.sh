#!/usr/bin/env bash
# Print Markdown release notes as the text that the release manifest carries.
#
#   scripts/notes.sh NOTES.md
#
# Each paragraph or list item becomes one line, and "• " starts every item. Nested
# items become items of the same list. Headings and inline markup are removed,
# because apps show plain text. Fails if nothing is left, since every release has
# to say what changed.
set -euo pipefail
[[ $# -eq 1 ]] || { sed -n '2,/^set/s/^# \{0,1\}//p' "$0" >&2; exit 2; }
[[ -f $1 ]] || { echo "notes.sh: No such file: $1" >&2; exit 1; }
text=$(tr -d '\r' <"$1" | awk '
    function finish() { if (line != "") print line; line = "" }
    /^[ \t]*$/ || /^[ \t]*```/ || /^ ? ? ?#+([ \t]|$)/ { finish(); next }
    {
        broken = /(  |\\)$/
        sub(/\\$/, ""); sub(/^[ \t]+/, ""); sub(/[ \t]+$/, "")
        if (sub(/^([-*+]|•)[ \t]+/, "")) { finish(); line = "• " $0 }
        else if (/^[0-9]+[.)][ \t]/) { finish(); line = $0 }
        else line = line == "" ? $0 : line " " $0
        if (broken) finish()
    }
    END { finish() }' |
    sed -E -e 's/<!--.*-->//g' -e 's/!\[[^]]*\]\([^)]*\)//g' -e 's/\[([^]]*)\]\([^)]*\)/\1/g' -e 's/\*\*|`//g' |
    jq -Rr 'select(test("[\\p{L}\\p{N}]"))')
[[ -n $text ]] || { echo "notes.sh: $1 says nothing besides headings. Write what changed for the people who use the app" >&2; exit 1; }
printf '%s\n' "$text"
