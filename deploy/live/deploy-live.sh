#!/bin/bash
# Puts the main branch live, with the programs that GitHub built and tested and
# that already ran on the dev sites (kept by dev-update). Only run by hand:
#   deploy-live cloud        todo, calendar and notes
#   deploy-live site         johanbaskovec.fr
#   deploy-live try cloud    only the trial below, with the newest dev build
# First a trial: the new programs start on a copy of the live data. Then the
# apps stop for a few seconds, for a backup and the new programs. If one doesn't
# answer, the old programs come back, and the data too if its format changed.
# See README.md.
set -Eeuo pipefail

BUILDS=/opt/dev/builds
BACKUPS=/var/backups/live
KEEP=5 # backups, by project

trying=no
[ "${1:-}" != try ] || { trying=yes; shift; }
case ${1:-} in
cloud) repo=cloud units=(todo calendar notes) ;;
site) repo=personal_website_terminal units=(site) ;;
*) echo "usage: deploy-live [try] cloud|site" >&2; exit 2 ;;
esac
say() { echo "== $*"; }
fail() { echo "deploy-live: $*" >&2; exit 1; }
[ "$(id -u)" = 0 ] || fail "must run as root"
exec 9>/run/lock/deploy-live
flock -n 9 || fail "already running"

# Where everything is, from the services themselves.
declare -A program bind user dbs
alldbs=()
setting() { # unit NAME
    local pair
    for pair in $(systemctl show -p Environment --value "$1"); do
        [ "${pair%%=*}" != "$2" ] || { echo "${pair#*=}"; return; }
    done
}
for unit in "${units[@]}"; do
    program[$unit]=$(systemctl show -p ExecStart --value "$unit" | sed -n 's/.*path=\([^ ;]*\).*/\1/p')
    bind[$unit]=$(setting "$unit" BIND)
    user[$unit]=$(systemctl show -p User --value "$unit")
    for name in DATABASE_URL ACCOUNTS_DATABASE_URL; do
        db=$(setting "$unit" $name)
        db=${db#sqlite://}
        [ -n "$db" ] || continue
        [ -f "$db" ] || fail "$unit: no database $db"
        dbs[$unit]+="$name=$db "
        [[ " ${alldbs[*]} " == *" $db "* ]] || alldbs+=("$db")
    done
    [ -x "${program[$unit]}" ] && [ -n "${bind[$unit]}" ] && [ -n "${user[$unit]}" ] && [ -n "${dbs[$unit]:-}" ] ||
        fail "can't read the settings of $unit.service"
done

# Does the app answer? Those with accounts must also read their database.
answers() { # address has-accounts
    curl -fsS -o /dev/null -m 5 --retry 15 --retry-delay 1 --retry-all-errors "http://$1/" 2>/dev/null || return 1
    [ "$2" = no ] || curl -fsS -o /dev/null -m 5 -H 'Content-Type: application/json' -d '{"username":"deploy-check"}' "http://$1/api/prelogin"
}
has_accounts() { [[ ${dbs[$1]} == *ACCOUNTS_* ]] && echo yes || echo no; }
all_answer() {
    local unit
    for unit in "${units[@]}"; do
        answers "${bind[$unit]}" "$(has_accounts "$unit")" || { echo "$unit doesn't answer: journalctl -u $unit" >&2; return 1; }
    done
    sleep 5 # still the same process, not restarting in a loop
    for unit in "${units[@]}"; do
        systemctl is-active -q "$unit" && [ "$(systemctl show -p NRestarts --value "$unit")" = 0 ] ||
            { echo "$unit stops by itself: journalctl -u $unit" >&2; return 1; }
    done
}

copy_db() { # from to
    sqlite3 "$1" ".backup '$2'"
    [ "$(sqlite3 "$2" 'PRAGMA integrity_check')" = ok ] || fail "$1: the copy is damaged"
}
# The format of the data: which migrations ran.
format() { for db in "${alldbs[@]}"; do sqlite3 -readonly "$db" 'SELECT version, hex(checksum) FROM _sqlx_migrations ORDER BY version'; echo; done; }

trial='' changed=no backup='' backed_up=no old_format=''
finish() {
    local status=$?
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    [ -z "$trial" ] || rm -rf "$trial"
    if [ $changed = yes ]; then
        go_back
        status=1
    fi
    exit $status
}
go_back() {
    local unit db
    say "Something went wrong: going back to the previous version"
    systemctl stop "${units[@]}"
    if [ $backed_up = yes ]; then
        for unit in "${units[@]}"; do
            install -m 755 "$backup/${program[$unit]##*/}" "${program[$unit]}.new" && mv "${program[$unit]}.new" "${program[$unit]}"
        done
        # The old programs refuse data that the new ones converted. Otherwise
        # the data stays, with what was saved in the meantime.
        if [ "$(format)" != "$old_format" ]; then
            echo "the data's format changed: also going back to the data from before"
            for db in "${alldbs[@]}"; do
                rm -f "$db-wal" "$db-shm"
                install -m 600 -o "${user[${units[0]}]}" -g "$(id -gn "${user[${units[0]}]}")" "$backup/${db##*/}" "$db.new" && mv "$db.new" "$db"
            done
        fi
    fi
    systemctl reset-failed "${units[@]}" 2>/dev/null
    systemctl start "${units[@]}"
    if all_answer; then
        say "The previous version works again"
    else
        say "THE PREVIOUS VERSION DOESN'T ANSWER EITHER. Backup: ${backup:-none}"
    fi
}
trap finish EXIT
trap 'exit 1' INT TERM HUP

# Which build?
if [ $trying = yes ]; then
    commit=$(cut -d' ' -f1 "/opt/dev/versions/$repo")
else
    commit=$(GIT_TERMINAL_PROMPT=0 git ls-remote "https://github.com/JohanBaskovec/$repo" refs/heads/main | cut -f1)
fi
[[ $commit =~ ^[0-9a-f]{40}$ ]] || fail "can't find the commit to use"
build=$BUILDS/$repo/$commit
[ -d "$build" ] || fail "no tested build of ${commit:0:7} here. Merge dev into main without a new commit (fast-forward), and wait for the dev sites to have it."
same=yes
for unit in "${units[@]}"; do
    [ -f "$build/${program[$unit]##*/}" ] || fail "the build has no ${program[$unit]##*/}"
    cmp -s "$build/${program[$unit]##*/}" "${program[$unit]}" || same=no
done

# Were these very programs built by GitHub, from this commit? GitHub publishes a
# signed proof for each (dev.yml, "attest-build-provenance"), found by the
# program's sha256. A program changed on this server since it was downloaded
# has none. See README.md.
built_by_github() { # program
    local digest answer
    digest=$(sha256sum "$1" | cut -d' ' -f1)
    answer=$(curl -fsS -m 20 -H 'Accept: application/vnd.github+json' \
        "https://api.github.com/repos/JohanBaskovec/$repo/attestations/sha256:$digest") || return 1
    python3 -I -c '
import base64, json, sys, urllib.request
repo, commit, digest = sys.argv[1:]
for attestation in json.loads(sys.stdin.read()).get("attestations", []):
    bundle = attestation.get("bundle")
    if not bundle and attestation.get("bundle_url"):
        with urllib.request.urlopen(attestation["bundle_url"], timeout=20) as response:
            bundle = json.load(response)
    statement = json.loads(base64.b64decode(bundle["dsseEnvelope"]["payload"]))
    if statement.get("predicateType") != "https://slsa.dev/provenance/v1":
        continue
    build = statement["predicate"]["buildDefinition"]
    workflow = build["externalParameters"]["workflow"]
    if (any(s["digest"].get("sha256") == digest for s in statement["subject"])
            and workflow["repository"].lower() == f"https://github.com/johanbaskovec/{repo}".lower()
            and workflow["path"] == ".github/workflows/dev.yml" and workflow["ref"] == "refs/heads/dev"
            and any(d.get("digest", {}).get("gitCommit") == commit for d in build["resolvedDependencies"])):
        sys.exit(0)
sys.exit(1)' "$repo" "$commit" "$digest" <<<"$answer"
}
case $repo in
cloud)
    command -v python3 >/dev/null || fail "python3 is needed to read GitHub's proofs"
    for unit in "${units[@]}"; do
        built_by_github "$build/${program[$unit]##*/}" ||
            fail "${program[$unit]##*/}: GitHub has no proof that it built this program from ${commit:0:7}. It may have been changed on this server, or GitHub can't be reached. Nothing was changed."
    done
    say "GitHub built these programs from ${commit:0:7}"
    ;;
