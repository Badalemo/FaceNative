use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, Weak};

use anyhow::{Context, Result};
use log::{debug, info, warn};
use rustpush::avconference::{
    AVControlCommand, AVSession, AnnexB, ChannelFrame, ChannelMessage, ChannelType,
    stream_group_fourcc, DecoderConfiguration, FTVideoCameraStatus, ImageDescription, VCControlData,
    VCGenerateKeyFrame, VCRateControl, VideoRotation, AudioSender, VideoSender,
};
use tokio::task::JoinHandle;

use crate::state::MediaControlEvent;

// Exercise the exact Android dependency helpers on the device test target.
#[cfg(test)]
#[path = "../../third_party/rustpush/src/facenative_media.rs"]
mod handshake_tests;
#[cfg(test)]
#[path = "../../third_party/rustpush/src/facenative_rate.rs"]
mod rate_tests;

/// Wire codec identifiers shared with Kotlin `NativeBridge`.
pub const CODEC_H265: i32 = 0;
pub const CODEC_H264: i32 = 1;
pub const CODEC_AAC: i32 = 2;
pub const CODEC_AAC48: i32 = 3;
pub const CODEC_EVS: i32 = 4;

pub trait MediaSink: Send + Sync + 'static {
    fn on_video_frame(&self, codec: i32, is_config: bool, data: &[u8], timestamp: u32, rotation_deg: i32);
    fn on_screen_frame(&self, codec: i32, is_config: bool, data: &[u8], timestamp: u32, rotation_deg: i32);
    fn on_audio_pcm(&self, data: &[u8]);
    /// Sound of the peer's screen share: 48 kHz interleaved stereo PCM16LE.
    fn on_screen_audio_pcm(&self, data: &[u8]);
    fn on_media_control(&self, event: MediaControlEvent);
}

pub fn rotation_to_degrees(rotation: VideoRotation) -> i32 {
    match rotation {
        VideoRotation::NoRotation => 0,
        VideoRotation::Rotate90Deg => 90,
        VideoRotation::Rotate180Deg => 180,
        VideoRotation::RotateMinus90Deg => 270,
    }
}

pub fn degrees_to_rotation(degrees: i32) -> VideoRotation {
    let norm = degrees.rem_euclid(360);
    match ((norm + 45) / 90) % 4 {
        0 => VideoRotation::NoRotation,
        1 => VideoRotation::Rotate90Deg,
        2 => VideoRotation::Rotate180Deg,
        3 => VideoRotation::RotateMinus90Deg,
        _ => VideoRotation::NoRotation,
    }
}

pub fn channel_type_to_codec(ch: ChannelType) -> i32 {
    match ch {
        ChannelType::H265 => CODEC_H265,
        ChannelType::H264 => CODEC_H264,
        ChannelType::Aac => CODEC_AAC,
        ChannelType::Aac48 => CODEC_AAC48,
        ChannelType::Evs => CODEC_EVS,
    }
}

/// Returns true if an Annex-B buffer contains HEVC VPS (32), SPS (33), AND PPS (34).
/// Must be checked before calling `ImageDescription::from_annex_b_hevc`, which unwraps internally.
pub fn has_complete_hevc_csd(annex_b: &[u8]) -> bool {
    let mut has_vps = false;
    let mut has_sps = false;
    let mut has_pps = false;
    for nal in AnnexB::new(annex_b) {
        if nal.is_empty() {
            continue;
        }
        match (nal[0] >> 1) & 0x3f {
            32 => has_vps = true,
            33 => has_sps = true,
            34 => has_pps = true,
            _ => {}
        }
    }
    has_vps && has_sps && has_pps
}

/// Splits an Annex-B byte stream into individual raw NAL units (without start codes).
pub fn split_annex_b_nals(data: &[u8]) -> Vec<Vec<u8>> {
    let mut nals = Vec::new();
    for nal in AnnexB::new(data) {
        if !nal.is_empty() {
            nals.push(nal.to_vec());
        }
    }
    if nals.is_empty() && !data.is_empty() {
        nals.push(data.to_vec());
    }
    nals
}

#[derive(Default)]
struct Progress {
    audio_in: AtomicU64,
    video_in: AtomicU64,
    video_cfg_in: AtomicBool,
    screen_in: AtomicU64,
    screen_cfg_in: AtomicBool,
    // Only one-to-one calls accept a camera keyframe request.
    one_to_one: AtomicBool,
    lost_packets: AtomicU64,
    held_frames: AtomicU64,
    audio_out: AtomicU64,
    video_out: AtomicU64,
    video_out_dropped: AtomicU64,
    video_cfg_logged: AtomicBool,
    screen_out: AtomicU64,
    screen_out_dropped: AtomicU64,
    screen_cfg_logged: AtomicBool,
    screen_audio_out: AtomicU64,
    errors: AtomicU64,
}

#[derive(Default, Debug, PartialEq)]
struct Routes {
    peers: HashSet<u64>,
    streams: Option<HashMap<u32, Vec<u32>>>,
    size: (u16, u16),
    screen_size: (u16, u16),
}

impl Routes {
    // None means no route. Some(empty) selects the single-peer transport.
    fn group(&self, id: u32) -> Option<Vec<u32>> {
        if self.peers.is_empty() { return None; }
        match &self.streams {
            None => (self.peers.len() == 1).then(Vec::new),
            Some(map) => {
                let mut ids = map.get(&id)?.clone();
                ids.sort_unstable();
                ids.dedup();
                (!ids.is_empty()).then_some(ids)
            }
        }
    }
}

fn is_hevc_irap(nal: &[u8]) -> bool {
    !nal.is_empty() && matches!((nal[0] >> 1) & 0x3f, 16..=21)
}

fn is_keyframe(codec: &ChannelType, data: &[u8]) -> bool {
    AnnexB::new(data).any(|nal| match codec {
        ChannelType::H264 => nal.first().is_some_and(|b| b & 0x1f == 5),
        _ => is_hevc_irap(nal.as_ref()),
    })
}

/// Holds one incoming video stream after a loss. Frames that follow a gap refer to pictures we
/// never got, and decoding them smears the image until the next keyframe.
#[derive(Default)]
struct LossGate {
    // When the hold began, when a keyframe was last asked for, and the next slow retry delay.
    open_loss: Option<(std::time::Instant, std::time::Instant, std::time::Duration)>,
}

impl LossGate {
    /// Longest freeze. A sender may recover without a keyframe, which we cannot see.
    const HOLD: std::time::Duration = std::time::Duration::from_millis(1500);
    const RETRY: std::time::Duration = std::time::Duration::from_millis(500);
    const SLOW_RETRY: std::time::Duration = std::time::Duration::from_secs(2);

