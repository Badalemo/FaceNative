use facenative_audio::{open, Payload, PCM_BYTES, RATE, SAMPLES};

fn assert_tone(pcm: &[u8]) {
    let samples: Vec<_> = pcm
        .as_chunks::<2>()
        .0
        .iter()
        .skip(10 * SAMPLES)
        .map(|p| i16::from_le_bytes(*p) as f64)
        .collect();
    let energy: f64 = samples.iter().map(|x| x * x).sum();
    assert!(energy > samples.len() as f64 * 100.0);
    let mut re = 0.;
    let mut im = 0.;
    for (n, sample) in samples.iter().enumerate() {
        let phase = std::f64::consts::TAU * 1000. * n as f64 / RATE as f64;
        re += phase.cos() * sample;
        im += phase.sin() * sample;
    }
    let fraction = (re * re + im * im) * 2. / (samples.len() as f64 * energy);
    assert!(fraction > 0.80, "1 kHz fraction {fraction}");
}

#[test]
fn aac_eld_preserves_voice_and_rtp_clock() {
    let (mut tx, mut rx) = open().unwrap();
    let mut pcm = vec![];
    let mut count = 0;
    let tone: Vec<u8> = (0..SAMPLES)
        .flat_map(|i| {
            let phase = std::f64::consts::TAU * 1000. * i as f64 / RATE as f64;
            ((phase.sin() * 10000.) as i16).to_le_bytes()
        })
        .collect();
    for _ in 0..60 {
        if let Some((packet, timestamp)) = tx.packet(&tone).unwrap() {
            assert_eq!(packet.len(), packet[0] as usize + 1);
            assert_eq!(timestamp, count * 480);
            let decoded = rx.decode(Payload::AacEld, packet).unwrap();
            assert_eq!(decoded.len(), PCM_BYTES);
            pcm.extend(decoded);
            count += 1;
        }
    }
    assert!(count >= 58);
    assert_tone(&pcm);
}

#[test]
fn handles_multiple_access_units_and_rejects_malformed_lengths() {
    let (mut tx, mut rx) = open().unwrap();
    assert!(tx.packet(&[0; PCM_BYTES - 1]).is_err());
    for bad in [&[][..], &[0], &[8, 1], &[1, 2, 3], &[1; 18]] {
        assert!(rx.decode(Payload::AacEld, bad).is_err());
    }
    let mut packet = vec![];
    for _ in 0..3 {
        if let Some((payload, _)) = tx.packet(&[0; PCM_BYTES]).unwrap() {
            packet.extend_from_slice(payload);
            break;
        }
    }
    assert!(!packet.is_empty());
    packet.extend_from_within(..);
    assert_eq!(
        rx.decode(Payload::AacEld, &packet).unwrap().len(),
        PCM_BYTES * 2
    );
}

// Synthetic 1 kHz tones generated with TS 26.443 EVS_cod -no_delay_cmp -mime.
// Each file contains only the 30 compact primary frames, without MIME or ToC bytes.
#[test]
fn evs_reference_frames_decode_in_all_three_packet_forms() {
    for (mode, size, data) in [
        (4, 33, &include_bytes!("data/evs-13200.bin")[..]),
        (6, 61, &include_bytes!("data/evs-24400.bin")[..]),
    ] {
        let mut reference = vec![];
        for prefix in [None, Some(mode), Some(size as u8)] {
            let (_, mut rx) = open().unwrap();
            let mut pcm = vec![];
            for frame in data.chunks_exact(size) {
                let mut packet: Vec<_> = prefix.into_iter().collect();
                packet.extend_from_slice(frame);
                let decoded = rx.decode(Payload::Evs, &packet).unwrap();
                assert_eq!(decoded.len(), PCM_BYTES);
                pcm.extend(decoded);
            }
            assert_eq!(pcm.len(), 30 * PCM_BYTES);
            assert_tone(&pcm);
            if prefix.is_none() {
                reference = pcm;
            } else {
                assert_eq!(reference, pcm);
            }
        }
    }
}

#[test]
fn decoder_survives_bad_evs_packet_and_mode_change() {
    let (mut tx, mut rx) = open().unwrap();
    for bad in [&[][..], &[0x7f; 5], &[0x04, 1, 2], &[0xff; 500]] {
        assert!(rx.decode(Payload::Evs, bad).is_err());
    }
    let evs = &include_bytes!("data/evs-13200.bin")[..33];
    assert_eq!(rx.decode(Payload::Evs, evs).unwrap().len(), PCM_BYTES);
    let (packet, _) = tx.packet(&[0; PCM_BYTES]).unwrap().unwrap();
    assert_eq!(rx.decode(Payload::AacEld, packet).unwrap().len(), PCM_BYTES);
}
