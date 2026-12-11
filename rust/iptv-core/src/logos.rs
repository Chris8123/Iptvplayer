//! Laden und Zwischenspeichern von Senderlogos (`tvg-logo`).
//!
//! Logos stammen aus der Playlist und sind damit nicht vertrauenswürdig:
//! nur http/https, keine lokalen Ziele, max. 1 MB, nur PNG/JPEG/GIF/WebP mit
//! höchstens 2048×2048 Pixeln (Schutz vor Dekompressionsbomben beim Dekodieren).

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime};

use sha2::{Digest, Sha256};
use ureq::Agent;

use crate::net::{fetch_with, make_agent, FetchLimits};

const MAX_LOGO_BYTES: u64 = 1024 * 1024;
const MAX_DIM: usize = 2048;
const MAX_AGE: Duration = Duration::from_secs(7 * 24 * 3600);
/// Logos und Film-/Serienposter.
const CACHE_MAX_BYTES: u64 = 128 * 1024 * 1024;
const CACHE_TARGET_BYTES: u64 = 100 * 1024 * 1024;

#[derive(uniffi::Object)]
pub struct LogoCache {
    dir: PathBuf,
    agent: Agent,
    limits: FetchLimits,
    writes: AtomicU64,
}

/// Prüft Format und Abmessungen anhand des Headers, ohne zu dekodieren.
pub fn is_acceptable_image(data: &[u8]) -> bool {
    use imagesize::ImageType;
    let Ok(kind) = imagesize::image_type(data) else { return false };
    if !matches!(kind, ImageType::Png | ImageType::Jpeg | ImageType::Gif | ImageType::Webp) {
        return false;
    }
    match imagesize::blob_size(data) {
        Ok(s) => s.width > 0 && s.height > 0 && s.width <= MAX_DIM && s.height <= MAX_DIM,
        Err(_) => false,
    }
}

fn file_name(url: &str) -> String {
    let digest = Sha256::digest(url.as_bytes());
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

#[uniffi::export]
impl LogoCache {
    #[uniffi::constructor]
    pub fn new(dir: String) -> Self {
        let dir = PathBuf::from(dir);
        let _ = fs::create_dir_all(&dir);
        let limits = FetchLimits {
            max_bytes: MAX_LOGO_BYTES,
            max_redirects: 3,
            connect_timeout: Duration::from_secs(8),
            total_timeout: Duration::from_secs(15),
            block_local: true,
            user_agent: None,
        };
        let cache = Self { agent: make_agent(&limits), dir, limits, writes: AtomicU64::new(0) };
        cache.evict();
        cache
    }

    /// Liefert die Bilddaten (aus Cache oder Netz) oder `None`. Blockiert.
    pub fn load(&self, url: String) -> Option<Vec<u8>> {
        let path = self.dir.join(file_name(&url));
        let cached = fs::read(&path).ok().filter(|d| is_acceptable_image(d));
        let fresh = fs::metadata(&path)
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| SystemTime::now().duration_since(t).ok())
            .is_some_and(|age| age < MAX_AGE);
        if cached.is_some() && fresh {
            return cached;
        }
        match fetch_with(&self.agent, &url, &self.limits) {
            Ok(data) if is_acceptable_image(&data) => {
                self.store(&path, &data);
                Some(data)
            }
            _ => cached, // Bei Fehlern ggf. veraltete Kopie verwenden.
        }
    }
}

impl LogoCache {
    fn store(&self, path: &Path, data: &[u8]) {
        let n = self.writes.fetch_add(1, Ordering::Relaxed);
        let tmp = path.with_extension(format!("tmp{}-{n}", std::process::id()));
        if fs::write(&tmp, data).is_ok() && fs::rename(&tmp, path).is_err() {
            let _ = fs::remove_file(&tmp);
        }
        if n % 100 == 99 {
            self.evict();
        }
    }

    /// Hält den Cache unter `CACHE_MAX_BYTES` (älteste Dateien zuerst löschen).
    fn evict(&self) {
        let Ok(rd) = fs::read_dir(&self.dir) else { return };
        let mut files: Vec<(SystemTime, u64, PathBuf)> = rd
            .flatten()
            .filter_map(|e| {
                let m = e.metadata().ok()?;
                m.is_file().then(|| (m.modified().unwrap_or(SystemTime::UNIX_EPOCH), m.len(), e.path()))
            })
            .collect();
        let mut total: u64 = files.iter().map(|f| f.1).sum();
        if total <= CACHE_MAX_BYTES {
            return;
        }
        files.sort_by_key(|f| f.0);
        for (_, len, p) in files {
            if total <= CACHE_TARGET_BYTES {
                break;
            }
            if fs::remove_file(&p).is_ok() {
                total -= len;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn png(w: u32, h: u32) -> Vec<u8> {
        let mut v = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR".to_vec();
        v.extend(w.to_be_bytes());
        v.extend(h.to_be_bytes());
        v.extend([8, 6, 0, 0, 0, 0, 0, 0, 0]);
        v
    }

    #[test]
    fn image_checks() {
        assert!(is_acceptable_image(&png(256, 256)));
        assert!(!is_acceptable_image(&png(50_000, 50_000)), "Pixelbombe");
        assert!(!is_acceptable_image(&png(0, 10)));
        assert!(!is_acceptable_image(b"<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>"));
        assert!(!is_acceptable_image(b"<html>"));
        assert!(!is_acceptable_image(b""));
    }

    #[test]
    fn blocks_local_and_bad_schemes() {
        let dir = std::env::temp_dir().join(format!("iptv-logo-{}", std::process::id()));
        let c = LogoCache::new(dir.to_string_lossy().into_owned());
        for u in ["http://127.0.0.1:1/x.png", "http://169.254.169.254/latest/meta-data", "file:///etc/passwd", "content://x/y"] {
            assert!(c.load(u.into()).is_none(), "{u}");
        }
    }

    #[test]
    fn file_names_are_hex_only() {
        let n = file_name("../../etc/passwd");
        assert_eq!(n.len(), 64);
        assert!(n.chars().all(|c| c.is_ascii_hexdigit()));
    }
}
