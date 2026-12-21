use iptv_core::mp2::Mp2Decoder;

const SINE: &[u8] = include_bytes!("data/sine1k.mp2");

fn samples(pcm: &[u8]) -> Vec<i16> {
    pcm.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]])).collect()
}

fn frames(data: &[u8]) -> Vec<&[u8]> {
    let mut out = Vec::new();
    let mut pos = 0;
    while pos + 4 <= data.len() {
        let br = [32u32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384][((data[pos + 2] >> 4) - 1) as usize];
        let rate = [44_100u32, 48_000, 32_000][((data[pos + 2] >> 2) & 3) as usize];
        let len = (144 * br * 1000 / rate) as usize + ((data[pos + 2] >> 1) & 1) as usize;
        if pos + len > data.len() {
            break;
        }
        out.push(&data[pos..pos + len]);
        pos += len;
    }
    out
}

fn goertzel(x: &[i16], rate: f64, freq: f64) -> f64 {
    let k = 2.0 * (2.0 * std::f64::consts::PI * freq / rate).cos();
    let (mut s1, mut s2) = (0.0, 0.0);
    for &v in x {
        let s = v as f64 + k * s1 - s2;
        s2 = s1;
        s1 = s;
    }
    s1 * s1 + s2 * s2 - k * s1 * s2
}

#[test]
fn decodes_sine_with_correct_frequency() {
    let d = Mp2Decoder::new();
    let mut left = Vec::new();
    for f in frames(SINE) {
        let out = d.decode(f.to_vec()).expect("frame");
        assert_eq!(out.sample_rate, 48_000);
        assert_eq!(out.channels, 2);
        assert_eq!(out.pcm.len(), 1152 * 2 * 2);
        left.extend(samples(&out.pcm).into_iter().step_by(2));
    }
    let body = &left[2304..];
    let on = goertzel(body, 48_000.0, 1000.0);
    let off = goertzel(body, 48_000.0, 3000.0);
    assert!(on > off * 1000.0, "on {on} off {off}");
    let peak = body.iter().map(|v| v.unsigned_abs()).max().unwrap();
    assert!(peak > 2000, "peak {peak}");
}

#[test]
fn whole_buffer_with_many_frames_decodes() {
    let d = Mp2Decoder::new();
    let out = d.decode(SINE.to_vec()).expect("pcm");
    assert_eq!(out.pcm.len(), frames(SINE).len() * 1152 * 4);
}

#[test]
fn garbage_and_truncation_never_panic() {
    let d = Mp2Decoder::new();
    let mut seed = 0x1234_5678_u64;
    for round in 0..3000 {
        let mut buf = SINE[(round * 7) % 4000..][..2000].to_vec();
        for _ in 0..(round % 40) {
            seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            let i = (seed >> 33) as usize % buf.len();
            buf[i] = (seed >> 20) as u8;
        }
        buf.truncate(1 + (round * 13) % 2000);
        let _ = d.decode(buf);
    }
    assert!(d.decode(vec![0u8; 100]).is_none());
    assert!(d.decode(Vec::new()).is_none());
    assert!(d.decode(vec![0xFF; 70_000]).is_none());
    assert!(d.decode(frames(SINE)[5].to_vec()).is_some());
}
