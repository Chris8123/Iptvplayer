use crate::lang::t;
use std::collections::VecDeque;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::Arc;
use std::time::{Duration, Instant};

use url::Url;

use crate::ha::{is_home_network, resolve_home};
use crate::CoreError;

pub const MAX_IMAGE_BYTES: usize = 2 * 1024 * 1024;
const MAX_HEADER_BYTES: usize = 16 * 1024;
const MAX_DIM: usize = 4096;
pub const MAX_INTRO_FRAMES: u32 = 12;
const MAX_INTRO_SCAN: usize = 300;
const MAX_INTRO_PIXELS: u64 = 1280 * 720;
const TOTAL_TIMEOUT: Duration = Duration::from_secs(10);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(3);

pub const MAX_IMAGE_URL: usize = 1000;

fn img_err(m: impl AsRef<str>) -> CoreError {
    CoreError::Network { message: format!("{}: {}", t("Bild", "Image"), m.as_ref()) }
}

pub fn check_image_url(raw: &str) -> Option<Url> {
    if raw.len() > MAX_IMAGE_URL {
        return None;
    }
    let url = Url::parse(raw.trim()).ok()?;
    let ok = matches!(url.scheme(), "http" | "https") && url.username().is_empty() && url.password().is_none() && url.host_str().is_some();
    ok.then_some(url)
}

