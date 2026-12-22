//! One-to-one FaceTime microphone audio and the sound of the other side's screen share.
mod evs;
mod share;
pub use share::{ShareReceiver, ShareTransmitter, SHARE_CHANNELS, SHARE_PCM_BYTES, SHARE_RATE};
use fdk_aac::dec::{Decoder, Transport};
use fdk_aac_sys as sys;
use std::{ffi::c_void, ptr};

pub const RATE: u32 = 24_000;
pub const SAMPLES: usize = 480;
pub const PCM_BYTES: usize = SAMPLES * 2;
const MAX_FRAMES: usize = 8;
type Result<T> = std::result::Result<T, &'static str>;

pub struct Transmitter {
    handle: sys::HANDLE_AACENCODER,
    output: Vec<u8>,
    timestamp: u32,
    channels: usize,
}

// The encoder belongs to one call and is accessed exclusively via &mut self.
unsafe impl Send for Transmitter {}

impl Drop for Transmitter {
    fn drop(&mut self) {
        unsafe {
            sys::aacEncClose(&mut self.handle);
        }
    }
}

fn check(status: sys::AACENC_ERROR) -> Result<()> {
    if status == sys::AACENC_ERROR_AACENC_OK {
        Ok(())
    } else {
        Err("AAC-ELD encoder error")
    }
}

pub struct Receiver {
    aac: Decoder,
    evs: Option<evs::Decoder>,
}

pub enum Payload {
    AacEld,
    Evs,
}

// Use the encoder's raw AudioSpecificConfig for the matching decoder, including
// ELD's 480-sample frame flag. Platform encoders may silently choose 512.
pub fn open() -> Result<(Transmitter, Receiver)> {
    let (tx, config) = encoder(RATE, 1, 32_000)?;
    Ok((
        tx,
        Receiver {
            aac: decoder(&config)?,
            evs: None,
        },
    ))
}

fn decoder(config: &[u8]) -> Result<Decoder> {
    let mut aac = Decoder::new(Transport::Raw);
    aac.config_raw(config).map_err(|e| e.message())?;
    Ok(aac)
}

/// An AAC-ELD encoder with 480-sample frames, and its raw AudioSpecificConfig.
fn encoder(rate: u32, channels: usize, bitrate: u32) -> Result<(Transmitter, Vec<u8>)> {
    let mut handle = ptr::null_mut();
    unsafe {
        check(sys::aacEncOpen(&mut handle, 0, channels as u32))?;
    }
    let mut tx = Transmitter {
        handle,
        output: vec![],
        timestamp: 0,
        channels,
    };
    let params = [
        (
            sys::AACENC_PARAM_AACENC_AOT,
            sys::AUDIO_OBJECT_TYPE_AOT_ER_AAC_ELD as u32,
        ),
        (sys::AACENC_PARAM_AACENC_SAMPLERATE, rate),
        (sys::AACENC_PARAM_AACENC_CHANNELMODE, channels as u32),
        (sys::AACENC_PARAM_AACENC_SBR_MODE, 0),
        (sys::AACENC_PARAM_AACENC_GRANULE_LENGTH, SAMPLES as u32),
        (sys::AACENC_PARAM_AACENC_BITRATE, bitrate),
        (
            sys::AACENC_PARAM_AACENC_TRANSMUX,
            sys::TRANSPORT_TYPE_TT_MP4_RAW as u32,
        ),
        (sys::AACENC_PARAM_AACENC_AFTERBURNER, 1),
    ];
    // FDK initializes on a null-buffer encode. The handle is owned by tx even on error.
    let info = unsafe {
        for (param, value) in params {
            check(sys::aacEncoder_SetParam(handle, param, value))?;
        }
        check(sys::aacEncEncode(
            handle,
            ptr::null(),
            ptr::null(),
            ptr::null(),
            ptr::null_mut(),
        ))?;
        let mut info = std::mem::zeroed();
        check(sys::aacEncInfo(handle, &mut info))?;
        info
    };
    if info.frameLength != SAMPLES as u32 || info.inputChannels != channels as u32 {
        return Err("unexpected AAC-ELD format");
    }
    tx.output.resize(1 + info.maxOutBufBytes as usize, 0);
    Ok((tx, info.confBuf[..info.confSize as usize].to_vec()))
}

