use super::{Result, MAX_FRAMES, SAMPLES};
use std::ffi::c_void;

// TS 26.445 Annex A primary mode index -> bytes in one 20 ms frame.
const SIZES: [usize; 13] = [7, 18, 20, 24, 33, 41, 61, 80, 120, 160, 240, 320, 6];

fn compact(data: &[u8]) -> Option<(u8, &[u8])> {
    let mode = SIZES.iter().position(|&n| n == data.len())?;
    if mode == 0 && data[0] & 0x80 != 0 {
        return None;
    } // AMR-WB IO SID
    Some((mode as u8, data))
}

pub(super) fn frames(packet: &[u8]) -> Result<Vec<(u8, &[u8])>> {
    if let Some(frame) = compact(packet) {
        return Ok(vec![frame]);
    }
    if let Ok(units) = super::units(packet) {
        if let Some(frames) = units.into_iter().map(compact).collect::<Option<Vec<_>>>() {
            return Ok(frames);
        }
    }
    // Header-full: optional codec mode request, then all ToCs, then speech data.
    let mut data = packet;
    if data.first().is_some_and(|b| b & 0x80 != 0) {
        data = &data[1..];
    }
    let mut modes = vec![];
    loop {
        let (&toc, rest) = data.split_first().ok_or("missing EVS header")?;
        let mode = toc & 15;
        if toc & 0xb0 != 0 || mode as usize >= SIZES.len() || modes.len() == MAX_FRAMES {
            return Err("unsupported EVS mode");
        }
        modes.push(mode);
        data = rest;
        if toc & 0x40 == 0 {
            break;
        }
    }
    let mut frames = Vec::with_capacity(modes.len());
    for mode in modes {
        let (unit, rest) = data
            .split_at_checked(SIZES[mode as usize])
            .ok_or("short EVS packet")?;
        frames.push((mode, unit));
        data = rest;
    }
    if !data.is_empty() {
        return Err("trailing EVS bytes");
    }
    Ok(frames)
}

extern "C" {
    fn fn_evs_open() -> *mut c_void;
    fn fn_evs_close(handle: *mut c_void);
    fn fn_evs_decode(
        handle: *mut c_void,
        data: *mut u8,
        size: i32,
        mode: i32,
        out: *mut i16,
    ) -> i32;
}

pub(super) struct Decoder {
    handle: *mut c_void,
    history: [f32; 31],
}

// Owned by the call's single receiver and never used concurrently.
unsafe impl Send for Decoder {}

impl Drop for Decoder {
    fn drop(&mut self) {
        unsafe {
            fn_evs_close(self.handle);
        }
    }
}

impl Decoder {
    pub(super) fn open() -> Result<Self> {
        let handle = unsafe { fn_evs_open() };
        if handle.is_null() {
            return Err("EVS unavailable");
        }
        Ok(Self {
            handle,
            history: [0.; 31],
        })
    }

    fn decode(&mut self, mode: u8, data: &[u8]) -> Result<[i16; SAMPLES * 2]> {
        if SIZES.get(mode as usize) != Some(&data.len()) {
            return Err("bad EVS length");
        }
        let mut frame = [0u8; 320];
        frame[..data.len()].copy_from_slice(data);
        let mut pcm = [0i16; SAMPLES * 2];
        // The C shim consumes one complete primary frame and writes 960 samples.
        let ret = unsafe {
            fn_evs_decode(
                self.handle,
                frame.as_mut_ptr(),
                data.len() as i32,
                mode.into(),
                pcm.as_mut_ptr(),
            )
        };
        if ret != 0 {
            return Err("EVS decode failed");
        }
        Ok(pcm)
    }

    pub(super) fn append(&mut self, mode: u8, data: &[u8], output: &mut Vec<u8>) -> Result<()> {
        // A windowed half-band filter prevents aliasing during 48 -> 24 kHz conversion.
        static TAPS: std::sync::LazyLock<[f32; 31]> = std::sync::LazyLock::new(|| {
            use std::f32::consts::PI;
            std::array::from_fn(|i| {
                let x = PI * (i as f32 - 15.);
                if i == 15 {
                    0.5
                } else {
                    (x / 2.).sin() / x * (0.54 + 0.46 * (x / 15.).cos())
                }
            })
        });
        for pair in self.decode(mode, data)?.as_chunks::<2>().0 {
            self.history.copy_within(2.., 0);
            self.history[29] = pair[0] as f32;
            self.history[30] = pair[1] as f32;
            let v: f32 = self
                .history
                .iter()
                .zip(TAPS.iter())
                .map(|(x, h)| x * h)
                .sum();
            output.extend_from_slice(&(v.round() as i16).to_le_bytes());
        }
        Ok(())
    }
}

#[test]
fn matches_reference_decoder_before_resampling() {
    for (mode, encoded, reference) in [
        (
            4,
            &include_bytes!("../tests/data/evs-13200.bin")[..],
            &include_bytes!("../tests/data/reference-13200.pcm")[..],
        ),
        (
            6,
            &include_bytes!("../tests/data/evs-24400.bin")[..],
            &include_bytes!("../tests/data/reference-24400.pcm")[..],
        ),
    ] {
        let mut decoder = Decoder::open().unwrap();
        let pcm: Vec<i16> = encoded
            .chunks_exact(SIZES[mode])
            .flat_map(|frame| decoder.decode(mode as u8, frame).unwrap())
            .collect();
        assert_eq!(pcm.len() * 2, reference.len());
        let mut error = 0_f64;
        let mut signal = 0_f64;
        for (sample, pair) in pcm.iter().zip(reference.as_chunks::<2>().0) {
            let expected = i16::from_le_bytes(*pair) as f64;
            signal += expected * expected;
            error += (expected - *sample as f64).powi(2);
        }
        // Allow floating-point rounding across toolchains. Require > 50 dB SNR.
        assert!(
            error * 100_000. < signal,
            "mode {mode}, relative error {}",
            error / signal
        );
    }
}
