# Kitbridge call audio handoff

This note summarizes the recent call-audio routing work so another agent can continue without repeating setup or assuming a live-call test passed.

## Current state

- Repository: `KitBridge`, branch `main`.
- Previous call-audio changes were pushed to `origin/main` as commit `7fb8ae1` (`Fix call audio routing between Mac and phone`).
- Installed Mac app: Kitbridge `1.5.15` (build 27).
- Installed Android app: Kitbridge `1.5.14` (version code 21), package `com.harshkit.phonebridge`.
- The connected Android phone is a Vivo V2437. USB and Wi-Fi ADB transports were present during the work. The device serial is intentionally omitted from this repository note.
- At last check the phone reported both SIM call states as idle. The Android call-route notification was absent while idle, as intended.

## User's requested behavior

During a cellular call started or answered from the Mac, the phone should be quiet and both call directions should use Mac audio. The user should be able to switch from the phone between Kitbridge/Mac, phone earpiece, and phone speaker; when a phone route is selected, phone audio and microphone should handle the call.

## Changes made

### Android app

- Added an ongoing call-audio notification with actions for **Kitbridge / Mac**, **Phone earpiece**, and **Phone speaker**.
- The notification is shown while a SIM call is active and dismissed when the call ends. Listener startup also reconciles its initial call state to clear stale notifications.
- Each action stores the selected route and sends it to the Mac through the paired encrypted link. The internal `CallAudioRouteReceiver` handles the actions.
- Android app-side `AudioManager.setCommunicationDevice` routing was removed from these actions. That did not control the cellular call reliably because Telecom continued to own the active call route.
- Relevant files: `android/app/src/main/java/com/harshkit/phonebridge/Bridge.kt`, `android/app/src/main/AndroidManifest.xml`, and `android/app/build.gradle.kts`.

### Mac app and USB helper

- Route changes now travel from Swift through the audio bridge to the persistent phone-side `app_process` helper. The same helper process holds the Android communication route for the duration of its connection; one-shot route commands lose their route when the process exits.
- While Mac is selected, the helper mutes `STREAM_VOICE_CALL` and the Mac carries call audio. Switching to earpiece or speaker closes the Mac live-audio streams and sets the Android communication device from the persistent helper. Switching back to Mac clears that device route and resumes Mac audio.
- The helper now unmutes the call stream and clears the communication-device override while idle, avoiding a stale mute/route after a call ends.
- Added a route probe and cleanup command to the helper. The rebuilt helper JAR is checked in at `mac/audio/android/helper/phonebridge-helper.jar` and embedded in the Mac audio binary at build time.
- Relevant files: `mac/main.swift`, `mac/audio/bridge/src/main.rs`, `mac/audio/crates/callaudio/src/{session.rs,helper.rs,protocol.rs}`, and `mac/audio/android/helper/src/dev/abin/phonebridge/`.

## Verification completed

- Android debug APK build succeeded with Gradle offline.
- Mac app/audio build succeeded with `SKIP_INSTALL=1 SKIP_TESTS=1 ./build.sh` from `mac/`.
- Both apps were installed; Android install used the USB serial above.
- On USB, the helper route probe reported `ROUTE_MUTE true` and `ROUTE_RESTORED false` after first clearing a stale mute. This confirms the phone call-output mute can be applied and restored by the helper outside a live call.
- Confirmed Android version `1.5.14` / code 21, Mac version `1.5.15`, idle SIM call states, and call-route notification cleared while idle.
- `git diff --check` passed before the changes were pushed.

## Still unverified — do this next

No live cellular call was placed during this work. The full route handoff must still be checked during a real call:

1. Start or answer a call from the Mac and confirm incoming caller audio is heard on the Mac, not the phone earpiece.
2. Speak from the Mac and confirm the other party hears it.
3. Use the Android call notification to select **Phone speaker**, then **Phone earpiece**. Confirm the route changes and the phone microphone is used while Mac audio is stopped.
4. Select **Kitbridge / Mac** on the phone and confirm both call directions return to the Mac.
5. End the call and confirm the phone's call-output mute and route return to their idle state.

Do not restart or reinstall either app during a live call without accounting for the interruption. If route switching fails, collect the Mac `~/Library/Logs/Kitbridge.log`, `adb shell dumpsys audio`, and Android `logcat` around the route action. Check whether the helper emitted `ERROR route:` and whether the phone's `Active communication device` changed. A successful build or route probe is not evidence that the live carrier-call handoff works.

## Build and install locations

- Mac: run `SKIP_INSTALL=1 SKIP_TESTS=1 ./build.sh` from `mac/`; install with `./install-app.sh build/Kitbridge.app` from `mac/`.
- Android: from `android/`, run `./gradlew --offline assembleDebug`; APK is `android/app/build/outputs/apk/debug/app-debug.apk`.
- Install Android over USB with `adb devices -l` to identify its USB serial, then `adb -s <USB_SERIAL> install -r android/app/build/outputs/apk/debug/app-debug.apk` from the repository root.
- The helper JAR must be rebuilt when its Java sources change. Use JDK 17+, Android SDK platform 35 and build-tools 35; D8's minimum API is 31.