impl Transmitter {
    /// Encode exactly 480 samples per channel of PCM16LE. Return a PT 104 payload and its RTP time.
    pub fn packet(&mut self, bytes: &[u8]) -> Result<Option<(&[u8], u32)>> {
        if bytes.len() != PCM_BYTES * self.channels {
            return Err("expected 480 PCM samples");
        }
        let mut pcm = [0i16; SAMPLES * 2];
        for (out, pair) in pcm.iter_mut().zip(bytes.as_chunks::<2>().0) {
            *out = i16::from_le_bytes(*pair);
        }
        let mut input_ptr: *mut c_void = pcm.as_mut_ptr().cast();
        let mut output_ptr: *mut c_void = self.output[1..].as_mut_ptr().cast();
        let mut in_id = sys::AACENC_BufferIdentifier_IN_AUDIO_DATA as i32;
        let mut out_id = sys::AACENC_BufferIdentifier_OUT_BITSTREAM_DATA as i32;
        let mut in_bytes = bytes.len() as i32;
        let mut capacity = (self.output.len() - 1) as i32;
        let mut sample_bytes = 2;
        let mut byte = 1;
        let input = sys::AACENC_BufDesc {
            numBufs: 1,
            bufs: &mut input_ptr,
            bufferIdentifiers: &mut in_id,
            bufSizes: &mut in_bytes,
            bufElSizes: &mut sample_bytes,
        };
        let output = sys::AACENC_BufDesc {
            numBufs: 1,
            bufs: &mut output_ptr,
            bufferIdentifiers: &mut out_id,
            bufSizes: &mut capacity,
            bufElSizes: &mut byte,
        };
        let args = sys::AACENC_InArgs {
            numInSamples: (SAMPLES * self.channels) as i32,
            numAncBytes: 0,
        };
        // Both descriptors and their backing storage stay alive throughout this synchronous call.
        let mut result = unsafe { std::mem::zeroed() };
        unsafe {
            check(sys::aacEncEncode(
                self.handle,
                &input,
                &output,
                &args,
                &mut result,
            ))?;
        }
        if result.numInSamples != args.numInSamples {
            return Err("incomplete AAC input");
        }
        let size = u8::try_from(result.numOutBytes).map_err(|_| "AAC access unit too large")?;
        if size == 0 {
            return Ok(None);
        }
        self.output[0] = size;
        let time = self.timestamp;
        self.timestamp = time.wrapping_add(SAMPLES as u32);
        Ok(Some((&self.output[..=size as usize], time)))
    }
}

// Validate the entire packet before feeding any unit into a stateful decoder.
fn units(mut data: &[u8]) -> Result<Vec<&[u8]>> {
    let mut frames = vec![];
    while let Some((&size, rest)) = data.split_first() {
        if size == 0 || frames.len() == MAX_FRAMES {
            return Err("invalid audio frame count");
        }
        let (unit, tail) = rest
            .split_at_checked(size as usize)
            .ok_or("truncated audio unit")?;
        frames.push(unit);
        data = tail;
    }
    if frames.is_empty() {
        return Err("empty audio packet");
    }
    Ok(frames)
}

impl Receiver {
    /// Decode microphone packets into 24 kHz mono PCM16LE for AudioTrack.
    pub fn decode(&mut self, kind: Payload, packet: &[u8]) -> Result<Vec<u8>> {
        let mut pcm = Vec::with_capacity(PCM_BYTES);
        match kind {
            Payload::AacEld => {
                for frame in units(packet)? {
                    if self.aac.fill(frame).map_err(|e| e.message())? != frame.len() {
                        return Err("incomplete AAC access unit");
                    }
                    let mut samples = [0i16; SAMPLES];
                    self.aac
                        .decode_frame(&mut samples)
                        .map_err(|e| e.message())?;
                    let info = self.aac.stream_info();
                    if info.sampleRate != RATE as i32
                        || info.numChannels != 1
                        || info.frameSize != SAMPLES as i32
                    {
                        return Err("unexpected AAC output format");
                    }
                    pcm.extend(samples.iter().flat_map(|s| s.to_le_bytes()));
                }
            }
            Payload::Evs => {
                let frames = evs::frames(packet)?;
                if self.evs.is_none() {
                    self.evs = Some(evs::Decoder::open()?);
                }
                let decoder = self.evs.as_mut().unwrap();
                for (mode, bytes) in frames {
                    if let Err(e) = decoder.append(mode, bytes, &mut pcm) {
                        self.evs = None;
                        return Err(e);
                    }
                }
            }
        }
        Ok(pcm)
    }
}
