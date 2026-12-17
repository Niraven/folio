<img src="assets/folio/folio.png" width="88" height="88" alt="">

# Folio

Use your Android phone as a Mac screen, trackpad and keyboard. Check a build in Terminal from the couch, move a reference window onto a foldable, or dictate a note into a Mac text field.

**Developer preview.** You build both apps for your own devices. There is no ready-to-install download, account login or QR pairing. You do not need a foldable, Skydive or an audio driver to get started.

## Before you build

- **Mac:** macOS 15 or later, Swift 6 and the macOS SDK. **Mirror Mac requires an active built-in display.** Keep the MacBook open and awake. It cannot mirror an external monitor, a Mac mini or a closed-lid setup. The separate **Fold desktop** mode uses private display APIs and may break with macOS updates.
- **Phone:** Android 11 or later with HEVC video decoding. To build the app, use JDK 21, Gradle 8.11.1, Android SDK Platform 35, Build Tools 34.0.0 and Platform Tools. You can build both apps on the Mac.
- **Network:** connect both devices to the same trusted [Tailscale network](https://tailscale.com/download). Restrict access to those two devices. Read [security and privacy](SECURITY.md) before starting the host. Folio can show your desktop and control your Mac. Never forward the ports to the internet.

## First connection

Start with screen control. Leave the optional audio setup for later.

1. Copy each device’s **Tailscale IPv4** from Tailscale. Use the `100.x.x.x` address, not a Wi-Fi address or a hostname. Each app needs the **other** device’s address at build time. Keep the builds private. Rebuild the affected side if a peer’s address changes.
2. Clone the source. After `cd folio`, run the Mac and Android guides from that directory.

   ```sh
   git clone https://github.com/Niraven/folio.git
   cd folio
   ```

3. [Build and open Folio on the Mac](macos/README.md#build-the-menu-bar-app) using the **phone** address. Allow Screen & System Audio Recording for the picture and Accessibility for input. Look in the menu bar, not the Dock.
4. [Build and install Folio Connect on Android](android/README.md#build-the-app) using the **Mac** address. Open the app. It tries to connect automatically. Tap **Connect** or **Retry** if needed. Once connected, leave **Mirror Mac** selected.
5. Open a blank TextEdit document on the Mac. On your phone, tap inside it, open **Keyboard**, type `Folio 42` and press **Send**. The phrase should appear once. When finished, use **⋯ → Disconnect** on the phone.

If the screen stays blank or taps do nothing, see [troubleshooting](docs/checks.md#troubleshooting).

## What you can do

| Goal | On the phone |
| --- | --- |
| Click a button or drag a window | In **Touch**, tap or drag directly on the Mac picture. For a small target, use **Trackpad**, slide to move the pointer, and tap to click. Double-tap and hold to drag in Trackpad mode. |
| Read a page | Scroll with two fingers. Tap with two fingers to right-click. Pinch sends Mac zoom shortcuts, so the result depends on the app. |
| Find an open window | Open **Windows** (under **⋯** on smaller screens), filter by name and select the window. |
| Keep one window on a second screen | Choose **Fold desktop** after connecting, then use **Windows** to bring a window over. An empty desktop can be normal. Choose **Mirror Mac** to go back. |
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

For **Mic** and **Skydive** only, install the [Mac driver and bridge](macos/README.md#optional-phone-microphone). Leave macOS on its usual microphone and the receiving app on **System Default**. Folio switches the default input while streaming and restores the previous input afterward. It never changes the speakers. With permission, the bridge can mix in the Mac microphone too.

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

Run `python3 tools/check_wire.py` to compare the Swift and Kotlin protocol constants. Run the [Mac checks](macos/README.md#source-checks-python-3) and [Android tests](android/README.md#tests), then follow the [device checklist](docs/checks.md). Report the OS versions, steps, expected result and observed result without including personal data.

[MIT license](LICENSE)
