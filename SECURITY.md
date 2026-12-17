# Security and privacy

Folio is remote control software for your own devices. A connected peer can see your screen, list windows and send keyboard and pointer input. Do not use a shared, borrowed or unmanaged device.

- Pair by building with the exact peer address. An address check is not cryptographic authentication. Restrict TCP 7710 and UDP 7713/7714 to your two Tailscale devices. Block these ports on other interfaces, including overlapping private networks. Do not use port forwarding. A source IP can be spoofed, especially on UDP.
- The transport relies on Tailscale. Do not assume a second layer of payload encryption or authentication. Quit the host when not in use. Revoke pairing if a device is lost or reassigned.
- The microphone bridge can temporarily change the default input for **all apps**. Any app allowed to record from that device may hear the phone and, if enabled, the Mac microphone. Stop recordings before testing. Muting the phone does not mute the Mac. Keep output on physical speakers or headphones, never on Folio Microphone.
- Android Dictate requires a local speech recognizer. It types into the focused Mac app, not a locked destination. Cancel before changing focus. Never use it for sensitive text. Other apps may process recordings or entered text according to their own policies.
- Install only a driver you built and reviewed. The HAL driver runs inside the Mac audio subsystem. Never disable OS security checks. Ad hoc builds are not notarized.

Report security concerns privately to the repository owner. Do not post device addresses, screenshots, recordings, paired builds or private logs in public reports.
