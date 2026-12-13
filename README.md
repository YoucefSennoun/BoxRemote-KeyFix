# BoxRemote & KeyFix

A tiny, zero-dependency Android app for AOSP TV boxes (tested target: Allwinner
H313, 1 GB RAM, Android 7.0–14) whose **DPAD_UP** and **DPAD_DOWN** buttons no
longer work. It fixes the remote in two independent ways in one APK:

1. **Hardware key remapper** — an `AccessibilityService` filters hardware remote
   keys globally and turns any working button into `KEYCODE_DPAD_UP (19)` or
   `KEYCODE_DPAD_DOWN (20)`.
2. **Wi-Fi web remote** — a foreground service with a hand-written HTTP server
   on port `8080` serves a dark, mobile-friendly D-pad page. Any phone on the
   same Wi-Fi can control the box from its browser. No client app.

No AndroidX, no Kotlin runtime, no NanoHTTPD, no analytics, no network calls to
the internet. The APK is roughly **45–60 KB**.

## Features

- **Global key remapping** using `canRequestFilterKeyEvents` /
  `flagRequestFilterKeyEvents`. Only the two mapped keys are consumed.
- **Capture any working button** (number, channel, coloured key, volume, …).
  Records both `keyCode` and `scanCode` in `SharedPreferences`.
- **Injection fallback chain**:
  1. **Root** — one persistent `su` shell, `input keyevent 19/20` (fastest).
  2. **Local ADB** — minimal ADB wire-protocol client connects to
     `127.0.0.1:5555`, authorises with a 2048-bit RSA key, and runs
     `input keyevent` / `input text` through the shell service.
  3. **Accessibility only** — Android 12+ uses `GLOBAL_ACTION_DPAD_*`; older
     versions use `AccessibilityNodeInfo.focusSearch()` plus a geometric
     focus search over every interactive window, which also covers
     Chromium/Cobalt's virtual accessibility tree and the system keyboard
     window. OK uses `ACTION_CLICK`; volume/mute use `AudioManager`. Text uses
     `ACTION_SET_TEXT` on the focused field, and otherwise taps the keys of the
     visible on-screen keyboard by label.
- **Execution mode selector**: Auto / Root / Local ADB / Accessibility only.
  Auto tries root, then an already connected local ADB, then accessibility.
  A **Check injection path** button reports the live status of each path and
  which method handled the last key.
- **No boot screen**: the main activity is excluded from Recents, so the box
  does not restore the setup screen at power-on. The optional boot receiver
  only starts the background web server.
- **Web remote**: D-pad, OK, Back, Home, Menu, Volume ±, Mute and a text box.
  Uses `fetch("POST /key?code=19")`; no WebSocket dependency.
- **Start on boot** (`RECEIVE_BOOT_COMPLETED`) for the web server.
- **TV-friendly UI**: large 56 dp+ focusable buttons, high-contrast focus
  highlight, Leanback launcher entry and banner.
- **Memory-conscious**: no polling, no animations, one accept thread plus three
  short-lived HTTP handlers, sockets always closed with timeouts.

## Quick start

1. Install the APK (download the CI artifact, or build below).
2. Open **BoxRemote & KeyFix** on the TV.
3. **Wi-Fi remote** — press **Start server**, then open the big
   `http://<box-ip>:8080` address in a phone browser on the same Wi-Fi.
4. **Key remapper** — press **Open accessibility settings**, enable
   **BoxRemote Key Fix**, come back.
5. For the UP slot press **Capture**, then press a working button (for example
   `2`, `CHANNEL_UP` or the red colour key). Repeat for DOWN with a different
   button. Prefer a key you do not need while typing (coloured/channel keys are
   ideal), because the mapped key is consumed everywhere.
6. Press **Test UP / Test DOWN**. Pick the execution mode that works on your
   box:
   - Rooted box → **Root** (or **Auto**).
   - Stock box → **Local ADB** (see below) for TizenTube Cobalt and the virtual
     keyboard, or **Accessibility only** for normal TV apps.
   - Not sure? Press **Check injection path** to see what each path reports.

### Local ADB without root

`adb` must already be listening on the box. One-time setup from a PC:

```bash
# With the box connected over USB and USB debugging enabled:
adb tcpip 5555
```

