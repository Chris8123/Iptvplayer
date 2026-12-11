//! Netzwerk-Angriffsszenarien gegen einen lokalen Testserver.

use std::io::{Read, Write};
use std::net::TcpListener;
use std::thread;
use std::time::{Duration, Instant};

use iptv_core::m3u::Limits;
use iptv_core::net::{fetch, load_playlist_with, make_agent, FetchLimits};
use iptv_core::CoreError;

/// Startet einen Server, der pro Verbindung `handler(pfad)` → Rohantwort liefert.
fn server(handler: fn(&str, u16) -> Vec<u8>) -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            thread::spawn(move || {
                let mut buf = [0u8; 4096];
                let n = s.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let path = req.split_whitespace().nth(1).unwrap_or("/").to_string();
                let _ = s.write_all(&handler(&path, port));
            });
        }
    });
    port
}

fn ok(body: &[u8]) -> Vec<u8> {
    let mut r = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len()).into_bytes();
    r.extend_from_slice(body);
    r
}

fn redirect(loc: &str) -> Vec<u8> {
    format!("HTTP/1.1 302 Found\r\nLocation: {loc}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").into_bytes()
}

const PL: &[u8] = b"#EXTM3U\n#EXTINF:-1,A\nhttp://a.example/1\n";

fn small() -> FetchLimits {
    FetchLimits { max_bytes: 10_000, total_timeout: Duration::from_secs(3), ..FetchLimits::default() }
}

#[test]
fn follows_safe_redirect() {
    let port = server(|p, port| match p {
        "/start" => redirect(&format!("http://127.0.0.1:{port}/ziel")),
        "/ziel" => ok(PL),
        _ => b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".to_vec(),
    });
    let body = fetch(&format!("http://127.0.0.1:{port}/start"), &small()).unwrap();
    assert_eq!(body, PL);
}

#[test]
fn blocks_redirect_to_file_scheme() {
    let port = server(|_, _| redirect("file:///etc/passwd"));
    let r = fetch(&format!("http://127.0.0.1:{port}/"), &small());
    assert_eq!(r, Err(CoreError::InsecureRedirect));
}

#[test]
fn stops_redirect_loop() {
    let port = server(|_, port| redirect(&format!("http://127.0.0.1:{port}/loop")));
    let r = fetch(&format!("http://127.0.0.1:{port}/"), &small());
    assert_eq!(r, Err(CoreError::TooManyRedirects));
}

#[test]
fn rejects_declared_oversize() {
    let port = server(|_, _| b"HTTP/1.1 200 OK\r\nContent-Length: 999999999\r\n\r\n".to_vec());
    assert_eq!(fetch(&format!("http://127.0.0.1:{port}/"), &small()), Err(CoreError::TooLarge { limit_mb: 1 }));
}

#[test]
fn rejects_undeclared_oversize() {
    // Chunked/ohne Länge, aber mehr Daten als erlaubt.
    let port = server(|_, _| {
        let mut r = b"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".to_vec();
        r.extend(std::iter::repeat_n(b'x', 50_000));
        r
    });
    assert_eq!(fetch(&format!("http://127.0.0.1:{port}/"), &small()), Err(CoreError::TooLarge { limit_mb: 1 }));
}

#[test]
fn rejects_gzip_bomb() {
    use flate2::{write::GzEncoder, Compression};
    let port = server(|_, _| {
        let mut enc = GzEncoder::new(Vec::new(), Compression::best());
        enc.write_all(&vec![b'#'; 5_000_000]).unwrap();
        let gz = enc.finish().unwrap(); // ~5 KB komprimiert → 5 MB entpackt
        let mut r = format!(
            "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            gz.len()
        )
        .into_bytes();
        r.extend(gz);
        r
    });
    assert_eq!(fetch(&format!("http://127.0.0.1:{port}/"), &small()), Err(CoreError::TooLarge { limit_mb: 1 }));
}

#[test]
fn slow_server_times_out() {
    let port = server(|_, _| {
        thread::sleep(Duration::from_secs(10));
        ok(PL)
    });
    let t = Instant::now();
    let r = fetch(&format!("http://127.0.0.1:{port}/"), &small());
    assert!(matches!(r, Err(CoreError::Network { .. })), "{r:?}");
    assert!(t.elapsed() < Duration::from_secs(6));
}

