# Organizer: the Android app

A native app (Kotlin, Jetpack Compose) for the same accounts and data as the
websites: todos, calendar and notes, one tab each. It uses the same server APIs
and the same end-to-end encryption, so the websites and the app can be used
side by side.

- **Account:** one login for the three apps, as on the websites; logging out
  logs out of all three. The app only logs in: creating an account and
  resetting a password are done on a website. An account that still has the
  old PBKDF2 key must log in on a website once first.
- **Calendar:** month view or a list of the next three months; events, all-day
  events, repeating events (daily, weekly on chosen days, monthly, yearly;
  until a date or a number of times), and changing or deleting "this event",
  "this and following" or "all events", with the same rules as the website
  (`recurrence.js`, `series.js`).
- **Notes:** Markdown with a preview (checklists can be ticked there), pins,
  tags, search. Every keystroke is saved on the phone. A note changed on two
  devices is merged when possible (text on one, pin or tags on the other);
  otherwise both versions are kept until "Keep both" or "Discard my changes",
  as on the website. The preview shows the common Markdown (headings, lists,
  quotes, code, links, emphasis); the rest shows as plain text.
- **Offline:** changes are kept on the phone and sent when there is a network.
  The app syncs when opened, every minute while on screen, after each change,
  and every 15 to 30 minutes in the background (Android decides exactly when).
- **Reminders** (todos and events, each occurrence of a repeating one) are
  alarms set on the phone itself: they work offline, on time, and don't go
  through Google or Mozilla. A reminder added on another device less than half
  an hour before it's due may come late, after the next background sync. Like
  the websites, the app sends the server the reminder times of repeating
  events, for the browsers.
  Websites with notifications on will remind too: turn those off on the phone.
- **On the phone:** the session and the data key are encrypted with a key from
  the Android Keystore. The todos, events and notes themselves are stored
  decrypted, in the app's private storage (protected by Android's own storage encryption). The app is
  left out of Android backups. Logging out deletes all of it.

## Code

| Where | What |
|-------|------|
| `data/E2ee.kt` | Same formats as `common/static/e2ee.js` |
| `data/Account.kt`, `Session.kt` | The login shared by the three apps, stored session |
| `data/TodoRepository.kt`, `LocalDb.kt`, `Api.kt` | Todos: local copy, unsent changes, `POST /api/sync` |
| `data/Calendar.kt`, `Recurrence.kt`, `CalendarRepository.kt` | Events, repeat rules and series edits, the calendar's `POST /api/sync` |
| `data/Notes.kt`, `NotesRepository.kt` | Notes: tags, search, merging, the notes' REST API |
| `reminders/` | One alarm, for the next reminder; notifications |
| `SyncWorker.kt` | Background sync |
| `ui/` | Screens (`MainScreen.kt`: the tabs) |

## Build

Needs JDK 21 and the Android SDK (on this server in `/opt/android-sdk`).

    cd android
    export ANDROID_HOME=/opt/android-sdk
    ./gradlew assembleRelease     # app/build/outputs/apk/release/app-release.apk
    ./gradlew --stop              # the build daemons keep about 3 GB of memory

For every APK given to a phone, raise `versionCode` (and `versionName`) in
`app/build.gradle.kts`.

"Organizer dev" is a second app, for trying changes: every push to `dev` that
passes the tests makes a new version, numbered by itself, see
[deploy/dev/README.md](../deploy/dev/README.md). To build it by hand:
`./gradlew assembleDev -PdevBuild=1` (not signed).

## Signing key

Android only installs an update signed with the same key as the installed app.
The key is **not** in this repository: `/root/android-signing/release.jks` and
`signing.properties` (its password), readable by root only. Keep a copy
somewhere else. If it's lost, the app must be uninstalled and installed again
(everything comes back from the servers). Another place can be given with
`-PsigningFile=/path/signing.properties`.

## Tests

    cargo build
    ANDROID_HOME=/opt/android-sdk /root/e2e-venv/bin/python -I android/e2e/test_android.py

This starts local todo, calendar and notes servers (one accounts database),
then checks the app's code (under Robolectric, no phone needed) against the
websites in Chromium: they read each other's todos, events (repeating ones
too) and notes; offline changes, two devices, merges and conflicts, screens.
The rules shared with the websites (dates, repeat rules, series edits, notes
merging) and the reminders are also tested on their own:

    cd android && ANDROID_HOME=/opt/android-sdk ./gradlew :app:testDebugUnitTest

Those run the app's code, not the app as installed. That is for
`e2e/test_emulator.py`, with an emulator: it opens the "Organizer dev" that will be
published, then the same app built for local servers, where it logs in, syncs both
ways with the websites and keeps its data when closed. GitHub runs it for every
push to `dev` (`scripts/emulator.sh` starts the emulator there), and nothing is
published if it fails.

The server has no hardware virtualization, so the emulator only runs in slow
software mode and can take all the CPU and memory. Limit it, and don't build or
run browsers at the same time:

    ANDROID_AVD_HOME=/opt/avd ANDROID_I_WANT_MY_TCG=yes systemd-run --scope \
      -p MemoryMax=4G -p CPUQuota=300% -p CPUWeight=10 nice -n 15 \
      $ANDROID_HOME/emulator/emulator -avd t34 -no-window -no-audio -no-snapshot \
      -accel off -gpu swiftshader_indirect -memory 2048 -cores 3
    adb shell setprop debug.hwui.drawing_enabled 1   # else screenshots are black
