use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use rustpush::facetime::{FTMessage, FTSession};
use std::collections::HashMap;
use std::time::{Duration, Instant};

#[derive(Default)]
pub(super) struct MoveEvents {
    // Restored active flags need independent, recent corroboration.
    joined: HashMap<(String, u64), Instant>,
    pub(super) topics: u64,
    pub(super) unhandled: u64,
    pub(super) errors: u64,
    pub(super) gaps: u64,
    gap_ms: u64,
    invitations: u64,
    joins: u64,
    terminal: HashMap<String, Instant>,
    requests: HashMap<String, Instant>,
}

impl MoveEvents {
    pub(super) fn observe(&mut self, msg: &FTMessage) {
        self.joined.retain(|_, at| at.elapsed() < Duration::from_secs(4 * 3600));
        self.requests.retain(|_, at| at.elapsed() < Duration::from_secs(90));
        self.terminal.retain(|_, at| at.elapsed() < Duration::from_secs(4 * 3600));
        match msg {
            FTMessage::Ring { .. } => self.invitations += 1,
            FTMessage::JoinEvent { guid, participant, ring, .. } => {
                self.joins += 1;
                if *ring { self.invitations += 1; }
                self.terminal.remove(guid);
                self.joined.insert((guid.clone(), *participant), Instant::now());
            }
            FTMessage::LeaveEvent { guid, participant, .. } => {
                self.joined.remove(&(guid.clone(), *participant));
            }
            FTMessage::Decline { guid } | FTMessage::Disconnected { guid } => {
                self.joined.retain(|(g, _), _| g != guid);
                self.terminal.insert(guid.clone(), Instant::now());
            }
            FTMessage::LetMeInRequest(req) => {
                if let Some(id) = &req.delegation_uuid {
                    self.requests.insert(id.clone(), Instant::now());
                }
            }
            _ => {}
        }
    }

    pub(super) fn gap(&mut self, count: u64) {
        self.gaps += count;
        self.gap_ms = chrono::Utc::now().timestamp_millis() as u64;
        self.joined.clear();
        self.requests.clear();
    }

    fn candidate(&self, session: &FTSession, local: &str) -> Option<Candidate> {
        self.evaluate(session, local, chrono::Utc::now().timestamp_millis() as u64).ok()
    }

    fn evaluate(&self, session: &FTSession, local: &str, now: u64) -> std::result::Result<Candidate, &'static str> {
        let guid = &session.group_id;
        if self.terminal.contains_key(guid) { return Err("ended"); }
        if session.connection.is_some() { return Err("local"); }
        if session.is_ringing_inaccurate { return Err("ringing"); }
        if Uuid::parse_str(guid).is_err() || session.report_id.is_empty() ||
            session.start_time.unwrap_or_default() < 978307200000 ||
            session.my_handles.first().is_none_or(String::is_empty) {
            return Err("incomplete");
        }
        let snapshot = session.snapshot_ms.filter(|when| *when > self.gap_ms && fresh(now, *when, 30_000));
        let mut own = false;
        let mut peers = Vec::new();
        for p in session.participants.values().filter(|p| p.active.is_some()) {
            if p.token.as_deref() == Some(local) { return Err("local"); }
            if p.token.as_deref().is_none_or(str::is_empty) ||
                !session.members.iter().any(|m| m.handle == p.handle) { return Err("incomplete"); }
            if p.last_join_date.is_some_and(|at| !fresh(now, at, 4 * 3600_000)) {
                return Err("unconfirmed");
            }
            let live = self.joined.get(&(guid.clone(), p.participant_id))
                .is_some_and(|at| at.elapsed() < Duration::from_secs(4 * 3600));
            if !live {
                // A recent authenticated update must confirm the same participants
                // with complete media descriptions. Saved flags alone never suffice.
                if !snapshot.is_some_and(|at| p.last_join_date.is_some_and(|joined|
                    joined <= at && fresh(now, joined, 4 * 3600_000))
                    && p.active.as_ref().is_some_and(|a| a.identifier == p.participant_id && !a.avc_data.is_empty())) {
                    return Err("unconfirmed");
                }
            }
            if session.my_handles.contains(&p.handle) {
                own = true;
            } else {
                peers.push(p.handle.clone());
            }
        }
        peers.sort();
        peers.dedup();
        if !own { return Err("missingDevice"); }
        if peers.is_empty() { return Err("missingPeer"); }
        Ok(Candidate { guid: guid.clone(), peers, video: session.is_video })
    }
}

fn fresh(now: u64, when: u64, limit: u64) -> bool {
    when <= now.saturating_add(5_000) && now.saturating_sub(when) < limit
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Debug)]
pub(crate) struct Candidate {
    guid: String,
    peers: Vec<String>,
    video: bool,
}

