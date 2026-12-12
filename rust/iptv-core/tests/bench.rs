//! Messwerte für große Listen (kein Funktionstest). Start:
//! `cargo test --release -p iptv-core --test bench -- --ignored --nocapture`

use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use iptv_core::net::FetchLimits;
use iptv_core::store::PlaylistStore;
use iptv_core::vod::VodKind;

const CHANNELS: usize = 300_000;
const EPG_CHANNELS: usize = 1_000;
const PROGRAMMES: usize = 100;

fn serve(body: Arc<Vec<u8>>) -> u16 {
    serve_with(move |_| body.clone())
}

/// Antwort je nach Anfrage (erste Zeile, z. B. `GET /player_api.php?…`).
fn serve_with(f: impl Fn(&str) -> Arc<Vec<u8>> + Send + Sync + 'static) -> u16 {
    let f = Arc::new(f);
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            let f = f.clone();
            thread::spawn(move || {
                let mut buf = [0u8; 8192];
                let n = s.read(&mut buf).unwrap_or(0);
                let body = f(String::from_utf8_lossy(&buf[..n]).lines().next().unwrap_or(""));
                let head = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len());
                let _ = s.write_all(head.as_bytes());
                let _ = s.write_all(&body);
            });
        }
    });
    port
}

fn m3u() -> Arc<Vec<u8>> {
    static B: OnceLock<Arc<Vec<u8>>> = OnceLock::new();
    B.get_or_init(|| {
        let mut s = String::from("#EXTM3U\n");
        for i in 0..CHANNELS {
            let g = i / 1_000;
            s.push_str(&format!(
                "#EXTINF:-1 tvg-id=\"ch{i}.de\" tvg-name=\"DE: Sender {i}\" tvg-logo=\"http://logo.example/{i}.png\" group-title=\"DE| Gruppe {g}\",DE: Sender {i} HD\nhttp://panel.example:8080/live/max/geheim/{i}.ts\n"
            ));
        }
        Arc::new(s.into_bytes())
    })
    .clone()
}

fn xmltv(now: i64) -> Arc<Vec<u8>> {
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n");
    let base = now - 3600;
    for c in 0..EPG_CHANNELS {
        s.push_str(&format!("<channel id=\"ch{c}.de\"><display-name>Sender {c}</display-name></channel>\n"));
    }
    for c in 0..EPG_CHANNELS {
        for p in 0..PROGRAMMES {
            let start = base + p as i64 * 1800;
            let fmt = |t: i64| {
                // Einfaches UTC-Format JJJJMMTThhmmss über Tage seit 1970.
                let (d, r) = (t.div_euclid(86_400), t.rem_euclid(86_400));
                let (y, m, dd) = civil(d);
                format!("{y:04}{m:02}{dd:02}{:02}{:02}{:02} +0000", r / 3600, r % 3600 / 60, r % 60)
            };
            s.push_str(&format!(
                "<programme start=\"{}\" stop=\"{}\" channel=\"ch{c}.de\"><title>Sendung {p}</title><desc>Beschreibung der Sendung {p} auf Sender {c}, etwas länger damit es realistisch ist.</desc></programme>\n",
                fmt(start), fmt(start + 1800)
            ));
        }
    }
    s.push_str("</tv>\n");
    Arc::new(s.into_bytes())
}

/// Tage seit 1970-01-01 → (Jahr, Monat, Tag) (Algorithmus von H. Hinnant).
fn civil(z: i64) -> (i64, i64, i64) {
    let z = z + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (yoe + era * 400 + i64::from(m <= 2), m, d)
}

fn time<T>(label: &str, f: impl FnOnce() -> T) -> T {
    let t = Instant::now();
    let r = f();
    println!("{label:<40} {:>8.1} ms", t.elapsed().as_secs_f64() * 1000.0);
    r
}

