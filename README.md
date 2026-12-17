<img src="assets/folio/folio.png" width="88" height="88" alt="">

# Folio

Control your Mac from an Android phone over Tailscale. Mirror the screen or use a foldable as a second desktop. Tap, type, switch windows and talk through the phone’s microphone.

**Developer preview · macOS 15+ · Android 11+ · Build from source**

## First connection

1. Install [Tailscale](https://tailscale.com/download) on both devices. Restrict access to your paired devices. Note both Tailscale IPv4 addresses.
2. [Build the Mac host](macos/README.md) with the **phone** address. Open Folio, then allow Screen Recording and Accessibility. For live Mic audio, install the included driver and run the bridge. Neither is required for Android dictation.
3. [Build the Android client](android/README.md) with the **Mac** address. Install the APK, open **Folio Connect** and choose **Mirror Mac**.
4. Try **Touch** for direct taps or **Trackpad** for relative movement. Open a blank document to test the keyboard. **Fold desktop** creates a separate display instead of mirroring.

This is a source release. Each build is paired to a specific address. Do not publish your configured binaries. Rebuild if a peer changes address.

## Voice controls

| Goal | On the phone | What happens |
| --- | --- | --- |
| Type a phrase | Focus a Mac text field, then use **Keyboard → Dictate**. | Android sends the final text. Requires Android 12+ and an offline speech model. |
| Use a Mac voice app | Tap **Mic**. Wait for **Routed**, then start voice capture in the app. | Folio streams the phone mic to the Mac. The app must follow the system input. |
| Start Skydive | Tap **Skydive**, wait for the voice session to connect, then speak. | Folio enables the mic and sends Control+Space only after the Mac confirms the route. |

For live audio, install the [Mac driver and bridge](macos/README.md#optional-phone-microphone). Leave macOS on its usual microphone and the receiving app on **System Default**. Folio switches the default input while streaming and restores the previous input afterward. It never changes the speakers. With permission, the bridge can mix in the Mac microphone too.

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

Run `python3 tools/check_wire.py` to compare the Swift and Kotlin protocol constants. Run both platform test suites, then follow the [device checklist](docs/checks.md). Report the OS versions, steps, expected result and observed result without including personal data.

[MIT license](LICENSE)