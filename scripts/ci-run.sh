#!/bin/bash
# For GitHub Actions: runs a command and, if it fails, puts the end of its
# output in an annotation, which is readable without logging in to GitHub.
set -uo pipefail
log=$(mktemp)
trap 'rm -f "$log"' EXIT
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" != 0 ]; then
    title="$* failed"
    title=${title//'%'/'%25'} title=${title//$'\r'/} title=${title//$'\n'/'%0A'} title=${title//':'/'%3A'} title=${title//','/'%2C'}
    text=$(grep -v '^ *$' "$log" | tail -n 60 | tail -c 3500)
    text=${text//'%'/'%25'} text=${text//$'\r'/} text=${text//$'\n'/'%0A'}
    echo "::error title=$title::$text"
fi
exit "$status"
