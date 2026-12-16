# Working on this repository

Small Rust web apps with shared accounts and end-to-end encryption, and an
Android app for the same data. Read `README.md` first (architecture,
encryption, deploy), and `android/README.md` for the Android app.

This repository is public: never commit keys, passwords, server addresses or
personal data, and don't put them in code comments, tests or commit messages.

## Branches

Work on a branch, merge it into `dev`: GitHub tests it and the dev sites
(https://todo-dev.johanbaskovec.fr etc.) update by themselves, see
`deploy/dev/README.md`. `main` is what's live: merge `dev` into it only when
the user says so, without a merge commit (`git push origin origin/dev:main`).
Deploying it is a separate step that the user runs on the server, also only
when they decide: `deploy-live cloud`, see `deploy/live/README.md`.

## Where to do what

- **Cloud sessions** (claude.ai/code): code, tests, debug builds. The
  environment is prepared by `scripts/cloud-setup.sh`. They can't and shouldn't
  reach the server.
- **On the server** there is no Claude: it's one less way in. Deploying, nginx
  and backups are done by the user, over SSH (also from their phone). When
  something must happen there, push what's needed and give them the exact
  commands.

## Commands

    . ~/.cargo/env
    cargo build                            # debug builds of all apps
    scripts/test-local.sh [firefox]        # all browser tests, against local copies
    cargo build && ANDROID_HOME=/opt/android-sdk /root/e2e-venv/bin/python -I android/e2e/test_android.py
    cd android && ANDROID_HOME=/opt/android-sdk ./gradlew assembleDebug

Java ignores `HTTPS_PROXY`. If Gradle can't download anything, give it the
proxy: `-Dhttps.proxyHost=... -Dhttps.proxyPort=...`.

## Rules

- Run the tests of what you changed, in Chromium and Firefox for the websites.
  Prefer local copies to the live sites. Tests against the live sites leave
  `e2e-*` accounts that must be deleted.
- The server must never be able to read todos, notes or event texts. Only what
  `README.md` lists stays readable (event times, reminder times).
- The data formats are shared: a change in `common/static/e2ee.js` or
  `todo/static/dates.js` also goes in `android/.../data/E2ee.kt` and `Dates.kt`,
  and existing data must stay readable.
- The websites work offline and devices sync later, possibly with an old
  version: keep the APIs compatible with it.
- The Android app given to a phone is built and signed by GitHub, from `main`
  (`android/README.md`, "Releases"), never on the server or elsewhere.
- Commit messages: `App: what changes for the user`, then why, in plain words.
