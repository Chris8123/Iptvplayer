use std::sync::Mutex;

use symphonia_bundle_mp3::MpaDecoder;
use symphonia_core::audio::GenericAudioBufferRef;
use symphonia_core::codecs::audio::well_known::CODEC_ID_MP2;
use symphonia_core::codecs::audio::{AudioCodecParameters, AudioDecoder, AudioDecoderOptions};
use symphonia_core::packet::PacketRef;
use symphonia_core::units::{Duration, Timestamp};

const BITRATES_V1: [u32; 15] = [0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384];
const BITRATES_V2: [u32; 15] = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160];
const RATES_V1: [u32; 3] = [44_100, 48_000, 32_000];
const MAX_INPUT: usize = 64 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Mp2Pcm {
    pub sample_rate: u32,
    pub channels: u32,
    pub pcm: Vec<u8>,
}

#[derive(uniffi::Object)]
pub struct Mp2Decoder {
    inner: Mutex<MpaDecoder>,
}

fn new_decoder() -> MpaDecoder {
    let mut params = AudioCodecParameters::new();
    params.for_codec(CODEC_ID_MP2);
    MpaDecoder::try_new(&params, &AudioDecoderOptions::default()).expect("mp2 decoder")
}

fn frame_len(h: &[u8]) -> Option<usize> {
    if h.len() < 4 || h[0] != 0xFF || h[1] & 0xE0 != 0xE0 {
        return None;
    }
    let version = (h[1] >> 3) & 3;
    let layer = (h[1] >> 1) & 3;
    if version == 1 || version == 0 || layer != 2 {
        return None;
    }
    let br_idx = (h[2] >> 4) as usize;
    let sr_idx = ((h[2] >> 2) & 3) as usize;
    if br_idx == 0 || br_idx >= 15 || sr_idx >= 3 {
        return None;
    }
    let (bitrate, rate) = if version == 3 {
        (BITRATES_V1[br_idx], RATES_V1[sr_idx])
    } else {
        (BITRATES_V2[br_idx], RATES_V1[sr_idx] / 2)
    };
    let padding = ((h[2] >> 1) & 1) as usize;
    Some((144 * bitrate * 1000 / rate) as usize + padding)
}

fn to_pcm(buf: GenericAudioBufferRef<'_>, out: &mut Vec<u8>) -> (u32, u32) {
    let spec = buf.spec().clone();
    let mut samples: Vec<i16> = Vec::with_capacity(buf.frames() * spec.channels().count());
    buf.copy_to_vec_interleaved(&mut samples);
    out.reserve(samples.len() * 2);
    for s in samples {
        out.extend_from_slice(&s.to_le_bytes());
    }
    (spec.rate(), spec.channels().count() as u32)
}

#[uniffi::export]
impl Mp2Decoder {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Mp2Decoder { inner: Mutex::new(new_decoder()) }
    }

    pub fn reset(&self) {
        if let Ok(mut d) = self.inner.lock() {
            d.reset();
        }
    }

    pub fn decode(&self, data: Vec<u8>) -> Option<Mp2Pcm> {
        if data.len() > MAX_INPUT {
            return None;
        }
        let mut guard = self.inner.lock().ok()?;
        let mut pcm = Vec::new();
        let mut format = None;
        let mut pos = 0;
        while pos + 4 <= data.len() {
            let Some(len) = frame_len(&data[pos..]) else {
                pos += 1;
                continue;
            };
            if pos + len > data.len() {
                break;
            }
            let packet = PacketRef::new(0, Timestamp::new(0), Duration::new(1152), &data[pos..pos + len]);
            let decoded = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| guard.decode_ref(&packet).map(|b| to_pcm(b, &mut pcm))));
            match decoded {
                Ok(Ok(f)) => format = Some(f),
                Ok(Err(_)) => {}
                Err(_) => {
                    *guard = new_decoder();
                    return None;
                }
            }
            pos += len;
        }
        format.map(|(sample_rate, channels)| Mp2Pcm { sample_rate, channels, pcm })
    }
}

impl Default for Mp2Decoder {
    fn default() -> Self {
        Self::new()
    }
}
