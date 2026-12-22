# Test build: what an iPhone sends for drawing and control

Status: BUILT. Installed on SM-G991U 2026-12-22 14:17, listener started. Needs one real call with an iPhone.

Goal: one call that shows whether we can reach the channel Apple uses for drawing and control on a shared screen. Drawing, control, reactions and memoji themselves are out of scope.

- `rustpush/src/facenative_shareplay.rs` (new): the screen sharing activity, the relay request, and logging that hides people, links, keys and tokens.
- `rustpush/src/facetime.rs`: every call message (command 242) and every QuickRelay push without a roster is logged at info. Unknown fields are shown, not dropped. `add_activity` (commented out) became `announce_screen_share` / `end_screen_share`.
- `rustpush/src/ids/link.rs`: `GlobalLink::request_plugin`, one `PluginControl` request.
- `rust/src/signaling.rs` `announce_screen`, called from `engine.rs` once the share runs. Failures are only logged.
- Guesses, to be settled by the call: operation 1 means register; `should_associate_scene` true; the withdrawal message repeats the activity.
- Included from before: smeared peer video fix (`rustpush/src/avconference.rs`, `media_bridge.rs`, `VideoDecoder.kt`, `CallMediaController.kt`, `VideoBufferTest.kt`). Not proven on a call.
- To read after the call: `Call message`, `SharePlay`, `SharePlay channel`, `QuickRelay push without a roster`, `Incoming video damaged`, `Decoder dropped frame`.
- Privacy: the contents of activities and unknown fields are logged on purpose, so the device log may hold phone numbers or addresses. Do not share it raw.
- The tests are in `rust/src/shareplay_tests.rs`: the test target of `rustpush` itself does not compile, because files its APNs proxy test includes are not in the checkout.

Verification, from `C:\Projects\facenative-android`, all exit 0:
- `scripts/build-rust-android.ps1`, then `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` in `rust/`. ARM64 native tests on SM-X520: 46/46, 6 of them new.
- `gradlew --offline testDebugUnitTest lintDebug` in `android/`: 63 tests, 0 failures.
- `gradlew --offline assembleDebug` in `android/`: APK `c3a0f923`.
- All six `scripts/rustpush-*.patch` files pass `git apply --reverse --check` in `third_party/rustpush`.

# Sound of an incoming screen share, and one clock for outgoing media

Status: BUILT. Installed on SM-X520 2026-12-22 01:18. Needs a real call in both directions.

- Sound (cause proven in code): payload 101 reached `ChannelType::Aac48 => {}` and was discarded. `rust/audio/src/share.rs` (new) decodes it as AAC-ELD at 48 kHz, working out mono or stereo from the stream; `media/ShareSoundPlayer.kt` (new) plays it. The packet format is inferred from sizes and timestamps, not yet seen decoded in a call.
- Slow outgoing share (suspected cause): screen timestamps started at 0 when sharing began, while the camera was already about 49 s ahead. The peer's own phone counts all its streams from one zero. `CallClock` in `media/VideoEncoder.kt` now gives camera and screen the zero of the microphone; `push_audio_pcm` counts from the first captured frame.
- To check on a call: `Share sound packet` (pcm= not an error) and `Share sound channels` log lines, and whether a shared reel moves on the other phone.

Verification, from `C:\Projects\facenative-android`, all exit 0:
- `scripts/build-rust-android.ps1`, then `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` in `rust/`. ARM64 native tests on SM-X520: 36/36.
- `cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked`: 12/12.
- `gradlew testDebugUnitTest lintDebug assembleDebug` in `android/`: 59 tests, 0 failures, 0 lint errors. APK `ecfd1e23`. `rustpush` not changed.

# Fix slow outgoing screen share (one-to-one rate control)

Status: DONE, but not the cure. Installed on SM-X520 2026-12-22; on the next call the outgoing share was still slow.

- Evidence (call of 2026-12-21 23:30): the video target climbed to 9920 kbps while about 1.5-3 Mbps was sent (encoders cap at 3.8 Mbps), so four cuts in a row changed nothing while the delay reached 1.7 s. It then fell to 802 kbps and stayed there for a minute.
- The freeze of the peer's video and screen in the same call was a stall on the direct path or on the peer's side: round trips to the peer rose by up to 5.8 s while the relay stayed at 21-34 ms over the same Wi-Fi. Not fixable in the app.
- `third_party/rustpush/src/facenative_rate.rs` (new, with 6 tests): the target may not climb past 1.5x of what is really sent (free up to 1949 kbps); a standing queue of 0.5 s in two separate measurements cuts without loss, down to 802 kbps at most.
- `third_party/rustpush/src/avconference.rs`: uses those rules, counts sent picture bytes, blocks climbing while the queue is high, and does not start or restart the long backoff for such a cut. A queue still growing at a low rate keeps the old behaviour on purpose: the link may really be that small.
- `scripts/rustpush-rate.patch` (new, LF) carries both files and is applied last by `scripts/build-rust-android.ps1`.

Verification, from `C:\Projects\facenative-android`, all exit 0:
- `scripts/build-rust-android.ps1`, then `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` in `rust/`.
- ARM64 native tests on SM-X520: 36/36. Audio host tests: 5/5. All six patches reverse-check.
- `gradlew testDebugUnitTest lintDebug assembleDebug` in `android/`: 53 tests, 0 failures, 0 lint errors. APK `25680993`.

# Fix black incoming screen share (H.264 payload 126)

Status: DONE. Installed on SM-X520 2026-12-21 23:27. Confirmed by the user on a real call at 23:30.

- Cause (proven in code, not yet seen in a call log): the screen group offers payload 126 first, but no receive table knew it, so every packet on it was dropped while `StreamGroupState` still opened the view.
- `third_party/rustpush/src/facenative_media.rs`: `base_payload` maps 126 to 123, used by `looks_like_rtp_media_packet`. New test `receives_the_alternate_h264_payload_offered_for_screen_sharing`.
- `third_party/rustpush/src/avconference.rs`: the three payload tables use `base_payload`, `group_features` includes 126, and a `Receiving stream N payload P` log line was added.
- `scripts/rustpush-call-routing.patch` re-synced. `facenative_media.rs` is untracked in the checkout and carried by no patch.

# Fix incoming black video (QR transition header strip) & outgoing U1 edge smearing (CR rect)

Status: BUILT. Installed in place on SM-X520 2026-12-21 19:05 (`SHA-256 9EEC3B77826760A522D1A24FBA7DE68289D28F81EDBF4F252FB87D4730675248`). Listener started 19:05:58 (`PID 29281`, `Reregistering in 3813465 seconds`, `Started APNs FaceTime signaling listener`). No calls or camera/mic capture initiated. Live two-way video confirmation pending next test call.

Changes:
- `third_party/rustpush/src/facenative_media.rs`: added `looks_like_rtp_media_packet` (checks RTP v2 `0x80`/`0x90`, FaceTime payload types `100|101|104|107|108|123`, known extension prefixes `0x82|0x8d|0x8c|0xbe`, and valid extension length) + unit test `detects_direct_rtp_media_packets_without_matching_transition_tables`.
- `third_party/rustpush/src/ids/link.rs`: avoided skipping 16 bytes or forcing `parse_loose_body` when `has_transition_streams` is set without `transition_stream_count` on direct RTP media packets (previously truncated every incoming iPad IDR/`ImageDescription` packet and its NACK retransmissions); guarded `packet_length` slice bounds.
- `third_party/rustpush/src/avconference.rs`: changed `mod facenative_media` to `pub(crate) mod facenative_media` and fixed hardcoded U1 crop rect `("CR", vec![0x65, 0x43, 0x00, 0x00])` → `("CR", vec![0x00, 0x00, 0x00, 0x00])` (eliminates ~8% left and ~18% bottom pixel smearing seen on iPad).
- `rust/src/media_bridge.rs`: added `video_cfg_in` tracking, `info!` logs on first incoming video config & sample `#0`, forced keyframe retry (`fir_type=4`, up to 6× every 2s while awaiting remote config), and `StreamGroupState` group-1 keyframe request.
- `scripts/rustpush-call-routing.patch`: re-synced cleanly (40,410 bytes, pure LF, `cr_bytes=0`, strictly separate from `scripts/rustpush-audio.patch`).

### Verification

Run from `C:\Projects\facenative-android` unless noted. All final checks exited 0:
- Patch & LF hygiene: `cr_bytes=0` on both patches and `facenative_media.rs`, `avconference.rs`, `facetime.rs`, `ids/link.rs`; `apply --reverse --check` passed for both patches with `-c core.autocrlf=false`; `git diff --check` exited 0.
- Host audio tests: `cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked` → 5/5 passed.
- ARM64 Rust build + test compile: `. .\scripts\build-rust-android.ps1` + `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` → exit 0, 0 warnings in `facenative_core`, 326 rustpush warnings (first build failed on module visibility `crate::facenative_media`, fixed via `pub(crate) mod facenative_media`).
- SM-X520 ARM64 native tests (temp binary removed): 24/24 passed (0.01s), including `detects_direct_rtp_media_packets_without_matching_transition_tables`.
- Android Gradle (`android/`, JDK 21): `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug` → exit 0 (42/42 JVM tests up-to-date from prior run, lint `0 errors, 44 warnings`, APK packaged with new `.so`).
- Packaging: `apksigner.bat verify --print-certs` exit 0, `zipalign.exe -c -P 16 4` exit 0, `.so` SHA-256 matched (`8C70980867B71D27D645CCBE706107A4F07A57D9331BB9DBF4277BF8F245C7FF`).
- Device install & health: `adb -s <tablet-serial> install -r` → `Success`; `PID 29281` logged `Loaded libfacenative_core.so`, `FaceNativeEngine initialized`, `Reregistering in 3813465 seconds`, `Started APNs FaceTime signaling listener` with zero crashes or `6005`.

# Tablet orientation controls & dynamic camera rotation

Status: BUILT. Installed in place on SM-X520 2026-12-21 17:36 (`SHA-256 7D244883A7B0F90648719EA88A1E81EB8D08579697E12B846E693E5260B1D402`). Listener started 17:36:34 (`PID 13867`, `Reregistering in 3818829 seconds`, `Started APNs FaceTime signaling listener`). No edits to `third_party/rustpush` or `scripts/rustpush-*.patch`. Live call orientation verification remains pending next call; no calls, camera, or mic tests were initiated.

