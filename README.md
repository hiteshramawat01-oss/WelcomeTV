# Guest Experience TV

A welcome screen for holiday rentals and small hotels, for Android TV / Google TV, plus a phone app
for the host.

| Module | What it is | Package | min / target SDK |
|---|---|---|---|
| `tv` | **Guest Experience TV**: the app on the TV. Guest welcome screen, Wi-Fi QR code, check-out, house notes, screensaver, PIN-protected Host Mode | `com.guestexperience.tv` | 26 / 35 |
| `host` | **Guest Experience Host**: phone app that edits the TV over the same Wi-Fi | `com.guestexperience.host` | 26 / 36 |
| `samsung-tv` | **Guest Welcome for Samsung TV**: minimal Tizen web app, guest name + welcome message only, set with the remote or from the Host app (over the TV's Samsung multiscreen channel). Not part of the Gradle build; see [samsung-tv/README.md](samsung-tv/README.md) | – | – |
| `shared` | Pure Kotlin (no Android): content model, Wi-Fi QR payload, QR encoder, validation, PIN hashing and lockout, pairing and sync protocol | – | – |

**Documentation:** start at [docs/README.md](docs/README.md) (architecture, flows, screens, protocol, how to extend).

Two ways to manage a TV, both with no analytics and no ads:

- **Same Wi-Fi (no account):** the phone and TV talk only over the local network, encrypted after a
  one-time pairing code. Nothing leaves the property.
- **Cloud (optional):** the host signs in with an email code and manages TVs from anywhere through
  their own free Supabase project. See **[SUPABASE_SETUP.md](SUPABASE_SETUP.md)**. Builds without the
  Supabase settings simply don't offer it.

(Sideload builds also ask github.com for app updates; see *Automatic updates*.)

## Requirements

- Android Studio (bundles a suitable JDK), or JDK 17+.
- Android SDK with **platform 37.2** (current AndroidX releases require compiling against 37.1+),
  platforms 35/36, build-tools 36, platform-tools.

```bash
sdkmanager "platform-tools" "platforms;android-37.2" "build-tools;36.0.0"
```

Create `local.properties` if Android Studio has not:

```properties
sdk.dir=/Users/<you>/Library/Android/sdk
```

## Build and test

```bash
./gradlew lint test bundlePlayRelease
```

- `lint`: Android lint for both apps (fails on errors).
- `test`: shared unit tests (QR payload escaping, QR encode→decode, validators, PIN hashing/lockout,
  JSON forward-compatibility, pairing and sync over real sockets) plus the TV's Compose UI tests
  (Robolectric, 1920×1080, D-pad focus).
- `bundlePlayRelease`: `tv/build/outputs/bundle/playRelease/tv-play-release.aab` and
  `host/build/outputs/bundle/playRelease/host-play-release.aab` (signed if an upload key is configured, see below).

Both apps have two flavours: **play** (for Google Play, no self-updating) and **sideload** (installed
from GitHub Releases, with an in-app **Update** button; see *Automatic updates* below).

TV screenshots at 1920×1080 are rendered by `ScreenshotTest` into `tv/build/screenshots/`
(copies for the Play listing are in `store-listing/screenshots-tv/`). The banner, store icon and
listing graphics are drawn by `java tools/RenderBrandAssets.java` (run from the repo root).

## Run on an emulator

Create the two TV emulators from the brief (Android Studio › Device Manager works too):

```bash
sdkmanager "emulator" "system-images;android-31;android-tv;arm64-v8a" "system-images;android-34;google-tv;arm64-v8a"
```

```bash
avdmanager create avd -n tv31_2gb -k "system-images;android-31;android-tv;arm64-v8a" -d tv_1080p
```

Then set `hw.ramSize=2048` in `~/.android/avd/tv31_2gb.avd/config.ini`.

```bash
avdmanager create avd -n googletv34 -k "system-images;android-34;google-tv;arm64-v8a" -d tv_1080p
```

```bash
emulator -avd tv31_2gb
```

```bash
./gradlew :tv:installPlayDebug
```

Use the emulator's D-pad (arrow keys and Enter on your keyboard). Measure cold start with:

```bash
adb shell am start -W -S com.guestexperience.tv/.ui.MainActivity
```

## Run on your phone

Both apps run on a phone. On the phone, enable **Developer options › USB debugging**, connect it,
and run either app from Android Studio, or:

```bash
./gradlew :host:installPlayDebug :tv:installPlayDebug
```

On a phone the TV app opens in landscape. Long-press anywhere to open Host Mode (on a TV: hold OK
for 3 seconds, or choose the ⚙ tile). Test remote-control focus on a TV emulator or a real TV.

To try pairing, run the TV app on an emulator or TV and the Host app on your phone, **on the same
Wi-Fi network**. On the TV: Host Mode › Pair a phone. In the Host app: pick the TV and enter the
code. Guest or "isolated" Wi-Fi networks that block devices from seeing each other will stop this
from working. Use the property's main network.

> The Android emulator sits behind its own NAT, so a phone on your Wi-Fi cannot reach an emulated
> TV directly. Test pairing with two emulators on the same computer, or with a real TV.

## Upload key and signing

Google Play signs the app you ship (Play App Signing). You sign uploads with an **upload key**. Create one
once and keep it safe (a password manager plus an offline backup):

```bash
keytool -genkeypair -v -keystore upload-keystore.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000
```

Local release builds read `keystore.properties` in the repo root (git-ignored):

```properties
storeFile=upload-keystore.jks
storePassword=…
keyAlias=upload
keyPassword=…
```

CI reads the same values from secrets (see `.github/workflows/release.yml`):
`GE_UPLOAD_KEYSTORE_BASE64` (output of `base64 -i upload-keystore.jks`), `GE_UPLOAD_STORE_PASSWORD`,
`GE_UPLOAD_KEY_ALIAS`, `GE_UPLOAD_KEY_PASSWORD`. Pushing a tag like `v1.0.0` builds both signed AABs.

Without a key, `bundlePlayRelease` still produces unsigned bundles (fine for checking, not for upload).

## How it works

- **Content** is one versioned JSON document (`PropertyContent`, `schemaVersion = 1`). Unknown fields
  and enum values are ignored, so older apps can read newer documents. The cloud stores the same JSON.
- **On the TV** it is stored in DataStore. The Wi-Fi password and pairing keys are encrypted with an
  AES-256-GCM key held in the Android Keystore. The Host PIN is stored only as a salted PBKDF2-SHA256 hash.
  5 wrong PINs → 30 s wait, doubling up to 15 min. Backups are disabled.
- **Sync** (see `shared/.../sync/SyncProtocol.kt`): the TV announces `_guesttv._tcp` on the Wi-Fi
  only while the app is open. Pairing uses an ephemeral ECDH (P-256) exchange bound to the 6-digit
  code shown on the TV (5-minute expiry, 5 attempts, single use). After pairing, each request is
  AES-GCM encrypted with a strictly increasing counter (no replay). Limitation: someone actively
  attacking the property network during the 5-minute pairing window could in theory guess the
  code. Passive listeners learn nothing.
- **Cloud sync** (optional, `shared/.../cloud/`, `tv/.../data/CloudSync.kt`, `supabase/migrations/`):
  plain HTTPS to Supabase, with no SDK and no Google Play services, so it also works on TVs without
  Play. The TV checks for a newer version once a minute while its app or screensaver is showing, and
  uploads edits made on the TV. Conflicts are resolved with version numbers: the host's save wins.
- **Screensaver**: `GuestDreamService`. Many recent Google TV devices no longer let users pick
  third-party screensavers in Settings. There, a host can set it once with:

  ```bash
  adb shell settings put secure screensaver_components com.guestexperience.tv/.dream.GuestDreamService
  ```

- **Updates**: Play builds have no install-packages permission and no downloader; Play updates them. Sideload
  builds update from GitHub Releases (see *Automatic updates*).

## Project layout

```
shared/src/main/kotlin/com/guestexperience/shared/
  model/        PropertyContent, ContentJson (versioned, forward-compatible)
  wifi/         WifiQrPayload (WIFI:T:…;S:…;P:…;H:…;;)
  qr/           QrEncoder (ZXing core)
  validation/   Validators, ContentValidator
  security/     PinHasher, PinLockoutPolicy
  display/      Greeting
  sync/         SyncProtocol, SyncCrypto, FrameIO, PairingCodeManager, TvSyncServer, HostSyncClient,
                SamsungChannelDialer, MiniWebSocket
  update/       UpdateManifest, AppUpdates (update.json, version checks)
tv/src/main/java/com/guestexperience/tv/
  data/         TvRepository (DataStore), SecretCipher, ImageStore, SyncController (NSD)
  di/           AppContainer (manual DI)
  ui/guest      GuestScreen
  ui/host       PinScreen, HostScreen (+ Pair a phone)
  ui/onboarding OnboardingScreen
  ui/components Controls (TV text field, buttons), QrCode, Clock, UdaipurScene, GuestBackground, PinPad
  dream/        GuestDreamService
host/src/main/java/com/guestexperience/host/
  data/         HostStore, TvDiscovery (NSD), SecretCipher
  ui/           HostViewModel, HostScreens (pair, stay, Wi-Fi, property, TV)
updater/        GitHubUpdater, InstallResultReceiver (sideload builds only)
samsung-tv/     Tizen web app: index.html, style.css, app.js, content.js, sync.js, scene.js, qr.js
tools/          samsung-autoupdate.sh (+ installer, LaunchAgent), RenderBrandAssets.java
```

Fonts: Cormorant Garamond and Inter, both under the SIL Open Font License (`licenses/`).

## Automatic updates

Pushing to `main` publishes new builds without anyone building by hand:

- **Host phone app and Android TV app (sideload builds):** `.github/workflows/sideload-release.yml`
  lints, tests and builds both apps, signs them with the sideload key, and publishes them as the
  latest GitHub Release together with `update.json`. The installed apps check that file when they come
  to the front (at most every 6 hours, or on demand). The phone shows "Update available" at the top;
  the TV shows it under Host Mode › App update. Tapping **Update** downloads the APK, checks its SHA-256,
  package name and signing key, then opens Android's install dialog. Android always asks the user to
  confirm an update to a sideloaded app, and the first time it asks to allow "Install unknown apps" for it.
  The check contacts only `github.com` (this repository's releases) and sends no data about the property.
- **Samsung TV:** this Mac installs new versions over Wi-Fi; see `samsung-tv/README.md`.
- **Google Play builds** (`play` flavour) don't contain the updater or the install permission; Play
  updates them.

One-time setup, in the repository's Settings › Secrets and variables › Actions:

| Secret | Value |
|---|---|
| `GE_SIDELOAD_KEYSTORE_BASE64` | `base64 -i <keystore>` of the key the installed APKs are signed with |
| `GE_SIDELOAD_STORE_PASSWORD` | its store password |
| `GE_SIDELOAD_KEY_ALIAS` | its key alias |
| `GE_SIDELOAD_KEY_PASSWORD` | its key password |

The APKs installed by hand so far were signed with this Mac's Android debug key
(`~/.android/debug.keystore`, alias `androiddebugkey`, passwords `android`), so using that key lets
them update in place. Android refuses an update signed with a different key; switching keys means
uninstalling once (and pairing the phone again).

Version numbers: CI builds are `1.2.<run>` with version code `100 + run number`, so they are always
newer than the hand-installed builds.
