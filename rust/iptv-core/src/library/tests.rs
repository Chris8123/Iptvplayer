use super::*;
use rusqlite::params;

struct Fixture {
    dir: PathBuf,
    stores: Vec<Arc<PlaylistStore>>,
}

const A: &str = "#EXTM3U\n\
#EXTINF:-1 tvg-id=\"rtl.de\" group-title=\"DE| Sport\",RTL\nhttp://a.example/1.ts\n\
#EXTINF:-1 tvg-id=\"7\" group-title=\"DE| Sport\",Sport 1\nhttp://same.example/x.ts\n\
#EXTINF:-1,Ohne\nhttp://a.example/3.ts\n";
const B: &str = "#EXTM3U\n\
#EXTINF:-1 tvg-id=\"rtl.de\" group-title=\"DE| Sport\",RTL HD\nhttp://same.example/x.ts\n\
#EXTINF:-1 tvg-id=\"7\" tvg-chno=\"900\" group-title=\"Kino\",Sport 1 plus\nhttp://b.example/2.ts\n";

impl Fixture {
    fn new(name: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("iptv-lib-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let stores = [A, B]
            .iter()
            .enumerate()
            .map(|(i, text)| {
                let list = dir.join(format!("{i}.m3u"));
                std::fs::write(&list, text).unwrap();
                let s = PlaylistStore::new(dir.join(format!("{i}.db")).to_string_lossy().into_owned()).unwrap();
                s.import_file(std::fs::File::open(list).unwrap(), 1 << 20).unwrap();
                Arc::new(s)
            })
            .collect();
        Self { dir, stores }
    }

    fn state(&self) -> String {
        self.dir.join("all.json").to_string_lossy().into_owned()
    }

    fn open(&self, names: [&str; 2], combined: bool) -> PlaylistLibrary {
        let members = names.iter().zip(&self.stores).enumerate().map(|(i, (n, s))| LibraryMember { id: i as u32 + 1, name: n.to_string(), store: s.clone() });
        PlaylistLibrary::new(members.collect(), 1, combined, self.state()).unwrap()
    }
}

fn g(label: &str, raw: &str) -> Option<String> {
    Some(join(label, raw))
}

fn urls(list: &[Channel]) -> Vec<&str> {
    list.iter().map(|c| c.url.as_str()).collect()
}

#[test]
fn groups_stay_separate_and_channels_know_their_playlist() {
    let f = Fixture::new("groups");
    let l = f.open(["ON", "Zwei"], true);
    let names: Vec<_> = l.groups().unwrap().into_iter().map(|g| g.name).collect();
    assert_eq!(names, [g("ON", "DE| Sport"), g("ON", ""), g("Zwei", "DE| Sport"), g("Zwei", "Kino")]);
    let a = l.channels(g("ON", "DE| Sport"), 0, 100).unwrap();
    let b = l.channels(g("Zwei", "DE| Sport"), 0, 100).unwrap();
    assert_eq!(urls(&a), ["1|http://a.example/1.ts", "1|http://same.example/x.ts"]);
    assert_eq!(urls(&b), ["2|http://same.example/x.ts"]);
    assert_eq!(a[0].group, g("ON", "DE| Sport"));
    assert_eq!(l.origin(b[0].url.clone()).unwrap(), Origin { playlist: 2, value: "http://same.example/x.ts".into() });
    assert_eq!(l.channels(g("ON", ""), 0, 100).unwrap().len(), 1);
    assert_eq!(l.summary().unwrap().unwrap().live_channels, 5);
    assert_eq!(l.channel_by_url(b[0].url.clone()).unwrap().unwrap().name, "RTL HD");

    let d = crate::display::display_name(names[0].clone().unwrap());
    assert_eq!((d.name.as_str(), d.country.as_deref()), ("Sport", Some("DE")));
    let empty = crate::display::display_name(names[1].clone().unwrap());
    assert_eq!((empty.name, empty.playlist.as_deref()), (no_group(), Some("ON")));
}

#[test]
fn single_mode_is_unchanged() {
    let f = Fixture::new("single");
    let l = f.open(["ON", "Zwei"], false);
    assert!(!l.is_combined());
    assert_eq!(l.groups().unwrap(), f.stores[0].groups().unwrap());
    let c = l.channels(Some("DE| Sport".into()), 0, 10).unwrap();
    assert_eq!(c, f.stores[0].channels(Some("DE| Sport".into()), 0, 10).unwrap());
    assert_eq!(l.origin("a|b".into()).unwrap(), Origin { playlist: 1, value: "a|b".into() });
    let one = LibraryMember { id: 5, name: "x".into(), store: f.stores[0].clone() };
    assert!(!PlaylistLibrary::new(vec![one], 5, true, f.state()).unwrap().is_combined());
    assert!(PlaylistLibrary::new(Vec::new(), 1, true, f.state()).is_err());
}

#[test]
fn same_address_in_two_playlists_does_not_mix() {
    let f = Fixture::new("same");
    let l = f.open(["ON", "Zwei"], true);
    let fav = ChannelPrefs { favorite: true, audio_delay_ms: 120, ..Default::default() };
    l.set_channel_prefs("2|http://same.example/x.ts".into(), fav.clone()).unwrap();
    assert_eq!(l.channel_prefs("2|http://same.example/x.ts".into()).unwrap(), fav);
    assert_eq!(l.channel_prefs("1|http://same.example/x.ts".into()).unwrap(), ChannelPrefs::default());
    assert_eq!(f.stores[0].favorites_count().unwrap(), 0);
    assert_eq!(f.stores[1].favorites().unwrap()[0].url, "http://same.example/x.ts");
}

#[test]
fn favorites_are_shared_sorted_and_survive_switching() {
    let f = Fixture::new("fav");
    let fav = ChannelPrefs { favorite: true, ..Default::default() };
    f.stores[0].set_channel_prefs("http://a.example/1.ts".into(), fav.clone()).unwrap();
    let l = f.open(["ON", "Zwei"], true);
    l.set_channel_prefs("2|http://b.example/2.ts".into(), fav.clone()).unwrap();
    l.set_channel_prefs("1|http://a.example/3.ts".into(), fav).unwrap();
    assert_eq!(l.favorites_count().unwrap(), 3);
    let order = ["1|http://a.example/3.ts", "2|http://b.example/2.ts", "1|http://a.example/1.ts"];
    l.reorder_favorites(order.iter().map(|s| s.to_string()).collect()).unwrap();
    assert_eq!(urls(&f.open(["Neuer Name", "Zwei"], true).favorites().unwrap()), order);
    assert_eq!(urls(&f.open(["ON", "Zwei"], false).favorites().unwrap()), ["http://a.example/3.ts", "http://a.example/1.ts"]);
    assert_eq!(l.remove_favorites(vec![order[1].into(), order[2].into()]).unwrap(), 2);
    assert_eq!(urls(&l.favorites().unwrap()), [order[0]]);
}

#[test]
fn history_and_last_channel_span_playlists() {
    let f = Fixture::new("recent");
    f.stores[0].add_recent("http://a.example/3.ts".into()).unwrap();
    let l = f.open(["ON", "Zwei"], true);
    for u in ["1|http://a.example/1.ts", "2|http://b.example/2.ts", "1|http://same.example/x.ts"] {
        l.add_recent(u.into()).unwrap();
    }
    let shown = l.recent_channels().unwrap();
    assert_eq!(urls(&shown), ["1|http://same.example/x.ts", "2|http://b.example/2.ts", "1|http://a.example/1.ts", "1|http://a.example/3.ts"]);
    assert_eq!(l.recent_count().unwrap(), 4);
    let last = LastPlayed { url: "2|http://b.example/2.ts".into(), group: g("Zwei", "Kino"), from_favorites: false };
    l.set_last_played(last.clone()).unwrap();
    assert_eq!(f.open(["ON", "Zwei"], true).last_played().unwrap(), Some(last));
    assert_eq!(f.stores[1].last_played().unwrap().unwrap().group.as_deref(), Some("Kino"));
    l.clear_recent().unwrap();
    assert!(l.recent_channels().unwrap().is_empty() && f.stores[0].recent_count().unwrap() == 0);
}

#[test]
fn order_numbers_and_search_work_across_playlists() {
    let f = Fixture::new("find");
    let l = f.open(["ON", "Zwei"], true);
    l.set_group_order(vec![join("Zwei", "Kino"), join("ON", "DE| Sport")]).unwrap();
    let l = f.open(["Umbenannt", "Zwei"], true);
    let groups = l.groups().unwrap();
    let names: Vec<_> = groups.iter().map(|g| g.name.clone()).collect();
    assert_eq!(names, [g("Zwei", "Kino"), g("Umbenannt", "DE| Sport"), g("Umbenannt", ""), g("Zwei", "DE| Sport")]);
    let counts: Vec<u32> = groups.iter().map(|g| g.channel_count).collect();
    let at = |n| l.locate_number(n, names.clone(), counts.clone()).unwrap().map(|p| (p.group_index, p.index));
    assert_eq!((at(900), at(2), at(3), at(5), at(6)), (Some((0, 0)), Some((1, 0)), Some((1, 1)), Some((3, 0)), None));
    assert_eq!(at(1), None, "Platz gehört dem Sender mit eigener Nummer 900");
    let find = |q: &str| l.find_channel(q.into(), names.clone()).unwrap().map(|p| (p.group_index, p.index));
    assert_eq!((find("Sport 1"), find("sport 1 plus"), find("gibtsnicht")), (Some((1, 1)), Some((0, 0)), None));
    let hits = l.search_channels("sport".into(), vec![join("Umbenannt", "DE| Sport")], 10).unwrap();
    assert_eq!(urls(&hits), ["2|http://b.example/2.ts"]);
    assert_eq!(l.search_channels("rtl".into(), Vec::new(), 1).unwrap().len(), 1);
}

#[test]
fn hidden_groups_belong_to_one_playlist() {
    let f = Fixture::new("hidden");
    let v: Vec<Arc<GroupVisibility>> =
        (0..2).map(|i| Arc::new(GroupVisibility::new(f.dir.join(format!("{i}.txt")).to_string_lossy().into_owned()))).collect();
    let open = |combined| {
        let members = v.iter().enumerate().map(|(i, v)| VisibilityMember { id: i as u32 + 1, name: format!("P{i}"), visibility: v.clone() });
        LibraryVisibility::new(members.collect(), 2, combined).unwrap()
    };
    open(true).set_hidden_many(vec![g("P0", "DE| Sport"), g("P1", ""), g("fremd", "x"), None], true).unwrap();
    assert_eq!((v[0].hidden_groups(), v[1].hidden_groups()), (vec!["DE| Sport".to_string()], vec![String::new()]));
    assert_eq!(open(true).hidden_groups(), [join("P0", "DE| Sport"), join("P1", "")]);
    assert_eq!(open(false).hidden_groups(), [""]);
}

#[test]
fn guide_uses_own_data_first_and_never_mixes_numeric_ids() {
    let f = Fixture::new("epg");
    let add = |i: usize, ch: &str, title: &str| {
        f.stores[i].lock_epg().execute("INSERT INTO epg (channel, start, stop, title) VALUES (?1, 100, 200, ?2)", params![ch, title]).unwrap();
    };
    add(1, "rtl.de", "Nachrichten");
    add(1, "7", "Falsch");
    let l = f.open(["ON", "Zwei"], true);
    let ids = vec!["1|rtl.de".to_string(), "1|7".into(), "2|7".into(), "kaputt".into()];
    let title = |n: &NowNext| n.current.as_ref().map(|p| p.title.clone());
    let got: Vec<_> = l.now_next(ids.clone(), 150).unwrap();
    assert_eq!(got.iter().map(|n| n.tvg_id.clone()).collect::<Vec<_>>(), ids);
    assert_eq!(got.iter().map(title).collect::<Vec<_>>(), [Some("Nachrichten".into()), None, Some("Falsch".into()), None]);
    add(0, "rtl.de", "Eigenes");
    assert_eq!(title(&l.now_next(vec!["1|rtl.de".into()], 150).unwrap()[0]).as_deref(), Some("Eigenes"));
    assert_eq!(l.programmes("1|RTL.de".into(), 0, 300).unwrap()[0].title, "Eigenes");
    assert!(l.programmes("1|7".into(), 0, 300).unwrap().is_empty());
}

fn movie(s: &PlaylistStore, id: i64, name: &str, year: Option<i64>, added: Option<i64>) {
    s.lock_vod()
        .execute(
            "INSERT INTO vitem (kind, ext_id, cat, name, search, year, added, ext) VALUES (0, ?1, (SELECT id FROM vcat LIMIT 1), ?2, ?3, ?4, ?5, 'http://v.example/m.mp4')",
            params![id.to_string(), name, search_key(name), year, added],
        )
        .unwrap();
}

#[test]
fn films_are_merged_in_order_and_keep_their_playlist() {
    let f = Fixture::new("vod");
    for s in &f.stores {
        s.lock_vod().execute("INSERT INTO vcat (kind, ext_id, name) VALUES (0, '1', 'Neu')", []).unwrap();
    }
    movie(&f.stores[0], 1, "Alpha", Some(2000), Some(10));
    movie(&f.stores[0], 2, "Gamma", None, Some(40));
    movie(&f.stores[1], 1, "Beta", Some(2020), Some(30));
    movie(&f.stores[1], 3, "Delta", Some(1990), None);
    let l = f.open(["ON", "Zwei"], true);
    let names = |sort, offset, limit| -> Vec<String> {
        l.vod_items(VodKind::Movie, None, Vec::new(), sort, offset, limit).unwrap().into_iter().map(|i| i.name).collect()
    };
    assert_eq!(names(VodSort::Name, 0, 10), ["Alpha", "Beta", "Delta", "Gamma"]);
    assert_eq!(names(VodSort::Added, 0, 10), ["Gamma", "Beta", "Alpha", "Delta"]);
    assert_eq!(names(VodSort::Year, 0, 10), ["Beta", "Alpha", "Delta", "Gamma"]);
    assert_eq!([names(VodSort::Name, 0, 3), names(VodSort::Name, 3, 3), names(VodSort::Name, 6, 3)].concat(), names(VodSort::Name, 0, 10));
    assert_eq!(l.vod_items(VodKind::Movie, None, vec![join("ON", "Neu")], VodSort::Name, 0, 10).unwrap().len(), 2);
    assert_eq!(l.vod_categories(VodKind::Movie).unwrap().iter().map(|c| c.name.clone()).collect::<Vec<_>>(), [join("ON", "Neu"), join("Zwei", "Neu")]);

    let beta = l.vod_search(VodKind::Movie, "beta".into(), None, Vec::new(), 10).unwrap().remove(0);
    assert_eq!((beta.id.as_str(), beta.url.as_deref()), ("2|1", Some("2|http://v.example/m.mp4")));
    l.vod_set_favorite(beta.clone(), true).unwrap();
    assert!(l.vod_is_favorite(VodKind::Movie, "2|1".into()).unwrap() && !l.vod_is_favorite(VodKind::Movie, "1|1".into()).unwrap());
    assert_eq!(l.vod_favorites(VodKind::Movie).unwrap(), std::slice::from_ref(&beta));
    assert_eq!(f.stores[1].vod_favorites(VodKind::Movie).unwrap()[0].category.as_deref(), Some("Neu"));
    l.vod_save_progress(beta.clone(), None, 60_000, 600_000, None).unwrap();
    assert_eq!(l.vod_continue(10).unwrap()[0].item, beta);
    assert_eq!(l.vod_positions(vec!["m:2|1".into(), "m:1|1".into()]).unwrap().iter().map(|p| p.key.as_str()).collect::<Vec<_>>(), ["m:2|1"]);
    l.vod_forget_progress(VodKind::Movie, "2|1".into()).unwrap();
    assert!(l.vod_continue(10).unwrap().is_empty());
}

#[test]
fn hostile_names_cannot_reach_another_playlist() {
    let f = Fixture::new("hostile");
    let l = f.open(["ON", "ON"], true);
    let names: Vec<_> = l.groups().unwrap().into_iter().filter_map(|g| g.name).collect();
    assert!(names[0].starts_with("ON ›") && names[3].starts_with("ON (2) ›"));
    let trick = format!("ON{SEPARATOR}ON (2)");
    let l = f.open([&trick, "ON (2)"], true);
    let first = l.groups().unwrap()[0].name.clone();
    assert_eq!(urls(&l.channels(first, 0, 1).unwrap()), ["1|http://a.example/1.ts"]);
    assert_eq!(split_label(&join("A", &join("B", "x"))), Some(("A", join("B", "x").as_str())));
    for bad in ["", "http://a.example/1.ts", "9|http://a.example/1.ts", "|x", "-1|x", "99999999999|x"] {
        assert!(l.origin(bad.into()).is_err() && l.channel_prefs(bad.into()).is_err(), "{bad}");
        assert!(l.set_channel_prefs(bad.into(), ChannelPrefs { favorite: true, ..Default::default() }).is_err());
        assert!(l.channel_protected(bad.into()), "Unbekanntes gilt als geschützt");
    }
    assert!(l.group_protected(None) && l.group_protected(Some("x".into())));
    assert!(crate::player::prepare_stream("1|http://a.example/1.ts".into(), String::new(), None, None).is_err());
    let foreign = Episode { id: "1|5".into(), season: 1, number: 1, title: String::new(), plot: None, duration_secs: None, image: None, url: "1|http://x.example/e".into() };
    let item = VodItem { kind: VodKind::Series, id: "2|1".into(), name: "s".into(), poster: None, year: None, rating: None, category: None, plot: None, url: None };
    assert!(l.vod_save_progress(item, Some(foreign), 1, 2, None).is_err());
}

#[test]
fn state_file_may_be_broken_and_is_cleaned_on_delete() {
    let f = Fixture::new("state");
    for bad in [&b"{kaputt"[..], b"[]", b"{\"favorites\":5}", b"\xff"] {
        std::fs::write(f.state(), bad).unwrap();
        assert_eq!(f.open(["ON", "Zwei"], true).groups().unwrap().len(), 4);
    }
    let l = f.open(["ON", "Zwei"], true);
    l.add_recent("1|http://a.example/1.ts".into()).unwrap();
    l.add_recent("2|http://b.example/2.ts".into()).unwrap();
    l.set_group_order(vec![join("Zwei", "Kino")]).unwrap();
    l.set_last_played(LastPlayed { url: "2|http://b.example/2.ts".into(), group: None, from_favorites: true }).unwrap();
    library_forget(f.state(), 2).unwrap();
    let text = std::fs::read_to_string(f.state()).unwrap();
    assert!(!text.contains("b.example") && !text.contains("Kino") && text.contains("a.example") && text.contains("\"last\":null"));
    library_forget(f.dir.join("fehlt.json").to_string_lossy().into_owned(), 2).unwrap();
}

#[test]
fn reminders_and_watch_time_are_combined() {
    let f = Fixture::new("rem");
    let l = f.open(["ON", "Zwei"], true);
    let at = crate::store::now() as i64 + 3600;
    let r = |url: &str, start| Reminder { url: url.into(), channel: "RTL".into(), title: "x".into(), start, stop: start + 60 };
    assert!(l.add_reminder(r("2|http://b.example/2.ts", at)).unwrap() && l.add_reminder(r("1|http://a.example/1.ts", at + 5)).unwrap());
    assert_eq!(l.reminders().unwrap().iter().map(|r| r.url.as_str()).collect::<Vec<_>>(), ["2|http://b.example/2.ts", "1|http://a.example/1.ts"]);
    l.remove_reminder("1|http://a.example/1.ts".into(), at + 5).unwrap();
    assert_eq!(l.take_due_reminders(at, 0).unwrap().len(), 1);
    assert!(l.reminders().unwrap().is_empty());
    f.stores[1].add_watch_time(10, "RTL".into(), 30).unwrap();
    l.add_watch_time(10, "Arte".into(), 30).unwrap();
    assert_eq!(l.watch_stats(10).unwrap(), WatchStats { today_secs: 60, favourite: Some("Arte".into()) });
}

#[test]
fn pin_hides_protected_content_of_every_playlist() {
    use crate::pin::{pin_lock, pin_remove, pin_set, pin_unlock, PinOutcome};
    let _guard = crate::pin::test_lock();
    let f = Fixture::new("pin");
    crate::pin::test_reset(&f.dir.join("pin.json").to_string_lossy());
    let l = f.open(["ON", "Zwei"], true);
    assert!(!l.set_group_protected(g("Zwei", "Kino"), true).unwrap());
    assert_eq!(pin_set("1234".into(), None), PinOutcome::Ok);
    assert!(l.set_group_protected(g("Zwei", "Kino"), true).unwrap());
    assert!(l.set_channel_protected("1|http://a.example/1.ts".into(), true).unwrap());
    assert_eq!(l.protected_group_names().unwrap(), [join("Zwei", "Kino")]);
    assert!(l.group_protected(g("Zwei", "Kino")) && !l.group_protected(g("ON", "Kino")));
    l.set_channel_prefs("2|http://b.example/2.ts".into(), ChannelPrefs { favorite: true, ..Default::default() }).unwrap();
    l.add_recent("2|http://b.example/2.ts".into()).unwrap();
    f.stores[0].add_watch_time(10, "Sport 1 plus".into(), 30).unwrap();
    pin_lock();
    assert!(!l.groups().unwrap().iter().any(|x| x.name == g("Zwei", "Kino")));
    assert!(l.channels(g("Zwei", "Kino"), 0, 10).unwrap().is_empty());
    assert!(l.favorites().unwrap().is_empty() && l.favorites_count().unwrap() == 0 && l.recent_channels().unwrap().is_empty());
    assert!(l.search_channels("plus".into(), Vec::new(), 10).unwrap().is_empty());
    assert!(l.find_channel("Sport 1 plus".into(), vec![g("Zwei", "Kino")]).unwrap().is_none());
    assert!(l.locate_number(900, vec![g("Zwei", "Kino")], vec![1]).unwrap().is_none_or(|p| p.index == 0));
    assert!(l.protected_group_names().unwrap().is_empty() && l.channel_by_url("1|http://a.example/1.ts".into()).unwrap().is_none());
    l.add_watch_time(10, "RTL".into(), 30).unwrap();
    assert_eq!(l.watch_stats(10).unwrap(), WatchStats { today_secs: 30, favourite: None });
    assert_eq!(pin_unlock("1234".into()), PinOutcome::Ok);
    assert_eq!(l.favorites().unwrap().len(), 1);
    assert_eq!(pin_remove("1234".into()), PinOutcome::Ok);
}

#[test]
fn standby_comes_from_another_playlist_and_respects_pin_and_hidden_groups() {
    use crate::pin::{pin_remove, pin_set, PinOutcome};
    let _guard = crate::pin::test_lock();
    let f = Fixture::new("standby");
    crate::pin::test_reset(&f.dir.join("pin.json").to_string_lossy());
    let l = f.open(["ON", "Zwei"], true);
    let rtl = "1|http://a.example/1.ts".to_string();
    assert_eq!(urls(&l.standby_channels(rtl.clone(), vec![]).unwrap()), ["2|http://same.example/x.ts"]);
    assert!(l.standby_channels("1|http://same.example/x.ts".into(), vec![]).unwrap().is_empty());
    assert!(l.standby_channels(rtl.clone(), vec![join("Zwei", "DE| Sport")]).unwrap().is_empty());
    assert_eq!(l.standby_channels(rtl.clone(), vec![join("ON", "DE| Sport")]).unwrap().len(), 1);
    assert!(f.open(["ON", "Zwei"], false).standby_channels("http://a.example/1.ts".into(), vec![]).unwrap().is_empty());
    assert!(l.standby_channels("http://a.example/1.ts".into(), vec![]).is_err());
    assert_eq!(pin_set("1234".into(), None), PinOutcome::Ok);
    assert!(f.stores[1].set_channel_protected("http://same.example/x.ts".into(), true).unwrap());
    assert!(l.standby_channels(rtl, vec![]).unwrap().is_empty());
    assert_eq!(pin_remove("1234".into()), PinOutcome::Ok);
}

#[test]
fn playlist_is_told_apart_from_the_group_name() {
    let d = crate::display::display_name(join("wohnzimmer", "VOD | German Netflix"));
    assert_eq!((d.playlist.as_deref(), d.name.as_str(), d.country.as_deref()), (Some("wohnzimmer"), "German Netflix", Some("VOD")));
    assert_eq!(plain_group(join("ON", "DE| Sport")), "DE| Sport");
    assert_eq!(plain_group(join("ON", "")), no_group());
    assert_eq!(plain_group("DE| Sport".into()), "DE| Sport");
}
