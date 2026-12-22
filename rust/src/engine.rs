use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use anyhow::{anyhow, Result};
use jni::objects::{GlobalRef, JValue};
use jni::JavaVM;
use log::{info, warn};
use tokio::runtime::{Builder, Runtime};

use crate::auth::AuthManager;
use crate::loopback::{LoopbackSession, LOOPBACK_CALL_GUID};
use crate::media_bridge::MediaSink;
use crate::signaling::{SignalingManager, SignalingSink};
use crate::state::{AuthState, CallEvent, MediaControlEvent, StatePaths};

struct JniCallback {
    jvm: JavaVM,
    target: GlobalRef,
}

impl JniCallback {
    fn call_json(&self, method: &str, json: &str) {
        let mut env = match self.jvm.attach_current_thread_permanently() {
            Ok(env) => env,
            Err(e) => {
                warn!("JNI attach failed for {method}: {e}");
                return;
            }
        };
        let jstr = match env.new_string(json) {
            Ok(s) => env.auto_local(s),
            Err(e) => {
                warn!("JNI new_string failed for {method}: {e}");
                return;
            }
        };
        let res = env.call_method(
            &self.target,
            method,
            "(Ljava/lang/String;)V",
            &[JValue::Object(jstr.as_ref())],
        );
        if let Err(e) = res {
            warn!("JNI callback {method} threw: {e}");
            let _ = env.exception_clear();
        }
    }

    fn save_keys(&self, bytes: &[u8]) -> Result<()> {
        let mut env = self.jvm.attach_current_thread_permanently()?;
        let data = env.auto_local(env.byte_array_from_slice(bytes)?);
        let result = env.call_method(&self.target, "saveIdentityKeys", "([B)Z", &[JValue::Object(data.as_ref())]);
        if env.exception_check()? {
            env.exception_clear()?;
            return Err(anyhow!("Could not save identity keys"));
        }
        anyhow::ensure!(result?.z()?, "Could not save identity keys");
        Ok(())
    }

    fn emit_auth(&self, state: &AuthState) {
        if let Ok(json) = serde_json::to_string(state) {
            self.call_json("onAuthEvent", &json);
        }
    }

    fn call_pcm(&self, method: &str, data: &[u8]) {
        let mut env = match self.jvm.attach_current_thread_permanently() {
            Ok(env) => env,
            Err(_) => return,
        };
        let arr = match env.byte_array_from_slice(data) {
            Ok(a) => env.auto_local(a),
            Err(_) => return,
        };
        let res = env.call_method(
            &self.target,
            method,
            "([B)V",
            &[JValue::Object(arr.as_ref())],
        );
        if res.is_err() {
            let _ = env.exception_clear();
        }
    }

    fn call_video_frame(
        &self,
        method: &str,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp: u32,
        rotation_deg: i32,
    ) {
        let mut env = match self.jvm.attach_current_thread_permanently() {
            Ok(env) => env,
            Err(_) => return,
        };
        let arr = match env.byte_array_from_slice(data) {
            Ok(a) => env.auto_local(a),
            Err(_) => return,
        };
        let res = env.call_method(
            &self.target,
            method,
            "(IZ[BII)V",
            &[
                JValue::Int(codec),
                JValue::Bool(is_config as u8),
                JValue::Object(arr.as_ref()),
                JValue::Int(timestamp as i32),
                JValue::Int(rotation_deg),
            ],
        );
        if res.is_err() {
            let _ = env.exception_clear();
        }
    }
}

impl SignalingSink for JniCallback {
    fn on_registration(&self, status: serde_json::Value) {
        self.call_json("onRegistrationStatus", &status.to_string());
    }

    fn on_call_event(&self, event: CallEvent) {
        if let Ok(json) = serde_json::to_string(&event) {
            self.call_json("onCallEvent", &json);
        }
    }
}

impl MediaSink for JniCallback {
    fn on_video_frame(
        &self,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp: u32,
        rotation_deg: i32,
    ) {
        self.call_video_frame("onVideoFrame", codec, is_config, data, timestamp, rotation_deg);
    }

    fn on_screen_frame(
        &self,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp: u32,
        rotation_deg: i32,
    ) {
        self.call_video_frame("onScreenFrame", codec, is_config, data, timestamp, rotation_deg);
    }

