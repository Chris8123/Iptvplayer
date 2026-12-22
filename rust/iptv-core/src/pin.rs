use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

use argon2::{Algorithm, Argon2, Params, Version};
use base64::{engine::general_purpose::STANDARD_NO_PAD as B64, Engine};
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

const MEM_KIB: u32 = 8192;
const TIME_COST: u32 = 3;
pub const MIN_PIN_LEN: usize = 4;
pub const MAX_PIN_LEN: usize = 8;
const FREE_TRIES: u32 = 3;
const BASE_WAIT_SECS: u64 = 30;
const MAX_WAIT_SECS: u64 = 3600;
const MAX_FILE_BYTES: u64 = 4096;
const INVALID_HASH: &str = "!";

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum PinOutcome {
    Ok,
    Wrong { tries_left: u32 },
    Wait { secs: u32 },
    Invalid,
    NotSet,
    Failed,
}

#[derive(Serialize, Deserialize, Default)]
struct Stored {
    hash: String,
    generation: String,
    fails: u32,
    until: u64,
}

struct Guard {
    path: Option<String>,
    stored: Option<Stored>,
    unlocked: bool,
    mono_until: Option<Instant>,
}

static GUARD: Mutex<Guard> = Mutex::new(Guard { path: None, stored: None, unlocked: false, mono_until: None });

fn guard() -> MutexGuard<'static, Guard> {
    GUARD.lock().unwrap_or_else(|e| e.into_inner())
}

fn now() -> u64 {
    crate::store::now()
}

fn format_ok(pin: &str) -> bool {
    (MIN_PIN_LEN..=MAX_PIN_LEN).contains(&pin.len()) && pin.bytes().all(|b| b.is_ascii_digit())
}

fn derive(pin: &str, salt: &[u8]) -> Option<Zeroizing<[u8; 32]>> {
    let params = Params::new(MEM_KIB, TIME_COST, 1, Some(32)).ok()?;
    let mut out = Zeroizing::new([0u8; 32]);
    Argon2::new(Algorithm::Argon2id, Version::V0x13, params).hash_password_into(pin.as_bytes(), salt, out.as_mut()).ok()?;
    Some(out)
}

fn make_hash(pin: &str) -> Option<String> {
    let mut salt = [0u8; 16];
    getrandom::fill(&mut salt).ok()?;
    let key = derive(pin, &salt)?;
    Some(format!("{}${}", B64.encode(salt), B64.encode(key.as_ref())))
}

fn hash_matches(stored: &str, pin: &str) -> bool {
    let Some((salt, want)) = stored.split_once('$') else { return false };
    let (Ok(salt), Ok(want)) = (B64.decode(salt), B64.decode(want)) else { return false };
    if want.len() != 32 || salt.len() < 8 {
        return false;
    }
    let Some(got) = derive(pin, &salt) else { return false };
    got.iter().zip(want.iter()).fold(0u8, |acc, (a, b)| acc | (a ^ b)) == 0
}

fn random_generation() -> Option<String> {
    let mut b = [0u8; 12];
    getrandom::fill(&mut b).ok()?;
    Some(B64.encode(b))
}

impl Guard {
    fn persist(&self) -> bool {
        let Some(path) = &self.path else { return false };
        match &self.stored {
            Some(s) => {
                let Ok(json) = serde_json::to_vec(s) else { return false };
                let tmp = format!("{path}.tmp");
                std::fs::write(&tmp, json).is_ok() && std::fs::rename(&tmp, path).is_ok()
            }
            None => !std::path::Path::new(path).exists() || std::fs::remove_file(path).is_ok(),
        }
    }

    fn verify(&mut self, pin: &str, at: u64, mono: Instant) -> PinOutcome {
        let Some(s) = self.stored.as_mut() else { return PinOutcome::NotSet };
        if let Some(m) = self.mono_until.filter(|m| mono < *m) {
            return PinOutcome::Wait { secs: m.duration_since(mono).as_secs().saturating_add(1).min(u64::from(u32::MAX)) as u32 };
        }
        if at < s.until {
            return PinOutcome::Wait { secs: (s.until - at).min(u64::from(u32::MAX)) as u32 };
        }
        let ok = format_ok(pin) && hash_matches(&s.hash, pin);
        if ok {
            self.mono_until = None;
            if s.fails != 0 || s.until != 0 {
                s.fails = 0;
                s.until = 0;
                self.persist();
            }
            return PinOutcome::Ok;
        }
        s.fails = s.fails.saturating_add(1);
        let outcome = if s.fails >= FREE_TRIES {
            let shift = (s.fails - FREE_TRIES).min(7);
            let wait = (BASE_WAIT_SECS << shift).min(MAX_WAIT_SECS);
            s.until = at + wait;
            self.mono_until = Some(mono + Duration::from_secs(wait));
            PinOutcome::Wait { secs: wait as u32 }
        } else {
            PinOutcome::Wrong { tries_left: FREE_TRIES - s.fails }
        };
        self.persist();
        outcome
    }
}

