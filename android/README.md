# Organizer: the Android app

A native app (Kotlin, Jetpack Compose) for the same accounts and data as the
websites. For now it does todos; calendar and notes are planned. It uses the
same server API and the same end-to-end encryption, so the websites and the app
can be used side by side.

- **Account:** the app only logs in. Creating an account and resetting a
  password are done on the website. An account that still has the old PBKDF2
  key must log in on the website once first.
- **Offline:** changes are kept on the phone and sent when there is a network.
  The app syncs when opened, every minute while on screen, after each change,
  and every 15 to 30 minutes in the background (Android decides exactly when).
- **Reminders** are alarms set on the phone itself: they work offline, on time,
  and don't go through Google or Mozilla. A reminder added on another device
  less than half an hour before it's due may come late, after the next background
  sync.
  Websites with notifications on will remind too: turn those off on the phone.
- **On the phone:** the session and the data key are encrypted with a key from
  the Android Keystore. The todos themselves are stored decrypted, in the app's
  private storage (protected by Android's own storage encryption). The app is
  left out of Android backups. Logging out deletes all of it.

## Code

| Where | What |
|-------|------|
| `data/E2ee.kt` | Same formats as `common/static/e2ee.js` |
| `data/TodoRepository.kt`, `LocalDb.kt`, `Api.kt` | Local copy, unsent changes, `POST /api/sync` |
| `data/Session.kt` | Login, stored session |
| `reminders/` | One alarm, for the next reminder; notifications |
| `SyncWorker.kt` | Background sync |
| `ui/` | Screens |

## Build

Needs JDK 21 and the Android SDK (on this server in `/opt/android-sdk`).

    cd android
    export ANDROID_HOME=/opt/android-sdk
    ./gradlew assembleRelease     # app/build/outputs/apk/release/app-release.apk
    ./gradlew --stop              # the build daemons keep about 3 GB of memory

For every APK given to a phone, raise `versionCode` (and `versionName`) in
`app/build.gradle.kts`.

## Signing key

Android only installs an update signed with the same key as the installed app.
The key is **not** in this repository: `/root/android-signing/release.jks` and
`signing.properties` (its password), readable by root only. Keep a copy
somewhere else. If it's lost, the app must be uninstalled and installed again
(the todos come back from the server). Another place can be given with
`-PsigningFile=/path/signing.properties`.

## Tests

    cargo build -p todo
    ANDROID_HOME=/opt/android-sdk /root/e2e-venv/bin/python -I android/e2e/test_android.py

This starts a local server, then checks the app's code (under Robolectric, no
phone needed) against the website in Chromium: both read each other's todos,
offline changes, two devices, reminders, screens.

The server has no hardware virtualization, so the emulator only runs in slow
software mode and can take all the CPU and memory. Limit it, and don't build or
run browsers at the same time:

    ANDROID_AVD_HOME=/opt/avd ANDROID_I_WANT_MY_TCG=yes systemd-run --scope \
      -p MemoryMax=4G -p CPUQuota=300% -p CPUWeight=10 nice -n 15 \
      $ANDROID_HOME/emulator/emulator -avd t34 -no-window -no-audio -no-snapshot \
      -accel off -gpu swiftshader_indirect -memory 2048 -cores 3
    adb shell setprop debug.hwui.drawing_enabled 1   # else screenshots are black
