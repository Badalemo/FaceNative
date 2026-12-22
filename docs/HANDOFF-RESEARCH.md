# Can FaceNative move an active FaceTime call between iPhone and Galaxy Tab?

Research snapshot for the installed SM-X520 build. The goal is the same conversation and remote caller, one explicit switch on the destination, no redial, no link, no QR code, no permanent third device and no loss of the original call on failure. Both directions matter. No app changes or live calls were made in this investigation.

## Decision

The most useful first experiment is a call to an **exact email address enabled for FaceTime on both devices**, with the Tab already listening. Establish whether the Tab sees the iPhone and remote peer join the same session. Reverse the experiment with the Tab originating the call and watch for an existing-call indication on iPhone **without** sending another invitation. The vendored sender already includes the user's own handle in its delivery set. This is the strongest lead for a low-disruption reverse path.

There are three distinct discovery cases.

| What the destination knows | Best evidence available | Decision |
| --- | --- | --- |
| It saw both devices join and kept running | Live FaceTime messages and in-memory participant records | Test the existing muted pickup. Original stays connected until verified. |
| It previously saw the session but restarted | Saved group, report and participant data with uncertain age | Treat as a recovery candidate only. Require fresh confirmation. |
| It never received anything for this call | No session identifier, membership or authorized relay context | Neither the local list nor the relay methods inspected can discover it. A new authorized source of session information is required. |

The reported call belongs in the last category **based on the evidence available**. It started after the update, only iPhone rang, the listener had started at 15:58:50, and the Tab requested both FaceTime topics. There was no logged participant join or call parsing error in that window. The upstream handler can return no event silently. We cannot tell whether delivery failed, the address differed, the envelope was ignored, or the particular call did not send sibling-device state. The later camera configuration failure is a separate media problem. Starting a foreground service earlier would not by itself explain this result.

## What a native switch must accomplish

