# FaceNative Architecture

FaceNative (`com.facenative.android`) is a dedicated, zero-WebView native FaceTime client for Android 13+.

## Layer Diagram

```text
┌────────────────────────────────────────────────────────────────┐
│ Android App (Kotlin + Jetpack Compose, minSdk 33, target 36)   │
│  ├─ SettingsScreen    (iPhone Validation Relay + Apple ID/2FA) │
│  ├─ HomeScreen        (IDS check, Video/Audio call, Call log)  │
│  ├─ CallActivity      (Lock-screen UI, PiP, audio-only mode)   │
│  ├─ TelecomManager    (Self-managed ConnectionService + BT)    │
│  ├─ VideoEncoder      (CameraX Surface -> MediaCodec HEVC/AVC) │
│  ├─ VideoDecoder      (MediaCodec HEVC/AVC -> SurfaceView)     │
│  └─ AudioEngine       (24 kHz mono AudioRecord + AEC / Track) │
└───────────────────────────────▲────────────────────────────────┘
                                │ JNI (NativeBridge / NativeCallback)
                                │  • JSON control/signaling events
                                │  • H.265/H.264 frames and PCM16LE audio
┌───────────────────────────────▼────────────────────────────────┐
│ Rust Core (`facenative_core`, libfacenative_core.so, arm64-v8a)│
│  ├─ auth.rs          (RelayConfig + Apple ID/2FA + IDS reg)    │
│  ├─ signaling.rs     (APNs listener + FTClient call control)   │
│  ├─ media_bridge.rs  (AVSession <-> Annex-B video / PCM audio) │
│  ├─ loopback.rs      (Local Codec/Telecom loopback test mode)  │
│  └─ state.rs         (Plist/JSON persistence + FTMessage map)  │
└───────────────────────────────▲────────────────────────────────┘
                                │
             OpenBubbles/rustpush (SSPL v1, remote-anisette-v3)
      APNs (courier.push.apple.com) + Apple IDS + QuickRelay SRTP
```

## Move a call between devices (experimental)