Changes:
- `rust/src/media_bridge.rs`: added `degrees_to_rotation`, shared `camera_status: Arc<Mutex<FTVideoCameraStatus>>`, copied onto `VideoSender.camera_source` in `refresh_routes`, replaced hardcoded `VideoRotation::Rotate90Deg` in `announce_media_controls`, added `sync_camera_orientation`, and added `maps_degrees_to_rotations_round_trip`.
- `rust/src/signaling.rs`, `rust/src/signaling/moves.rs`: stored shared `camera_status` on `SignalingManager`, passed into all 3 `MediaBridge::attach` call sites, and added `set_video_orientation`.
- `rust/src/engine.rs`, `rust/src/lib.rs`: added `loopback_rotation_deg`, `set_video_orientation`, JNI `nativeSetVideoOrientation`, and removed unused `debug` import warning.
- `android/.../core/OrientationPrefs.kt` (new): added `CallScreenOrientation`, `CameraOrientationMode`, `OrientationSettings`, `OrientationPreferences`, `surfaceRotationToDegrees`, `computeAutoCameraRotationDeg`, `resolveOutgoingRotationDeg`, `rotateClockwiseStep`, and `computePipAspectRatio`.
- `android/.../core/NativeBridge.kt`, `media/VideoEncoder.kt`, `media/CallMediaController.kt`, `core/FaceNativeRepository.kt`: wired camera sensor metadata + display rotation + persisted preferences to live `nativeSetVideoOrientation` and `localVideoLayout` `StateFlow`.
- `android/.../ui/CallActivity.kt`, `ui/OnboardingScreen.kt`, `MainActivity.kt`: added `DisplayManager.DisplayListener` (catches 180° flips), `requestedOrientation` control, dynamic self-view PiP size + `TextureView` rotation/mirror/crop transform, dynamic PiP aspect ratio, in-call Orientation panel (`Auto`/`Landscape`/`Portrait` screen + `Auto`/`0°`/`90°`/`180°`/`270°` + `Rotate +90°`), and Settings `Call Orientation` card.
- `android/app/src/test/kotlin/com/facenative/android/OrientationPrefsTest.kt` (new): added 5 unit tests covering SM-X520 geometry, overrides, clockwise step, storage round-trip, and PiP aspect ratio clamping.

### Verification

Run from `C:\Projects\facenative-android` unless noted. All checks exited 0:
- `third_party/rustpush`: zero new edits (existing patches unchanged; `git -C third_party/rustpush diff --stat` reported the 8 previously patched files).
- Host audio tests: `cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked` → 5/5 passed.
- ARM64 Rust build + test compile: `. .\scripts\build-rust-android.ps1` + `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` (4m12s total, 0 warnings in `facenative_core`, 326 rustpush warnings).
- SM-X520 ARM64 native tests (temp binary removed): 23/23 passed (0.01s), including `maps_degrees_to_rotations_round_trip`.
- Android JVM tests + lint + debug APK (`android/`, JDK 21): `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug` → 42/42 passed (0 failures/errors/skips), lint `0 errors, 44 warnings`, APK built.
- Packaging: `apksigner.bat verify --print-certs` exit 0, `zipalign.exe -c -P 16 4` exit 0, `.so` SHA-256 matched (`7DCFBE083F74D68D49E0DF7FFD5537B4C78941BAAD9BA7A28AA55019935CE215`).
- Device install & health: `adb -s <tablet-serial> install -r` → `Success`; `PID 13867` logged `Loaded libfacenative_core.so`, `FaceNativeEngine initialized`, `Reregistering in 3818829 seconds`, `Started APNs FaceTime signaling listener` with zero crashes or `6005`.

# Outgoing FaceTime video fixes (SSRCs, U1 controls, HvccDescription, FEC, PTS)

Status: BUILT. Installed in place on SM-X520 2026-12-21 16:36:11 (`SHA-256 F9287AF244A77312F0317A1C5D34A057FFDA057A135DCBA4E8B65DD4F1140414`). Listener started 16:36:13 (`PID 1264`, `Reregistering in 3822450 seconds`, foreground service `0x00000001`). Live two-way video display on the remote iPhone remains unverified until the next test call; no calls, camera, or mic tests were initiated.

Changes:
- `third_party/rustpush/src/facenative_media.rs`, `src/avconference.rs`, `scripts/rustpush-call-routing.patch`:
  - Added `hevc_sps_profile_tier_level` and derived `HvccDescription` profile/compatibility/constraint/level fields from the real HEVC SPS instead of hardcoding Level 4.0 (`0x78`).
  - Synced `mediav1.audio_settings.rtp_ssrc` and `mediav1.video_settings.rtp_ssrc` in `AVConfig::avc_data()` to `audio_group.u1_ssrc` and `video_group.u1_ssrc`.
  - Fixed `VideoSender::send_video_frame()` FEC chunk parity sizing (`match group.len()` instead of `match payloads.len()`) and `wrapping_sub` on parity sequence number.
- `rust/src/media_bridge.rs`: added `announce_media_controls` to send `RateControl` (`VCRateControl`), `StreamGroupState`, `DeviceOrientation(Rotate90Deg)` (when video enabled), and `GenerateKeyFrame` on U1 connect and `refresh_media`; added rate-limited `info!`/`warn!` outgoing video diagnostics (first config, first 3 frames, every 150th frame, dropped-frame warnings when `video_sender` is `None`).
- `rust/src/engine.rs`: escalated `push_video_frame` errors from `debug!` to `warn!`.
- `android/.../media/VideoEncoder.kt`: added `VideoTimestampNormalizer` to rebase `CLOCK_BOOTTIME` PTS to 0 with monotonic zero-PTS/backward-PTS fallback and logged first config + first 2 encoded frames.
- `android/app/src/test/kotlin/com/facenative/android/VideoBufferTest.kt`: added `normalizesBootTimeAndFallbackVideoTimestamps`.

### Verification

Run from `C:\Projects\facenative-android` unless noted. All checks exited 0:
- Patch & diff hygiene: `git -C third_party/rustpush diff --check -- src/facetime.rs src/avconference.rs src/ids/link.rs`; `rustpush-audio.patch` and `rustpush-call-routing.patch` (690 lines, pure LF, `cr_bytes=0`) reverse-apply cleanly with `-c core.autocrlf=false`; `rustpush-facetime.patch`, `rustpush-pushid.patch`, `rustpush-signin.patch` reverse-apply cleanly with default autocrlf.
- Host audio codec tests: `cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked` → 5/5 passed.
- ARM64 Rust build + test compile: `. .\scripts\build-rust-android.ps1` + `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` (5m04s combined, 326 rustpush warnings, 1 unused `debug` import warning in `rust/src/engine.rs`).
- SM-X520 ARM64 native tests (temp binary removed): 22/22 passed (0.01s), including `parses_hevc_sps_profile_tier_level`.
- Android JVM tests + lint + debug APK (`android/`, JDK 21): `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug` → 37/37 passed (0 failures/errors), lint succeeded (0 errors), APK built.
- Packaging: `apksigner verify --print-certs` exit 0, `zipalign -c -P 16 4` exit 0, `.so` byte-equal (`29,825,088` bytes, `SHA-256 30B64325707A546D8E9C7DB14CB3C657B02D632F72DC222B7AE2ABC8846F6262`).
- Device install & health: `adb -s <tablet-serial> install -r` matched SHA-256; `CAMERA` and `RECORD_AUDIO` granted; `PID 1264` running foreground service `0x00000001`; `logcat` showed `Reregistering in 3822450 seconds` and `Started APNs FaceTime signaling listener` with no `6005` or panics.

# Pre-call interop hardening (RED-EVS, IDS link, HEVC encoder, TextureView)

Status: BUILT. Installed in place on SM-X520 2026-12-21 15:55:06 (`SHA-256 D97AE98DE1E9EAABC16850B47A7D004EAC09E5934F973E81CBFC2C41C373405D`). Listener started 15:55:09 (`PID 25971`, `Reregistering in 3824914 seconds`, foreground service `0x00000001`). Both package and UID `USE_FULL_SCREEN_INTENT` are `allow`. Live two-way calling remains unverified; no calls, camera, or mic tests were initiated.

Changes:
- `third_party/rustpush/src/facenative_media.rs`, `src/avconference.rs`, `scripts/rustpush-call-routing.patch`: added `red_audio_frame_count` so RED-wrapped compact/header-full EVS audio (PT 108) never triggers a divide-by-zero panic during unfolding.
- `third_party/rustpush/src/ids/link.rs`, `scripts/rustpush-call-routing.patch`: resolved omitted `participant_id` in `handle_ids` to the sole active peer, replaced `.expect()` panics in `handle_ids` with `PushError::BadMsg` / warnings, and replaced `avc.send_datagram(...).expect(...)` in `send_relay` with a logged warning.
- `android/.../media/VideoEncoder.kt`: try `KEY_MAX_B_FRAMES = 0` + `HEVCProfileMain` with clean fallback to base format.
- `android/.../media/VideoDecoder.kt`, `CallMediaController.kt`, `CallActivity.kt`: added output size extraction on `INFO_OUTPUT_FORMAT_CHANGED`, `computeAspectFitTransform`, `remoteVideoLayout` `StateFlow`, and switched remote/local views to `TextureView` with `Matrix` rotation/aspect-fit transform.
- `android/app/src/test/kotlin/com/facenative/android/VideoBufferTest.kt`: added aspect-fit/rotation and zero-size guard tests.

### Verification

Run from `C:\Projects\facenative-android` unless noted. All checks exited 0:
- Patch & diff hygiene: `git -C third_party/rustpush diff --check -- src/facetime.rs src/avconference.rs src/ids/link.rs` and `--reverse --check` on all 5 `scripts/rustpush-*.patch` files.
- Host audio codec tests: `cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked` → 5/5 passed (0.35s).
- ARM64 Rust build + test compile: `. .\scripts\build-rust-android.ps1` + `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` (9m56s combined, 326 rustpush warnings).
- SM-X520 ARM64 native tests (`--test-threads=1`, temp binary removed): 21/21 passed (0.02s).
- Android JVM tests + lint (`android/`, JDK 21): `.\gradlew.bat testDebugUnitTest lintDebug` → 36/36 passed (0 failures/errors/skips), lint 0 errors, 43 warnings.
- Packaging: `.\gradlew.bat assembleDebug`, `apksigner verify`, `zipalign -c -P 16 4`, and byte-for-byte check of `lib/arm64-v8a/libfacenative_core.so` (29,803,536 bytes) across APK, `jniLibs`, and `rust/target`.
- Device install & health: `adb install -r` matched SHA-256; all permissions retained; `USE_FULL_SCREEN_INTENT` is `Uid mode: allow | allow`; `logcat` showed `Loaded libfacenative_core`, `Reregistering in 3824914 seconds`, `Started APNs FaceTime` with no `6005` or panics.

# Pre-test hardening for two-way FaceTime video and control routing

Status: BUILT. Installed in place on SM-X520 2026-12-21 15:24:50 (`SHA-256 8153AA1872B13DB9C37480BC7009813D5FFE8CC27873F00D14C0E25DA8B6C80C`). Listener started 15:24:54 (`PID 19825`, `Reregistering in 3826729 seconds`, foreground service `0x00000001`). Bridge reports `registration_relay_provider_websockets 1`. Live two-way calling remains unverified; no calls, camera, or mic tests were initiated.

Changes:
- `third_party/rustpush/src/facenative_media.rs`, `src/avconference.rs`, `scripts/rustpush-call-routing.patch`: added `control_owner` so 1-to-1 QuickRelay SFrame control messages with omitted `participant_id` resolve to the sole active peer (still verified against `participant_session_ids`, MKM, and SFrame AES-GCM).
- `rust/src/media_bridge.rs`: added `prepare_hevc_frames` to cache/re-attach HEVC `ImageDescription` on IRAP keyframes (stripping duplicate inline VPS/SPS/PPS), requested local keyframes on `refresh_video` reset, announced `StreamGroupState` and sent `GenerateKeyFrame` on initial peer activation and `refresh_media`.
- `rust/src/signaling.rs`: added a 30s timeout to `ft.join` in `answer_call` and dropped `ft.state.write()` before `MediaBridge::attach`.
- `android/.../media/VideoDecoder.kt`, `CallMediaController.kt`: added `PendingVideoBuffer`, `isKeyFrameAnnexB`, and `rtpTicksToUs` (24 kHz network clock, 90 kHz loopback/self-view) to stash early remote frames until start/surface attach without losing the keyframe GOP.
- `android/.../media/AudioEngine.kt`: treat transient `0`-byte `AudioTrack.write` returns as skipped frames instead of fatal call failures.
- `android/.../core/FaceNativeRepository.kt`: explicitly request `AudioRoute.SPEAKER` on Telecom when a video call becomes active on speaker.
- Added `android/app/src/test/kotlin/com/facenative/android/VideoBufferTest.kt`.

