# Device checklist

Start with a blank local document, no active calls and both devices on the same restricted tailnet. Record the selected Mac input and output. Do not share private screen content in test reports.

1. On a fresh host, cancel the phone prompt and verify the host quits. Reopen and approve the correct phone. Verify scanning fills only the Mac address and still requires Connect. Test manual entry separately. Connect in Mirror Mac. Move a window and confirm the picture changes on the phone. Tap a button in Touch and Trackpad modes. Switching modes must not send an extra click.
2. Type `Folio 42` using Keyboard and Send. The exact string must appear once. Open Dictate, speak a short phrase, and confirm the final words reach the same document. Cancel mid-phrase and verify no partial words are entered.
3. Leave your recording app on System Default. Tap Mic, then start a test recording. Confirm the input changes to Folio Microphone and the output stays unchanged. Speak near the phone while away from the Mac. Check playback. Repeat with Mac mixing authorized and speak near each mic separately.
4. Tap Mute. Check the previous input returns. Repeat with a connection interruption during speech. Verify that the next session starts muted. If you manually change input during a stream, Folio must not override your choice.
5. Fold and unfold the phone. Verify a fresh picture after each size change, no stuck keys and no microphone reactivation. Try Reconnect under Mac controls. If another app caches its audio device, restart its recording after the switch.

## Skydive voice

With Control+Space mapped to Skydive, tap **Skydive** once from a muted session. The phone should show **Routed** before Skydive starts. Check that the Mac input is Folio Microphone and that the Skydive capture session uses it. Speak a harmless test phrase near the phone, away from the laptop. Verify the words, not just the audio meter. End the session, then mute. Verify the original input and unchanged output. Repeat with the bridge stopped: the shortcut must not fire. Cancelling, backgrounding, or reconnecting must not replay it.

The bridge returns 12 bytes to the paired sender after the live audio and default-input checks pass: ASCII `FMA1`, big-endian frame sequence, low 32 bits of the same frame’s microsecond timestamp in big-endian order. No audio is returned. A receipt older than 350 ms is not confirmation. The app cannot tell whether the shortcut is mapped correctly, so check the Skydive window before speaking.

## Troubleshooting

- **Scan QR unavailable:** verify Tailscale is running, then reopen the Mac menu panel. If either app cannot find an address or Google Play services is unavailable, type the Mac’s Tailscale IPv4 on Android. No port, URL or hostname.
- **Cannot connect:** make sure the Mac is awake, Folio is running, and both devices are online in Tailscale. Compare the phone’s displayed destination to the Mac’s Tailscale IPv4. Confirm the Mac has approved the phone’s current Tailscale IPv4. If unsure, choose **Forget phone & Quit** on the Mac, relaunch it and approve the correct phone. Verify TCP 7710 and UDP 7713 are allowed only between the paired devices. Tap **Retry**.
- **Blank picture:** check Screen & System Audio Recording permission for this build and reopen Folio if prompted. In **Mirror Mac**, keep the built-in display active. In **Fold desktop**, try **Windows** to bring a window to the new desktop. Try **⋯ → Refresh video**, then **Reconnect**.
- **Input not working:** check Accessibility for the current host build. Complete security dialogs on the Mac itself.
- **No ACK or Route lost:** check that the Android client and Mac bridge are up to date, and allow return traffic from UDP 7714. Check the Mac for a pending microphone prompt. If you selected Folio Microphone manually, mute, restore your normal input and retry. The bridge only confirms a switch it made itself.
- **No audio:** verify that the virtual input appears in Audio MIDI Setup, the bridge is running and Android granted microphone access. Turn off other remote microphone tools. Reopen the receiving app after enabling Mic if it caches its device.
- **Previous device missing:** reconnect it, or select a working device in System Settings → Sound → Input. Disconnect Folio before troubleshooting a stuck route.
- **Dictate unavailable:** check Android's offline language support. Keyboard text entry and live audio do not require a speech model.
