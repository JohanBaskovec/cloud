# Database backups

Every night (03:30, server time) `backup-apps.timer` copies each app's SQLite
database to `/var/backups/apps/YYYY-MM-DD/<app>.db.gz` and keeps 14 days.
`backup-site.timer` does the same for the website, as its own user `website`,
in `/var/backups/site/` (the same script, with `APPS=site`). The
copies are checked (`PRAGMA integrity_check`) before being kept. Contabo's daily
server backup includes these folders too.

Install:

    install -m 755 deploy/backup/backup-apps.sh /usr/local/sbin/backup-apps
    install -m 644 deploy/backup/backup-{apps,site}.{service,timer} /etc/systemd/system/
    install -d -o webapps -g webapps -m 700 /var/backups/apps
    install -d -o website -g website -m 700 /var/backups/site
    systemctl daemon-reload && systemctl enable --now backup-apps.timer backup-site.timer

Check: `ls /var/backups/apps /var/backups/site`, `journalctl -u backup-apps -u backup-site`,
`systemctl list-timers 'backup-*'`. Run now: `systemctl start backup-apps backup-site`.

## Restoring one app

Example: notes, from 2026-12-20. Stop the app, keep its current database aside,
put the copy in place with the right owner, and start it again:

    systemctl stop notes
    cd /var/lib/notes
    mkdir -p /root/backups && mv notes.db /root/backups/notes.db.before-restore
    rm -f notes.db-wal notes.db-shm
    gunzip -c /var/backups/apps/2026-12-20/notes.db.gz > notes.db
    chown webapps:webapps notes.db && chmod 600 notes.db
    systemctl start notes

The website the same way, from `/var/backups/site/`, owned by `website:website`.

Accounts are in their own database (`accounts`), shared by all apps: restoring an
app alone keeps everyone's current passwords. Restoring `accounts` alone brings
back old passwords, and drops accounts created since, whose data then stays
unreachable in the app databases.
