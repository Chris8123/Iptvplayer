use std::io::{Read, Write};
use std::net::TcpListener;
use std::thread;
use std::time::Duration;

use iptv_core::net::FetchLimits;
use iptv_core::pin::{pin_export, pin_restore, pin_init, pin_reload, pin_is_set, pin_lock, pin_remove, pin_set, pin_unlock, pin_unlocked, PinOutcome};
use iptv_core::store::{ChannelPrefs, LastPlayed, PlaylistStore, Reminder};

const M3U: &str = "#EXTM3U\n\
#EXTINF:-1 group-title=\"Allgemein\",Eins\nhttp://h.example/live/1.ts\n\
#EXTINF:-1 group-title=\"Allgemein\",Zwei\nhttp://h.example/live/2.ts\n\
#EXTINF:-1 group-title=\"Allgemein\",Doppelt\nhttp://h.example/live/9.ts\n\
#EXTINF:-1 group-title=\"18+\",Nacht\nhttp://h.example/live/9.ts\n\
#EXTINF:-1 group-title=\"18+\",Spaet\nhttp://h.example/live/10.ts\n\
#EXTINF:-1,Ohne Gruppe\nhttp://h.example/live/11.ts\n";

fn serve() -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            thread::spawn(move || {
                let mut buf = [0u8; 4096];
                let _ = s.read(&mut buf);
                let _ = s.write_all(format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{M3U}", M3U.len()).as_bytes());
            });
        }
    });
    port
}

fn names(v: Vec<iptv_core::Channel>) -> Vec<String> {
    v.into_iter().map(|c| c.name).collect()
}

fn fav(store: &PlaylistStore, url: &str) {
    store.set_channel_prefs(url.into(), ChannelPrefs { favorite: true, ..Default::default() }).unwrap();
}