#[uniffi::export]
pub fn ha_fetch_image(url: String, broker_host: String) -> Result<Vec<u8>, CoreError> {
    let url = check_image_url(&url).ok_or_else(|| img_err(t("nur http(s)-Adressen ohne Zugangsdaten", "only http(s) addresses without credentials")))?;
    let host = url.host_str().unwrap_or_default().trim_start_matches('[').trim_end_matches(']').to_string();
    let port = url.port_or_known_default().unwrap_or(80);
    let unknown = || img_err(t("Adresse liegt nicht im Heimnetz oder ist unbekannt", "address is not on the home network or is unknown"));
    let addrs = resolve_home(&host, port).map_err(|_| unknown())?;
    let broker = resolve_home(broker_host.trim_start_matches('[').trim_end_matches(']'), port).map_err(|_| unknown())?;
    if !addrs.iter().all(|a| broker.iter().any(|b| b.ip() == a.ip())) {
        return Err(img_err(t("nur Bilder vom Home-Assistant-/Broker-Rechner erlaubt", "only images from the Home Assistant/broker host are allowed")));
    }
    debug_assert!(addrs.iter().all(|a| is_home_network(a.ip())));
    fetch_from(&addrs, &url)
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HaFrame {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

#[uniffi::export]
pub fn ha_fetch_intro(url: String, broker_host: String, frames: u32) -> Result<Vec<HaFrame>, CoreError> {
    last_frames(&ha_fetch_image(url, broker_host)?, frames.clamp(1, MAX_INTRO_FRAMES) as usize)
}

fn last_frames(data: &[u8], keep: usize) -> Result<Vec<HaFrame>, CoreError> {
    use image::{codecs::gif::GifDecoder, AnimationDecoder, ImageDecoder};
    let bad = || img_err(t("Animation nicht lesbar", "animation not readable"));
    let mut decoder = GifDecoder::new(std::io::Cursor::new(data)).map_err(|_| bad())?;
    let (width, height) = decoder.dimensions();
    if width == 0 || height == 0 || u64::from(width) * u64::from(height) > MAX_INTRO_PIXELS {
        return Err(bad());
    }
    let mut limits = image::Limits::default();
    limits.max_alloc = Some(MAX_INTRO_PIXELS * 16);
    decoder.set_limits(limits).map_err(|_| bad())?;
    let mut out: VecDeque<HaFrame> = VecDeque::with_capacity(keep + 1);
    for frame in decoder.into_frames().take(MAX_INTRO_SCAN).map_while(Result::ok) {
        let img = frame.into_buffer();
        let frame = HaFrame { width: img.width(), height: img.height(), rgba: img.into_raw() };
        if out.back() == Some(&frame) {
            continue;
        }
        out.push_back(frame);
        if out.len() > keep {
            out.pop_front();
        }
    }
    if out.is_empty() {
        return Err(bad());
    }
    Ok(out.into())
}

pub(crate) fn fetch_from(addrs: &[SocketAddr], url: &Url) -> Result<Vec<u8>, CoreError> {
    let deadline = Instant::now() + TOTAL_TIMEOUT;
    let tcp = addrs
        .iter()
        .take(2)
        .find_map(|a| TcpStream::connect_timeout(a, CONNECT_TIMEOUT).ok())
        .ok_or_else(|| img_err(t("Server nicht erreichbar", "server unreachable")))?;
    tcp.set_read_timeout(Some(Duration::from_secs(2))).ok();
    tcp.set_write_timeout(Some(Duration::from_secs(5))).ok();
    let host = url.host_str().unwrap_or_default();
    let host_header = match url.port() {
        Some(p) => format!("{host}:{p}"),
        None => host.to_string(),
    };
    let path = &url[url::Position::BeforePath..url::Position::AfterQuery];
    let request = format!(
        "GET {path} HTTP/1.1\r\nHost: {host_header}\r\nUser-Agent: IPTV-Player\r\nAccept: image/*\r\nConnection: close\r\n\r\n"
    );
    let raw = if url.scheme() == "https" {
        let roots = rustls::RootCertStore { roots: webpki_roots::TLS_SERVER_ROOTS.to_vec() };
        let conf = rustls::ClientConfig::builder_with_provider(Arc::new(rustls::crypto::aws_lc_rs::default_provider()))
            .with_safe_default_protocol_versions()
            .map_err(|_| img_err(t("TLS nicht verfügbar", "TLS unavailable")))?
            .with_root_certificates(roots)
            .with_no_client_auth();
        let name = rustls::pki_types::ServerName::try_from(host.trim_start_matches('[').trim_end_matches(']').to_string())
            .map_err(|_| img_err(t("ungültiger Servername", "invalid server name")))?;
        let conn = rustls::ClientConnection::new(Arc::new(conf), name).map_err(|_| img_err(t("TLS konnte nicht starten", "TLS could not start")))?;
        exchange(rustls::StreamOwned::new(conn, tcp), &request, deadline)?
    } else {
        exchange(tcp, &request, deadline)?
    };
    let body = parse_response(&raw)?;
    if !acceptable(&body) {
        return Err(img_err(t("kein unterstütztes Bild (PNG, JPEG, GIF, WebP bis 4096 px)", "unsupported image (PNG, JPEG, GIF, WebP up to 4096 px)")));
    }
    Ok(body)
}

fn exchange(mut s: impl Read + Write, request: &str, deadline: Instant) -> Result<Vec<u8>, CoreError> {
    s.write_all(request.as_bytes()).map_err(|_| img_err(t("Senden fehlgeschlagen", "sending failed")))?;
    let limit = MAX_HEADER_BYTES + MAX_IMAGE_BYTES + 64 * 1024;
    let mut out = Vec::new();
    let mut buf = [0u8; 16 * 1024];
    loop {
        if Instant::now() > deadline {
            return Err(img_err(t("Zeitüberschreitung", "timed out")));
        }
        match s.read(&mut buf) {
            Ok(0) => return Ok(out),
            Ok(n) => {
                if out.len() + n > limit {
                    return Err(img_err(t("Datei zu groß (max. 2 MB)", "file too large (max. 2 MB)")));
                }
                out.extend_from_slice(&buf[..n]);
            }
            Err(e) if matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut | std::io::ErrorKind::Interrupted) => {}

            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(out),
            Err(_) => return Err(img_err(t("Verbindung abgebrochen", "connection aborted"))),
        }
    }
}

pub(crate) fn parse_response(raw: &[u8]) -> Result<Vec<u8>, CoreError> {
    let end = raw
        .windows(4)
        .take(MAX_HEADER_BYTES)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| img_err(t("ungültige Antwort", "invalid response")))?;
    let head = std::str::from_utf8(&raw[..end]).map_err(|_| img_err(t("ungültige Antwort", "invalid response")))?;
    let mut lines = head.split("\r\n");
    let status = lines.next().and_then(|l| l.split(' ').nth(1)).unwrap_or("");
    match status {
        "200" => {}
        s if s.starts_with('3') => return Err(img_err(t("Weiterleitungen sind gesperrt", "redirects are blocked"))),
        "401" | "403" => return Err(img_err(t("Zugriff verweigert (Token/Freigabe prüfen)", "access denied (check token/permissions)"))),
        _ => return Err(img_err(t("Server meldet Fehler", "server reports an error"))),
    }
    let header = |name: &str| {
        lines.clone().find_map(|l| {
            let (k, v) = l.split_once(':')?;
            k.trim().eq_ignore_ascii_case(name).then(|| v.trim().to_string())
        })
    };
    let body = &raw[end + 4..];
    if header("transfer-encoding").is_some_and(|v| v.to_ascii_lowercase().contains("chunked")) {
        return dechunk(body);
    }
    let body = match header("content-length") {
        Some(v) => {
            let n: usize = v.parse().map_err(|_| img_err(t("ungültige Antwort", "invalid response")))?;
            body.get(..n).ok_or_else(|| img_err(t("Antwort unvollständig", "incomplete response")))?
        }
        None => body,
    };
    if body.len() > MAX_IMAGE_BYTES {
        return Err(img_err(t("Datei zu groß (max. 2 MB)", "file too large (max. 2 MB)")));
    }
    Ok(body.to_vec())
}

