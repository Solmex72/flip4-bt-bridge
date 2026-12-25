# Flip 4 Bluetooth Bridge

Turn a **rooted TCL Flip 4 5G** (KaiOS / b2g) into the cellular modem for a phone
that has no SIM — an **unrooted Android phone** or an **iPhone**. SMS, phone calls,
and mobile data (plus hotspot) are carried from the Flip 4 to the other phone over
**Bluetooth** (RFCOMM for control/data, BLE GATT for the iPhone), with an optional
**Wi-Fi Direct fast-path** that moves the data tunnel off Bluetooth once the link is up.

The Flip 4 keeps the SIM and the radio. Your main phone gets a Messages app, a
Phone/dialer app, and internet — all riding the Flip 4's cellular connection.

> **Status:** SMS, contacts, data tunnel and hotspot are working. Two-way call
> *audio* is the hard part of this project and has been the main thing under active
> debugging — see [Limitations](#limitations). Everything here is experimental,
> provided as-is, for people who like taking their phones apart.

---

## How it works

```
   ┌──────────────────────────┐        Bluetooth          ┌───────────────────────────┐
   │  TCL Flip 4 5G (rooted)   │   RFCOMM + BLE GATT        │  Your main phone          │
   │  KaiOS 4.0 / b2g          │ <───────────────────────> │  (unrooted Android / iOS) │
   │                           │                            │                           │
   │  • SIM + cellular radio   │   ── SMS / contacts ──>     │  • Messages app           │
   │  • native C bridge        │   <── calls (CS/VoLTE) ──    │  • Phone / dialer app     │
   │  • b2g JS agent           │   ── data (IP tunnel) ──>    │  • Data via VPN tunnel    │
   │  • control web app        │                            │                           │
   └──────────────────────────┘        Wi-Fi Direct         └───────────────────────────┘
                                   (data fast-path, optional)
```

**Flip 4 side (this is the "server").** A small native C stack runs on the rooted
Flip 4:

- `btbridge` — Bluetooth transport: RFCOMM sockets for the control/data/audio
  channels, plus a BLE GATT server so an iPhone (which can't do RFCOMM to an
  arbitrary device) can talk to it.
- `flip4-data` — the IP data tunnel endpoint; forwards packets to/from the
  cellular PDN and normalises TTL so the carrier can't fingerprint the tether hop.
- `flip4-audio` — the in-call voice bridge (Qualcomm PAL).
- `btctl` — a tiny HTTP control daemon + Wi-Fi provisioning web app.
- `flip4-agent.js` — a JavaScript agent injected into the b2g System app; it drives
  the actual telephony (`navigator.b2g.telephony`, WebSMS, MobileConnection) and the
  Wi-Fi hotspot, speaking a framed packet protocol back to `btbridge`.

**Client side.** The companion apps on your main phone present a normal Messages /
Phone / connection UI and speak the same framed protocol over the Bluetooth link:

- **Android:** `s26-link` (the data/VPN + Wi-Fi fast-path), `s26-phone` (dialer and
  in-call screen), `s26-messages` (SMS/MMS).
- **iPhone:** `Flip4Link`, one SwiftUI app with Messages, Phone and link tabs over BLE.

The wire protocol, the IMA-ADPCM voice codec, and the IPv4 tunnel framing are shared
C/Java in [`shared/`](shared/) and mirrored in Swift in [`ios/Flip4Link/Protocol.swift`](ios/Flip4Link/Protocol.swift).

---

## Repository layout

| Path | What it is |
|------|------------|
| [`native/`](native/) | Flip 4 (KaiOS) native C bridge + the b2g JS agent |
| [`flip4-ctl-app/`](flip4-ctl-app/) | KaiOS packaged web app: toggle the bridge, provision Wi-Fi |
| [`flip4-host/`](flip4-host/), [`flip4-root-daemon/`](flip4-root-daemon/) | Android-host variant of the Flip-side bridge (alternative to the KaiOS native stack) |
| [`s26-link/`](s26-link/), [`s26-phone/`](s26-phone/), [`s26-messages/`](s26-messages/) | Android client apps |
| [`ios/`](ios/) | iPhone app (SwiftUI) |
| [`shared/`](shared/) | Protocol, ADPCM codec, AIDL, UI helpers (shared by the Android modules) |
| [`scripts/`](scripts/) | Build + deploy scripts (native, APKs, on-device stack) |

---

## Requirements

- A **TCL Flip 4 5G** with **adb root** (see [`scripts/`](scripts/) and the device's
  own rooting process — this repo does not cover unlocking/rooting the Flip 4).
- Your **main phone**: an unrooted Android phone (Android 10+/API 29+) **or** an iPhone.
- A **PC** for first-time setup (`adb`, and for iOS a sideloader).
- For building from source: Android SDK (platform 35/36), JDK 17, and the Android NDK
  (r27c) for the native binaries; a Mac or GitHub Actions for the iOS app.

---

## Install

Prebuilt artifacts are attached to each [**Release**](../../releases). You can also
build everything yourself — see [Building from source](#building-from-source).

### 1. Flip 4 (KaiOS) — the bridge itself

Download `flip4-native-bridge.tar.gz` and `flip4-ctl-app-kaios.zip` from the latest
release.

```bash
# with the rooted Flip 4 connected and `adb root` working:
adb root
tar xzf flip4-native-bridge.tar.gz
adb push btbridge btctl flip4-data flip4-audio flip4-inject /data/local/tmp/
adb push flip4-agent.js flip4-stack.sh flip4-boot.sh btbridge-watchdog.sh /data/local/tmp/
adb shell chmod 755 /data/local/tmp/btbridge /data/local/tmp/btctl \
  /data/local/tmp/flip4-data /data/local/tmp/flip4-audio /data/local/tmp/flip4-inject
adb shell sh /data/local/tmp/flip4-stack.sh start
```

Check it came up:

```bash
adb shell curl -s 127.0.0.1:8099/status
```

The control web app (`flip4-ctl-app-kaios.zip`) is a KaiOS packaged app — sideload it
with WebIDE / the KaiOS app installer to toggle the bridge and set the hotspot
SSID/password from the phone itself.

### 2. Android (your main phone)

Download the APKs from the release and sideload them (enable *Install unknown apps*):

```bash
adb install s26-link-debug.apk
adb install s26-phone-debug.apk
adb install s26-messages-debug.apk
```

Then on the phone:

1. Open **s26-link**, pair with the Flip 4 over Bluetooth, and tap **Connect**.
2. Set **s26-messages** as the default SMS app and **s26-phone** as the default Phone
   app when prompted (that is what lets them send/receive through the bridge).
3. Optionally tap **Connect to Wi-Fi** in s26-link to move the data tunnel onto the
   Flip 4's Wi-Fi Direct AP for more throughput.

### 3. iPhone

The iOS app is distributed as an **unsigned** `.ipa` — you sign it with your own Apple
ID when you sideload it. Download `Flip4Link-unsigned.ipa` from the release and install
it with **[Sideloadly](https://sideloadly.io/)** (Windows/macOS) or **AltStore**. Then
open **Flip4 Link**, pair with the Flip 4, and use the Messages / Phone / Menu tabs.

> Free Apple-ID sideloads expire after 7 days and are limited to 3 apps; that's an
> Apple limitation, not this project's.

---

## Building from source

### Native Flip 4 binaries (NDK)

```bash
# Linux / WSL, with the Android NDK r27c installed:
NDK=~/android-ndk-r27c ./scripts/build-native.sh
```

Outputs the ARMv7 binaries into `native/`. The script also runs the host-side ADPCM
codec self-test.

### Android APKs

```bash
# Android SDK (platform 35/36 + build-tools 36.0.0) and JDK 17 required:
./gradlew assembleDebug
# APKs land in <module>/build/outputs/apk/debug/
```

On Windows, [`scripts/build-apks.ps1`](scripts/build-apks.ps1) wraps this and copies
the APKs into `dist/`.

### iOS app

Needs a Mac (or use the GitHub Actions workflow). The project is generated with
[xcodegen](https://github.com/yonaskolb/XcodeGen):

```bash
cd ios && xcodegen generate
xcodebuild -project Flip4Link.xcodeproj -scheme Flip4Link -sdk iphoneos \
  CODE_SIGNING_ALLOWED=NO build
```

Every push to `ios/**` also builds an unsigned IPA in CI
(see [`.github/workflows/ios.yml`](.github/workflows/ios.yml)).

---

## Releases

Pushing a tag like `v1.0.0` triggers [`.github/workflows/release.yml`](.github/workflows/release.yml),
which builds and attaches to a GitHub Release:

- `Flip4Link-unsigned.ipa` — the iPhone app (sign on install)
- `s26-link-debug.apk`, `s26-phone-debug.apk`, `s26-messages-debug.apk` — Android client apps
- `flip4-host-debug.apk`, `flip4-root-daemon-debug.apk` — Android-host Flip-side variant
- `flip4-native-bridge.tar.gz` — the KaiOS native bridge binaries + scripts
- `flip4-ctl-app-kaios.zip` — the KaiOS control web app

---

## Limitations

- **Call audio.** Routing live voice audio between the Flip 4's modem and the other
  phone is the unsolved/flaky part. SMS, contacts, data and hotspot are the reliable
  pieces. On a VoLTE/VoNR carrier the voice media lives in the modem, which makes the
  audio tap fragile.
- The Android client APKs and the KaiOS binaries are **debug/unsigned** builds meant
  for sideloading, not store distribution.
- The default hotspot passphrase is a placeholder (`flip4data`) — change it in the
  control web app.
- This is a personal/experimental project. It assumes you've already rooted your Flip 4
  and are comfortable with `adb`.

---

## License

MIT — see [LICENSE](LICENSE).
