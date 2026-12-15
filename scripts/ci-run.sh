#!/bin/bash
# For GitHub Actions: runs a command and, if it fails, puts the end of its
# output in an annotation, which is readable without logging in to GitHub.
set -uo pipefail
log=$(mktemp)
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" != 0 ]; then
    text=$(grep -v '^ *$' "$log" | tail -n 60 | tail -c 3500)
    text=${text//'%'/'%25'} text=${text//$'\r'/} text=${text//$'\n'/'%0A'}
    echo "::error title=$* failed::$text"
fi
exit "$status"
