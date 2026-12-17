# Working on this repository

An Android app (todos, calendar, notes, end-to-end encrypted) and its small
Rust servers with shared accounts. There are no websites any more: outside
`/api` the servers only show a link to the app. Read `README.md` first
(architecture, encryption, deploy), and `android/README.md` for the app.

This repository is public: never commit keys, passwords, server addresses or
personal data, and don't put them in code comments, tests or commit messages.

## Branches

Work on a branch, merge it into `dev`: GitHub tests it, and the dev servers
(https://organizer-dev.johanbaskovec.fr) and the "Organizer dev" app update by
themselves, see `docs/dev.md` in the server repository. `main` is what's live: merge `dev` into it only when
the user says so, without a merge commit (`git push origin origin/dev:main`).
Deploying it is a separate step that the user runs on the server, also only
when they decide: `deploy-live cloud`, see `docs/live.md` in the server repository.

## Where to do what

- **Cloud sessions** (claude.ai/code): code, tests, debug builds. The
  environment is prepared by `scripts/cloud-setup.sh`. They can't and shouldn't
  reach the server.
- **On the server** there is no Claude: it's one less way in. Deploying, nginx
  and backups are done by the user, over SSH (also from their phone). When
  something must happen there, push what's needed and give them the exact
  commands.
- **The server's configuration** (nginx, services, backups, `dev-update`,
  `deploy-live`) is in its own repository,
  https://github.com/JohanBaskovec/server, installed with its `server-config`.
  `android/e2e/test_android.py` runs nginx with its `etc/nginx/` (from `main`
  in CI): a change here that needs nginx (a new API address, say) needs the
  change there, on its `main`, first.

## Commands

    . ~/.cargo/env
    cargo build                            # debug builds of all servers
    python3 -I common/e2e/test_api.py      # the servers, on local copies
    cargo build && ANDROID_HOME=/opt/android-sdk python3 -I android/e2e/test_android.py
    cd android && ANDROID_HOME=/opt/android-sdk ./gradlew :app:testDebugUnitTest assembleDebug

Java ignores `HTTPS_PROXY`. If Gradle can't download anything, give it the
proxy: `-Dhttps.proxyHost=... -Dhttps.proxyPort=...`.

## Rules

- Run the tests of what you changed, against local copies of the servers,
  never the live ones.
- The server must never be able to read todos, notes or event texts. Only what
  `README.md` lists stays readable (event times, reminder times).
- Existing data must stay readable: the formats in `android/.../data/E2ee.kt`,
  `Model.kt`, `Calendar.kt` and `Notes.kt` are what the servers store (the
  websites wrote them too).
- The app works offline and phones sync later, possibly with an old version
  of the app: keep the APIs compatible with it.
- Every text on the app's screens is in `res/values/strings.xml` and
  `res/values-fr/strings.xml` (English and French): a new one goes in both.
- The Android app given to a phone is built and signed by GitHub, from `main`
  (`android/README.md`, "Releases"), never on the server or elsewhere.
- Commit messages: `App: what changes for the user`, then why, in plain words.
