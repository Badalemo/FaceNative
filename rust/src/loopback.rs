use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;

use crate::state::{CallEvent, MediaControlEvent};

pub const LOOPBACK_CALL_GUID: &str = "loopback-call";

#[derive(Default)]
pub struct LoopbackSession {
    active: AtomicBool,
    is_video: AtomicBool,
    video_frames_looped: AtomicU64,
    audio_frames_looped: AtomicU64,
    last_keyframe_trigger: AtomicU64,
}

impl LoopbackSession {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn is_active(&self) -> bool {
        self.active.load(Ordering::Relaxed)
    }

    pub fn is_video(&self) -> bool {
        self.is_video.load(Ordering::Relaxed)
    }

    pub fn start(&self, is_video: bool, incoming: bool) -> Vec<CallEvent> {
        self.active.store(true, Ordering::Relaxed);
        self.is_video.store(is_video, Ordering::Relaxed);
        self.video_frames_looped.store(0, Ordering::Relaxed);
        self.audio_frames_looped.store(0, Ordering::Relaxed);
        self.last_keyframe_trigger.store(0, Ordering::Relaxed);

        if incoming {
            vec![CallEvent::Incoming {
                guid: LOOPBACK_CALL_GUID.to_string(),
                caller: "Local Loopback Test".to_string(),
                members: vec!["Local Loopback Test".to_string()],
                is_video,
                is_loopback: true,
            }]
        } else {
            vec![
                CallEvent::OutgoingRinging {
                    guid: LOOPBACK_CALL_GUID.to_string(),
                    targets: vec!["Local Loopback Test".to_string()],
                    is_video,
                    is_loopback: true,
                },
                CallEvent::Connected {
                    guid: LOOPBACK_CALL_GUID.to_string(),
                    participant_count: 2,
                },
            ]
        }
    }

    pub fn answer(&self, is_video: bool) -> Vec<CallEvent> {
        self.active.store(true, Ordering::Relaxed);
        self.is_video.store(is_video, Ordering::Relaxed);
        vec![
            CallEvent::Connecting {
                guid: LOOPBACK_CALL_GUID.to_string(),
            },
            CallEvent::Connected {
                guid: LOOPBACK_CALL_GUID.to_string(),
                participant_count: 2,
            },
        ]
    }

    pub fn set_video_enabled(&self, enabled: bool) {
        self.is_video.store(enabled, Ordering::Relaxed);
    }

    pub fn end(&self) -> CallEvent {
        self.active.store(false, Ordering::Relaxed);
        CallEvent::Ended {
            guid: LOOPBACK_CALL_GUID.to_string(),
            reason: "local_hangup".to_string(),
        }
    }

    /// Processes an outgoing video frame in loopback mode.
    /// Returns an optional `MediaControlEvent` (periodic keyframe request to exercise encoder recovery).
    pub fn record_video_frame(&self, is_config: bool) -> Option<MediaControlEvent> {
        if !self.active.load(Ordering::Relaxed) || !self.is_video.load(Ordering::Relaxed) {
            return None;
        }
        if is_config {
            return None;
        }
        let count = self.video_frames_looped.fetch_add(1, Ordering::Relaxed) + 1;
        // Every 150 frames (~5s at 30fps), emit a keyframe request to verify encoder control path.
        if count % 150 == 0 {
            self.last_keyframe_trigger.store(count, Ordering::Relaxed);
            return Some(MediaControlEvent::RequestKeyFrame {
                guid: LOOPBACK_CALL_GUID.to_string(),
            });
        }
        None
    }

    pub fn record_audio_frame(&self) -> bool {
        if !self.active.load(Ordering::Relaxed) {
            return false;
        }
        self.audio_frames_looped.fetch_add(1, Ordering::Relaxed);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loopback_incoming_and_answer_transitions() {
        let lb = LoopbackSession::new();
        let events = lb.start(true, true);
        assert!(matches!(
            &events[0],
            CallEvent::Incoming { guid, is_video: true, is_loopback: true, .. }
            if guid == LOOPBACK_CALL_GUID
        ));

        let ans = lb.answer(true);
        assert_eq!(ans.len(), 2);
        assert!(matches!(ans[0], CallEvent::Connecting { .. }));
        assert!(matches!(ans[1], CallEvent::Connected { .. }));
        assert!(lb.is_active());

        let end = lb.end();
        assert!(!lb.is_active());
        assert!(matches!(end, CallEvent::Ended { .. }));
    }

    #[test]
    fn loopback_requests_keyframe_periodically() {
        let lb = LoopbackSession::new();
        lb.start(true, false);
        assert!(lb.record_video_frame(true).is_none());
        let mut requested = false;
        for _ in 0..150 {
            if let Some(MediaControlEvent::RequestKeyFrame { guid }) = lb.record_video_frame(false) {
                assert_eq!(guid, LOOPBACK_CALL_GUID);
                requested = true;
            }
        }
        assert!(requested);
    }
}