fn load(path: &str) -> Option<Stored> {
    let meta = std::fs::metadata(path).ok()?;
    let broken = || Stored { hash: INVALID_HASH.into(), generation: "broken".into(), fails: 0, until: 0 };
    if meta.len() > MAX_FILE_BYTES {
        return Some(broken());
    }
    let bytes = std::fs::read(path).ok()?;
    match serde_json::from_slice::<Stored>(&bytes) {
        Ok(s) if !s.hash.is_empty() => Some(s),
        _ => Some(broken()),
    }
}

pub(crate) fn filtering() -> bool {
    let g = guard();
    g.path.is_none() || (g.stored.is_some() && !g.unlocked)
}

pub(crate) fn generation() -> Option<String> {
    guard().stored.as_ref().map(|s| s.generation.clone())
}

pub(crate) fn is_unlocked_and_set() -> bool {
    let g = guard();
    g.stored.is_some() && g.unlocked
}

#[uniffi::export]
pub fn pin_init(path: String) {
    if guard().path.as_deref() != Some(path.as_str()) {
        pin_reload(path);
    }
}

#[doc(hidden)]
pub fn pin_reload(path: String) {
    let mut g = guard();
    g.stored = load(&path);
    g.path = Some(path);
    g.unlocked = false;
    g.mono_until = None;
}

pub(crate) fn valid_hash(h: &str) -> bool {
    let Some((salt, key)) = h.split_once('$') else { return false };
    matches!(B64.decode(salt), Ok(s) if (8..=64).contains(&s.len())) && matches!(B64.decode(key), Ok(k) if k.len() == 32)
}

pub(crate) fn valid_generation(g: &str) -> bool {
    (1..=32).contains(&g.len()) && g.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'/')
}

#[uniffi::export]
pub fn pin_export() -> Option<crate::backup::BackupPin> {
    guard().stored.as_ref().filter(|s| valid_hash(&s.hash)).map(|s| crate::backup::BackupPin { hash: s.hash.clone(), generation: s.generation.clone() })
}

#[uniffi::export]
pub fn pin_restore(pin: Option<crate::backup::BackupPin>) -> bool {
    let Some(pin) = pin else { return false };
    let mut g = guard();
    if g.stored.is_some() || !valid_hash(&pin.hash) || !valid_generation(&pin.generation) {
        return false;
    }
    g.stored = Some(Stored { hash: pin.hash, generation: pin.generation, fails: 0, until: 0 });
    g.unlocked = false;
    if g.persist() {
        true
    } else {
        g.stored = None;
        false
    }
}

#[uniffi::export]
pub fn pin_is_set() -> bool {
    guard().stored.is_some()
}

#[uniffi::export]
pub fn pin_unlocked() -> bool {
    guard().unlocked
}

#[uniffi::export]
pub fn pin_lock() {
    guard().unlocked = false;
}

#[uniffi::export]
pub fn pin_unlock(pin: String) -> PinOutcome {
    let mut g = guard();
    let r = g.verify(&pin, now(), Instant::now());
    if r == PinOutcome::Ok {
        g.unlocked = true;
    }
    r
}

#[uniffi::export]
pub fn pin_set(new_pin: String, old_pin: Option<String>) -> PinOutcome {
    let mut g = guard();
    if g.stored.is_some() {
        let r = g.verify(&old_pin.unwrap_or_default(), now(), Instant::now());
        if r != PinOutcome::Ok {
            return r;
        }
    }
    if !format_ok(&new_pin) {
        return PinOutcome::Invalid;
    }
    let Some(hash) = make_hash(&new_pin) else { return PinOutcome::Failed };
    let generation = match g.stored.as_ref() {
        Some(s) => s.generation.clone(),
        None => match random_generation() {
            Some(x) => x,
            None => return PinOutcome::Failed,
        },
    };
    let previous = g.stored.replace(Stored { hash, generation, fails: 0, until: 0 });
    if !g.persist() {
        g.stored = previous;
        return PinOutcome::Failed;
    }
    g.unlocked = true;
    PinOutcome::Ok
}

#[uniffi::export]
pub fn pin_remove(pin: String) -> PinOutcome {
    let mut g = guard();
    let r = g.verify(&pin, now(), Instant::now());
    if r != PinOutcome::Ok {
        return r;
    }
    let previous = g.stored.take();
    if !g.persist() {
        g.stored = previous;
        return PinOutcome::Failed;
    }
    g.unlocked = false;
    PinOutcome::Ok
}

#[cfg(test)]
pub(crate) fn test_lock() -> MutexGuard<'static, ()> {
    static L: Mutex<()> = Mutex::new(());
    L.lock().unwrap_or_else(|e| e.into_inner())
}