#[test]
#[ignore]
fn bench_large_playlist_and_epg() {
    let dir = std::env::temp_dir().join(format!("iptv-bench-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("pl.db").to_string_lossy().to_string();
    let limits = FetchLimits { total_timeout: Duration::from_secs(120), ..FetchLimits::default() };
    let store = PlaylistStore::new(path).unwrap();

    let port = serve(m3u());
    let url = format!("http://127.0.0.1:{port}/get.php?username=max&password=geheim");
    let s = time("M3U-Import 300 000 Sender", || store.import_with(&url, &limits).unwrap());
    assert_eq!(s.live_channels as usize, CHANNELS);
    let groups = time("groups()", || store.groups().unwrap());
    let g = groups[150].name.clone();
    time("channels(Gruppe, 1000) ×100", || {
        for _ in 0..100 {
            store.channels(g.clone(), 0, 1000).unwrap();
        }
    });
    let all: Vec<Option<String>> = groups.iter().map(|g| g.name.clone()).collect();
    time("find_channel(alle 300 Gruppen, kein Treffer)", || store.find_channel("Gibt es nicht".into(), all).unwrap());

    let now = 1_765_400_000;
    let port = serve(xmltv(now));
    let wanted: std::collections::HashSet<String> = (0..EPG_CHANNELS).map(|c| format!("ch{c}.de")).collect();
    let e = time("EPG-Import 100 000 Sendungen", || {
        store.import_epg_from(&[(format!("http://127.0.0.1:{port}/epg.xml"), false)], &wanted, &limits, now).unwrap()
    });
    println!("  → {} Sendungen", e.programmes);
    let ids: Vec<String> = (0..500).map(|c| format!("ch{c}.de")).collect();
    time("now_next(500 Sender) ×20", || {
        for _ in 0..20 {
            store.now_next(ids.clone(), now).unwrap();
        }
    });
    time("programmes(1 Sender, 6 h) ×1000", || {
        for i in 0..1000 {
            store.programmes(format!("ch{}.de", i % EPG_CHANNELS), now, now + 6 * 3600).unwrap();
        }
    });
    drop(store);
    let _ = std::fs::remove_dir_all(dir);
}

const MOVIES: usize = 100_000;

/// Filme/Serien (Xtream) und Suche: alle Titel vs. eine Kategorie; M3U aus Datei vs. Download.
#[test]
#[ignore]
fn bench_vod_search_and_file_import() {
    let dir = std::env::temp_dir().join(format!("iptv-bench-vod-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("pl.db").to_string_lossy().to_string();
    let limits = FetchLimits { total_timeout: Duration::from_secs(120), ..FetchLimits::default() };
    let store = PlaylistStore::new(path).unwrap();
    let cats: Arc<Vec<u8>> = Arc::new(
        format!("[{}]", (0..200).map(|c| format!(r#"{{"category_id":"{c}","category_name":"Kategorie {c}"}}"#)).collect::<Vec<_>>().join(",")).into_bytes(),
    );
    let movies: Arc<Vec<u8>> = Arc::new(
        format!(
            "[{}]",
            (0..MOVIES)
                .map(|i| format!(r#"{{"name":"Film Nummer {i}","stream_id":{i},"category_id":"{}","container_extension":"mkv","added":"{}"}}"#, i % 200, 1_600_000_000 + i))
                .collect::<Vec<_>>()
                .join(",")
        )
        .into_bytes(),
    );
    let empty: Arc<Vec<u8>> = Arc::new(b"[]".to_vec());
    let port = serve_with(move |req| {
        if req.contains("get_vod_categories") { cats.clone() } else if req.contains("get_vod_streams") { movies.clone() } else { empty.clone() }
    });
    let url = format!("http://127.0.0.1:{port}/get.php?username=max&password=geheim");
    time("VOD-Import 100 000 Filme / 200 Kategorien", || store.import_vod_with(&url, &limits).unwrap());
    let n = time("vod_search alle Kategorien ×50", || {
        (0..50).map(|i| store.vod_search(VodKind::Movie, format!("nummer {}", 4_000 + i), None, vec![], 300).unwrap().len()).sum::<usize>()
    });
    let m = time("vod_search eine Kategorie ×50", || {
        (0..50).map(|i| store.vod_search(VodKind::Movie, format!("nummer {}", 4_000 + i), Some(format!("Kategorie {}", (4_000 + i) % 200)), vec![], 300).unwrap().len()).sum::<usize>()
    });
    println!("  → Treffer {n} (alle) / {m} (Kategorie)");

    // Gleiche 300 000-Sender-Liste einmal aus einer Datei (Speicher/USB) importieren.
    let file = dir.join("liste.m3u");
    std::fs::write(&file, m3u().as_slice()).unwrap();
    let fd = { use std::os::fd::IntoRawFd; std::fs::File::open(&file).unwrap().into_raw_fd() };
    let s = time("M3U-Import 300 000 Sender aus Datei", || store.import_playlist_fd(fd).unwrap());
    assert_eq!(s.live_channels as usize, CHANNELS);
    drop(store);
    let _ = std::fs::remove_dir_all(dir);
}
