# android: the Whitebox Android app

The Android port of the iPhone app (../ios): the same camera, the same relay,
the same protocol v2. Kotlin, Jetpack Compose, Android 12+ (API 31).
Everything between the camera and the phone is end-to-end encrypted
([docs/security.md](../docs/security.md)); the cloud only relays. An Android
phone and an iPhone can be paired with the same camera, and either can invite
and approve the other.

```
settings.gradle.kts   two modules: kit and app
kit/                  plain Kotlin/JVM, no Android and no WebRTC (WhiteboxKit's twin):
                      keys and sealed boxes (JCA: P-256, HPKE RFC 9180, AES-GCM),
                      the v2 protocol, links and setup codes, push boxes,
                      the hub client (OkHttp WebSocket) and TURN credentials.
                      `./gradlew :kit:test` runs on the host.
app/src/main/java/sh/whitebox/app/
  WhiteboxApp.kt      process-wide state (one hub socket per camera), app lock, photos
  MainActivity.kt     whitebox://join links, alert taps, biometric prompts
  model/              AppModel (keys, cameras, sessions), CameraSession (hub + stream +
                      control RPC + thumbnails), PairingFlow / SetupFlow
  store/              Keystore keys, sealed files for pairings and push keys
  webrtc/Peer.kt      the 4 m-lines + "control" and "thumbs" channels, frame grabber
  alerts/             motion alerts over the app's own connection (below)
  ui/                 Compose: onboarding, setup code, scanning, pairing, home
                      (list with the latest picture, or a live grid), camera (live,
                      recordings timeline, devices, invites), camera settings
                      (rename, alerts, software update, remove), settings, photos,
                      developer mode
```

## Build and run

Needs JDK 17 and the Android SDK (`ANDROID_HOME`).

