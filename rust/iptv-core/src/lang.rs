use std::collections::HashMap;
use std::fmt::Display;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::OnceLock;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
#[repr(u8)]
pub enum Language {
    De = 0,
    En = 1,
    Tr = 2,
    Es = 3,
    Ru = 4,
    Sq = 5,
}

impl Language {
    fn from_u8(v: u8) -> Language {
        match v {
            0 => Language::De,
            2 => Language::Tr,
            3 => Language::Es,
            4 => Language::Ru,
            5 => Language::Sq,
            _ => Language::En,
        }
    }

    fn from_code(code: &str) -> Language {
        let c = code.trim().to_ascii_lowercase();
        let primary = c.split(['-', '_']).next().unwrap_or("");
        match primary {
            "de" => Language::De,
            "tr" => Language::Tr,
            "es" => Language::Es,
            "ru" => Language::Ru,
            "sq" => Language::Sq,
            _ => Language::En,
        }
    }

    fn column(self) -> Option<usize> {
        match self {
            Language::Tr => Some(0),
            Language::Es => Some(1),
            Language::Ru => Some(2),
            Language::Sq => Some(3),
            Language::De | Language::En => None,
        }
    }
}

static CURRENT: AtomicU8 = AtomicU8::new(Language::De as u8);

pub fn current() -> Language {
    Language::from_u8(CURRENT.load(Ordering::Relaxed))
}

pub fn set_current(lang: Language) {
    CURRENT.store(lang as u8, Ordering::Relaxed);
}

pub fn set_english(on: bool) {
    set_current(if on { Language::En } else { Language::De });
}

fn table() -> &'static HashMap<&'static str, &'static [&'static str; 4]> {
    static MAP: OnceLock<HashMap<&'static str, &'static [&'static str; 4]>> = OnceLock::new();
    MAP.get_or_init(|| crate::lang_tr::TABLE.iter().map(|(k, v)| (*k, v)).collect())
}

fn pick(lang: Language, de: &str, en: &str) -> String {
    match lang {
        Language::De => de.to_string(),
        Language::En => en.to_string(),
        other => other
            .column()
            .and_then(|col| table().get(en).map(|row| row[col]))
            .filter(|s| !s.is_empty())
            .unwrap_or(en)
            .to_string(),
    }
}

pub fn t(de: &str, en: &str) -> String {
    pick(current(), de, en)
}

pub fn tf(de: &str, en: &str, args: &[(&str, &dyn Display)]) -> String {
    fill(&pick(current(), de, en), args)
}

fn fill(template: &str, args: &[(&str, &dyn Display)]) -> String {
    let mut out = String::with_capacity(template.len() + 32);
    let mut rest = template;
    while let Some(open) = rest.find('{') {
        out.push_str(&rest[..open]);
        let tail = &rest[open + 1..];
        let value = tail
            .find('}')
            .and_then(|close| args.iter().find(|(name, _)| *name == &tail[..close]).map(|(_, v)| (close, v)));
        match value {
            Some((close, v)) => {
                out.push_str(&v.to_string());
                rest = &tail[close + 1..];
            }
            None => {
                out.push('{');
                rest = tail;
            }
        }
    }
    out.push_str(rest);
    out
}

#[uniffi::export]
pub fn set_language(code: String) {
    set_current(Language::from_code(&code));
}

#[cfg(test)]
mod tests {
    use super::*;

    fn placeholders(s: &str) -> Vec<String> {
        let mut v: Vec<String> = Vec::new();
        let mut rest = s;
        while let Some(a) = rest.find('{') {
            let Some(b) = rest[a..].find('}') else { break };
            v.push(rest[a..a + b + 1].to_string());
            rest = &rest[a + b + 1..];
        }
        v.sort();
        v
    }

    #[test]
    fn picks_by_language() {
        assert_eq!(pick(Language::De, "Hallo", "Hello"), "Hallo");
        assert_eq!(pick(Language::En, "Hallo", "Hello"), "Hello");
        assert_eq!(pick(Language::Tr, "Hallo", "Invalid port"), "Geçersiz bağlantı noktası");
        assert_eq!(pick(Language::Ru, "Hallo", "unknown text"), "unknown text");
    }

    #[test]
    fn parses_codes() {
        assert_eq!(Language::from_code("de-AT"), Language::De);
        assert_eq!(Language::from_code(" DE "), Language::De);
        assert_eq!(Language::from_code("tr"), Language::Tr);
        assert_eq!(Language::from_code("es_ES"), Language::Es);
        assert_eq!(Language::from_code("ru"), Language::Ru);
        assert_eq!(Language::from_code("sq-AL"), Language::Sq);
        assert_eq!(Language::from_code("en"), Language::En);
        assert_eq!(Language::from_code("fr"), Language::En);
        assert_eq!(Language::from_code(""), Language::En);
    }

    #[test]
    fn fills_placeholders() {
        assert_eq!(fill("{n} channels", &[("n", &3)]), "3 channels");
        assert_eq!(fill("{a}/{b}", &[("a", &"{b}"), ("b", &"x")]), "{b}/x");
        assert_eq!(fill("{unknown} {a", &[("a", &1)]), "{unknown} {a");
    }

    #[test]
    fn table_is_complete_and_consistent() {
        let mut seen = std::collections::HashSet::new();
        for (en, row) in crate::lang_tr::TABLE {
            assert!(seen.insert(*en), "doppelt: {en}");
            for (i, text) in row.iter().enumerate() {
                assert!(!text.trim().is_empty(), "leer ({i}): {en}");
                assert_eq!(placeholders(en), placeholders(text), "Platzhalter ({i}): {en}");
            }
        }
    }

    fn literal(s: &str) -> Option<(String, &str)> {
        let s = s.trim_start().strip_prefix('"')?;
        let mut out = String::new();
        let mut chars = s.char_indices();
        while let Some((i, c)) = chars.next() {
            match c {
                '"' => return Some((out, &s[i + 1..])),
                '\\' => match chars.next()?.1 {
                    'n' => out.push('\n'),
                    other => out.push(other),
                },
                other => out.push(other),
            }
        }
        None
    }

    #[test]
    fn every_message_in_sources_is_translated() {
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
        let mut missing = Vec::new();
        for entry in std::fs::read_dir(dir).unwrap() {
            let path = entry.unwrap().path();
            let name = path.file_name().unwrap().to_string_lossy().to_string();
            if name == "lang.rs" || name == "lang_tr.rs" || !name.ends_with(".rs") {
                continue;
            }
            let src = std::fs::read_to_string(&path).unwrap();
            for func in ["t(", "tf(", "err(", "fail(", "bad("] {
                for (at, _) in src.match_indices(func) {
                    let before = src[..at].chars().next_back();
                    if before.is_some_and(|c| c.is_alphanumeric() || c == '_' || c == '.') {
                        continue;
                    }
                    let Some((_, rest)) = literal(&src[at + func.len()..]) else { continue };
                    let Some(rest) = rest.trim_start().strip_prefix(',') else { continue };
                    let Some((en, _)) = literal(rest) else { continue };
                    if !crate::lang_tr::TABLE.iter().any(|(k, _)| *k == en) {
                        missing.push(format!("{name}: {en}"));
                    }
                }
            }
        }
        assert!(missing.is_empty(), "Übersetzung fehlt in lang_tr.rs: {missing:#?}");
    }
}
