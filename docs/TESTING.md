# Manual and automated verification

## Phase 0 evidence

- [x] Device enumeration: V2437 at `192.168.1.15:5555`, model V2437, Android
  16 / API 36; `com.harshkit.phonebridge` is installed.
- [x] Toolchain: macOS 27.2.1; Xcode 27.2 is installed. The default developer
  directory points to Command Line Tools; setting `DEVELOPER_DIR` to the full
  Xcode developer directory enables the SwiftUI compiler macros.
- [x] Existing Mac SwiftUI logic check: `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer swiftc -D TEST main.swift -o /tmp/Kitbridge-phase0-test && /tmp/Kitbridge-phase0-test --test` → `ok`.
- [x] Mac app bundle: `SKIP_INSTALL=1 SKIP_TESTS=1 ./build.sh` → app compiled and signed without restarting the installed app; running the bundled executable with `--test` → `ok`.
- [x] Mac pairing-key migration: the Swift logic check returned `ok`; the key was readable from the expected Keychain service, was 64 hex characters, and the legacy file was removed only after the Keychain item existed.
- [x] Android debug build: `./gradlew assembleDebug` with JDK 17 and the installed Android SDK → `BUILD SUCCESSFUL`. The build's first run needed `ANDROID_HOME` and the JDK 17 path set explicitly.
- [x] Current Mac app build: `SKIP_INSTALL=1 SKIP_TESTS=1 ./build.sh` → signed app bundle built without restarting the installed app.
- [x] Current Mac logic check: bundled executable `--test` → `ok`.
- [x] Current Android debug build after security UI/notification changes: `./gradlew assembleDebug` → `BUILD SUCCESSFUL`.
- [x] Android camera/mic debug build: `./gradlew assembleDebug` with JDK 17 and CameraX 1.5.2 → `BUILD SUCCESSFUL`.
- [x] Android update installed over Wi-Fi ADB on the paired V2437: installed version reports `1.5.16` / versionCode `23`; call state was idle before update.
- [ ] **Needs physical interaction test:** unlock the V2437, open **Camera & Mic**, grant camera/microphone permissions, start streaming and confirm live preview and mic meter on the Mac. Confirm front/rear, quality, mute, stop, and recovery after disconnect. Device screen was locked during the post-install launch attempt, so capture behavior is not verified yet.
- [ ] **Not implemented / needs Apple developer signing:** select the phone as a system camera in FaceTime/Zoom and as a system microphone. The current UI stream is visible only inside Kitbridge; the required Core Media I/O and AudioDriverKit extensions are not included.
- [x] Physical Wi-Fi reconnect on V2437: re-paired over USB with the Mac's current Keychain key; Mac log recorded an authenticated phone hello (`V2437`, Kitbridge 1.5.10) from `192.168.1.15`, and the phone received 676 contacts. The connection failure was resolved by re-pairing.
- [x] USB fallback on V2437: `setup.sh` reported `ADB reverse tcp:47812 → Mac tcp:47811`; after disabling phone Wi-Fi with USB attached, Mac log recorded an authenticated `V2437`, Kitbridge 1.5.11 hello from `127.0.0.1`. Wi-Fi was restored afterward.
- [ ] **Needs human test:** upgrade the already paired phone, confirm its key is migrated into Android Keystore, then reconnect without re-pairing.
- [x] Camera Extension template is present in the installed Xcode templates.
- [ ] **Needs human test:** place a real carrier call, answer/end from Mac, and
  verify both directions of wireless call audio with the phone not connected
  by USB. Repeat on an unsupported app/device to confirm graceful fallback.
- [ ] **Needs human test:** on the Mac, enable immediate password requirement; with Kitbridge connected, tap **Lock Mac** on Android and confirm it locks and requires authentication. Confirm Android shows success only after Mac reports the result.
- [ ] **Needs human test:** with Kitbridge connected and Android notifications allowed, lock and unlock the Mac; confirm one high-priority Android alert appears within three seconds with both actions. Tap **It was me**, then repeat and tap **Wasn't me, lock**; verify the Mac locks.
- [ ] **Needs human test:** repeat unlock while Android is disconnected, reconnect, and record whether an alert is missed. Current prototype does not queue unlock events while offline.
- [ ] **Needs human test:** install/approve a signed Core Media I/O extension,
  then select its camera in QuickTime or FaceTime.
- [ ] **Needs human test:** install/approve a signed AudioDriverKit device and
  select it as microphone input in a conferencing app.
- [ ] **Needs human test:** pair the phone as a Bluetooth HID device and verify
  whether typing is possible at the awake lock screen; separately test sleep.
  Do not enter or persist a real account password during this feasibility test.

## Remaining project acceptance checks

Add feature-specific automated tests and exact device steps here as each phase
is implemented. No feature is considered verified merely because it compiles.


- [x] Rust call-audio recorder path: `cargo check --manifest-path mac/audio/Cargo.toml` → success.
- [x] macOS app bundle: `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer SKIP_INSTALL=1 SKIP_TESTS=1 ./build.sh` → signed bundle built.
- [x] Android advanced dialer-role implementation: clean `./gradlew assembleDebug` → success (Android Telecom APIs report deprecation warnings).
- [x] `git diff --check` → no whitespace errors.
- [ ] **Needs human test:** enable advanced call controls on V2437, answer and place a real call; verify Mac mute/routing, DTMF tones, hold/resume, add a second number, merge when carrier offers it, and confirm the phone remains usable for incoming calls.
- [x] Android 1.5.17 / versionCode 24 release APK installed over USB on V2437 after the phone reconnected; `dumpsys package` confirmed the version. The phone was idle before install, Kitbridge MainActivity launched, and the app process remained running.
- [ ] **Needs human test:** with a second participant informed and consenting, route a live call through Mac, record, stop, inspect and play the saved WAV; verify stop on hold, route change and hangup.
