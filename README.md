# PhoneCaster

An Android app that casts any web page to a Chromecast, the way desktop Chrome's **Cast tab** does,
with no computer involved. It also casts photos stored on the phone. The app's interface is in Chinese.

## What it does

- **Web pages, with sound.** Enter an address or share one from your browser. Pages load as on a desktop computer.
- **Control from the phone.** The phone shows what the TV shows. Tap, scroll, type into the page, go back, or make the page's video fill the screen.
- **Photos.** Pick them in the app, or share one or more from your gallery.
- **Only what you choose is cast, not the phone's screen.** You can use other apps or turn the screen off meanwhile, and stop from the notification.

## How it works

The page or photo is drawn on a private virtual screen (1920×1080) that only this app can see. The app
encodes it as H.264 and sends it, with Opus sound, to the mirroring receiver built into every Chromecast.

| Package | What's in it |
| --- | --- |
| `cast` | Finding devices, the Cast control channel, and the encrypted audio and video streams with resending of lost packets |
| `stage` | The virtual screen, its contents (web page or photos), sound capture and the phone's preview |
| (top level) | `CastController` runs one cast at a time, `CastService` keeps it going in the background, `CastScreen` is the interface |

## Limits

- Casting a page's sound mutes the phone's media volume, so other apps' media is silent too. Casting photos doesn't.
- Android asks for permission to record or cast every time a page is cast. Without it the page is cast silently. The app only records its own sound.
- Copy-protected video (such as Netflix) will probably stay black. This hasn't been tried.
- Text fields inside a frame from another site (some sign-in boxes) only take letters, digits and common symbols.
- At most 100 shared photos at a time, and no videos from the gallery.
- Google doesn't document mirroring for other apps, so a Chromecast update could break it.

## Building

You need JDK 17 or later and Android SDK 36. The app runs on Android 10 and later.

```bash
./gradlew installDebug        # "PhoneCaster dev", installs next to the release app
./gradlew testDebugUnitTest   # unit tests
```

### Tests with a stand-in Chromecast

The instrumented tests cast through the whole app, so they need a receiver. `tools/fake_receiver.py` plays a
Chromecast on this computer. It loses some packets on purpose and saves what it received. It needs Python 3.9+ with
`av`, `numpy` and `cryptography`.

```bash
python3 tools/fake_receiver.py received --sessions 9 --launch-delay 1.5
```

Then, in another terminal, with an emulator running:

```bash
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.castHost=10.0.2.2
```

Without `castHost`, only the tests that need no receiver run. `tools/check_sync.py` measures how far apart sound and
picture are in a saved session. The other scripts in `tools/` talk to a real Chromecast from a computer.

### Release builds

Release signing reads its settings from `~/.gradle/gradle.properties`, so no keys or passwords live in the project:

```properties
HEALTHANALYZER_STORE_FILE=/path/to/healthanalyzer-release.jks
HEALTHANALYZER_STORE_PASSWORD=…
HEALTHANALYZER_KEY_ALIAS=…
HEALTHANALYZER_KEY_PASSWORD=…
```

```bash
./gradlew assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

### Publishing a version

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Describe the changes in `release-notes/<version>.md`.
3. Push to `main`. GitHub Actions runs the unit tests, builds and signs the APK, tags `v<version>` and publishes the release.

The workflow needs these repository secrets: `RELEASE_KEYSTORE_BASE64`, `HEALTHANALYZER_STORE_PASSWORD`,
`HEALTHANALYZER_KEY_ALIAS` and `HEALTHANALYZER_KEY_PASSWORD`.
