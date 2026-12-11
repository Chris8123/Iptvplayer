//! Messwerte für große Listen (kein Funktionstest). Start:
//! `cargo test --release -p iptv-core --test bench -- --ignored --nocapture`

use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use iptv_core::net::FetchLimits;
use iptv_core::store::PlaylistStore;

const CHANNELS: usize = 300_000;
const EPG_CHANNELS: usize = 1_000;
const PROGRAMMES: usize = 100;

fn serve(body: Arc<Vec<u8>>) -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            let body = body.clone();
            thread::spawn(move || {
                let mut buf = [0u8; 8192];
                let _ = s.read(&mut buf);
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
