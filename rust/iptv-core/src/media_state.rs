use std::sync::{Arc, Mutex};

use rusqlite::{params, Connection, OptionalExtension};

use crate::lang::t;
use crate::media::MediaKind;
use crate::sanitize::clean_text;
use crate::store::open_or_recreate;
use crate::CoreError;

const MAX_HISTORY: i64 = 400;
const MAX_PLAYLISTS: i64 = 100;
const MAX_ITEMS: usize = 5000;
const MAX_NAME: usize = 80;
const MAX_PATH: usize = 2048;
const MAX_SOURCE: usize = 64;
const FINISHED_TAIL_MS: u64 = 30_000;

const SCHEMA: &str = "
PRAGMA foreign_keys = ON;
CREATE TABLE IF NOT EXISTS history (
    source TEXT NOT NULL,
    path TEXT NOT NULL,
    name TEXT NOT NULL,
    kind INTEGER NOT NULL,
    position_ms INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    updated INTEGER NOT NULL,
    PRIMARY KEY (source, path)
);
CREATE INDEX IF NOT EXISTS history_updated ON history (updated);
CREATE TABLE IF NOT EXISTS playlist (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS playlist_item (
    playlist INTEGER NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,
    pos INTEGER NOT NULL,
    source TEXT NOT NULL,
    path TEXT NOT NULL,
    name TEXT NOT NULL,
    kind INTEGER NOT NULL,
    PRIMARY KEY (playlist, pos)
);
";

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MediaRef {
    pub source: String,
    pub path: String,
    pub name: String,
    pub kind: MediaKind,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MediaProgress {
    pub item: MediaRef,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub updated: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MediaPlaylist {
    pub id: i64,
    pub name: String,
    pub count: u32,
}

fn db_err(e: rusqlite::Error) -> CoreError {
    CoreError::Database { message: e.to_string() }
}

fn bad(de: &str, en: &str) -> CoreError {
    CoreError::Media { message: t(de, en) }
}

fn kind_to_i(k: MediaKind) -> i64 {
    match k {
        MediaKind::Folder => 0,
        MediaKind::Video => 1,
        MediaKind::Audio => 2,
        MediaKind::Image => 3,
        MediaKind::Subtitle => 4,
        MediaKind::Other => 5,
    }
}

fn kind_from_i(i: i64) -> MediaKind {
    match i {
        0 => MediaKind::Folder,
        1 => MediaKind::Video,
        2 => MediaKind::Audio,
        3 => MediaKind::Image,
        4 => MediaKind::Subtitle,
        _ => MediaKind::Other,
    }
}

fn check_ref(r: &MediaRef) -> Result<MediaRef, CoreError> {
    let source = r.source.trim().to_string();
    if source.is_empty() || source.len() > MAX_SOURCE || !source.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') {
        return Err(bad("Ungültige Quelle", "Invalid source"));
    }
    if r.path.is_empty() || r.path.len() > MAX_PATH || r.path.chars().any(|c| c.is_control()) {
        return Err(bad("Ungültiger Pfad", "Invalid path"));
    }
    if matches!(r.kind, MediaKind::Folder | MediaKind::Other) {
        return Err(bad("Ungültiger Medientyp", "Invalid media type"));
    }
    Ok(MediaRef { source, path: r.path.clone(), name: clean_text(&r.name, 255), kind: r.kind })
}

#[derive(uniffi::Object)]
pub struct MediaLibrary {
    conn: Mutex<Connection>,
}

impl MediaLibrary {
    fn lock(&self) -> Result<std::sync::MutexGuard<'_, Connection>, CoreError> {
        self.conn.lock().map_err(|_| bad("Interner Fehler", "Internal error"))
    }
}

#[uniffi::export]
impl MediaLibrary {
    #[uniffi::constructor]
    pub fn new(path: String) -> Result<Arc<Self>, CoreError> {
        let conn = open_or_recreate(&path, SCHEMA, true)?;
        Ok(Arc::new(Self { conn: Mutex::new(conn) }))
    }

    pub fn save_position(&self, item: MediaRef, position_ms: u64, duration_ms: u64, now: u64) -> Result<(), CoreError> {
        let item = check_ref(&item)?;
        let c = self.lock()?;
        let finished = duration_ms > 0 && position_ms + FINISHED_TAIL_MS >= duration_ms;
        if finished || (position_ms < 5_000 && item.kind != MediaKind::Image) {
            c.execute("DELETE FROM history WHERE source = ?1 AND path = ?2", params![item.source, item.path]).map_err(db_err)?;
            return Ok(());
        }
        c.execute(
            "INSERT INTO history (source, path, name, kind, position_ms, duration_ms, updated) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(source, path) DO UPDATE SET name = ?3, kind = ?4, position_ms = ?5, duration_ms = ?6, updated = ?7",
            params![item.source, item.path, item.name, kind_to_i(item.kind), position_ms.min(i64::MAX as u64) as i64, duration_ms.min(i64::MAX as u64) as i64, now.min(i64::MAX as u64) as i64],
        )
        .map_err(db_err)?;
        c.execute(
            "DELETE FROM history WHERE rowid IN (SELECT rowid FROM history ORDER BY updated DESC LIMIT -1 OFFSET ?1)",
            params![MAX_HISTORY],
        )
        .map_err(db_err)?;
        Ok(())
    }

    pub fn position(&self, source: String, path: String) -> Result<Option<u64>, CoreError> {
        let c = self.lock()?;
        c.query_row("SELECT position_ms FROM history WHERE source = ?1 AND path = ?2", params![source, path], |r| r.get::<_, i64>(0))
            .optional()
            .map_err(db_err)
            .map(|o| o.map(|v| v.max(0) as u64))
    }

    pub fn recent(&self, limit: u32) -> Result<Vec<MediaProgress>, CoreError> {
        let c = self.lock()?;
        let mut st = c
            .prepare("SELECT source, path, name, kind, position_ms, duration_ms, updated FROM history ORDER BY updated DESC LIMIT ?1")
            .map_err(db_err)?;
        let rows = st
            .query_map(params![limit.min(200)], |r| {
                Ok(MediaProgress {
                    item: MediaRef { source: r.get(0)?, path: r.get(1)?, name: r.get(2)?, kind: kind_from_i(r.get(3)?) },
                    position_ms: r.get::<_, i64>(4)?.max(0) as u64,
                    duration_ms: r.get::<_, i64>(5)?.max(0) as u64,
                    updated: r.get::<_, i64>(6)?.max(0) as u64,
                })
            })
            .map_err(db_err)?;
        rows.collect::<Result<Vec<_>, _>>().map_err(db_err)
    }

    pub fn forget(&self, source: String, path: String) -> Result<(), CoreError> {
        self.lock()?.execute("DELETE FROM history WHERE source = ?1 AND path = ?2", params![source, path]).map_err(db_err)?;
        Ok(())
    }

    pub fn clear_history(&self) -> Result<(), CoreError> {
        self.lock()?.execute("DELETE FROM history", []).map_err(db_err)?;
        Ok(())
    }

    pub fn forget_source(&self, source: String) -> Result<(), CoreError> {
        let c = self.lock()?;
        c.execute("DELETE FROM history WHERE source = ?1", params![source]).map_err(db_err)?;
        c.execute("DELETE FROM playlist_item WHERE source = ?1", params![source]).map_err(db_err)?;
        Ok(())
    }

    pub fn playlist_create(&self, name: String, items: Vec<MediaRef>) -> Result<i64, CoreError> {
        let name = clean_text(&name, MAX_NAME);
        if name.is_empty() {
            return Err(bad("Der Name fehlt", "The name is missing"));
        }
        let mut c = self.lock()?;
        let count: i64 = c.query_row("SELECT COUNT(*) FROM playlist", [], |r| r.get(0)).map_err(db_err)?;
        if count >= MAX_PLAYLISTS {
            return Err(bad("Zu viele Wiedergabelisten", "Too many playlists"));
        }
        let tx = c.transaction().map_err(db_err)?;
        tx.execute("INSERT INTO playlist (name) VALUES (?1)", params![name]).map_err(db_err)?;
        let id = tx.last_insert_rowid();
        insert_items(&tx, id, &items)?;
        tx.commit().map_err(db_err)?;
        Ok(id)
    }

    pub fn playlist_replace(&self, id: i64, items: Vec<MediaRef>) -> Result<(), CoreError> {
        let mut c = self.lock()?;
        let tx = c.transaction().map_err(db_err)?;
        tx.execute("DELETE FROM playlist_item WHERE playlist = ?1", params![id]).map_err(db_err)?;
        insert_items(&tx, id, &items)?;
        tx.commit().map_err(db_err)?;
        Ok(())
    }

    pub fn playlist_rename(&self, id: i64, name: String) -> Result<(), CoreError> {
        let name = clean_text(&name, MAX_NAME);
        if name.is_empty() {
            return Err(bad("Der Name fehlt", "The name is missing"));
        }
        self.lock()?.execute("UPDATE playlist SET name = ?2 WHERE id = ?1", params![id, name]).map_err(db_err)?;
        Ok(())
    }

    pub fn playlist_delete(&self, id: i64) -> Result<(), CoreError> {
        self.lock()?.execute("DELETE FROM playlist WHERE id = ?1", params![id]).map_err(db_err)?;
        Ok(())
    }

    pub fn playlists(&self) -> Result<Vec<MediaPlaylist>, CoreError> {
        let c = self.lock()?;
        let mut st = c
            .prepare("SELECT p.id, p.name, (SELECT COUNT(*) FROM playlist_item i WHERE i.playlist = p.id) FROM playlist p ORDER BY p.id DESC")
            .map_err(db_err)?;
        let rows = st
            .query_map([], |r| Ok(MediaPlaylist { id: r.get(0)?, name: r.get(1)?, count: r.get::<_, i64>(2)?.max(0) as u32 }))
            .map_err(db_err)?;
        rows.collect::<Result<Vec<_>, _>>().map_err(db_err)
    }

    pub fn playlist_items(&self, id: i64) -> Result<Vec<MediaRef>, CoreError> {
        let c = self.lock()?;
        let mut st = c.prepare("SELECT source, path, name, kind FROM playlist_item WHERE playlist = ?1 ORDER BY pos").map_err(db_err)?;
        let rows = st
            .query_map(params![id], |r| Ok(MediaRef { source: r.get(0)?, path: r.get(1)?, name: r.get(2)?, kind: kind_from_i(r.get(3)?) }))
            .map_err(db_err)?;
        rows.collect::<Result<Vec<_>, _>>().map_err(db_err)
    }
}

fn insert_items(tx: &rusqlite::Transaction<'_>, id: i64, items: &[MediaRef]) -> Result<(), CoreError> {
    if items.len() > MAX_ITEMS {
        return Err(bad("Die Wiedergabeliste ist zu lang", "The playlist is too long"));
    }
    let mut st = tx
        .prepare("INSERT INTO playlist_item (playlist, pos, source, path, name, kind) VALUES (?1, ?2, ?3, ?4, ?5, ?6)")
        .map_err(db_err)?;
    for (i, it) in items.iter().enumerate() {
        let it = check_ref(it)?;
        st.execute(params![id, i as i64, it.source, it.path, it.name, kind_to_i(it.kind)]).map_err(db_err)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lib() -> Arc<MediaLibrary> {
        MediaLibrary::new(":memory:".into()).unwrap()
    }

    fn r(p: &str, k: MediaKind) -> MediaRef {
        MediaRef { source: "s1".into(), path: p.into(), name: p.into(), kind: k }
    }

    #[test]
    fn position_roundtrip_and_finished() {
        let l = lib();
        let v = r("a/b.mkv", MediaKind::Video);
        l.save_position(v.clone(), 60_000, 600_000, 10).unwrap();
        assert_eq!(l.position("s1".into(), "a/b.mkv".into()).unwrap(), Some(60_000));
        assert_eq!(l.recent(10).unwrap().len(), 1);
        l.save_position(v.clone(), 590_000, 600_000, 11).unwrap();
        assert_eq!(l.position("s1".into(), "a/b.mkv".into()).unwrap(), None);
        l.save_position(v.clone(), 1_000, 600_000, 12).unwrap();
        assert_eq!(l.position("s1".into(), "a/b.mkv".into()).unwrap(), None);
    }

    #[test]
    fn history_is_pruned() {
        let l = lib();
        for i in 0..450u64 {
            l.save_position(r(&format!("f{i}.mp4"), MediaKind::Video), 60_000, 6_000_000, i).unwrap();
        }
        let rec = l.recent(500).unwrap();
        assert_eq!(rec.len(), 200);
        let all: i64 = l.conn.lock().unwrap().query_row("SELECT COUNT(*) FROM history", [], |x| x.get(0)).unwrap();
        assert_eq!(all, MAX_HISTORY);
        assert_eq!(rec[0].item.path, "f449.mp4");
    }

    #[test]
    fn playlists() {
        let l = lib();
        let id = l.playlist_create("Abend".into(), vec![r("1.mp3", MediaKind::Audio), r("2.mp3", MediaKind::Audio)]).unwrap();
        let list = l.playlists().unwrap();
        assert_eq!(list, vec![MediaPlaylist { id, name: "Abend".into(), count: 2 }]);
        assert_eq!(l.playlist_items(id).unwrap()[1].path, "2.mp3");
        l.playlist_replace(id, vec![r("3.mp3", MediaKind::Audio)]).unwrap();
        assert_eq!(l.playlist_items(id).unwrap().len(), 1);
        l.playlist_rename(id, "Morgen".into()).unwrap();
        l.forget_source("s1".into()).unwrap();
        assert_eq!(l.playlist_items(id).unwrap().len(), 0);
        l.playlist_delete(id).unwrap();
        assert!(l.playlists().unwrap().is_empty());
    }

    #[test]
    fn rejects_bad_input() {
        let l = lib();
        assert!(l.playlist_create("".into(), vec![]).is_err());
        let mut bad_src = r("x.mp3", MediaKind::Audio);
        bad_src.source = "a'b".into();
        assert!(l.playlist_create("x".into(), vec![bad_src]).is_err());
        assert!(l.playlist_create("x".into(), vec![r("dir", MediaKind::Folder)]).is_err());
        assert!(l.playlist_create("x".into(), vec![r("a\u{0}b", MediaKind::Audio)]).is_err());
        let many: Vec<MediaRef> = (0..MAX_ITEMS + 1).map(|i| r(&format!("{i}.mp3"), MediaKind::Audio)).collect();
        assert!(l.playlist_create("x".into(), many).is_err());
        assert!(l.playlists().unwrap().is_empty());
    }
}