    /// Whether to show this frame, and the keyframe request type to send, if any.
    fn admit(&mut self, now: std::time::Instant, lost: bool, keyframe: bool, can_ask: bool) -> (bool, Option<u32>) {
        if keyframe || !can_ask {
            self.open_loss = None;
            return (true, None);
        }
        let Some((since, asked, slow)) = &mut self.open_loss else {
            if lost {
                self.open_loss = Some((now, now, Self::SLOW_RETRY));
            }
            return (!lost, lost.then_some(1));
        };
        let show = now.duration_since(*since) >= Self::HOLD;
        let retry = if show { *slow } else { Self::RETRY };
        let ask = now.duration_since(*asked) >= retry;
        if ask {
            *asked = now;
            // Unacknowledged requests are resent forever, so a deaf peer must hear fewer of them.
            if show {
                *slow *= 2;
            }
        }
        (show, ask.then_some(4))
    }
}

fn is_hevc_param_set(nal: &[u8]) -> bool {
    !nal.is_empty() && matches!((nal[0] >> 1) & 0x3f, 32..=34)
}

fn extract_hevc_csd(nals: &[Vec<u8>]) -> Option<Vec<u8>> {
    let mut vps = None;
    let mut sps = None;
    let mut pps = None;
    for nal in nals {
        if nal.is_empty() {
            continue;
        }
        match (nal[0] >> 1) & 0x3f {
            32 if vps.is_none() => vps = Some(nal.as_slice()),
            33 if sps.is_none() => sps = Some(nal.as_slice()),
            34 if pps.is_none() => pps = Some(nal.as_slice()),
            _ => {}
        }
    }
    let (vps, sps, pps) = (vps?, sps?, pps?);
    let mut csd = Vec::with_capacity(12 + vps.len() + sps.len() + pps.len());
    for part in [vps, sps, pps] {
        csd.extend_from_slice(&[0, 0, 0, 1]);
        csd.extend_from_slice(part);
    }
    Some(csd)
}

fn video_config(data: &[u8], width: u16, height: u16) -> ChannelFrame {
    let desc = if has_complete_hevc_csd(data) {
        ImageDescription::from_annex_b_hevc(data, width, height).ok()
    } else { None };
    ChannelFrame::Configuration(desc.map(DecoderConfiguration::ImageDescription)
        .unwrap_or_else(|| DecoderConfiguration::Raw(data.to_vec(), ChannelType::H265)))
}

fn prepare_hevc_frames(
    is_config: bool,
    data: &[u8],
    width: u16,
    height: u16,
    cached: &mut Option<(Vec<u8>, u16, u16)>,
) -> Vec<ChannelFrame> {
    if is_config {
        *cached = Some((data.to_vec(), width, height));
        return vec![video_config(data, width, height)];
    }
    let nals = split_annex_b_nals(data);
    if let Some(csd) = extract_hevc_csd(&nals) {
        *cached = Some((csd, width, height));
    }
    let has_irap = nals.iter().any(|n| is_hevc_irap(n));
    let mut frames = Vec::with_capacity(nals.len() + usize::from(has_irap));
    if has_irap {
        if let Some((cfg, cw, ch)) = cached.as_ref() {
            if has_complete_hevc_csd(cfg) {
                frames.push(video_config(cfg, *cw, *ch));
                for nal in nals {
                    if !is_hevc_param_set(&nal) {
                        frames.push(ChannelFrame::Sample(nal));
                    }
                }
                return frames;
            }
        }
    }
    for nal in nals {
        frames.push(ChannelFrame::Sample(nal));
    }
    frames
}

/// Frame pacing of a 48 kHz screen stream, summarised every `FLOW_WINDOW` frames.
#[derive(Default)]
struct ScreenFlow {
    window: Option<(std::time::Instant, u32)>,
    last: Option<std::time::Instant>,
    frames: u32,
    max_gap_ms: u128,
    max_send_ms: u128,
    bytes: usize,
}

const FLOW_WINDOW: u32 = 150;

impl ScreenFlow {
    fn add(&mut self, now: std::time::Instant, ticks: u32, bytes: usize, send_ms: u128) -> Option<String> {
        let (start, first_ticks) = *self.window.get_or_insert((now, ticks));
        if let Some(last) = self.last.replace(now) {
            self.max_gap_ms = self.max_gap_ms.max(now.duration_since(last).as_millis());
            self.frames += 1;
        }
        self.bytes += bytes;
        self.max_send_ms = self.max_send_ms.max(send_ms);
        if self.frames < FLOW_WINDOW { return None; }
        let wall_ms = now.duration_since(start).as_millis().max(1);
        let line = format!(
            "fps={:.1} kbps={} max_gap={}ms max_send={}ms clock={}Hz",
            self.frames as f64 * 1000.0 / wall_ms as f64,
            self.bytes as u128 * 8 / wall_ms,
            self.max_gap_ms,
            self.max_send_ms,
            ticks.wrapping_sub(first_ticks) as u128 * 1000 / wall_ms,
        );
        *self = Self { window: Some((now, ticks)), last: Some(now), ..Default::default() };
        Some(line)
    }
}

/// Bridges a single active `rustpush::avconference::AVSession` to Android `MediaCodec`.
pub struct MediaBridge {
    pub guid: String,
    session: Arc<AVSession>,
    sink: Arc<dyn MediaSink>,
    video_enabled: AtomicBool,
    screen_enabled: AtomicBool,
    remote_screen_active: AtomicBool,
    peer_active: AtomicBool,
    video_sender: Mutex<Option<VideoSender>>,
    screen_sender: Mutex<Option<VideoSender>>,
    audio_sender: Mutex<Option<AudioSender>>,
    screen_audio_sender: Mutex<Option<AudioSender>>,
    screen_sound: Mutex<Option<OutgoingSound>>,
    screen_sound_announced: AtomicBool,
    camera_status: Arc<Mutex<FTVideoCameraStatus>>,
    microphone: Mutex<facenative_audio::Transmitter>,
    cached_video_config: Mutex<Option<(Vec<u8>, u16, u16)>>,
    cached_screen_config: Mutex<Option<(Vec<u8>, u16, u16)>>,
    outgoing_flow: Mutex<ScreenFlow>,
    routes: tokio::sync::Mutex<Routes>,
    progress: Arc<Progress>,
    control_task: Mutex<Option<JoinHandle<()>>>,
}

/// The sound of our own shared screen, from the first captured packet to the end of the share.
struct OutgoingSound {
    encoder: facenative_audio::ShareTransmitter,
    captured: u32,
    encoded: u32,
    sent: u32,
    bytes: usize,
    peak: u16,
}

/// Five seconds of 20 ms packets.
const SOUND_LOG_PACKETS: u32 = 250;

impl OutgoingSound {
    fn open() -> Result<Self> {
        let encoder = facenative_audio::ShareTransmitter::open().map_err(anyhow::Error::msg)?;
        Ok(Self { encoder, captured: 0, encoded: 0, sent: 0, bytes: 0, peak: 0 })
    }

    fn encode(&mut self, pcm: &[u8]) -> Result<Option<Vec<u8>>> {
        self.captured += 1;
        let samples = pcm.as_chunks::<2>().0.iter();
        self.peak = samples.map(|s| i16::from_le_bytes(*s).unsigned_abs()).max().unwrap_or(0).max(self.peak);
        let packet = self.encoder.packet(pcm).map_err(anyhow::Error::msg)?;
        if let Some(packet) = &packet {
            self.encoded += 1;
            self.bytes += packet.len();
        }
        Ok(packet)
    }

