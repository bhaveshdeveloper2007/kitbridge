# Phase 0: feasibility and platform limits

Checked on 6 December 2026 with macOS 27.2.1, Xcode 27.2 installed, and a
Vivo V2437 (Android 16 / API 36) connected to this Mac over wireless ADB.
The selected global developer directory is Command Line Tools; use
`DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer` for SwiftUI builds.

| Feature | Feasibility | Chosen approach | Evidence and risks |
|---|---|---|---|
| Cellular call control | Partial; current app already implements it | Keep the current Bluetooth hands-free call-control path and Android call-state bridge | Existing app code includes call state and controls. A real answer/dial/end acceptance run still needs a human test with a second phone. |
| Call audio on Mac | Partial and device-dependent | Keep the existing wireless ADB audio bridge as an explicitly experimental option; keep normal phone routing available | The V2437 is connected at `192.168.1.15:5555`; the app contains the audio helper and wireless transport. The bridge uses Android call-redirection audio and is not available to every device or app. A live two-way call test is still needed; do not claim it passed from connectivity alone. |
| Lock the Mac from Android | Not yet verified | Do not expose as working until a lock action is tested with the Mac's immediate-password setting checked | `pmset displaysleepnow` sleeps the display and is not itself proof of an immediate secure lock. A live lock test can disrupt the user's session, so it is documented for manual verification. |
| Detect Mac unlock | Plausible, not yet verified on this OS | Prototype notification observation plus a state-query fallback; manually verify lock/unlock events | Apple documents `DistributedNotificationCenter`, but the specific lock notification names are undocumented. Delivery and payload must be measured on the target macOS release. |
| Phone camera as a Mac camera | Technically supported by macOS, not implemented here | Build a Core Media I/O Camera Extension and receive encoded phone video over the local link | Apple supports Camera Extensions from macOS 12.3, but this repo has no Xcode project or extension target. Activation requires a correctly signed extension, entitlements, and administrator approval in System Settings. FaceTime/Zoom validation needs a human test. |
| Phone mic as a system input on Mac | Possible with a system audio driver, not implemented here | Evaluate AudioDriverKit for a virtual input device; do not label app playback as a system microphone | Apple provides AudioDriverKit and Audio Server Plug-in paths. Driver entitlements, signing, system approval, and a target-app test are required. The current app only routes supported call audio to the Mac; it does not publish a system input device. |
| Unlock Mac from Android | Experimental and not approved for delivery | Keep disabled; do not transmit or store a Mac password | Android exposes `BluetoothHidDevice`, but successful lock-screen typing, secure biometric gating, sleep behavior, and policy acceptance are unverified. This is not safe to present as reliable unlock. |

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
- The repository has no virtual camera/audio extension, call recording,
  Android-to-Mac lock flow, or unlock-alert flow yet.
- No call recording or cloud relay is enabled. No recording or alert data is
  sent to a server.

## Platform references

- [Apple: creating a Camera Extension with Core Media I/O](https://developer.apple.com/documentation/coremediaio/creating-a-camera-extension-with-core-media-i-o)
- [Apple: AudioDriverKit](https://developer.apple.com/documentation/audiodriverkit)
- [Apple: installing system extensions and drivers](https://developer.apple.com/documentation/systemextensions/installing-system-extensions-and-drivers)
- [Android: BluetoothHidDevice](https://developer.android.com/reference/android/bluetooth/BluetoothHidDevice)

