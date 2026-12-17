<img src="assets/folio/folio.png" width="88" height="88" alt="">

# Folio

Use your Android phone as a Mac screen, trackpad and keyboard. Check a build in Terminal from the couch, move a reference window onto a foldable, or dictate a note into a Mac text field.

**[Download for Mac](https://github.com/Niraven/folio/releases/download/v0.2.0/Folio-Mac-arm64.dmg)** · **[Install on Android](android/README.md#install-with-android-studio)** · [Source ZIP](https://github.com/Niraven/folio/archive/refs/tags/v0.2.0.zip) · [Release notes](https://github.com/Niraven/folio/releases/tag/v0.2.0)

**Open-source preview · MIT.** The Mac download is for Apple silicon and is not notarized. Android currently requires a one-time build in Android Studio. After installation, pair in the apps. No device addresses go into the build, and changing phones no longer means recompiling the host.

## Install

1. **Network.** Install [Tailscale](https://tailscale.com/download) on both devices and sign into the same trusted network. Restrict access to the paired devices. Read the [security notes](SECURITY.md). Never forward Folio’s ports to the internet.
2. **Android 11+ with HEVC.** [Open the Android project and press Run](android/README.md#install-with-android-studio) to install **Folio Connect**. No separate Gradle install, command-line pairing or phone address in the source. A regular phone works too.
3. **macOS 15+.** [Open the disk image](https://github.com/Niraven/folio/releases/download/v0.2.0/Folio-Mac-arm64.dmg), drag **Folio** to **Applications**, then launch it there. If macOS blocks the unnotarized app, [build from source](macos/README.md#build-the-menu-bar-app) instead. Keep system protections enabled.

## First connection

Keep your MacBook open and awake. **Mirror Mac** needs an active built-in display. It cannot mirror an external-only Mac, a Mac mini or a closed MacBook.

1. **On the phone**, open Folio Connect and find the phone’s `100.x.x.x` IPv4 in Tailscale. If Folio shows a phone address hint, compare it with Tailscale.
2. **On the Mac**, enter that **phone** address and click **Allow This Phone**. Only approve a device you own. Give Folio **Screen & System Audio Recording** for video and **Accessibility** for control. Reopen Folio if macOS asks.
3. **On the phone**, tap **Scan QR** and scan the code in Folio’s Mac menu bar panel. Or type the **Mac’s** Tailscale IPv4. Check the address against Tailscale on the Mac, then tap **Connect**. Scanning only fills the field.
4. **Try it.** Open a blank TextEdit document on the Mac. Tap inside it on the phone, open **Keyboard**, type `Folio 42` and press **Send**. The text should appear once.

Use **⋯ → Disconnect** to end the session. For the next session, open Folio on both devices and tap **Connect**. To replace a device, use **Forget Mac** on the disconnected phone and **Forget phone & Quit** on the Mac, then reopen and pair again.

No QR? Type the Mac address instead. No picture or clicks? See [troubleshooting](docs/checks.md#troubleshooting). The optional audio driver is not needed for screen control, Mac audio playback or text dictation.

## What you can do

| Goal | On the phone |
| --- | --- |
| Click a button or drag a window | In **Touch**, tap or drag directly on the Mac picture. For a small target, use **Trackpad**, slide to move the pointer, and tap to click. Double-tap and hold to drag in Trackpad mode. |
| Read a page | Scroll with two fingers. Tap with two fingers to right-click. Pinch sends Mac zoom shortcuts, so the result depends on the app. |
| Find an open window | Open **Windows** (under **⋯** on smaller screens), filter by name and select the window. |
| Keep one window on a second screen | Choose **Fold desktop** after connecting, then use **Windows** to bring a window over. An empty desktop can be normal. Choose **Mirror Mac** to go back. This mode uses private macOS APIs and can break after system updates. |
| Type or send a shortcut | Use **Keyboard → Send** for text. For a shortcut, select a modifier such as ⌘ and then a key, for example Tab. Check which Mac app has focus first. |
| Listen to the Mac | With video running and the phone mic off, select **⋯ → Play Mac audio**. This direction needs no microphone driver. Use **Mute Mac audio** to stop playback. |
| Recover a stuck display | Try **⋯ → Refresh video**, then **Reconnect**. Move the floating toolbar by dragging it, or choose **Reset toolbar position**. |

## Voice controls

For a short note, try **Dictate** first. It needs neither the Mac audio driver nor Skydive. Grant Android microphone access when prompted and tap the control again.

| Goal | On the phone | What happens |
| --- | --- | --- |
| Type a phrase | Focus a Mac text field, then use **Keyboard → Dictate**. | Android sends the final text. Requires Android 12+ and an offline speech model. |
| Use a Mac voice app | Tap **Mic**. Wait for **Routed**, then start voice capture in the app. | Folio streams the phone mic to the Mac. The app must follow the system input. |
| Start Skydive | Tap **Skydive**, wait for the voice session to connect, then speak. | Folio enables the mic and sends Control+Space only after the Mac confirms the route. |

For **Mic** and **Skydive** only, build and install the [Mac driver and bridge](macos/README.md#optional-phone-microphone). Leave macOS on its usual microphone and the receiving app on **System Default**. Folio switches the default input while streaming and restores the previous input afterward. It never changes the speakers. With permission, the bridge can mix in the Mac microphone too.

**Routed** confirms the Mac input, not that an app is listening. Configure Control+Space to open Skydive first. If the route is not confirmed within two seconds, Folio cancels the shortcut. Check [troubleshooting](docs/checks.md#troubleshooting) before retrying.

End the voice session before tapping **Mute**. An app that keeps recording may switch back to the Mac microphone.

## How it works

The Swift host uses ScreenCaptureKit and VideoToolbox. The Android client decodes to a native surface. The optional Swift bridge sends phone audio to a Core Audio virtual input implemented in C. `Kiri` is the internal name of the wire format.

| Connection | Purpose |
| --- | --- |
| TCP 7710 | Session, keyboard, pointer, window controls and heartbeat |
| UDP 7713 | Video with packet-loss recovery and Mac audio |
| UDP 7714 | Phone microphone to the bridge; route receipts back to the sending socket |

Folio relies on the private network for encryption and peer identity. It has no separate application login. **Never port-forward it or expose it to an untrusted network.** See [security notes](SECURITY.md).

## Development

Clone `https://github.com/Niraven/folio.git` or extract the source ZIP. Open the [Android project](android/README.md) or [build the Mac host](macos/README.md). Run `python3 tools/check_wire.py` to compare the Swift and Kotlin protocol constants. Run the [Mac checks](macos/README.md#source-checks-python-3) and [Android tests](android/README.md#tests), then follow the [device checklist](docs/checks.md). Report the OS versions, steps, expected result and observed result without including personal data.

[MIT license](LICENSE)