```
cd android
./gradlew :kit:test            # golden fixtures + Rust/Swift crypto vectors; writes kotlin-vectors.json
./gradlew :app:assembleDebug   # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`cargo test -p wb-trust --test vectors` (from the repository root) opens the
boxes in `proto/fixtures/crypto/kotlin-vectors.json` and checks their
signatures, hub token and setup code, so Kotlin, Swift and Rust can't drift
apart. Delete the file and rerun `:kit:test` (or set `WB_WRITE_VECTORS=1`) to
make new ones.

Debug builds use Android's usual per-machine debug key. To sign with a key
of your own instead (say, one shared by your machines, so a reinstall from any
of them keeps the app's keys and pairings), point a Gradle property at it in
`~/.gradle/gradle.properties`, outside the repository:

```
whitebox.debugKeystore=/path/to/debug.keystore
```

It's read as a debug key (alias `androiddebugkey`, passwords `android`). No
keystore belongs in the repository.

## How it maps to the iPhone app

| iPhone | Android |
|---|---|
| Secure Enclave keys (signing + key agreement) | Android Keystore keys: ECDSA P-256 and ECDH P-256 (`PURPOSE_AGREE_KEY`, hence API 31). Phones whose Keystore can't do ECDH fall back to software keys sealed with a Keystore AES key |
| CryptoKit HPKE | RFC 9180 base mode on the JCA (`kit/Crypto.kt`), with the ECDH step done inside the Keystore |
| Keychain (pairings, push keys) | Files in `noBackupFilesDir`, AES-GCM with a Keystore key; `allowBackup=false` and no device transfer |
| WebRTC (Google's iOS build) + custom audio device | `io.github.webrtc-sdk:android`; camera audio plays as media, the microphone track is attached only while Talk is held |
| Face ID / passcode | BiometricPrompt (strong biometrics or the screen lock) |
| App-switcher cover | No picture in Recents (`setRecentsScreenshotEnabled(false)`, Android 13+) |
| AVFoundation QR scanning, CoreImage QR codes | CameraX frames decoded by ZXing; ZXing draws the codes |
| APNs push + notification extension | The app's own connection (below) |
| `CloudPlayer` (VideoToolbox, `AVSampleBufferDisplayLayer`) | `cloud/CloudPlayer.kt`: MediaCodec H.264/H.265 onto a TextureView, MediaCodec Opus into an AudioTrack, one clock |

## Motion alerts without a push service

The iPhone gets alerts through Apple push. Android has no APNs, and this app
uses no Firebase or other push service. Instead, while **Motion Alerts** is on
in Settings, a foreground service (`specialUse`) keeps each camera's hub
socket open. The camera sends every paired device a sealed `event` when
motion starts (crates/whiteboxd `signaling.rs`), so the phone opens it and
posts the notification itself, and the relay still sees only sealed boxes.
A boot receiver re-arms it, and a WorkManager check every 30 minutes is
the safety net. Some phones pause background connections; allow it under
Settings → Motion Alerts → "Allow in the background", or
`adb shell cmd deviceidle whitelist +sh.whitebox.app`.

Android makes a foreground service post a notification. This one is silent
and minimised, can be swiped away (Android 13+), and its **Hide** button (also
in Settings → Motion Alerts) opens its channel's settings to turn it off for
good. The service keeps running either way.

**Alert pictures.** The app sends each camera its `notify` settings with no
APNs token but `direct: true` (docs/security.md, "Push alerts"). The camera
then also sends this phone the note an iPhone's push would carry, as a sealed
`alert`, once it has taken the picture (within 3 s). Its key opens the
picture the relay keeps (`AlertImage.fetch` and `open` in `kit`); the
notification the `event` already posted is filled in with it and with what
the camera saw, without a second sound. Settings → Motion Alerts → "Include a
Picture" turns them off. A camera whose whiteboxd predates `direct` sends no
`alert`: alerts still come, without pictures.

**Object filters** (Camera Settings → "Alert on Person / Pet / Vehicle", on a
camera that detects objects) go to the camera with the rest of the settings,
and it applies them as it does for an iPhone: its `alert` comes as soon as it
recognises one. A camera that has never sent this phone an `alert` gets the
filter applied on the phone instead, to the classes the `motion_ended` event
lists, so that alert comes when the motion ends.

Not ported: **"quiet at home"** (`away` / `everyone_away`), which needs a
geofence and presence reports (`PushBox.sealPresence` and its test are
already in `kit`). Android offers Always or Off per camera; a phone that
never reports counts as away, so it never silences iPhones' alerts.

## Streams

* **Standby.** A camera whose state says `standby` gets an offer with
  `standby: true` as soon as its hub connects: ICE, DTLS and the data channels
  come up with no media, so opening the camera only sends `live`. Leaving it
  sends `standby` and keeps the connection; an older camera's stream is
  closed instead.
* **The grid** (Home → grid button) streams every camera at once, each tile
  muted; opening one takes over its stream.
* **Network changes.** The app watches the default network and, on a switch
  or recovery, reconnects every hub at once instead of waiting out the
  backoff; a stream that isn't live is restarted.

## Recordings and cloud storage

* **Cloud playback.** With Cloud Backup on (Camera Settings → Storage &
  Cloud), the timeline merges the camera's recordings with the sealed
  segments in cloud storage. A moment that is in the cloud plays from there,
  decrypted on the phone (`kit/Cloud.kt` reads `.wbrec`/`.wbthm`): no stream
  from the camera, and it works with the camera offline. Anything newer plays
  from the camera; if the camera hasn't got it (RAM spool, evicted), the cloud
  again after a refresh.
* **Alert taps** open the camera on Recordings and play from 3 s before the
  alert: from the camera (the segment it is still writing) once connected, or
  the cloud if it has that moment first.
* **Feedback** (Home → bug icon, Settings, Camera Settings) posts a report to
  the relay's `/api/feedback`, signed for one of the phone's cameras, with the
  in-memory debug log (`model/DebugLog.kt`) unless that is turned off.

## Other differences

* The keys are usable while the phone is locked (iOS: `WhenUnlockedThisDeviceOnly`).
  The alert connection needs them to sign in to the relay and open the
  camera's boxes in the background, which iOS does with APNs instead. They
  still never leave the Keystore and are never backed up.
* A live stream isn't torn down when the hub's presence list says the camera
  went offline: the camera's own socket to the relay drops now and then, and
  if the camera really went away the peer connection fails by itself.
* One video view moves between the live and recorded tracks (iOS keeps two
  and crossfades); it keeps the last picture until the other track's first
  frame, so switching doesn't flash black.
* The pan/tilt pad is also a joystick: drag anywhere on it and the camera
  turns that way, faster the further you drag, until you let go.
  Tapping or holding an arrow works as on iOS.
* Photos are taken from the next frame decoded, not the last one: holding a
  frame stalls Android's hardware decoders, which hand out one picture at a
  time. A paused recording has no next frame, so it can't be photographed.
