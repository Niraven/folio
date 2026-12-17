# Folio for Android

Use JDK 21, Gradle 8.11.1 and Android SDK 35 (Build Tools 34.0.0). Set JAVA_HOME and ANDROID_HOME. From this directory, set MAC_IP to your Mac's Tailscale IPv4 and run:

    gradle -PfolioMacIp="$MAC_IP" :app:testDebugUnitTest :app:assembleDebug

Add `--offline` if dependencies are cached. The build requires a canonical IPv4 in 100.64.0.0/10. This checks the range, not peer identity. The address is embedded in `app/build/outputs/apk/debug/app-debug.apk`; rebuild to change it. Do not distribute a configured APK or build caches.

Install your paired build with `adb install -r app/build/outputs/apk/debug/app-debug.apk` on your own connected device, then open **Folio Connect** (`dev.folio.android`). Allow microphone access while using the app if you want Mic or Dictate.

Run Folio on the Mac with Screen Recording and Accessibility allowed. Use a trusted tailnet. Android 11 or newer is required.

Focus a Mac text field. Open Keyboard and type, then tap Send. For one spoken phrase, turn off Mic and tap Dictate. After granting microphone permission, tap again. Dictate requires Android 12+ with an on-device recognizer and installed language. No cloud fallback. Only final text goes to whichever Mac field has focus. Cancel before changing focus. Closing Keyboard, backgrounding or losing the session cancels listening. It never resumes automatically.

Mic is separate: it streams audio to the Mac virtual microphone, not text.
