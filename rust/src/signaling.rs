mod moves;

use std::net::{IpAddr, Ipv4Addr};
use std::sync::Arc;

use anyhow::{anyhow, Context, Result};
use log::{info, warn};
use rustpush::avconference::{FTVideoCameraStatus, VideoRotation};
use rustpush::facetime::facetimep::ConversationActivitySession;
use rustpush::facetime::{FACETIME_SERVICE, FTClient, FTState, VIDEO_SERVICE};
use rustpush::{APSConnection, IdentityManager, IdentityResource, OSConfig};
use tokio::sync::Mutex;
use tokio::task::JoinHandle;
use uuid::Uuid;

use crate::auth::AuthManager;
use crate::media_bridge::{MediaBridge, MediaSink};
use crate::state::{map_ft_message, save_plist, unique_handles, CallEvent, StatePaths};

pub trait SignalingSink: Send + Sync + 'static {
    fn on_call_event(&self, event: CallEvent);
    fn on_registration(&self, status: serde_json::Value);
}

fn resource_label(state: &rustpush::ResourceState) -> &'static str {
    use rustpush::ResourceState::*;
    match state {
        Generated => "ready",
        Generating => "working",
        Failed(failure) if failure.retry_wait.is_some() => "retrying",
        Failed(_) | Closed => "stopped",
    }
}

// Mirror the manager's earliest service deadline. It is a scheduled refresh,
// never a guarantee of how long an offline provider will work.
fn registration_times(users: &[rustpush::IDSUser]) -> (Option<u64>, Option<i64>) {
    let now = chrono::Utc::now().timestamp();
    let mut last = None;
    let mut next = None;
    for user in users {
        for service in [&FACETIME_SERVICE, &VIDEO_SERVICE] {
            let Some(reg) = user.registration.get(service.name) else { return (None, None) };
            let Ok(delay) = reg.calculate_rereg_time_s() else { return (None, None) };
            let at = now.saturating_add(delay);
            last = Some(last.unwrap_or(reg.registered_at_s).min(reg.registered_at_s));
            next = Some(next.unwrap_or(at).min(at));
        }
    }
    (last.filter(|t| *t > 0), next)
}

fn caller_address(handles: &[String], selected: &str) -> Result<String> {
    if selected.is_empty() {
        return handles.first().cloned().context("No registered FaceTime address");
    }
    handles.iter().find(|s| s.as_str() == selected).cloned()
        .context("Choose a current FaceTime address before calling")
}

#[test]
fn caller_must_be_registered_on_facetime() {
    let handles = vec!["mailto:first@example.org".to_owned(), "tel:+15550100".to_owned()];
    assert_eq!(caller_address(&handles, "").unwrap(), handles[0]);
    assert_eq!(caller_address(&handles, &handles[1]).unwrap(), handles[1]);
    assert!(caller_address(&handles, "mailto:other@example.org").is_err());
    assert!(caller_address(&[], "").is_err());
}

pub struct SignalingManager {
    moves: Arc<Mutex<moves::MoveEvents>>,
    paths: StatePaths,
    ft_client: Mutex<Option<Arc<FTClient>>>,
    identity: Mutex<Option<IdentityManager>>,
    active_bridge: Arc<std::sync::Mutex<Option<Arc<MediaBridge>>>>,
    camera_status: Arc<std::sync::Mutex<FTVideoCameraStatus>>,
    /// The call and the screen sharing activity announced in it.
    screen_activity: Mutex<Option<(String, ConversationActivitySession)>>,
    cached_interfaces: Mutex<Vec<IpAddr>>,
    listener_task: Mutex<Option<JoinHandle<()>>>,
}

fn stop_bridge(bridges: &std::sync::Mutex<Option<Arc<MediaBridge>>>, guid: &str) -> bool {
    let mut slot = bridges.lock().unwrap();
    if let Some(bridge) = slot.take_if(|bridge| bridge.guid == guid) {
        bridge.shutdown();
        return true;
    }
    false
}

async fn leave_session(ft: &FTClient, guid: &str) -> Result<()> {
    let mut state = ft.state.write().await;
    if let Some(session) = state.sessions.get_mut(guid) {
        if session.connection.is_some() {
            ft.leave(session).await?;
        }
    }
    Ok(())
}