#[test]
fn http_error_status_and_no_credential_leak() {
    let port = server(|_, _| b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".to_vec());
    let r = fetch(&format!("http://127.0.0.1:{port}/get.php?username=u&password=geheim"), &small());
    assert_eq!(r, Err(CoreError::Http { status: 401 }));

    // Verbindungsfehler: Meldung darf das Passwort nicht enthalten.
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let dead = l.local_addr().unwrap().port();
    drop(l);
    let r = fetch(&format!("http://user:pw123@127.0.0.1:{dead}/get.php?username=u&password=geheim"), &small());
    let msg = r.unwrap_err().to_string();
    assert!(!msg.contains("geheim") && !msg.contains("pw123"), "{msg}");
}

#[test]
fn rejects_non_http_input_urls() {
    for u in ["file:///sdcard/x.m3u", "content://x/y", "ftp://a/b", "javascript:1", ""] {
        assert_eq!(fetch(u, &small()), Err(CoreError::InvalidUrl), "{u}");
    }
}

#[test]
fn tls_plain_server_on_https_fails() {
    let port = server(|_, _| ok(PL));
    let r = fetch(&format!("https://127.0.0.1:{port}/"), &small());
    assert!(matches!(r, Err(CoreError::Network { .. })), "{r:?}");
}

#[test]
#[allow(deprecated)] // ring-Provider nur für den Testserver
fn tls_self_signed_cert_is_rejected() {
    use std::sync::Arc;
    let _ = rustls::crypto::ring::default_provider().install_default();
    let ck = rcgen::generate_simple_self_signed(vec!["localhost".into()]).unwrap();
    let cert = ck.cert.der().clone();
    let key = rustls::pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
    let cfg = Arc::new(
        rustls::ServerConfig::builder().with_no_client_auth().with_single_cert(vec![cert], key).unwrap(),
    );
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming().flatten() {
            let cfg = cfg.clone();
            thread::spawn(move || {
                let mut s = s;
                let mut conn = rustls::ServerConnection::new(cfg).unwrap();
                let mut tls = rustls::Stream::new(&mut conn, &mut s);
                let mut buf = [0u8; 1024];
                if tls.read(&mut buf).is_ok() {
                    let _ = tls.write_all(&ok(PL));
                }
            });
        }
    });
    let r = fetch(&format!("https://localhost:{port}/"), &small());
    match r {
        Err(CoreError::Network { message }) => assert!(message.contains("TLS"), "{message}"),
        other => panic!("selbstsigniertes Zertifikat wurde akzeptiert: {other:?}"),
    }
}

fn chunked_lines(n: usize) -> Vec<u8> {
    let mut r = b"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n#EXTM3U\n".to_vec();
    for i in 0..n {
        r.extend_from_slice(format!("#EXTINF:-1 group-title=\"G{}\",Kanal {i}\nhttp://a.example/live/{i}.ts\n", i % 50).as_bytes());
    }
    r
}

fn load(port: u16, fl: &FetchLimits, pl: &Limits) -> Result<iptv_core::Playlist, CoreError> {
    load_playlist_with(&make_agent(fl), &format!("http://127.0.0.1:{port}/"), fl, pl)
}

#[test]
fn streams_playlist_without_length() {
    let port = server(|_, _| chunked_lines(20_000));
    let fl = FetchLimits { max_bytes: 10 * 1024 * 1024, ..small() };
    let pl = load(port, &fl, &Limits::default()).unwrap();
    assert_eq!(pl.channels.len(), 20_000);
    assert_eq!(pl.groups.len(), 50);
    assert!(!pl.truncated);
}

#[test]
fn streaming_respects_byte_limit_with_concrete_message() {
    let port = server(|_, _| chunked_lines(20_000)); // ca. 1,3 MB > 10 000 Bytes
    let r = load(port, &small(), &Limits::default());
    assert_eq!(r, Err(CoreError::TooLarge { limit_mb: 1 }));
    assert_eq!(r.unwrap_err().to_string(), "Playlist ist zu groß (Grenze: 1 MB)");
}

#[test]
fn stops_reading_at_channel_limit() {
    // Body größer als das Byte-Limit: Abbruch nach max_channels, bevor das Limit greift.
    let port = server(|_, _| chunked_lines(100_000));
    let fl = FetchLimits { max_bytes: 1024 * 1024, ..small() };
    let pl = load(port, &fl, &Limits { max_channels: 100, ..Limits::default() }).unwrap();
    assert_eq!(pl.channels.len(), 100);
    assert!(pl.truncated);
}

#[test]
fn streaming_rejects_html() {
    let port = server(|_, _| ok(b"<html>403</html>"));
    assert_eq!(load(port, &small(), &Limits::default()), Err(CoreError::NotAPlaylist));
}