    /// Totals, and the loudest sample since the last line. peak=0 means Android gave us silence.
    fn report(&mut self) -> Option<String> {
        if self.captured != 1 && self.captured % SOUND_LOG_PACKETS != 0 { return None; }
        let peak = std::mem::take(&mut self.peak) as u32 * 100 / 32768;
        Some(format!("captured={} encoded={} sent={} bytes={} peak={peak}%",
            self.captured, self.encoded, self.sent, self.bytes))
    }
}

/// The peer's share sound for one call, with enough logging to see its format in a real call.
struct ShareSound {
    receiver: facenative_audio::ShareReceiver,
    packets: u32,
    dropped: u32,
    channels: Option<usize>,
}

impl ShareSound {
    fn decode(&mut self, packet: &[u8]) -> Option<Vec<u8>> {
        self.packets += 1;
        let result = self.receiver.decode(packet);
        let failed = result.is_err();
        self.dropped += failed as u32;
        if self.packets <= 3 || (failed && self.dropped <= 10) || self.packets % 1500 == 0 {
            info!(
                "Share sound packet #{}: bytes={} head={:02x?} pcm={:?} dropped={}",
                self.packets,
                packet.len(),
                &packet[..packet.len().min(2)],
                result.as_ref().map(Vec::len),
                self.dropped
            );
        }
        if self.channels != self.receiver.channels() {
            self.channels = self.receiver.channels();
            info!("Share sound channels: {:?} after {} packets", self.channels, self.packets);
        }
        result.ok()
    }
}