impl SignalingManager {
    pub fn new(paths: StatePaths) -> Self {
        Self {
            paths,
            moves: Arc::default(),
            ft_client: Mutex::new(None),
            identity: Mutex::new(None),
            active_bridge: Arc::default(),
            screen_activity: Mutex::new(None),
            camera_status: Arc::new(std::sync::Mutex::new(FTVideoCameraStatus {
                orientation: VideoRotation::NoRotation,
                is_mirrored: false,
                is_back: false,
                source: 0,
            })),
            cached_interfaces: Mutex::new(vec![IpAddr::V4(Ipv4Addr::UNSPECIFIED)]),
            listener_task: Mutex::new(None),
        }
    }

    pub async fn ensure_started(
        &self,
        auth: &AuthManager,
        sig_sink: Arc<dyn SignalingSink>,
    ) -> Result<Arc<FTClient>> {
        self.start_listener(auth, sig_sink, false).await
    }

    pub(crate) async fn start_listener(
        &self,
        auth: &AuthManager,
        sig_sink: Arc<dyn SignalingSink>,
        replace_registration: bool,
    ) -> Result<Arc<FTClient>> {
        // A live push task can still hold a rejected IDS registration after sign-in.
        let mut installed = self.ft_client.lock().await;
        if let Some(client) = installed.as_ref() {
            let mut listener = self.listener_task.lock().await;
            if !replace_registration && listener.as_ref().is_some_and(|task| !task.is_finished()) {
                return Ok(client.clone());
            }
            anyhow::ensure!(self.active_bridge().is_none(), "Cannot replace the listener during a call");
            if let Some(task) = listener.take() {
                task.abort();
                let _ = task.await;
            }
            *self.identity.lock().await = None;
            *installed = None;
            *self.moves.lock().await = moves::MoveEvents::default();
        }

        let relay = auth
            .relay_config
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("Validation Relay not configured"))?;
        let users = auth.ids_users.lock().await.clone();
        if users.is_empty() || users.iter().any(|user| {
            user.registration.get(FACETIME_SERVICE.name).is_none_or(|reg| reg.handles.is_empty())
                || !user.registration.contains_key(VIDEO_SERVICE.name)
        }) {
            return Err(anyhow!("Incomplete FaceTime registration. Register IDS again."));
        }
        let ngm = auth
            .ngm_identity
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("IDS NGM identity missing; register IDS first"))?;

        let conn: APSConnection = auth.ensure_aps_connection().await?;
        anyhow::ensure!(conn.state.read().await.token.is_some(), "Waiting for push registration");
        let mut rx = conn.messages_cont.subscribe();
        let cached_users = auth.ids_users.clone();
        let aps_path = self.paths.aps_state();
        let mut reconnected = conn.generated_signal.subscribe();
        let users_path = self.paths.ids_users();
        let mut times = registration_times(&users);
        let identity = IdentityResource::new(
            users,
            ngm,
            &[&FACETIME_SERVICE, &VIDEO_SERVICE],
            self.paths.id_cache(),
            conn.clone(),
            relay.clone() as Arc<dyn OSConfig>,
        ).await;
        let mut refreshed = identity.generated_signal.subscribe();
        let ids = identity.clone();
        let mut registration = identity.resource_state.subscribe();
        let mut push = conn.resource_state.subscribe();

        let ft_path = self.paths.facetime_state();
        let state: FTState = crate::state::load_plist(&ft_path).unwrap_or_default();
        let ft_client = Arc::new(
            FTClient::new(
                state,
                Box::new(move |updated| {
                    if let Err(e) = save_plist(&ft_path, updated) {
                        warn!("Failed to persist facetime.plist: {e}");
                    }
                }),
                conn.clone(),
                identity.clone(),
                relay as Arc<dyn OSConfig>,
            )
            .await,
        );

        // Ensure FTClient::interfaces is always populated before any connect_to_relay() call.
        let ips = self.cached_interfaces.lock().await.clone();
        ft_client.set_local_interfaces(&ips).await;

        let moves = self.moves.clone();
        let ft_loop = ft_client.clone();
        let bridges = self.active_bridge.clone();
        let handle = tokio::spawn(async move {
            info!("Started APNs FaceTime signaling listener");
            let mut saved = true;
            let mut push_saved = true;
            let topics = ["com.apple.private.alloy.facetime.multi", "com.apple.private.alloy.facetime.video"]
                .map(|s| openssl::sha::sha1(s.as_bytes()));
            let mut report = true;
            loop {
                if report {
                    sig_sink.on_registration(serde_json::json!({
                        "registeredAt": times.0,
                        "renewAt": times.1,
                        "registration": resource_label(&registration.borrow_and_update()),
                        "push": resource_label(&push.borrow_and_update()),
                        "saved": saved && push_saved,
                    }));
                    report = false;
                }
                use tokio::sync::broadcast::error::RecvError;
                let msg = tokio::select! {
                    changed = registration.changed() => {
                        if changed.is_err() { break; }
                        report = true;
                        continue;
                    }
                    changed = push.changed() => {
                        if changed.is_err() { break; }
                        report = true;
                        continue;
                    }
                    result = reconnected.recv() => {
                        if matches!(result, Err(RecvError::Closed)) { break; }
                        push_saved = save_plist(&aps_path, &*conn.state.read().await).is_ok();
                        report = true;
                        if !push_saved {
                            warn!("Could not persist the reconnected push state");
                        }
                        continue;
                    }
                    result = refreshed.recv() => {
                        if matches!(result, Err(RecvError::Closed)) { break; }
                        let users = ids.users.read().await.clone();
                        *cached_users.lock().await = users.clone();
                        times = registration_times(&users);
                        report = true;
                        saved = true;
                        if let Err(e) = save_plist(&users_path, &users) {
                            saved = false;
                            warn!("Failed to persist updated IDS keys: {e}");
                        }
                        continue;
                    }
                    result = rx.recv() => match result {
                        Ok(msg) => msg,
                        Err(RecvError::Lagged(n)) => {
                            moves.lock().await.gap(n);
                            warn!("APNs broadcast lagged by {n} messages");
                            continue;
                        }
                        Err(RecvError::Closed) => break,
                    }
                };
                if let Err(e) = ids.handle(msg.clone()).await {
                    warn!("IDS notification failed: {e}");
                }
                let relevant = matches!(&msg, rustpush::APSMessage::Notification { topic, .. } if topics.contains(topic));
                if relevant { moves.lock().await.topics += 1; }
                match ft_loop.handle(msg).await {
                    Ok(Some(msg)) => {
                        moves.lock().await.observe(&msg);
                        // RespondedElsewhere dismisses an invitation, not an established call.
                        if let rustpush::facetime::FTMessage::RespondedElsewhere { guid } = &msg {
                            if bridges.lock().unwrap().as_ref().is_some_and(|b| &b.guid == guid && b.has_live_peer()) {
                                continue;
                            }
                        }
                        let event = {
                            let state = ft_loop.state.read().await;
                            map_ft_message(&msg, &state)
                        };
                        let terminal = match &event {
                            CallEvent::Ended { guid, .. } | CallEvent::Declined { guid }
                            | CallEvent::RespondedElsewhere { guid } => Some(guid.clone()),
                            _ => None,
                        };
                        sig_sink.on_call_event(event);
                        if let Some(guid) = terminal {
                            if stop_bridge(&bridges, &guid) {
                                if let Err(e) = leave_session(&ft_loop, &guid).await {
                                    warn!("Failed to leave ended FaceTime session: {e}");
                                }
                            }
                        }
                    }
                    Ok(None) => {
                        if relevant { moves.lock().await.unhandled += 1; }
                    }
                    Err(_) => {
                        if relevant { moves.lock().await.errors += 1; }
                        warn!("FaceTime message processing failed");
                    }
                }
            }
        });

        *self.identity.lock().await = Some(identity);
        *installed = Some(ft_client.clone());
        *self.listener_task.lock().await = Some(handle);
        Ok(ft_client)
    }

    pub async fn retry_renewal(&self) {
        let Some(identity) = self.identity.lock().await.clone() else { return };
        if matches!(&*identity.resource_state.borrow(), rustpush::ResourceState::Failed(f) if f.retry_wait.is_some()) {
            // Retry the live manager, preserving the active listener and its identity.
            let _ = identity.refresh_now().await;
        }
    }

    pub async fn update_local_interfaces(&self, ip_strings: Vec<String>) {
        let mut parsed: Vec<IpAddr> = ip_strings
            .iter()
            .filter_map(|s| s.trim().parse::<IpAddr>().ok())
            .filter(|ip| !ip.is_loopback() && !ip.is_unspecified())
            .collect();
        if parsed.is_empty() {
            parsed.push(IpAddr::V4(Ipv4Addr::UNSPECIFIED));
        }
        *self.cached_interfaces.lock().await = parsed.clone();
        if let Some(client) = self.ft_client.lock().await.clone() {
            client.set_local_interfaces(&parsed).await;
        }
    }

    pub async fn validate_target(
        &self,
        auth: &AuthManager,
        sig_sink: Arc<dyn SignalingSink>,
        raw_target: &str,
    ) -> Result<bool> {
        let _ = self.ensure_started(auth, sig_sink).await?;
        let identity = self
            .identity
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("IdentityManager not ready"))?;

        let my_handles = identity.get_handles().await;
        let sender = my_handles
            .first()
            .cloned()
            .ok_or_else(|| anyhow!("No registered FaceTime handles"))?;
        let target = crate::state::normalize_handle(raw_target);
        let valid = identity
            .validate_targets(&[target.clone()], "com.apple.private.alloy.facetime.multi", &sender)
            .await
            .context("IDS FaceTime target validation failed")?;
        Ok(!valid.is_empty())
    }

    pub async fn start_call(
        &self,
        auth: &AuthManager,
        sig_sink: Arc<dyn SignalingSink>,
        media_sink: Arc<dyn MediaSink>,
        raw_targets: Vec<String>,
        is_video: bool,
        caller: String,
    ) -> Result<String> {
        let ft = self.ensure_started(auth, sig_sink.clone()).await?;
        let identity = self
            .identity
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("IdentityManager not ready"))?;

        let my_handles = identity.get_handles().await;
        let sender_handle = caller_address(&my_handles, &caller)?;

        let targets = unique_handles(&raw_targets);
        if targets.is_empty() {
            return Err(anyhow!("At least one valid phone number or Apple ID is required"));
        }

        // Guard against FTClient::connect_to_relay unwrapping None interfaces.
        let ips = self.cached_interfaces.lock().await.clone();
        ft.set_local_interfaces(&ips).await;

        let guid = Uuid::new_v4().to_string().to_uppercase();
        ft.create_session(guid.clone(), sender_handle, &targets, is_video)
            .await
            .context("Failed to create outgoing FaceTime session")?;

        // Publish ringing before the AV control task can deliver a peer event.
        let state = ft.state.read().await;
        let av = state.sessions.get(&guid).and_then(|s| s.connection.clone())
            .context("No media session for outgoing FaceTime call")?;
        sig_sink.on_call_event(CallEvent::OutgoingRinging {
            guid: guid.clone(),
            targets,
            is_video,
            is_loopback: false,
        });
        let bridge = match MediaBridge::attach(guid.clone(), av, media_sink, is_video, self.camera_status.clone()).await {
            Ok(bridge) => bridge,
            Err(e) => {
                drop(state);
                sig_sink.on_call_event(CallEvent::Failed { guid: guid.clone(), error: e.to_string() });
                let _ = leave_session(&ft, &guid).await;
                return Ok(String::new());
            }
        };
        *self.active_bridge.lock().unwrap() = Some(bridge);
        Ok(guid)
    }

    pub async fn answer_call(
        &self,
        auth: &AuthManager,
        sig_sink: Arc<dyn SignalingSink>,
        media_sink: Arc<dyn MediaSink>,
        guid: &str,
        is_video: bool,
    ) -> Result<()> {
        let ft = self.ensure_started(auth, sig_sink.clone()).await?;
        let ips = self.cached_interfaces.lock().await.clone();
        ft.set_local_interfaces(&ips).await;

        sig_sink.on_call_event(CallEvent::Connecting {
            guid: guid.to_string(),
        });

        let mut state = ft.state.write().await;
        let session = state.sessions.get_mut(guid)
            .ok_or_else(|| anyhow!("FaceTime session {guid} not found"))?;
        session.is_video = is_video;
        info!("Starting incoming FaceTime handshake");
        tokio::time::timeout(std::time::Duration::from_secs(30), ft.join(session, false))
            .await
            .context("Incoming FaceTime handshake timed out")?
            .inspect_err(|_| warn!("Incoming FaceTime join failed"))?;
        info!("Incoming FaceTime join completed");
        let av = session.connection.clone().context("No media session for incoming FaceTime call")?;
        drop(state);
        let bridge = MediaBridge::attach(guid.to_string(), av, media_sink, is_video, self.camera_status.clone()).await
            .inspect_err(|_| warn!("Incoming media bridge failed to start"))?;
        info!("Incoming media bridge ready");
        *self.active_bridge.lock().unwrap() = Some(bridge);
        Ok(())
    }

    pub async fn decline_call(&self, guid: &str) -> Result<()> {
        let ft = self
            .ft_client
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("Signaling not started"))?;
        let mut st = ft.state.write().await;
        if let Some(session) = st.sessions.get_mut(guid) {
            ft.decline_invite(session).await?;
        }
        Ok(())
    }

    pub async fn end_call(&self, guid: &str) -> Result<()> {
        if let Some(ft) = self.ft_client.lock().await.clone() {
            // Wait for a concurrent join to finish before removing its bridge.
            let mut state = ft.state.write().await;
            stop_bridge(&self.active_bridge, guid);
            if let Some(session) = state.sessions.get_mut(guid) {
                if session.connection.is_some() {
                    ft.leave(session).await?;
                }
            }
        }
        Ok(())
    }

    pub async fn set_video_enabled(&self, enabled: bool) -> Result<()> {
        let bridge = self.active_bridge.lock().unwrap().clone();
        if let Some(bridge) = bridge {
            bridge.set_video_enabled(enabled).await?;
        }
        Ok(())
    }

    pub async fn set_screen_enabled(&self, enabled: bool) -> Result<()> {
        let bridge = self.active_bridge.lock().unwrap().clone();
        if let Some(bridge) = bridge {
            bridge.set_screen_enabled(enabled).await?;
        }
        Ok(())
    }

    /// Test support for drawing and control: announces our screen share as an
    /// Apple activity, then asks the relay for its data channel. The share
    /// itself is already running and does not depend on any of this.
    pub async fn announce_screen(&self, guid: &str, enabled: bool) {
        const LIMIT: std::time::Duration = std::time::Duration::from_secs(10);
        let Some(ft) = self.ft_client.lock().await.clone() else { return };
        // Held throughout, so a stop waits for the start it withdraws.
        let mut current = self.screen_activity.lock().await;
        if !enabled {
            // A late stop must not withdraw another call's activity.
            let Some((_, activity)) = current.take_if(|(announced, _)| announced == guid) else { return };
            match tokio::time::timeout(LIMIT, ft.end_screen_share(guid, &activity)).await {
                Ok(Ok(())) => info!("SharePlay: screen sharing withdrawn"),
                Ok(Err(e)) => warn!("SharePlay: withdrawing failed: {e}"),
                Err(_) => warn!("SharePlay: withdrawing timed out"),
            }
            return;
        }
        if current.as_ref().is_some_and(|(announced, _)| announced == guid) {
            return;
        }
        let activity = match ft.screen_share_activity(guid).await {
            Ok(activity) => activity,
            Err(e) => return warn!("SharePlay: nothing to announce: {e}"),
        };
        // Kept even if sending fails: it may still go out late, and stopping
        // the share then has to withdraw it.
        *current = Some((guid.to_owned(), activity.clone()));
        match tokio::time::timeout(LIMIT, ft.announce_screen_share(guid, &activity)).await {
            Ok(Ok(())) => info!("SharePlay: screen sharing announced"),
            Ok(Err(e)) => warn!("SharePlay: announcing failed: {e}"),
            Err(_) => warn!("SharePlay: announcing timed out"),
        }
        drop(current);
        match tokio::time::timeout(LIMIT, ft.probe_activity_channel(guid)).await {
            Ok(Ok(())) => {}
            Ok(Err(e)) => warn!("SharePlay channel: request failed: {e}"),
            Err(_) => warn!("SharePlay channel: no answer"),
        }
    }

    pub async fn set_video_orientation(&self, rotation_deg: i32, is_back: bool, is_mirrored: bool) {
        {
            let mut cam = self.camera_status.lock().unwrap();
            cam.orientation = crate::media_bridge::degrees_to_rotation(rotation_deg);
            cam.is_back = is_back;
            cam.is_mirrored = is_mirrored;
        }
        let bridge = self.active_bridge.lock().unwrap().clone();
        if let Some(bridge) = bridge {
            bridge.sync_camera_orientation().await;
        }
    }

    pub async fn upgrade_to_video(&self, guid: &str) -> Result<()> {
        if let Some(ft) = self.ft_client.lock().await.clone() {
            ft.upgrade_to_video(guid, true).await?;
        }
        self.set_video_enabled(true).await?;
        Ok(())
    }

    pub fn active_bridge(&self) -> Option<Arc<MediaBridge>> {
        self.active_bridge.lock().unwrap().clone()
    }
}