#[test]
fn protected_content_is_invisible_until_unlocked() {
    let dir = std::env::temp_dir().join(format!("iptv-pin-it-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let pin_file = dir.join("pin.json").to_string_lossy().to_string();
    pin_init(pin_file.clone());
    pin_init(pin_file.clone());
    let store = PlaylistStore::new(dir.join("pl.db").to_string_lossy().to_string()).unwrap();
    let url = format!("http://127.0.0.1:{}/get.php", serve());
    let limits = FetchLimits { total_timeout: Duration::from_secs(5), ..FetchLimits::default() };
    store.import_with(&url, &limits).unwrap();

    assert!(!store.set_group_protected(Some("18+".into()), true).unwrap(), "ohne PIN keine Sperre");
    assert_eq!(pin_set("1234".into(), None), PinOutcome::Ok);
    assert!(store.set_group_protected(Some("18+".into()), true).unwrap());
    assert!(store.set_channel_protected("http://h.example/live/2.ts".into(), true).unwrap());
    assert!(store.group_protected(Some("18+".into())));
    assert_eq!(store.protected_group_names().unwrap(), vec!["18+".to_string()]);

    for u in ["1", "2", "9", "10", "11"] {
        fav(&store, &format!("http://h.example/live/{u}.ts"));
        store.add_recent(format!("http://h.example/live/{u}.ts")).unwrap();
    }
    store.set_last_played(LastPlayed { url: "http://h.example/live/10.ts".into(), group: Some("18+".into()), from_favorites: false }).unwrap();
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64 + 600;
    for u in ["2", "11"] {
        store
            .add_reminder(Reminder { url: format!("http://h.example/live/{u}.ts"), channel: format!("K{u}"), title: "T".into(), start: now, stop: now + 60 })
            .unwrap();
    }
    store.add_watch_time(20_000, "Zwei".into(), 100).unwrap();
    store.add_watch_time(20_000, "Eins".into(), 10).unwrap();

    assert_eq!(store.groups().unwrap().len(), 3);
    assert_eq!(names(store.channels(Some("18+".into()), 0, 50).unwrap()).len(), 2);
    assert_eq!(store.watch_stats(20_000).unwrap().favourite.as_deref(), Some("Eins"));

    pin_lock();
    assert!(!pin_unlocked() && pin_is_set());
    let groups = store.groups().unwrap();
    assert_eq!(groups.iter().map(|g| (g.name.clone(), g.channel_count)).collect::<Vec<_>>(), vec![(Some("Allgemein".into()), 1), (None, 1)]);
    assert!(store.channels(Some("18+".into()), 0, 50).unwrap().is_empty());
    assert_eq!(names(store.channels(Some("Allgemein".into()), 0, 50).unwrap()), vec!["Eins"]);
    assert_eq!(names(store.favorites().unwrap()), vec!["Eins", "Ohne Gruppe"]);
    assert_eq!(names(store.recent_channels().unwrap()), vec!["Ohne Gruppe", "Eins"]);
    assert!(store.channel_by_url("http://h.example/live/10.ts".into()).unwrap().is_none());
    assert!(store.channel_by_url("http://h.example/live/9.ts".into()).unwrap().is_none());
    assert!(store.channel_by_url("http://h.example/live/1.ts".into()).unwrap().is_some());
    assert!(store.last_played().unwrap().is_none());
    assert!(store.find_channel("Nacht".into(), vec![Some("18+".into()), Some("Allgemein".into())]).unwrap().is_none());
    assert!(store.find_channel("Eins".into(), vec![Some("Allgemein".into())]).unwrap().is_some());
    assert_eq!(store.reminders().unwrap().len(), 1);
    assert_eq!(store.watch_stats(20_000).unwrap().favourite.as_deref(), Some("Eins"));
    store.add_watch_time(20_000, "Nacht".into(), 100).unwrap();
    assert!(!store.set_group_protected(Some("Allgemein".into()), true).unwrap(), "gesperrt: keine Änderung");
    assert!(store.protected_group_names().unwrap().is_empty());
    assert!(store.take_due_reminders(now - 10, 3600).unwrap().len() == 1);
    assert_eq!(store.reminders().unwrap().len(), 0);

    assert!(matches!(pin_unlock("0000".into()), PinOutcome::Wrong { tries_left: 2 }));
    assert!(!pin_unlocked());
    assert_eq!(pin_unlock("1234".into()), PinOutcome::Ok);
    assert_eq!(store.groups().unwrap().len(), 3);
    assert_eq!(store.channels(Some("18+".into()), 0, 50).unwrap().len(), 2);
    assert_eq!(store.favorites().unwrap().len(), 5);
    assert!(store.last_played().unwrap().is_some());
    assert_eq!(store.reminders().unwrap().len(), 1, "geschütztes Reminder bleibt erhalten");
    assert_eq!(store.watch_stats(20_000).unwrap().favourite.as_deref(), Some("Eins"), "geschützte Sender werden nie protokolliert");

    let reopened = PlaylistStore::new(dir.join("pl.db").to_string_lossy().to_string()).unwrap();
    pin_reload(pin_file.clone());
    assert!(reopened.groups().unwrap().len() == 2, "nach Neustart gesperrt");

    assert_eq!(pin_unlock("1234".into()), PinOutcome::Ok);
    assert!(store.set_group_protected(Some("18+".into()), false).unwrap());
    pin_lock();
    assert_eq!(store.groups().unwrap().len(), 3);
    assert_eq!(pin_unlock("1234".into()), PinOutcome::Ok);
    assert_eq!(pin_remove("1234".into()), PinOutcome::Ok);
    assert_eq!(store.groups().unwrap().len(), 3);
    assert_eq!(pin_set("4321".into(), None), PinOutcome::Ok);
    assert!(store.protected_group_names().unwrap().is_empty(), "alte Sperren gelten nach neuer PIN nicht");
    assert!(!store.channel_protected("http://h.example/live/2.ts".into()));
    assert!(store.set_group_protected(Some("18+".into()), true).unwrap());
    assert!(store.set_channel_protected("http://h.example/live/2.ts".into(), true).unwrap());
    let data = store.export_user_data().unwrap();
    let saved_pin = pin_export();
    assert_eq!(data.protect_groups, vec!["18+".to_string()]);
    assert_eq!(data.protect_channels, vec!["http://h.example/live/2.ts".to_string()]);
    assert_eq!(pin_remove("4321".into()), PinOutcome::Ok);
    assert!(pin_export().is_none());

    let fresh = PlaylistStore::new(dir.join("fresh.db").to_string_lossy().to_string()).unwrap();
    fresh.import_with(&url, &limits).unwrap();
    assert!(pin_restore(saved_pin.clone()));
    assert!(!pin_restore(saved_pin), "vorhandene PIN wird nicht überschrieben");
    fresh.import_user_data(data).unwrap();
    assert!(pin_is_set() && !pin_unlocked());
    assert_eq!(fresh.groups().unwrap().len(), 2, "nach Wiederherstellung gesperrt");
    assert!(fresh.channel_by_url("http://h.example/live/2.ts".into()).unwrap().is_none());
    assert_eq!(pin_unlock("4321".into()), PinOutcome::Ok);
    assert_eq!(fresh.groups().unwrap().len(), 3);
    assert!(fresh.channel_protected("http://h.example/live/2.ts".into()));
    let _ = std::fs::remove_dir_all(&dir);
}
