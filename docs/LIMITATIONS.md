# Phase 0: feasibility and platform limits

Checked on 6 December 2026 with macOS 27.2.1, Xcode 27.2 installed, and a
Vivo V2437 (Android 16 / API 36) connected to this Mac over wireless ADB.
The selected global developer directory is Command Line Tools; use
`DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer` for SwiftUI builds.

| Feature | Feasibility | Chosen approach | Evidence and risks |
|---|---|---|---|
| Cellular call control | Partial; current app already implements it | Keep the current Bluetooth hands-free call-control path and Android call-state bridge | Existing app code includes call state and controls. A real answer/dial/end acceptance run still needs a human test with a second phone. |
| Call audio on Mac | Partial and device-dependent | Keep the existing wireless ADB audio bridge as an explicitly experimental option; keep normal phone routing available | The V2437 is connected at `192.168.1.15:5555`; the app contains the audio helper and wireless transport. The bridge uses Android call-redirection audio and is not available to every device or app. A live two-way call test is still needed; do not claim it passed from connectivity alone. |
| Lock the Mac from Android | Implemented, not yet verified live | Phone sends an encrypted request; Mac checks that screen locking is enabled and invokes the login framework's `SACLockScreenImmediate` entry point | The login framework is private and can change without notice. No sleep fallback is used because sleeping does not prove a secure lock. First-run immediate-password check and live request still need verification. |
| Detect Mac unlock | Implemented, not yet verified live | Mac observes `com.apple.screenIsLocked` / `com.apple.screenIsUnlocked`, sends events to the paired phone; phone offers “It was me” and “Wasn't me, lock” actions | Notification names are undocumented. Events are not queued while the phone is offline; app reconnect alone does not replay old events. Verify current macOS delivery and notification action behavior before relying on it. |
| Phone camera stream inside Kitbridge | Implemented in this increment; physical camera stream not yet verified | Android CameraX JPEG frames are sent through the existing encrypted paired link; the Mac decodes and displays the latest frame | Android has a Camera & Mic screen with front/rear and quality controls. Preview requires Camera permission and an active Kitbridge connection. The camera stream remains inside Kitbridge and is not available as a selectable FaceTime/Zoom camera. |
| Phone mic level inside Kitbridge | Implemented in this increment; physical audio stream not yet verified | Android AudioRecord PCM chunks use the same encrypted paired link; the Mac computes and displays a live level meter | This is a level meter only. It is not yet a selectable Mac microphone and does not play or route phone audio into conferencing apps. |
| Phone camera as a system Mac camera | Not implemented | Build and sign a Core Media I/O Camera Extension that consumes the phone stream | Apple supports Camera Extensions from macOS 12.3. The repo currently has no extension target. Activation requires a correctly signed extension, entitlements, and administrator approval in System Settings. FaceTime/Zoom validation needs a human test. |
| Phone mic as a system input on Mac | Not implemented | Build and sign an AudioDriverKit virtual input device that consumes the phone stream | Driver entitlements, signing, system approval, and a target-app test are required. The current app does not publish a system input device. |
| Unlock Mac from Android | Disabled | Do not transmit or store a Mac password | Android exposes `BluetoothHidDevice`, but successful lock-screen typing, secure biometric gating, sleep behavior, and policy acceptance are unverified. This is not safe to present as reliable unlock. |

## Current security and scope gaps

- The existing pairing is a fresh X25519 exchange authenticated by a shared
  AES key, followed by AES-256-GCM frames. It is not mutual TLS and pairing is
  not a QR flow.
- The Mac pairing key now migrates into Keychain; the Android app now wraps its
  copy with Android Keystore. Mac migration is verified locally. The already
  paired phone upgrade still needs a live install test before that side is
  considered verified.
- The current Android app has `minSdk = 33`; lowering it to 29 would require
  replacing or adding a compatible X25519 implementation and rechecking the
  crypto path.
- The repository still has no virtual camera/audio extension or call recording.
  The phone-to-Kitbridge preview and mic meter are implemented, while the
  supplied system-camera and system-microphone behavior is not. The Mac lock and phone unlock-alert flows are coded but need live
  end-to-end tests; they rely on undocumented macOS notification/API behavior.
- No call recording or cloud relay is enabled. No recording or alert data is
  sent to a server.

## Platform references

- [Apple: creating a Camera Extension with Core Media I/O](https://developer.apple.com/documentation/coremediaio/creating-a-camera-extension-with-core-media-i-o)
- [Apple: AudioDriverKit](https://developer.apple.com/documentation/audiodriverkit)
- [Apple: installing system extensions and drivers](https://developer.apple.com/documentation/systemextensions/installing-system-extensions-and-drivers)
- [Android: BluetoothHidDevice](https://developer.android.com/reference/android/bluetooth/BluetoothHidDevice)

