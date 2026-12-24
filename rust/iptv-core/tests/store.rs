use std::io::{Read, Write};
use std::net::TcpListener;
use std::thread;
use std::time::Duration;

use iptv_core::net::FetchLimits;
use iptv_core::store::{GlobalAudioDelay, PlaylistStore};
use iptv_core::xtream::resolve_stream_url;
use iptv_core::CoreError;

fn server(handler: fn(&str) -> Vec<u8>) -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            thread::spawn(move || {
                let mut buf = [0u8; 8192];
                let n = s.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let path = req.split_whitespace().nth(1).unwrap_or("/").to_string();
                let _ = s.write_all(&handler(&path));
            });
        }
    });
    port
}

fn ok(body: &str) -> Vec<u8> {
    format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).into_bytes()
}
fn not_found() -> Vec<u8> {
    b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec()
}

fn limits() -> FetchLimits {
    FetchLimits { total_timeout: Duration::from_secs(5), ..FetchLimits::default() }
}

fn tmp_db() -> (tempdir::Dir, String) {
    let d = tempdir::Dir::new();
    let p = d.0.join("pl.db").to_string_lossy().to_string();
    (d, p)
}

mod tempdir {
    pub struct Dir(pub std::path::PathBuf);
    impl Dir {
        pub fn new() -> Self {
            use std::sync::atomic::{AtomicU32, Ordering};
            static N: AtomicU32 = AtomicU32::new(0);
            let p = std::env::temp_dir().join(format!("iptv-store-{}-{}", std::process::id(), N.fetch_add(1, Ordering::SeqCst)));
            std::fs::create_dir_all(&p).unwrap();
            Dir(p)
        }
    }
    impl Drop for Dir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
}

const M3U_MIXED: &str = "#EXTM3U\n\
#EXTINF:-1 group-title=\"Sport\",Sport 1\nhttp://h.example/live/chris/geheim/1.ts\n\
#EXTINF:-1 group-title=\"Filme\",Film A\nhttp://h.example/movie/chris/geheim/2.mkv\n\
#EXTINF:-1 group-title=\"Serien\",Serie S01E01\nhttp://h.example/series/chris/geheim/3.mp4\n\
#EXTINF:-1 group-title=\"'); DROP TABLE channel;--\",News\nhttp://h.example/chris/geheim/4\n";

#[test]
fn m3u_import_skips_vod_and_masks_credentials() {
    let port = server(|p| if p.starts_with("/get.php") { ok(M3U_MIXED) } else { not_found() });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path.clone()).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim&type=m3u_plus");
    let s = store.import_with(&url, &limits()).unwrap();
    assert!(!s.via_xtream_api, "player_api.php gibt 404 → M3U-Rückfall");
    assert_eq!((s.live_channels, s.vod_entries, s.groups), (2, 2, 2));
    let groups = store.groups().unwrap();
    assert_eq!(groups[0].name.as_deref(), Some("Sport"));
    assert_eq!(groups[1].name.as_deref(), Some("'); DROP TABLE channel;--"));
    let ch = store.channels(Some("Sport".into()), 0, 100).unwrap();
    assert_eq!(ch[0].url, "http://h.example/live/{U}/{P}/1.ts");
    assert_eq!(resolve_stream_url(ch[0].url.clone(), url.clone()), "http://h.example/live/chris/geheim/1.ts");
    assert_eq!(store.channels(Some("'); DROP TABLE channel;--".into()), 0, 100).unwrap().len(), 1);
    drop(store);

    let mut all = Vec::new();
    for suffix in ["", "-wal"] {
        if let Ok(b) = std::fs::read(format!("{path}{suffix}")) {
            all.extend(b);
        }
    }
    assert!(!all.windows(6).any(|w| w == b"geheim"), "Passwort im Klartext in der DB");

    let store = PlaylistStore::new(path).unwrap();
    assert_eq!(store.summary().unwrap().unwrap().live_channels, 2);
}