fn dechunk(mut b: &[u8]) -> Result<Vec<u8>, CoreError> {
    let bad = || img_err(t("ungültige Antwort", "invalid response"));
    let mut out = Vec::new();
    loop {
        let eol = b.windows(2).take(32).position(|w| w == b"\r\n").ok_or_else(bad)?;
        let size_txt = std::str::from_utf8(&b[..eol]).map_err(|_| bad())?;
        let size = usize::from_str_radix(size_txt.split(';').next().unwrap_or("").trim(), 16).map_err(|_| bad())?;
        b = &b[eol + 2..];
        if size == 0 {
            return Ok(out);
        }
        if size > MAX_IMAGE_BYTES - out.len() {
            return Err(img_err(t("Datei zu groß (max. 2 MB)", "file too large (max. 2 MB)")));
        }
        out.extend_from_slice(b.get(..size).ok_or_else(bad)?);
        b = b.get(size + 2..).ok_or_else(bad)?;
    }
}

fn acceptable(data: &[u8]) -> bool {
    use imagesize::ImageType;
    let Ok(kind) = imagesize::image_type(data) else { return false };
    if !matches!(kind, ImageType::Png | ImageType::Jpeg | ImageType::Gif | ImageType::Webp) {
        return false;
    }
    imagesize::blob_size(data).is_ok_and(|s| s.width > 0 && s.height > 0 && s.width <= MAX_DIM && s.height <= MAX_DIM)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    const PNG: &[u8] = &[
        0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 0x49, 0x48, 0x44, 0x52, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0, 0x1F,
        0x15, 0xC4, 0x89, 0, 0, 0, 0x0A, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9C, 0x63, 0, 1, 0, 0, 5, 0, 1, 0x0D, 0x0A, 0x2D, 0xB4, 0, 0, 0, 0, 0x49,
        0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82,
    ];

    #[test]
    fn url_rules() {
        assert!(check_image_url("http://192.168.1.5:8123/api/camera_proxy/camera.tuer?token=abc").is_some());
        assert!(check_image_url("https://ha.local/x.jpg").is_some());
        assert!(check_image_url("file:///etc/passwd").is_none());
        assert!(check_image_url("ftp://192.168.1.5/x.png").is_none());
        assert!(check_image_url("http://user:pw@192.168.1.5/x.png").is_none());
        assert!(check_image_url(&format!("http://192.168.1.5/{}", "a".repeat(MAX_IMAGE_URL))).is_none());
    }

    #[test]
    fn public_hosts_blocked() {
        let e = ha_fetch_image("http://8.8.8.8/x.png".into(), "8.8.8.8".into()).unwrap_err();
        assert!(format!("{e:?}").contains("Heimnetz"));
        assert!(ha_fetch_image("http://127.0.0.1:1/x.png".into(), "127.0.0.1".into()).is_err());

        let e = ha_fetch_image("http://192.168.1.1/x.png".into(), "192.168.1.5".into()).unwrap_err();
        assert!(format!("{e:?}").contains("Broker"), "{e:?}");
    }

    #[test]
    fn responses() {
        let ok = [b"HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabcdef".as_slice()].concat();
        assert_eq!(parse_response(&ok).unwrap(), b"abc");
        let chunked = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2;x=y\r\nde\r\n0\r\n\r\n";
        assert_eq!(parse_response(chunked).unwrap(), b"abcde");
        assert!(parse_response(b"HTTP/1.1 302 Found\r\nLocation: http://8.8.8.8/\r\n\r\n").is_err());
        assert!(parse_response(b"HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\nabc").is_err());
        assert!(parse_response(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n").is_err());
        assert!(parse_response(b"garbage").is_err());

        assert!(parse_response(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nFFFFFFFF\r\nab").is_err());
    }

    #[test]
    fn image_check() {
        assert!(acceptable(PNG));
        assert!(!acceptable(b"<svg></svg>"));
    }

    fn gif(width: u32, height: u32, shades: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        {
            let mut enc = image::codecs::gif::GifEncoder::new(&mut out);
            for s in shades {
                enc.encode_frame(image::Frame::new(image::RgbaImage::from_pixel(width, height, image::Rgba([*s, *s, *s, 255])))).unwrap();
            }
        }
        out
    }

    #[test]
    fn intro_keeps_the_last_distinct_frames() {
        let shade = |f: &HaFrame| f.rgba[0];
        let all = gif(8, 4, &[0, 50, 100, 150, 200, 200]);
        let last = last_frames(&all, 3).unwrap();
        assert_eq!(last.iter().map(shade).collect::<Vec<_>>(), [100, 150, 200]);
        assert!(last.iter().all(|f| (f.width, f.height, f.rgba.len()) == (8, 4, 8 * 4 * 4)));
        assert_eq!(last_frames(&all, 12).unwrap().len(), 5);
        assert_eq!(last_frames(&gif(8, 4, &[7]), 3).unwrap().len(), 1);
    }

    #[test]
    fn hostile_intros_are_rejected() {
        let good = gif(8, 4, &[0, 50, 100]);
        for n in 0..good.len() {
            let _ = last_frames(&good[..n], 3);
            let mut broken = good.clone();
            broken[n] ^= 0xff;
            let _ = last_frames(&broken, 3);
        }
        assert!(last_frames(PNG, 3).is_err());
        assert!(last_frames(b"", 3).is_err());
        let mut huge = good;
        huge[6..10].copy_from_slice(&[0xff; 4]);
        assert!(last_frames(&huge, 3).is_err());
        assert!(ha_fetch_intro("http://192.168.1.1/x.gif".into(), "192.168.1.5".into(), 3).is_err());
    }

    #[test]
    fn loopback_server() {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = l.local_addr().unwrap();
        let t = std::thread::spawn(move || {
            let (mut s, _) = l.accept().unwrap();
            let mut req = [0u8; 1024];
            let n = s.read(&mut req).unwrap();
            let req = String::from_utf8_lossy(&req[..n]).to_string();
            let resp = [format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", PNG.len()).as_bytes(), PNG].concat();
            s.write_all(&resp).unwrap();
            req
        });
        let url = Url::parse(&format!("http://cam.local:{}/snap.png?token=t", addr.port())).unwrap();
        assert_eq!(fetch_from(&[addr], &url).unwrap(), PNG);
        let req = t.join().unwrap();
        assert!(req.starts_with("GET /snap.png?token=t HTTP/1.1\r\n"), "{req}");
        assert!(req.contains(&format!("Host: cam.local:{}\r\n", addr.port())));
    }
}
