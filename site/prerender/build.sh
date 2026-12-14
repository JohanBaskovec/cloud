#!/bin/sh
# Rebuild the site after changing static/: pre-render the HTML version with
# the new JavaScript, then build again so the binary contains it.
set -eu
cd "$(dirname "$0")/../.."
. "$HOME/.cargo/env"
cargo build -p site
/root/e2e-venv/bin/python -I site/prerender/prerender.py target/debug/site
cargo build -p site
