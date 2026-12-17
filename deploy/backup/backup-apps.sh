#!/bin/sh
# Nightly copies of the apps' SQLite databases, kept 14 days, in
# /var/backups/apps/YYYY-MM-DD/<app>.db.gz. Run by backup-apps.timer as the
# webapps user (the owner of the databases), and by backup-site.timer as
# website for the site (APPS=site DEST=/var/backups/site). See README.md for
# restoring.
set -eu

DEST="${DEST:-/var/backups/apps}"
KEEP_DAYS=14
APPS="${APPS:-accounts todo calendar notes}"

day=$(date +%F)
tmp="$DEST/.$day.tmp"
rm -rf "$tmp"
mkdir -p "$tmp"

for app in $APPS; do
    db="/var/lib/$app/$app.db"
    [ -f "$db" ] || { echo "missing: $db" >&2; exit 1; }
    # .backup takes a consistent copy while the app keeps running.
    sqlite3 "$db" ".backup '$tmp/$app.db'"
    check=$(sqlite3 "$tmp/$app.db" "PRAGMA integrity_check")
    [ "$check" = ok ] || { echo "$app: integrity check failed: $check" >&2; exit 1; }
    gzip -9 "$tmp/$app.db"
done

# Replace today's copy (if the job runs twice) only once the new one is complete.
rm -rf "$DEST/$day"
mv "$tmp" "$DEST/$day"

# Delete copies older than KEEP_DAYS (only dated folders made by this script).
find "$DEST" -mindepth 1 -maxdepth 1 -type d -name '20[0-9][0-9]-[0-9][0-9]-[0-9][0-9]' \
    -mtime +$((KEEP_DAYS - 1)) -exec rm -rf {} +

echo "backed up $APPS to $DEST/$day ($(du -sh "$DEST/$day" | cut -f1))"