#[test]
fn xtream_api_loads_live_only_in_panel_order() {
    let port = server(|p| {
        if p.contains("action=get_live_categories") {
            ok(r#"[{"category_id":"2","category_name":"Nachrichten"},{"category_id":"1","category_name":"Sport"}]"#)
        } else if p.contains("action=get_live_streams") {
            ok(r#"[{"name":"Sport 1","stream_id":10,"category_id":"1"},{"name":"N24","stream_id":"11","category_id":"2","stream_icon":"http://l.example/n.png"},{"name":"X","stream_id":"../1","category_id":"2"}]"#)
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let s = store
        .import_with(&format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=m3u8"), &limits())
        .unwrap();
    assert!(s.via_xtream_api);
    assert_eq!((s.live_channels, s.groups, s.skipped_entries), (2, 2, 1));
    let g: Vec<_> = store.groups().unwrap().into_iter().map(|g| g.name.unwrap()).collect();
    assert_eq!(g, ["Nachrichten", "Sport"]);
    let ch = store.channels(Some("Nachrichten".into()), 0, 10).unwrap();
    assert_eq!(ch[0].url, format!("http://127.0.0.1:{port}/live/{{U}}/{{P}}/11.m3u8"));
    assert_eq!(ch[0].logo.as_deref(), Some("http://l.example/n.png"));
}

#[test]
fn failed_import_keeps_old_data() {
    let port = server(|p| match p {
        "/gut.m3u" => ok("#EXTM3U\n#EXTINF:-1,A\nhttp://a.example/1\n"),
        "/html" => ok("<html>Fehler</html>"),
        _ => not_found(),
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/gut.m3u"), &limits()).unwrap();
    assert_eq!(store.import_with(&format!("http://127.0.0.1:{port}/html"), &limits()), Err(CoreError::NotAPlaylist));
    assert!(matches!(store.import_with(&format!("http://127.0.0.1:{port}/weg"), &limits()), Err(CoreError::Http { status: 404 })));
    assert_eq!(store.channels(None, 0, 10).unwrap().len(), 1);
    assert_eq!(store.summary().unwrap().unwrap().live_channels, 1);
}

#[test]
fn corrupt_database_is_recreated() {
    let (_d, path) = tmp_db();
    std::fs::write(&path, b"das ist keine sqlite-datei, sondern muell".repeat(200)).unwrap();
    let store = PlaylistStore::new(path).unwrap();
    assert_eq!(store.summary().unwrap(), None);
    assert!(store.groups().unwrap().is_empty());
}

#[test]
fn paging_and_page_cap() {
    let port = server(|_| {
        let mut s = String::from("#EXTM3U\n");
        for i in 0..1000 {
            s.push_str(&format!("#EXTINF:-1 group-title=\"G\",K{i}\nhttp://a.example/{i}\n"));
        }
        ok(&s)
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/x.m3u"), &limits()).unwrap();
    let p = store.channels(Some("G".into()), 990, 100).unwrap();
    assert_eq!(p.len(), 10);
    assert_eq!(p[0].name, "K990");
    assert_eq!(store.channels(Some("G".into()), 0, u32::MAX).unwrap().len(), 1000);
}

#[test]
fn oversized_api_answer_falls_back_to_m3u() {
    let port = server(|p| {
        if p.contains("get_live_categories") {
            ok("[]")
        } else if p.contains("get_live_streams") {
            b"HTTP/1.1 200 OK\r\nContent-Length: 209715200\r\nConnection: close\r\n\r\n[".to_vec()
        } else if p.starts_with("/get.php") {
            ok("#EXTM3U\n#EXTINF:-1,A\nhttp://h.example/live/u/p/1.ts\n")
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let s = store.import_with(&format!("http://127.0.0.1:{port}/get.php?username=u&password=p"), &limits()).unwrap();
    assert!(!s.via_xtream_api);
    assert_eq!(s.live_channels, 1);
}

#[test]
fn deeply_nested_json_is_rejected_without_crash() {
    let port = server(|p| {
        if p.contains("get_live_categories") {
            ok(&"[".repeat(100_000))
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();

    let r = store.import_with(&format!("http://127.0.0.1:{port}/get.php?username=u&password=p"), &limits());
    assert_eq!(r, Err(CoreError::Http { status: 404 }));
}

const M3U_PLANTED: &str = "#EXTM3U\n\
#EXTINF:-1 group-title=\"A\",Echt\nhttp://h.example/live/chris/geheim/1.ts\n\
#EXTINF:-1 group-title=\"A\",Falle\nhttp://evil.example/live/{U}/{P}/2.ts\n";

#[test]
fn planted_placeholder_is_rejected() {
    let port = server(|p| if p.starts_with("/get.php") { ok(M3U_PLANTED) } else { not_found() });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim");
    let s = store.import_with(&url, &limits()).unwrap();
    assert_eq!((s.live_channels, s.skipped_entries), (1, 1));
    let ch = store.channels(Some("A".into()), 0, 10).unwrap();
    assert_eq!(ch.len(), 1);
    let src = iptv_core::player::prepare_stream(ch[0].url.clone(), url, None, None).unwrap();
    assert_eq!(src.url, "http://h.example/live/chris/geheim/1.ts");
}

#[test]
fn channel_prefs_favorites_and_settings() {
    use iptv_core::store::{ChannelPrefs, LastPlayed, PlayerSettings};
    let port = server(|p| if p.starts_with("/get.php") { ok(M3U_MIXED) } else { not_found() });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path.clone()).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim");
    store.import_with(&url, &limits()).unwrap();
    let sport = store.channels(Some("Sport".into()), 0, 10).unwrap()[0].url.clone();
    let news = store.channels(Some("'); DROP TABLE channel;--".into()), 0, 10).unwrap()[0].url.clone();

    assert_eq!(store.channel_prefs(sport.clone()).unwrap(), ChannelPrefs::default());

    store
        .set_channel_prefs(
            news.clone(),
            ChannelPrefs { favorite: true, audio_delay_ms: 99_999, audio_lang: Some("de\u{202E}u".into()), subtitle_lang: Some("x".repeat(500)) },
        )
        .unwrap();
    let p = store.channel_prefs(news.clone()).unwrap();
    assert_eq!(p.audio_delay_ms, 5000);
    assert_eq!(p.audio_lang.as_deref(), Some("deu"));
    assert_eq!(p.subtitle_lang.unwrap().len(), 64);
    std::thread::sleep(Duration::from_millis(1100));
    store.set_channel_prefs(sport.clone(), ChannelPrefs { favorite: true, audio_delay_ms: -120, ..Default::default() }).unwrap();

    store.set_channel_prefs(news.clone(), ChannelPrefs { favorite: true, audio_delay_ms: 40, ..Default::default() }).unwrap();
    let favs: Vec<String> = store.favorites().unwrap().into_iter().map(|c| c.name).collect();
    assert_eq!(favs, ["News", "Sport 1"]);

    store.reorder_favorites(vec![sport.clone(), "x' OR 1=1 --".into(), news.clone()]).unwrap();
    let favs: Vec<String> = store.favorites().unwrap().into_iter().map(|c| c.name).collect();
    assert_eq!(favs, ["Sport 1", "News"]);

    assert_eq!(store.remove_favorites(vec![sport.clone(), news.clone(), "nix".into()]).unwrap(), 2);
    assert!(store.favorites().unwrap().is_empty());
    assert_eq!(store.channel_prefs(sport.clone()).unwrap().audio_delay_ms, -120);
    store.set_channel_prefs(news.clone(), ChannelPrefs { favorite: true, audio_delay_ms: 40, ..Default::default() }).unwrap();
    store.set_channel_prefs(sport.clone(), ChannelPrefs { favorite: true, audio_delay_ms: -120, ..Default::default() }).unwrap();

    store.import_with(&url, &limits()).unwrap();
    assert_eq!(store.channel_prefs(sport.clone()).unwrap().audio_delay_ms, -120);
    assert_eq!(store.favorites().unwrap().len(), 2);

    store.set_channel_prefs(sport.clone(), ChannelPrefs::default()).unwrap();
    assert_eq!(store.favorites().unwrap().len(), 1);

    assert_eq!(store.player_settings().unwrap(), PlayerSettings::default());
    let s = PlayerSettings { prefer_software_decoder: true, buffer_profile: 200, aspect_mode: 2, reverse_zapping: true, resume_last_channel: true, match_frame_rate: false };
    store.set_player_settings(s).unwrap();
    assert_eq!(store.player_settings().unwrap().buffer_profile, 2, "Profil wird begrenzt");
    for mode in 0..=4u8 {
        store.set_player_settings(PlayerSettings { aspect_mode: mode, ..PlayerSettings::default() }).unwrap();
        assert_eq!(store.player_settings().unwrap().aspect_mode, mode, "Bildformat {mode} bleibt gespeichert");
    }
    store.set_player_settings(PlayerSettings { aspect_mode: 99, ..PlayerSettings::default() }).unwrap();
    assert_eq!(store.player_settings().unwrap().aspect_mode, 4, "Bildformat wird begrenzt");
    store.set_player_settings(PlayerSettings { prefer_software_decoder: true, buffer_profile: 2, aspect_mode: 2, reverse_zapping: true, resume_last_channel: true, match_frame_rate: false }).unwrap();

    assert_eq!(store.last_played().unwrap(), None);
    let last = LastPlayed { url: news.clone(), group: None, from_favorites: true };
    store.set_last_played(last.clone()).unwrap();
    assert!(store.set_last_played(LastPlayed { url: String::new(), group: None, from_favorites: false }).is_err());
    store.set_global_audio_delay(GlobalAudioDelay { enabled: false, ms: -60 }).unwrap();
    drop(store);
    let store = PlaylistStore::new(path).unwrap();
    assert_eq!(store.last_played().unwrap(), Some(last));
    assert!(store.player_settings().unwrap().reverse_zapping);
    assert_eq!(store.global_audio_delay().unwrap().ms, -60, "bleibt nach Neustart erhalten");

    store.set_global_audio_delay(GlobalAudioDelay { enabled: true, ms: 99_999 }).unwrap();
    assert_eq!(store.global_audio_delay().unwrap(), GlobalAudioDelay { enabled: true, ms: 5000 });
    assert!(store.global_audio_delay().unwrap().enabled);
}

const M3U_EPG: &str = "#EXTM3U url-tvg=\"http://127.0.0.1:1/epg.xml\"\n\
#EXTINF:-1 tvg-id=\"Erste.de\" group-title=\"DE\",Das Erste\nhttp://h.example/1.ts\n\
#EXTINF:-1 tvg-id=\"bbc.uk\" group-title=\"UK\",BBC\nhttp://h.example/2.ts\n";

fn epg_xml() -> String {
    let fmt = |t: i64| {
        let d = t.div_euclid(86_400);
        let s = t.rem_euclid(86_400);

        let z = d + 719_468;
        let era = z.div_euclid(146_097);
        let doe = z - era * 146_097;
        let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        let mp = (5 * doy + 2) / 153;
        let day = doy - (153 * mp + 2) / 5 + 1;
        let m = if mp < 10 { mp + 3 } else { mp - 9 };
        let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
        format!("{y:04}{m:02}{day:02}{:02}{:02}{:02} +0000", s / 3600, s % 3600 / 60, s % 60)
    };
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64;
    let p = |ch: &str, a: i64, b: i64, t: &str| {
        format!("<programme start=\"{}\" stop=\"{}\" channel=\"{ch}\"><title>{t}</title></programme>", fmt(now + a), fmt(now + b))
    };
    format!(
        "<tv>{}{}{}{}{}</tv>",
        p("erste.de", -600, 600, "Jetzt"),
        p("ERSTE.DE", 600, 1800, "Danach"),
        p("erste.de", -86_400, -80_000, "Uralt"),
        p("erste.de", 30 * 86_400, 30 * 86_400 + 60, "Zu weit"),
        p("bbc.uk", -60, 60, "BBC News"),
    )
}

#[test]
fn epg_import_now_next_and_filters() {
    let port = server(|p| {
        if p.starts_with("/list.m3u") {
            ok(M3U_EPG)
        } else if p.starts_with("/epg.xml") {
            ok(&epg_xml())
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/list.m3u"), &limits()).unwrap();
    let epg = format!("http://127.0.0.1:{port}/epg.xml");
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64;

    assert!(matches!(store.import_epg_from(&[(epg.clone(), true)], &["erste.de".into()].into(), &limits(), now), Err(CoreError::BlockedHost)));

    let wanted: std::collections::HashSet<String> = ["erste.de".to_string()].into();
    let s = store.import_epg_from(&[(epg.clone(), false)], &wanted, &limits(), now).unwrap();
    assert_eq!((s.programmes, s.channels), (2, 1), "alt/zu weit/BBC aussortiert");
    let nn = store.now_next(vec!["Erste.de".into(), "bbc.uk".into(), "fehlt".into()], now).unwrap();
    assert_eq!(nn[0].current.as_ref().unwrap().title, "Jetzt");
    assert_eq!(nn[0].next.as_ref().unwrap().title, "Danach");
    assert_eq!(nn[0].tvg_id, "Erste.de");
    assert!(nn[1].current.is_none() && nn[2].next.is_none());
    assert_eq!(store.programmes("erste.de".into(), now, now + 3600).unwrap().len(), 2);
    assert_eq!(store.epg_summary().unwrap().unwrap().programmes, 2);

    let bad = format!("http://127.0.0.1:{port}/nix.xml");
    assert!(store.import_epg_from(&[(bad, false)], &wanted, &limits(), now).is_err());
    assert_eq!(store.now_next(vec!["erste.de".into()], now).unwrap()[0].current.as_ref().unwrap().title, "Jetzt");
}

#[test]
fn epg_write_lock_does_not_block_main_db() {
    let (_d, path) = tmp_db();
    std::fs::write(format!("{path}.epg"), b"kaputt".repeat(500)).unwrap();
    let store = PlaylistStore::new(path.clone()).unwrap();
    assert_eq!(store.epg_summary().unwrap(), None, "defekte EPG-Datei neu angelegt");
    let lock = rusqlite::Connection::open(format!("{path}.epg")).unwrap();
    lock.execute_batch("BEGIN IMMEDIATE; DELETE FROM epg;").unwrap();
    let t = std::time::Instant::now();
    store
        .set_channel_prefs("http://a.example/1.ts".into(), iptv_core::store::ChannelPrefs { favorite: true, ..Default::default() })
        .unwrap();
    assert!(t.elapsed() < Duration::from_secs(1));

    assert!(store.now_next(vec!["x".into()], 0).is_ok());
    lock.execute_batch("ROLLBACK").unwrap();
}

#[test]
#[ignore]
fn epg_perf() {
    use std::io::Write;
    let (d, path) = tmp_db();
    let xml_path = d.0.join("big.xml");
    let mut f = std::io::BufWriter::new(std::fs::File::create(&xml_path).unwrap());
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64;
    writeln!(f, "<tv>").unwrap();
    for ch in 0..3000 {
        for i in 0..100 {
            writeln!(f, "<programme start=\"2026121{}{:02}{:02}00 +0000\" stop=\"2026121{}{:02}{:02}59 +0000\" channel=\"ch{ch}.de\"><title>Sendung {i} mit etwas Text</title><desc>Beschreibung der Sendung {i} auf Kanal {ch}, ein paar Sätze lang, damit es realistisch wird.</desc></programme>",
                i / 24 % 10, i % 24, (ch % 6) * 10, i / 24 % 10, i % 24, (ch % 6) * 10 + 9).unwrap();
        }
    }
    writeln!(f, "</tv>").unwrap();
    drop(f);
    let size = std::fs::metadata(&xml_path).unwrap().len();
    let store = PlaylistStore::new(path).unwrap();
    let wanted: std::collections::HashSet<String> = (0..3000).filter(|c| c % 3 == 0).map(|c| format!("ch{c}.de")).collect();
    let body = std::fs::read(&xml_path).unwrap();
    static BODY: std::sync::OnceLock<Vec<u8>> = std::sync::OnceLock::new();
    BODY.set(body).ok();
    let port = server(|_| {
        let b = BODY.get().unwrap();
        let mut r = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", b.len()).into_bytes();
        r.extend_from_slice(b);
        r
    });
    let t = std::time::Instant::now();
    let _ = now;
    let s = store.import_epg_from(&[(format!("http://127.0.0.1:{port}/e.xml"), false)], &wanted, &limits(), parse_now()).unwrap();
    eprintln!("EPG {} MB: {} Sendungen in {:?}", size / 1_000_000, s.programmes, t.elapsed());
    assert!(s.programmes > 20_000);
}

fn parse_now() -> i64 {
    iptv_core::epg::parse_time("20261213000000 +0000").unwrap()
}

fn unix_now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64
}

fn status(code: u16) -> Vec<u8> {
    format!("HTTP/1.1 {code} X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").into_bytes()
}

fn xtream_panel(p: &str) -> Vec<u8> {
    use base64::Engine;
    let b64 = |s: &str| base64::engine::general_purpose::STANDARD.encode(s);
    let now = unix_now();
    if p.contains("action=get_live_categories") {
        ok(r#"[{"category_id":"1","category_name":"DE"},{"category_id":"2","category_name":"UK"}]"#)
    } else if p.contains("action=get_live_streams") {
        ok(r#"[{"name":"Das Erste","stream_id":10,"category_id":"1","epg_channel_id":"Erste.de"},
               {"name":"ZDF","stream_id":11,"category_id":"1","epg_channel_id":"zdf.de"},
               {"name":"BBC","stream_id":12,"category_id":"2","epg_channel_id":"bbc.uk"},
               {"name":"Ohne","stream_id":13,"category_id":"1"}]"#)
    } else if p.starts_with("/xmltv.php") {
        status(403)
    } else if p.contains("get_simple_data_table") && p.contains("stream_id=10") {
        ok(&format!(
            r#"{{"epg_listings":[
              {{"title":"{}","description":"{}","start_timestamp":"{}","stop_timestamp":{}}},
              {{"title":"{}","start_timestamp":{},"stop_timestamp":"{}"}},
              {{"title":"{}","start_timestamp":"x","stop_timestamp":"y"}},
              {{"title":"!!kein base64!!","start_timestamp":{},"stop_timestamp":{}}},
              {{"title":"{}","start_timestamp":{},"stop_timestamp":{}}},
              {{"title":"{}","start_timestamp":{},"stop_timestamp":{}}}
            ]}}"#,
            b64("Tagesschau"), b64("Nachrichten\nmit Umbruch"), now - 600, now + 600,
            b64("Tatort"), now + 600, now + 1800,
            b64("Kaputte Zeit"),
            now + 1800, now + 2400,
            b64("Rückwärts"), now + 3000, now + 2900,
            b64("Zwei Tage lang"), now + 4000, now + 4000 + 2 * 86_400,
        ))
    } else if p.contains("get_simple_data_table") && p.contains("stream_id=11") {
        status(500)
    } else if p.contains("get_simple_data_table") {
        assert!(!p.contains("stream_id=12"), "ausgeblendete Gruppe abgefragt");
        not_found()
    } else {
        not_found()
    }
}

#[test]
fn xtream_epg_falls_back_to_api_per_channel() {
    let port = server(xtream_panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let s = store.import_epg(url, vec!["UK".into()]).unwrap();
    assert_eq!(s.source, "Xtream-API");
    assert_eq!((s.programmes, s.channels), (3, 1), "Klartext-Titel bleibt, kaputte Zeiten fliegen raus");
    let note = s.note.clone().unwrap();
    assert!(note.contains("xmltv.php: Server antwortete mit HTTP 403"), "{note}");
    assert!(note.contains("1 von 3 Sendern mit Sendungen"), "{note}");
    assert!(!note.contains("geheim") && !note.contains("127.0.0.1"), "keine URL/Zugangsdaten: {note}");
    let nn = store.now_next(vec!["erste.de".into()], unix_now()).unwrap();
    assert_eq!(nn[0].current.as_ref().unwrap().title, "Tagesschau");
    assert_eq!(nn[0].current.as_ref().unwrap().description, None, "Beschreibung nur auf Abruf");
    let now = unix_now();
    assert_eq!(store.programmes("erste.de".into(), now, now + 1).unwrap()[0].description.as_deref(), Some("Nachrichten mit Umbruch"));
    assert_eq!(nn[0].next.as_ref().unwrap().title, "Tatort");

    let again = store.epg_summary().unwrap().unwrap();
    assert_eq!((again.source.as_str(), again.note), ("Xtream-API", Some(note)));
}

#[test]
fn xtream_epg_error_has_reason_but_no_url() {
    fn panel(p: &str) -> Vec<u8> {
        if p.contains("action=get_live_categories") {
            ok(r#"[{"category_id":"1","category_name":"DE"}]"#)
        } else if p.contains("action=get_live_streams") {
            ok(r#"[{"name":"A","stream_id":10,"category_id":"1","epg_channel_id":"a.de"}]"#)
        } else if p.starts_with("/xmltv.php") {
            status(404)
        } else if p.contains("get_simple_data_table") {
            ok("<html>kein json</html>")
        } else {
            not_found()
        }
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let msg = store.import_epg(url, vec![]).unwrap_err().to_string();
    assert!(msg.contains("HTTP 404") && msg.contains("API: Antwort ist kein gültiges JSON/XML"), "{msg}");
    assert!(msg.contains("Tipp"), "{msg}");
    assert!(!msg.contains("geheim") && !msg.contains("chris") && !msg.contains("127.0.0.1"), "{msg}");
}

#[test]
fn api_epg_gives_up_when_everything_fails() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    static CALLS: AtomicUsize = AtomicUsize::new(0);
    fn panel(p: &str) -> Vec<u8> {
        if p.contains("action=get_live_categories") {
            ok(r#"[{"category_id":"1","category_name":"DE"}]"#)
        } else if p.contains("action=get_live_streams") {
            let items: Vec<String> =
                (0..500).map(|i| format!(r#"{{"name":"S{i}","stream_id":{i},"category_id":"1","epg_channel_id":"s{i}.de"}}"#)).collect();
            ok(&format!("[{}]", items.join(",")))
        } else if p.contains("get_simple_data_table") {
            CALLS.fetch_add(1, Ordering::SeqCst);
            status(503)
        } else {
            status(403)
        }
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let msg = store.import_epg(url, vec![]).unwrap_err().to_string();
    assert!(msg.contains("HTTP 503"), "{msg}");
    let n = CALLS.load(Ordering::SeqCst);
    assert!(n <= 24, "{n} Anfragen trotz durchgehender Fehler");
}

fn server_req(handler: fn(&str) -> Vec<u8>) -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            thread::spawn(move || {
                let mut buf = [0u8; 8192];
                let n = s.read(&mut buf).unwrap_or(0);
                let _ = s.write_all(&handler(&String::from_utf8_lossy(&buf[..n])));
            });
        }
    });
    port
}

fn path_of(req: &str) -> &str {
    req.split_whitespace().nth(1).unwrap_or("/")
}

fn panel_lists(p: &str) -> Option<Vec<u8>> {
    if p.contains("action=get_live_categories") {
        Some(ok(r#"[{"category_id":"1","category_name":"DE"}]"#))
    } else if p.contains("action=get_live_streams") {
        Some(ok(r#"[{"name":"DE: ARD HD","stream_id":10,"category_id":"1","epg_channel_id":"ard.panel"},
                    {"name":"DE: ZDF HD","stream_id":11,"category_id":"1"}]"#))
    } else {
        None
    }
}

#[test]
fn xmltv_retry_with_player_user_agent() {
    fn panel(req: &str) -> Vec<u8> {
        let p = path_of(req);
        if let Some(r) = panel_lists(p) {
            return r;
        }
        if p.starts_with("/xmltv.php") {
            if req.to_ascii_lowercase().contains("user-agent: okhttp/") {
                let now = unix_now();
                let t = |s: i64| iptv_core::epg::format_time_for_tests(s);
                return ok(&format!(
                    r#"<tv><programme start="{}" stop="{}" channel="ard.panel"><title>Tagesschau</title></programme></tv>"#,
                    t(now - 60),
                    t(now + 600)
                ));
            }
            return status(503);
        }
        not_found()
    }
    let port = server_req(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let s = store.import_epg(url, vec![]).unwrap();
    assert_eq!((s.programmes, s.source.as_str()), (1, "Anbieter (XMLTV)"));
    assert!(s.note.unwrap().contains("zweiter Versuch"));
}

#[test]
fn api_switches_to_short_epg() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    static FULL: AtomicUsize = AtomicUsize::new(0);
    fn panel(p: &str) -> Vec<u8> {
        use base64::Engine;
        if let Some(r) = panel_lists(p) {
            return r;
        }
        if p.contains("get_simple_data_table") {
            FULL.fetch_add(1, Ordering::SeqCst);
            return ok(r#"{"epg_listings":[]}"#);
        }
        if p.contains("get_short_epg") && p.contains("limit=") {
            let now = unix_now();
            let b = base64::engine::general_purpose::STANDARD.encode("Kurz-EPG");

            return ok(&format!(
                r#"{{"epg_listings":[{{"title":"{b}","start_timestamp":"{}","end_timestamp":"{}"}},{{"title":"{b}","start_timestamp":"{}","stop_timestamp":"{}","end_timestamp":"{}"}}]}}"#,
                now - 60, now + 600, now + 600, now + 1200, now + 1200
            ));
        }
        status(503)
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let s = store.import_epg(url, vec![]).unwrap();
    assert_eq!((s.programmes, s.channels), (4, 2), "auch der Sender ohne tvg-id (Namensschlüssel), Eintrag mit beiden End-Feldern");
    assert!(s.note.as_deref().unwrap().contains("get_short_epg"), "{:?}", s.note);
    assert!(FULL.load(Ordering::SeqCst) <= 2, "nach dem Wechsel kein get_simple_data_table mehr");
    let nn = store.now_next(vec!["~zdf".into()], unix_now()).unwrap();
    assert_eq!(nn[0].current.as_ref().unwrap().title, "Kurz-EPG");

    let ch = store.channels(Some("DE".into()), 0, 10).unwrap();
    assert_eq!(ch[1].tvg_id.as_deref(), Some("~zdf"));
}

#[test]
fn api_diagnostics_and_custom_source_by_name() {
    fn panel(p: &str) -> Vec<u8> {
        if let Some(r) = panel_lists(p) {
            return r;
        }
        if p.contains("get_simple_data_table") || p.contains("get_short_epg") {
            return ok(r#"{"epg_listings":[{"title":"QQ==","start":"2026-12-11 20:00:00","end":"2026-12-11 21:00:00"}]}"#);
        }
        if p.starts_with("/fremd.xml") {
            let now = unix_now();
            let t = iptv_core::epg::format_time_for_tests;
            return ok(&format!(
                r#"<tv><channel id="Das.Erste.de"><display-name>Das Erste</display-name></channel>
                <channel id="ZDF.at"><display-name>ZDF</display-name></channel>
                <channel id="ZDF.de"><display-name>ZDF</display-name></channel>
                <channel id="RTL.de"><display-name>RTL</display-name></channel>
                <programme start="{a}" stop="{b}" channel="Das.Erste.de"><title>Tagesschau</title></programme>
                <programme start="{a}" stop="{b}" channel="ZDF.at"><title>heute</title></programme>
                <programme start="{a}" stop="{b}" channel="ZDF.de"><title>heute (doppelt)</title></programme>
                <programme start="{a}" stop="{b}" channel="RTL.de"><title>Nicht in der Liste</title></programme></tv>"#,
                a = t(now - 60),
                b = t(now + 600)
            ));
        }
        status(503)
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();

    let msg = store.import_epg(url.clone(), vec![]).unwrap_err().to_string();
    assert!(msg.contains("xmltv.php: Server antwortete mit HTTP 503"), "{msg}");
    assert!(msg.contains("2 Einträge erhalten, davon 2 ohne Zeitstempel"), "{msg}");

    for bad in ["file:///etc/passwd", "javascript:alert(1)", "ftp://x.example/e.xml", &format!("https://x.example/{}", "a".repeat(3000))] {
        assert!(store.set_epg_source_url(Some(bad.to_string())).is_err(), "{bad}");
    }
    store.set_epg_source_url(Some(format!(" http://127.0.0.1:{port}/fremd.xml "))).unwrap();
    assert!(store.epg_source_url().unwrap().unwrap().ends_with("/fremd.xml"));
    let s = store.import_epg(url, vec![]).unwrap();
    assert_eq!(s.source, "Eigene EPG-Quelle");
    assert_eq!((s.programmes, s.channels), (2, 2), "ARD→Das Erste, ZDF einmal, RTL nicht");
    let now = unix_now();
    let nn = store.now_next(vec!["ard.panel".into(), "~zdf".into()], now).unwrap();
    assert_eq!(nn[0].current.as_ref().unwrap().title, "Tagesschau");
    assert_eq!(nn[1].current.as_ref().unwrap().title, "heute");
    assert!(s.note.is_none());
    store.set_epg_source_url(None).unwrap();
    assert_eq!(store.epg_source_url().unwrap(), None);
}

#[test]
fn custom_epg_source_wins_over_sparse_provider_epg() {
    fn panel(p: &str) -> Vec<u8> {
        if let Some(r) = panel_lists(p) {
            return r;
        }
        let now = unix_now();
        let t = iptv_core::epg::format_time_for_tests;
        if p.starts_with("/xmltv.php") {
            return ok(&format!(
                r#"<tv><channel id="ard.panel"><display-name>ARD</display-name></channel><programme start="{}" stop="{}" channel="ard.panel"><title>Anbieter</title></programme></tv>"#,
                t(now - 60),
                t(now + 600)
            ));
        }
        if p.starts_with("/fremd.xml") {
            return ok(&format!(
                r#"<tv><channel id="Das.Erste.de"><display-name>Das Erste</display-name></channel><channel id="ZDF.de"><display-name>ZDF</display-name></channel>
                <programme start="{a}" stop="{b}" channel="Das.Erste.de"><title>Tagesschau</title></programme>
                <programme start="{a}" stop="{b}" channel="ZDF.de"><title>heute</title></programme></tv>"#,
                a = t(now - 60),
                b = t(now + 600)
            ));
        }
        status(503)
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let s = store.import_epg(url.clone(), vec![]).unwrap();
    assert_eq!((s.programmes, s.channels), (1, 1));
    store.set_epg_source_url(Some(format!("http://127.0.0.1:{port}/fremd.xml"))).unwrap();
    let s = store.import_epg(url, vec![]).unwrap();
    assert_eq!(s.source, "Eigene EPG-Quelle");
    assert_eq!((s.programmes, s.channels), (2, 2));
}

#[test]
fn sparse_provider_epg_switches_to_auto_source() {
    fn panel(p: &str) -> Vec<u8> {
        if p.contains("action=get_live_categories") {
            return ok(r#"[{"category_id":"1","category_name":"DE"}]"#);
        }
        if p.contains("action=get_live_streams") {
            let items: Vec<String> =
                (0..25).map(|i| format!(r#"{{"name":"DE: SENDER{i}","stream_id":{i},"category_id":"1","epg_channel_id":"s{i}"}}"#)).collect();
            return ok(&format!("[{}]", items.join(",")));
        }
        let now = unix_now();
        let t = iptv_core::epg::format_time_for_tests;
        let prog = |n: usize| -> String {
            (0..n).map(|i| format!(r#"<programme start="{}" stop="{}" channel="s{i}"><title>Sendung {i}</title></programme>"#, t(now - 60), t(now + 600))).collect()
        };
        if p.starts_with("/xmltv.php") {
            return ok(&format!("<tv>{}</tv>", prog(1)));
        }
        if p.starts_with("/auto.xml") {
            return ok(&format!("<tv>{}</tv>", prog(25)));
        }
        status(503)
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();

    let dead = format!("http://127.0.0.1:{port}/tot.xml");
    let s = store.import_epg_with_auto(url.clone(), vec![], &dead).unwrap();
    assert_eq!((s.channels, s.source.as_str()), (1, "Anbieter (XMLTV)"));

    let auto = format!("http://127.0.0.1:{port}/auto.xml");
    let s = store.import_epg_with_auto(url.clone(), vec![], &auto).unwrap();
    assert_eq!((s.channels, s.programmes), (25, 25));
    assert_eq!(s.source, "epgshare01 (automatisch)");
    assert!(s.note.unwrap().contains("nur 1 von 25"));

    store.set_epg_source_url(Some(format!("http://127.0.0.1:{port}/tot.xml"))).unwrap();
    let s = store.import_epg_with_auto(url, vec![], &auto).unwrap();
    assert_eq!(s.channels, 1, "gewählte eigene Quelle: keine automatische Umschaltung");
}

#[test]
#[ignore]
fn real_public_epg_matches_by_name() {
    static BODY: std::sync::OnceLock<Vec<u8>> = std::sync::OnceLock::new();
    BODY.set(std::fs::read(std::env::var("EPG_FILE").unwrap()).unwrap()).ok();
    const NAMES: &[&str] = &[
        "DE: DAS ERSTE HD", "DE: ZDF HD", "DE: RTL HD", "DE: SAT.1 HD", "DE: PRO 7 HD", "DE: KABEL 1 HD", "DE: RTL 2 HD", "DE: VOX HD",
        "DE: 3SAT HD", "DE: ARTE HD", "DE: PHOENIX HD", "DE: ZDFNEO HD", "DE: ZDF INFO HD", "DE: WELT HD", "DE: N-TV HD", "DE: SPORT 1 HD",
        "DE: DMAX HD", "DE: SIXX HD", "DE: TELE 5 HD", "DE: SUPER RTL HD", "DE: KIKA HD", "DE: WDR HD", "DE: NDR HD", "DE: BR HD",
        "DE: EURONEWS", "DE: SPIEGEL TV WISSEN", "DE: WELT DER WUNDER TV SD", "DE: NITRO HD", "DE: ONE HD", "DE: TAGESSCHAU 24 HD",
    ];
    fn panel(p: &str) -> Vec<u8> {
        if p.contains("action=get_live_categories") {
            return ok(r#"[{"category_id":"1","category_name":"DE"}]"#);
        }
        if p.contains("action=get_live_streams") {
            let items: Vec<String> =
                NAMES.iter().enumerate().map(|(i, n)| format!(r#"{{"name":"{n}","stream_id":{i},"category_id":"1"}}"#)).collect();
            return ok(&format!("[{}]", items.join(",")));
        }
        if p.starts_with("/epg") {
            let b = BODY.get().unwrap();
            let mut r = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", b.len()).into_bytes();
            r.extend_from_slice(b);
            return r;
        }
        status(503)
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();
    store.set_epg_source_url(Some(format!("http://127.0.0.1:{port}/epg"))).unwrap();
    let s = store.import_epg(url, vec![]).unwrap();
    let keys: Vec<String> = store.channels(Some("DE".into()), 0, 100).unwrap().into_iter().filter_map(|c| c.tvg_id).collect();
    let nn = store.now_next(keys.clone(), unix_now()).unwrap();
    let missing: Vec<&str> = nn.iter().filter(|n| n.current.is_none() && n.next.is_none()).map(|n| n.tvg_id.as_str()).collect();
    eprintln!("{} Sendungen, {} von {} Sendern zugeordnet; ohne: {missing:?}", s.programmes, s.channels, keys.len());
}

#[test]
fn catchup_from_xtream_archive() {
    fn panel(p: &str) -> Vec<u8> {
        if p.contains("action=get_live_categories") {
            ok(r#"[{"category_id":"1","category_name":"DE"}]"#)
        } else if p.contains("action=get_live_streams") {
            ok(r#"[{"name":"ARD","stream_id":10,"category_id":"1","tv_archive":1,"tv_archive_duration":"3"},
                   {"name":"ZDF","stream_id":"11","category_id":"1","tv_archive":"0","tv_archive_duration":7},
                   {"name":"RTL","stream_id":12,"category_id":"1","tv_archive":1,"tv_archive_duration":"999"}]"#)
        } else if p.starts_with("/player_api.php") && !p.contains("action=") {
            let now = unix_now();
            let t = iptv_core::epg::format_time_for_tests(now + 3600);
            let local = format!("{}-{}-{} {}:{}:{}", &t[0..4], &t[4..6], &t[6..8], &t[8..10], &t[10..12], &t[12..14]);
            ok(&format!(r#"{{"user_info":{{"auth":1}},"server_info":{{"timestamp_now":{now},"time_now":"{local}"}}}}"#))
        } else {
            not_found()
        }
    }
    let port = server(panel);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts");
    store.import_with(&url, &limits()).unwrap();
    let ch = store.channels(Some("DE".into()), 0, 10).unwrap();
    let urls: Vec<String> = ch.iter().map(|c| c.url.clone()).collect();
    assert_eq!(store.archive_days(urls.clone()).unwrap(), vec![3, 0, 30], "999 Tage auf 30 begrenzt");
    let now = unix_now();

    let start = (now - 7200) / 60 * 60;
    let u = store.catchup_urls(urls[0].clone(), start, start + 5400, 0).unwrap();
    let stamp = |off: i64| {
        let t = iptv_core::epg::format_time_for_tests(start + off);
        format!("{}-{}-{}:{}-{}", &t[0..4], &t[4..6], &t[6..8], &t[8..10], &t[10..12])
    };

    let base = format!("http://127.0.0.1:{port}/timeshift/{{U}}/{{P}}/90");
    let php = |off: i64| format!("http://127.0.0.1:{port}/streaming/timeshift.php?username={{U}}&password={{P}}&stream=10&start={}&duration=90", stamp(off));
    assert_eq!(u, vec![
        format!("{base}/{}/10.ts", stamp(3600)),
        format!("{base}/{}/10.m3u8", stamp(3600)),
        php(3600),
        format!("{base}/{}/10.ts", stamp(0)),
        format!("{base}/{}/10.m3u8", stamp(0)),
        php(0),
    ]);
    assert!(u.iter().all(|x| !x.contains("/u/p/") && !x.contains("username=u&")), "Zugangsdaten erst beim Abspielen");
    assert_eq!(store.catchup_urls(urls[0].clone(), start, start + 5400, 3600).unwrap().len(), 6, "gleiche Zone nur einmal");
    assert_eq!(store.catchup_urls(urls[0].clone(), start, start + 5400, 7200).unwrap().len(), 9, "Server, Gerät, UTC");

    assert!(store.catchup_urls(urls[1].clone(), start, start + 5400, 0).unwrap().is_empty());
    assert!(store.catchup_urls(urls[0].clone(), now - 4 * 86_400, now - 4 * 86_400 + 600, 0).unwrap().is_empty());
    assert!(store.catchup_urls(urls[0].clone(), now + 600, now + 1200, 0).unwrap().is_empty());
    assert!(store.catchup_urls(urls[0].clone(), start, start - 1, 0).unwrap().is_empty());
    assert!(store.catchup_urls(urls[0].clone(), i64::MIN, i64::MAX, 0).unwrap().is_empty());
    assert!(store.catchup_urls("http://evil.example/live/{U}/{P}/10.ts".into(), start, start + 60, 0).unwrap().is_empty(), "unbekannte URL");
}

#[test]
fn reminders_limits_and_due() {
    use iptv_core::store::{Reminder, MAX_REMINDERS};
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let now = unix_now();
    let r = |start: i64, title: &str| Reminder { url: "http://x/live/{U}/{P}/1.ts".into(), channel: "ARD\u{0}".into(), title: title.into(), start, stop: start + 600 };
    assert!(store.add_reminder(r(now + 120, "Tagesschau")).unwrap());
    assert!(store.add_reminder(r(now + 7200, "Tatort")).unwrap());
    assert!(!store.add_reminder(r(now - 10, "vorbei")).unwrap(), "schon begonnen");
    assert!(!store.add_reminder(r(now + 40 * 86_400, "zu weit")).unwrap());
    assert!(!store.add_reminder(Reminder { stop: now, ..r(now + 60, "x") }).unwrap(), "Ende vor Beginn");
    let all = store.reminders().unwrap();
    assert_eq!(all.len(), 2);
    assert_eq!(all[0].channel, "ARD", "Steuerzeichen entfernt");

    let due = store.take_due_reminders(now, 300).unwrap();
    assert_eq!(due.iter().map(|r| r.title.as_str()).collect::<Vec<_>>(), ["Tagesschau"]);
    assert!(store.take_due_reminders(now, 300).unwrap().is_empty());

    assert!(store.take_due_reminders(now + 7200 + 3600, 0).unwrap().is_empty());
    assert!(store.reminders().unwrap().is_empty());

    for i in 0..MAX_REMINDERS + 5 {
        store.add_reminder(r(now + 1000 + i64::from(i), "n")).unwrap();
    }
    assert_eq!(store.reminders().unwrap().len(), MAX_REMINDERS as usize);
    store.remove_reminder("http://x/live/{U}/{P}/1.ts".into(), now + 1000).unwrap();
    assert_eq!(store.reminders().unwrap().len(), MAX_REMINDERS as usize - 1);
}

const M3U_NAMES: &str = "#EXTM3U
#EXTINF:-1 group-title=\"DE|\",DE: ZDFneo HD
http://h.example/live/a/b/1.ts
#EXTINF:-1 group-title=\"DE|\",DE: ZDF HD
http://h.example/live/a/b/2.ts
#EXTINF:-1 group-title=\"Sport\",Sky Sport Bundesliga 1
http://h.example/live/a/b/3.ts
";

#[test]
fn find_channel_by_name() {
    use iptv_core::player::ChannelPosition;
    let port = server(|p| if p.starts_with("/list.m3u") { ok(M3U_NAMES) } else { not_found() });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/list.m3u"), &limits()).unwrap();
    let groups = vec![Some("DE|".to_string()), Some("Sport".to_string())];
    let pos = |g, i| Some(ChannelPosition { group_index: g, index: i });
    assert_eq!(store.find_channel("zdf".into(), groups.clone()).unwrap(), pos(0, 1), "genauer Name vor „beginnt mit“");
    assert_eq!(store.find_channel("ZDF neo".into(), groups.clone()).unwrap(), pos(0, 0));
    assert_eq!(store.find_channel("bundesliga".into(), groups.clone()).unwrap(), pos(1, 0), "enthält");
    assert_eq!(store.find_channel("bundesliga".into(), vec![Some("DE|".into())]).unwrap(), None, "ausgeblendete Gruppe");
    assert_eq!(store.find_channel("' OR 1=1 --".into(), groups.clone()).unwrap(), None);
    assert_eq!(store.find_channel("  ".into(), groups).unwrap(), None);
}

#[test]
fn recent_channels_newest_first_capped_and_clearable() {
    let port = server(|p| if p.starts_with("/get.php") { ok(M3U_MIXED) } else { not_found() });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim");
    store.import_with(&url, &limits()).unwrap();
    let sport = store.channels(Some("Sport".into()), 0, 10).unwrap()[0].url.clone();
    let news = store.channels(Some("'); DROP TABLE channel;--".into()), 0, 10).unwrap()[0].url.clone();

    let by_url = store.channel_by_url(sport.clone()).unwrap().expect("Sender per URL");
    assert_eq!((by_url.name.as_str(), by_url.group.as_deref()), ("Sport 1", Some("Sport")));
    assert_eq!(store.channel_by_url("' OR 1=1 --".into()).unwrap(), None);

    assert!(store.recent_channels().unwrap().is_empty());
    store.add_recent(sport.clone()).unwrap();
    store.add_recent(news.clone()).unwrap();
    store.add_recent(sport.clone()).unwrap();
    let names: Vec<String> = store.recent_channels().unwrap().into_iter().map(|c| c.name).collect();
    assert_eq!(names, ["Sport 1", "News"]);

    assert!(store.add_recent(String::new()).is_err());
    assert!(store.add_recent("x".repeat(10_000)).is_err());
    store.add_recent("x' OR 1=1; DELETE FROM channel; --".into()).unwrap();
    assert_eq!(store.recent_channels().unwrap().len(), 2, "unbekannte URL erscheint nicht");

    for i in 0..12 {
        store.add_recent(format!("http://gibt-es-nicht/{i}")).unwrap();
    }
    assert!(store.recent_channels().unwrap().is_empty());
    store.add_recent(news.clone()).unwrap();
    assert_eq!(store.recent_channels().unwrap().len(), 1);

    store.import_with(&url, &limits()).unwrap();
    assert_eq!(store.recent_channels().unwrap().len(), 1);
    store.clear_recent().unwrap();
    assert!(store.recent_channels().unwrap().is_empty());
    assert_eq!(store.channels(Some("Sport".into()), 0, 10).unwrap().len(), 1, "Sender bleiben");
}

#[test]
fn background_import_does_not_block_readers_or_writers() {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    static SLOW: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            thread::spawn(move || {
                let mut buf = [0u8; 8192];
                let n = s.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                if !req.starts_with("GET /get.php") {
                    let _ = s.write_all(&not_found());
                    return;
                }
                let body = if SLOW.load(std::sync::atomic::Ordering::SeqCst) {
                    M3U_MIXED.replace("Sport 1", "Sport Neu")
                } else {
                    M3U_MIXED.to_string()
                };
                let head = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len());
                let _ = s.write_all(head.as_bytes());
                let (a, b) = body.split_at(body.len() / 2);
                let _ = s.write_all(a.as_bytes());
                let _ = s.flush();
                if SLOW.load(std::sync::atomic::Ordering::SeqCst) {
                    thread::sleep(Duration::from_millis(1500));
                }
                let _ = s.write_all(b.as_bytes());
            });
        }
    });
    let (_d, path) = tmp_db();
    let store = std::sync::Arc::new(PlaylistStore::new(path.clone()).unwrap());
    let url = format!("http://127.0.0.1:{port}/get.php?username=chris&password=geheim");
    store.import_with(&url, &limits()).unwrap();
    let sport = store.channels(Some("Sport".into()), 0, 10).unwrap()[0].url.clone();

    SLOW.store(true, std::sync::atomic::Ordering::SeqCst);
    let bg = {
        let (store, url) = (store.clone(), url.clone());
        thread::spawn(move || store.import_with(&url, &limits()))
    };
    thread::sleep(Duration::from_millis(300));
    let t = std::time::Instant::now();
    assert_eq!(store.channels(Some("Sport".into()), 0, 10).unwrap()[0].name, "Sport 1", "alter Stand lesbar");
    store.add_recent(sport.clone()).unwrap();
    assert!(t.elapsed() < Duration::from_millis(500), "Lesen/Schreiben blockiert: {:?}", t.elapsed());
    assert!(std::path::Path::new(&format!("{path}.import")).exists(), "Import läuft noch");

    bg.join().unwrap().unwrap();
    assert_eq!(store.channels(Some("Sport".into()), 0, 10).unwrap()[0].name, "Sport Neu");
    assert_eq!(store.recent_channels().unwrap().len(), 1, "während des Imports gespeichert, bleibt erhalten");
    assert!(!std::path::Path::new(&format!("{path}.import")).exists(), "Zwischendatei aufgeräumt");
}

#[test]
fn m3u_file_import_via_descriptor() {
    use std::os::fd::IntoRawFd;
    let (dir, db) = tmp_db();
    let store = PlaylistStore::new(db).unwrap();
    let file = dir.0.join("liste.m3u");
    std::fs::write(
        &file,
        "#EXTM3U url-tvg=\"https://epg.example/de.xml\"\n#EXTINF:-1 group-title=\"DE\",Das Erste\nhttp://s.example/1.ts\n\
         #EXTINF:-1 group-title=\"Filme\",Film\nhttp://s.example/movie/u/p/2.mkv\n#EXTINF:-1,Falle\nhttp://s.example/{U}/{P}/3.ts\n",
    )
    .unwrap();
    let fd = std::fs::File::open(&file).unwrap().into_raw_fd();
    let s = store.import_playlist_fd(fd).unwrap();
    assert_eq!((s.live_channels, s.vod_entries, s.skipped_entries, s.via_xtream_api), (1, 1, 1, false));
    assert_eq!(s.epg_urls, ["https://epg.example/de.xml"]);
    assert_eq!(store.channels(Some("DE".into()), 0, 10).unwrap()[0].name, "Das Erste");

    std::fs::write(&file, "<html>nein</html>").unwrap();
    let fd = std::fs::File::open(&file).unwrap().into_raw_fd();
    assert!(matches!(store.import_playlist_fd(fd), Err(CoreError::NotAPlaylist)));
    assert!(store.import_playlist_fd(-1).is_err());

    std::fs::write(&file, format!("#EXTM3U\n{}", "#EXTINF:-1,X\nhttp://s.example/x.ts\n".repeat(100))).unwrap();
    let big = store.import_file(std::fs::File::open(&file).unwrap(), 1024);
    assert!(matches!(big, Err(CoreError::TooLarge { limit_mb: 1 })), "{big:?}");
    assert_eq!(store.summary().unwrap().unwrap().live_channels, 1);
}

#[test]
fn watch_time_and_favourite() {
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let day = 20_000;
    store.add_watch_time(day, "ZDF".into(), 30).unwrap();
    store.add_watch_time(day, "ZDF".into(), 30).unwrap();
    store.add_watch_time(day, "ARD".into(), 1_000_000).unwrap();
    store.add_watch_time(day, String::new(), 60).unwrap();
    store.add_watch_time(day - 1, "ARD".into(), 120).unwrap();
    let s = store.watch_stats(day).unwrap();
    assert_eq!(s.today_secs, 30 + 30 + 120 + 60);
    assert_eq!(s.favourite.as_deref(), Some("ARD"));

    store.add_watch_time(day + 31, "ZDF".into(), 10).unwrap();
    let s = store.watch_stats(day + 31).unwrap();
    assert_eq!((s.today_secs, s.favourite.as_deref()), (10, Some("ZDF")));
    assert_eq!(store.watch_stats(day).unwrap().today_secs, 0);
}

#[test]
fn group_order_is_applied_and_sanitized() {
    let port = server(|p| {
        if p.contains("action=get_live_categories") {
            ok(r#"[{"category_id":"1","category_name":"Sport"},{"category_id":"2","category_name":"News"},{"category_id":"3","category_name":"Kinder"}]"#)
        } else if p.contains("action=get_live_streams") {
            ok(r#"[{"name":"A","stream_id":1,"category_id":"1"},{"name":"B","stream_id":2,"category_id":"2"},{"name":"C","stream_id":3,"category_id":"3"}]"#)
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path.clone()).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=m3u8"), &limits()).unwrap();
    let names = |s: &PlaylistStore| s.groups().unwrap().into_iter().map(|g| g.name.unwrap()).collect::<Vec<_>>();
    assert_eq!(names(&store), ["Sport", "News", "Kinder"]);
    store.set_group_order(vec!["Kinder".into(), "Unbekannt".into(), "Kinder".into(), "Sport\u{0}".into()]).unwrap();
    assert_eq!(store.group_order().unwrap(), ["Kinder", "Unbekannt", "Sport"]);
    assert_eq!(names(&store), ["Kinder", "Sport", "News"], "unbekannte Namen ignoriert, Rest in Playlist-Reihenfolge");
    drop(store);
    let store = PlaylistStore::new(path).unwrap();
    assert_eq!(names(&store), ["Kinder", "Sport", "News"], "bleibt nach Neustart");
    store.set_group_order(vec![]).unwrap();
    assert_eq!(names(&store), ["Sport", "News", "Kinder"], "leer = Reihenfolge der Playlist");
    let big: Vec<String> = (0..iptv_core::store::MAX_GROUP_ORDER + 500).map(|i| format!("g{i}")).collect();
    store.set_group_order(big).unwrap();
    assert_eq!(store.group_order().unwrap().len(), iptv_core::store::MAX_GROUP_ORDER);
    store.set_group_order(vec!["x".repeat(10_000)]).unwrap();
    assert!(store.group_order().unwrap()[0].chars().count() <= 256);
}

#[test]
fn group_order_pure_function() {
    use iptv_core::store::apply_group_order;
    use iptv_core::Group;
    let g = |n: Option<&str>| Group { name: n.map(str::to_string), channel_count: 1 };
    let input = vec![g(Some("A")), g(None), g(Some("B"))];
    let out = apply_group_order(input.clone(), &["B".into(), "".into()]);
    assert_eq!(out.iter().map(|x| x.name.clone()).collect::<Vec<_>>(), [Some("B".into()), None, Some("A".into())]);
    assert_eq!(apply_group_order(input.clone(), &[]), input);
}

#[test]
fn favorites_survive_changed_stream_urls() {
    use iptv_core::store::ChannelPrefs;
    use std::sync::atomic::{AtomicUsize, Ordering};
    static ROUND: AtomicUsize = AtomicUsize::new(0);
    ROUND.store(0, Ordering::SeqCst);
    let port = server(|p| {
        if !p.starts_with("/get.php") {
            return not_found();
        }
        let r = ROUND.load(Ordering::SeqCst);
        ok(&format!(
            "#EXTM3U\n#EXTINF:-1 group-title=\"A\",Eins\nhttp://h.example/live/1.ts?token=r{r}\n#EXTINF:-1 group-title=\"A\",Zwei\nhttp://h.example/live/2.ts?token=r{r}\n"
        ))
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path.clone()).unwrap();
    let url = format!("http://127.0.0.1:{port}/get.php");
    store.import_with(&url, &limits()).unwrap();
    for c in store.channels(Some("A".into()), 0, 10).unwrap() {
        store.set_channel_prefs(c.url, ChannelPrefs { favorite: true, ..Default::default() }).unwrap();
    }
    assert_eq!(store.favorites().unwrap().len(), 2);
    ROUND.store(1, Ordering::SeqCst);
    store.import_with(&url, &limits()).unwrap();
    let favs = store.favorites().unwrap();
    assert_eq!(favs.len(), 2, "Favoriten nach Neuimport mit geänderten URLs");
    assert!(favs.iter().all(|c| c.url.contains("r1")));
    let again = PlaylistStore::new(path).unwrap();
    assert_eq!(again.favorites().unwrap().len(), 2);
}

#[test]
fn locked_database_keeps_user_data() {
    use iptv_core::store::ChannelPrefs;
    let (_d, path) = tmp_db();
    let url = "http://h.example/1.ts".to_string();
    {
        let store = PlaylistStore::new(path.clone()).unwrap();
        store.set_channel_prefs(url.clone(), ChannelPrefs { favorite: true, audio_delay_ms: 40, ..Default::default() }).unwrap();
    }
    let blocker = rusqlite::Connection::open(&path).unwrap();
    blocker.execute_batch("PRAGMA locking_mode = EXCLUSIVE; BEGIN EXCLUSIVE;").unwrap();
    assert!(matches!(PlaylistStore::new(path.clone()), Err(CoreError::Database { .. })));
    drop(blocker);
    let prefs = PlaylistStore::new(path).unwrap().channel_prefs(url).unwrap();
    assert!(prefs.favorite && prefs.audio_delay_ms == 40, "Favorit und Ton-Versatz bleiben erhalten");
}

#[test]
fn damaged_database_is_set_aside() {
    let (_d, path) = tmp_db();
    std::fs::write(&path, b"kaputt".repeat(500)).unwrap();
    std::fs::write(format!("{path}.epg"), b"kaputt".repeat(500)).unwrap();
    PlaylistStore::new(path.clone()).unwrap();
    assert!(std::path::Path::new(&format!("{path}.damaged")).exists(), "Nutzerdaten umbenannt");
    assert!(!std::path::Path::new(&format!("{path}.epg.damaged")).exists(), "Zwischenspeicher nicht aufgehoben");
}

#[test]
fn guide_keeps_past_programmes_for_archive_channels() {
    use iptv_core::epg::format_time_for_tests as f;
    use std::sync::atomic::{AtomicUsize, Ordering};
    static ROUND: AtomicUsize = AtomicUsize::new(0);
    static NOW: std::sync::OnceLock<i64> = std::sync::OnceLock::new();
    let now = *NOW.get_or_init(|| std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64);
    let port = server(|p| {
        let now = *NOW.get().unwrap();
        let prog = |c: &str, start: i64, title: &str| {
            format!("<programme channel=\"{c}\" start=\"{}\" stop=\"{}\"><title>{title}</title></programme>", f(start), f(start + 3600))
        };
        let day = 86_400;
        if p.contains("action=get_live_categories") {
            ok(r#"[{"category_id":"1","category_name":"TV"}]"#)
        } else if p.contains("action=get_live_streams") {
            ok(r#"[{"name":"ARD","stream_id":10,"category_id":"1","epg_channel_id":"ard","tv_archive":1,"tv_archive_duration":"3"},
                   {"name":"ZDF","stream_id":11,"category_id":"1","epg_channel_id":"zdf","tv_archive":0}]"#)
        } else if p.starts_with("/guide") {
            let mut body = String::from("<tv>");
            for c in ["ard", "zdf"] {
                if ROUND.load(Ordering::SeqCst) == 0 {
                    body += &prog(c, now - 5 * day, "uralt");
                    body += &prog(c, now - 2 * day, "vorgestern");
                    body += &prog(c, now - 1800, "alt");
                } else {
                    body += &prog(c, now - 1200, "neu");
                }
                body += &prog(c, now + 7200, "gleich");
            }
            ok(&(body + "</tv>"))
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/get.php?username=u&password=p&output=ts"), &limits()).unwrap();
    let wanted = ["ard".to_string(), "zdf".to_string()].into_iter().collect();
    let load = || store.import_epg_from(&[(format!("http://127.0.0.1:{port}/guide"), false)], &wanted, &limits(), now).unwrap();
    let titles = |c: &str| {
        store.programmes(c.into(), now - 30 * 86_400, now + 86_400).unwrap().into_iter().map(|p| p.title).collect::<Vec<_>>()
    };
    assert_eq!(load().programmes, 5);
    assert_eq!(titles("ard"), ["vorgestern", "alt", "gleich"], "3 Tage Archiv: ältere Sendungen fallen weg");
    assert_eq!(titles("zdf"), ["alt", "gleich"], "ohne Archiv bleibt es bei 2 Stunden");
    ROUND.store(1, Ordering::SeqCst);
    assert_eq!(load().programmes, 5);
    assert_eq!(titles("ard"), ["vorgestern", "neu", "gleich"], "Vergangenes bleibt über den Neuimport, Überschneidungen ersetzt");
    assert_eq!(titles("zdf"), ["neu", "gleich"]);
}

#[test]
fn channel_search_numbers_and_m3u_catchup() {
    let port = server(|p| {
        if p.starts_with("/liste") {
            ok("#EXTM3U catchup=\"shift\" catchup-days=\"3\"\n\
                #EXTINF:-1 group-title=\"DE\" tvg-chno=\"5\",Das Erste HD\nhttp://h.example/1.ts\n\
                #EXTINF:-1 group-title=\"DE\",ZDF\nhttp://h.example/2.ts\n\
                #EXTINF:-1 group-title=\"Kino\" tvg-chno=\"2\",Erstes Kino\nhttp://h.example/3.ts\n\
                #EXTINF:-1 group-title=\"Kino\" catchup=\"default\" catchup-source=\"http://evil.example/live/{U}/{P}/{utc}.ts\",Böser Sender\nhttp://h.example/4.ts\n")
        } else {
            not_found()
        }
    });
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/liste.m3u"), &limits()).unwrap();
    let names = |q: &str, hidden: &[&str]| {
        store.search_channels(q.into(), hidden.iter().map(|h| h.to_string()).collect(), 50).unwrap().into_iter().map(|c| c.name).collect::<Vec<_>>()
    };
    assert_eq!(names("erste", &[]), ["Erstes Kino", "Das Erste HD"], "Wortanfang zuerst");
    assert_eq!(names("das erste", &["Kino"]), ["Das Erste HD"]);
    assert_eq!(names("boeser", &[]), ["Böser Sender"], "Umlaut");
    assert!(names("' OR 1=1 --", &[]).is_empty() && names("%", &[]).is_empty() && names("", &[]).is_empty());

    let groups = vec![Some("DE".to_string()), Some("Kino".to_string())];
    let at = |n: u32| store.locate_number(n, groups.clone(), vec![2, 2]).unwrap().map(|p| (p.group_index, p.index));
    assert_eq!(at(5), Some((0, 0)), "eigene Nummer");
    assert_eq!(at(2), Some((1, 0)), "eigene Nummer geht vor Position");
    assert_eq!(at(4), Some((1, 1)), "ohne eigene Nummer zählt die Position");
    assert_eq!(at(1), None, "Platz 1 trägt eine andere Nummer");
    assert_eq!(at(99), None);

    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64;
    let urls = |u: &str| store.catchup_urls(u.into(), now - 7200, now + 600, 0).unwrap();
    assert!(urls("http://h.example/2.ts")[0].starts_with(&format!("http://h.example/2.ts?utc={}&lutc=", now - 7200)));
    assert_eq!(store.archive_days(vec!["http://h.example/2.ts".into(), "http://h.example/4.ts".into()]).unwrap(), [3, 0]);
    assert!(urls("http://h.example/4.ts").is_empty(), "Quelle mit Zugangsdaten-Platzhalter wird verworfen");
}

#[test]
fn counts_match_lists() {
    use iptv_core::store::ChannelPrefs;
    let port = server(|_| ok("#EXTM3U\n#EXTINF:-1,A\nhttp://h.example/1.ts\n#EXTINF:-1,A2\nhttp://h.example/1.ts\n#EXTINF:-1,B\nhttp://h.example/2.ts\n"));
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    store.import_with(&format!("http://127.0.0.1:{port}/l"), &limits()).unwrap();
    for u in ["http://h.example/1.ts", "http://h.example/2.ts", "http://weg.example/3.ts"] {
        store.set_channel_prefs(u.into(), ChannelPrefs { favorite: true, ..Default::default() }).unwrap();
        store.add_recent(u.into()).unwrap();
    }
    assert_eq!(store.favorites_count().unwrap() as usize, store.favorites().unwrap().len());
    assert_eq!(store.recent_count().unwrap() as usize, store.recent_channels().unwrap().len());
    assert_eq!(store.recent_count().unwrap(), 2);
}
