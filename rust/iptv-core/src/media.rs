use std::cmp::Ordering;

use image::{ImageDecoder, ImageReader};

use crate::lang::t;
use crate::CoreError;

pub const MAX_IMAGE_BYTES: usize = 128 * 1024 * 1024;
const MAX_DECODE_PIXELS: u64 = 120_000_000;
const MAX_DECODE_ALLOC: u64 = 768 * 1024 * 1024;
const MAX_PREVIEW_CANDIDATES: usize = 96;
const MIN_PREVIEW_BYTES: usize = 8 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum MediaKind {
    Folder,
    Video,
    Audio,
    Image,
    Subtitle,
    Other,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum MediaSort {
    NameAsc,
    NameDesc,
    DateNew,
    DateOld,
    SizeBig,
    SizeSmall,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MediaEntry {
    pub name: String,
    pub size: u64,
    pub modified: u64,
    pub kind: MediaKind,
}

#[derive(uniffi::Record)]
pub struct DecodedImage {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

const VIDEO: &[&str] = &[
    "mp4", "m4v", "mkv", "webm", "avi", "mov", "qt", "wmv", "flv", "f4v", "mpg", "mpeg", "mpe", "m2v", "ts", "m2ts", "mts", "vob", "ogv", "3gp", "3g2",
    "asf", "divx", "rm", "rmvb", "mxf", "dv", "trp", "tp", "evo", "wtv", "ivf",
];
const AUDIO: &[&str] = &[
    "mp3", "flac", "wav", "wave", "aac", "m4a", "m4b", "ogg", "oga", "opus", "spx", "wma", "aiff", "aif", "aifc", "ape", "alac", "amr", "awb", "mka", "mid",
    "midi", "wv", "dsf", "dff", "ac3", "eac3", "ec3", "dts", "mp2", "mpc", "caf", "tta", "weba",
];
const IMAGE: &[&str] = &[
    "jpg", "jpeg", "jpe", "jfif", "png", "gif", "webp", "bmp", "dib", "heic", "heif", "hif", "avif", "jxl", "tif", "tiff", "ico", "tga", "qoi", "pbm", "pgm",
    "ppm", "pnm", "hdr",
];
const RAW: &[&str] = &[
    "dng", "cr2", "cr3", "crw", "nef", "nrw", "arw", "sr2", "srf", "orf", "rw2", "raf", "pef", "srw", "x3f", "3fr", "erf", "kdc", "dcr", "mef", "mos", "rwl",
    "iiq", "raw",
];
const SUBTITLE: &[&str] = &["srt", "vtt", "ass", "ssa", "ttml", "dfxp", "xml", "lrc"];

fn extension(name: &str) -> Option<String> {
    let (stem, ext) = name.rsplit_once('.')?;
    if stem.is_empty() || ext.is_empty() || ext.len() > 8 {
        return None;
    }
    Some(ext.to_ascii_lowercase())
}

pub fn kind_of(name: &str) -> MediaKind {
    let Some(ext) = extension(name) else { return MediaKind::Other };
    let e = ext.as_str();
    if VIDEO.contains(&e) {
        MediaKind::Video
    } else if AUDIO.contains(&e) {
        MediaKind::Audio
    } else if IMAGE.contains(&e) || RAW.contains(&e) {
        MediaKind::Image
    } else if SUBTITLE.contains(&e) && e != "xml" {
        MediaKind::Subtitle
    } else {
        MediaKind::Other
    }
}

pub fn is_raw(name: &str) -> bool {
    extension(name).is_some_and(|e| RAW.contains(&e.as_str()))
}

#[uniffi::export]
pub fn media_kind_of(name: String) -> MediaKind {
    kind_of(&name)
}

#[uniffi::export]
pub fn media_is_raw(name: String) -> bool {
    is_raw(&name)
}

#[uniffi::export]
pub fn media_is_supported_name(name: String) -> bool {
    !matches!(kind_of(&name), MediaKind::Other)
}

pub fn natural_cmp(a: &str, b: &str) -> Ordering {
    let mut ai = a.chars().peekable();
    let mut bi = b.chars().peekable();
    loop {
        match (ai.peek().copied(), bi.peek().copied()) {
            (None, None) => return a.cmp(b),
            (None, Some(_)) => return Ordering::Less,
            (Some(_), None) => return Ordering::Greater,
            (Some(x), Some(y)) if x.is_ascii_digit() && y.is_ascii_digit() => {
                let mut na = String::new();
                while let Some(c) = ai.peek().copied().filter(char::is_ascii_digit) {
                    na.push(c);
                    ai.next();
                }
                let mut nb = String::new();
                while let Some(c) = bi.peek().copied().filter(char::is_ascii_digit) {
                    nb.push(c);
                    bi.next();
                }
                let ta = na.trim_start_matches('0');
                let tb = nb.trim_start_matches('0');
                let o = ta.len().cmp(&tb.len()).then_with(|| ta.cmp(tb));
                if o != Ordering::Equal {
                    return o;
                }
            }
            (Some(x), Some(y)) => {
                let lx = x.to_lowercase().next().unwrap_or(x);
                let ly = y.to_lowercase().next().unwrap_or(y);
                if lx != ly {
                    return lx.cmp(&ly);
                }
                ai.next();
                bi.next();
            }
        }
    }
}

#[uniffi::export]
pub fn media_sort(mut entries: Vec<MediaEntry>, mode: MediaSort) -> Vec<MediaEntry> {
    entries.sort_by(|a, b| {
        let fa = a.kind != MediaKind::Folder;
        let fb = b.kind != MediaKind::Folder;
        fa.cmp(&fb).then_with(|| match mode {
            MediaSort::NameAsc => natural_cmp(&a.name, &b.name),
            MediaSort::NameDesc => natural_cmp(&b.name, &a.name),
            MediaSort::DateNew => b.modified.cmp(&a.modified).then_with(|| natural_cmp(&a.name, &b.name)),
            MediaSort::DateOld => a.modified.cmp(&b.modified).then_with(|| natural_cmp(&a.name, &b.name)),
            MediaSort::SizeBig => b.size.cmp(&a.size).then_with(|| natural_cmp(&a.name, &b.name)),
            MediaSort::SizeSmall => a.size.cmp(&b.size).then_with(|| natural_cmp(&a.name, &b.name)),
        })
    });
    entries
}

pub fn valid_item_name(s: &str) -> bool {
    !s.is_empty() && s.chars().count() <= 255 && s != "." && s != ".." && !s.chars().any(|c| c.is_control() || matches!(c, '\\' | '/'))
}

pub fn split_path(path: &str) -> Result<Vec<String>, CoreError> {
    let parts: Vec<String> = path.split(['/', '\\']).filter(|p| !p.is_empty()).map(String::from).collect();
    if parts.len() > 32 || parts.iter().any(|p| !valid_item_name(p)) {
        return Err(CoreError::Media { message: t("Ungültiger Pfad", "Invalid path") });
    }
    Ok(parts)
}

fn jpeg_end(d: &[u8], start: usize) -> Option<usize> {
    if d.get(start..start + 3)? != [0xFF, 0xD8, 0xFF] {
        return None;
    }
    let mut p = start + 2;
    let mut frames = 0u32;
    loop {
        while *d.get(p)? == 0xFF && *d.get(p + 1)? == 0xFF {
            p += 1;
        }
        if *d.get(p)? != 0xFF {
            return None;
        }
        let m = *d.get(p + 1)?;
        match m {
            0xD9 => return if frames > 0 { Some(p + 2) } else { None },
            0x01 | 0xD0..=0xD7 => p += 2,
            0x00 | 0xD8 => return None,
            _ => {
                let len = u16::from_be_bytes([*d.get(p + 2)?, *d.get(p + 3)?]) as usize;
                if len < 2 {
                    return None;
                }
                if matches!(m, 0xC0..=0xC2) {
                    frames += 1;
                }
                p += 2 + len;
                if m == 0xDA {
                    loop {
                        let rel = d.get(p..)?.iter().position(|&b| b == 0xFF)?;
                        p += rel;
                        match *d.get(p + 1)? {
                            0x00 | 0xD0..=0xD7 | 0xFF => p += 1,
                            _ => break,
                        }
                    }
                }
            }
        }
    }
}

#[uniffi::export]
pub fn media_raw_preview(data: Vec<u8>) -> Option<Vec<u8>> {
    if data.len() > MAX_IMAGE_BYTES {
        return None;
    }
    let mut best: Option<(usize, usize)> = None;
    let mut found = 0usize;
    let mut i = 0usize;
    while i + 3 < data.len() && found < MAX_PREVIEW_CANDIDATES {
        let Some(rel) = data[i..].windows(3).position(|w| w == [0xFF, 0xD8, 0xFF]) else { break };
        let s = i + rel;
        if let Some(e) = jpeg_end(&data, s) {
            found += 1;
            let len = e - s;
            if len >= MIN_PREVIEW_BYTES && best.is_none_or(|(bs, be)| len > be - bs) {
                best = Some((s, e));
            }
            i = e;
        } else {
            i = s + 3;
        }
    }
    best.map(|(s, e)| data[s..e].to_vec())
}

#[uniffi::export]
pub fn media_tiff_orientation(data: Vec<u8>) -> u8 {
    let head = &data[..data.len().min(64 * 1024)];
    orientation_tiff(head).unwrap_or(1)
}

fn orientation_tiff(d: &[u8]) -> Option<u8> {
    let le = match d.get(..4)? {
        [b'I', b'I', 42, 0] => true,
        [b'M', b'M', 0, 42] => false,
        _ => return None,
    };
    let u16at = |o: usize| -> Option<u16> {
        let b = [*d.get(o)?, *d.get(o + 1)?];
        Some(if le { u16::from_le_bytes(b) } else { u16::from_be_bytes(b) })
    };
    let u32at = |o: usize| -> Option<u32> {
        let b = [*d.get(o)?, *d.get(o + 1)?, *d.get(o + 2)?, *d.get(o + 3)?];
        Some(if le { u32::from_le_bytes(b) } else { u32::from_be_bytes(b) })
    };
    let ifd = u32at(4)? as usize;
    let count = u16at(ifd)? as usize;
    for n in 0..count.min(512) {
        let e = ifd + 2 + n * 12;
        if u16at(e)? == 0x0112 {
            let v = u16at(e + 8)?;
            return (1..=8).contains(&v).then_some(v as u8);
        }
    }
    None
}

fn fail(de: &str, en: &str) -> CoreError {
    CoreError::Media { message: t(de, en) }
}

#[uniffi::export]
pub fn media_decode_image(data: Vec<u8>, max_dimension: u32) -> Result<DecodedImage, CoreError> {
    if data.is_empty() || data.len() > MAX_IMAGE_BYTES {
        return Err(fail("Das Bild hat eine ungültige Größe", "The image has an invalid size"));
    }
    let max_dim = max_dimension.clamp(64, 4096);
    let mut reader = ImageReader::new(std::io::Cursor::new(&data))
        .with_guessed_format()
        .map_err(|_| fail("Bildformat nicht erkannt", "Image format not recognised"))?;
    let mut limits = image::Limits::default();
    limits.max_alloc = Some(MAX_DECODE_ALLOC);
    limits.max_image_width = Some(40_000);
    limits.max_image_height = Some(40_000);
    reader.limits(limits);
    let mut decoder = reader.into_decoder().map_err(|_| fail("Bildformat wird nicht unterstützt", "Image format is not supported"))?;
    let (w, h) = decoder.dimensions();
    if w == 0 || h == 0 || u64::from(w) * u64::from(h) > MAX_DECODE_PIXELS {
        return Err(fail("Das Bild ist zu groß", "The image is too large"));
    }
    let orientation = decoder.orientation().unwrap_or(image::metadata::Orientation::NoTransforms);
    let mut img = image::DynamicImage::from_decoder(decoder).map_err(|_| fail("Das Bild ist beschädigt", "The image is damaged"))?;
    img.apply_orientation(orientation);
    if img.width() > max_dim || img.height() > max_dim {
        img = img.resize(max_dim, max_dim, image::imageops::FilterType::Triangle);
    }
    let rgba = img.to_rgba8();
    Ok(DecodedImage { width: rgba.width(), height: rgba.height(), rgba: rgba.into_raw() })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kinds() {
        assert_eq!(kind_of("Film.MKV"), MediaKind::Video);
        assert_eq!(kind_of("a.flac"), MediaKind::Audio);
        assert_eq!(kind_of("IMG_1.CR2"), MediaKind::Image);
        assert_eq!(kind_of("x.heic"), MediaKind::Image);
        assert_eq!(kind_of("x.srt"), MediaKind::Subtitle);
        assert_eq!(kind_of("x.exe"), MediaKind::Other);
        assert_eq!(kind_of(".mkv"), MediaKind::Other);
        assert_eq!(kind_of("noext"), MediaKind::Other);
        assert!(is_raw("a.NEF"));
        assert!(!is_raw("a.jpg"));
    }

    #[test]
    fn natural() {
        let mut v = vec!["10.jpg", "2.jpg", "a1", "A02", "1.jpg", "b"];
        v.sort_by(|a, b| natural_cmp(a, b));
        assert_eq!(v, vec!["1.jpg", "2.jpg", "10.jpg", "a1", "A02", "b"]);
        assert_eq!(natural_cmp("a001", "a1"), Ordering::Equal.then(Ordering::Equal).then_with(|| "a001".cmp("a1")));
    }

    #[test]
    fn sort_folders_first() {
        let e = |n: &str, k, m| MediaEntry { name: n.into(), size: 1, modified: m, kind: k };
        let out = media_sort(
            vec![e("b.mp4", MediaKind::Video, 5), e("z", MediaKind::Folder, 1), e("a.mp4", MediaKind::Video, 9)],
            MediaSort::DateNew,
        );
        assert_eq!(out.iter().map(|x| x.name.as_str()).collect::<Vec<_>>(), vec!["z", "a.mp4", "b.mp4"]);
    }

    #[test]
    fn paths() {
        assert!(split_path("a/b/c").is_ok());
        assert!(split_path("a/../b").is_err());
        assert!(split_path("a/\u{0}").is_err());
        assert_eq!(split_path("/a//b/").unwrap(), vec!["a", "b"]);
        assert!(split_path(&"a/".repeat(40)).is_err());
    }

    fn tiny_jpeg(pad: usize) -> Vec<u8> {
        let mut v = vec![0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x04, 0x00, 0x00];
        v.extend_from_slice(&[0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00]);
        v.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00]);
        v.extend(std::iter::repeat_n(0x11u8, pad));
        v.extend_from_slice(&[0xFF, 0x00, 0xFF, 0xD9]);
        v
    }

    #[test]
    fn raw_preview_picks_largest() {
        let small = tiny_jpeg(9000);
        let big = tiny_jpeg(40000);
        let mut raw = b"II*\0junk".to_vec();
        raw.extend_from_slice(&small);
        raw.extend_from_slice(&[0u8; 100]);
        raw.extend_from_slice(&big);
        raw.extend_from_slice(&[7u8; 50]);
        assert_eq!(media_raw_preview(raw).unwrap(), big);
        assert!(media_raw_preview(vec![1, 2, 3, 4]).is_none());
        assert!(media_raw_preview(tiny_jpeg(10)).is_none());
    }

    #[test]
    fn jpeg_walker_rejects_truncated() {
        let mut j = tiny_jpeg(20000);
        j.truncate(j.len() - 10);
        assert_eq!(jpeg_end(&j, 0), None);
    }

    #[test]
    fn orientation() {
        let mut t = b"II*\0".to_vec();
        t.extend_from_slice(&8u32.to_le_bytes());
        t.extend_from_slice(&1u16.to_le_bytes());
        t.extend_from_slice(&0x0112u16.to_le_bytes());
        t.extend_from_slice(&3u16.to_le_bytes());
        t.extend_from_slice(&1u32.to_le_bytes());
        t.extend_from_slice(&6u16.to_le_bytes());
        t.extend_from_slice(&[0, 0]);
        assert_eq!(media_tiff_orientation(t), 6);
        assert_eq!(media_tiff_orientation(vec![0; 10]), 1);
    }

    struct Lcg(u64);
    impl Lcg {
        fn next(&mut self) -> u8 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            (self.0 >> 33) as u8
        }
    }

    #[test]
    fn hostile_inputs_never_panic() {
        let mut rng = Lcg(7);
        let base = {
            let mut v = b"II*\0".to_vec();
            v.extend_from_slice(&8u32.to_le_bytes());
            v.extend_from_slice(&tiny_jpeg(9000));
            v
        };
        for round in 0..3000 {
            let mut d: Vec<u8> = if round % 3 == 0 { (0..(rng.next() as usize * 40)).map(|_| rng.next()).collect() } else { base.clone() };
            if round % 3 != 0 {
                for _ in 0..(1 + round % 9) {
                    let i = rng.next() as usize * 37 % d.len();
                    d[i] = rng.next();
                }
                d.truncate(d.len() - (rng.next() as usize % 50).min(d.len() - 1));
            }
            let _ = media_raw_preview(d.clone());
            let _ = media_tiff_orientation(d.clone());
            let _ = media_decode_image(d, 256);
        }
    }

    #[test]
    fn oversized_declared_dimensions_are_refused_before_allocation() {
        let mut bmp = b"BM".to_vec();
        bmp.extend_from_slice(&54u32.to_le_bytes());
        bmp.extend_from_slice(&[0, 0, 0, 0]);
        bmp.extend_from_slice(&54u32.to_le_bytes());
        bmp.extend_from_slice(&40u32.to_le_bytes());
        bmp.extend_from_slice(&30_000i32.to_le_bytes());
        bmp.extend_from_slice(&30_000i32.to_le_bytes());
        bmp.extend_from_slice(&1u16.to_le_bytes());
        bmp.extend_from_slice(&24u16.to_le_bytes());
        bmp.extend_from_slice(&[0u8; 24]);
        let started = std::time::Instant::now();
        assert!(media_decode_image(bmp, 256).is_err());
        assert!(started.elapsed().as_secs() < 2);
    }

    #[test]
    fn decode_bmp_and_limits() {
        let mut img = image::RgbaImage::new(300, 200);
        for p in img.pixels_mut() {
            *p = image::Rgba([10, 20, 30, 255]);
        }
        let mut buf = Vec::new();
        image::DynamicImage::ImageRgba8(img).write_to(&mut std::io::Cursor::new(&mut buf), image::ImageFormat::Bmp).unwrap();
        let d = media_decode_image(buf.clone(), 100).unwrap();
        assert!(d.width <= 100 && d.height <= 100);
        assert_eq!(d.rgba.len(), (d.width * d.height * 4) as usize);
        assert!(media_decode_image(vec![1, 2, 3], 100).is_err());
        assert!(media_decode_image(Vec::new(), 100).is_err());
    }
}
