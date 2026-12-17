# Folio Connect for Android

## Install with Android Studio

Use this path for the open-source preview. There is no official signed APK download yet. Android Studio creates a locally signed build for your phone. You do not need to edit code or enter addresses during the build.

1. On your computer, install [Android Studio](https://developer.android.com/studio) and finish its SDK setup. [Download the Folio source ZIP](https://github.com/Niraven/folio/archive/refs/tags/v0.2.0.zip) and extract it.
2. In Android Studio choose **Open** and select the **`android`** folder inside the extracted project, not the outer folder. Let Gradle sync. If prompted, install Android SDK Platform 35 and Build-Tools 34.0.0 in SDK Manager. The project includes the Gradle wrapper.
3. On your Android 11+ phone, [enable USB debugging](https://developer.android.com/studio/run/device#setting-up). Connect a USB data cable and approve only your own computer.
4. Choose the **app** configuration and your phone in Android Studio. Press **▶ Run**. Look for **Folio Connect**. Once it opens, disconnect the cable and turn off USB debugging. Normal operation uses Tailscale.
5. Follow [First connection](../README.md#first-connection). Verify the phone address on your phone and the Mac address on your Mac. **Scan QR** uses Google Play services. If unavailable, type or paste the Mac IPv4 and tap **Connect**.

**Updating:** use the same computer and local signing identity. If Android reports a signature mismatch, stop rather than deleting an existing installation. **Forget Mac** clears the saved destination, not the Mac’s authorization. Revoke the phone on the Mac separately.

## Build the app

For terminal users, install JDK 21 and the Android SDK components above plus Platform Tools. From the repository root on macOS, with one authorized phone connected:

```sh
cd android
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
adb devices
./gradlew :app:installDebug
```

Proceed only when the intended phone is the sole entry marked `device`. On Linux use your own JDK and SDK paths. For Windows use `gradlew.bat`. To build without a phone, use `./gradlew :app:assembleDebug`. The output is `app/build/outputs/apk/debug/app-debug.apk`. This is a local development build, not a distribution package.

The wrapper fetches Gradle 8.11.1 and verifies the distribution checksum. For a private preset only, supply `-PfolioMacIp=<Mac Tailscale IPv4>` with your own address. That build contains the address. Do not publish it. The preset never overrides a saved address or a deliberate **Forget Mac**.

## Voice

Focus a Mac text field. Open Keyboard and type, then tap Send. For one spoken phrase, turn off Mic and tap Dictate. After granting microphone permission, tap again. Dictate requires Android 12+ with an on-device recognizer and installed language. No cloud fallback. Only final text goes to whichever Mac field has focus. Cancel before changing focus. Closing Keyboard, backgrounding or losing the session cancels listening. It never resumes automatically.

Mic is separate: it streams audio to the Mac virtual microphone, not text.

## Tests

From the same `android` directory with the variables above, run:

```sh
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest
```

These JVM tests do not require a connected phone. They do not verify live video, input permissions or recording. See the [device checklist](../docs/checks.md) for those checks.
