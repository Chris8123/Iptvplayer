//! App-Update über GitHub Releases.
//!
//! Ablauf: `check_for_update` fragt `releases/latest` des festen Repos ab und liefert
//! eine neuere Version mit APK-Link und SHA-256 (aus dem Asset `<apk>.sha256`).
//! `download_update` lädt die APK, prüft Größe und SHA-256 und legt sie erst danach
//! am Ziel ab. Signatur-Zertifikat, Paketname und versionCode prüft danach die App
//! (Android `PackageManager`), bevor der Installer geöffnet wird.
//!
//! Sicherheit:
//! - Repo, API-Adresse und erlaubte Download-Hosts sind fest eingebaut (nicht von
//!   außen änderbar); nur HTTPS, jede Weiterleitung wird gegen die Host-Liste geprüft.
//! - Größen- und Zeitgrenzen für API-Antwort, Prüfsummen-Datei und APK.
//! - Texte aus dem Release (Versionshinweise) werden bereinigt und gekürzt.

use std::io::{Read, Write};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;
use sha2::{Digest, Sha256};
use ureq::Agent;
use url::Url;

use crate::net::{make_agent, FetchLimits};
use crate::sanitize::clean_text;
use crate::CoreError;

/// Woher Updates kommen. In der App immer [`Source::github`]; Tests nutzen einen lokalen Server.
#[derive(Debug, Clone)]
pub struct Source {
    pub api_url: String,
    /// Jede APK-/Prüfsummen-URL muss mit diesem Präfix beginnen (eigenes Repo).
    pub asset_prefix: String,
    /// Hosts, auf die beim Download weitergeleitet werden darf.
    pub allowed_hosts: Vec<String>,
    pub require_https: bool,
}

pub const REPO: &str = "Chris8123/Iptvplayer";

impl Source {
    pub fn github() -> Self {
        Self {
            api_url: format!("https://api.github.com/repos/{REPO}/releases/latest"),
            asset_prefix: format!("https://github.com/{REPO}/releases/download/"),
            allowed_hosts: vec![
                "api.github.com".into(),
                "github.com".into(),
                "objects.githubusercontent.com".into(),
                "release-assets.githubusercontent.com".into(),
            ],
            require_https: true,
        }
    }
}

const MAX_API_BYTES: u64 = 512 * 1024;
const MAX_SHA_BYTES: u64 = 4 * 1024;
pub const MAX_APK_BYTES: u64 = 150 * 1024 * 1024;
const MAX_REDIRECTS: u8 = 5;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct UpdateInfo {
    /// z. B. "0.8.0"
    pub version: String,
    /// Bereinigte Versionshinweise (max. 30 Zeilen).
    pub notes: String,
    pub apk_url: String,
    pub apk_size: u64,
    /// SHA-256 der APK, 64 Kleinbuchstaben-Hex.
    pub sha256: String,
}

/// Fortschritt beim Download (in Kotlin implementiert). `false` bricht ab.
#[uniffi::export(with_foreign)]
pub trait UpdateProgress: Send + Sync {
    fn on_progress(&self, done: u64, total: u64) -> bool;
}

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    #[serde(default)]
    draft: bool,
    #[serde(default)]
    prerelease: bool,
    #[serde(default)]
    assets: Vec<Asset>,
}

#[derive(Deserialize)]
struct Asset {
    name: String,
    browser_download_url: String,
    size: u64,
}

fn err(msg: impl Into<String>) -> CoreError {
    CoreError::Update { message: msg.into() }
}

/// Zerlegt "0.7.1" bzw. "v0.7.1" in Zahlen. Nur Ziffern und Punkte, 1–4 Teile.
pub fn parse_version(s: &str) -> Option<Vec<u32>> {
    let s = s.trim();
    let s = s.strip_prefix('v').unwrap_or(s);
    if s.is_empty() || s.len() > 32 {
        return None;
    }
    let parts: Option<Vec<u32>> = s.split('.').map(|p| {
        if p.is_empty() || p.len() > 6 || !p.bytes().all(|b| b.is_ascii_digit()) { None } else { p.parse().ok() }
    }).collect();
    parts.filter(|p| (1..=4).contains(&p.len()))
}

/// `true`, wenn `candidate` echt neuer ist als `current` (fehlende Teile = 0).
pub fn is_newer(candidate: &[u32], current: &[u32]) -> bool {
    let n = candidate.len().max(current.len());
    let get = |v: &[u32], i: usize| v.get(i).copied().unwrap_or(0);
    for i in 0..n {
        match get(candidate, i).cmp(&get(current, i)) {
            std::cmp::Ordering::Greater => return true,
            std::cmp::Ordering::Less => return false,
            std::cmp::Ordering::Equal => {}
        }
    }
    false
}

