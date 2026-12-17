# Device checklist

Start with a blank local document, no active calls and both devices on the same restricted tailnet. Record the selected Mac input and output. Do not share private screen content in test reports.

1. Connect in Mirror Mac. Move a window and confirm the picture changes on the phone. Tap a button in Touch and Trackpad modes. Switching modes must not send an extra click.
2. Type `Folio 42` using Keyboard and Send. The exact string must appear once. Open Dictate, speak a short phrase, and confirm the final words reach the same document. Cancel mid-phrase and verify no partial words are entered.
3. Leave your recording app on System Default. Tap Mic, then start a test recording. Confirm the input changes to Folio Microphone and the output stays unchanged. Speak near the phone while away from the Mac. Check playback. Repeat with Mac mixing authorized and speak near each mic separately.
4. Tap Mute. Check the previous input returns. Repeat with a connection interruption during speech. Verify that the next session starts muted. If you manually change input during a stream, Folio must not override your choice.
5. Fold and unfold the phone. Verify a fresh picture after each size change, no stuck keys and no microphone reactivation. Try Reconnect under Mac controls. If another app caches its audio device, restart its recording after the switch.

## Troubleshooting

- **Blank picture:** confirm pairing addresses, tailnet rules and Mac screen permission, then use Refresh video. Try Mirror Mac before extended mode.
- **Input not working:** check Accessibility for the current host build. Complete security dialogs on the Mac itself.
- **No audio:** verify that the virtual input appears in Audio MIDI Setup, the bridge is running and Android granted microphone access. Turn off other remote microphone tools. Reopen the receiving app after enabling Mic if it caches its device.
- **Previous device missing:** reconnect it, or select a working device in System Settings → Sound → Input. Disconnect Folio before troubleshooting a stuck route.
- **Dictate unavailable:** check Android's offline language support. Keyboard text entry and live audio do not require a speech model.
