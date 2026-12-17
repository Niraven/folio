# Folio

Control your Mac from an Android phone. Mirror the screen for quick tasks or use a foldable as a second desktop. Tap where you want to click, switch to a trackpad, type, or speak from the phone.

**Developer preview · macOS 15+ · Android 11+ · Tailscale**

## Speaking from the phone

| Goal | Action | What reaches the Mac |
| --- | --- | --- |
| Put words into a text field | Focus the field. Open **Keyboard → Dictate** and speak. | Final text from Android's on-device recognizer. Requires Android 12+ and a compatible offline language model. |
| Talk to a Mac app | Tap **Mic**, then start the app’s voice control. Tap **Mute** to finish. | Live audio through the Folio microphone bridge. |

Leave the receiving app on **System Default**. Once the phone stream is ready, the bridge switches the Mac input to Folio Microphone. It restores your previous input when the stream ends. With Mac microphone permission, it can mix in the built-in mic. It never switches your speakers.

**Mic is not a record button for another app.** Some apps open a device once and keep it. Start Mic before recording. Mute stops phone audio, but a recording app may keep listening through the previous input.

## First connection

1. Install [Tailscale](https://tailscale.com/download) on both devices. Restrict access to your paired devices. Note both Tailscale IPv4 addresses.
2. [Build the Mac host](macos/README.md) with the **phone** address. Open Folio, then allow Screen Recording and Accessibility. For live Mic audio, install the included driver and run the bridge. Neither is required for Android dictation.
3. [Build the Android client](android/README.md) with the **Mac** address. Install the APK, open **Folio Connect** and choose **Mirror Mac**.
4. Try **Touch** for direct taps or **Trackpad** for relative movement. Open a blank document to test the keyboard. **Fold desktop** creates a separate display instead of mirroring.

This is a source release. Each build is paired to a specific address. Do not publish your configured binaries. Rebuild if a peer changes address.

## How it works

The Swift host uses ScreenCaptureKit and VideoToolbox. The Android client decodes to a native surface. The optional Swift bridge sends phone audio to a Core Audio virtual input implemented in C. `Kiri` is the internal name of the wire format.

| Connection | Purpose |
| --- | --- |
| TCP 7710 | Session, keyboard, pointer, window controls and heartbeat |
| UDP 7713 | Video with packet-loss recovery and Mac audio |
| UDP 7714 | Phone microphone to the bridge |

Folio relies on the private network for encryption and peer identity. It has no separate application login. **Never port-forward it or expose it to an untrusted network.** See [security notes](SECURITY.md).

## Development

Run `python3 tools/check_wire.py` to compare the Swift and Kotlin protocol constants. Run both platform test suites, then follow the [device checklist](docs/checks.md). Report the OS versions, steps, expected result and observed result without including personal data.

[MIT license](LICENSE)