impl SignalingManager {
    async fn move_client(&self) -> Result<Arc<FTClient>> {
        self.ft_client.lock().await.clone().context("Listener unavailable")
    }

    fn owns_call(&self, guid: &str) -> bool {
        self.active_bridge().is_some_and(|bridge| bridge.guid == guid && bridge.has_live_peer())
    }

    pub async fn discovery(&self, guid: &str) -> Result<String> {
        let ft = self.move_client().await?;
        let local = STANDARD.encode(ft.conn.state.read().await.token.context("Push unavailable")?);
        let state = ft.state.read().await;
        let events = self.moves.lock().await;
        let now = chrono::Utc::now().timestamp_millis() as u64;
        let mut reasons = HashMap::<&str, usize>::new();
        let mut sibling = false;
        let mut snapshots = 0;
        let mut ready = 0;
        for s in state.sessions.values() {
            if !guid.is_empty() && s.group_id != guid { continue; }
            let updated = s.snapshot_ms.is_some_and(|at| fresh(now, at, 30_000));
            if updated { snapshots += 1; }
            let mut recent = updated;
            for p in s.participants.values().filter(|p| p.active.is_some()) {
                let live = events.joined.get(&(s.group_id.clone(), p.participant_id))
                    .is_some_and(|at| at.elapsed() < Duration::from_secs(4 * 3600));
                recent |= live || p.last_join_date.is_some_and(|t| fresh(now, t, 4 * 3600_000));
                if live && s.my_handles.contains(&p.handle) &&
                    p.token.as_deref().is_some_and(|t| !t.is_empty() && t != local) {
                    sibling = true;
                }
            }
            if recent {
                match events.evaluate(s, &local, now) {
                    Ok(_) => ready += 1,
                    Err(reason) => *reasons.entry(reason).or_default() += 1,
                }
            }
        }
        let media = self.active_bridge().filter(|b| b.guid == guid).map(|b| b.progress());
        Ok(serde_json::json!({
            "topics": events.topics, "unhandled": events.unhandled, "errors": events.errors,
            "gaps": events.gaps, "invitations": events.invitations, "joins": events.joins,
            "sibling": sibling, "snapshots": snapshots, "ready": ready, "reasons": reasons,
            "media": media,
        }).to_string())
    }

    pub async fn nearby_calls(&self) -> Result<String> {
        if self.active_bridge().is_some() { return Ok("[]".into()); }
        let ft = self.move_client().await?;
        let local = STANDARD.encode(ft.conn.state.read().await.token.context("Push unavailable")?);
        let state = ft.state.read().await;
        let events = self.moves.lock().await;
        let mut available: Vec<_> = state.sessions.values()
            .filter_map(|s| events.candidate(s, &local)).collect();
        available.sort_by(|a, b| a.guid.cmp(&b.guid));
        Ok(serde_json::to_string(&available)?)
    }

    pub(crate) async fn join_existing(&self, expected: Candidate, sink: Arc<dyn MediaSink>) -> Result<()> {
        let ft = self.move_client().await?;
        let local = STANDARD.encode(ft.conn.state.read().await.token.context("Push unavailable")?);
        let mut state = ft.state.write().await;
        let session = state.sessions.get_mut(&expected.guid).context("Call ended")?;
        anyhow::ensure!(self.active_bridge().is_none() &&
            self.moves.lock().await.candidate(session, &local).as_ref() == Some(&expected),
            "Call changed");
        // Never answer a ringing invitation or mutate the saved session on failure.
        let mut joining = session.clone();
        let result = tokio::time::timeout(Duration::from_secs(25), async {
            ft.join(&mut joining, false).await?;
            let av = joining.connection.clone().context("No media")?;
            if expected.video { av.set_video_enabled(false).await?; }
            MediaBridge::attach(expected.guid.clone(), av, sink, false, self.camera_status.clone()).await
        }).await;
        match result {
            Ok(Ok(bridge)) => {
                *session = joining;
                *self.active_bridge.lock().unwrap() = Some(bridge);
                Ok(())
            }
            _ => {
                if joining.connection.is_some() {
                    let _ = tokio::time::timeout(Duration::from_secs(4), ft.leave(&mut joining)).await;
                }
                Err(anyhow!("Could not join on this device"))
            }
        }
    }

    pub async fn session_link(&self, guid: &str) -> Result<String> {
        let ft = self.move_client().await?;
        {
            let state = ft.state.read().await;
            let s = state.sessions.get(guid).context("Call ended")?;
            anyhow::ensure!(self.owns_call(guid) && s.connection.is_some() && !s.my_handles.is_empty());
            if let Some(link) = &s.link {
                anyhow::ensure!(link.pseudonym.get(6..).is_some_and(|v| !v.is_empty()) &&
                    !link.public_key.is_empty());
            }
        }
        let url = ft.get_session_link(guid).await?;
        anyhow::ensure!(self.owns_call(guid));
        Ok(url)
    }