fn clean_notes(body: &str) -> String {
    let lines: Vec<String> = body
        .lines()
        .map(|l| clean_text(l, 200))
        .take(30)
        .collect();
    let mut s = lines.join("\n");
    if s.chars().count() > 3000 {
        s = s.chars().take(3000).collect();
    }
    s.trim().to_string()
}

fn limits(max_bytes: u64, total: Duration) -> FetchLimits {
    FetchLimits {
        max_bytes,
        max_redirects: MAX_REDIRECTS,
        connect_timeout: Duration::from_secs(15),
        total_timeout: total,
        block_local: false,
        user_agent: None,
    }
}

fn check_url(src: &Source, url: &Url) -> Result<(), CoreError> {
    if src.require_https && url.scheme() != "https" {
        return Err(err("Update: nur HTTPS erlaubt"));
    }
    if url.scheme() != "https" && url.scheme() != "http" {
        return Err(err("Update: ungültige Adresse"));
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err(err("Update: ungültige Adresse"));
    }
    let host = url.host_str().unwrap_or("").to_ascii_lowercase();
    if !src.allowed_hosts.contains(&host) {
        return Err(err(format!("Update: Weiterleitung zu fremdem Server ({host}) blockiert")));
    }
    Ok(())
}

/// GET mit manuell geprüften Weiterleitungen (jeder Schritt gegen `allowed_hosts`).
fn open(agent: &Agent, src: &Source, start: &str, accept: &str, max_bytes: u64) -> Result<(ureq::BodyReader<'static>, Option<u64>), CoreError> {
    let mut url = Url::parse(start).map_err(|_| err("Update: ungültige Adresse"))?;
    for _ in 0..=MAX_REDIRECTS {
        check_url(src, &url)?;
        let resp = agent
            .get(url.as_str())
            .header("Accept", accept)
            .call()
            .map_err(|e| err(format!("Update: Netzwerkfehler ({})", kind(&e))))?;
        let status = resp.status().as_u16();
        if (300..400).contains(&status) {
            let loc = resp
                .headers()
                .get("location")
                .and_then(|v| v.to_str().ok())
                .ok_or_else(|| err(format!("Update: Server antwortete mit HTTP {status}")))?;
            url = url.join(loc).map_err(|_| err("Update: ungültige Weiterleitung"))?;
            continue;
        }
        if status == 404 {
            return Err(err("Update: kein Release gefunden"));
        }
        if status == 403 || status == 429 {
            return Err(err("Update: GitHub-Abfragegrenze erreicht, später erneut versuchen"));
        }
        if !(200..300).contains(&status) {
            return Err(err(format!("Update: Server antwortete mit HTTP {status}")));
        }
        let len = resp
            .headers()
            .get("content-length")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.parse::<u64>().ok());
        if len.is_some_and(|l| l > max_bytes) {
            return Err(err("Update: Datei zu groß"));
        }
        // +1: so erkennt der Aufrufer „mehr als erlaubt“ statt still abzuschneiden.
        let reader = resp.into_body().into_with_config().limit(max_bytes + 1).reader();
        return Ok((reader, len));
    }
    Err(err("Update: zu viele Weiterleitungen"))
}

fn kind(e: &ureq::Error) -> &'static str {
    match e {
        ureq::Error::Timeout(_) => "Zeitüberschreitung",
        ureq::Error::HostNotFound => "Server nicht gefunden",
        ureq::Error::ConnectionFailed => "Verbindung fehlgeschlagen",
        ureq::Error::Tls(_) | ureq::Error::Rustls(_) => "TLS-Fehler",
        _ => "Verbindungsfehler",
    }
}

fn read_limited(mut r: impl Read, max: u64) -> Result<Vec<u8>, CoreError> {
    let mut data = Vec::new();
    r.by_ref().take(max + 1).read_to_end(&mut data).map_err(|_| err("Update: Lesefehler"))?;
    if data.len() as u64 > max {
        return Err(err("Update: Antwort zu groß"));
    }
    Ok(data)
}

/// URL liegt (nach Normalisierung, also ohne `..`-Tricks) im eigenen Repo.
fn in_own_repo(src: &Source, raw: &str) -> bool {
    Url::parse(raw).is_ok_and(|u| {
        u.as_str() == raw && u.query().is_none() && u.fragment().is_none() && raw.starts_with(&src.asset_prefix)
    })
}

fn asset_ok(src: &Source, tag: &str, a: &Asset) -> bool {
    // Nur Downloads aus genau diesem Release des eigenen Repos.
    let name_ok = !a.name.is_empty() && a.name.len() <= 100 && a.name.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b));
    let expected = format!("{}{}/{}", src.asset_prefix, tag, a.name);
    name_ok && a.browser_download_url == expected && in_own_repo(src, &expected)
}

