# Flip Charm: Muse on the Galaxy Z Flip5 cover screen

**English** · [Česky](README.cs.md)

Inner displays on Galaxy Z Flips break often. Instead of ending up in a drawer
or as e-waste, such a phone can keep working: its cover screen (Flex Window)
becomes a [Muse](https://gadgets.muse.ai) gadget that runs 24/7.

Unofficial community project, not affiliated with Meta or Samsung. The app is in
English, or in Czech on a Czech phone.

<img src="screenshots/main.png" width="360" alt="Demo"> <img src="screenshots/menu.png" width="360" alt="Menu">

## Features

- **Your Muse's animated avatar.** The app downloads its picture and all seven video
  clips (idle, connecting, waking, working, making something, waiting, milestone),
  plays the one that fits the moment and removes the white background on the fly.
  Before pairing it shows a built-in charm.
- **Its own conversation:** what you say to the Flip goes to a separate Muse chat
  (a side chat), not your main one. ⚙ switches it or starts a new conversation.
- **Talk:** hold the avatar, speak, let go. The reply shows up as text and the
  phone reads it aloud (Google TTS, best offline voice for the phone's language).
- **Camera:** double-tap and the cover screen becomes the viewfinder of the main
  cameras. A tap sends the photo with "What's in the photo?", holding sends it
  with your spoken question.
- **24/7:** the screen stays on (dims after 10 minutes), the avatar comes back a
  few seconds after the power key, and the app starts by itself after a reboot.
- **Only for you:** while the phone is locked the avatar still shows, but talking,
  the camera, the menu and reply text are off and nothing is read aloud. A tap
  brings up the PIN/fingerprint prompt. Since the charm keeps the screen on, it
  locks the phone itself on the power key and after 3 idle minutes.
- **Cover screen widget** as a fallback when Samsung's cover home takes over.
- **Commands for Muse:** Muse sees a "Flip Charm" device and can, on its own:

| Command | What it does |
|---|---|
| `charm.show` | shows a short message (and emoji) on the screen |
| `charm.say` | says a sentence aloud and shows it |
| `charm.battery` | reads battery level and charging state |

Muse gets **no** access to a shell or to the phone's files.

## What you need

1. An **SDK token** from <https://gadgets.muse.ai/settings/sdk-tokens> (`mgst_…`).
2. A **second phone or tablet** with the Muse app and your account. The Flip
   can't pair with itself. Pairing happens only once.
3. **USB debugging** enabled on the Flip and a computer with `adb`.

### USB debugging without the inner display

If `adb devices` lists the phone, skip this. Otherwise:

- **If Settings can open on the cover screen** (Good Lock → MultiStar →
  *I ♡ Galaxy Foldable* → *Launcher Widget*, or Settings → Advanced features →
  Labs): About phone → Software information → tap *Build number* 7× → Developer
  options → *USB debugging*.
- **If the inner display shows nothing but touch still works:** it can be done
  blind.
- Once `adb` works, `scrcpy` shows and controls the whole phone from your
  computer.

## Install

Build the app (below) and run:

```bash
./install.sh
```

The script installs the app, grants its permissions (microphone, camera,
Bluetooth, background starts), exempts it from battery optimization and starts it
on the cover screen. Enter the token in the app through **⚙ → Save token**, for example from the clipboard, or pass it to the script:
`./install.sh mgst_…`.

## Pairing

On the **second** phone, in the Muse app:

1. Settings → Devices → Developer mode → **Allow community devices**.
2. Settings → Devices → **+** → pick the `MuseGadget…` the Flip shows.
3. Confirm the warning. For Wi-Fi pick the offered network (the Flip is already
   online).

You can reopen pairing with **⚙ → Pair with Muse**.

## Controls

| Gesture | What it does |
|---|---|
| hold | record a question, let go to send |
| tap | repeat or stop the reply |
| double-tap | camera (inside: tap = "What is it?", hold = your own question, double-tap = back) |
| ⚙ | pairing, token, voice, avatar, always-on screen |

Add the widget in Settings → Cover screen → Widgets → Muse Charm.

## How it works

- The protocol (BLE pairing, Noise-encrypted link, voice messages, photos, avatar
  identity) is handled by the **official Python core** of
  [muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)
  (`linux/src/musegadget`, commit `093f530`, Apache-2.0), running inside the app
  through [Chaquopy](https://chaquo.com/chaquopy/).
- `charm_bridge.py` adapts it to the phone: storage, certificates, BLE through
  Kotlin, safe commands, avatar and clip download.
- Kotlin: `CoverActivity` (UI), `CharmView` (charm and avatar still),
  `ClipPlayer` (OpenGL clip playback with white-background removal),
  `CameraMode` (CameraX), `GadgetService` (24/7 service, TTS, keeping the screen
  up), `BleSetupServer` (GATT server for pairing), `CharmWidget`.

## Build

JDK 17, the Android SDK (`local.properties` → `sdk.dir`) and Python 3.13 for
Chaquopy (path in `app/build.gradle.kts` → `buildPython`). Then:

```bash
./gradlew assembleDebug
```

## Running 24/7

- Keep the Flip on a charger and turn on **Battery protection** (charge to
  80–85 %).
- After 10 idle minutes the screen dims and the avatar drifts slowly so the OLED
  doesn't burn in.

## Limitations

- Tested on a Galaxy Z Flip5 (SM-F731B), One UI 7 / Android 15. Other Flips
  should work, but the cover display number may differ
  (`COVER_DISPLAY=… ./install.sh`).
- Muse's own voice (`stream_tts`) currently returns an error for community
  devices, so Google TTS reads replies. You can try "Voice: Muse (experimental)" in ⚙.
- Muse sends avatar clips only on white. Removing the white is an estimate based
  on brightness and saturation.

## License

Apache-2.0 (see `LICENSE`). The bundled muse-gadget-sdk core has its own license
in `LICENSE-muse-gadget-sdk`.
