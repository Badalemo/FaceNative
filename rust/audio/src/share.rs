//! Sound of a screen share, in either direction: RTP payload 101, a 48 kHz stream group of its own.
//!
//! Packets advance 960 ticks and carry two 480-sample AAC-ELD units, framed like the microphone's
//! payload 104. The call setup does not say whether they are mono or stereo, and an ELD unit does
//! not either, so both decoders run until the bitstream rules one of them out.
use crate::{decoder, encoder, units, Decoder, Result, Transmitter, MAX_FRAMES, PCM_BYTES, SAMPLES};

pub const SHARE_RATE: u32 = 48_000;
/// Decoded sound is always interleaved stereo, whatever was sent.
pub const SHARE_CHANNELS: usize = 2;
/// How many more units one layout must reject before it is ruled out.
const LEAD: u32 = 4;
/// Refused packets in a row after which the layout is worked out afresh, as for a new share.
const START_OVER: u32 = 10;

/// Units of 255 bytes and more do not fit the one-byte size. Continuing the size in the next byte
/// after 255 is how MPEG-4 LATM does it. Not yet seen in a call: tried only when the plain form
/// does not add up.
fn long_units(mut data: &[u8]) -> Result<Vec<&[u8]>> {
    let mut frames = vec![];
    while !data.is_empty() {
        let full = data.iter().take_while(|&&b| b == 255).count();
        let last = *data.get(full).ok_or("truncated audio size")? as usize;
        let size = full * 255 + last;
        if size == 0 || frames.len() == MAX_FRAMES {
            return Err("invalid audio frame count");
        }
        let (unit, tail) = data[full + 1..]
            .split_at_checked(size)
            .ok_or("truncated audio unit")?;
        frames.push(unit);
        data = tail;
    }
    if frames.is_empty() {
        return Err("empty audio packet");
    }
    Ok(frames)
}

/// 20 ms of 48 kHz mono PCM16LE: one outgoing packet.
pub const SHARE_PCM_BYTES: usize = PCM_BYTES * 2;

/// Encodes our own shared sound. An iPhone sends and expects one channel here.
pub struct ShareTransmitter(Transmitter);

impl ShareTransmitter {
    pub fn open() -> Result<Self> {
        Ok(Self(encoder(SHARE_RATE, 1, 64_000)?.0))
    }

    /// Two length-prefixed units. None while the encoder has nothing to give yet.
    pub fn packet(&mut self, pcm: &[u8]) -> Result<Option<Vec<u8>>> {
        if pcm.len() != SHARE_PCM_BYTES {
            return Err("expected 960 PCM samples");
        }
        let mut packet = vec![];
        for half in pcm.chunks_exact(PCM_BYTES) {
            if let Some((unit, _)) = self.0.packet(half)? {
                packet.extend_from_slice(unit);
            }
        }
        Ok((!packet.is_empty()).then_some(packet))
    }
}

struct Candidate {
    channels: usize,
    aac: Decoder,
    rejected: u32,
}

/// Opens its decoders with the first packet, so a call without a share never depends on them.
#[derive(Default)]
pub struct ShareReceiver {
    candidates: Vec<Candidate>,
    refused: u32,
}

impl ShareReceiver {
    fn candidates() -> Result<Vec<Candidate>> {
        // Stereo first: it wins while both fit, which is what silence looks like.
        [2, 1]
            .into_iter()
            .map(|channels| {
                let (_, config) = encoder(SHARE_RATE, channels, 64_000)?;
                Ok(Candidate {
                    channels,
                    aac: decoder(&config)?,
                    rejected: 0,
                })
            })
            .collect()
    }

    /// The channel layout, once only one is left.
    pub fn channels(&self) -> Option<usize> {
        match &self.candidates[..] {
            [only] => Some(only.channels),
            _ => None,
        }
    }

    /// Decode one packet into 48 kHz interleaved stereo PCM16LE.
    pub fn decode(&mut self, packet: &[u8]) -> Result<Vec<u8>> {
        let frames = units(packet).or_else(|e| long_units(packet).map_err(|_| e))?;
        if self.candidates.is_empty() {
            self.candidates = Self::candidates()?;
        }
        let mut outputs = vec![];
        for candidate in &mut self.candidates {
            outputs.push(candidate.decode(&frames));
        }
        let best = (0..self.candidates.len())
            .min_by_key(|&i| self.candidates[i].rejected)
            .unwrap();
        let fewest = self.candidates[best].rejected;
        self.candidates.retain(|c| c.rejected < fewest + LEAD);
        // Only the difference matters. Keeps ordinary losses from adding up over a long share.
        for candidate in &mut self.candidates {
            candidate.rejected -= fewest;
        }
        let result = outputs.swap_remove(best);
        self.refused = if result.is_ok() { 0 } else { self.refused + 1 };
        if self.refused == START_OVER {
            *self = Self::default();
        }
        result
    }
}