fn parse_sha256_file(data: &[u8], apk_name: &str) -> Option<String> {
    let text = std::str::from_utf8(data).ok()?;
    // Format von `sha256sum`: "<hex>  <name>" (oder nur "<hex>").
    let line = text.lines().map(str::trim).find(|l| !l.is_empty())?;
    let mut it = line.split_whitespace();
    let hex = it.next()?.to_ascii_lowercase();
    if let Some(name) = it.next() {
        if name.trim_start_matches('*') != apk_name {
            return None;
        }
    }
    (hex.len() == 64 && hex.bytes().all(|b| b.is_ascii_hexdigit())).then_some(hex)
}

pub fn check_with(src: &Source, current_version: &str) -> Result<Option<UpdateInfo>, CoreError> {
    let current = parse_version(current_version).ok_or_else(|| err("Update: eigene Version unlesbar"))?;
    let agent = make_agent(&limits(MAX_API_BYTES, Duration::from_secs(30)));
    let (r, _) = open(&agent, src, &src.api_url, "application/vnd.github+json", MAX_API_BYTES)?;
    let body = read_limited(r, MAX_API_BYTES)?;
    let rel: Release = serde_json::from_slice(&body).map_err(|_| err("Update: Antwort von GitHub unlesbar"))?;
    if rel.draft || rel.prerelease {
        return Ok(None);
    }
    let Some(version) = parse_version(&rel.tag_name) else {
        return Err(err("Update: Versionsnummer des Releases unlesbar"));
    };
    if !is_newer(&version, &current) {
        return Ok(None);
    }
    // Tag als Teil der URL: nur harmlose Zeichen (wurde oben schon als Version geprüft).
    let tag = rel.tag_name.trim().to_string();
    let apk = rel
        .assets
        .iter()
        .filter(|a| a.name.ends_with(".apk") && !a.name.contains("debug") && asset_ok(src, &tag, a))
        .min_by_key(|a| a.name.len())
        .ok_or_else(|| err("Update: Release enthält keine APK"))?;
    if apk.size == 0 || apk.size > MAX_APK_BYTES {
        return Err(err("Update: APK-Größe ungültig"));
    }
    let sha_name = format!("{}.sha256", apk.name);
    let sha_asset = rel
        .assets
        .iter()
        .find(|a| a.name == sha_name && asset_ok(src, &tag, a))
        .ok_or_else(|| err("Update: Prüfsumme (.sha256) fehlt im Release – Update abgelehnt"))?;
    let (r, _) = open(&agent, src, &sha_asset.browser_download_url, "application/octet-stream", MAX_SHA_BYTES)?;
    let sha_data = read_limited(r, MAX_SHA_BYTES)?;
    let sha256 = parse_sha256_file(&sha_data, &apk.name).ok_or_else(|| err("Update: Prüfsummen-Datei ungültig"))?;
    Ok(Some(UpdateInfo {
        version: version.iter().map(u32::to_string).collect::<Vec<_>>().join("."),
        notes: clean_notes(rel.body.as_deref().unwrap_or("")),
        apk_url: apk.browser_download_url.clone(),
        apk_size: apk.size,
        sha256,
    }))
}

pub fn download_with(src: &Source, info: &UpdateInfo, dest: &Path, progress: &dyn UpdateProgress) -> Result<(), CoreError> {
    // Werte kommen von Kotlin zurück: erneut prüfen.
    if !in_own_repo(src, &info.apk_url) || !info.apk_url.ends_with(".apk") {
        return Err(err("Update: APK-Adresse nicht erlaubt"));
    }
    if info.apk_size == 0 || info.apk_size > MAX_APK_BYTES {
        return Err(err("Update: APK-Größe ungültig"));
    }
    let expected = info.sha256.to_ascii_lowercase();
    if expected.len() != 64 || !expected.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(err("Update: Prüfsumme ungültig"));
    }
    let part = dest.with_extension("part");
    let result = (|| {
        let agent = make_agent(&limits(info.apk_size, Duration::from_secs(900)));
        let (mut r, len) = open(&agent, src, &info.apk_url, "application/octet-stream", info.apk_size)?;
        if len.is_some_and(|l| l != info.apk_size) {
            return Err(err("Update: Dateigröße stimmt nicht"));
        }
        let mut f = std::fs::File::create(&part).map_err(|_| err("Update: Datei kann nicht angelegt werden"))?;
        let mut hasher = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        let mut done: u64 = 0;
        loop {
            let n = r.read(&mut buf).map_err(|_| err("Update: Download abgebrochen (Netzwerk)"))?;
            if n == 0 {
                break;
            }
            done += n as u64;
            if done > info.apk_size {
                return Err(err("Update: Datei größer als angekündigt"));
            }
            hasher.update(&buf[..n]);
            f.write_all(&buf[..n]).map_err(|_| err("Update: Speicher voll?"))?;
            if !progress.on_progress(done, info.apk_size) {
                return Err(err("Update abgebrochen"));
            }
        }
        if done != info.apk_size {
            return Err(err("Update: Download unvollständig"));
        }
        f.sync_all().map_err(|_| err("Update: Schreibfehler"))?;
        let got: String = hasher.finalize().iter().map(|b| format!("{b:02x}")).collect();
        if got != expected {
            return Err(err("Update: Prüfsumme falsch – Datei verworfen"));
        }
        std::fs::rename(&part, dest).map_err(|_| err("Update: Schreibfehler"))?;
        Ok(())
    })();
    if result.is_err() {
        let _ = std::fs::remove_file(&part);
        let _ = std::fs::remove_file(dest);
    }
    result
}

