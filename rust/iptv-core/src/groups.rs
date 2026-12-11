//! Persistente Sichtbarkeit von Live-TV-Gruppen (ein-/ausblenden).
//!
//! Gespeichert wird eine Textdatei mit einem ausgeblendeten Gruppennamen pro
//! Zeile. Gruppennamen sind vom Parser bereits von Steuerzeichen (inkl. `\n`)
//! befreit, daher ist das Format eindeutig. Die leere Zeichenkette steht für
//! „Ohne Gruppe“. Schreiben erfolgt atomar (temporäre Datei + rename).

use std::collections::BTreeSet;
use std::fs;
use std::io::Write;
use std::path::PathBuf;
use std::sync::Mutex;

use crate::m3u::MAX_GROUP_LEN;
use crate::sanitize::clean_text;

const MAX_HIDDEN: usize = 20_000;
const MAX_FILE_BYTES: u64 = 8 * 1024 * 1024;

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum StoreError {
    #[error("Einstellungen konnten nicht gespeichert werden: {message}")]
    Io { message: String },
}

#[derive(uniffi::Object)]
pub struct GroupVisibility {
    path: PathBuf,
    hidden: Mutex<BTreeSet<String>>,
}

fn key(group: Option<String>) -> String {
    group.map(|g| clean_text(&g, MAX_GROUP_LEN)).unwrap_or_default()
}

#[uniffi::export]
impl GroupVisibility {
    /// Lädt den Zustand aus `path`. Fehlt die Datei oder ist sie defekt/zu groß,
    /// startet man mit allen Gruppen sichtbar.
    #[uniffi::constructor]
    pub fn new(path: String) -> Self {
        let path = PathBuf::from(path);
        let hidden = fs::metadata(&path)
            .ok()
            .filter(|m| m.is_file() && m.len() <= MAX_FILE_BYTES)
            .and_then(|_| fs::read(&path).ok())
            .map(|b| {
                String::from_utf8_lossy(&b)
                    .lines()
                    .take(MAX_HIDDEN)
                    .map(|l| clean_text(l, MAX_GROUP_LEN))
                    .collect()
            })
            .unwrap_or_default();
        Self { path, hidden: Mutex::new(hidden) }
    }

    pub fn is_hidden(&self, group: Option<String>) -> bool {
        self.hidden.lock().unwrap_or_else(|e| e.into_inner()).contains(&key(group))
    }

    pub fn set_hidden(&self, group: Option<String>, hidden: bool) -> Result<(), StoreError> {
        let mut set = self.hidden.lock().unwrap_or_else(|e| e.into_inner());
        let k = key(group);
        if hidden {
            if set.len() >= MAX_HIDDEN {
                return Err(StoreError::Io { message: "zu viele ausgeblendete Gruppen".into() });
            }
            set.insert(k);
        } else {
            set.remove(&k);
        }
        self.persist(&set)
    }

    /// Blendet mehrere Gruppen auf einmal ein/aus (z. B. „Alle abwählen“ oder
    /// alle Treffer eines Filters) und speichert nur einmal. Alles oder nichts:
    /// Bei Überschreitung des Limits bleibt der alte Zustand erhalten.
    pub fn set_hidden_many(&self, groups: Vec<Option<String>>, hidden: bool) -> Result<(), StoreError> {
        let mut set = self.hidden.lock().unwrap_or_else(|e| e.into_inner());
        let mut next = set.clone();
        for g in groups {
            let k = key(g);
            if hidden {
                next.insert(k);
            } else {
                next.remove(&k);
            }
        }
        if next.len() > MAX_HIDDEN {
            return Err(StoreError::Io { message: "zu viele ausgeblendete Gruppen".into() });
        }
        self.persist(&next)?;
        *set = next;
        Ok(())
    }

    /// Alle ausgeblendeten Gruppen; `""` = „Ohne Gruppe“.
    pub fn hidden_groups(&self) -> Vec<String> {
        self.hidden.lock().unwrap_or_else(|e| e.into_inner()).iter().cloned().collect()
    }
}

impl GroupVisibility {
    fn persist(&self, set: &BTreeSet<String>) -> Result<(), StoreError> {
        let io = |e: std::io::Error| StoreError::Io { message: e.kind().to_string() };
        let tmp = self.path.with_extension("tmp");
        {
            let mut f = fs::File::create(&tmp).map_err(io)?;
            for g in set {
                writeln!(f, "{g}").map_err(io)?;
            }
            f.sync_all().map_err(io)?;
        }
        fs::rename(&tmp, &self.path).map_err(io)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmpfile(name: &str) -> String {
        let p = std::env::temp_dir().join(format!("iptv-test-{}-{name}", std::process::id()));
        let _ = fs::remove_file(&p);
        p.to_string_lossy().into_owned()
    }

    #[test]
    fn persists_and_reloads() {
        let p = tmpfile("vis");
        let v = GroupVisibility::new(p.clone());
        assert!(!v.is_hidden(Some("Sport".into())));
        v.set_hidden(Some("Sport".into()), true).unwrap();
        v.set_hidden(None, true).unwrap();
        let v2 = GroupVisibility::new(p.clone());
        assert!(v2.is_hidden(Some("Sport".into())));
        assert!(v2.is_hidden(None));
        v2.set_hidden(Some("Sport".into()), false).unwrap();
        assert!(!GroupVisibility::new(p).is_hidden(Some("Sport".into())));
    }

    #[test]
    fn bulk_hide_and_show() {
        let p = tmpfile("bulk");
        let v = GroupVisibility::new(p.clone());
        let all: Vec<Option<String>> = vec![Some("DE| Sport".into()), Some("UK| News".into()), Some("|DE| Kids".into()), None];
        v.set_hidden_many(all, true).unwrap();
        v.set_hidden_many(vec![Some("DE| Sport".into()), Some("|DE| Kids".into())], false).unwrap();
        let v2 = GroupVisibility::new(p);
        assert!(!v2.is_hidden(Some("DE| Sport".into())));
        assert!(v2.is_hidden(Some("UK| News".into())));
        assert!(v2.is_hidden(None));
        let too_many: Vec<Option<String>> = (0..=MAX_HIDDEN).map(|i| Some(format!("g{i}"))).collect();
        assert!(v2.set_hidden_many(too_many, true).is_err());
        assert_eq!(v2.hidden_groups().len(), 2, "Zustand nach Fehler unverändert");
    }

    #[test]
    fn newline_injection_cannot_hide_other_groups() {
        let p = tmpfile("inj");
        let v = GroupVisibility::new(p.clone());
        v.set_hidden(Some("A\nB".into()), true).unwrap();
        let v2 = GroupVisibility::new(p);
        assert!(!v2.is_hidden(Some("B".into())));
        assert!(v2.is_hidden(Some("AB".into())));
    }

    #[test]
    fn corrupt_or_missing_file_is_safe() {
        let p = tmpfile("bad");
        fs::write(&p, b"\xff\xfe\x00garbage\n").unwrap();
        let v = GroupVisibility::new(p);
        assert_eq!(v.hidden_groups().len(), 1);
        let v = GroupVisibility::new("/nicht/vorhanden/x".into());
        assert!(v.hidden_groups().is_empty());
    }
}
