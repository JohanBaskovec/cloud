#!/bin/bash
# Installs the newest dev build of each project, if there is one. GitHub
# Actions publishes a build once the tests pass on the dev branch
# (.github/workflows/dev.yml) as the release "dev-build":
#   version.txt     "<commit> <SHA-256 of build.tar.gz>", uploaded last
#   build.tar.gz    the programs
# The server fetches it, so GitHub has no access to the server. "Organizer
# dev", the Android app, is in the same release, signed by GitHub: the server
# has nothing to do with it.
set -euo pipefail

BIN=/opt/dev/bin
VERSIONS=/opt/dev/versions # what is installed, by project
BUILDS=/opt/dev/builds     # the last 10 of each project, by commit: deploy-live uses them
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
status=0

keep_build() { # repository commit programs...
    local dir=$BUILDS/$1 commit=$2
    shift 2
    rm -rf "$dir/.new" && mkdir -p "$dir/.new" &&
        (cd "$tmp/new" && install -m 755 -- "$@" "$dir/.new/") &&
        rm -rf "${dir:?}/$commit" && mv "$dir/.new" "$dir/$commit" || return 1
    # shellcheck disable=SC2012
    (cd "$dir" && ls -1t | tail -n +11 | xargs -r rm -rf)
}

update() { # repository, apps...
    local repo=$1 url version commit sum app port
    shift
    url=https://github.com/JohanBaskovec/$repo/releases/download/dev-build
    local code
    code=$(curl -sSL -m 20 --max-filesize 1000 -o "$tmp/version" -w '%{http_code}' "$url/version.txt") || { echo "$repo: can't reach GitHub"; return 1; }
    [ "$code" != 404 ] || return 0 # nothing published yet, or being replaced: next time
    [ "$code" = 200 ] || { echo "$repo: GitHub answered $code"; return 1; }
    version=$(cat "$tmp/version")
    [[ $version =~ ^([0-9a-f]{40})\ ([0-9a-f]{64})$ ]] || { echo "$repo: strange version.txt"; return 1; }
    commit=${BASH_REMATCH[1]} sum=${BASH_REMATCH[2]}
    [ "$version" != "$(cat "$VERSIONS/$repo" 2>/dev/null)" ] || return 0

    curl -fsSL -m 120 --max-filesize 100000000 "$url/build.tar.gz" -o "$tmp/build.tar.gz" || { echo "$repo: download failed"; return 1; }
    # A newer build being uploaded right now doesn't match yet: next time.
    echo "$sum  $tmp/build.tar.gz" | sha256sum -c --status || { echo "$repo: checksum doesn't match (yet)"; return 0; }
    rm -rf "$tmp/new" && mkdir "$tmp/new"
    tar -xzf "$tmp/build.tar.gz" -C "$tmp/new" --no-same-owner --no-same-permissions -- "$@" || { echo "$repo: incomplete build"; return 1; }
    for app in "$@"; do
        [ -f "$tmp/new/$app" ] && [ ! -L "$tmp/new/$app" ] || { echo "$repo: $app isn't a program"; return 1; }
    done
    keep_build "$repo" "$commit" "$@" || { echo "$repo: can't keep the build for deploy-live"; status=1; }
    for app in "$@"; do
        install -m 755 -o root -g root "$tmp/new/$app" "$BIN/$app.new" && mv "$BIN/$app.new" "$BIN/$app" ||
            { echo "$repo: can't install $app"; return 1; }
        systemctl restart "dev@$app" || true # checked below
    done
    # Also when an app doesn't start: trying the same build again won't help.
    echo "$version" >"$VERSIONS/$repo"
    echo "$repo: installed ${commit:0:7}"
    for app in "$@"; do
        port=$(sed -n 's/^BIND=.*://p' "/etc/dev/$app.env")
        curl -fsS -o /dev/null -m 5 --retry 10 --retry-delay 1 --retry-all-errors "http://127.0.0.1:$port/" 2>/dev/null ||
            { echo "$app doesn't answer: see journalctl -u dev@$app"; status=1; }
    done
}

update cloud todo calendar notes || status=1
update personal_website_terminal site || status=1
exit $status