#[cfg(test)]
pub(crate) fn test_reset(path: &str) {
    let _ = std::fs::remove_file(path);
    pin_reload(path.to_string());
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> String {
        std::env::temp_dir().join(format!("iptv-pin-{}-{name}", std::process::id())).to_string_lossy().into_owned()
    }

    #[test]
    fn set_unlock_lock_remove() {
        let _l = test_lock();
        let p = tmp("flow");
        test_reset(&p);
        assert!(!pin_is_set());
        assert_eq!(pin_unlock("1234".into()), PinOutcome::NotSet);
        assert_eq!(pin_set("12".into(), None), PinOutcome::Invalid);
        assert_eq!(pin_set("12a4".into(), None), PinOutcome::Invalid);
        assert_eq!(pin_set("123456789".into(), None), PinOutcome::Invalid);
        assert_eq!(pin_set("1234".into(), None), PinOutcome::Ok);
        assert!(pin_is_set() && pin_unlocked());
        pin_lock();
        assert!(filtering());
        assert_eq!(pin_unlock("1234".into()), PinOutcome::Ok);
        assert!(!filtering());
        assert_eq!(pin_set("5678".into(), Some("0000".into())), PinOutcome::Wrong { tries_left: 2 });
        assert_eq!(pin_set("5678".into(), Some("1234".into())), PinOutcome::Ok);
        pin_lock();
        assert_eq!(pin_unlock("1234".into()), PinOutcome::Wrong { tries_left: 2 });
        assert_eq!(pin_unlock("5678".into()), PinOutcome::Ok);
        assert_eq!(pin_remove("1111".into()), PinOutcome::Wrong { tries_left: 2 });
        assert_eq!(pin_remove("5678".into()), PinOutcome::Ok);
        assert!(!pin_is_set() && !filtering());
        assert!(!std::path::Path::new(&p).exists());
    }

    #[test]
    fn generation_changes_with_new_pin_not_with_change() {
        let _l = test_lock();
        let p = tmp("gen");
        test_reset(&p);
        assert_eq!(generation(), None);
        pin_set("1234".into(), None);
        let a = generation().unwrap();
        pin_set("4321".into(), Some("1234".into()));
        assert_eq!(generation().unwrap(), a);
        assert_eq!(pin_remove("4321".into()), PinOutcome::Ok);
        pin_set("1234".into(), None);
        assert_ne!(generation().unwrap(), a);
        test_reset(&p);
    }

    #[test]
    fn brute_force_is_slowed_and_survives_restart() {
        let _l = test_lock();
        let p = tmp("brute");
        test_reset(&p);
        pin_set("2468".into(), None);
        pin_lock();
        assert_eq!(pin_unlock("0000".into()), PinOutcome::Wrong { tries_left: 2 });
        assert_eq!(pin_unlock("0001".into()), PinOutcome::Wrong { tries_left: 1 });
        assert!(matches!(pin_unlock("0002".into()), PinOutcome::Wait { secs: 30 }));
        assert!(matches!(pin_unlock("2468".into()), PinOutcome::Wait { .. }));
        {
            let mut g = guard();
            assert!(matches!(g.verify("2468", now() + 31, Instant::now()), PinOutcome::Wait { .. }), "Zeitsprung der Systemuhr hebt die Wartezeit nicht auf");
        }
        pin_reload(p.clone());
        assert!(matches!(pin_unlock("2468".into()), PinOutcome::Wait { .. }), "Wartezeit übersteht Neustart");
        assert!(!pin_unlocked());
        let mut g = guard();
        assert!(matches!(g.verify("2468", now() + 31, Instant::now()), PinOutcome::Ok));
        drop(g);
        test_reset(&p);
    }

    #[test]
    fn wait_grows_and_is_capped() {
        let _l = test_lock();
        let p = tmp("cap");
        test_reset(&p);
        pin_set("2468".into(), None);
        let mut g = guard();
        let mut at = now();
        let mut mono = Instant::now();
        let mut last = 0;
        for _ in 0..20 {
            at += 4000;
            mono += Duration::from_secs(4000);
            if let PinOutcome::Wait { secs } = g.verify("0000", at, mono) {
                last = secs;
            }
        }
        assert_eq!(u64::from(last), MAX_WAIT_SECS);
        drop(g);
        test_reset(&p);
    }

    #[test]
    fn broken_file_fails_closed() {
        let _l = test_lock();
        let p = tmp("broken");
        std::fs::write(&p, b"{kaputt").unwrap();
        pin_reload(p.clone());
        assert!(pin_is_set() && filtering());
        assert!(matches!(pin_unlock("1234".into()), PinOutcome::Wrong { .. }));
        assert!(!pin_unlocked());
        test_reset(&p);
    }

    #[test]
    fn uninitialised_guard_hides_protected_content() {
        let _l = test_lock();
        let saved = guard().path.take();
        assert!(filtering());
        assert!(!pin_is_set());
        guard().path = saved;
    }

    #[test]
    fn unwritable_location_refuses_to_set() {
        let _l = test_lock();
        test_reset("/nicht/vorhanden/pin.json");
        assert_eq!(pin_set("1234".into(), None), PinOutcome::Failed);
        assert!(!pin_is_set());
    }
}
