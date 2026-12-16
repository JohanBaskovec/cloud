# Going live

    deploy-live cloud        # todo, calendar and notes
    deploy-live site         # johanbaskovec.fr
    deploy-live try cloud    # only a trial of the newest dev build; changes nothing

Only run by hand, as root, when the change should really go live. First merge
`dev` into `main` without a new commit, so that `main` is exactly what was
tested. Not from the server, which can't write to GitHub: ask a Claude cloud
session, or from a computer:

    git fetch && git push origin origin/dev:main

The server needs no GitHub access at all: it only reads public things (the
`main` commit, the dev builds and their proofs).

Nothing is built on the server: `dev-update` keeps the last 10 builds that
passed GitHub's tests and were installed on the dev sites
(`/opt/dev/builds/<repository>/<commit>/`), and `deploy-live` takes the one of
`main`. If it isn't there, it says so and stops.

## What it does

0. **Origin:** GitHub publishes a signed proof for each program it builds
   (`dev.yml`, "attest-build-provenance"). `deploy-live cloud` asks GitHub for
   the proof of each program, by its sha256, and stops if it wasn't built by
   `dev.yml` from this very commit: a program changed on this server since it
   was downloaded has none. This trusts GitHub's answer over HTTPS; it doesn't
   check the signature itself, so a root on this server could get around it by
   changing `deploy-live` too, but not unnoticed by mistake. Builds made before
   this check have no proof: put a newer commit live. Needs `python3`.
   `personal_website_terminal` doesn't publish proofs yet, so `site` isn't
   checked.
1. **Trial:** each new program starts on a copy of the live data, without a
   network, so it can't send the e-mails in it. If one doesn't
   answer, it stops there: nothing was changed. The copy is deleted.
2. **Backup:** it stops the apps and saves the databases and the old programs in
   `/var/backups/live/<repository>/<date>/` (root only, the last 5).
3. **New programs**, and the apps start again. They are away for a few seconds;
   the Android app keeps working offline in the meantime and syncs after.
4. **Check:** each app must answer, read its accounts and still run 5 seconds
   later. Otherwise the old programs come back. The data only goes back if the new
   programs changed its format, because the old ones can't read it any more; what
   was saved in those seconds is then lost. The same happens if it's interrupted.

`/var/backups/live/<repository>/live` has the commit that is live and since when.

## Checked from outside

`.github/workflows/live-check.yml` checks every hour that the live sites serve
exactly the pages and scripts of a commit of `main` (`scripts/check-live.py`):
for the apps' servers, the page with the link to the Android app.
If not, the run fails and GitHub sends an e-mail: someone may have changed them
on the server. Also by hand: Actions > Live sites check > Run workflow.

Not included: changes to service files (`<app>/deploy/`) and nginx
(`../nginx/`), to be copied by hand before, and the Android app.

## Going back later

If a problem only shows up later, put the previous programs back, for example
for the notes (this works as long as the data's format didn't change):

    install -m 755 /var/backups/live/cloud/<date>/notes /usr/local/bin/notes
    systemctl restart notes

Installed as `/usr/local/sbin/deploy-live`. It reads where the programs and
databases are from the services themselves.