    fn on_audio_pcm(&self, data: &[u8]) {
        self.call_pcm("onAudioPcm", data);
    }

    fn on_screen_audio_pcm(&self, data: &[u8]) {
        self.call_pcm("onScreenAudioPcm", data);
    }

    fn on_media_control(&self, event: MediaControlEvent) {
        if let Ok(json) = serde_json::to_string(&event) {
            self.call_json("onMediaControl", &json);
        }
    }
}

pub struct FaceNativeEngine {
    pub rt: Runtime,
    pub auth: Arc<AuthManager>,
    pub signaling: Arc<SignalingManager>,
    pub loopback: Arc<LoopbackSession>,
    loopback_audio: Mutex<Option<(facenative_audio::Transmitter, facenative_audio::Receiver)>>,
    loopback_rotation_deg: AtomicI32,
    callback: Mutex<Option<Arc<JniCallback>>>,
}

static ENGINE: OnceLock<Arc<FaceNativeEngine>> = OnceLock::new();

impl FaceNativeEngine {
    pub fn init(data_dir: String, jvm: JavaVM, callback_obj: GlobalRef, keys: &[u8]) -> Result<Arc<Self>> {
        let cb = Arc::new(JniCallback {
            jvm,
            target: callback_obj,
        });

        if let Some(existing) = ENGINE.get() {
            *existing.callback.lock().unwrap() = Some(cb.clone());
            let state = existing.rt.block_on(existing.auth.get_status());
            cb.emit_auth(&state);
            return Ok(existing.clone());
        }

        let paths = StatePaths::new(data_dir);
        paths.ensure_dir()?;

        // Android Keystore protects the entire serialized store before it reaches disk.
        use keystore::software::{SoftwareKeystore, SoftwareKeystoreState, NoEncryptor, plist_to_bin};
        let key_state: SoftwareKeystoreState = if keys.is_empty() {
            anyhow::ensure!(!paths.ngm_identity().exists() && !paths.aps_state().exists(),
                "Cannot restore an existing registration without its keys");
            SoftwareKeystoreState::default()
        } else {
            plist::from_bytes(keys)?
        };
        let key_sink = cb.clone();
        keystore::init_keystore(SoftwareKeystore {
            state: std::sync::RwLock::new(key_state),
            encryptor: NoEncryptor,
            update_state: Box::new(move |state| {
                let result = plist_to_bin(state).map_err(anyhow::Error::from)
                    .and_then(|data| key_sink.save_keys(&data));
                if result.is_err() {
                    key_sink.emit_auth(&AuthState::Error {
                        message: "Could not save identity keys. Check Android storage.".into(),
                    });
                }
            }),
        });

        let rt = Builder::new_multi_thread()
            .worker_threads(4)
            .thread_name("facenative-rt")
            .enable_all()
            .build()?;

        let engine = Arc::new(Self {
            rt,
            auth: Arc::new(AuthManager::new(paths.clone())),
            signaling: Arc::new(SignalingManager::new(paths)),
            loopback: LoopbackSession::new(),
            loopback_audio: Mutex::new(None),
            loopback_rotation_deg: AtomicI32::new(0),
            callback: Mutex::new(Some(cb.clone())),
        });

        let _ = ENGINE.set(engine.clone());

        let state = engine.rt.block_on(engine.auth.get_status());
        if matches!(state, AuthState::Registered { .. }) {
            // Reconnect off the Android main thread before announcing readiness.
            let auth = engine.auth.clone();
            let sig = engine.signaling.clone();
            engine.rt.spawn(async move {
                Self::publish_auth(&auth, &sig, Some(cb), Ok(state)).await;
            });
        } else {
            cb.emit_auth(&state);
        }
        info!("FaceNativeEngine initialized");
        Ok(engine)
    }

    pub fn get() -> Result<Arc<Self>> {
        ENGINE
            .get()
            .cloned()
            .ok_or_else(|| anyhow!("FaceNativeEngine not initialized"))
    }

    fn cb(&self) -> Option<Arc<JniCallback>> {
        self.callback.lock().unwrap().clone()
    }

    pub fn emit_auth(&self, state: &AuthState) {
        if let Some(cb) = self.cb() {
            cb.emit_auth(state);
        }
    }

