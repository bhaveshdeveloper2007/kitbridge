# Engineering decisions

## 2026-12-06: extend Kitbridge rather than replace it

The supplied prompt's Mac + Android product maps to this repository: it already
has a SwiftUI Mac app and Kotlin Android app with working call, notification,
contact, clipboard, and encrypted local-network features. Keep this codebase as
the implementation target and preserve those user-tested flows. The adjacent
`PhoneBridge` folder is a separate Tauri upstream project and is not part of
this change.

## 2026-12-06: choose conservative fallbacks for privileged features

- Keep cellular call audio as an experimental, device-dependent feature; do not
  make audio routing mandatory to use call controls.
- Implement an experimental encrypted Mac lock/unlock flow using the observed
  system notification names and `SACLockScreenImmediate`; label it unverified
  because the API is private and the end-to-end path has not been exercised.
- Build camera and microphone integration as signed system extensions; never
  present a preview or mock waveform as a registered system device.
- Keep remote Mac unlock disabled until the Bluetooth HID path and its security
  properties are proven. Never transmit a Mac account password.
- Keep call recording off until the recording indicator, consent notice,
  storage, playback, and reconnect behavior are implemented and verified.

## 2026-12-06: preserve the current platform floor initially

The current Android cryptographic exchange uses the platform XDH/X25519
provider and the app's `minSdk` is 33. Keep API 33 as the minimum for this
increment rather than silently weakening or replacing its pairing crypto to
match the prompt's API 29 target. Revisit only with a tested crypto provider.

## 2026-12-06: protect the existing pairing key without changing the wire protocol

Store the Mac pairing key in the macOS Keychain and wrap the Android copy with
a non-exportable Android Keystore AES-GCM key. Import legacy keys once and keep
the existing X25519/AES-GCM handshake unchanged, so the already-paired phone
can reconnect after the app update. Test the data-preserving upgrade on a
physical phone before calling it verified.

## 2026-12-06: align new UI with supplied PhoneLink mockups

Use the supplied dark palette, mint status color, rose/red destructive actions,
sidebar navigation, and 44 px minimum interactive controls for any new screens.
Existing app labels and navigation should remain understandable to users during
the transition.

## 2026-12-06: keep local-network transport and add a wired fallback

Keep the existing encrypted TCP session for Wi-Fi. For a USB cable, use ADB's
reverse-tcp tunnel to the same Mac listener, and try it after the normal Wi-Fi
address. Expire queued Mac security actions after 60 seconds so a delayed
reconnect cannot unexpectedly lock the Mac in response to an old tap.

## 2026-12-07: add an encrypted in-app phone camera and microphone preview

- Use CameraX and AudioRecord in a user-started Android foreground service; send JPEG frames and PCM chunks through the existing encrypted pairing session.
- Display the latest decoded frame and microphone level in Kitbridge on the Mac. Do not claim Zoom/FaceTime camera or system-microphone support until the separate Apple system extensions are implemented, signed, approved, and tested.
- Use CameraX 1.5.2 to keep the build compatible with the repo's Android API 35 compile SDK without adding a new SDK platform/license requirement.



## 2026-12-07: use Android Telecom for optional advanced call controls

- Add a user-selected `ROLE_DIALER` / `InCallService` path. Keep the existing
  notification and basic-call route available unless the user selects Kitbridge
  as their phone app. Publish only Telecom capabilities the current call reports.
- Add call controls for DTMF, hold/resume, second-call placement and conference
  merge; carrier/network support remains call-specific. Include a phone-side call
  screen and ringtone for the selected-dialer path.
- Add explicit local WAV call recording on Mac audio only, preceded by a notice
  to inform participants and obtain consent. Stop recording on route change or
  call end; do not upload recordings.
