# Organizer: the Android app

A native app (Kotlin, Jetpack Compose): todos, calendar and notes, one tab
each, end-to-end encrypted, with its servers in this repository. It replaced
the websites, which were removed; it reads what they wrote (same formats, same
APIs). Download: https://organizer.johanbaskovec.fr, which links to the latest
release on GitHub.

- **Account:** one login for the three apps; logging out logs out of all
  three. Accounts are made with an invitation code ("I have an invitation"),
  which an administrator gets from the menu ("Invite someone"). Creating an
  account shows its recovery key once: with it, "Forgot
  your password?" sets a new password and the data stays readable (nobody else
  can reset it). "Change the password", in the menu, needs the current one, gives the
  data a new key and shows a new recovery key, and logs out the other devices. New passwords are typed twice, must be 16+ characters and hard
  to guess (zxcvbn).
- **Languages:** English and French, as the phone (or Android's per-app
  language setting) says; any other language gets English. The whole screen
  follows, dates and Android's own parts too: a phone in German shows "Friday"
  next to "Today", not "Freitag". The texts are in `res/values/strings.xml`
  and `res/values-fr/strings.xml`: a new text goes in both.
- **Calendar:** month view or a list of the next three months; events, all-day
  events, repeating events (daily, weekly on chosen days, monthly, yearly;
  until a date or a number of times), and changing or deleting "this event",
  "this and following" or "all events", with the same rules as the website
  had.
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
  an hour before it's due may come late, after the next background sync.
- **On the phone:** the session and the data key are encrypted with a key from
  the Android Keystore. The server's token for this phone in each account it
  logged into stays after logging out, so that it can still log in while
  someone else guesses passwords (`SessionStore.device`). The todos, events and notes themselves are stored
  decrypted, in the app's private storage (protected by Android's own storage encryption). The app is
  left out of Android backups. Logging out deletes all of it.

## Code

