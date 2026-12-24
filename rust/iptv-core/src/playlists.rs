use crate::lang::tf;
use std::fs;
use std::io::Write;
use std::path::PathBuf;
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

use crate::groups::StoreError;
use crate::sanitize::clean_text;

pub const MAX_PLAYLISTS: usize = 20;
const MAX_NAME: usize = 60;
const MAX_FILE_BYTES: u64 = 64 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum PlaylistKind {
    Url,

    File,

    Xtream,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct PlaylistEntry {
    pub id: u32,
    pub name: String,
    pub kind: PlaylistKind,
}

#[derive(Default, Serialize, Deserialize)]
struct State {
    active: Option<u32>,
    list: Vec<PlaylistEntry>,
}

#[derive(uniffi::Object)]
pub struct PlaylistRegistry {
    path: PathBuf,
    state: Mutex<State>,
}

fn io_err(e: impl std::fmt::Display) -> StoreError {
    StoreError::Io { message: e.to_string() }
}

fn clean_name(name: &str) -> String {
    clean_text(name.trim(), MAX_NAME).trim().to_string()
}

#[uniffi::export]
impl PlaylistRegistry {
    #[uniffi::constructor]
    pub fn new(path: String) -> Self {
        let path = PathBuf::from(path);
        let state = fs::metadata(&path)
            .ok()
            .filter(|m| m.len() <= MAX_FILE_BYTES)
            .and_then(|_| fs::read(&path).ok())
            .and_then(|b| serde_json::from_slice::<State>(&b).ok())
            .map(|mut s| {
                let mut seen = std::collections::HashSet::new();
                s.list.retain(|e| e.id > 0 && seen.insert(e.id));
                s.list.truncate(2 * MAX_PLAYLISTS);
                for e in &mut s.list {
                    e.name = clean_name(&e.name);
                }
                if !s.active.is_some_and(|a| s.list.iter().any(|e| e.id == a)) {
                    s.active = s.list.first().map(|e| e.id);
                }
                s
            })
            .unwrap_or_default();
        Self { path, state: Mutex::new(state) }
    }

    pub fn list(&self) -> Vec<PlaylistEntry> {
        self.lock().list.clone()
    }

    pub fn active(&self) -> Option<PlaylistEntry> {
        let s = self.lock();
        s.active.and_then(|a| s.list.iter().find(|e| e.id == a).cloned())
    }

    pub fn add(&self, name: String, kind: PlaylistKind) -> Result<PlaylistEntry, StoreError> {
        self.insert(name, kind, MAX_PLAYLISTS)
    }

    pub fn add_restored(&self, name: String, kind: PlaylistKind) -> Result<PlaylistEntry, StoreError> {
        self.insert(name, kind, 2 * MAX_PLAYLISTS)
    }
    pub fn update(&self, id: u32, name: String, kind: PlaylistKind) -> Result<(), StoreError> {
        let mut s = self.lock();
        let name = clean_name(&name);
        if let Some(e) = s.list.iter_mut().find(|e| e.id == id) {
            if !name.is_empty() {
                e.name = name;
            }
            e.kind = kind;
        }
        self.save(&s)
    }

    pub fn set_active(&self, id: u32) -> Result<(), StoreError> {
        let mut s = self.lock();
        if s.list.iter().any(|e| e.id == id) {
            s.active = Some(id);
        }
        self.save(&s)
    }

    pub fn remove(&self, id: u32) -> Result<(), StoreError> {
        let mut s = self.lock();
        s.list.retain(|e| e.id != id);
        if s.active == Some(id) {
            s.active = s.list.first().map(|e| e.id);
        }
        self.save(&s)
    }
}

impl PlaylistRegistry {
    fn insert(&self, name: String, kind: PlaylistKind, limit: usize) -> Result<PlaylistEntry, StoreError> {
        let mut s = self.lock();
        if s.list.len() >= limit {
            return Err(StoreError::Io { message: tf("höchstens {n} Playlists", "at most {n} playlists", &[("n", &MAX_PLAYLISTS)]) });
        }
        let id = s.list.iter().map(|e| e.id).max().unwrap_or(0) + 1;
        let name = clean_name(&name);
        let name = if name.is_empty() { format!("Playlist {id}") } else { name };
        let entry = PlaylistEntry { id, name, kind };
        s.list.push(entry.clone());
        self.save(&s)?;
        Ok(entry)
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn save(&self, s: &State) -> Result<(), StoreError> {
        let json = serde_json::to_vec(s).map_err(io_err)?;
        let tmp = self.path.with_extension("tmp");
        let mut f = fs::File::create(&tmp).map_err(io_err)?;
        f.write_all(&json).and_then(|_| f.sync_all()).map_err(io_err)?;
        fs::rename(&tmp, &self.path).map_err(io_err)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp_path(name: &str) -> String {
        let dir = std::env::temp_dir().join(format!("iptv-pl-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir.join("playlists.json").to_string_lossy().into_owned()
    }

    #[test]
    fn add_switch_remove_and_persist() {
        let p = tmp_path("basic");
        let r = PlaylistRegistry::new(p.clone());
        assert_eq!(r.active(), None);
        let a = r.add("  Zuhause\u{202e}\n ".into(), PlaylistKind::Xtream).unwrap();
        let b = r.add("".into(), PlaylistKind::File).unwrap();
        assert_eq!((a.id, a.name.as_str(), b.name.as_str()), (1, "Zuhause", "Playlist 2"));
        assert_eq!(r.active(), None, "neu angelegt ist noch nicht aktiv");
        r.set_active(b.id).unwrap();
        r.set_active(99).unwrap();
        assert_eq!(r.active().map(|e| e.id), Some(2));
        r.update(2, "Datei".into(), PlaylistKind::Url).unwrap();

        let r = PlaylistRegistry::new(p.clone());
        assert_eq!(r.active(), Some(PlaylistEntry { id: 2, name: "Datei".into(), kind: PlaylistKind::Url }));
        r.remove(2).unwrap();
        assert_eq!(r.active().map(|e| e.id), Some(1), "nächste wird aktiv");
        r.remove(1).unwrap();
        assert_eq!((r.active(), r.list().len()), (None, 0));

        assert_eq!(r.add("x".into(), PlaylistKind::Url).unwrap().id, 1);
    }

    #[test]
    fn limit_and_broken_or_hostile_file() {
        let p = tmp_path("hostile");
        let r = PlaylistRegistry::new(p.clone());
        for _ in 0..MAX_PLAYLISTS {
            r.add("p".into(), PlaylistKind::Url).unwrap();
        }
        assert!(r.add("zu viel".into(), PlaylistKind::Url).is_err());
        fs::write(&p, b"{kaputt").unwrap();
        assert!(PlaylistRegistry::new(p.clone()).list().is_empty());
        let long = "x".repeat(500);
        fs::write(&p, format!(r#"{{"active":7,"list":[{{"id":3,"name":"{long}","kind":"Url"}},{{"id":3,"name":"dup","kind":"File"}},{{"id":0,"name":"null","kind":"Url"}}]}}"#)).unwrap();
        let r = PlaylistRegistry::new(p.clone());
        assert_eq!(r.list().len(), 1);
        assert_eq!(r.active().map(|e| (e.id, e.name.chars().count())), Some((3, MAX_NAME)), "unbekannte aktive id → erste");
        fs::write(&p, vec![b' '; MAX_FILE_BYTES as usize + 1]).unwrap();
        assert!(PlaylistRegistry::new(p).list().is_empty(), "übergroße Datei wird nicht gelesen");
    }

    #[test]
    fn restore_may_exceed_limit_until_old_lists_are_removed() {
        let dir = std::env::temp_dir().join(format!("iptv-reg-restore-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("p.json").to_string_lossy().to_string();
        let reg = PlaylistRegistry::new(path.clone());
        for _ in 0..MAX_PLAYLISTS {
            reg.add("alt".into(), PlaylistKind::Url).unwrap();
        }
        assert!(reg.add("x".into(), PlaylistKind::Url).is_err());
        for _ in 0..MAX_PLAYLISTS {
            reg.add_restored("neu".into(), PlaylistKind::Url).unwrap();
        }
        assert!(reg.add_restored("x".into(), PlaylistKind::Url).is_err());
        assert_eq!(PlaylistRegistry::new(path).list().len(), 2 * MAX_PLAYLISTS);
        fs::remove_dir_all(dir).unwrap();
    }
}