impl MediaBridge {
    pub async fn attach(
        guid: String,
        session: Arc<AVSession>,
        sink: Arc<dyn MediaSink>,
        enable_video: bool,
        camera_status: Arc<Mutex<FTVideoCameraStatus>>,
    ) -> Result<Arc<Self>> {
        let mut rx = session.control.lock().await.take().context("Media session already in use")?;
        let (microphone, receiver) = facenative_audio::open().map_err(anyhow::Error::msg)?;
        let receiver = Mutex::new(receiver);
        let share_sound = Mutex::new(ShareSound {
            receiver: Default::default(),
            packets: 0,
            dropped: 0,
            channels: None,
        });
        let sink_frames = sink.clone();
        let progress = Arc::new(Progress::default());
        let received = progress.clone();
        let incoming_flow = Mutex::new(ScreenFlow::default());
        let loss_gates = Mutex::new([LossGate::default(), LossGate::default()]);
        let (refresh_tx, mut refresh_rx) = tokio::sync::mpsc::unbounded_channel::<(u32, u32)>();
        session.frame_handler.configure_handler(Box::new(move |msg: ChannelMessage| {
            let codec = channel_type_to_codec(msg.r#type);
            let rotation = msg
                .camera_meta
                .as_ref()
                .map(|m| rotation_to_degrees(m.orientation))
                .unwrap_or(0);

            let is_screen = msg.stream.stream_index == 3;
            match msg.frame {
                ChannelFrame::Configuration(cfg) => {
                    let annex = cfg.annex_b();
                    if !annex.is_empty() {
                        if is_screen {
                            received.screen_cfg_in.store(true, Ordering::Release);
                            info!(
                                "Incoming screen config: codec={codec} bytes={} rot={rotation}",
                                annex.len()
                            );
                            sink_frames.on_screen_frame(codec, true, &annex, msg.timestamp, rotation);
                        } else {
                            received.video_cfg_in.store(true, Ordering::Release);
                            info!(
                                "Incoming video config: codec={codec} bytes={} rot={rotation}",
                                annex.len()
                            );
                            sink_frames.on_video_frame(codec, true, &annex, msg.timestamp, rotation);
                        }
                    }
                }
                ChannelFrame::Sample(bytes) => match msg.r#type {
                    ChannelType::H265 | ChannelType::H264 => {
                        let lost = msg.prev_dropped > 0;
                        let can_ask = is_screen || received.one_to_one.load(Ordering::Acquire);
                        let (show, ask) = {
                            let gate = &mut loss_gates.lock().unwrap()[usize::from(is_screen)];
                            let keyframe = (lost || gate.open_loss.is_some()) && is_keyframe(&msg.r#type, &bytes);
                            gate.admit(std::time::Instant::now(), lost, keyframe, can_ask)
                        };
                        if lost {
                            received.lost_packets.fetch_add(msg.prev_dropped.into(), Ordering::Relaxed);
                        }
                        if !show {
                            received.held_frames.fetch_add(1, Ordering::Relaxed);
                        }
                        if let Some(fir) = ask {
                            let group = if is_screen { 3 } else { 1 };
                            info!(
                                "Incoming video damaged: group={group} fir={fir} lost={} held={}",
                                received.lost_packets.load(Ordering::Relaxed),
                                received.held_frames.load(Ordering::Relaxed)
                            );
                            let _ = refresh_tx.send((group, fir));
                        }
                        if !show {
                            return;
                        }
                        if is_screen {
                            let idx = received.screen_in.fetch_add(1, Ordering::Relaxed);
                            if idx == 0 {
                                info!(
                                    "Incoming screen sample #0: codec={codec} bytes={} ts={} rot={rotation}",
                                    bytes.len(),
                                    msg.timestamp
                                );
                            }
                            if let Some(line) = incoming_flow.lock().unwrap()
                                .add(std::time::Instant::now(), msg.timestamp, bytes.len(), 0) {
                                info!("Incoming screen flow: {line}");
                            }
                            sink_frames.on_screen_frame(codec, false, &bytes, msg.timestamp, rotation);
                        } else {
                            let idx = received.video_in.fetch_add(1, Ordering::Relaxed);
                            if idx == 0 {
                                info!(
                                    "Incoming video sample #0: codec={codec} bytes={} ts={} rot={rotation}",
                                    bytes.len(),
                                    msg.timestamp
                                );
                            }
                            sink_frames.on_video_frame(codec, false, &bytes, msg.timestamp, rotation);
                        }
                    }
                    ChannelType::Aac | ChannelType::Evs => {
                        let kind = if matches!(msg.r#type, ChannelType::Aac) {
                            facenative_audio::Payload::AacEld
                        } else {
                            facenative_audio::Payload::Evs
                        };
                        let result = receiver.lock().unwrap().decode(kind, &bytes);
                        match result {
                            Ok(pcm) => {
                                received.audio_in.fetch_add(1, Ordering::Relaxed);
                                sink_frames.on_audio_pcm(&pcm);
                            },
                            Err(e) => debug!("Dropped audio packet: {e}"),
                        }
                    }
                    // PT 101 is a separate 48 kHz stream, not the call microphone.
                    ChannelType::Aac48 => {
                        if let Some(pcm) = share_sound.lock().unwrap().decode(&bytes) {
                            sink_frames.on_screen_audio_pcm(&pcm);
                        }
                    }
                },
            }
        }));

        let bridge = Arc::new(Self {
            guid: guid.clone(),
            session: session.clone(),
            sink: sink.clone(),
            video_enabled: AtomicBool::new(enable_video),
            screen_enabled: AtomicBool::new(false),
            remote_screen_active: AtomicBool::new(false),
            peer_active: AtomicBool::new(false),
            video_sender: Mutex::new(None),
            screen_sender: Mutex::new(None),
            audio_sender: Mutex::new(None),
            screen_audio_sender: Mutex::new(None),
            screen_sound: Mutex::new(None),
            screen_sound_announced: AtomicBool::new(false),
            camera_status,
            microphone: Mutex::new(microphone),
            cached_video_config: Mutex::new(None),
            cached_screen_config: Mutex::new(None),
            outgoing_flow: Mutex::default(),
            progress,
            routes: tokio::sync::Mutex::default(),
            control_task: Mutex::new(None),
        });

        // Drain AVControlCommand channel for IDR keyframe requests, bitrate changes, and peer joins.
        let guid_ctrl = guid;
        let sink_ctrl = sink;
        let bridge_weak: Weak<Self> = Arc::downgrade(&bridge);
        let control_task = tokio::spawn(async move {
            // Allocation may publish peers before Android takes the receiver.
            // Reconcile the current snapshot immediately, then while connecting.
            let mut probe = tokio::time::interval(std::time::Duration::from_secs(1));
            probe.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            let mut keyframe_retry = tokio::time::interval(std::time::Duration::from_secs(2));
            keyframe_retry.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            let mut keyframe_retries: u8 = 0;
            let mut screen_keyframe_retries: u8 = 0;
            let mut announced = false;
            let mut attempts = 0;
            loop {
                let cmd = tokio::select! {
                    next = rx.recv() => match next { Some(cmd) => cmd, None => break },
                    Some((group, fir)) = refresh_rx.recv() => {
                        let Some(b) = bridge_weak.upgrade() else { break };
                        b.send_keyframe_request(group, fir).await;
                        continue;
                    }
                    _ = probe.tick(), if !announced && attempts < 30 => {
                        attempts += 1;
                        if attempts == 30 {
                            warn!("Still waiting for an active FaceTime media participant");
                        }
                        AVControlCommand::SelectStreams(None)
                    }
                    _ = keyframe_retry.tick(), if announced && (keyframe_retries < 6 || screen_keyframe_retries < 6) => {
                        let Some(b) = bridge_weak.upgrade() else { break };
                        if keyframe_retries < 6 {
                            if b.progress.video_cfg_in.load(Ordering::Acquire) || !b.video_enabled.load(Ordering::Acquire) {
                                keyframe_retries = 6;
                            } else {
                                keyframe_retries += 1;
                                info!("Waiting for remote video config (retry {keyframe_retries}/6); requesting forced keyframe");
                                b.request_remote_keyframe(1, 4).await;
                            }
                        }
                        if screen_keyframe_retries < 6 && b.remote_screen_active.load(Ordering::Acquire) {
                            if b.progress.screen_cfg_in.load(Ordering::Acquire) {
                                screen_keyframe_retries = 6;
                            } else {
                                screen_keyframe_retries += 1;
                                info!("Waiting for remote screen config (retry {screen_keyframe_retries}/6); requesting forced keyframe");
                                b.request_remote_keyframe(3, 4).await;
                            }
                        }
                        continue;
                    }
                };
                match cmd {
                    AVControlCommand::AVControl { data, .. } => match data {
                        VCControlData::GenerateKeyFrame(req) => {
                            debug!("Remote requested keyframe for {guid_ctrl}: group={} stream={}", req.stream_group_id, req.stream_id);
                            if req.stream_group_id == 3 {
                                sink_ctrl.on_media_control(MediaControlEvent::RequestScreenKeyFrame {
                                    guid: guid_ctrl.clone(),
                                });
                            } else {
                                sink_ctrl.on_media_control(MediaControlEvent::RequestKeyFrame {
                                    guid: guid_ctrl.clone(),
                                });
                            }
                        }
                        VCControlData::StreamGroupState(groups) => {
                            let Some(b) = bridge_weak.upgrade() else { break };
                            if groups.get(&1).copied().unwrap_or(0) == 1 {
                                b.request_remote_keyframe(1, 1).await;
                            }
                            match groups.get(&3).copied() {
                                Some(1) => {
                                    b.progress.screen_cfg_in.store(false, Ordering::Release);
                                    b.remote_screen_active.store(true, Ordering::Release);
                                    screen_keyframe_retries = 0;
                                    info!("Remote started screen sharing for {guid_ctrl}");
                                    sink_ctrl.on_media_control(MediaControlEvent::RemoteScreenShare {
                                        guid: guid_ctrl.clone(),
                                        active: true,
                                    });
                                    b.request_remote_keyframe(3, 1).await;
                                }
                                Some(0) if b.remote_screen_active.swap(false, Ordering::AcqRel) => {
                                    info!("Remote stopped screen sharing for {guid_ctrl}");
                                    sink_ctrl.on_media_control(MediaControlEvent::RemoteScreenShare {
                                        guid: guid_ctrl.clone(),
                                        active: false,
                                    });
                                }
                                _ => {}
                            }
                        }
                        VCControlData::RateControl(rc) => {
                            debug!("Rate control update for {guid_ctrl}: {rc:?}");
                        }
                        _ => {}
                    },
                    AVControlCommand::SelectVideoBitrate(bps) => {
                        info!("AVSession bitrate update for {guid_ctrl}: {bps} bps");
                        sink_ctrl.on_media_control(MediaControlEvent::SetVideoBitrate {
                            guid: guid_ctrl.clone(),
                            bitrate_bps: bps.min(u32::MAX as usize) as u32,
                        });
                    }
                    AVControlCommand::ActiveParticipants(_) | AVControlCommand::SelectStreams(_) => {
                        let Some(b) = bridge_weak.upgrade() else { break };
                        // The queued command can be older than the current AV state.
                        let (count, video_reset, screen_reset) = b.refresh_routes().await;
                        if video_reset {
                            sink_ctrl.on_media_control(MediaControlEvent::RequestKeyFrame {
                                guid: guid_ctrl.clone(),
                            });
                        }
                        if screen_reset {
                            sink_ctrl.on_media_control(MediaControlEvent::RequestScreenKeyFrame {
                                guid: guid_ctrl.clone(),
                            });
                        }
                        if count > 0 && !announced {
                            announced = true;
                            info!("Active FaceTime media route established");
                            sink_ctrl.on_media_control(MediaControlEvent::ActiveParticipants {
                                guid: guid_ctrl.clone(), count,
                            });
                            b.announce_media_controls().await;
                        }
                    }
                    AVControlCommand::CallFailed => {
                        warn!("AVSession reported CallFailed for {guid_ctrl}");
                        sink_ctrl.on_media_control(MediaControlEvent::CallFailed {
                            guid: guid_ctrl.clone(),
                            reason: "av_session_failed".to_string(),
                        });
                    }
                }
            }
        });
        *bridge.control_task.lock().unwrap() = Some(control_task);

        Ok(bridge)
    }

    async fn refresh_routes(&self) -> (usize, bool, bool) {
        let mut current = self.routes.lock().await;
        let (peers, streams) = self.session.routing().await;
        let size = self.cached_video_config.lock().unwrap().as_ref()
            .map(|(_, w, h)| (*w, *h)).unwrap_or((1280, 720));
        let screen_size = self.cached_screen_config.lock().unwrap().as_ref()
            .map(|(_, w, h)| (*w, *h)).unwrap_or((1280, 720));
        self.progress.one_to_one.store(streams.is_none(), Ordering::Release);
        let next = Routes { peers, streams, size, screen_size };
        let count = next.peers.len();
        self.peer_active.store(count > 0, Ordering::Release);
        let changed = current.peers != next.peers;
        let route = |id| next.group(id).filter(|ids| self.session.av_config.stream_groups
            .get(&id).is_some_and(|cfg| ids.iter().all(|s| cfg.streams.contains_key(s))));
        let audio = route(2);
        let video = route(1);
        let screen = route(3);
        let screen_audio = route(4);
        let screen_enabled = self.screen_enabled.load(Ordering::Acquire);
        if changed || current.group(2) != audio {
            *self.audio_sender.lock().unwrap() = None;
        }
        if changed || current.group(1) != video || current.size != size {
            *self.video_sender.lock().unwrap() = None;
        }
        if changed || current.group(3) != screen || current.screen_size != screen_size || !screen_enabled {
            *self.screen_sender.lock().unwrap() = None;
        }
        if changed || current.group(4) != screen_audio || !screen_enabled {
            *self.screen_audio_sender.lock().unwrap() = None;
        }
        if let Some(ids) = screen_audio {
            if screen_enabled && self.screen_audio_sender.lock().unwrap().is_none() {
                let sender = self.session.create_audio_sender(4, ids.first().copied(),
                    ids.get(1..).unwrap_or_default(), &next.peers).await;
                info!("Outgoing share sound route ready: {}", sender.is_some());
                *self.screen_audio_sender.lock().unwrap() = sender;
            }
        }
        if let Some(ids) = audio {
            if self.audio_sender.lock().unwrap().is_none() {
                let sender = self.session.create_audio_sender(2, ids.first().copied(),
                    ids.get(1..).unwrap_or_default(), &next.peers).await;
                *self.audio_sender.lock().unwrap() = sender;
            }
        }
        let mut video_reset = false;
        if let Some(ids) = video {
            if self.video_enabled.load(Ordering::Acquire) && self.video_sender.lock().unwrap().is_none() {
                let mut sender = self.session.create_video_sender(1, ids.first().copied(),
                    ids.get(1..).unwrap_or_default(), size.0, size.1, &next.peers).await;
                let cam = *self.camera_status.lock().unwrap();
                let mut slot = self.video_sender.lock().unwrap();
                if let Some(s) = &mut sender {
                    s.camera_source = FTVideoCameraStatus {
                        source: s.camera_source.source,
                        ..cam
                    };
                    if let Some((data, w, h)) = self.cached_video_config.lock().unwrap().as_ref() {
                        let _ = s.send_video_frame(vec![video_config(data, *w, *h)], 0);
                    }
                    video_reset = true;
                }
                *slot = sender;
            }
        }
        let mut screen_reset = false;
        if let Some(ids) = screen {
            if screen_enabled && self.screen_sender.lock().unwrap().is_none() {
                let mut sender = self.session.create_video_sender(3, ids.first().copied(),
                    ids.get(1..).unwrap_or_default(), screen_size.0, screen_size.1, &next.peers).await;
                let mut slot = self.screen_sender.lock().unwrap();
                if let Some(s) = &mut sender {
                    s.camera_source = FTVideoCameraStatus {
                        orientation: VideoRotation::NoRotation,
                        is_mirrored: false,
                        is_back: false,
                        source: 1,
                    };
                    if let Some((data, w, h)) = self.cached_screen_config.lock().unwrap().as_ref() {
                        let _ = s.send_video_frame(vec![video_config(data, *w, *h)], 0);
                    }
                    screen_reset = true;
                }
                *slot = sender;
            }
        }
        *current = next;
        (count, video_reset, screen_reset)
    }

    async fn request_remote_keyframe(&self, stream_group_id: u32, fir_type: u32) {
        if stream_group_id == 1 && !self.video_enabled.load(Ordering::Acquire) {
            return;
        }
        if stream_group_id == 3 && !self.peer_active.load(Ordering::Acquire) {
            return;
        }
        self.send_keyframe_request(stream_group_id, fir_type).await;
    }

    pub fn can_request_keyframe(&self, screen: bool) -> bool {
        screen || self.progress.one_to_one.load(Ordering::Acquire)
    }

    /// Also works while our own camera is off, which `request_remote_keyframe` skips.
    pub async fn send_keyframe_request(&self, stream_group_id: u32, fir_type: u32) {
        let (_, streams) = self.session.routing().await;
        // One-to-one peers name groups by FourCC; group calls use the index.
        let stream_group_id = if streams.is_none() {
            stream_group_fourcc(stream_group_id)
        } else {
            stream_group_id
        };
        if streams.is_none() || stream_group_id == 3 {
            let _ = self.session.broadcast_control_message(VCControlData::GenerateKeyFrame(
                VCGenerateKeyFrame {
                    stream_id: 0,
                    stream_group_id,
                    fir_type,
                },
            )).await;
        }
    }

    pub async fn refresh_video(&self) {
        let (_, video_reset, _) = self.refresh_routes().await;
        if video_reset {
            self.sink.on_media_control(MediaControlEvent::RequestKeyFrame {
                guid: self.guid.clone(),
            });
        }
    }

    pub async fn refresh_screen(&self) {
        let (_, _, screen_reset) = self.refresh_routes().await;
        if screen_reset {
            self.sink.on_media_control(MediaControlEvent::RequestScreenKeyFrame {
                guid: self.guid.clone(),
            });
        }
    }

    async fn announce_media_controls(&self) {
        let video_enabled = self.video_enabled.load(Ordering::Acquire);
        let screen_enabled = self.screen_enabled.load(Ordering::Acquire);
        let _ = self.session.broadcast_control_message(VCControlData::RateControl(VCRateControl {
            experiment_version: 6,
            experiment_group: 1,
            server_bag_version: 0,
            media_queue_scheduler_policy: 1,
            transport_level_encryption: false,
            retransmission_enabled: true,
        })).await;
        let _ = self.session.set_video_enabled(video_enabled).await;
        if screen_enabled {
            let _ = self.session.set_screen_enabled(true).await;
        }
        if video_enabled {
            let orientation = self.camera_status.lock().unwrap().orientation;
            let _ = self.session.broadcast_control_message(
                VCControlData::DeviceOrientation(orientation),
            ).await;
        }
        self.request_remote_keyframe(1, 1).await;
    }

    pub async fn sync_camera_orientation(&self) {
        let cam = *self.camera_status.lock().unwrap();
        {
            let mut guard = self.video_sender.lock().unwrap();
            if let Some(sender) = guard.as_mut() {
                sender.camera_source.orientation = cam.orientation;
                sender.camera_source.is_back = cam.is_back;
                sender.camera_source.is_mirrored = cam.is_mirrored;
            }
        }
        if self.video_enabled.load(Ordering::Acquire) && self.peer_active.load(Ordering::Acquire) {
            info!(
                "Updating outgoing video orientation: {:?} is_back={} is_mirrored={}",
                cam.orientation, cam.is_back, cam.is_mirrored
            );
            let _ = self.session.broadcast_control_message(
                VCControlData::DeviceOrientation(cam.orientation),
            ).await;
        }
    }

    pub async fn refresh_media(&self) -> Result<()> {
        // Reannounce only the current session, with the existing camera state.
        // Do not create a new invitation, change routes on another device or redial.
        self.session.publish_state().await;
        self.refresh_routes().await;
        self.announce_media_controls().await;
        Ok(())
    }

    pub fn progress(&self) -> serde_json::Value {
        let p = &self.progress;
        serde_json::json!({
            "audioIn": p.audio_in.load(Ordering::Relaxed),
            "videoIn": p.video_in.load(Ordering::Relaxed),
            "screenIn": p.screen_in.load(Ordering::Relaxed),
            "audioOut": p.audio_out.load(Ordering::Relaxed),
            "videoOut": p.video_out.load(Ordering::Relaxed),
            "screenOut": p.screen_out.load(Ordering::Relaxed),
            "screenAudioOut": p.screen_audio_out.load(Ordering::Relaxed),
            "errors": p.errors.load(Ordering::Relaxed),
            "videoLost": p.lost_packets.load(Ordering::Relaxed),
            "videoHeld": p.held_frames.load(Ordering::Relaxed),
            "audioRoute": self.audio_sender.lock().unwrap().is_some(),
            "videoRoute": self.video_sender.lock().unwrap().is_some(),
            "screenRoute": self.screen_sender.lock().unwrap().is_some(),
        })
    }

    pub async fn set_video_enabled(&self, enabled: bool) -> Result<()> {
        self.video_enabled.store(enabled, Ordering::Relaxed);
        self.session.set_video_enabled(enabled).await?;
        if enabled {
            self.refresh_routes().await;
        } else {
            let _routes = self.routes.lock().await;
            *self.video_sender.lock().unwrap() = None;
            *self.cached_video_config.lock().unwrap() = None;
        }
        Ok(())
    }

    pub async fn set_screen_enabled(&self, enabled: bool) -> Result<()> {
        self.screen_enabled.store(enabled, Ordering::Release);
        let announced = self.session.set_screen_enabled(enabled).await;
        if enabled {
            announced?;
            self.refresh_screen().await;
        } else {
            let _routes = self.routes.lock().await;
            *self.screen_sender.lock().unwrap() = None;
            *self.screen_audio_sender.lock().unwrap() = None;
            *self.screen_sound.lock().unwrap() = None;
            self.screen_sound_announced.store(false, Ordering::Release);
            *self.cached_screen_config.lock().unwrap() = None;
            *self.outgoing_flow.lock().unwrap() = ScreenFlow::default();
            announced?;
        }
        Ok(())
    }

    pub fn push_video_frame(
        &self,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp_ticks: u32,
        width: u16,
        height: u16,
    ) -> Result<()> {
        if data.is_empty() {
            return Ok(());
        }
        if codec != CODEC_H265 {
            self.progress.errors.fetch_add(1, Ordering::Relaxed);
            return Ok(());
        }
        // Lock cached_video_config and release before acquiring video_sender to keep lock order consistent.
        let frames = {
            let mut cached = self.cached_video_config.lock().unwrap();
            prepare_hevc_frames(is_config, data, width, height, &mut cached)
        };

        let has_config = frames.iter().any(|f| matches!(f, ChannelFrame::Configuration(_)));
        let nal_types: Vec<u8> = frames.iter().filter_map(|f| match f {
            ChannelFrame::Sample(n) if !n.is_empty() => Some((n[0] >> 1) & 0x3f),
            _ => None,
        }).collect();

        if is_config && !self.progress.video_cfg_logged.swap(true, Ordering::Relaxed) {
            info!(
                "Outgoing HEVC config: bytes={} {}x{} complete_csd={} nals={nal_types:?}",
                data.len(),
                width,
                height,
                has_complete_hevc_csd(data),
            );
        }

        let mut guard = self.video_sender.lock().unwrap();
        let Some(sender) = guard.as_mut() else {
            if !is_config {
                let dropped = self.progress.video_out_dropped.fetch_add(1, Ordering::Relaxed);
                if dropped == 0 || dropped % 60 == 0 {
                    warn!("Dropping outgoing video frame #{dropped}: video_sender not ready");
                }
            }
            return Ok(());
        };

        let ssrc = sender.ssrc;
        sender.send_video_frame(frames, timestamp_ticks).inspect_err(|_| {
            self.progress.errors.fetch_add(1, Ordering::Relaxed);
        })?;
        if !is_config {
            let idx = self.progress.video_out.fetch_add(1, Ordering::Relaxed);
            if idx < 3 || idx % 150 == 0 {
                info!(
                    "Outgoing video frame #{idx}: ssrc={ssrc} {}x{} bytes={} ts={timestamp_ticks} has_cfg={has_config} nals={nal_types:?}",
                    width, height, data.len(),
                );
            }
        }
        Ok(())
    }

    pub fn push_screen_frame(
        &self,
        codec: i32,
        is_config: bool,
        data: &[u8],
        timestamp_ticks: u32,
        width: u16,
        height: u16,
    ) -> Result<()> {
        if data.is_empty() {
            return Ok(());
        }
        if codec != CODEC_H265 {
            self.progress.errors.fetch_add(1, Ordering::Relaxed);
            return Ok(());
        }
        let frames = {
            let mut cached = self.cached_screen_config.lock().unwrap();
            prepare_hevc_frames(is_config, data, width, height, &mut cached)
        };
        let has_config = frames.iter().any(|f| matches!(f, ChannelFrame::Configuration(_)));
        let nal_types: Vec<u8> = frames.iter().filter_map(|f| match f {
            ChannelFrame::Sample(n) if !n.is_empty() => Some((n[0] >> 1) & 0x3f),
            _ => None,
        }).collect();

        if is_config && !self.progress.screen_cfg_logged.swap(true, Ordering::Relaxed) {
            info!(
                "Outgoing screen HEVC config: bytes={} {}x{} complete_csd={} nals={nal_types:?}",
                data.len(),
                width,
                height,
                has_complete_hevc_csd(data),
            );
        }

        let mut guard = self.screen_sender.lock().unwrap();
        let Some(sender) = guard.as_mut() else {
            if !is_config {
                let dropped = self.progress.screen_out_dropped.fetch_add(1, Ordering::Relaxed);
                if dropped == 0 || dropped % 60 == 0 {
                    warn!("Dropping outgoing screen frame #{dropped}: screen_sender not ready");
                }
            }
            return Ok(());
        };

        let ssrc = sender.ssrc;
        let began = std::time::Instant::now();
        sender.send_video_frame(frames, timestamp_ticks).inspect_err(|_| {
            self.progress.errors.fetch_add(1, Ordering::Relaxed);
        })?;
        if !is_config {
            if let Some(line) = self.outgoing_flow.lock().unwrap()
                .add(began, timestamp_ticks, data.len(), began.elapsed().as_millis()) {
                info!("Outgoing screen flow: {line}");
            }
            let idx = self.progress.screen_out.fetch_add(1, Ordering::Relaxed);
            if idx < 3 || idx % 150 == 0 {
                info!(
                    "Outgoing screen frame #{idx}: ssrc={ssrc} {}x{} bytes={} ts={timestamp_ticks} has_cfg={has_config} nals={nal_types:?}",
                    width, height, data.len(),
                );
            }
        }
        Ok(())
    }

    pub fn push_audio_pcm(&self, data: &[u8]) -> Result<()> {
        // Encode even before the sender is ready: the timestamps must keep pace with the pictures.
        let mut tx = self.microphone.lock().unwrap();
        if let Some((payload, timestamp)) = tx.packet(data).map_err(anyhow::Error::msg)? {
            let mut senders = self.audio_sender.lock().unwrap();
            let Some(sender) = senders.as_mut() else { return Ok(()) };
            sender.send_aac_eld_frame(payload, timestamp).inspect_err(|_| {
                self.progress.errors.fetch_add(1, Ordering::Relaxed);
            })?;
            self.progress.audio_out.fetch_add(1, Ordering::Relaxed);
        }
        Ok(())
    }

    /// One 20 ms packet of our shared screen's sound. True, once a second, while the peer still
    /// has to be told with `announce_screen_sound`.
    pub fn push_screen_audio_pcm(&self, data: &[u8], timestamp_ticks: u32) -> Result<bool> {
        let mut slot = self.screen_sound.lock().unwrap();
        // Checked under the lock, so a late packet cannot reopen a share that has just ended.
        if !self.screen_enabled.load(Ordering::Acquire) { return Ok(false); }
        if slot.is_none() { *slot = Some(OutgoingSound::open()?); }
        let sound = slot.as_mut().unwrap();
        if let Some(packet) = sound.encode(data)? {
            if let Some(sender) = self.screen_audio_sender.lock().unwrap().as_mut() {
                sender.send_screen_sound(&packet, timestamp_ticks).inspect_err(|_| {
                    self.progress.errors.fetch_add(1, Ordering::Relaxed);
                })?;
                sound.sent += 1;
                self.progress.screen_audio_out.fetch_add(1, Ordering::Relaxed);
            }
        }
        if let Some(line) = sound.report() {
            info!("Outgoing share sound: {line} ts={timestamp_ticks}");
        }
        Ok(sound.captured % 50 == 1 && !self.screen_sound_announced.load(Ordering::Acquire))
    }

    pub async fn announce_screen_sound(&self) -> Result<()> {
        // The refresh may pick up a route change, whose new senders need keyframes.
        let (_, video_reset, screen_reset) = self.refresh_routes().await;
        if video_reset {
            self.sink.on_media_control(MediaControlEvent::RequestKeyFrame { guid: self.guid.clone() });
        }
        if screen_reset {
            self.sink.on_media_control(MediaControlEvent::RequestScreenKeyFrame { guid: self.guid.clone() });
        }
        if self.session.start_screen_sound().await? {
            self.screen_sound_announced.store(true, Ordering::Release);
            info!("Outgoing share sound announced");
        }
        Ok(())
    }

    pub(crate) fn has_live_peer(&self) -> bool {
        self.peer_active.load(Ordering::Relaxed)
    }

    pub fn shutdown(&self) {
        if let Some(task) = self.control_task.lock().unwrap().take() {
            task.abort();
        }
        *self.video_sender.lock().unwrap() = None;
        *self.screen_sender.lock().unwrap() = None;
        *self.audio_sender.lock().unwrap() = None;
        *self.screen_audio_sender.lock().unwrap() = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loss_gate_holds_damage_until_a_keyframe() {
        let t = std::time::Instant::now();
        let ms = |n| t + std::time::Duration::from_millis(n);
        let mut g = LossGate::default();
        assert_eq!(g.admit(t, false, false, true), (true, None));
        assert_eq!(g.admit(ms(10), true, false, true), (false, Some(1)));
        assert_eq!(g.admit(ms(40), false, false, true), (false, None));
        assert_eq!(g.admit(ms(520), false, false, true), (false, Some(4)));
        assert_eq!(g.admit(ms(560), true, true, true), (true, None));
        assert_eq!(g.admit(ms(590), false, false, true), (true, None));
    }

    #[test]
    fn loss_gate_never_freezes_the_picture_for_good() {
        let t = std::time::Instant::now();
        let ms = |n| t + std::time::Duration::from_millis(n);
        let mut g = LossGate::default();
        assert_eq!(g.admit(t, true, false, true), (false, Some(1)));
        assert_eq!(g.admit(ms(1499), true, false, true), (false, Some(4)));
        // New loss must not extend the hold, and it keeps asking at a slower pace.
        assert_eq!(g.admit(ms(1500), true, false, true), (true, None));
        assert_eq!(g.admit(ms(2500), true, false, true), (true, None));
        assert_eq!(g.admit(ms(3499), true, false, true), (true, Some(4)));
        assert_eq!(g.admit(ms(7498), true, false, true), (true, None));
        assert_eq!(g.admit(ms(7499), true, false, true), (true, Some(4)));
    }

    #[test]
    fn loss_gate_passes_frames_when_no_refresh_can_be_asked_for() {
        let mut g = LossGate::default();
        assert_eq!(g.admit(std::time::Instant::now(), true, false, false), (true, None));
    }

    #[test]
    fn keyframes_are_recognised_per_codec() {
        assert!(is_keyframe(&ChannelType::H265, &[0, 0, 0, 1, 0x26, 1, 9]));
        assert!(!is_keyframe(&ChannelType::H265, &[0, 0, 0, 1, 0x02, 1, 9]));
        assert!(is_keyframe(&ChannelType::H264, &[0, 0, 0, 1, 0x65, 9]));
        assert!(!is_keyframe(&ChannelType::H264, &[0, 0, 0, 1, 0x41, 9]));
    }

    #[test]
    fn routes_follow_peer_and_mode_changes() {
        let mut r = Routes::default();
        assert_eq!(r.group(2), None);
        assert_eq!(r.group(3), None);
        r.peers.insert(7);
        assert_eq!(r.group(2), Some(vec![]));
        assert_eq!(r.group(3), Some(vec![]));
        r.peers.insert(8);
        assert_eq!(r.group(2), None);
        assert_eq!(r.group(3), None);
        r.streams = Some(HashMap::from([(2, vec![4, 2, 4]), (3, vec![11, 9, 11])]));
        assert_eq!(r.group(2), Some(vec![2, 4]));
        assert_eq!(r.group(3), Some(vec![9, 11]));
        assert_eq!(r.group(1), None);
        r.peers.clear();
        assert_eq!(r.group(2), None);
        assert_eq!(r.group(3), None);
    }

    #[test]
    fn share_sound_log_shows_level_and_counts() {
        let mut sound = OutgoingSound::open().unwrap();
        let loud: Vec<u8> = (0..960).flat_map(|i| if i % 50 < 25 { 16384i16 } else { -16384 }.to_le_bytes()).collect();
        assert!(sound.encode(&loud[2..]).is_err());
        let mut sound = OutgoingSound::open().unwrap();
        sound.encode(&loud).unwrap();
        assert!(sound.report().unwrap().starts_with("captured=1 encoded="));
        for _ in 1..SOUND_LOG_PACKETS {
            assert!(sound.report().is_none() || sound.captured == 1);
            sound.encode(&vec![0; loud.len()]).unwrap();
        }
        let line = sound.report().unwrap();
        assert!(line.contains("captured=250") && line.ends_with("peak=0%"), "{line}");
    }

    #[test]
    fn screen_flow_reports_rate_gap_and_clock() {
        let start = std::time::Instant::now();
        let mut flow = ScreenFlow::default();
        let mut line = None;
        for i in 0..=FLOW_WINDOW {
            let at = start + std::time::Duration::from_millis(40 * i as u64);
            line = flow.add(at, u32::MAX - 100, 0, 0).or(line);
            assert_eq!(line.is_some(), i == FLOW_WINDOW);
        }
        assert_eq!(line.unwrap(), "fps=25.0 kbps=0 max_gap=40ms max_send=0ms clock=0Hz");
        let mut flow = ScreenFlow::default();
        let mut line = None;
        for i in 0..=FLOW_WINDOW {
            let at = start + std::time::Duration::from_millis(20 * i as u64);
            line = flow.add(at, (u32::MAX - 100).wrapping_add(960 * i), 100, 3);
        }
        assert_eq!(line.unwrap(), "fps=50.0 kbps=40 max_gap=20ms max_send=3ms clock=48000Hz");
    }

    #[test]
    fn detects_complete_hevc_csd() {
        // VPS=32 (0x40), SPS=33 (0x42), PPS=34 (0x44)
        let incomplete = [0, 0, 0, 1, 0x40, 0x01, 0xaa, 0, 0, 0, 1, 0x42, 0x01, 0xbb];
        assert!(!has_complete_hevc_csd(&incomplete));

        let complete = [
            0, 0, 0, 1, 0x40, 0x01, 0xaa,
            0, 0, 0, 1, 0x42, 0x01, 0xbb,
            0, 0, 0, 1, 0x44, 0x01, 0xcc,
        ];
        assert!(has_complete_hevc_csd(&complete));
    }

    #[test]
    fn splits_annex_b_nals_cleanly() {
        let stream = [0, 0, 0, 1, 0x40, 0x01, 0, 0, 1, 0x26, 0x02, 0x03];
        let nals = split_annex_b_nals(&stream);
        assert_eq!(nals, vec![vec![0x40, 0x01], vec![0x26, 0x02, 0x03]]);
    }

    #[test]
    fn maps_rotations_and_codecs() {
        assert_eq!(rotation_to_degrees(VideoRotation::NoRotation), 0);
        assert_eq!(rotation_to_degrees(VideoRotation::Rotate90Deg), 90);
        assert_eq!(rotation_to_degrees(VideoRotation::Rotate180Deg), 180);
        assert_eq!(rotation_to_degrees(VideoRotation::RotateMinus90Deg), 270);
        assert_eq!(channel_type_to_codec(ChannelType::H265), CODEC_H265);
        assert_eq!(channel_type_to_codec(ChannelType::H264), CODEC_H264);
        assert_eq!(channel_type_to_codec(ChannelType::Aac48), CODEC_AAC48);
    }

    #[test]
    fn maps_degrees_to_rotations_round_trip() {
        assert_eq!(degrees_to_rotation(0), VideoRotation::NoRotation);
        assert_eq!(degrees_to_rotation(90), VideoRotation::Rotate90Deg);
        assert_eq!(degrees_to_rotation(180), VideoRotation::Rotate180Deg);
        assert_eq!(degrees_to_rotation(270), VideoRotation::RotateMinus90Deg);
        assert_eq!(degrees_to_rotation(-90), VideoRotation::RotateMinus90Deg);
        assert_eq!(degrees_to_rotation(450), VideoRotation::Rotate90Deg);
        assert_eq!(degrees_to_rotation(360), VideoRotation::NoRotation);
    }

    #[test]
    fn prepare_hevc_frames_caches_and_reattaches_csd_on_irap() {
        // Minimal valid VPS(32)/SPS(33)/PPS(34), IDR_W_RADL(19 = 0x26), TRAIL_R(1 = 0x02)
        let csd = [
            0, 0, 0, 1, 0x40, 0x01, 0xaa,
            0, 0, 0, 1, 0x42, 0x01, 0xbb,
            0, 0, 0, 1, 0x44, 0x01, 0xcc,
        ];
        let mut cached = None;
        let cfg_frames = prepare_hevc_frames(true, &csd, 1280, 720, &mut cached);
        assert_eq!(cfg_frames.len(), 1);
        assert!(matches!(cfg_frames[0], ChannelFrame::Configuration(_)));
        assert_eq!(cached.as_ref().map(|(_, w, h)| (*w, *h)), Some((1280, 720)));

        // IDR prepends cached ImageDescription and strips duplicate inline parameter sets.
        let idr_with_csd = [
            0, 0, 0, 1, 0x40, 0x01, 0x11,
            0, 0, 0, 1, 0x42, 0x01, 0x22,
            0, 0, 0, 1, 0x44, 0x01, 0x33,
            0, 0, 0, 1, 0x26, 0x01, 0x44,
        ];
        let idr_frames = prepare_hevc_frames(false, &idr_with_csd, 640, 360, &mut cached);
        assert_eq!(idr_frames.len(), 2);
        assert!(matches!(idr_frames[0], ChannelFrame::Configuration(_)));
        assert!(matches!(&idr_frames[1], ChannelFrame::Sample(n) if n == &[0x26, 0x01, 0x44]));
        assert_eq!(cached.as_ref().map(|(_, w, h)| (*w, *h)), Some((640, 360)));

        // Inline CSD updates cache even when cache started empty.
        let mut fresh_cache = None;
        let inline_frames = prepare_hevc_frames(false, &idr_with_csd, 1280, 720, &mut fresh_cache);
        assert_eq!(inline_frames.len(), 2);
        assert!(matches!(inline_frames[0], ChannelFrame::Configuration(_)));
        assert!(matches!(&inline_frames[1], ChannelFrame::Sample(n) if n == &[0x26, 0x01, 0x44]));
        assert!(fresh_cache.is_some());

        // Non-IRAP P-frame does not re-attach ImageDescription.
        let p_frame = [0, 0, 0, 1, 0x02, 0x01, 0x55];
        let p_frames = prepare_hevc_frames(false, &p_frame, 640, 360, &mut cached);
        assert_eq!(p_frames.len(), 1);
        assert!(matches!(&p_frames[0], ChannelFrame::Sample(n) if n == &[0x02, 0x01, 0x55]));
    }
}