FaceNative can attempt to **join the existing conversation** on another device. It does not implement [Apple Continuity Handoff](https://support.apple.com/guide/iphone/hand-a-facetime-call-apple-device-iph74e013a95/ios). Both devices can be connected at once. Keep the first call open until the other person confirms audio on the new device. If the new connection fails, close the move panel and continue on the first device.

### iPhone to Galaxy Tab

1. Open the signed-in FaceNative dialer before the call begins so it can receive live join events. Keep the iPhone on the call. Use the same FaceTime address on both devices.
2. Look for **Join ongoing call here** on the Tab. The dialer and open picker recheck local sessions on resume and call events. Confirm the participants and tap **Join muted**. The Tab starts with the camera off and microphone muted. Confirm that you can hear the other person before leaving on iPhone, then unmute on the Tab.
3. If only iPhone rang, tap **Move a call here** and **Show registered addresses**. Compare the exact address used by the caller with the list. These addresses come from saved service registrations. A match does not guarantee delivery. **Recheck local calls** reads the tablet's current session state. It cannot fetch a missed invitation from iPhone. The invitation indicator covers this app process and cannot identify a particular iPhone call.
4. Under **Call diagnostics**, reset the displayed counters before a controlled trial. Notifications counts FaceTime topics reaching the listener. No event includes valid control messages that have no UI event. Joins counts decoded participant joins. Missed counts messages lost to a local broadcast gap. The counters are local, omit addresses and do not query the iPhone. The open picker checks current local evidence every three seconds.

### Galaxy Tab to iPhone

1. If the dialer has multiple registered addresses, choose **Caller ID** to match your iPhone before placing a call. This selection lasts for the current dialer. The native caller must be a currently registered FaceTime handle.
2. On the iPhone check for an existing Join or Switch action for the same conversation. FaceNative cannot force this system UI. If there is no action, stay on the Tab. The app does not invite your whole account or place a replacement call.
3. **Move call** monitors this specific conversation. **Another device joined** means another endpoint for one of the session's own handles was seen. It does not identify a particular handset. Verify actual two-way audio before confirming **Leave here**. The Tab never leaves automatically.

Existing guest invitations remain under **Other joining options**. Creating a link can notify participants. Keep it private, admit only expected guests and never infer identity from a display name. These options are separate from native pickup.

### Received calls and media diagnostics

A visible self-view confirms local encoding only. The in-call button shows stalls after a four-second sample window. Tap the button for cumulative media counts. Incoming audio counts decoded packets, incoming video counts samples delivered to Android, and outgoing counts reflect local sender submissions. None proves speaker output, video rendering or remote delivery. If input stalls, **Refresh media without redialing** republishes local stream selection, refreshes sender routes, announces the current camera state and requests a local key frame. It does not replace an invitation or recreate missing session credentials.

The routing patch retains invitation setup in memory until a matching device allocation exists, preserves an established leg during secondary declines, and guards sender construction against a changed participant set. The bridge follows the selected one-to-one or group streams and replays camera configuration on sender recreation. Network camera frames use HEVC and the 24 kHz native clock. Local loopback and preview use the 90 kHz decoder convention. A working network call still needs a live end-to-end check.

### Other Android devices and Mac

Use the same pickup steps with a second independently registered FaceNative device. For Reims-Go, use **Share FaceTime link** to open the current call in macOS FaceTime. [FaceTime on Mac](https://support.apple.com/guide/facetime/start-or-join-a-call-from-a-facetime-link-fctm2cd42547/mac) can also share a current call link for the reverse direction. Browser admission follows [Apple's Android instructions](https://support.apple.com/en-us/109364).

Native pickup requires a non-ringing session with complete timing data, an active same-account participant on a different device and an active peer. Each active participant needs a recent live join or a matching active description and recent prior join corroborated by a newly received participant snapshot (30 seconds). Missing tokens, local participation, an unconfirmed participant or a terminal event blocks pickup. The four-hour window is local policy. A restored session alone never qualifies. Remote changes can invalidate a selection. Native Apple link admission, transitions from one-to-one to group media, and simultaneous same-account connections require live testing. No device credentials are transferred.

An Android service timeout stops idle listening. A notification offers to reopen FaceNative after timeout, and after boot or update when renewal is scheduled. Opening the app starts listening and the dialer can replace a dead listener when no call is active. Android background limits and network sleep still apply. See [the research baseline](HANDOFF-RESEARCH.md) for unresolved platform limitations.

## Intermittent iPhone relay trial

This setup is experimental. A relay check confirms a version response, not a working Apple registration. [OpenBubbles documents the need for the iPhone to be available for unexpected renewals](https://openbubbles.app/docs/renewal.html). There is no guaranteed offline window. Keep a working alternative for important calls.

1. On the iPhone 6 running iOS 12.5.8, check that Amethyst is active. [Amethyst requires reactivation after a reboot](https://ios.cfw.guide/installing-amethyst/). For a rootful installation, the [legacy release](https://github.com/OpenBubbles/relayserver/releases/tag/0.0.2) identifies the **iphoneos-arm** package for iOS 10–14. Check the developer and package before installing software with elevated privileges. Keep music and account settings unchanged. Use Wi-Fi for the initial test.
2. On Android, open FaceNative and allow notifications. The [legacy provider](https://github.com/OpenBubbles/relayserver/blob/0.0.2/src/main.rs) connects out to a bridge. The shipped default is `https://registration-relay.beeper.com`. The iPhone Wi-Fi address and the WebSocket provider URL do not work as the Android bridge address. Only use a bridge you trust. The bridge receives the code and any supplied bridge token.
3. Enter the registration code from your own relay privately in FaceNative. [The upstream client](https://github.com/OpenBubbles/openbubbles-app/blob/eed1b6332efbb17adbf5ebfa2263ad770169f75e/lib/app/layouts/setup/pages/rustpush/hw_inp.dart#L121-L146) also uses a provider access token. The default Beeper bridge rejects requests without an access token (HTTP 401, checked 2026-12-20), so the registration code alone is not enough there. The token embedded in the upstream client was not issued for FaceNative. For the self-hosted bridge in `C:\Projects\facenative-bridge`, follow its README and leave the token empty. Put its `config.json` on the iPhone before installing the relay. Elsewhere, use only an access token issued to you for this bridge. If access fails, stop before account sign-in. Never paste account passwords, verification codes or tokens into chat.
4. Tap **Connect Validation Relay**. After a successful response, complete Apple sign-in and verification on Android. This build registers the account's FaceTime services. It does not activate an Android SIM number. Device keys are saved as an encrypted store protected by Android Keystore. Relay configuration, including bridge credentials, and other account state remain in app-private files. App backups are disabled.
5. Open the dialer settings. Record the displayed registration and renewal times, and confirm the push connection. **Check relay availability** only asks for version information. First establish working incoming and outgoing calls with a consenting peer while both devices are online.
6. For a short trial, disconnect only the spare iPhone from Wi-Fi while Android stays online. Check relay availability again. Record the elapsed time, push status, and call results. Reopen FaceNative on Android to check identity restore. Reconnect well before the scheduled renewal, or immediately on a warning. If automatic renewal fails, use **Retry renewal now** when the relay is back. Confirm a later registration timestamp and a new scheduled renewal. Avoid repeated sign-ins.

Reminders target one hour before renewal or one quarter of a shorter registration interval, whichever is less. Inexact alarms may arrive late. Boot restores the reminder only. Open FaceNative after restarting Android. Background availability is still limited by the existing [dataSync service timeout](https://developer.android.com/develop/background-work/services/fgs/timeout). A missed call alone does not prove the iPhone was needed.

## Local Loopback Test Mode (No iPhone Needed)

Tap **Loopback Video** on the dialer and speak for several seconds. Expect one full-screen decoded image, changing Mic and Playback percentages, and an audible echo after about 400 ms plus normal device and codec latency. Headphones reduce feedback. Mute should silence the echo. Flip the camera, then end and repeat to check stream teardown.

The percentages measure PCM peak amplitude at capture and after writing decoded samples to AudioTrack. They do not confirm physical speaker output. A moving Mic level with zero Playback suggests a failure after capture. Both moving with silence points to output routing or volume. The app keeps delayed test audio in memory only.

The test exercises these components.
- `TelecomManager` / self-managed `ConnectionService` incoming & outgoing call lifecycle
- Lock-screen `CallActivity` and Picture-in-Picture (`onUserLeaveHint`)
- `CameraX` → hardware `MediaCodec` H.265/H.264 encode → JNI → Rust loopback → JNI → `MediaCodec` decode → `SurfaceView`
- `AudioRecord` (MIC for local tests with optional echo cancellation) to JNI, Rust AAC-ELD encode and decode, JNI and `AudioTrack`. Network calls retain VOICE_COMMUNICATION and optional echo cancellation and noise suppression.
- Periodic keyframe request (`RequestKeyFrame`) control loop every 150 frames (~5s at 30fps)

One CameraX Preview supplies the requested dimensions to the encoder. Network video calls decode the same encoded frames locally for self-view. Loopback renders only the returned stream. CameraX releases each encoder surface through the [SurfaceRequest result callback](https://developer.android.com/reference/androidx/camera/core/SurfaceRequest). Decoder configuration is retained during surface changes within the same call.

## One-to-one microphone wire format

Android feeds 480 samples of mono PCM16LE per JNI call, accumulating short reads. Muting replaces the entire block with silence. The Rust encoder uses FDK AAC-ELD at 24 kHz and 32 kbps, without SBR. Each RTP payload 104 contains an unsigned byte length and a raw access unit. The 24 kHz clock advances 480 ticks per transmitted frame. The receiver also accepts bundled units.

The existing microphone offer includes both AAC and EVS. For incoming payload 108, a separate decoder handles EVS Primary compact frames, length-prefixed units and header-full packets. A low-pass filter converts its 48 kHz output to the same 24 kHz PCM playback format. AMR-WB IO, screen audio (101) and group mixing are outside this path. Local loopback exercises the AAC path. The synthetic reference vectors are under `rust/audio/tests/data`.

## Diagnostics (Logcat)

```powershell
adb logcat -s FaceNativeCore NativeBridge FaceNativeRepo FTConnectionService FaceNativeConnection VideoEncoder VideoDecoder AudioEngine
```

## License Note

`third_party/rustpush` (`OpenBubbles/rustpush`) is licensed under **SSPL v1**.