### Verification

Run from `C:\Projects\facenative-android` unless noted. All checks exited 0:
- Patch & diff hygiene: `git -C third_party/rustpush diff --check -- src/facetime.rs src/avconference.rs src/ids/link.rs` and `--reverse --check` on all 5 `scripts/rustpush-*.patch` files.
- Host audio codec tests: `cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked` → 5/5 passed (0.17s).
- ARM64 Rust build + test compile: `. .\scripts\build-rust-android.ps1` and `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` (11m29s combined, 326 rustpush warnings).
- SM-X520 ARM64 native tests (`--test-threads=1`, temp binary removed): 20/20 passed (0.02s).
- Android JVM tests + lint (`android/`, JDK 21): `.\gradlew.bat testDebugUnitTest lintDebug` → 35/35 passed (0 failures/errors/skips), lint 0 errors, 43 warnings.
- Packaging: `.\gradlew.bat assembleDebug`, `apksigner verify`, `zipalign -c -P 16 4`, and byte-for-byte check of `lib/arm64-v8a/libfacenative_core.so` (29,799,848 bytes) across APK, `jniLibs`, and `rust/target` (contains `Incoming media bridge ready`).
- Device install & health: `adb install -r` matched SHA-256; `CAMERA`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `BLUETOOTH_CONNECT`, `MANAGE_OWN_CALLS`, `USE_FULL_SCREEN_INTENT` granted. Note: `cmd appops get` still shows `Uid mode: USE_FULL_SCREEN_INTENT: deny | USE_FULL_SCREEN_INTENT: allow`; enable Full-screen notifications for FaceNative in Settings (or `--uid` appop) if lock-screen full-screen ringing is desired. `logcat` showed `Loaded libfacenative_core`, `Reregistering in 3826729 seconds`, `Started APNs FaceTime` with no `6005` or panics.

# Recover media during an incoming FaceTime join

User approved handshake and participant routing fixes and an in-place install on SM-X520. Update the rustpush call routing patch and corresponding facetime.rs, avconference.rs and ids/link.rs, the native media bridge and answer handling. Keep signed session and device checks. Verify patch reproduction, ARM64 tests, Android unit tests, lint, packaging, signature, alignment and installation. No placed calls or automatic camera or microphone tests.

Status: BUILT. Installed in place on SM-X520 2026-12-21 12:02:30. Listener started 12:03:06. Claude confirmed relay recovery and no conflicting changes. Live two-way calling remains unverified. No calls, camera or mic tests were initiated.

Changes cover incoming setup, OpenSSL RFC 3394 library calls, verified stream ownership for omitted relay IDs, distinct peer counts and a participant snapshot on attach and during connection. Aborted join tasks now report a failure. A live trial must confirm which issues caused the previous stall.

### Verification

