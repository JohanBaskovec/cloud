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
status=0
for test in "todo/e2e/test_frontend.py http://localhost:3900" \
            "common/e2e/test_accounts.py http://localhost:3900" \
            "calendar/e2e/test_calendar.py http://localhost:3901" \
            "calendar/e2e/test_recurring.py http://localhost:3901" \
            "notes/e2e/test_notes.py http://localhost:3902"; do
    echo "== $test"
    $py $test || status=1
done
echo "== calendar/e2e/test_reminders.py (own server, fake push service)"
$py calendar/e2e/test_reminders.py target/debug/calendar || status=1
echo "== todo/e2e/test_reminders.py (own server, fake push service)"
$py todo/e2e/test_reminders.py target/debug/todo || status=1
echo "== todo/e2e/test_migration.py (own server, old-format database)"
$py todo/e2e/test_migration.py target/debug/todo || status=1
if [ "$BROWSER" = chromium ]; then # Firefox can't fake push subscriptions headless
    echo "== calendar/e2e/test_sw_push.py http://localhost:3901"
    $py calendar/e2e/test_sw_push.py http://localhost:3901 || status=1
fi
[ $status = 0 ] || { echo "== logs"; tail -n 20 "$dir"/*.log; }
exit $status
