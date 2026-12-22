use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};

use anyhow::Result;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum AuthState {
    Unconfigured,
    RelayConfigured {
        host: String,
    },
    SigningIn,
    NeedsTwoFactor {
        trusted_phones: Vec<TrustedPhone>,
        detail: String,
    },
    RegisteringIds,
    Registered {
        handles: Vec<String>,
        relay_host: String,
    },
    Error {
        message: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TrustedPhone {
    pub id: u32,
    pub obfuscated_number: String,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CallDirection {
    Incoming,
    Outgoing,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CallMediaMode {
    Video,
    AudioOnly,
}

impl CallMediaMode {
    pub fn from_is_video(is_video: bool) -> Self {
        if is_video {
            Self::Video
        } else {
            Self::AudioOnly
        }
    }

    pub fn is_video(self) -> bool {
        matches!(self, Self::Video)
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CallPhase {
    Idle,
    OutgoingRinging,
    IncomingRinging,
    Connecting,
    Active,
    Ended,
    Failed,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "event", rename_all = "snake_case")]
pub enum CallEvent {
    Incoming {
        guid: String,
        caller: String,
        members: Vec<String>,
        is_video: bool,
        is_loopback: bool,
    },
    OutgoingRinging {
        guid: String,
        targets: Vec<String>,
        is_video: bool,
        is_loopback: bool,
    },
    Connecting {
        guid: String,
    },
    Connected {
        guid: String,
        participant_count: usize,
    },
    ParticipantJoined {
        guid: String,
        participant_id: u64,
        handle: String,
    },
    ParticipantLeft {
        guid: String,
        participant_id: u64,
        handle: String,
    },
    MembersChanged {
        guid: String,
        members: Vec<String>,
        added: bool,
    },
    Declined {
        guid: String,
    },
    RespondedElsewhere {
        guid: String,
    },
    Ended {
        guid: String,
        reason: String,
    },
    Failed {
        guid: String,
        error: String,
    },
    LetMeInRequest {
        guid: String,
        requestor: String,
        nickname: Option<String>,
        pseud: String,
    },
    LinkChanged {
        guid: String,
    },
    VideoUpgraded {
        guid: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum MediaControlEvent {
    RequestKeyFrame { guid: String },
    RequestScreenKeyFrame { guid: String },
    RemoteScreenShare { guid: String, active: bool },
    SetVideoBitrate { guid: String, bitrate_bps: u32 },
    ActiveParticipants { guid: String, count: usize },
    CallFailed { guid: String, reason: String },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CallLogEntry {
    pub guid: String,
    pub peer_handles: Vec<String>,
    pub direction: CallDirection,
    pub media_mode: CallMediaMode,
    pub started_at_ms: i64,
    pub duration_secs: u64,
    pub outcome: String,
}

#[derive(Debug, Clone)]
pub struct StatePaths {
    pub root: PathBuf,
}

impl StatePaths {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into() }
    }

    pub fn ensure_dir(&self) -> Result<()> {
        fs::create_dir_all(&self.root)?;
        Ok(())
    }

    pub fn relay_config(&self) -> PathBuf {
        self.root.join("relay_config.plist")
    }

    pub fn aps_state(&self) -> PathBuf {
        self.root.join("aps.plist")
    }

    pub fn ids_users(&self) -> PathBuf {
        self.root.join("ids_users.plist")
    }

    pub fn ngm_identity(&self) -> PathBuf {
        self.root.join("ngm_identity.bin")
    }

    pub fn id_cache(&self) -> PathBuf {
        self.root.join("id_cache.plist")
    }

    pub fn facetime_state(&self) -> PathBuf {
        self.root.join("facetime.plist")
    }

    pub fn account_state(&self) -> PathBuf {
        self.root.join("account.json")
    }

    pub fn call_history(&self) -> PathBuf {
        self.root.join("call_history.json")
    }
}

pub fn save_plist<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("tmp");
    plist::to_file_xml(&tmp, value)?;
    fs::rename(&tmp, path)?;
    Ok(())
}

pub fn load_plist<T: for<'de> Deserialize<'de>>(path: &Path) -> Option<T> {
    if !path.exists() {
        return None;
    }
    plist::from_file(path).ok()
}

pub fn save_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("tmp");
    let data = serde_json::to_vec_pretty(value)?;
    fs::write(&tmp, data)?;
    fs::rename(&tmp, path)?;
    Ok(())
}

pub fn load_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Option<T> {
    if !path.exists() {
        return None;
    }
    let bytes = fs::read(path).ok()?;
    serde_json::from_slice(&bytes).ok()
}

/// Maps a rustpush `FTMessage` into a typed `CallEvent` for Kotlin.
pub fn map_ft_message(msg: &rustpush::facetime::FTMessage, state: &rustpush::facetime::FTState) -> CallEvent {
    use rustpush::facetime::FTMessage;
    match msg {
        FTMessage::Ring { guid }
        | FTMessage::JoinEvent { guid, ring: true, .. }
        | FTMessage::AddMembers { guid, ring: true, .. } => {
            let session = state.sessions.get(guid);
            let mut peers: Vec<_> = session.into_iter()
                .flat_map(|s| s.members.iter().filter(|m| !s.my_handles.contains(&m.handle)))
                .map(|m| m.handle.clone()).collect();
            peers.sort();
            let caller = match msg {
                FTMessage::JoinEvent { handle, .. } => handle.clone(),
                _ => peers.first().cloned().unwrap_or_else(|| "Unknown FaceTime Caller".into()),
            };
            CallEvent::Incoming {
                guid: guid.clone(),
                caller,
                members: peers,
                // Never infer camera permission from an invitation with no session data.
                is_video: session.is_some_and(|s| s.is_video),
                is_loopback: false,
            }
        }
        FTMessage::JoinEvent { guid, participant, handle, ring: false } => CallEvent::ParticipantJoined {
            guid: guid.clone(),
            participant_id: *participant,
            handle: handle.clone(),
        },
        FTMessage::AddMembers { guid, members, ring: false } => CallEvent::MembersChanged {
            guid: guid.clone(),
            members: members.iter().map(|m| m.handle.clone()).collect(),
            added: true,
        },
        FTMessage::RemoveMembers { guid, members } => CallEvent::MembersChanged {
            guid: guid.clone(),
            members: members.iter().map(|m| m.handle.clone()).collect(),
            added: false,
        },
        FTMessage::LeaveEvent { guid, handle, .. } if state.sessions.get(guid).is_some_and(|s| {
            !s.my_handles.contains(handle) && !s.participants.values().any(|p| {
                p.active.is_some() && !s.my_handles.contains(&p.handle)
            })
        }) => CallEvent::Ended {
            guid: guid.clone(),
            reason: "remote_hangup".into(),
        },
        FTMessage::LeaveEvent { guid, participant, handle } => CallEvent::ParticipantLeft {
            guid: guid.clone(),
            participant_id: *participant,
            handle: handle.clone(),
        },
        FTMessage::Decline { guid } => CallEvent::Declined { guid: guid.clone() },
        FTMessage::RespondedElsewhere { guid } => {
            CallEvent::RespondedElsewhere { guid: guid.clone() }
        }
        FTMessage::Connected { guid } => CallEvent::Connected {
            guid: guid.clone(),
            participant_count: state.sessions.get(guid).map_or(2, |s| s.members.len().max(2)),
        },
        FTMessage::Disconnected { guid } => CallEvent::Ended {
            guid: guid.clone(),
            reason: "disconnected".to_string(),
        },
        FTMessage::LetMeInRequest(req) => CallEvent::LetMeInRequest {
            guid: req.pseud.clone(),
            requestor: req.requestor.clone(),
            nickname: req.nickname.clone(),
            pseud: req.pseud.clone(),
        },
        FTMessage::LinkChanged { guid } => CallEvent::LinkChanged { guid: guid.clone() },
    }
}

pub fn normalize_handle(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("tel:") || trimmed.starts_with("mailto:") || trimmed.starts_with("temp:")
    {
        return trimmed.to_string();
    }
    if trimmed.contains('@') {
        format!("mailto:{}", trimmed.to_lowercase())
    } else {
        let digits: String = trimmed
            .chars()
            .filter(|c| c.is_ascii_digit() || *c == '+')
            .collect();
        if digits.starts_with('+') {
            format!("tel:{digits}")
        } else if digits.len() == 10 {
            format!("tel:+1{digits}")
        } else {
            format!("tel:+{digits}")
        }
    }
}

pub fn unique_handles(handles: &[String]) -> Vec<String> {
    let mut seen = HashSet::new();
    handles
        .iter()
        .map(|h| normalize_handle(h))
        .filter(|h| !h.is_empty() && seen.insert(h.clone()))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustpush::facetime::{FTMember, FTMessage, FTSession, FTState};

    #[test]
    fn normalize_handle_formats_email_and_phone() {
        assert_eq!(normalize_handle("Alice@iCloud.com"), "mailto:alice@icloud.com");
        assert_eq!(normalize_handle("(902) 555-0199"), "tel:+19025550199");
        assert_eq!(normalize_handle("+44 20 7946 0958"), "tel:+442079460958");
        assert_eq!(normalize_handle("mailto:bob@me.com"), "mailto:bob@me.com");
    }

    #[test]
    fn unique_handles_deduplicates_normalized_entries() {
        let input = vec![
            "902-555-0199".to_string(),
            "+19025550199".to_string(),
            "Alice@Example.com".to_string(),
            "mailto:alice@example.com".to_string(),
        ];
        assert_eq!(
            unique_handles(&input),
            vec!["tel:+19025550199", "mailto:alice@example.com"]
        );
    }

    #[test]
    fn map_ft_message_handles_ring_decline_and_add_members() {
        let mut state = FTState::default();
        let mut session = FTSession::default();
        session.is_video = false;
        session.my_handles.push("mailto:me@example.com".into());
        for handle in ["mailto:me@example.com", "tel:+19025550100"] {
            session.members.insert(FTMember { handle: handle.into(), nickname: None });
        }
        state.sessions.insert("G1".into(), session);
        let ring = map_ft_message(
            &FTMessage::Ring {
                guid: "G1".to_string(),
            },
            &state,
        );
        assert!(matches!(ring, CallEvent::Incoming { guid, caller, is_video: false, .. } if guid == "G1" && caller == "tel:+19025550100"));

        let decline = map_ft_message(
            &FTMessage::Decline {
                guid: "G2".to_string(),
            },
            &state,
        );
        assert_eq!(decline, CallEvent::Declined { guid: "G2".to_string() });

        let mut members = HashSet::new();
        members.insert(FTMember {
            nickname: Some("Bob".to_string()),
            handle: "mailto:bob@icloud.com".to_string(),
        });
        let add = map_ft_message(
            &FTMessage::AddMembers {
                guid: "G3".to_string(),
                members,
                ring: false,
            },
            &state,
        );
        assert!(matches!(add, CallEvent::MembersChanged { guid, added: true, .. } if guid == "G3"));
    }

    #[test]
    fn audio_join_and_final_departure_use_session_state() {
        let mut state = FTState::default();
        let mut session = FTSession::default();
        session.is_video = false;
        state.sessions.insert("G".into(), session);
        let join = FTMessage::JoinEvent {
            guid: "G".into(), participant: 1, handle: "peer".into(), ring: true,
        };
        assert!(matches!(map_ft_message(&join, &state), CallEvent::Incoming { is_video: false, .. }));
        state.sessions.get_mut("G").unwrap().is_video = true;
        assert!(matches!(map_ft_message(&join, &state), CallEvent::Incoming { is_video: true, .. }));
        let leave = FTMessage::LeaveEvent {
            guid: "G".into(), participant: 1, handle: "peer".into(),
        };
        assert!(matches!(map_ft_message(&leave, &state), CallEvent::Ended { .. }));
        assert!(matches!(map_ft_message(&leave, &FTState::default()), CallEvent::ParticipantLeft { .. }));
    }

    #[test]
    fn auth_state_round_trips_json() {
        let state = AuthState::Registered {
            handles: vec!["mailto:user@icloud.com".to_string()],
            relay_host: "http://192.168.1.50:8080".to_string(),
        };
        let encoded = serde_json::to_string(&state).unwrap();
        let decoded: AuthState = serde_json::from_str(&encoded).unwrap();
        assert_eq!(state, decoded);
    }
}
