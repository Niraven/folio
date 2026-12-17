# Security and privacy

Folio is remote control software for your own devices. A connected peer can see your screen, list windows and send keyboard and pointer input. Do not use a shared, borrowed or unmanaged device.

- Verify both addresses in Tailscale before pairing. The Mac saves the approved phone IPv4 locally. Android saves the destination when you press Connect. The optional QR contains the Mac IPv4 only, not an authorization token. Scanning uses Google Play services; manual entry does not need the scanner. An address check is not cryptographic authentication. Restrict TCP 7710 and UDP 7713/7714 to your two Tailscale devices. Block these ports on other interfaces, including overlapping private networks. Do not use port forwarding. A source IP can be spoofed, especially on UDP.
- The transport relies on Tailscale. Do not assume a second layer of payload encryption or authentication. Quit the host when not in use. If a device is lost or reassigned, remove it in Tailscale, stop any optional bridge, then use **Forget phone & Quit** on the Mac. **Forget Mac** on Android only clears the destination. A pinned build needs replacing, not just a preference change.
- The microphone bridge can temporarily change the default input for **all apps**. Any app allowed to record from that device may hear the phone and, if enabled, the Mac microphone. Stop recordings before testing. Muting the phone does not mute the Mac. Keep output on physical speakers or headphones, never on Folio Microphone.
- Android Dictate requires a local speech recognizer. It types into the focused Mac app, not a locked destination. Cancel before changing focus. Never use it for sensitive text. Other apps may process recordings or entered text according to their own policies.
- Install only a driver you built and reviewed. The HAL driver runs inside the Mac audio subsystem. Never disable OS security checks. Ad hoc builds are not notarized.

Report security concerns privately to the repository owner. Do not post device addresses, screenshots, recordings, paired builds or private logs in public reports.