Then in the app choose **Local ADB**, press **Test local ADB connection**, and
accept the **“Allow USB debugging?”** prompt on the TV using a mouse. The app
creates its own RSA key in its private data directory. On Android 11+ the
classic `adb tcpip 5555` mode is recommended; Wireless debugging uses random
ports and is not auto-discovered.

> If the prompt never appears, revoke USB debugging authorisations in Developer
> options and try again. The app cannot enable ADB itself without root.

### Accessibility-only limits

- Android 12+ exposes real D-pad global actions, so navigation works in most apps.
- Android 7–11 use focus traversal: works in normal list/menu UIs and the
  launcher, but **TizenTube Cobalt, its virtual keyboard, and some games and
  custom-drawn surfaces ignore it**. They need real hardware key injection.
- The only ways to inject real keys on an unrooted box are **Local ADB**
  (`adb tcpip 5555`, one-time PC setup) or root. This is the recommended fix
  for TizenTube Cobalt and typing in its search box.
- Text entry works when an editable field already has focus; otherwise the
  service taps the visible on-screen keyboard keys by label
  (Latin/ASCII, short text). For long or non-Latin text use Local ADB/root or
  the phone web remote's text box.
- Menu (82) and other non-standard keys need root/ADB. D-pad, OK, Back, Home and
  volume are supported.

### Boot behaviour

The setup screen is marked `excludeFromRecents`, so it is not restored from
Recents when the box powers on. Some TV box launchers keep their own “start the
last app” setting; if the screen still appears, set the box's boot/auto-start
app to its launcher. The “Start on boot” checkbox only starts the LAN web
server and never opens the activity.

## Build

Requirements: JDK 17, Android SDK platform 34, build-tools 34.0.0.

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

The release build is minified and signed with the standard debug key so the
artifact is directly installable. Replace the signing config for store
distribution.

> CI runners generate a fresh debug keystore for every job, so builds from
> different workflow runs have different signatures. To install a newer CI build
> over an older one, uninstall the old app first (mappings and settings are then
> reset). Builds from your own machine reuse `~/.android/debug.keystore` and
> upgrade in place normally.

### GitHub Actions

`.github/workflows/build-apk.yml` builds debug + release APKs on every push to
`main`/`master` and uploads the `BoxRemote-KeyFix-APK` artifact. Pushing a tag
such as `v1.0.0` also creates a GitHub release with the APKs and SHA-256 sums.

```bash
git tag v1.0.1
git push origin v1.0.1
```

## Project layout

```
app/src/main/
├── AndroidManifest.xml
├── java/com/youcef/boxremote/
│   ├── MainActivity.java          TV UI, capture dialog, tests
│   ├── KeyRemapService.java       Accessibility key filter
│   ├── KeyInjector.java           root → ADB → accessibility chain
│   ├── RootShell.java             persistent su shell
│   ├── AdbClient.java             minimal ADB protocol client
│   ├── RemoteServerService.java   raw ServerSocket HTTP server
│   ├── BootReceiver.java          optional start on boot
│   ├── NetUtils.java              LAN IP discovery
│   ├── Prefs.java                 SharedPreferences
│   └── UiEvents.java              in-process UI notifications (no polling)
└── res/
    ├── layout/activity_main.xml
    ├── raw/remote.html            embedded single-page remote
    └── xml/accessibility_service_config.xml
```

## Security notes

- The HTTP server binds to all interfaces on port 8080 without authentication.
  Use it only on a trusted LAN. It never accesses the internet.
- The accessibility service only filters the two configured keys and does not
  collect or transmit content.
- Root mode keeps a `su` shell open only while the app process lives; ADB mode
  stores a private RSA key in the app sandbox.

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| `Server stopped` after Start | Port 8080 is used by another app. Stop it or reboot the box. |
| Web page loads but keys do nothing | Check the execution mode. On a stock box enable Local ADB or Accessibility. |
| Accessibility service turns itself off | Some AOSP boxes kill services on sleep. Re-open the app; the service is usually restored by the system. |
| ADB says “not listening” | Run `adb tcpip 5555` once from a PC with USB debugging enabled. |
| ADB prompt loops | Revoke USB debugging authorisations, then reconnect and accept the prompt. |
| UP/DOWN work in menus but not video apps | The app uses standard key injection; some players ignore injected keys or need root/ADB. |

## License

MIT
