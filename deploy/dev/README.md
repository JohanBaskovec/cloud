# Dev sites

Copies of everything, built from the `dev` branches, to try changes before they
go live. Behind a password (asked once per browser) and not in search engines,
except the API addresses "Organizer dev" uses.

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
   release `dev-build`. GitHub also publishes a signed proof that it built each
   program from that commit, which `deploy-live` checks.
3. The server checks for a new build every 2 minutes (`dev-update.timer`),
   verifies its checksum, installs it in `/opt/dev/bin` and restarts the apps.

The Android app comes along: see below.

It keeps the last 10 builds in `/opt/dev/builds/`, for going live.

Going live is separate and manual: merge `dev` into `main`, then run `deploy-live`
on the server, see [../live/README.md](../live/README.md).

## "Organizer dev", the Android app

The same build also makes an Android app with its own name, icon colour and
data (`fr.johanbaskovec.organizer.dev`), which uses the dev servers and can be
installed next to the real one. Download and install each version from
https://dev.johanbaskovec.fr/android/, over the previous one.

GitHub builds it unsigned. The server signs it (`dev-update`, as the user
`dev-signer`) with a key made only for this, in `/etc/dev-signing/`: `dev.jks`
and `password`, readable by root and `dev-signer`. The real app's key isn't
involved. If the dev key is lost, make a new one and reinstall the dev app.

The app can't enter the dev sites' password, so nginx lets the few addresses it
uses through without it (`../nginx/snippets/dev-api.conf`). Accounts are made in
the app, as with the real one.

## Separate from the live apps

The dev apps run as `webapps-dev`, with their own databases and accounts in
`/var/lib/dev/` (not backed up), their own session cookie (`session_dev`) and
limits on memory and CPU. nginx only passes them that cookie, never the live
session. Contact form messages (dev.johanbaskovec.fr) are stored but not e-mailed.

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
Signing needs the Android build tools in `/opt/android-sdk`, with `aapt2` and
`apksigner` executable by everyone.