    pub fn emit_call(&self, event: CallEvent) {
        if let Some(cb) = self.cb() {
            cb.on_call_event(event);
        }
    }

    pub fn configure_relay(&self, host: String, code: String, beeper_token: Option<String>) {
        let auth = self.auth.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            match auth.configure_relay(host, code, beeper_token).await {
                Ok(state) => {
                    if let Some(c) = cb {
                        c.emit_auth(&state);
                    }
                }
                Err(e) => {
                    if let Some(c) = cb {
                        c.emit_auth(&AuthState::Error {
                            message: e.to_string(),
                        });
                    }
                }
            }
        });
    }

    async fn publish_auth(
        auth: &AuthManager,
        sig: &SignalingManager,
        callback: Option<Arc<JniCallback>>,
        result: Result<AuthState>,
    ) {
        let Some(cb) = callback else { return };
        let state = match result {
            Ok(state @ AuthState::Registered { .. }) => {
                match sig.start_listener(auth, cb.clone(), true).await {
                    Ok(_) => state,
                    Err(e) => AuthState::Error {
                        message: format!("Could not start FaceTime listener: {e}"),
                    },
                }
            }
            Ok(state) => state,
            Err(e) => AuthState::Error { message: e.to_string() },
        };
        cb.emit_auth(&state);
    }

    pub fn sign_in_apple(&self, email: String, password: String) {
        let auth = self.auth.clone();
        let sig = self.signaling.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            if let Some(c) = &cb {
                c.emit_auth(&AuthState::SigningIn);
            }
            let result = auth.sign_in_apple(email, password).await;
            Self::publish_auth(&auth, &sig, cb, result).await;
        });
    }

    pub fn submit_two_factor(&self, code: String) {
        let auth = self.auth.clone();
        let sig = self.signaling.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            let result = auth.submit_two_factor(code).await;
            Self::publish_auth(&auth, &sig, cb, result).await;
        });
    }

    pub fn register_ids(&self) {
        let auth = self.auth.clone();
        let sig = self.signaling.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            if let Some(c) = &cb {
                c.emit_auth(&AuthState::RegisteringIds);
            }
            let result = auth.register_ids().await;
            Self::publish_auth(&auth, &sig, cb, result).await;
        });
    }

    pub fn update_network_interfaces(&self, ips: Vec<String>) {
        let sig = self.signaling.clone();
        self.rt.spawn(async move {
            sig.update_local_interfaces(ips).await;
        });
    }

    // Called only on an Android IO worker. No tokens or session keys cross JNI.
    pub fn move_call(&self, action: &str, guid: &str, data: &str) -> Result<String> {
        self.rt.block_on(async {
            let sig = &self.signaling;
            let limit = if action == "join" { 35 } else { 20 };
            tokio::time::timeout(std::time::Duration::from_secs(limit), async {
                match action {
                    "list" => {
                        sig.ensure_started(&self.auth, self.cb().ok_or_else(|| anyhow!("No callback"))?).await?;
                        return sig.nearby_calls().await;
                    }
                    "discovery" => return sig.discovery(guid).await,
                    "refresh_media" => {
                        let bridge = sig.active_bridge().filter(|b| b.guid == guid)
                            .ok_or_else(|| anyhow!("Call changed"))?;
                        bridge.refresh_media().await?;
                    }
                    "link" => return sig.session_link(guid).await,
                    "guest" => return sig.guest_prompt(guid).await,
                    "approve" | "deny" => sig.admit_guest(guid, data, action == "approve").await?,
                    "join" => {
                        let sink = self.cb().ok_or_else(|| anyhow!("No callback"))?;
                        sig.join_existing(serde_json::from_str(data)?, sink).await?;
                    }
                    _ => return Err(anyhow!("Unknown call move action")),
                }
                Ok("ok".to_string())
            }).await?
        })
    }

    pub fn validate_target(&self, target: String) -> bool {
        let Some(cb) = self.cb() else {
            return false;
        };
        let auth = self.auth.clone();
        let sig = self.signaling.clone();
        self.rt
            .block_on(sig.validate_target(&auth, cb, &target))
            .unwrap_or(false)
    }

    pub fn start_call(&self, targets: Vec<String>, is_video: bool, caller: String) -> String {
        let Some(cb) = self.cb() else {
            return String::new();
        };
        let auth = self.auth.clone();
        let sig = self.signaling.clone();
        match self.rt.block_on(sig.start_call(
            &auth,
            cb.clone(),
            cb.clone(),
            targets,
            is_video,
            caller,
        )) {
            Ok(guid) => guid,
            Err(e) => {
                warn!("start_call failed: {e}");
                cb.on_call_event(CallEvent::Failed {
                    guid: String::new(),
                    error: e.to_string(),
                });
                String::new()
            }
        }
    }

    pub fn answer_call(&self, guid: String, is_video: bool) {
        if guid == LOOPBACK_CALL_GUID {
            for ev in self.loopback.answer(is_video) {
                self.emit_call(ev);
            }
            return;
        }
        let Some(cb) = self.cb() else {
            return;
        };
        let auth = self.auth.clone();
        let sig = self.signaling.clone();
        self.rt.spawn(async move {
            use futures::FutureExt;
            // A dropped Tokio task would otherwise strand the UI in Connecting.
            let join = sig.answer_call(&auth, cb.clone(), cb.clone(), &guid, is_video);
            let result = std::panic::AssertUnwindSafe(join).catch_unwind().await;
            let error = match result {
                Ok(Ok(())) => return,
                Ok(Err(e)) => e.to_string(),
                Err(_) => "FaceTime media setup was interrupted".to_owned(),
            };
            warn!("answer_call failed during incoming setup");
            cb.on_call_event(CallEvent::Failed { guid, error });
        });
    }

    pub fn decline_call(&self, guid: String) {
        if guid == LOOPBACK_CALL_GUID {
            self.loopback_audio.lock().unwrap().take();
            self.emit_call(self.loopback.end());
            return;
        }
        let sig = self.signaling.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            if let Err(e) = sig.decline_call(&guid).await {
                warn!("decline_call error: {e}");
            }
            if let Some(c) = cb {
                c.on_call_event(CallEvent::Ended {
                    guid,
                    reason: "declined".to_string(),
                });
            }
        });
    }

    pub fn end_call(&self, guid: String) {
        if guid == LOOPBACK_CALL_GUID {
            self.loopback_audio.lock().unwrap().take();
            self.emit_call(self.loopback.end());
            return;
        }
        let sig = self.signaling.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            if let Err(e) = sig.end_call(&guid).await {
                warn!("end_call error: {e}");
            }
            if let Some(c) = cb {
                c.on_call_event(CallEvent::Ended {
                    guid,
                    reason: "local_hangup".to_string(),
                });
            }
        });
    }

    pub fn set_video_enabled(&self, guid: String, enabled: bool) {
        if guid == LOOPBACK_CALL_GUID {
            self.loopback.set_video_enabled(enabled);
            return;
        }
        let sig = self.signaling.clone();
        self.rt.spawn(async move {
            if let Err(e) = sig.set_video_enabled(enabled).await {
                warn!("set_video_enabled error: {e}");
            }
        });
    }

    /// The decoder lost its reference pictures and needs a full frame. False if nobody can be asked.
    pub fn request_remote_keyframe(&self, screen: bool) -> bool {
        let Some(bridge) = self.signaling.active_bridge().filter(|b| b.can_request_keyframe(screen)) else {
            return false;
        };
        self.rt.spawn(async move {
            bridge.send_keyframe_request(if screen { 3 } else { 1 }, 4).await;
        });
        true
    }

    pub fn set_screen_enabled(&self, guid: String, enabled: bool) {
        if guid == LOOPBACK_CALL_GUID {
            if let Some(cb) = self.cb() {
                cb.on_media_control(MediaControlEvent::RemoteScreenShare {
                    guid,
                    active: enabled,
                });
            }
            return;
        }
        let sig = self.signaling.clone();
        self.rt.spawn(async move {
            if let Err(e) = sig.set_screen_enabled(enabled).await {
                warn!("set_screen_enabled error: {e}");
                if enabled {
                    return;
                }
            }
            sig.announce_screen(&guid, enabled).await;
        });
    }

    pub fn set_video_orientation(&self, rotation_deg: i32, is_back: bool, is_mirrored: bool) {
        self.loopback_rotation_deg
            .store(rotation_deg.rem_euclid(360), Ordering::Relaxed);
        let sig = self.signaling.clone();
        self.rt.spawn(async move {
            sig.set_video_orientation(rotation_deg, is_back, is_mirrored).await;
        });
    }

    pub fn upgrade_to_video(&self, guid: String) {
        if guid == LOOPBACK_CALL_GUID {
            self.loopback.set_video_enabled(true);
            self.emit_call(CallEvent::VideoUpgraded { guid });
            return;
        }
        let sig = self.signaling.clone();
        let cb = self.cb();
        self.rt.spawn(async move {
            match sig.upgrade_to_video(&guid).await {
                Ok(()) => {
                    if let Some(c) = cb {
                        c.on_call_event(CallEvent::VideoUpgraded { guid });
                    }
                }
                Err(e) => warn!("upgrade_to_video error: {e}"),
            }
        });
    }

    pub fn start_loopback_call(&self, is_video: bool, incoming: bool) -> String {
        let audio = match facenative_audio::open() {
            Ok(audio) => audio,
            Err(error) => {
                self.emit_call(CallEvent::Failed { guid: String::new(), error: error.into() });
                return String::new();
            }
        };
        *self.loopback_audio.lock().unwrap() = Some(audio);
        for ev in self.loopback.start(is_video, incoming) {
            self.emit_call(ev);
        }
        LOOPBACK_CALL_GUID.to_string()
    }

    pub fn send_video_frame(
        &self,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp: u32,
        width: u16,
        height: u16,
    ) {
        if self.loopback.is_active() {
            if let Some(cb) = self.cb() {
                if self.loopback.is_video() {
                    let rot = self.loopback_rotation_deg.load(Ordering::Relaxed);
                    cb.on_video_frame(codec, is_config, data, timestamp, rot);
                }
                if let Some(ctrl) = self.loopback.record_video_frame(is_config) {
                    cb.on_media_control(ctrl);
                }
            }
            return;
        }

        if let Some(bridge) = self.signaling.active_bridge() {
            if let Err(e) = bridge.push_video_frame(codec, is_config, data, timestamp, width, height)
            {
                warn!("push_video_frame error: {e}");
            } else if is_config {
                self.rt.spawn(async move { bridge.refresh_video().await; });
            }
        }
    }

    pub fn send_screen_frame(
        &self,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp: u32,
        width: u16,
        height: u16,
    ) {
        if self.loopback.is_active() {
            if let Some(cb) = self.cb() {
                cb.on_screen_frame(codec, is_config, data, timestamp, 0);
            }
            return;
        }

        if let Some(bridge) = self.signaling.active_bridge() {
            if let Err(e) = bridge.push_screen_frame(codec, is_config, data, timestamp, width, height)
            {
                warn!("push_screen_frame error: {e}");
            } else if is_config {
                self.rt.spawn(async move { bridge.refresh_screen().await; });
            }
        }
    }

    pub fn send_screen_audio_pcm(&self, data: &[u8], timestamp: u32) {
        if self.loopback.is_active() { return; }
        let Some(bridge) = self.signaling.active_bridge() else { return };
        match bridge.push_screen_audio_pcm(data, timestamp) {
            Ok(true) => {
                self.rt.spawn(async move {
                    if let Err(e) = bridge.announce_screen_sound().await {
                        warn!("Share sound announcement failed: {e}");
                    }
                });
            }
            Ok(false) => {}
            Err(e) => warn!("Share sound send failed: {e}"),
        }
    }

    pub fn send_audio_pcm(&self, data: &[u8]) {
        if self.loopback.is_active() {
            if !self.loopback.record_audio_frame() { return; }
            let pcm = {
                let mut audio = self.loopback_audio.lock().unwrap();
                let Some((tx, rx)) = audio.as_mut() else { return };
                tx.packet(data).and_then(|packet| {
                    packet.map(|(bytes, _)| rx.decode(facenative_audio::Payload::AacEld, bytes)).transpose()
                })
            };
            match pcm {
                Ok(Some(bytes)) => if let Some(cb) = self.cb() { cb.on_audio_pcm(&bytes); },
                Ok(None) => {}
                Err(e) => warn!("Loopback audio: {e}"),
            }
        } else if let Some(bridge) = self.signaling.active_bridge() {
            if let Err(e) = bridge.push_audio_pcm(data) {
                warn!("Microphone send failed: {e}");
            }
        }
    }
}
