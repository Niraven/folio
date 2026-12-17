# Folio for Mac

Use macOS 15 or newer, Swift 6 with the macOS SDK (Xcode or Command Line Tools), and Tailscale on both devices. Start Tailscale first. No package downloads, audio routing utility, aggregate device or background service are needed.

## Build the menu bar app

From the repository root in Terminal, replace the placeholder with the **phone’s Tailscale IPv4**, not the Mac’s. Check `swift --version` for Swift 6 or newer. If Swift or the SDK is missing, install [Xcode or Command Line Tools](https://developer.apple.com/xcode/resources/) first.

```sh
cd macos
swift --version
export FOLIO_PHONE_IP='<phone Tailscale IPv4>'
bash build.sh check
bash build.sh
```

`check` validates the address format, not connectivity. Stay in `macos` for the other commands in this guide. Use a new Terminal tab at the repository root for the [Android build](../android/README.md#build-the-app).

Use the script rather than bare `swift build`: it validates the address, generates PhoneConfig.swift inside a private copy under out/, builds for the current architecture and verifies the ad hoc signature. The last line gives the path to Folio.app (dev.folio.host). Each build gets a fresh directory. Keep out/ private: generated sources and binaries contain the phone address. Rebuild both app and optional bridge if pairing changes. Do not distribute paired builds.

## Manual installation

Quit any previous host. Keep a backup outside Applications before replacing it. In Finder copy only the built Folio.app to ~/Applications. Open your own local build there. Grant Screen & System Audio Recording for capture and Accessibility for remote input under System Settings > Privacy & Security. Restart Folio if prompted. Do not disable Gatekeeper or reset system permissions.

Folio runs in the menu bar. Open Folio Connect on Android to start the connection. Pairing uses addresses embedded at build time, not a QR scan. Confirm the Mac address in Tailscale, particularly with multiple VPNs. Mirror mode requires a built-in display that is on and active. Extended display creation waits for a valid phone layout. Extended mode relies on private macOS display APIs that may change between releases.

Allow only the paired phone to reach TCP 7710 and UDP 7713 on the Mac via tailnet policy. Add UDP 7714 only for the optional bridge. Do not forward ports. The host checks source IP on both listeners, including audio. This is not application authentication: rely on Tailscale for encryption and device identity. Restrict other networks with a firewall, particularly where overlapping address ranges or spoofed UDP are possible.

## Optional phone microphone

Mac-to-phone system audio does not require the microphone driver. For phone-to-Mac audio, build the included HAL driver locally:

    sh folio-audio-driver/build.sh

The build verifies the signature and factory symbol. Installation is system-wide and requires administrator approval. Save work and quit audio apps. If a driver with the same name exists, stop and back it up first. In Finder use Go to Folder to open /Library/Audio/Plug-Ins/HAL/ and copy only folio-audio-driver/FolioMicrophone.driver there. Authenticate if prompted and restart the Mac at a convenient time. If macOS refuses the driver, stop rather than weakening security. For automatic routing, set receiving apps to follow the system input. Apps pinned to a specific device may ignore changes.

The included Android app sends microphone audio on UDP 7714. Build the bridge with the same exported phone address:

    bash build.sh bridge

Run the printed FolioMicBridge executable manually in Terminal as the logged-in user, not with sudo. It polls netstat for a single established TCP 7710 session from the paired phone, binds to that session's local Tailscale IPv4 and checks each datagram's sender. Use one microphone path at a time. Stop the bridge with Control-C. No login item is installed.

With the bridge running, tap the phone mic once. The bridge automatically selects only the default **input** UID `dev.folio.audio.microphone` after five accepted frames spanning at least 80 ms, successful sink startup and a recent render callback. It never sets an output default. Quiet pauses are valid audio. Android stops sending sustained all-zero frames to avoid holding the input when capture is blocked. Brief jitter can pause the local mix without changing devices. A 500 ms gap in accepted frames or output callbacks, a failed sink or a detected disconnect releases the route. These are polling thresholds, not hard deadlines. A different input selected during transmission is left alone until a fresh transmission (500 ms idle or disconnect). A preselected Folio input is not owned or restored.

The previous UID is journaled atomically under `~/Library/Application Support/dev.folio.micbridge/` before switching. A child waits for pipe closure to recover after process death. Startup also checks the journal if both processes died. Restoration requires Folio still selected and the previous device available. Leave the journal intact and reconnect a missing device while the bridge runs. Core Audio has no atomic compare-and-set; avoid simultaneous changes during a switch.

Optional built-in mix: the same build also signs `FolioMicBridge.app`. From the printed build directory, explicitly request permission once before running that bundle:

    open -W ./FolioMicBridge.app --args --request-microphone

Use `FolioMicBridge.app/Contents/MacOS/FolioMicBridge` instead of the standalone executable for the same permission identity. Do not run both. Ad hoc rebuilds can require new consent. The bridge does not explicitly request permission during normal startup, but macOS may still prompt while opening the virtual device. An unanswered prompt can leave the phone showing **No ACK**. Resolve it on the Mac, then retry from the phone. The built-in mix requires authorization and compatible hardware. When authorized, a separate input-only AUHAL pins the built-in mic at 48 kHz and mixes it only into Folio while the live gate is open and Folio selected. Any app using that input may hear both sources.

### Running at login (optional)

The build does not install a login item. For an existing per-user LaunchAgent running the signed bundle, use these keys in its top-level property list dictionary. Do not run a second manual bridge. Back up the plist before editing.

```xml
<key>ProcessType</key><string>Interactive</string>
<key>LegacyTimers</key><true/>
```

The bridge refreshes its TCP session check every 400 ms. A result expires after 500 ms. If a check runs late, the bridge can release the phone input even while audio is arriving. These settings favor timely callbacks over timer batching, at a possible cost to battery life. They do not extend the session timeout or disable peer checks.

After reloading the agent while muted, check `launchctl print gui/$(id -u)/dev.folio.micbridge` (substitute your label). Look for `spawn type = interactive` and `legacy timer behavior`. Test a sustained call, then stop voice and mute. The previous input should return without changing the output. To undo, restore the previous plist and reload it while muted.

### Non-mutating checks from the build directory

    ./FolioMicBridge --self-test
    ./FolioMicBridge.app/Contents/MacOS/FolioMicBridge --self-test

These exercise synthetic packets, render/mix, mute and timeout gates, manual override and simulated recovery without opening devices, starting listeners, writing a journal or requesting permission.

To uninstall, quit the bridge and host, switch the receiving app away from the virtual input, move only the Folio app and the driver you installed out of their installation folders, then restart if removing the driver. Restore any previous copies as needed.

## Source checks (Python 3)

    python3 -B -m unittest discover -s Tests
    python3 -B Tests/VideoReliability/test_video_guards.py

These checks do not exercise permissions, display creation, networking or audio hardware.