Run from C:\Projects\facenative-android unless otherwise stated. All final checks exited 0. The first device run exited 101 with 17/18 passing. Corrected the test input against [RFC 3394 section 4.6](https://www.rfc-editor.org/rfc/rfc3394.html#section-4.6) without changing expected output. The device rerun passed all 18. Gradle reused 32 passing JVM results, lint 0 errors and 43 warnings. SDK XML and Gradle deprecation warnings remain. Initial patch reproduction had a byte comparison mismatch from CRLF conversion. All four source texts matched after newline normalization. Verified installed hash and retained camera and microphone grants.

```powershell
git status --short --branch
git -C third_party/rustpush diff --check -- src/facetime.rs src/avconference.rs src/ids/link.rs
@'
from pathlib import Path
import re
from cryptography.hazmat.primitives.keywrap import aes_key_wrap
test=Path('third_party/rustpush/src/facenative_media.rs').read_text()
expected=bytes(int(n,16) for n in re.findall(r'0x[0-9a-f]{2}',test.split('assert_eq!(wrapped, [')[1].split(']);')[0]))
key=bytes(range(32))
first=bytes(i*17 for i in range(16))
assert aes_key_wrap(key,first+key[16:]).hex().startswith('d1196ca3d6d8490f')
assert aes_key_wrap(key,first+key[:16])==expected
print('Previous failure reproduced, corrected RFC example matches')
'@ | & 'C:/Python314/python.exe' -
```

Native build and test compilation in the same shell, 5m30s and 6m54s

```powershell
$ErrorActionPreference='Stop'
. .\scripts\build-rust-android.ps1
if ($LASTEXITCODE) {exit $LASTEXITCODE}
Set-Location rust
cargo ndk -t arm64-v8a test --release --lib --locked --no-run
exit $LASTEXITCODE
```

From the android subdirectory

```powershell
$env:JAVA_HOME="$HOME\.jdks\temurin-21"
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug | Select-Object -Last 8
if ($LASTEXITCODE) {exit $LASTEXITCODE}
Get-ChildItem app/build/test-results/testDebugUnitTest/TEST-*.xml |ForEach-Object {([xml](Get-Content $_.FullName -Raw)).testsuite} | Format-Table name,tests,failures,errors,skipped
Get-Content app/build/reports/lint-results-debug.txt -Tail 1
```

From the project root, each block in its own shell

```powershell
$env:JAVA_HOME="$HOME\.jdks\temurin-21"
$apk='android/app/build/outputs/apk/debug/app-debug.apk'
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify $apk
if ($LASTEXITCODE) {exit $LASTEXITCODE}
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 $apk
if ($LASTEXITCODE) {exit $LASTEXITCODE}
& 'C:/Python314/python.exe' -c "import zipfile,pathlib; z=zipfile.ZipFile('android/app/build/outputs/apk/debug/app-debug.apk'); so=z.read('lib/arm64-v8a/libfacenative_core.so'); assert b'Incoming media bridge ready' in so; assert so==pathlib.Path('android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so').read_bytes(); print('Verified handshake marker and ARM64 library')"
if($LASTEXITCODE){exit $LASTEXITCODE}
git -C third_party/rustpush apply --reverse --check ../../scripts/rustpush-call-routing.patch
exit $LASTEXITCODE
```

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$bin='rust/target/aarch64-linux-android/release/build/facenative_core/cfc635d45e2cbf6c/out/facenative_core-cfc635d45e2cbf6c'
$dst='/data/local/tmp/facenative-tests-12211147'
& $adb shell test ! -e $dst
if($LASTEXITCODE){throw "Test path unavailable"}
& $adb push $bin $dst
if($LASTEXITCODE){exit $LASTEXITCODE}
try {
 & $adb shell chmod 700 $dst
 if($LASTEXITCODE){throw 'chmod failed'}
 & $adb shell $dst --test-threads=1
 $result=$LASTEXITCODE
} finally { & $adb shell rm -f /data/local/tmp/facenative-tests-12211147 }
exit $result
```

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk='android/app/build/outputs/apk/debug/app-debug.apk'
if ((& $adb shell getprop ro.product.model).Trim() -ne 'SM-X520') {throw 'Check target'}
if ((& $adb shell dumpsys activity activities | Select-String 'topResumedActivity.*com.facenative.android.*CallActivity') -or (& $adb shell dumpsys activity services com.facenative.android | Select-String 'isForeground=true.*types=(?!0x00000001)')) { throw 'Check active call' }
& $adb install -r $apk
if ($LASTEXITCODE) {exit $LASTEXITCODE}
& $adb shell dumpsys package com.facenative.android | Select-String 'lastUpdateTime|android.permission.(CAMERA|RECORD_AUDIO): granted='
$remote=(& $adb shell pm path com.facenative.android | Select-Object -First 1).Trim().Substring(8)
if ($remote -notmatch '^/data/app/[^ ]+/base\.apk$') {throw 'Unexpected package path'}
if ((& $adb shell sha256sum $remote).Split(' ')[0] -ne (Get-FileHash $apk).Hash) {throw 'Installed APK mismatch'}
'Installed APK matches verified build'
```

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb shell am start -W -n com.facenative.android/.MainActivity
Start-Sleep -Seconds 5
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$appPid=& $adb shell pidof com.facenative.android
& $adb shell date '+%m-%d_%H:%M:%S'
& $adb shell dumpsys activity services com.facenative.android |Select-String 'isForeground=' |ForEach-Object { if($_.Line -match 'types=(0x[\da-fA-F]+)') { "service "+$Matches[1] } }
if($appPid){& $adb logcat -d -v time --pid=$appPid -t 1500 FaceNativeCore:I '*:S' |Select-String 'Started APNs FaceTime|Reregistering in \d+ seconds|Auth returns 6005|Could not start FaceTime listener|panicked at'|ForEach-Object {$_.Line.Substring(6,12)+' '+$_.Matches[0].Value}}else{'App not running'}
```

# Recover stopped registration after IDS 6005

User approved in-place update and resumed diagnostics. Reuse the paired relay for private sign-in in Settings even after a cold start. Replace the stale listener after registration. Limit changes to engine.rs, signaling.rs, OnboardingScreen.kt, Registration.kt and RegistrationTest.kt. Verify ARM64 build, JVM tests, lint, APK, install and filtered live markers. User handles credentials and calls.

Status: Installed at 22:24:02 on SM-X520. Package checks, installation and launch exited 0. Listener started at 22:24:04 from saved state. Live recovery verified. After the user's private sign-in at 22:28:34, registration ran at 22:28:39 and a fresh listener started at 22:28:43 with a new renewal time. The user confirmed the dialer opened.

From `C:\Projects\facenative-android\android` with `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"`, `.\gradlew.bat testDebugUnitTest lintDebug` exited 0, 32 passed, none skipped. Lint reported 0 errors and 43 warnings. Packaging checks from the same directory follow.

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-21"
.\gradlew.bat assembleDebug | Select-Object -Last 6
if ($LASTEXITCODE) {exit $LASTEXITCODE}
$apk='app/build/outputs/apk/debug/app-debug.apk'
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify $apk
if ($LASTEXITCODE) {exit $LASTEXITCODE}
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 $apk
if ($LASTEXITCODE) {exit $LASTEXITCODE}
& 'C:/Python314/python.exe' -c "import zipfile,pathlib; z=zipfile.ZipFile('app/build/outputs/apk/debug/app-debug.apk'); assert any(b'Sign in again' in z.read(n) for n in z.namelist() if n.endswith('.dex')); assert z.read('lib/arm64-v8a/libfacenative_core.so')==pathlib.Path('app/src/main/jniLibs/arm64-v8a/libfacenative_core.so').read_bytes(); print('Verified recovery UI and ARM64 library')"
exit $LASTEXITCODE
```

From `C:\Projects\facenative-android` the installation and listener checks were

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"

& $adb shell getprop ro.product.model
& $adb install -r android/app/build/outputs/apk/debug/app-debug.apk
if ($LASTEXITCODE) {exit $LASTEXITCODE}
& $adb shell dumpsys package com.facenative.android | Select-String 'lastUpdateTime'
& $adb shell date '+%m-%d_%H:%M:%S'
& $adb shell am start -W -a com.facenative.android.RENEWAL -n com.facenative.android/.MainActivity
& $adb shell pidof com.facenative.android
```

Native verification from project root `. .\scripts\build-rust-android.ps1` and then from `rust` in the same shell `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` both exited 0. Rustpush emitted 328 warnings. From project root, all checks below exited 0 and 15/15 passed on SM-X520.

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$bin="rust\target\aarch64-linux-android\release\build\facenative_core\cfc635d45e2cbf6c\out\facenative_core-cfc635d45e2cbf6c"
$dst='/data/local/tmp/facenative-unit-tests-221633'
& $adb shell test ! -e $dst
& $adb push $bin $dst
& $adb shell chmod 700 $dst
& $adb shell $dst --test-threads=1
& $adb shell rm -f /data/local/tmp/facenative-unit-tests-221633
```

# Implement live call discovery, recovery and media switching

Status: BUILT (experimental assisted pickup, native iPhone takeover and live media unverified)

Prioritize same-session pickup and detection of other account devices in both directions without requiring a QR code or link. Add local delivery and session diagnostics, fresh recovery evidence, listener resilience, and media routing for received calls and participant changes. Never send an unverified self-invitation or drop the original automatically. Verify switching readiness before departure. No external calls, no activation changes or agent mic/camera tests.

Files: Rust signaling, moves, media bridge, engine, reproducible vendor patch and build script. Android repository, discovery, service and call UI, lifecycle and tests. Update architecture and verification. Build ARM64, run device unit tests without calls, Gradle unit tests, lint, assemble, verify debug package.

### Verification record

From `C:\Projects\facenative-android` unless indicated. Changes are local. Reviewed discovery, session freshness, foreground service, call UI, media bridge, JNI signatures and vendor changes. No call or media capture initiated by the agent.

- `git status --short --branch` and `git -C third_party/rustpush status --short` exited 0. Parent checkout is untracked on master. The dependency already contained the project's prior changes.
- Android platform-tools `adb devices`, `adb shell date '+%m-%d_%H:%M:%S'`, `adb shell pidof com.facenative.android`, `adb shell dumpsys package com.facenative.android`, `adb shell cmd appops get com.facenative.android CAMERA`, `adb shell cmd appops get com.facenative.android RECORD_AUDIO` and filtered `adb logcat -d --pid=<app PID> -v time -T '12-20 16:17:32.000'` passes exited 0. The prior build had a confirmed join, both media senders, allowed camera and mic, and local HEVC output. The receiver logged 495 waiting and 977 expired-stream drops with 61 unmatched control messages. No remote delivery confirmation. Diagnosis remains provisional.
- In the project root `. .\scripts\build-rust-android.ps1` and from `rust` in the same shell `cargo ndk -t arm64-v8a test --release --lib --locked --no-run`. Both commands ran twice and exited 0. First build 7m03s and test compilation 10m12s. Final build 2m06s and test compilation 4s. Rustpush emitted 328 warnings.
- From `android`, `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"` and `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug`. An intermediate build exited 1 while the Kotlin caller ID signatures were changing (MainActivity.kt:144-145 and FaceNativeRepository.kt:245). Rerun and final packaging exited 0. JVM 31/31 passed, including 11 MoveCallTest cases. Lint 0 errors and 43 warnings. Final packaging reused the passing tests. The native library could not be stripped and was packaged unchanged.
- In the project root `git -C third_party/rustpush apply --check -R ../../scripts/rustpush-call-routing.patch` passed. `git -C third_party/rustpush diff --check -- src/facetime.rs src/avconference.rs` initially exited 2 for trailing whitespace on the modified IDS match. Removed that space only in the patch and dependency after compilation, verified identical non-whitespace tokens and reran both checks, exit 0.
- ARM64 unit suite and packaging verification in the project root. Both ARM64 runs passed 15/15 and exited 0 (suffixes 215432 and 220352). Two intermediate Python checks exited 1 because they expected the short literals refresh_media and videoOut verbatim in optimized native code. Final check uses the DEX for these literals, the native caller validation string, 19 matching JNI exports, javap descriptor, and byte-for-byte library equality. All final commands exited 0. APK signature and 16 KB alignment passed. SM-X520 updated in place at 22:06:33, both permissions retained. App left unopened for user testing.

<details>
<summary>Exact device and package checks</summary>

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$bin=Get-ChildItem "rust/target/aarch64-linux-android/release/build/facenative_core/*/out/facenative_core-*" -File | Where-Object Extension -eq '' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (!$bin -or $bin.LastWriteTime -lt (Get-Item rust/src/media_bridge.rs).LastWriteTime) { throw "Missing test binary" }
$dst='/data/local/tmp/facenative-unit-tests-215432'
& $adb push $bin.FullName $dst
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
try {
& $adb shell chmod 700 $dst
& $adb shell $dst --test-threads=1
$status=$LASTEXITCODE
"test exit $status"
} finally { & $adb shell rm -f /data/local/tmp/facenative-unit-tests-215432 }
exit $status
```

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-21"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk
"apksigner exit $LASTEXITCODE"
@'
from zipfile import ZipFile
from pathlib import Path
import os, re, subprocess
app = Path("android/app")
apk = app / "build/outputs/apk/debug/app-debug.apk"
lib = Path("arm64-v8a/libfacenative_core.so")
so = app / "src/main/jniLibs" / lib
assert so.read_bytes() == Path("rust/target/aarch64-linux-android/release/libfacenative_core.so").read_bytes()
with ZipFile(apk) as z:
    assert z.testzip() is None
    assert b'Choose a current FaceTime address before calling' in so.read_bytes()
    assert any(b'videoOut' in z.read(n) for n in z.namelist() if n.endswith('.dex'))
    assert any(b'refresh_media' in z.read(n) for n in z.namelist() if n.endswith('.dex'))
    assert any(b'Call diagnostics' in z.read(n) for n in z.namelist() if n.endswith('.dex'))
    assert so.stat().st_mtime >= max(f.stat().st_mtime for f in Path('rust/src').rglob('*.rs'))
    assert all(n in z.namelist() for n in ["assets/licenses/audio.txt", "assets/licenses/FDK-AAC.txt"])
    assert any(b"nativeStartCall" in z.read(n) and b"nativeInit" in z.read(n) for n in z.namelist() if n.endswith(".dex"))
    assert any(b"Lcom/facenative/android/core/NativeBridge;" in z.read(n)
               for n in z.namelist() if n.endswith(".dex"))
    assert z.read("lib/" + lib.as_posix()) == so.read_bytes()
sdk = Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
nm = sdk / "ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe"
symbols = subprocess.check_output([nm, "--dynamic", "--defined-only", so], text=True)
bridge = app / "src/main/kotlin/com/facenative/android/core/NativeBridge.kt"
expected = set(re.findall(r"external fun (\w+)", bridge.read_text(encoding="utf-8")))
actual = set(re.findall(r"Java_com_facenative_android_core_NativeBridge_(\w+)", symbols))
assert expected and expected == actual, (expected - actual, actual - expected)
print("APK bytes", apk.stat().st_size, "ARM64 bytes", so.stat().st_size, "matching JNI exports", len(actual))
'@ | & 'C:/Python314/python.exe' -
"check exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" --dynamic-table android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String NEEDED | ForEach-Object Line
"readelf exit $LASTEXITCODE"
& "$env:JAVA_HOME/bin/javap.exe" -classpath android/app/build/tmp/kotlin-classes/debug -s com.facenative.android.core.NativeBridge com.facenative.android.core.NativeCallback | Select-String 'nativeStartCall|nativeInit' -Context 0,1
"javap exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" get-state
"ADB exit $LASTEXITCODE"
git status --short --branch

& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 android/app/build/outputs/apk/debug/app-debug.apk
"zipalign exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -l android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String 'LOAD' | ForEach-Object Line
"ELF exit $LASTEXITCODE"
```

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk = 'android/app/build/outputs/apk/debug/app-debug.apk'
if ((& $adb shell getprop ro.product.model).Trim() -ne 'SM-X520') {throw 'Expected Galaxy Tab SM-X520'}
if (& $adb shell dumpsys activity activities | Select-String '(Hist  #|topResumedActivity).*ActivityRecord.*com.facenative.android/.ui.CallActivity') {throw 'Call window exists, hold update'}
& $adb install -r $apk
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
& $adb shell dumpsys package com.facenative.android | Select-String 'lastUpdateTime=|android.permission.(CAMERA|RECORD_AUDIO): granted=' | ForEach-Object Line
"package exit $LASTEXITCODE"
```
</details>

[Current call checks](ARCHITECTURE.md#move-a-call-between-devices-experimental). No iPhone-side transfer API or automatic source departure. No account-wide search, independent cold discovery, permanent background listener, or verified two-way live media. Do not replace a consenting peer test with a local counter.

# Native FaceTime call discovery and bidirectional transfer research

Status: RESEARCH COMPLETE

Prioritize discovering a call already active on the main iPhone and switching between it and the Galaxy Tab without links or QR codes. Audit both signaling directions, public Handoff behavior, Android listener lifetime, session recovery, overlap media, device-specific risks and feasible alternatives. Research only. No calls, account or device changes, app edits or installation.

Files: docs/HANDOFF-RESEARCH.md and this plan. Verify pinned local references, upstream source match, public sources and documentation links.

### Research verification

[Investigation, evidence and tests](HANDOFF-RESEARCH.md). Research complete. Native transfer unverified.

Checks in `C:\Projects\facenative-android` exited 0 unless noted. `git status --short --branch` confirmed untracked master. `git -C third_party/rustpush status --short` showed pre-existing changes outside both compared files. `git -C third_party/rustpush rev-parse HEAD` returned b3c96c23e1aae78d1229ebaccb12027624f1eaff. `git -C third_party/rustpush rev-parse HEAD:src/facetime.rs HEAD:src/facetime.proto` returned bddb5d4aaa442d82e0f95da50ab4756d46043c5d and 4f4a37711160e9dcc56f49176339da5a97f69d04. GitHub fetches of the two files matched. No claim about the entire OpenBubbles app. A separate guessed app source path returned 404 and was excluded. Checked 25 public references via web and GitHub. No build, device, sign-in or live call checks because this is research only.

The following documentation check initially exited 1 on a shortened moves.rs path. After correcting it, 39 file references and five local links passed. Vault check uses the vault as working directory, with line-ending warnings possible.

```powershell
@'
from pathlib import Path
import re
p=Path("docs/HANDOFF-RESEARCH.md")
s=p.read_text(encoding="utf8")
links=re.findall(r'\]\(([^)]+)\)',s)
for u in links:
 if not u.startswith("https://"): assert (p.parent/u).is_file(),u
refs=re.findall(r'`((?:vendor/|rust/src/|core/|telecom/)?[\w/]+\.(?:kt|rs|proto))(?::([\d,\-]+))?`',s)
for f,ns in refs:
 path=Path(f.replace('vendor/','third_party/rustpush/src/'))
 if f.endswith('.kt'): path=Path("android/app/src/main/kotlin/com/facenative/android")/f
 assert path.is_file(),f
 if ns: assert max(map(int,re.findall(r'\d+',ns)))<=len(path.read_bytes().splitlines()),f
print(len(refs),'file references',len(links),'links',len(s.split()),'words')
'@ | & 'C:/Python314/python.exe' -
git -C "$HOME/Documents/ClaudeMemoryVault" diff --check -- projects/facenative-android
```

# Galaxy Tab loopback microphone and video

Status: BUILT (installed, user to verify media)

Restore local camera capture using a single CameraX stream matched to the encoder. Keep local preview for real calls. Preserve video config across delayed surface creation and restarts. Check microphone and codec playback separately with a delayed local echo and live levels. Keep network calls on communication audio. No recording or test calls by the agent.

Files: Android media classes, CallActivity, VoicePcm tests, architecture notes and plan. Run JVM tests, lint, assemble, verify APK and install in place only. User runs loopback.

### Verification on 2026-12-20

From `C:\Projects\facenative-android` unless specified, all final checks exited 0.

- `git status --short --branch` showed the original untracked checkout. Reviewed AudioEngine, VoicePcm, VideoEncoder, VideoDecoder, CallMediaController, CallActivity, VoicePcmTest and docs. Native code unchanged, native tests skipped.
- SDK `adb devices`, `adb shell dumpsys package com.facenative.android`, `adb shell cmd appops get com.facenative.android` (also with CAMERA and RECORD_AUDIO), `adb shell dumpsys activity services com.facenative.android`, `adb shell pidof com.facenative.android`, filtered `adb logcat -d --pid=14729 -v brief` and `adb logcat -d -v epoch Camera3-Device:W CameraDeviceClient:W CameraDevice-JV-1:W '*:S'` showed two unsupported camera stream configurations and an allowed 3.02 s mic session. Audible samples unverified.
- From `android`, `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"` then `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug` passed 27/27, lint 0 errors and 44 existing warnings.
- APK signature, alignment and DEX label verified below. Installation succeeded at 16:17:32 on SM-X520. Camera and microphone permissions retained. No launch or media test per user preference. [Manual loopback checks](ARCHITECTURE.md#local-loopback-test-mode-no-iphone-needed).

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-21"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk
"apksigner exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 android/app/build/outputs/apk/debug/app-debug.apk
"zipalign exit $LASTEXITCODE"
Get-Item android/app/build/outputs/apk/debug/app-debug.apk | Select-Object LastWriteTime,Length
git status --short --branch
& 'C:/Python314/python.exe' -c "import zipfile; z=zipfile.ZipFile('android/app/build/outputs/apk/debug/app-debug.apk'); assert any(b'Microphone muted' in z.read(n) for n in z.namelist() if n.endswith('.dex'))"
"DEX exit $LASTEXITCODE"
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk = 'android/app/build/outputs/apk/debug/app-debug.apk'
if ((& $adb shell getprop ro.product.model).Trim() -ne 'SM-X520') {throw 'Expected Galaxy Tab SM-X520'}
if (& $adb shell dumpsys activity activities | Select-String '(Hist  #|topResumedActivity).*ActivityRecord.*com.facenative.android/.ui.CallActivity') {throw 'Call window exists, hold update'}
& $adb install -r $apk
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
& $adb shell dumpsys package com.facenative.android | Select-String 'lastUpdateTime=|android.permission.(CAMERA|RECORD_AUDIO): granted=' | ForEach-Object Line
"package exit $LASTEXITCODE"
git -C "$HOME/Documents/ClaudeMemoryVault" diff --check -- projects/facenative-android
```

# Live pickup discovery on the Galaxy Tab

Status: BUILT (Android discovery only, live pickup unverified)

Investigate the missed iPhone call with filtered, read-only tablet diagnostics. Prioritize existing-session pickup without links. Surface eligible calls on the dialer, react to signaling changes, explain missing invitations and show locally registered addresses on request. Keep confirmation, mute, camera-off and freshness checks. No changes to activation, iPhone call, participant routing or automatic departure. No public iPhone handoff endpoint identified for the reverse direction.

Files: Android MainActivity, FaceNativeRepository, MoveCall, DialerScreen, MoveCallDialog and MoveCallTest. Update architecture notes. Verify via JVM tests, lint and debug APK build. Defer installation during the call.

### Verification on 2026-12-20

Working directory `C:\Projects\facenative-android` unless specified. Checks below exited 0.

- `git status --short --branch` showed the original untracked checkout on master. Reviewed the six Kotlin changes against scope. No native edits.
- With `$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"`, ran `& $adb get-state`, `& $adb shell pidof com.facenative.android`, `& $adb shell dumpsys activity services com.facenative.android`, `& $adb shell run-as com.facenative.android ls -l files/facetime.plist` and `& $adb logcat -d --pid=14729 -v threadtime FaceNativeCore:I '*:S'` with output filtered to metadata and known markers. Listener started 15:58:50 before the reported iPhone-only ring. Foreground service running, multi and video topics requested, no logged join or handle error. Filtered `& $adb logcat -d --pid=14729 -v threadtime` found zero call event parse errors. This cannot distinguish undelivered from ignored messages.
- From `android`, `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"` then `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug` passed 26/26 tests including 7 MoveCallTest cases. Lint reported 0 errors and 44 unchanged warnings. Debug APK assembled.
- `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"` then `& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk` and `& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 android/app/build/outputs/apk/debug/app-debug.apk` passed on both previous and rebuilt APKs. Confirmed the new dialer label in the rebuilt APK via `& 'C:/Python314/python.exe' -c "import zipfile; z=zipfile.ZipFile('android/app/build/outputs/apk/debug/app-debug.apk'); assert any(b'Join ongoing call here' in z.read(n) for n in z.namelist() if n.endswith('.dex'))"`.
- `git -C "$HOME/Documents/ClaudeMemoryVault" diff --check -- projects/facenative-android` passed with line ending warnings.
- Installation and live checks deferred to avoid restarting the listener during the reported call. No call placed. Native tests skipped because Kotlin alone changed. Follow [the pickup checks](ARCHITECTURE.md#iphone-to-galaxy-tab) after installing.

# Move a call between devices

Status: BUILT (live transfer unverified)

Prioritize iPhone and Galaxy Tab in both directions. Also allow a second Android or Mac. Offer an experimental native join only for live same-account sessions received by this client. For a call on the tablet, explicitly create or reuse its FaceTime link, display a local QR code and share sheet, and require approval for guests. Allow a FaceTime link from another device to open through the browser with confirmation. No automatic departure, silent camera/mic activation, account export, or claim of Apple Continuity support.

Files: Rust signaling and moves module, media bridge peer status, engine, JNI and unit tests. Android dependency manifest, bridge, repository, call and dialer UI, move controls and tests. Document limitations and live checks. Build ARM64, run native and JVM tests, lint, assemble, verify, install in place and check the UI without sending invitations.

### Move call verification on 2026-12-20

[Feature instructions and limits](ARCHITECTURE.md#move-a-call-between-devices-experimental). This is assisted pickup and link sharing, with no Apple Continuity protocol. No live peer or second signed-in device was used to place calls. Cross-device discovery, guest admission, live media and departure remain unverified. No invitation was sent.

Commands below ran from `C:\Projects\facenative-android` unless specified. All final commands exited 0.

- `git status --short --branch` showed the existing uncommitted project on master. Changes are local.
- `. .\scripts\build-rust-android.ps1` and, from `rust` in the same environment, `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` each passed twice. The first build warned about the candidate type's visibility, fixed for the final build. Existing rustpush warnings remain. Ran the native tests twice on SM-X520, first using suffix 154055 and finally 155005. Both runs passed 12 of 12.
- From `android`, `$env:JAVA_HOME="$HOME\.jdks\temurin-21"`, `.\gradlew.bat testDebugUnitTest lintDebug` and `.\gradlew.bat testDebugUnitTest assembleDebug` passed. 23 tests passed, including 4 for pickup and QR. Lint 0 errors, 44 warnings. Two new suggestions concerned String.toUri and the ZXing version catalog. Existing deprecated icon warnings remain. Gradle packaged the release library unchanged.
- Signature, integrity, both 16 KB alignment checks and all 19 JNI exports passed. APK 119,104,442 bytes, library 29,331,608 bytes.

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$bin=Get-ChildItem "rust/target/aarch64-linux-android/release/build/facenative_core/*/out/facenative_core-*" -File | Where-Object Extension -eq '' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (!$bin -or $bin.LastWriteTime -lt (Get-Item rust/src/lib.rs).LastWriteTime) { throw "Missing test binary" }
$dst='/data/local/tmp/facenative-unit-tests-155005'
& $adb push $bin.FullName $dst
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
try {
& $adb shell chmod 700 $dst
& $adb shell $dst --test-threads=1
"test exit $LASTEXITCODE"
} finally { & $adb shell rm -f /data/local/tmp/facenative-unit-tests-155005 }
$env:JAVA_HOME = "$HOME\.jdks\temurin-21"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk
"apksigner exit $LASTEXITCODE"
@'
from zipfile import ZipFile
from pathlib import Path
import os, re, subprocess
app = Path("android/app")
apk = app / "build/outputs/apk/debug/app-debug.apk"
lib = Path("arm64-v8a/libfacenative_core.so")
so = app / "src/main/jniLibs" / lib
assert so.read_bytes() == Path("rust/target/aarch64-linux-android/release/libfacenative_core.so").read_bytes()
with ZipFile(apk) as z:
    assert z.testzip() is None
    assert all(n in z.namelist() for n in ["assets/licenses/audio.txt", "assets/licenses/FDK-AAC.txt"])
    assert any(b"nativeMoveCall" in z.read(n) and b"nativeInit" in z.read(n) for n in z.namelist() if n.endswith(".dex"))
    assert any(b"Lcom/facenative/android/core/NativeBridge;" in z.read(n)
               for n in z.namelist() if n.endswith(".dex"))
    assert z.read("lib/" + lib.as_posix()) == so.read_bytes()
sdk = Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
nm = sdk / "ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe"
symbols = subprocess.check_output([nm, "--dynamic", "--defined-only", so], text=True)
bridge = app / "src/main/kotlin/com/facenative/android/core/NativeBridge.kt"
expected = set(re.findall(r"external fun (\w+)", bridge.read_text(encoding="utf-8")))
actual = set(re.findall(r"Java_com_facenative_android_core_NativeBridge_(\w+)", symbols))
assert expected and expected == actual, (expected - actual, actual - expected)
print("APK bytes", apk.stat().st_size, "ARM64 bytes", so.stat().st_size, "matching JNI exports", len(actual))
'@ | & 'C:/Python314/python.exe' -
"check exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" --dynamic-table android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String NEEDED | ForEach-Object Line
"readelf exit $LASTEXITCODE"
& "$env:JAVA_HOME/bin/javap.exe" -classpath android/app/build/tmp/kotlin-classes/debug -s com.facenative.android.core.NativeBridge com.facenative.android.core.NativeCallback | Select-String 'nativeMoveCall|nativeInit' -Context 0,1
"javap exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" devices
"ADB exit $LASTEXITCODE"
git status --short --branch

& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 android/app/build/outputs/apk/debug/app-debug.apk
"zipalign exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -l android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String 'LOAD' | ForEach-Object Line
"ELF exit $LASTEXITCODE"
```

The first pre-install guard exited 1 before installation because it also matched a finished activity in mLastPausedActivity. `& $adb shell dumpsys activity activities` and `& $adb shell dumpsys activity services com.facenative.android` showed the dialer resumed and the service idle. Checked current tasks instead, installed over the existing debug APK and verified registration. The empty live call list refreshed normally. A synthetic Android share populated the dialog and waited for confirmation. Closed both panels without opening any URL.

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk = 'android/app/build/outputs/apk/debug/app-debug.apk'
if ((& $adb shell getprop ro.product.model).Trim() -ne 'SM-X520') {throw 'Expected Galaxy Tab SM-X520'}
if (& $adb shell dumpsys activity activities | Select-String '(Hist  #|topResumedActivity).*ActivityRecord.*com.facenative.android/.ui.CallActivity') {throw 'Call window exists, hold update'}
& $adb install -r $apk
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
Start-Sleep -Seconds 5
& $adb shell am start -W -n com.facenative.android/.MainActivity
Start-Sleep -Seconds 6
& $adb shell pidof com.facenative.android
& $adb shell dumpsys package com.facenative.android | Select-String 'lastUpdateTime=' | ForEach-Object Line
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"

function Get-FaceNativeLayout {
    $dump = (& $adb exec-out uiautomator dump /dev/tty) -join ''
    if ($dump.IndexOf('</hierarchy>') -lt 0) { throw 'Unable to inspect layout' }
    $doc = [xml]$dump.Substring(0,$dump.IndexOf('</hierarchy>')+12)
    $doc.SelectNodes("//node[@package='com.facenative.android']")
}
function Invoke-FaceNativeButton($nodes, $text){
    $hit = @($nodes | Where-Object { $_.text -eq $text })
    if ($hit.Count -ne 1 -or $hit[0].bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$'){ throw "Missing button $text" }
    $x=[int](([int]$Matches[1]+[int]$Matches[3])/2)
    $y=[int](([int]$Matches[2]+[int]$Matches[4])/2)
    & $adb shell input tap $x $y
    Start-Sleep -Milliseconds 1300
}
$nodes=Get-FaceNativeLayout
if(!($nodes | Where-Object { $_.text -match '^Registered' })) {throw "Registration label missing"}
"Registration restored"
Invoke-FaceNativeButton $nodes 'Move a call here'
$nodes=Get-FaceNativeLayout
foreach($label in 'Refresh calls','FaceTime link','Open in browser','Close'){ if (!($nodes | Where-Object { $_.text -eq $label })){throw "No $label"}; "Displayed $label" }
Invoke-FaceNativeButton $nodes 'Refresh calls'
$nodes=Get-FaceNativeLayout
if($nodes | Where-Object { $_.text -eq 'No active calls found' }){'Live session check returned empty'}
if($nodes | Where-Object { $_.text -match '^Call list unavailable' }){throw 'Call lookup failed'}
Invoke-FaceNativeButton $nodes 'Close'
$nodes=Get-FaceNativeLayout
if(!($nodes | Where-Object { $_.text -eq 'Move a call here' })) {throw "Dialer did not return"}
"Back at dialer"
$url='https://facetime.apple.com/join#v=1&p=sample_id-1&k=example_key-2'
& $adb shell "am start -W -n com.facenative.android/.MainActivity -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '$url'" | Select-String 'Status:'
Start-Sleep -Seconds 2
$nodes=Get-FaceNativeLayout
if(!($nodes | Where-Object { $_.text -eq $url })) {throw 'Sample URL not present'}
if(!($nodes | Where-Object { $_.text -eq 'Open in browser' })) {throw 'Missing browser confirmation'}
"Sample invite delivered, waiting for confirmation"
Invoke-FaceNativeButton $nodes 'Close'
$nodes=Get-FaceNativeLayout
if(!($nodes | Where-Object { $_.text -eq 'Move a call here' })){throw 'Dialer unavailable'}
'Back at dialer'
```

# Galaxy Tab outgoing call crash

Status: BUILT

Fix the native abort on video call setup, preserving sign-in and all existing changes. Initialize the vendored call transport's TLS provider before any call can build its client. Limit edits to rust/Cargo.toml, Cargo.lock, rust/src/lib.rs and this record. Check the two native crash traces, verify the active dependency features, exercise client configuration on ARM64 without dialing, then rebuild, verify and update the debug APK in place. No credential, relay or account changes.

### Crash diagnosis and checks

All commands in this section ran from `C:\Projects\facenative-android` unless otherwise marked. For device commands, `$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"`. No account data or call targets are needed to reproduce the failure.

- `git status --short --branch` exited 0. Existing uncommitted master project, no commits. The existing nested dependency edits were left in place.
- `& $adb devices -l`, `& $adb shell dumpsys activity exit-info com.facenative.android` and `& $adb logcat -b crash -d` exited 0. SM-X520 showed native SIGABRT twice. Both stacks went through nativeStartCall at offset +112 and reached frame 10 at 0x126e980.
- With `$so="android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so"` and `$ndk="$env:LOCALAPPDATA/Android/Sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin"`, `& "$ndk/llvm-nm.exe" -D $so`, `& "$ndk/llvm-objdump.exe" -d --start-address=0x126e930 --stop-address=0x126e98c $so`, `& "$ndk/llvm-readelf.exe" -l $so` and `& "$ndk/llvm-readelf.exe" -r $so` exited 0 on the original release. The panic string at 0x406996 and location at 0x1a84c00 resolve to the vendored rustls src/crypto/mod.rs line 250. The earlier QuickRelay missing-field warning was separate.
- From `rust`, `cargo tree --locked --offline --target aarch64-linux-android -e features -i rustls@0.23.28` exited 0. The fork has both ring and aws_lc_rs. With both enabled the builder cannot infer which provider to use. The Android initialization now installs the fork's default AWS-LC provider before starting the engine, leaving an existing selection intact.
- From `android` with `$env:JAVA_HOME="$HOME\.jdks\temurin-21"`, `.\gradlew.bat testDebugUnitTest` exited 0. Gradle reused 19 passing JVM results, zero skipped.
- Temporary isolated test harness in `%TEMP%\facenative-call-tls-regression`. `rustc "@$tmp/options.txt"` initially exited 1 because the first probe selected an older rustls version with a different builder API. Selecting the exact local 0.23.28 artifact fixed the harness, exit 0. It includes the new regression test and a negative control that expects the original panic, run in separate processes. Both passed on the tablet. Each command below exited 0.

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$dst='/data/local/tmp/facenative-tls-regression-151611'
& $adb push "$env:TEMP/facenative-call-tls-regression/regression" $dst
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
try {
& $adb shell chmod 700 $dst
& $adb shell $dst --exact without_provider_reproduces_original_failure
"control exit $LASTEXITCODE"
& $adb shell $dst --exact call_tls_survives_repeated_init
"test exit $LASTEXITCODE"
} finally { & $adb shell rm -f /data/local/tmp/facenative-tls-regression-151611 }
```

From `rust` with the environment loaded by the build script, `cargo ndk -t arm64-v8a test --release --lib --locked --no-run` exited 0. Ran the suite from the root using the following commands, all exit 0. All 11 tests passed on the tablet, including repeated initialization, loopback and signaling tests. Both temporary executables were removed after testing.

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$bin=Get-ChildItem "rust/target/aarch64-linux-android/release/build/facenative_core/*/out/facenative_core-*" -File | Where-Object Extension -eq '' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (!$bin -or $bin.LastWriteTime -lt (Get-Item rust/src/lib.rs).LastWriteTime) { throw "Missing test binary" }
$dst='/data/local/tmp/facenative-unit-tests-151611'
& $adb push $bin.FullName $dst
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
try {
& $adb shell chmod 700 $dst
& $adb shell $dst --test-threads=1
"test exit $LASTEXITCODE"
} finally { & $adb shell rm -f /data/local/tmp/facenative-unit-tests-151611 }
```

### APK build and verification

From the root, `. .\scripts\build-rust-android.ps1` exited 0 after 12m 40s. Existing rustpush warnings remained. From `android` with JDK 21, `.\gradlew.bat testDebugUnitTest assembleDebug` exited 0. Gradle packaged the already stripped native library unchanged. Lint was skipped for this Rust-only change. These root checks exited 0. The signed APK was 118,624,666 bytes, with 18 matching JNI exports and the 28,851,832-byte release library. Both 16 KB alignment checks passed.

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-21"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk
"apksigner exit $LASTEXITCODE"
@'
from zipfile import ZipFile
from pathlib import Path
import os, re, subprocess
app = Path("android/app")
apk = app / "build/outputs/apk/debug/app-debug.apk"
lib = Path("arm64-v8a/libfacenative_core.so")
so = app / "src/main/jniLibs" / lib
assert so.read_bytes() == Path("rust/target/aarch64-linux-android/release/libfacenative_core.so").read_bytes()
with ZipFile(apk) as z:
    assert z.testzip() is None
    assert all(n in z.namelist() for n in ["assets/licenses/audio.txt", "assets/licenses/FDK-AAC.txt"])
    assert any(b"nativeStartCall" in z.read(n) and b"nativeInit" in z.read(n) for n in z.namelist() if n.endswith(".dex"))
    assert any(b"Lcom/facenative/android/core/NativeBridge;" in z.read(n)
               for n in z.namelist() if n.endswith(".dex"))
    assert z.read("lib/" + lib.as_posix()) == so.read_bytes()
sdk = Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
nm = sdk / "ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe"
symbols = subprocess.check_output([nm, "--dynamic", "--defined-only", so], text=True)
bridge = app / "src/main/kotlin/com/facenative/android/core/NativeBridge.kt"
expected = set(re.findall(r"external fun (\w+)", bridge.read_text(encoding="utf-8")))
actual = set(re.findall(r"Java_com_facenative_android_core_NativeBridge_(\w+)", symbols))
assert expected and expected == actual, (expected - actual, actual - expected)
print("APK bytes", apk.stat().st_size, "ARM64 bytes", so.stat().st_size, "matching JNI exports", len(actual))
'@ | & 'C:/Python314/python.exe' -
"check exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" --dynamic-table android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String NEEDED | ForEach-Object Line
"readelf exit $LASTEXITCODE"
& "$env:JAVA_HOME/bin/javap.exe" -classpath android/app/build/tmp/kotlin-classes/debug -s com.facenative.android.core.NativeBridge com.facenative.android.core.NativeCallback | Select-String 'nativeStartCall|nativeInit' -Context 0,1
"javap exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" devices
"ADB exit $LASTEXITCODE"
git status --short --branch

& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 android/app/build/outputs/apk/debug/app-debug.apk
"zipalign exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -l android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String 'LOAD' | ForEach-Object Line
"ELF exit $LASTEXITCODE"
```

Updated the existing installation without clearing data. The first launch raced with Android's package replacement. Repeating `& $adb shell am start -W -n com.facenative.android/.MainActivity` returned a warm launch, exit 0. App logs showed engine initialization, scheduled renewal and listener startup. The foreground UI showed Registered and Video. No call was placed by Codex.

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk = 'android/app/build/outputs/apk/debug/app-debug.apk'
if ((& $adb shell getprop ro.product.model).Trim() -ne 'SM-X520') {throw 'Expected Galaxy Tab SM-X520'}
& $adb install -r $apk
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
& $adb shell am start -W -n com.facenative.android/.MainActivity
Start-Sleep -Seconds 6
& $adb shell pidof com.facenative.android
& $adb shell dumpsys package com.facenative.android | Select-String 'lastUpdateTime=' | ForEach-Object Line
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$appPid=(& $adb shell pidof com.facenative.android)
if ($appPid) { 
$events=(& $adb logcat -d --pid=$appPid -v brief)
$events | Select-String -Pattern 'Started APNs FaceTime signaling listener|FaceNativeEngine initialized|Reregistering in \d+ seconds|Could not start FaceTime listener|panicked at|Fatal signal|FATAL EXCEPTION|Loaded libfacenative_core.so|FaceNativeEngine::init failed' | ForEach-Object { $_.Matches[0].Value } | Select-Object -Last 10
"events $($events.Count)"
}
$ui=(& $adb exec-out uiautomator dump /dev/tty) -join ''
foreach ($name in @("com.facenative.android","Registered","Settings","Video","Check renewal","Push disconnected","Sign In","Checking registration","Preview Dialer Screen")) { if($ui.Contains($name)){ $name } }

```

Live video and audio with another participant remain unverified. No registration changes were made.

# Intermittent iPhone 6 relay

Status: BUILT (push activation bypassed by reusing the iPhone 6 device push identity; FaceTime IDS registration succeeded 2026-12-20)

## Goal and scope

Use the existing iPhone relay and normal IDS renewal process. Show the saved registration time, next scheduled renewal, actual registration and push state, a manual relay availability check, and reminders for renewal or failure. Correct onboarding for the legacy relay. Keep music and the phone unchanged. Do not promise an offline window, change Apple account settings, or place live calls.

## Files and checks

- Rust auth, engine, signaling, JNI and existing rustpush keystore dependency in Cargo.toml and lock. Initialize encrypted identity storage before restore and keep the renewal listener across socket changes. Observe the current identity, including early refresh requests. Preserve existing auth on a failed connectivity check.
- Android manifest, main activity, onboarding, dialer registration status, repository and bridge, renewal logic, receiver, tests. Update setup docs.
- Verify release JNI build, Kotlin unit tests, lint, APK and connected device discovery. Live testing requires an available Android handset and paired relay.

### Relay checks on 2026-12-20

- Release JNI build: the existing `%TEMP%\facenative-relay-build.log` ends in success. The library (02:48:35) is newer than `auth.rs`, `engine.rs`, `lib.rs` and `signaling.rs`. Not rebuilt after that.
- From `android`, with JDK 21: `gradlew.bat testDebugUnitTest lintDebug assembleDebug --console=plain` exited 0 in 1m 7s. 19 tests passed (CallLifecycle 7, CoreMapping 3, Registration 6, VoicePcm 3). Lint: 0 errors, 42 warnings.
- `adb install -r app-debug.apk` succeeded on a Samsung SM-X520 (Android 17, arm64-v8a). The app starts, loads the native library, shows the relay card and has an empty crash log.
- The default bridge requires a token. `POST https://registration-relay.beeper.com/api/v1/bridge/get-version-info` with no code and no token returned 401 twice. In the [bridge source](https://github.com/beeper/registration-relay/blob/HEAD/internal/api/auth.go) that is the missing access token response; without token checks a missing code gives 400.
- The bridge is open source and has no token check unless `REGISTRATION_RELAY_VALIDATE_AUTH_URL` is set. The iPhone provider's bridge URL is configurable. The user then approved a self-hosted bridge.
- Self-hosted bridge: `C:\Projects\facenative-bridge` (see its README), upstream commit 07b20603, published through Tailscale Funnel at `<private bridge address>`, `/api/v1` only. `node test/fake-iphone.mjs` passed 9 of 9 locally including a bridge restart. `node test/public.mjs` passed 9 of 9 through the public address. Public `/`, `/health` and `/metrics` return 404. The tests use a simulated iPhone, not the real relay.
- Connect button fix: typing after the pre-filled Beeper address made it invalid with no explanation. The address field now has a clear button and an error message, and accepts `Https://` or no scheme. `gradlew.bat testDebugUnitTest lintDebug assembleDebug` exit 0, 19 tests passed, 0 lint errors. Checked on the SM-X520 with a dummy code, Connect not pressed.
- The real iPhone relay works: the tablet saved iPhone7,2 / 12.5.8 / 16H88 details through the bridge.
- Sign-in failed with a plist error. Apple's GsService2 randomly answers with an HTML 503 page, which the library parsed as a plist (reproduced with a made-up account; the user's own reply was not captured). Now retried up to 5 times, then reported as busy. The app also passed the raw password where rustpush expects its SHA-256; fixed. Changes are in `scripts/rustpush-signin.patch` and `rust/src/auth.rs`.
- `cargo test -p icloud_auth --features remote-anisette-v3 --lib gsa_retry` (from apple-private-apis): exit not recorded, 2 passed. `scripts/build-rust-android.ps1` exit 0. `gradlew.bat testDebugUnitTest lintDebug assembleDebug` exit 0, 19 tests passed. Installed on the SM-X520.
- Open: push activation failed with "Failed to parse Albert Cert!". On 2026-12-20 13:24 the user signed in successfully, but Albert answered HTTP 200 with an empty dict on every activation try, so there was no push keypair or token and IDS registration failed before asking the iPhone for validation data (the one bridge request at 13:23:44, HTTP 200, belongs to the earlier IDS authentication; the tablet clock is 39 s ahead). All ten `certs/fairplay` files are byte-identical copies of upstream's `legacy-fairplay` certificate, which upstream CI calls "fake Fairplay keys" and which expired 2024-10-11. Likely cause, not proven. Upstream does not publish working keys. iPhone read-only check (2026-12-20): iPhone7,2 iOS 12.5.8 jailbroken, reachable on the LAN only. It has a live Apple push identity: IDS aps registered, production, tokenAcked, connected to Apple; iCloud signed in; device activated (UseRaptorCerts). The APNs cert+key sit in /var/Keychains/keychain-2.db (class-encrypted); no on-device sqlite3/openssl/keychain_dump/ldid/plutil. Reusing it needs key extraction (install a dump tool or offline keychain decrypt) and risks clashing with the phone's own push when both are online. Decision pending with user.
- Not tested: FaceTime registration, push connection, renewal, offline behavior, live calls.

### Push-identity reuse result on 2026-12-20

- Root cause of the empty-dict Albert loop confirmed and fixed: `APSState.token` used a custom `deserialize_with` without `#[serde(default)]`, so any saved aps.plist with a seeded keypair but no token (token is None until the courier issues one) failed to parse entirely; `load_plist` swallowed the error to None, `unwrap_or_default` dropped the keypair, and `do_connect` fell back to Albert activation. Added `#[serde(default)]` to the token field (missing token = None). Carried in `scripts\rustpush-pushid.patch` alongside the `KeyPairNew` re-export.
- With the iPhone 6 device APNs cert+key seeded into app filesDir, `auth::maybe_provision_push_identity` imports the key and writes aps.plist before connect. Log confirms: provisioning ran, `rustpush::aps: Generating APS` then `Updated` with NO `Activating` and NO Albert call, Apple ID authenticated, `rustpush::ids::user: registering!`, then `identity_manager: Reregistering in ~3.89M seconds` (the ~45-day reschedule only set after a successful IDS registration). On-device aps.plist now carries a courier-issued token; ids_users.plist and account.json written; registered handles: two email addresses and a phone number.
- App force-stopped immediately after registration to release the shared identity. Push-identity clash with the iPhone (one live push connection per identity) remains the operating tradeoff; live-call path still unverified.

# FaceNative one-to-one audio

Status: BUILT

## Goal and scope

Fix the AAC/EVS mismatch for incoming and outgoing native calls. Send mono AAC-ELD, 24 kHz, 480 samples per frame, length-prefixed RTP payload 104. Use the same codec for loopback. Accept EVS from peers via a dedicated decoder. Keep AAC-LC and screen audio out of the microphone path. Leave account setup and video codecs unchanged.

## Files and verification

- Add rust/audio with native codec and packet tests. Wire it into rust/Cargo.toml, Cargo.lock, src/{lib,engine,media_bridge,signaling}.rs and the rustpush audio patch under scripts. Apply the patch in build-rust-android.ps1.
- Update Kotlin AudioEngine, CallMediaController and JNI callbacks, plus unit tests, license notices, README and architecture notes.
- Run host codec tests, ARM64 release build, Android unit tests, lint, APK verification and ADB discovery. Exercise real calls only with a connected configured phone and an authorized test peer.

### Audio checks on 2026-12-20

All paths below are relative to `C:\Projects\facenative-android` unless specified. The checkout has no commits on master. Sources and test data are untracked. The rustpush checkout is ignored, so both patches must remain in scripts.

- `git status --short --branch` exited 0.
- `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\prepare-evs.ps1` exited 0. The script checks the archive hash before extracting the decoder sources.
- `git -C third_party/rustpush apply ../../scripts/rustpush-audio.patch` exited 0 after correcting the context in the initial patch. The build checks for a previously applied patch.
- [rustpush's payload map](https://github.com/OpenBubbles/rustpush/blob/b3c96c23e1aae78d1229ebaccb12027624f1eaff/src/avconference.rs) and the [one-to-one audio implementation](https://github.com/gavinsan33/openbubbles-app/blob/852f274294ac26e3b08a3fd7eb3cbaf10884f3a5/rust/src/ft_media.rs) informed the wire format. Peer interoperability still needs a device test.
- The [3GPP EVS archive](https://www.3gpp.org/ftp/Specs/archive/26_series/26.443/26443-j00.zip) supplied both reference tools. In `%TEMP%\facenative-evs-ref-26443-j00-954976`, `build.ps1` recorded the MSVC commands. The first link lacked ntohl and ntohs. Linking Ws2_32.lib fixed it, exit 0. `python fixtures.py` exited 0. It generated a mono 48 kHz PCM16 tone of 28,800 samples at 1 kHz and ran these commands, each exit 0.

```powershell
.\EVS_cod.exe -no_delay_cmp -mime 13200 48 tone.48k tone-13200.mime
.\EVS_dec.exe -no_delay_cmp -mime 48 tone-13200.mime decoded-13200.48k
.\EVS_cod.exe -no_delay_cmp -mime 24400 48 tone.48k tone-24400.mime
.\EVS_dec.exe -no_delay_cmp -mime 48 tone-24400.mime decoded-24400.48k
```

The test data pairs 30 compact frames per rate (remove the 16-byte MIME header and each one-byte ToC) with the reference PCM. The tests check the 48 kHz output against both references with a 50 dB signal-to-error threshold, then check the 24 kHz tone, three EVS packet forms, damaged frames, mode changes, AAC-ELD framing and timestamps.

From `rust` with Rust 1.100.1, the final runs all exited 0.

```powershell
cargo fmt --manifest-path audio/Cargo.toml
cargo fmt --manifest-path audio/Cargo.toml -- --check
cargo clippy --manifest-path audio/Cargo.toml --target-dir target/audio-host --all-targets --locked -- -D warnings
cargo test --manifest-path audio/Cargo.toml --target-dir target/audio-host --locked
```

One decoder unit test and four integration tests passed. Earlier `cargo test --manifest-path audio/Cargo.toml --target-dir target/audio-host --offline` runs exited 101 during development before the guard include path and evs.rs were in place, then 0. Two initial Clippy runs exited 101 for constant-size chunks. Switching to typed sample pairs resolved all four findings.

From the project root the following ARM64 link check exited 0. The output exported all three functions and depended on libc, liblog, libm and libdl.

```powershell
$ndk="$env:LOCALAPPDATA/Android/Sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin"
$evs=(Get-Item rust/target/aarch64-linux-android/release/build/facenative-audio/*/out/libfacenative_evs.a).FullName
$fdk=(Get-Item rust/target/aarch64-linux-android/release/build/fdk-aac-sys/*/out/libfdk-aac.a).FullName
$probe=Join-Path $env:TEMP "facenative-codecs-probe.so"
& "$ndk/aarch64-linux-android21-clang.cmd" -shared '-Wl,--no-undefined' '-Wl,-u,fn_evs_decode' '-Wl,-u,aacEncEncode' '-Wl,-u,aacDecoder_DecodeFrame' $evs $fdk -lc++_static -lc++abi -llog -lm -o $probe
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
& "$ndk/llvm-readelf.exe" --dynamic-table $probe | Select-String 'NEEDED' | ForEach-Object Line
& "$ndk/llvm-nm.exe" --dynamic --defined-only $probe | Select-String 'fn_evs_decode|aacEncEncode|aacDecoder_DecodeFrame' | ForEach-Object Line
```

From `android`, set `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"`. `.\gradlew.bat testDebugUnitTest lintDebug` exited 0 with 13 tests passed, none skipped. Lint reported 0 errors and 40 warnings. See [lint report](../android/app/build/reports/lint-results-debug.html).

From `rust` with the environment in `scripts/build-rust-android.ps1`, these were the ARM64 dependency checks.

| Command | Exit | Result |
| --- | --- | --- |
| `cargo ndk -t arm64-v8a build --release -p rustpush -p fdk-aac-sys --offline` | 0 | No compilation. cargo-ndk panicked with unknown package rustpush. |
| `cargo ndk --manifest-path Cargo.toml -t arm64-v8a build --release -p rustpush -p fdk-aac-sys --offline` | 101 | FDK needed log/log.h. Added the NDK logging shim through CPATH. Offline resolution had also changed rustls-native-certs. |
| `cargo update -p rustls-native-certs --precise 0.8.5` | 0 | Restored the existing version. |
| `cargo ndk --manifest-path Cargo.toml -t arm64-v8a build --release -p rustpush -p facenative-audio --locked` | 0 | Both release dependencies built. rustpush reported 328 warnings. |

From the project root, `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-rust-android.ps1` exited 0. The release library built in 18m 48s including waiting for the dependency build. From `android` with the same JDK, `.\gradlew.bat testDebugUnitTest assembleDebug` exited 0. All 13 tests passed (7 lifecycle, 3 mapping, 3 PCM). Gradle could not strip libfacenative_core.so and packaged it unchanged.

From the project root, the exact APK and checkout verification commands were as follows.

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-21"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk
"apksigner exit $LASTEXITCODE"
@'
from zipfile import ZipFile
from pathlib import Path
import os, re, subprocess
app = Path("android/app")
apk = app / "build/outputs/apk/debug/app-debug.apk"
lib = Path("arm64-v8a/libfacenative_core.so")
so = app / "src/main/jniLibs" / lib
assert so.read_bytes() == Path("rust/target/aarch64-linux-android/release/libfacenative_core.so").read_bytes()
with ZipFile(apk) as z:
    assert z.testzip() is None
    assert all(n in z.namelist() for n in ["assets/licenses/audio.txt", "assets/licenses/FDK-AAC.txt"])
    assert any(b"nativeSendAudioPcm" in z.read(n) and b"onAudioPcm" in z.read(n) for n in z.namelist() if n.endswith(".dex"))
    assert any(b"Lcom/facenative/android/core/NativeBridge;" in z.read(n)
               for n in z.namelist() if n.endswith(".dex"))
    assert z.read("lib/" + lib.as_posix()) == so.read_bytes()
sdk = Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
nm = sdk / "ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe"
symbols = subprocess.check_output([nm, "--dynamic", "--defined-only", so], text=True)
bridge = app / "src/main/kotlin/com/facenative/android/core/NativeBridge.kt"
expected = set(re.findall(r"external fun (\w+)", bridge.read_text(encoding="utf-8")))
actual = set(re.findall(r"Java_com_facenative_android_core_NativeBridge_(\w+)", symbols))
assert expected and expected == actual, (expected - actual, actual - expected)
print("APK bytes", apk.stat().st_size, "ARM64 bytes", so.stat().st_size, "matching JNI exports", len(actual))
'@ | & 'C:/Python314/python.exe' -
"check exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" --dynamic-table android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String NEEDED | ForEach-Object Line
"readelf exit $LASTEXITCODE"
& "$env:JAVA_HOME/bin/javap.exe" -classpath android/app/build/tmp/kotlin-classes/debug -s com.facenative.android.core.NativeBridge com.facenative.android.core.NativeCallback | Select-String 'AudioPcm' -Context 0,1
"javap exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" devices
"ADB exit $LASTEXITCODE"
git status --short --branch
git -C third_party/rustpush diff --check -- src/avconference.rs
"diff exit $LASTEXITCODE"
git -C third_party/rustpush apply --reverse --check ../../scripts/rustpush-audio.patch
"patch exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\zipalign.exe" -c -P 16 4 android/app/build/outputs/apk/debug/app-debug.apk
"zipalign exit $LASTEXITCODE"
& "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -l android/app/src/main/jniLibs/arm64-v8a/libfacenative_core.so | Select-String 'LOAD' | ForEach-Object Line
"ELF exit $LASTEXITCODE"
```

All checks above exited 0. The signed APK is 118,349,906 bytes. Integrity, both notices, PCM methods in DEX, all 16 JNI exports and both `([B)V` signatures checked out. The packaged 28,577,072-byte library matched the release output. It needs only liblog, libm, libz, libdl and libc. All four LOAD segments use 0x4000 alignment. The APK passed zipalign for 16 KB pages. No device appeared in ADB. Installation, microphone and speaker tests, loopback on hardware, and live incoming and outgoing calls were skipped pending a configured ARM64 phone and a consenting peer. Group calls, shared screen audio, and AMR-WB IO were outside this change. Review third-party licensing before redistribution.

Both handoff checks exited 0 from the project root. The memory router returned the updated project state. The vault files are untracked, so diff --check covered tracked files only.

```powershell
& 'C:/Python314/python.exe' 'C:/Users/bolua/.codex/scripts/obsidian-memory.py' --state
"memory exit $LASTEXITCODE"
git -C "$HOME/Documents/ClaudeMemoryVault" diff --check -- projects/facenative-android
"vault diff exit $LASTEXITCODE"
```

## Prior call setup and lifecycle

Completed 2026-12-19

## Goal

Resume the native Android FaceTime work after the first APK build. Make a restored account listen for calls, and let an answered one-to-one call start and stop media.

## Scope and files

1. Use the registered FaceTime identity for lookups and renewal. Keep a reproducible rustpush compatibility patch in scripts, applied by build-rust-android.ps1. Document it in README.md.
2. Restore the listener, propagate startup errors and preserve the incoming media mode in rust/src/{engine,signaling,state,media_bridge}.rs. Bound JNI callback lifetimes and order participant events after setup.
3. Handle matching peer, failure and hangup events in Android core, Telecom, MainActivity, CallMediaController and call/dialer UI. Restore the selected camera state when the call screen reopens. Cover lifecycle and stale events with unit tests.
4. Verify the APK and record results and remaining device checks here.

## Out of scope

No iMessage registration, account changes, live calls to other people, group calling, codec replacements or redesign.

## Verification

From the project root, build the ARM64 library with scripts/build-rust-android.ps1. Compile the Rust unit tests for Android. Run Gradle testDebugUnitTest and assembleDebug from android, check the library inside the APK, and check ADB availability. Exercise loopback, cold start, answer and hangup on Android when available.

### Commands and results

Root is `C:\Projects\facenative-android`. Relative directories below are under that checkout.

| Directory | Command | Exit and result |
|---|---|---|
| Root | `git status --short --branch` | 0. Initial master branch, project untracked. |
| Root | `git -C third_party/rustpush apply --check ../../scripts/rustpush-facetime.patch` | 0. Clean patch check. |
| Root | `git -C third_party/rustpush apply ../../scripts/rustpush-facetime.patch` | 0. Applied to the pinned checkout. |
| Root | `git -C third_party/rustpush apply --reverse --check ../../scripts/rustpush-facetime.patch` | 0. Local patch present. |
| Root | `git -C third_party/rustpush diff --check -- src/ids/identity_manager.rs src/lib.rs` | 0. No whitespace errors. Existing dependency Cargo.lock changes preserved. |
| rust | `cargo ndk -t arm64-v8a test --lib --no-run --release --locked` | 0. Test target compiled using the environment setup from scripts/build-rust-android.ps1. No Android runtime attached. |
| android | `.\gradlew.bat testDebugUnitTest` | 0. First pass, 9 passed before the camera regression test was added. |
| android | `.\gradlew.bat --offline help --task lintDebug` | 0. Confirmed task. |
| android | `.\gradlew.bat --offline lintDebug` | 1. Missing cached com.android.tools.lint:lint-gradle:31.9.1. |
| android | `.\gradlew.bat lintDebug` | 0. Download succeeded. No errors, 40 warnings covering dependency versions, app icon, PiP, backup rules and ChromeOS ABI. |
| Root | `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-rust-android.ps1` | 0. Release core built, 26,020,640 bytes. rustpush emitted 328 warnings. |
| android | `.\gradlew.bat testDebugUnitTest assembleDebug` | 0. All 10 tests passed, no skips. Gradle packaged the release library unchanged after a strip warning. SDK XML and deprecated API warnings. |
| Root | `& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify android/app/build/outputs/apk/debug/app-debug.apk` | 0. Debug signature verified. |
| Root | `& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" devices` | 0. No device listed. |
| Root | `& 'C:/Python314/python.exe' 'C:/Users/bolua/.codex/scripts/obsidian-memory.py' --state` | 0. New project handoff resolves. |

The Gradle and signature checks used `$env:JAVA_HOME = "$HOME\.jdks\temurin-21"`. From root this archive check exited 0. The debug APK contained the new Kotlin class, all 16 JNI exports and the exact release library.

```powershell
@'
from zipfile import ZipFile
from pathlib import Path
import os, re, subprocess
app = Path("android/app")
apk = app / "build/outputs/apk/debug/app-debug.apk"
lib = Path("arm64-v8a/libfacenative_core.so")
so = app / "src/main/jniLibs" / lib
assert so.read_bytes() == Path("rust/target/aarch64-linux-android/release/libfacenative_core.so").read_bytes()
with ZipFile(apk) as z:
    assert z.testzip() is None
    assert any(b"Lcom/facenative/android/core/CallLifecycleKt;" in z.read(n)
               for n in z.namelist() if n.endswith(".dex"))
    assert z.read("lib/" + lib.as_posix()) == so.read_bytes()
sdk = Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
nm = sdk / "ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe"
symbols = subprocess.check_output([nm, "--dynamic", "--defined-only", so], text=True)
bridge = app / "src/main/kotlin/com/facenative/android/core/NativeBridge.kt"
expected = set(re.findall(r"external fun (\w+)", bridge.read_text(encoding="utf-8")))
actual = set(re.findall(r"Java_com_facenative_android_core_NativeBridge_(\w+)", symbols))
assert expected and expected == actual, (expected - actual, actual - expected)
print("APK bytes", apk.stat().st_size, "ARM64 bytes", so.stat().st_size, "matching JNI exports", len(actual))
'@ | & 'C:/Python314/python.exe' -
```

### Device checks still required

1. Run local video loopback, simulate incoming audio, answer and decline. Return to a video call with the camera disabled and check it stays off.
2. On a paired test account, reopen FaceNative and check for an incoming invitation before placing any outgoing call. Verify the caller, audio or video mode, pickup, remote hangup and dismissed notification.
3. With a consenting test peer, verify outgoing dialing, two-way media, cancellation while ringing and release of the camera and microphone. Check PT 104 and PT 108 reception, intelligibility and latency. H.264 fallback also needs verification against the native HEVC sender.