/// Fragt das neueste Release auf GitHub ab. `None` = aktuell. Blockiert (Hintergrund-Thread).
#[uniffi::export]
pub fn check_for_update(current_version: String) -> Result<Option<UpdateInfo>, CoreError> {
    check_with(&Source::github(), &current_version)
}

/// Lädt die APK nach `dest_path` und prüft Größe + SHA-256. Bei Fehler wird nichts abgelegt.
#[uniffi::export]
pub fn download_update(info: UpdateInfo, dest_path: String, progress: Arc<dyn UpdateProgress>) -> Result<(), CoreError> {
    download_with(&Source::github(), &info, Path::new(&dest_path), progress.as_ref())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions() {
        assert_eq!(parse_version("v0.7.1"), Some(vec![0, 7, 1]));
        assert_eq!(parse_version("1.2"), Some(vec![1, 2]));
        for bad in ["", "v", "1..2", "1.2.3.4.5", "1.-2", "1.2a", "../1", "1.2.3/../x", "9999999.0", "+1.2", "1.2-rc1"] {
            assert_eq!(parse_version(bad), None, "{bad}");
        }
        assert!(is_newer(&[0, 8, 0], &[0, 7, 1]));
        assert!(is_newer(&[0, 7, 1, 1], &[0, 7, 1]));
        assert!(!is_newer(&[0, 7, 1], &[0, 7, 1]));
        assert!(!is_newer(&[0, 7, 0], &[0, 7, 1]));
        assert!(!is_newer(&[0, 7], &[0, 7, 0]));
    }

    #[test]
    fn sha_file() {
        let h = "a".repeat(64);
        assert_eq!(parse_sha256_file(format!("{h}  app.apk\n").as_bytes(), "app.apk"), Some(h.clone()));
        assert_eq!(parse_sha256_file(format!("{h} *app.apk").as_bytes(), "app.apk"), Some(h.clone()));
        assert_eq!(parse_sha256_file(h.to_uppercase().as_bytes(), "app.apk"), Some(h.clone()));
        assert_eq!(parse_sha256_file(format!("{h}  other.apk").as_bytes(), "app.apk"), None);
        assert_eq!(parse_sha256_file(b"zz", "app.apk"), None);
        assert_eq!(parse_sha256_file(&[0xff, 0xfe], "app.apk"), None);
    }

    #[test]
    fn notes_are_cleaned() {
        let body = "Zeile 1\u{202E}\u{0007}\n".to_string() + &"x".repeat(500) + &"\nz".repeat(100);
        let n = clean_notes(&body);
        assert!(n.starts_with("Zeile 1\n"));
        assert!(!n.contains('\u{202E}') && !n.contains('\u{0007}'));
        assert!(n.lines().count() <= 30 && n.lines().all(|l| l.chars().count() <= 200));
    }

    #[test]
    fn github_source_is_https_only() {
        let s = Source::github();
        let ok = |u: &str| check_url(&s, &Url::parse(u).unwrap()).is_ok();
        assert!(ok("https://github.com/Chris8123/Iptvplayer/releases/download/v1/a.apk"));
        assert!(ok("https://release-assets.githubusercontent.com/x"));
        assert!(!ok("http://github.com/x"));
        assert!(!ok("https://evil.example/x"));
        assert!(!ok("https://github.com.evil.example/x"));
        assert!(!ok("https://user:pw@github.com/x"));
        assert!(ok("https://api.github.com/repos/Chris8123/Iptvplayer/releases/latest"));
        assert!(!ok("https://gist.githubusercontent.com/x"));
    }
}
