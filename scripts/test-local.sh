#!/bin/sh
# Run the browser tests against local copies of the apps (debug builds, empty
# temporary databases), instead of the live sites:
#   scripts/test-local.sh [firefox]
# Ports 3900-3902, on localhost (where browsers accept Secure cookies over http).
set -eu
cd "$(dirname "$0")/.."
. "$HOME/.cargo/env"
cargo build -q
dir=$(mktemp -d)
pids=""
trap 'kill $pids 2>/dev/null; rm -rf "$dir"' EXIT
start() { # app port [extra env]
    app=$1 port=$2; shift 2
    env DATABASE_URL="sqlite://$dir/$app.db" ACCOUNTS_DATABASE_URL="sqlite://$dir/accounts.db" \
        BIND="127.0.0.1:$port" RUST_LOG=warn "$@" "target/debug/$app" >"$dir/$app.log" 2>&1 &
    pids="$pids $!"
}
start todo 3900
sleep 1 # let the first app create the accounts database
start calendar 3901 PUSH_ALLOW_ANY_ENDPOINT=true
start notes 3902
sleep 1
export BROWSER="${1:-chromium}" ACCOUNTS_DB="$dir/accounts.db"
py="/root/e2e-venv/bin/python -I"
failed=""
run() { # test, arguments: its output is kept to show it again at the end if it fails
    echo "== $*"
    { $py "$@" 2>&1 || touch "$dir/failed"; } | tee "$dir/output"
    if [ -e "$dir/failed" ]; then
        rm "$dir/failed"
        failed="$failed $1"
        { echo "== FAILED: $*"; tail -n 25 "$dir/output"; } >>"$dir/failures"
    fi
}
run todo/e2e/test_frontend.py http://localhost:3900
run common/e2e/test_accounts.py http://localhost:3900
run calendar/e2e/test_calendar.py http://localhost:3901
run calendar/e2e/test_recurring.py http://localhost:3901
run notes/e2e/test_notes.py http://localhost:3902
# These start their own server, with a fake push service or a database in the old format.
run calendar/e2e/test_reminders.py target/debug/calendar
run todo/e2e/test_reminders.py target/debug/todo
run todo/e2e/test_migration.py target/debug/todo
if [ "$BROWSER" = chromium ]; then # Firefox can't fake push subscriptions headless
    run calendar/e2e/test_sw_push.py http://localhost:3901
fi
[ -n "$failed" ] || exit 0
echo "== logs"
tail -n 20 "$dir"/*.log
cat "$dir/failures" # last: GitHub only shows the end (ci-run.sh)
exit 1