| Where | What |
|-------|------|
| `data/E2ee.kt` | Encryption, password keys, recovery key (the websites' formats) |
| `data/Texts.kt`, `res/values*/strings.xml` | The texts, in English and French |
| `data/Account.kt`, `Session.kt` | The login shared by the three apps, stored session |
| `data/TodoRepository.kt`, `LocalDb.kt`, `Api.kt` | Todos: local copy, unsent changes, `POST /api/sync` |
| `data/Shopping.kt`, `ShoppingRepository.kt`, `ui/ShoppingUi.kt` | Plaintext shopping list grouped by supermarket aisle, offline sync, and per-user AI/API key management |
| `data/Calendar.kt`, `Recurrence.kt`, `CalendarRepository.kt` | Events, repeat rules and series edits, the calendar's `POST /api/sync` |
| `data/Notes.kt`, `NotesRepository.kt` | Notes: tags, search, merging, the notes' REST API |
| `reminders/` | One alarm, for the next reminder; notifications |
| `SyncWorker.kt` | Background sync |
| `ui/` | Screens (`MainScreen.kt`: the tabs) |

## Build

Needs JDK 21 and the Android SDK (in cloud sessions: `/opt/android-sdk`).

    cd android
    export ANDROID_HOME=/opt/android-sdk
    ./gradlew assembleDebug       # a debug app (".debug"), next to the real one
    ./gradlew --stop              # the build daemons keep about 3 GB of memory

"Organizer dev" is a second app, for trying changes: every push to `dev` that
passes the tests makes a new version, numbered by itself, see
[docs/dev.md](https://github.com/JohanBaskovec/server/blob/main/docs/dev.md) in the server repository. To build it by hand:
`./gradlew assembleDev -PdevBuild=1` (not signed; GitHub signs the published
ones with the dev key).

### What the build downloads

The build only accepts the Gradle and the libraries it was written with: a
download server that was taken over can't put something else in the app.

- `gradle/wrapper/gradle-wrapper.properties` has the sha256 of the Gradle
  download (`distributionSha256Sum`). For another version of Gradle, take the
  new one from https://gradle.org/release-checksums/.
- `gradle/verification-metadata.xml` has the sha256 of every library and
  build plugin, as downloaded on Linux (what cloud sessions and GitHub use).
  A file that isn't listed, or that differs, stops the build with "Dependency
  verification failed".

After changing a version in `gradle/libs.versions.toml`, list the new files
(the old ones stay, harmless), and look at the diff before committing: only
what you changed, and what it brings, should be new.

    ./gradlew --write-verification-metadata sha256 \
        :app:assembleDebug :app:assembleDev :app:assembleRelease \
        :app:testDebugUnitTest -PdevBuild=1 -PreleaseBuild=3

Not covered: the copies of Android that Robolectric downloads by itself for
the tests. They never go in the app.

## Releases

The real app is built and signed by GitHub, never on the server or a
computer: someone who took over the server can't make an app that the phone
accepts as an update.

1. Merge `dev` into `main` (it was tested on `dev`).
2. On github.com (also in a phone's browser): Actions > **Android release** > Run
   workflow, on `main`. It builds the app, numbered by itself (`0.3`, `0.4`…),
   then waits.
3. Approve it ("Review deployments"). It signs the app and publishes it in the
   repository's Releases as `organizer-<version>.apk` (and `organizer.apk`, for
   the link on organizer.johanbaskovec.fr), with its sha256 and the key's
   fingerprint.
4. On the phone: download it from Releases (or organizer.johanbaskovec.fr) and
   install it over the previous one.
   Android itself refuses an update signed with another key.

`.github/workflows/android-release.yml` signs in a separate job that runs none
of the repository's code, only with the owner's approval and only on `main`.

### The signing key

Android only installs an update signed with the same key as the installed app.
The key is in the secrets of the GitHub environment `release`, nowhere else but
a copy kept by the owner (in a password manager). The APKs up to 0.2 were signed
with an older key that was on the server: going to 0.3 means uninstalling the
app once (sync first: what wasn't sent yet would be lost; the rest comes back
from the servers when logging in).

Made once, then every copy but the password manager's is deleted. First, on
GitHub: Settings > Environments > New environment `release`:

- **Required reviewers:** the owner, with "Prevent self-review" off (the owner
  starts the release and approves it).
- **Deployment branches and tags:** selected branches, `main` only.
- **Environment secrets:** `ANDROID_KEYSTORE` (the key, as text) and
  `ANDROID_KEYSTORE_PASSWORD`, added below.

Then the key, with `openssl` and GitHub's `gh`, on a computer or on an Android
phone in [Termux](https://termux.dev) (from F-Droid; the Play Store's is out of
date), after `pkg install openssl-tool gh`:

    openssl req -x509 -newkey rsa:4096 -noenc -keyout key.pem -out cert.pem -days 36500 -subj "/CN=Organizer"
    openssl pkcs12 -export -inkey key.pem -in cert.pem -name organizer -out organizer-release.p12    # asks for the password
    rm key.pem cert.pem
    base64 -w0 organizer-release.p12 >organizer-release.p12.txt    # macOS: base64 -i organizer-release.p12 -o organizer-release.p12.txt
    gh auth login
    gh secret set ANDROID_KEYSTORE --env release --repo JohanBaskovec/cloud <organizer-release.p12.txt
    gh secret set ANDROID_KEYSTORE_PASSWORD --env release --repo JohanBaskovec/cloud    # asks for it

(Java's `keytool -genkeypair -storetype PKCS12 ...` makes the same kind of file.)

Keep the text of `organizer-release.p12.txt` and the password in a password
manager (a secure note is enough: about 6 KB of text). In Termux, `termux-setup-storage` then
`cp organizer-release.p12.txt ~/storage/downloads/` makes it reachable by other
apps. Then delete every copy, and log `gh` out:

    rm organizer-release.p12 organizer-release.p12.txt    # and ~/storage/downloads/organizer-release.p12.txt
    gh auth logout

If the key is lost, make a new one, then uninstall and reinstall the app.

## Tests

    cargo build
    ANDROID_HOME=/opt/android-sdk python3 -I android/e2e/test_android.py

This starts local todo, calendar and notes servers (one accounts database),
then runs the app's code (under Robolectric, no phone needed) against them
(`SyncTest`, then `ScreensTest`): one phone creates an account, its todos,
events (repeating ones too) and notes; others read and change them, offline
too, with merges and conflicts; the servers can't read any of it; the recovery
key sets a new password, and so does the current one; then the same on the
app's screens. The rules (dates,
repeat rules, series edits, notes merging, encryption), the reminders and the
languages are also tested on their own:

    cd android && ANDROID_HOME=/opt/android-sdk ./gradlew :app:testDebugUnitTest

Those run the app's code, not the app as installed. That is for
`e2e/test_emulator.py`, with an emulator: it opens the "Organizer dev" that will be
published, then the same app built for local servers, where it creates an account,
gets everything back from the servers after its data is wiped, and keeps its data
when closed. GitHub runs it for every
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