*) echo "(the programs of $repo aren't checked: its dev.yml doesn't publish proofs yet)" ;;
esac
if [ $trying = no ] && [ $same = yes ]; then
    say "${commit:0:7} is already live"
    exit 0
fi

# No network: it must not send the reminders or e-mails that are in the copy.
say "Trial of ${commit:0:7} on a copy of the live data"
trial=$(mktemp -d /var/tmp/deploy-live.XXXXXX)
for db in "${alldbs[@]}"; do copy_db "$db" "$trial/${db##*/}"; done
chown -R "${user[${units[0]}]}:" "$trial"
for unit in "${units[@]}"; do
    environment=()
    for pair in $(systemctl show -p Environment --value "$unit"); do environment+=("--setenv=$pair"); done
    for pair in ${dbs[$unit]}; do environment+=("--setenv=${pair%%=*}=sqlite://$trial/${pair##*/}"); done
    # shellcheck disable=SC2016
    systemd-run --quiet --wait --pipe --collect --expand-environment=no "${environment[@]}" \
        -p User="${user[$unit]}" -p PrivateNetwork=yes -p ProtectSystem=strict -p ReadWritePaths="$trial" -p ProtectHome=yes \
        -p NoNewPrivileges=yes -p PrivateDevices=yes -p UMask=0077 -p MemoryMax=1G -p RuntimeMaxSec=120 \
        bash -c "$(declare -f answers)"'
            "$1" & pid=$!
            answers "$2" "$3" && kill -0 $pid; status=$?
            kill $pid 2>/dev/null; wait; exit $status' \
        trial "$build/${program[$unit]##*/}" "${bind[$unit]}" "$(has_accounts "$unit")" >"$trial.log" 2>&1 ||
        { tail -n 30 "$trial.log"; rm -f "$trial.log"; fail "$unit doesn't work on a copy of the live data. Nothing was changed."; }
    rm -f "$trial.log"
    echo "$unit: ok"
done
rm -rf "$trial"
trial=''
[ $trying = no ] || { say "It works. Nothing was changed."; exit 0; }

say "Stopping ${units[*]}, backup, new version"
backup=$BACKUPS/$repo/$(date +%F-%H%M%S)
install -d -m 700 "$BACKUPS" "$BACKUPS/$repo" "$backup"
old_format=$(format)
changed=yes
systemctl stop "${units[@]}"
for db in "${alldbs[@]}"; do copy_db "$db" "$backup/${db##*/}"; done
for unit in "${units[@]}"; do cp -p "${program[$unit]}" "$backup/"; done
backed_up=yes
for unit in "${units[@]}"; do
    install -m 755 "$build/${program[$unit]##*/}" "${program[$unit]}.new"
    mv "${program[$unit]}.new" "${program[$unit]}"
done
systemctl start "${units[@]}"
all_answer || exit 1
changed=no

echo "$commit $(date -Iseconds)" >"$BACKUPS/$repo/live"
find "$BACKUPS/$repo" -mindepth 1 -maxdepth 1 -type d -name '20*' | sort | head -n -$KEEP | xargs -r rm -rf
say "${commit:0:7} is live. Backup from just before: $backup"