impl Candidate {
    fn decode(&mut self, frames: &[&[u8]]) -> Result<Vec<u8>> {
        let mut pcm = Vec::with_capacity(frames.len() * SAMPLES * SHARE_CHANNELS * 2);
        let mut failure = None;
        for frame in frames {
            if let Err(e) = self.unit(frame, &mut pcm) {
                self.rejected += 1;
                failure = Some(e);
            }
        }
        failure.map_or(Ok(pcm), Err)
    }

    fn unit(&mut self, frame: &[u8], pcm: &mut Vec<u8>) -> Result<()> {
        if self.aac.fill(frame).map_err(|e| e.message())? != frame.len() {
            return Err("incomplete AAC access unit");
        }
        let mut samples = [0i16; SAMPLES * SHARE_CHANNELS];
        self.aac
            .decode_frame(&mut samples[..SAMPLES * self.channels])
            .map_err(|e| e.message())?;
        let info = self.aac.stream_info();
        if info.sampleRate != SHARE_RATE as i32
            || info.numChannels != self.channels as i32
            || info.frameSize != SAMPLES as i32
        {
            return Err("unexpected AAC output format");
        }
        for frame in samples[..SAMPLES * self.channels].chunks_exact(self.channels) {
            pcm.extend(frame[0].to_le_bytes());
            pcm.extend(frame[self.channels - 1].to_le_bytes());
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Two 480-sample units per packet, as in the recorded call headers.
    fn packets(channels: usize, bitrate: u32, count: usize, level: f64) -> Vec<Vec<u8>> {
        let (mut tx, _) = encoder(SHARE_RATE, channels, bitrate).unwrap();
        let mut n = 0u32;
        let mut noise = 1u32;
        (0..count)
            .map(|_| {
                let mut packet = vec![];
                for _ in 0..2 {
                    let mut pcm = vec![];
                    for _ in 0..SAMPLES {
                        for c in 0..channels {
                            // Left 440 Hz, right 1 kHz, with some noise so units carry real detail.
                            let hz = [440.0, 1000.0][c];
                            let t = n as f64 / SHARE_RATE as f64;
                            noise = noise.wrapping_mul(1664525).wrapping_add(1013904223);
                            let hiss = (noise >> 16) as f64 / 65536.0 - 0.5;
                            let v = (t * hz * std::f64::consts::TAU).sin() + 0.1 * hiss;
                            pcm.extend(((v * level) as i16).to_le_bytes());
                        }
                        n += 1;
                    }
                    if let Some((unit, _)) = tx.packet(&pcm).unwrap() {
                        packet.extend_from_slice(unit);
                    }
                }
                packet
            })
            .filter(|p| !p.is_empty())
            .collect()
    }

    fn strength(pcm: &[u8], channel: usize, hz: f64) -> f64 {
        let (mut re, mut im, mut count) = (0.0, 0.0, 0.0);
        for (i, s) in pcm.chunks_exact(4).enumerate() {
            let v = i16::from_le_bytes([s[channel * 2], s[channel * 2 + 1]]) as f64;
            let a = i as f64 / SHARE_RATE as f64 * hz * std::f64::consts::TAU;
            re += v * a.cos();
            im += v * a.sin();
            count += 1.0;
        }
        2.0 * (re * re + im * im).sqrt() / count
    }

    fn run(channels: usize, bitrate: u32) -> (ShareReceiver, Vec<u8>, usize) {
        let mut rx = ShareReceiver::default();
        let mut pcm = vec![];
        let mut decided = usize::MAX;
        for (i, packet) in packets(channels, bitrate, 100, 8000.0).iter().enumerate() {
            if let Ok(out) = rx.decode(packet) {
                pcm.extend(out);
            }
            if decided == usize::MAX && rx.channels().is_some() {
                decided = i;
            }
        }
        (rx, pcm, decided)
    }

    #[test]
    fn our_own_share_is_heard_as_one_channel() {
        let mut tx = ShareTransmitter::open().unwrap();
        let mut rx = decoder(&encoder(SHARE_RATE, 1, 64_000).unwrap().1).unwrap();
        assert!(tx.packet(&[0; PCM_BYTES]).is_err());
        let (mut n, mut sent, mut heard) = (0u32, 0, vec![]);
        for _ in 0..100 {
            let mut pcm = vec![];
            for _ in 0..SAMPLES * 2 {
                let v = (n as f64 / SHARE_RATE as f64 * 440.0 * std::f64::consts::TAU).sin();
                pcm.extend(((v * 8000.0) as i16).to_le_bytes());
                n += 1;
            }
            let Some(packet) = tx.packet(&pcm).unwrap() else { continue };
            sent += 1;
            let frames = units(&packet).unwrap();
            assert_eq!(frames.len(), 2);
            for frame in frames {
                assert_eq!(rx.fill(frame).unwrap(), frame.len());
                let mut out = [0i16; SAMPLES];
                rx.decode_frame(&mut out).unwrap();
                let info = rx.stream_info();
                assert_eq!((info.sampleRate, info.numChannels, info.frameSize), (48_000, 1, 480));
                heard.extend(out.iter().flat_map(|s| [*s, *s]).flat_map(|s| s.to_le_bytes()));
            }
        }
        assert!(sent >= 98, "{sent}");
        assert!(strength(&heard[heard.len() - 48_000 * 4..], 0, 440.0) > 6000.0);
    }

    #[test]
    fn stereo_share_plays_each_side() {
        for bitrate in [64_000, 96_000] {
            let (rx, pcm, decided) = run(2, bitrate);
            assert_eq!(rx.channels(), Some(2), "{bitrate}");
            assert!(decided < 25, "{bitrate}: decided after {decided} packets");
            let tail = &pcm[pcm.len() - 48_000 * 4..];
            assert!(strength(tail, 0, 440.0) > 6000.0);
            assert!(strength(tail, 1, 1000.0) > 6000.0);
            assert!(strength(tail, 0, 1000.0) < 600.0);
        }
    }

    #[test]
    fn mono_share_plays_on_both_sides() {
        for bitrate in [48_000, 64_000] {
            let (rx, pcm, decided) = run(1, bitrate);
            assert_eq!(rx.channels(), Some(1), "{bitrate}");
            assert!(decided < 25, "{bitrate}: decided after {decided} packets");
            let tail = &pcm[pcm.len() - 48_000 * 4..];
            assert!(strength(tail, 0, 440.0) > 6000.0);
            assert!(strength(tail, 1, 440.0) > 6000.0);
        }
    }

    #[test]
    fn a_new_share_may_have_another_layout() {
        for (first, second) in [(1, 2), (2, 1)] {
            let (mut rx, _, _) = run(first, 64_000);
            assert_eq!(rx.channels(), Some(first));
            let next = packets(second, 64_000, 100, 8000.0);
            let played = next.iter().filter(|p| rx.decode(p).is_ok()).count();
            assert_eq!(rx.channels(), Some(second));
            assert!(played > 60, "{first} to {second}: {played}");
        }
    }

    #[test]
    fn no_noise_while_the_layout_is_unknown() {
        for channels in [1, 2] {
            for level in [300.0, 8000.0] {
                let mut rx = ShareReceiver::default();
                for packet in packets(channels, 64_000, 40, level) {
                    let Ok(pcm) = rx.decode(&packet) else { continue };
                    let samples = pcm.as_chunks::<2>().0.iter();
                    let peak = samples.map(|s| i16::from_le_bytes(*s).unsigned_abs()).max();
                    assert!((peak.unwrap() as f64) < level * 1.3, "{channels} {level} {peak:?}");
                }
            }
        }
    }

    #[test]
    fn silence_stays_silent() {
        for channels in [1, 2] {
            let mut rx = ShareReceiver::default();
            for packet in packets(channels, 64_000, 50, 0.0) {
                if let Ok(pcm) = rx.decode(&packet) {
                    let loud = pcm.as_chunks::<2>().0.iter();
                    assert!(loud.map(|s| i16::from_le_bytes(*s)).all(|s| s.abs() < 8));
                }
            }
        }
    }

    #[test]
    fn damaged_packets_are_refused_without_stopping_the_share() {
        let mut rx = ShareReceiver::default();
        assert!(rx.decode(&[]).is_err());
        assert!(rx.decode(&[9, 1, 2]).is_err());
        assert!(rx.decode(&[255]).is_err());
        let good = packets(2, 96_000, 60, 8000.0);
        let played = good.iter().filter(|p| rx.decode(p).is_ok()).count();
        assert!(played > 50, "{played}");
    }

    #[test]
    fn units_longer_than_one_size_byte_are_split() {
        let mut packet = vec![255, 45];
        packet.extend([1; 300]);
        packet.push(20);
        packet.extend([2; 20]);
        let frames = units(&packet).or_else(|_| long_units(&packet)).unwrap();
        assert_eq!(frames, [&[1u8; 300][..], &[2u8; 20][..]]);
    }
}