[Apple's FaceTime transfer guide](https://support.apple.com/en-gb/guide/iphone/iph74e013a95/26/ios/26) describes the same Apple Account, matching selected FaceTime contact information, a destination confirmation, and an option on the original device to switch back. It lists iOS 16, iPadOS 16 and macOS 13 or later for iPhone, iPad and Mac transfer. The iPhone 6 on iOS 12.5.8 cannot serve as that native reference. The main iPhone's version and selected addresses remain unverified.

[General Handoff prerequisites](https://support.apple.com/guide/iphone/hand-off-tasks-between-devices-iphcec5d0a9d/26/ios/26) include proximity, Handoff enabled, Bluetooth and Wi-Fi. [Apple Platform Security](https://support.apple.com/guide/security-pdf/handoff-security-secf78dbe639/web) describes trusted device pairing using APNs, protected Bluetooth Low Energy advertisements and optional peer-to-peer Wi-Fi for larger app payloads. [FaceTime security](https://support.apple.com/en-hk/guide/security-pdf/seca331c55cd/web) separately describes initial signaling through APNs, device identity checks and protected media. These sources do not publish the FaceTime-specific handoff payload, transport sequence or acknowledgement rules. It would be unsafe to infer that capturing a nearby advertisement, receiving an invitation, or knowing the same account completes all three.

A practical target design follows. These are proposed implementation states. Apple's internal sequence remains undocumented.

1. **Eligible.** Verify account, exact address, distinct device and current availability. Offer only one unambiguous session. Suppress stale or conflicting evidence.
2. **Offered.** Destination displays a user-confirmed switch. Bind the offer to this conversation, peer set, original endpoint and a short-lived attempt. Reject duplicates and late acceptances.
3. **Preparing.** Target joins that conversation with sending muted and camera off. The source keeps its media path. On any timeout, leave only the provisional target leg.
4. **Receiving.** Identify the remote peer independently of the user's other endpoint. Require actual decoded playback progress and, if expected, rendered video. Silence and intentional camera-off must be supported. A participant count alone cannot prove this.
5. **Commit.** Obtain explicit confirmation that the destination is usable. A native automatic release needs an authenticated control path to the original endpoint and reliable acknowledgement. Until proven, the user alone leaves on the original device. Switch the input route and unmute only as directed.
6. **Settle.** Rebuild any senders still bound to the departing endpoint. Check two-way audio and video, prevent duplicate ringing and provide a safe return path. Preserve the source on cancellation, decline, failed admission, speaker failure, camera failure or ambiguous identity.

## How the current stack discovers calls

Source baseline is rustpush `b3c96c23e1aae78d1229ebaccb12027624f1eaff` with local changes in other files. Git blob identities matched upstream [facetime.rs](https://github.com/OpenBubbles/rustpush/blob/master/src/facetime.rs) and [facetime.proto](https://github.com/OpenBubbles/rustpush/blob/master/src/facetime.proto) at inspection. The comparison covers those two files only. [OpenBubbles](https://github.com/OpenBubbles/openbubbles-app/blob/rustpush/README.md) advertises making and answering FaceTime calls. That alone establishes no cross-device transfer support.

Paths in this section are relative to the checkout. `vendor/` below abbreviates `third_party/rustpush/src/`. The build uses that checkout per [Cargo.toml](../rust/Cargo.toml). The app's patches and Android wrapper matter independently of upstream.

| Layer | File and line | Finding |
| --- | --- | --- |
| Activation | `rust/src/auth.rs:302-330,435-455` | Apple Account registration for FaceTime and video. Restored UI addresses aggregate registrations. A working iMessage session elsewhere cannot establish FaceTime routing here. |
| Address selection | `rust/src/signaling.rs:332-350`, `vendor/ids/identity_manager.rs:451-457` | Outgoing uses the first available primary service handle. It may differ from the iPhone's selected caller ID. Compare the actual selected handle, not just counts. |
| Listener | [signaling.rs](../rust/src/signaling.rs) lines 99-151, 185-263 | Subscribes to the continuous connection, restores a plist, passes incoming messages into the FaceTime client and records emitted events. A lagged receiver logs a gap. |
| Incoming filter | `vendor/facetime.rs:523-535,1475-1505` | Handles multi and video through IDS. QuickRelay updates look up a known session. Other messages and incomplete envelopes can yield no event. Other registered subservices have no demonstrated active-call directory. |
| Conversation model | `vendor/facetime.proto:5-42,73-125,225-250` | Invitations, response elsewhere, membership, participant updates, resend and activity types exist. No identified account-wide list or transfer operation. Numeric gaps establish nothing. |
| Command 207 | `vendor/facetime.rs:1581-1653` | On a matching join envelope, records the sender, participant ID, device token, membership and available report metadata. Same-handle sender and target can suppress ringing while still producing a join. |
| Command 209 | `vendor/facetime.rs:289-302,1655-1695` | A membership snapshot can carry a report and active participants. It clears previous active flags, can lack device tokens for new entries and does not create a fresh join event per listed participant. Some updates change state without an emitted event. |
| Command 242 | `vendor/facetime.rs:1503-1577` | Invitation, decline and response elsewhere have distinct effects. An answered-elsewhere notification is insufficient evidence that media is live. |
| Picker | [moves.rs](../rust/src/signaling/moves.rs) lines 8-64, 84-123 | Scans locally known sessions, rejects local connection, ringing, missing identifiers or report timing, local token, stale or incomplete participants, and requires another own device plus a peer. Every active participant needs an observed join within four hours of this process. Four hours is an app rule. |
| UI | `android/app/src/main/kotlin/com/facenative/android/` under `MainActivity.kt`, `core/MoveCall.kt`, `ui/MoveCallDialog.kt` | Rechecks on resume, signaling changes and manual refresh. The invitation indicator covers the whole app process. Refresh cannot ask iPhone what is running. |

### Two overlooked relay messages

There is a genuine source of **within-call** activity data. It has boundaries.

* `vendor/ids/qr.proto:178-194,219-229` defines InfoRequest and InfoResponse. The latter has participant ID lists including lightweight and virtual participants. The request has flags and an optional access token. No working call site for this request was found in the Rust implementation. The response supplies no directory of account calls. A schema alone cannot establish that an operation works, is read-only, or is available to this client.
* `vendor/ids/qr.proto:377-409` defines SessionInfo including peer streams, join and leave records, participant changes and generations. `vendor/ids/link.rs:2494-2500,2620-2679` already processes these updates on an existing link. It derives activity from published peer streams. An empty stream list may be ambiguous. Membership, current publication and human presence are different observations.
* `vendor/ids/link.rs:3165-3167,3229,3302`, `vendor/ids/identity_manager.rs:633-665` and `vendor/facetime.rs:538-585` show how a link is created. Allocation needs a handle, members and an existing group identifier. It can bind a relay and import media state. A cold start with no known conversation cannot use this as an account-wide search. Do not probe historic calls by trying to join each one.
* The strongest recovery experiment is to correlate authorized, naturally received session updates with a previously observed group. Test whether changes in participant generation and identity can safely confirm a saved session. Validate behavior on a controlled existing connection first. A stale record alone should never light up Join.

## iPhone to Galaxy Tab

The immediate experiment is to separate **address routing** from **same-account propagation**. In Settings > Apps > FaceTime on iPhone, compare both reachability and the selected caller ID with the Tab's locally displayed registration. [Apple documents phone-number setup separately](https://support.apple.com/en-us/108758). An email registered on both devices is a useful control for a call normally addressed to a phone number. A service registration for an email is insufficient evidence for that phone number. An address match is necessary for this test, never a guarantee of delivery.

For an incoming call, record whether the Tab receives the remote invitation, then the iPhone's same-account join, then any change in ringing state. Also test a call **originated on iPhone**, where no incoming ring on the Tab is expected. If a sibling join exists but the other participant is absent, a membership update might explain missing information. A response elsewhere could equally describe a dismissal. Neither event should independently turn the call into an eligible candidate.

The existing native path revalidates the selected candidate under a write lock, clones the session, calls `join(false)`, and attaches media. It uses a 25-second native timeout with a bounded cleanup attempt. Android starts muted with camera off and has a separate 30-second connecting watchdog in `core/FaceNativeRepository.kt:183-216`. These are sequential stages. The state lock can delay incoming updates during a slow join. Revalidate the attempt after attaching and handle a simultaneous remote hangup. Distinguish sending silent PCM from guaranteeing a completely receive-only session.

An earlier process might have seen both joins, then died. Handle that separately from a Tab that never received the call. If the app has no session and no new messages, repeatedly reopening the picker supplies no new evidence.

## Galaxy Tab to main iPhone

**First test the path that sends no additional invitation.** `rust/src/signaling.rs:332-355` creates a new conversation for an ordinary outgoing call. `vendor/facetime.rs:844-878` includes the sender handle in its members. Lines 960-1028 resolve member devices and distinguish remote invitation from same-handle information. `vendor/ids/identity_manager.rs:960-974` excludes the sending push endpoint on ordinary sends. A distinct sibling endpoint might therefore learn about the call. It remains unknown whether stock iOS displays anything actionable from those events. Check the iPhone call indicator, FaceTime app and existing conversation before trying any additional signaling. A new outgoing call is a failed transfer.

**A targeted invitation is a separate, experimental fallback.** `vendor/facetime.rs:1449-1472` can send an invitation for an existing group, but the public helper resolves every eligible endpoint on each supplied address. `vendor/ids/identity_manager.rs:267-298,918-927` has lower-level per-endpoint filters. UUID resolution depends on a Messages-specific private cache. FaceNative registers only FaceTime services. Neither a reliable mapping to the user's main iPhone nor stock iPhone acceptance of a self-invite has been demonstrated. A display name, address or first result cannot identify the intended handset. Sharing an endpoint identity could also make two devices indistinguishable. Do not assume that is happening here.

Three blockers must be solved before even a controlled targeted test.

1. A standalone invitation references a group. The receiving endpoint might lack the join context for that group. A normal invitation could ring, be suppressed or create a different call experience. [Apple supports joining invited group calls](https://support.apple.com/guide/iphone/make-a-group-facetime-call-iph405ab67de/ios), which leaves same-account self-invitations unproven.
2. A decline currently reaches `leave(session)` in `vendor/facetime.rs:1532-1540` **before** FaceNative sees the event. The bridge guard in `rust/src/signaling.rs:230-250` covers answered-elsewhere only. A UI patch cannot protect the source. Reject ambiguous targets, correlate optional invitation responses separately from primary call termination, and test late and duplicate declines offline first.
3. One-to-one media must survive overlap. The original call must remain usable on failure. An endpoint-specific acknowledgement and verified remote media are prerequisites for any automatic departure.

Do not ship an “invite myself” button that rings every address or silently expands the participant list. A second user identity would change the privacy and membership model. Approval and an audible ring would also fall short of the requested native interaction.

## The overlap problem

[MediaBridge](../rust/src/media_bridge.rs) lines 179-203, 212-235 converts a nonempty participant set into a boolean. Only an empty set clears the senders. Stream selection is ignored and new senders use one-to-one mode. `vendor/avconference.rs:3993-4024,4176,4240` tracks participant identities, requests transitions between one and multiple participants, and fixes a one-to-one sender to one participant at construction.

If the set changes from {peer} to {peer, other own device} to {peer}, or if one ID is replaced without ever reaching zero, a sender may address a departed device. This is a code risk, not a reproduced failure. The active participant count can also become positive before the intended peer's audio has played. `core/CallLifecycle.kt` maps that count to Connected. `rust/src/state.rs:286-307` distinguishes some own-device departures from remote hangup. It relies on the current set of local handles, so multiple aliases need explicit coverage.

Track actual peer identities, media mode and stream generation. Invalidate obsolete senders on changes, confirm stream selection, and verify both uplink and downlink. Do not pick an arbitrary first participant. A source that is already talking must keep its working stream until the destination is ready. Verify camera-off, muted calls, Bluetooth changes, a simultaneous hangup and a return switch. Local loopback alone cannot exercise this.

## Background listening and session recovery

### Listener lifetime

The existing `MainActivity.kt:56` starts `core/PushForegroundService.kt:28-81`. It announces listening at service creation, uses dataSync while idle, promotes during calls and returns START_STICKY. Android notification visibility does not establish APNs health. The earlier response understated this existing listener.

* With target SDK 36, [Android's background time budget](https://developer.android.com/develop/background-work/services/fgs/timeout) limits background dataSync to six hours across a 24-hour window on Android 15 and later. Bringing the app to the foreground resets the timer. The current service lacks the timeout callback. It must stop promptly on timeout or risk a crash. This does not explain an event missed within minutes of startup.
* [Service type restrictions](https://developer.android.com/develop/background-work/services/fgs/service-types) bar starting dataSync and phoneCall from boot on this target. `core/RenewalReminder.kt:16-46` restores a reminder. It does not restart listening. Reserve phoneCall for ongoing calls. Evaluate specialUse only if the actual use qualifies and the distribution channel accepts it. Do not claim permanent availability. Offer an explicit reopen action on boot or timeout.
* [Doze](https://developer.android.com/training/monitoring-device-state/doze-standby) can suspend network access. A direct socket needs locked-screen and network-switch tests. FCM needs a sender that already knows of a call. It cannot supply missing Apple session information on its own. A separate always-on service would change the user's independence requirement.
* Track service, connected socket, token readiness, registration, topic subscription, listener task health, last successful event and dropped-event gaps separately. `rust/src/signaling.rs:99-151,185-222,260-263` can reuse an installed client without establishing that its task is alive. Rebuild dead listeners once per account generation and surface persistence failures. Distinguish a connected push channel from the absence of recent calls.
* Check whether the system permits [full-screen incoming notifications](https://developer.android.com/about/versions/14/behavior-changes-14). `telecom/FaceNativeConnectionService.kt:78-92` handles presentation after the event reaches Android. This can explain a silent UI despite an invitation. It cannot manufacture missing joins.

### Recovery design

[Signaling startup](../rust/src/signaling.rs) already loads `facetime.plist`. `vendor/facetime.rs:114-121,172-202,474-480` persists records including participant metadata. Ring state, the active connection, AV configuration and initiator state are skipped. Cleanup is count-based. Saved participants may look active after the call has ended. The in-process join timestamps in `rust/src/signaling/moves.rs` intentionally prevent a stale session from being treated as live.

1. Keep the existing records account-scoped and private. Review retention, atomic writes and protection at rest. Avoid duplicating raw participant data. Cache a bounded recovery marker with a short expiry, account generation and terminal status only if it adds value.
2. On restart, distinguish **previously observed**, **waiting for fresh evidence**, **eligible** and **ended**. Never recreate a live socket or monotonic timestamp from wall-clock age. Reject changed identities, old reports and records belonging to another account.
3. Reconcile a newly received join or a sufficiently complete, independently validated session update. The wire timestamp and local receipt time serve different purposes. A delayed old join can look new if judged only by receipt time. Keep terminal markers so late messages cannot resurrect an ended call. A dropped broadcast or reconnect gap should trigger revalidation.
4. A reconnect cannot be assumed to replay all events. [Apple's public provider documentation](https://developer.apple.com/documentation/usernotifications/sending-notification-requests-to-apns) describes best-effort delivery. Its app notification storage rules do not establish FaceTime's private replay behavior.
5. Keep recent or incomplete records separate from actionable calls. A warm restart may become recoverable if fresh evidence arrives. A never-observed call still needs discovery.

## Other approaches checked

| Approach | What it can contribute | Missing piece |
| --- | --- | --- |
| [Apple app Handoff](https://developer.apple.com/documentation/foundation/implementing-handoff-in-your-app) | Transfer the developer's own activity among related apps with the same Team ID | No documented way to receive Apple's FaceTime activity in Android or write to FaceTime's transfer UI. |
| Companion on the main iPhone with [CXCallObserver](https://developer.apple.com/documentation/callkit/cxcallobserver) and [CXCall](https://developer.apple.com/documentation/callkit/cxcall) | With user opt-in, explore whether a foreground companion sees an active system call and can signal an availability hint to the Tab | Local call UUID and flags have no established mapping to a FaceTime group and report ID. Cannot infer call type, remote party or transfer eligibility from presence alone. Background delivery unproven. |
| [CallKit](https://developer.apple.com/documentation/CallKit) or [LiveCommunicationKit](https://developer.apple.com/documentation/livecommunicationkit) | Manage the app's own calls and system integration | No documented operation here to move another provider's active FaceTime media to Android. |
| [Group Activities](https://developer.apple.com/documentation/GroupActivities) | Synchronize app content during SharePlay | A shared activity is distinct from ownership of FaceTime audio and video. |
| [Accessory notifications](https://developer.apple.com/documentation/accessorynotifications) or [Nearby Interaction](https://developer.apple.com/documentation/NearbyInteraction) | Notification forwarding on eligible accessories or proximity | Neither documents a FaceTime session grant. No assumption the Tab qualifies. |
| [Public BLE research](https://petsymposium.org/popets/2019/popets-2019-0057.php) and [Continuity dissector](https://github.com/furiousMAC/continuity) | Background on advertisement categories and proximity | The cited 2019 study predates FaceTime transfer on iOS 16. A nearby device is insufficient evidence for a specific active call. |
| [FaceTime URL schemes](https://developer.apple.com/library/archive/featuredarticles/iPhoneURLScheme_Reference/FacetimeLinks/FacetimeLinks.html) or shortcuts | Start a call to an address | Redial fails the same-call requirement. Guest links and QR flows are excluded. |
| Reims-Go Mac | If eligible, a positive control for Apple-to-Apple Handoff with the same selected address | A VM's iMessage success cannot establish local Bluetooth, Handoff eligibility, or FaceTime readiness. A permanent Mac bridge changes the requirement. |
| iPhone 6 activation relay | Supplies registration support in this setup | Registration is separate from ongoing call state. No evidence it observes the main phone's conversation. |

The field annotated “supports handoff” in `vendor/relay.rs:200-203` is metadata. No implementation of the advertised control flow was found there. The public materials and source reviewed do not establish that native transfer is impossible. They do establish that toggling this flag, keeping the listener alive, or reading an activity UUID cannot be presented as a verified solution.

## Discriminating tests

Run with a consenting peer and noncritical calls. No invitation or new call is part of this report. The current build lacks the detailed diagnostics below. Collect totals, elapsed times, event categories, and booleans only. No raw push payloads, accounts, contact details, session IDs, device tokens, audio or images. Existing upstream debug output can contain sensitive data, so use narrow counters in code instead of sharing logs.

| Priority | Trial | What decides the next step |
| --- | --- | --- |
| 1 | Tab awake and listening. Peer calls the common email. Answer on main iPhone. Repeat separately with phone number if normally used. | Email succeeds and number fails suggests address routing. Neither succeeds requires checking the actual subscription and incoming envelope stages. |
| 2 | Main iPhone initiates a normal call to the same consenting peer with matched caller ID. | No ring on the Tab is expected for a same-handle join. Look for two distinct live endpoints and a valid report. If both arrive but the list is empty, inspect the precise eligibility rejection. |
| 3 | Tab originates the ordinary call. Inspect stock iPhone for an existing session and switch controls. | If stock iOS already offers Join, test it with the Tab still connected. If only recents appear, stop. Do not redial. |
| 4 | Compare a directly addressed call with a prearranged Group FaceTime call. | A group-only success defines a narrower supported mode. It does not prove direct transfer. |
| 5 | Compare leaving the UI, a process restart after observed joins, and a cold launch after the call began with no prior observation. | Separate a warm in-memory session from a restored one and a completely unknown one. Check for a fresh 207 or 209 and stale-event rejection. |
| 6 | Repeat after tablet sleep, Wi-Fi change, long idle, timeout and reboot. | Distinguish service state, socket health, topic restoration, notification eligibility and actual incoming traffic. |
| 7 | Simulate participant sets changing from one to two to one, one to a different one, duplicates, decline, timeout, late leave and cancellation. | Unit tests must preserve the primary call, remove obsolete senders and avoid activation on ambiguous peers before attempting a targeted invitation. |
| 8 | With an eligible destination, move and return during the same conversation. | Both people confirm two-way media, same conversation, no second ring, no unintended participant or open mic, and no interruption on a failed switch. Measure time to first decoded audio, video and recovery. |

### Proposed diagnostics in priority order

1. In `rust/src/signaling.rs` and the FaceTime handler, count relevant topic receipt, successful envelope parsing, ignored category, join, snapshot, ringing, response elsewhere, leave, and broadcast loss **before** silent returns. Add a resettable observation window for one test. Separate incoming address type and same-device, sibling and remote roles without storing identifiers.
2. In `rust/src/signaling/moves.rs`, return an exclusion category for each rejected candidate during local diagnosis. Distinguish missing report, membership, peer, own endpoint, token, stale evidence, active local bridge and ringing. Account for updates which change the stored session but emit no Kotlin event. Recheck after a listener generation change.
3. In `rust/src/media_bridge.rs` and the Android media controller, expose whether the intended peer's decoder and playback progressed. Never mark a switch successful based on the local preview or generic participant count. Require confirmed outgoing delivery and a successful return trial.
4. Add timeout-safe listener behavior and restore pending sessions only after fresh validation. Test teardown and retry without manipulating a live user's calls. Any needed vendored changes must be reproducible through the repository's existing patch workflow.

**Stopping condition.** If both devices are reachable at the exact same address and the Tab consistently receives no sibling state, Android-only discovery cannot infer that missing conversation. If the iPhone receives state but provides no usable continuation path, the reverse direction remains blocked on a supported iOS mechanism. Keep these results separate. The user can still benefit from a verified one-way path without mislabeling it as native bidirectional Handoff.
