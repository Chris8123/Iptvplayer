use std::io::{Read, Write};
use std::net::TcpListener;
use std::thread;
use std::time::Duration;

use iptv_core::net::FetchLimits;
use iptv_core::player::prepare_stream;
use iptv_core::store::PlaylistStore;
use iptv_core::vod::{movie_details_with, series_details_with, Episode, VodKind, VodSort};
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

struct Tmp(std::path::PathBuf);
impl Drop for Tmp {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}
fn tmp_db() -> (Tmp, String) {
    use std::sync::atomic::{AtomicU32, Ordering};
    static N: AtomicU32 = AtomicU32::new(0);
    let p = std::env::temp_dir().join(format!("iptv-vod-{}-{}", std::process::id(), N.fetch_add(1, Ordering::SeqCst)));
    std::fs::create_dir_all(&p).unwrap();
    let db = p.join("pl.db").to_string_lossy().to_string();
    (Tmp(p), db)
}

fn panel(p: &str) -> Vec<u8> {
    if p.contains("action=get_vod_categories") {
        ok(r#"[{"category_id":"5","category_name":"DE | Action"},{"category_id":"6","category_name":"DE | Komödie"},{"category_id":"7","category_name":"Leer"}]"#)
    } else if p.contains("action=get_vod_streams") {
        ok(r#"[{"name":"DE - Der Pate (1972)","stream_id":101,"stream_icon":"http://img.example/p.jpg","rating":"9.2","category_id":"5","container_extension":"mkv","year":"1972","added":"1600000000"},
               {"name":"Die Ärzte – Live","stream_id":"102","category_id":"6","container_extension":"../../etc","rating":"abc"},
               {"name":"Doppelt","stream_id":101,"category_id":"6"},
               {"name":1917,"stream_id":105,"category_id":"6","releaseDate":"2019-01-01","release_date":"2019-01-01"},
               {"name":"Böse","stream_id":"../1","category_id":"5"},
               {"name":"===== NEU =====","stream_id":103,"category_id":"5"},
               {"name":"Icon javascript","stream_id":104,"stream_icon":"javascript:alert(1)","category_id":"5","added":1700000000,"last_modified":"x"},
               17, "text", null]"#)
    } else if p.contains("action=get_series_categories") {
        ok(r#"{"a":{"category_id":9,"category_name":"Serien DE"}}"#)
    } else if p.contains("action=get_series") && !p.contains("get_series_info") {
        ok(r#"[{"name":"Dark","series_id":"201","cover":"https://img.example/d.jpg","plot":"Zeitreise\nin Winden","releaseDate":"2017-12-01","release_date":"2017-12-01","category_id":"9","rating":8.8}]"#)
    } else if p.contains("action=get_vod_info") && p.contains("vod_id=101") {
        ok(r#"{"info":{"plot":"Mafia","genre":"Drama","cast":["Marlon Brando"],"duration":"02:55:00","rating":"9.2","backdrop_path":["https://img.example/b.jpg"],"movie_image":"file:///etc/passwd"},
               "movie_data":{"stream_id":101,"name":"Der Pate","container_extension":"mkv"}}"#)
    } else if p.contains("action=get_vod_info") {
        ok(r#"{"info":[],"movie_data":[]}"#)
    } else if p.contains("action=get_series_info") && p.contains("series_id=201") {
        ok(r#"{"seasons":[{"season_number":1,"name":"Staffel Eins"}],"info":{"name":"Dark","plot":"Winden"},
               "episodes":{"2":[{"id":"3002","episode_num":"1","title":"S2E1","container_extension":"mp4","info":{"duration_secs":3600}}],
                           "1":[{"id":"3001","episode_num":2,"title":"Lügen","container_extension":"mkv","info":{"plot":"P","movie_image":"https://img.example/e.jpg"}},
                                {"id":"3000","episode_num":1,"title":"Geheimnisse","container_extension":"mp4"},
                                {"id":"x/../1","episode_num":3,"title":"Böse"}]}}"#)
    } else {
        not_found()
    }
}

const URL: &str = "/get.php?username=chris&password=geheim&output=ts";

fn setup() -> (Tmp, PlaylistStore, String) {
    let port = server(panel);
    let (d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    (d, store, format!("http://127.0.0.1:{port}{URL}"))
}

#[test]
fn vod_import_lists_and_search() {
    let (d, store, url) = setup();
    let s = store.import_vod_with(&url, &limits()).unwrap();
    assert_eq!((s.movies, s.series, s.movie_categories, s.series_categories), (4, 1, 3, 1), "{s:?}");
    assert!(s.skipped >= 5, "{s:?}");
    assert_eq!(s.note, None);
    let cats = store.vod_categories(VodKind::Movie).unwrap();
    let names: Vec<_> = cats.iter().map(|c| (c.name.as_str(), c.count)).collect();
    assert_eq!(names, [("DE | Action", 2), ("DE | Komödie", 2)], "leere Kategorie fehlt");
    let action = store.vod_items(VodKind::Movie, Some("DE | Action".into()), vec![], VodSort::Name, 0, 100).unwrap();
    assert_eq!(action[0].name, "DE - Der Pate (1972)");
    assert_eq!(action[0].url.as_deref(), Some(format!("{}/movie/{{U}}/{{P}}/101.mkv", &url[..url.find("/get.php").unwrap()]).as_str()));
    assert_eq!((action[0].year, action[0].rating), (Some(1972), Some(9.2)));
    assert_eq!(action[1].poster, None, "javascript:-Bild verworfen");

    let ids = |sort| store.vod_items(VodKind::Movie, Some("DE | Action".into()), vec![], sort, 0, 100).unwrap().into_iter().map(|i| i.id).collect::<Vec<_>>();
    assert_eq!(ids(VodSort::Added), ["104", "101"]);
    assert_eq!(ids(VodSort::Rating), ["101", "104"]);
    assert_eq!(ids(VodSort::Year), ["101", "104"]);
    assert_eq!(store.vod_sort(VodKind::Movie), VodSort::Added);
    store.set_vod_sort(VodKind::Movie, VodSort::Rating).unwrap();
    assert_eq!((store.vod_sort(VodKind::Movie), store.vod_sort(VodKind::Series)), (VodSort::Rating, VodSort::Added));
    let all = store.vod_items(VodKind::Movie, None, vec!["DE | Action".into()], VodSort::Name, 0, 100).unwrap();
    assert_eq!(all.len(), 2);
    assert!(all.iter().any(|i| i.url.as_deref().unwrap().ends_with("/102.mp4")), "Pfad in der Endung verworfen");

    assert_eq!(store.vod_search(VodKind::Movie, "aerzte".into(), None, vec![], 50).unwrap().len(), 1);
    assert_eq!(store.vod_search(VodKind::Movie, "DER PATE".into(), None, vec![], 50).unwrap().len(), 1);
    assert!(store.vod_search(VodKind::Movie, "%".into(), None, vec![], 50).unwrap().is_empty());

    let pate = |cat: &str| store.vod_search(VodKind::Movie, "pate".into(), Some(cat.into()), vec![], 50).unwrap();
    assert_eq!(pate("DE | Action").len(), 1);
    assert!(pate("DE | Komödie").is_empty() && pate("gibt es nicht").is_empty());

    let n = store.vod_search(VodKind::Movie, "1917".into(), None, vec![], 50).unwrap();
    assert_eq!((n.len(), n[0].year), (1, Some(2019)));

    let t = std::time::Instant::now();
    assert!(store.vod_search(VodKind::Movie, "x".repeat(1_000_000), None, vec![], 50).unwrap().is_empty());
    assert!(t.elapsed() < std::time::Duration::from_secs(2));
    assert!(store.vod_search(VodKind::Movie, "' OR 1=1 --".into(), None, vec![], 50).unwrap().is_empty());
    let series = store.vod_items(VodKind::Series, None, vec![], VodSort::Name, 0, 10).unwrap();
    assert_eq!((series[0].plot.as_deref(), series[0].year, series[0].url.as_deref()), (Some("Zeitreise in Winden"), Some(2017), None));
    assert_eq!(store.vod_summary().unwrap().unwrap().movies, 4);

    drop(store);
    let mut all = Vec::new();
    for suffix in [".vod", ".vod-wal"] {
        if let Ok(b) = std::fs::read(d.0.join(format!("pl.db{suffix}"))) {
            all.extend(b);
        }
    }
    assert!(!all.windows(6).any(|w| w == b"geheim"));
}

#[test]
fn vod_details_and_playback_urls() {
    let (_d, _store, url) = setup();
    let m = movie_details_with(&url, "101", &limits()).unwrap();
    assert_eq!((m.info.name.as_str(), m.info.duration_secs, m.info.cast.as_deref()), ("Der Pate", Some(10_500), Some("Marlon Brando")));
    assert_eq!(m.info.poster, None, "file:-Bild verworfen");
    assert_eq!(m.info.backdrop.as_deref(), Some("https://img.example/b.jpg"));
    let resolved = iptv_core::xtream::resolve_stream_url(m.url.clone(), url.clone());
    assert!(resolved.ends_with("/movie/chris/geheim/101.mkv"), "{resolved}");

    assert!(matches!(prepare_stream(m.url.clone(), url.clone(), None, None), Err(CoreError::BlockedHost)));
    assert!(matches!(movie_details_with(&url, "999", &limits()), Err(CoreError::Vod { .. })));
    assert!(matches!(movie_details_with(&url, "1&action=x", &limits()), Err(CoreError::InvalidUrl)));

    let s = series_details_with(&url, "201", &limits()).unwrap();
    assert_eq!(s.seasons.len(), 2);
    assert_eq!(s.seasons[0].name, "Staffel Eins");
    let titles: Vec<_> = s.seasons[0].episodes.iter().map(|e| e.title.as_str()).collect();
    assert_eq!(titles, ["Geheimnisse", "Lügen"], "sortiert, kaputte ID verworfen");
    assert!(s.seasons[0].episodes[1].url.ends_with("/series/{U}/{P}/3001.mkv"));
    assert_eq!(s.seasons[1].episodes[0].duration_secs, Some(3600));
}

#[test]
fn vod_favorites_and_progress() {
    let (_d, store, url) = setup();
    store.import_vod_with(&url, &limits()).unwrap();
    let movie = store.vod_items(VodKind::Movie, Some("DE | Action".into()), vec![], VodSort::Name, 0, 1).unwrap().remove(0);
    let serie = store.vod_items(VodKind::Series, None, vec![], VodSort::Name, 0, 1).unwrap().remove(0);
    store.vod_set_favorite(movie.clone(), true).unwrap();
    store.vod_set_favorite(serie.clone(), true).unwrap();
    assert!(store.vod_is_favorite(VodKind::Movie, "101".into()).unwrap());
    assert_eq!(store.vod_favorites(VodKind::Series).unwrap()[0].name, "Dark");

    store.vod_save_progress(movie.clone(), None, 600_000, 10_500_000, None).unwrap();
    let ep = |id: &str, n: u32| Episode {
        id: id.into(), season: 1, number: n, title: format!("F{n}"), plot: None, duration_secs: None, image: None,
        url: format!("http://h.example/series/{{U}}/{{P}}/{id}.mp4"),
    };
    store.vod_save_progress(serie.clone(), Some(ep("3000", 1)), 120_000, 3_600_000, None).unwrap();
    std::thread::sleep(Duration::from_millis(1100));
    store.vod_save_progress(serie.clone(), Some(ep("3001", 2)), 60_000, 3_600_000, None).unwrap();
    let c = store.vod_continue(10).unwrap();
    assert_eq!(c.len(), 2, "pro Serie eine Folge");
    assert_eq!(c[0].episode.as_ref().unwrap().id, "3001");
    let pos = store.vod_positions(vec!["m:101".into(), "e:3000".into(), "m:1 OR 1=1".into(), "x".into()]).unwrap();
    assert_eq!(pos.len(), 2);

    store.vod_save_progress(serie.clone(), Some(ep("3001", 2)), 3_500_000, 3_600_000, Some(ep("3002", 3))).unwrap();
    let c = store.vod_continue(10).unwrap();
    let next = c.iter().find(|r| r.item.kind == VodKind::Series).expect("Serie bleibt");
    assert_eq!((next.episode.as_ref().unwrap().id.as_str(), next.position_ms), ("3002", 0));

    store.vod_save_progress(serie.clone(), Some(ep("3000", 1)), 200_000, 3_600_000, Some(ep("3009", 9))).unwrap();
    assert!(store.vod_positions(vec!["e:3009".into()]).unwrap().is_empty());
    let mut bad_next = ep("3010", 10);
    bad_next.id = "1 OR 1=1".into();
    assert!(store.vod_save_progress(serie.clone(), Some(ep("3001", 2)), 3_600_000, 3_600_000, Some(bad_next)).is_err());
    store.vod_save_progress(serie.clone(), Some(ep("3001", 2)), 3_600_000, 3_600_000, Some(ep("3001", 2))).unwrap();

    store.vod_save_progress(movie.clone(), None, 600_000, 10_500_000, Some(ep("3011", 11))).unwrap();
    assert!(store.vod_positions(vec!["e:3011".into()]).unwrap().is_empty());

    store.vod_save_progress(movie.clone(), None, 10_400_000, 10_500_000, None).unwrap();
    assert_eq!(store.vod_continue(10).unwrap().len(), 1);
    store.vod_forget_progress(VodKind::Series, "201".into()).unwrap();
    assert!(store.vod_continue(10).unwrap().is_empty());
    assert!(store.vod_is_favorite(VodKind::Series, "201".into()).unwrap(), "Merkliste bleibt");

    let mut bad = movie.clone();
    bad.id = "1/../2".into();
    assert!(store.vod_save_progress(bad, None, 1, 1, None).is_err());
    let mut evil = movie.clone();
    evil.poster = Some("file:///data/data/x".into());
    evil.url = Some("javascript:alert(1)".into());
    store.vod_set_favorite(evil, true).unwrap();
    let f = store.vod_favorites(VodKind::Movie).unwrap();
    assert_eq!((f[0].poster.as_deref(), f[0].url.as_deref()), (None, None));
    store.vod_save_progress(movie, None, u64::MAX, u64::MAX, None).unwrap();
    assert_eq!(store.vod_positions(vec!["m:101".into()]).unwrap()[0].position_ms, 48 * 3600 * 1000);

    store.import_vod_with(&url, &limits()).unwrap();
    assert_eq!(store.vod_favorites(VodKind::Movie).unwrap().len(), 1);
}

#[test]
fn vod_only_for_xtream_and_failed_import_keeps_data() {
    let (_d, store, url) = setup();
    assert!(matches!(store.import_vod_with("http://h.example/list.m3u", &limits()), Err(CoreError::Vod { .. })));
    store.import_vod_with(&url, &limits()).unwrap();
    let dead = "http://127.0.0.1:1/get.php?username=a&password=b";
    assert!(store.import_vod_with(dead, &limits()).is_err());
    assert_eq!(store.vod_summary().unwrap().unwrap().movies, 4);
    assert_eq!(store.vod_categories(VodKind::Movie).unwrap().len(), 2);
}

#[test]
fn vod_huge_string_is_rejected() {
    fn p(path: &str) -> Vec<u8> {
        if path.contains("get_vod_categories") {
            return ok("[]");
        }
        if path.contains("get_vod_streams") {
            let mut body = br#"[{"name":"A","stream_id":1,"plot":""#.to_vec();
            body.extend(std::iter::repeat_n(b'x', 5 * 1024 * 1024));
            body.extend_from_slice(br#""}]"#);
            let mut r = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len()).into_bytes();
            r.extend(body);
            return r;
        }
        not_found()
    }
    let port = server(p);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let err = store.import_vod_with(&format!("http://127.0.0.1:{port}{URL}"), &limits()).unwrap_err().to_string();
    assert!(err.contains("zu langen Text"), "{err}");
}

#[test]
#[ignore]
fn vod_perf() {
    static BODY: std::sync::OnceLock<Vec<u8>> = std::sync::OnceLock::new();
    let items: Vec<String> = (0..300_000)
        .map(|i| format!(r#"{{"name":"DE - Film Nummer {i} Teil {}","stream_id":{i},"stream_icon":"http://img.example/{i}.jpg","rating":"7.1","category_id":"{}","container_extension":"mkv"}}"#, i % 7, i % 300))
        .collect();
    BODY.set(format!("[{}]", items.join(",")).into_bytes()).ok();
    fn p(path: &str) -> Vec<u8> {
        if path.contains("get_vod_categories") {
            let c: Vec<String> = (0..300).map(|i| format!(r#"{{"category_id":"{i}","category_name":"Kategorie {i}"}}"#)).collect();
            return ok(&format!("[{}]", c.join(",")));
        }
        if path.contains("get_vod_streams") {
            let b = BODY.get().unwrap();
            let mut r = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", b.len()).into_bytes();
            r.extend_from_slice(b);
            return r;
        }
        if path.contains("get_series_categories") || path.contains("get_series") {
            return ok("[]");
        }
        not_found()
    }
    let port = server(p);
    let (_d, path) = tmp_db();
    let store = PlaylistStore::new(path).unwrap();
    let t = std::time::Instant::now();
    let s = store.import_vod_with(&format!("http://127.0.0.1:{port}{URL}"), &FetchLimits::default()).unwrap();
    eprintln!("{} MB, {} Filme in {:?}", BODY.get().unwrap().len() / 1_000_000, s.movies, t.elapsed());
    let t = std::time::Instant::now();
    let r = store.vod_search(VodKind::Movie, "nummer 12345".into(), None, vec![], 100).unwrap();
    eprintln!("Suche: {} Treffer in {:?}", r.len(), t.elapsed());
    let t = std::time::Instant::now();
    let r = store.vod_search(VodKind::Movie, "gibtsnicht".into(), None, vec![], 100).unwrap();
    eprintln!("Suche ohne Treffer: {} in {:?}", r.len(), t.elapsed());
    let t = std::time::Instant::now();
    let c = store.vod_categories(VodKind::Movie).unwrap();
    let page = store.vod_items(VodKind::Movie, Some(c[5].name.clone()), vec![], VodSort::Name, 0, 200).unwrap();
    eprintln!("Kategorien + Seite: {} / {} in {:?}", c.len(), page.len(), t.elapsed());
    for sort in [VodSort::Added, VodSort::Name, VodSort::Year, VodSort::Rating] {
        let t = std::time::Instant::now();
        let all = store.vod_items(VodKind::Movie, None, vec![], sort, 0, 3000).unwrap();
        eprintln!("Alle, {sort:?}: {} in {:?}", all.len(), t.elapsed());
    }
}

#[test]
fn protected_vod_categories_are_invisible_until_unlocked() {
    use iptv_core::pin::{pin_init, pin_lock, pin_set, pin_unlock, PinOutcome};
    let (tmp, store, url) = setup();
    pin_init(tmp.0.join("pin.json").to_string_lossy().to_string());
    store.import_vod_with(&url, &limits()).unwrap();
    let all = store.vod_items(VodKind::Movie, None, vec![], VodSort::Name, 0, 50).unwrap();
    assert!(!store.set_vod_category_protected(VodKind::Movie, "DE | Action".into(), true).unwrap(), "ohne PIN keine Sperre");
    assert_eq!(pin_set("1357".into(), None), PinOutcome::Ok);
    assert!(store.set_vod_category_protected(VodKind::Movie, "DE | Action".into(), true).unwrap());
    assert_eq!(store.protected_vod_categories(VodKind::Movie).unwrap(), vec!["DE | Action".to_string()]);
    assert!(store.protected_vod_categories(VodKind::Series).unwrap().is_empty());
    let favourite = all.iter().find(|i| i.category.as_deref() == Some("DE | Action")).unwrap().clone();
    store.vod_set_favorite(favourite.clone(), true).unwrap();
    assert_eq!(store.vod_items(VodKind::Movie, None, vec![], VodSort::Name, 0, 50).unwrap().len(), all.len());
    pin_lock();
    let shown = store.vod_items(VodKind::Movie, None, vec![], VodSort::Name, 0, 50).unwrap();
    assert!(shown.len() < all.len() && shown.iter().all(|i| i.category.as_deref() != Some("DE | Action")));
    assert!(store.vod_items(VodKind::Movie, Some("DE | Action".into()), vec![], VodSort::Name, 0, 50).unwrap().is_empty());
    assert!(!store.vod_categories(VodKind::Movie).unwrap().iter().any(|c| c.name == "DE | Action"));
    assert!(store.vod_search(VodKind::Movie, "Pate".into(), None, vec![], 50).unwrap().is_empty());
    assert!(store.vod_search(VodKind::Movie, "Pate".into(), Some("DE | Action".into()), vec![], 50).unwrap().is_empty());
    assert!(store.vod_favorites(VodKind::Movie).unwrap().is_empty());
    assert!(!store.set_vod_category_protected(VodKind::Movie, "DE | Komödie".into(), true).unwrap());
    assert_eq!(pin_unlock("1357".into()), PinOutcome::Ok);
    assert_eq!(store.vod_favorites(VodKind::Movie).unwrap().len(), 1);
    assert_eq!(store.vod_search(VodKind::Movie, "Pate".into(), None, vec![], 50).unwrap().len(), 1);
}
