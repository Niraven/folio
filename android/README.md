# Folio for Android

The Android client is called **Folio Connect**. Build it on a computer, not on the phone. These commands use a Mac shell and start in the cloned repository root.

## Build the app

1. Install [JDK 21](https://adoptium.net/temurin/releases/?version=21). Install [Gradle 8.11.1](https://gradle.org/releases/) and put its `bin` directory on your `PATH`. This repository does not include `gradlew`.
2. In [Android Studio’s SDK Manager](https://developer.android.com/studio/intro/update#sdk-manager), install Android SDK Platform 35, Android SDK Build-Tools 34.0.0 and Android SDK Platform-Tools. Enable **Show Package Details** to find specific versions. Note the SDK location.
3. Replace the placeholder with your **Mac’s Tailscale IPv4**. If your SDK is elsewhere, change `ANDROID_HOME` too. The first build needs internet access for dependencies.

```sh
cd android
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
export MAC_IP='<Mac Tailscale IPv4>'
gradle --version
adb version
gradle -PfolioMacIp="$MAC_IP" :app:assembleDebug
```

Check that Gradle reports **8.11.1** and Java **21**. On Linux, set `JAVA_HOME` and `ANDROID_HOME` to the actual installation directories instead of the two Mac defaults. The APK is `app/build/outputs/apk/debug/app-debug.apk`. It contains your Mac’s address. Do not publish it. Rebuild and reinstall if that address changes.

## Install and connect

On your own Android phone, [enable USB debugging](https://developer.android.com/studio/run/device#setting-up), connect a data cable, unlock the phone and approve only your own computer. From the same `android` directory:

```sh
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Proceed with installation only when one intended phone is listed as `device`. For `unauthorized`, check the prompt on the phone. If an installed copy uses a different signing key, stop rather than removing it. Disable USB debugging when finished. The regular connection uses Tailscale, not USB.

Start Folio on the Mac and check the permissions in its menu bar. Open **Folio Connect** on the phone. It connects to the built-in address; there is no scanner or address editor. If needed, tap **Retry**. Follow the [first connection check](../README.md#first-connection).

## Voice

Focus a Mac text field. Open Keyboard and type, then tap Send. For one spoken phrase, turn off Mic and tap Dictate. After granting microphone permission, tap again. Dictate requires Android 12+ with an on-device recognizer and installed language. No cloud fallback. Only final text goes to whichever Mac field has focus. Cancel before changing focus. Closing Keyboard, backgrounding or losing the session cancels listening. It never resumes automatically.

Mic is separate: it streams audio to the Mac virtual microphone, not text.

## Tests

From the same `android` directory with the variables above, run:

```sh
gradle -PfolioMacIp="$MAC_IP" :app:testDebugUnitTest
```

These JVM tests do not require a connected phone. They do not verify live video, input permissions or recording. See the [device checklist](../docs/checks.md) for those checks.