    async fn guest_request(&self, guid: &str, wanted: Option<&str>)
        -> Result<Option<(String, rustpush::facetime::LetMeInRequest)>> {
        let ft = self.move_client().await?;
        anyhow::ensure!(self.owns_call(guid));
        let state = ft.state.read().await;
        let requests = ft.delegated_requests.lock().await;
        let events = self.moves.lock().await;
        for (id, req) in requests.iter() {
            if wanted.is_some_and(|v| v != id) ||
                !events.requests.get(id).is_some_and(|at| at.elapsed() < Duration::from_secs(90)) {
                continue;
            }
            if state.links.get(&req.pseud).and_then(|l| l.session_link.as_deref()) == Some(guid) {
                return Ok(Some((id.clone(), req.clone())));
            }
        }
        Ok(None)
    }

    pub async fn guest_prompt(&self, guid: &str) -> Result<String> {
        let Some((id, req)) = self.guest_request(guid, None).await? else { return Ok(String::new()) };
        Ok(serde_json::json!({"id": id, "name": req.nickname.unwrap_or_default()}).to_string())
    }

    pub async fn admit_guest(&self, guid: &str, id: &str, allow: bool) -> Result<()> {
        let ft = self.move_client().await?;
        let (_, req) = self.guest_request(guid, Some(id)).await?.context("Request expired")?;
        anyhow::ensure!(self.owns_call(guid) && self.moves.lock().await.requests.remove(id).is_some());
        ft.respond_letmein(req, allow.then_some(guid)).await?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustpush::facetime::{FTMember, FTParticipant};

    #[test]
    fn missed_push_invalidates_live_observations() {
        let mut e = MoveEvents::default();
        e.observe(&FTMessage::JoinEvent { guid: "a".into(), participant: 1, handle: "me".into(), ring: false });
        e.gap(2);
        assert_eq!(e.gaps, 2);
        assert!(e.joined.is_empty());
        assert_eq!(e.joins, 1);
        assert_eq!(e.invitations, 0);
    }

    #[test]
    fn pickup_requires_live_distinct_devices_and_a_peer() {
        let mut s = FTSession::default();
        s.group_id = Uuid::new_v4().to_string();
        s.start_time = Some(1_800_000_000_000);
        s.report_id = "report".into();
        s.my_handles = vec!["me".into()];
        let mut events = MoveEvents::default();
        for (id, handle) in [(1, "me"), (2, "peer")] {
            s.members.insert(FTMember { handle: handle.into(), nickname: None });
            s.participants.insert(id.to_string(), FTParticipant {
                participant_id: id, handle: handle.into(), token: Some(handle.into()),
                active: Some(Default::default()), ..Default::default()
            });
        }
        assert!(events.candidate(&s, "tablet").is_none());
        assert_eq!(events.evaluate(&s, "tablet", 100_000).unwrap_err(), "unconfirmed");
        s.snapshot_ms = Some(99_000);
        for p in s.participants.values_mut() {
            p.last_join_date = Some(94_000);
            let a = p.active.as_mut().unwrap();
            a.identifier = p.participant_id;
            a.avc_data = vec![1];
        }
        assert!(events.evaluate(&s, "tablet", 100_000).is_ok());
        assert!(events.evaluate(&s, "tablet", 129_000).is_err());
        assert!(events.evaluate(&s, "tablet", 90_000).is_err());
        events.observe(&FTMessage::Decline { guid: s.group_id.clone() });
        assert_eq!(events.evaluate(&s, "tablet", 100_000).unwrap_err(), "ended");
        events = MoveEvents::default();
        s.snapshot_ms = None;
        for p in s.participants.values_mut() { p.last_join_date = None; }
        for participant in [1, 2] {
            events.joined.insert((s.group_id.clone(), participant), Instant::now());
        }
        assert_eq!(events.candidate(&s, "tablet").unwrap().peers, ["peer"]);
        assert!(events.candidate(&s, "me").is_none());
        let saved_start = s.start_time.take();
        assert!(events.candidate(&s, "tablet").is_none());
        s.start_time = saved_start;
        s.participants.get_mut("2").unwrap().active = None;
        assert!(events.candidate(&s, "tablet").is_none());
        s.participants.get_mut("2").unwrap().active = Some(Default::default());
        s.is_ringing_inaccurate = true;
        assert!(events.candidate(&s, "tablet").is_none());
        s.is_ringing_inaccurate = false;
        events.observe(&FTMessage::LeaveEvent { guid: s.group_id.clone(), participant: 1, handle: "me".into() });
        assert!(events.candidate(&s, "tablet").is_none());
    }
}
