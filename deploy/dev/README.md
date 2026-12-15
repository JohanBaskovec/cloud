# Dev sites

Copies of everything, built from the `dev` branches, to try changes before they
go live. Behind a password (asked once per browser) and not in search engines.

| Address | Repository | Port |
|---------|------------|------|
| https://dev.johanbaskovec.fr | personal_website_terminal | 3103 |
| https://todo-dev.johanbaskovec.fr | cloud | 3100 |
| https://calendar-dev.johanbaskovec.fr | cloud | 3101 |
| https://notes-dev.johanbaskovec.fr | cloud | 3102 |

## How a change gets there

1. Something is pushed or merged to `dev`.
2. GitHub Actions (`.github/workflows/dev.yml` in each repository) builds it and
   runs the tests. Only if everything passes, it publishes the programs as the
   release `dev-build`.
3. The server checks for a new build every 2 minutes (`dev-update.timer`),
   verifies its checksum, installs it in `/opt/dev/bin` and restarts the apps.

Going live is separate and manual: merge `dev` into `main`, then deploy on the
server as described in the main README.

## Separate from the live apps

The dev apps run as `webapps-dev`, with their own databases and accounts in
`/var/lib/dev/` (not backed up), their own session cookie (`session_dev`) and
limits on memory and CPU. nginx only passes them that cookie, never the live
session. Contact form messages are stored but not e-mailed.

## On the server

    systemctl start dev-update          # check for a new build now
    journalctl -u dev-update -n 20      # what was installed
    journalctl -u dev@todo -n 50        # an app's log

If an app no longer starts because `dev` was rewound to an older database
version, throw its data away:

    systemctl stop dev@todo && rm -r /var/lib/dev/todo && systemctl start dev@todo

Installed from this folder: `dev@.service`, `dev-update.service` and
`dev-update.timer` in `/etc/systemd/system/`, `dev-update.sh` as
`/usr/local/sbin/dev-update`, `env/` in `/etc/dev/`. nginx: see
`../nginx/conf.d/dev.conf` for the password and its two files, which aren't in git.
