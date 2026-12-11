//! Download von Playlists über HTTP(S) mit festen Grenzen.
//!
//! Redirects werden manuell verfolgt, damit jedes Ziel geprüft werden kann
//! (nur http/https, kein Downgrade von HTTPS auf HTTP).

use std::time::Duration;

use ureq::Agent;
use url::Url;

use crate::m3u;
use crate::sanitize::{redact_url, validate_logo_url};
use crate::{CoreError, Playlist};

#[derive(Debug, Clone, Copy)]
pub struct FetchLimits {
    pub max_bytes: u64,
    pub max_redirects: u8,
    pub connect_timeout: Duration,
    pub total_timeout: Duration,
    /// Loopback-, Link-Local- und Multicast-Ziele blockieren (für URLs aus der
    /// Playlist, z. B. Logos; nicht für die vom Nutzer eingegebene Playlist-URL).
    pub block_local: bool,
    /// Abweichender User-Agent (`None` = eigener).
    pub user_agent: Option<&'static str>,
}

impl Default for FetchLimits {
    fn default() -> Self {
        Self {
            // Xtream-Listen mit VOD erreichen 50–200 MB und mehr. Die Playlist wird
            // streamend geparst, das Limit begrenzt also nur Downloadzeit/Datenvolumen,
            // nicht den Speicher (der ist über `m3u::Limits::max_channels` begrenzt).
            max_bytes: 1024 * 1024 * 1024,
            max_redirects: 5,
            connect_timeout: Duration::from_secs(15),
            // Große Listen über langsame Leitungen brauchen mehrere Minuten.
            total_timeout: Duration::from_secs(600),
            block_local: false,
            user_agent: None,
        }
    }
}

/// Verbreiteter User-Agent von Android-Playern (HTTP-Bibliothek OkHttp). Manche
/// Panels liefern Programmführer nur an „bekannte“ Clients aus.
pub const ALT_USER_AGENT: &str = "okhttp/4.12.0";

const USER_AGENT: &str = concat!("IPTVPlayer/", env!("CARGO_PKG_VERSION"));

/// Prüft eine vom Nutzer eingegebene Playlist-URL.
pub fn parse_playlist_url(raw: &str) -> Result<Url, CoreError> {
    let checked = validate_logo_url(raw).ok_or(CoreError::InvalidUrl)?;
    Url::parse(&checked).map_err(|_| CoreError::InvalidUrl)
}

pub fn fetch(raw_url: &str, limits: &FetchLimits) -> Result<Vec<u8>, CoreError> {
    fetch_with(&make_agent(limits), raw_url, limits)
}

pub fn make_agent(limits: &FetchLimits) -> Agent {
    Agent::config_builder()
        .max_redirects(0)
        .http_status_as_error(false)
        .timeout_connect(Some(limits.connect_timeout))
        .timeout_global(Some(limits.total_timeout))
        .user_agent(limits.user_agent.unwrap_or(USER_AGENT))
        .build()
        .into()
}

pub fn fetch_with(agent: &Agent, raw_url: &str, limits: &FetchLimits) -> Result<Vec<u8>, CoreError> {
    let (mut reader, url) = open(agent, raw_url, limits)?;
    let mut data = Vec::new();
    std::io::Read::read_to_end(&mut reader, &mut data).map_err(|e| io_error(e, &url, limits))?;
    Ok(data)
}

/// Lädt und parst eine Playlist streamend: Es liegt nie die ganze Datei im Speicher.
pub fn load_playlist_with(
    agent: &Agent,
    raw_url: &str,
    limits: &FetchLimits,
    parse_limits: &m3u::Limits,
) -> Result<Playlist, CoreError> {
    let (reader, url) = open(agent, raw_url, limits)?;
    m3u::parse_reader(std::io::BufReader::with_capacity(64 * 1024, reader), parse_limits).map_err(|e| match e {
        m3u::StreamError::Parse(p) => p.into(),
        m3u::StreamError::Io(io) => io_error(io, &url, limits),
    })
}

fn too_large(limits: &FetchLimits) -> CoreError {
    CoreError::TooLarge { limit_mb: limits.max_bytes.div_ceil(1024 * 1024) }
}

/// Lesefehler des Body-Readers zurück in eine Fehlermeldung ohne Zugangsdaten.
pub(crate) fn io_error(e: std::io::Error, url: &Url, limits: &FetchLimits) -> CoreError {
    match ureq::Error::from(e) {
        ureq::Error::BodyExceedsLimit(_) => too_large(limits),
        other => net_error(&other, url),
    }
}

/// Folgt Redirects (geprüft) und liefert einen Reader auf den Body. Das Byte-Limit
/// gilt für die dekomprimierten Daten (Schutz vor gzip-Bomben).
pub(crate) fn open(agent: &Agent, raw_url: &str, limits: &FetchLimits) -> Result<(ureq::BodyReader<'static>, Url), CoreError> {
    let mut url = parse_playlist_url(raw_url)?;
    for _ in 0..=limits.max_redirects {
        if limits.block_local && is_local_target(&url) {
            return Err(CoreError::BlockedHost);
        }
        let resp = agent
            .get(url.as_str())
            .call()
            .map_err(|e| net_error(&e, &url))?;
        let status = resp.status().as_u16();
        if (300..400).contains(&status) {
            let location = resp
                .headers()
                .get("location")
                .and_then(|v| v.to_str().ok())
                .ok_or(CoreError::Http { status })?;
            url = redirect_target(&url, location)?;
            continue;
        }
        if !(200..300).contains(&status) {
            return Err(CoreError::Http { status });
        }
        if let Some(len) = resp
            .headers()
            .get("content-length")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.parse::<u64>().ok())
        {
            if len > limits.max_bytes {
                return Err(too_large(limits));
            }
        }
        let reader = resp.into_body().into_with_config().limit(limits.max_bytes).reader();
        return Ok((reader, url));
    }
    Err(CoreError::TooManyRedirects)
}

/// Erkennt Ziele auf dem Gerät selbst bzw. Link-Local (u. a. 169.254.169.254).
/// Nur IP-Literale und `localhost`; DNS-Rebinding wird damit nicht abgedeckt.
pub fn is_local_target(url: &Url) -> bool {
    use std::net::IpAddr;
    match url.host() {
        Some(url::Host::Domain(d)) => {
            let d = d.trim_end_matches('.').to_ascii_lowercase();
            d == "localhost" || d.ends_with(".localhost")
        }
        Some(url::Host::Ipv4(ip)) => is_local_ip(IpAddr::V4(ip)),
        Some(url::Host::Ipv6(ip)) => is_local_ip(IpAddr::V6(ip)),
        None => true,
    }
}

fn is_local_ip(ip: std::net::IpAddr) -> bool {
    use std::net::IpAddr;
    match ip {
        IpAddr::V4(v4) => v4.is_loopback() || v4.is_link_local() || v4.is_unspecified() || v4.is_multicast() || v4.is_broadcast(),
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return is_local_ip(IpAddr::V4(v4));
            }
            v6.is_loopback() || v6.is_unspecified() || v6.is_multicast() || (v6.segments()[0] & 0xffc0) == 0xfe80
        }
    }
}

fn is_tls_error(io: &std::io::Error) -> bool {
    io.get_ref().is_some_and(|inner| inner.downcast_ref::<rustls::Error>().is_some())
}

/// Prüft ein Redirect-Ziel: nur http/https, kein Downgrade von HTTPS auf HTTP.
pub fn redirect_target(current: &Url, location: &str) -> Result<Url, CoreError> {
    let next = current.join(location).map_err(|_| CoreError::InvalidUrl)?;
    let ok_scheme = next.scheme() == "http" || next.scheme() == "https";
    let downgrade = current.scheme() == "https" && next.scheme() == "http";
    if !ok_scheme || downgrade {
        return Err(CoreError::InsecureRedirect);
    }
    Ok(next)
}

/// Fehlermeldung ohne Zugangsdaten. ureq-Fehler können die vollständige URL
/// enthalten, daher wird nur die Fehlerart übernommen.
fn net_error(e: &ureq::Error, url: &Url) -> CoreError {
    let kind = match e {
        ureq::Error::Timeout(_) => "Zeitüberschreitung",
        ureq::Error::HostNotFound => "Server nicht gefunden",
        ureq::Error::ConnectionFailed => "Verbindung fehlgeschlagen",
        ureq::Error::Tls(_) | ureq::Error::Rustls(_) => "TLS-Fehler (Zertifikat ungültig?)",
        ureq::Error::Io(io) if is_tls_error(io) => "TLS-Fehler (Zertifikat ungültig?)",
        ureq::Error::Io(_) => "Verbindungsfehler",
        _ => "Netzwerkfehler",
    };
    CoreError::Network { message: format!("{kind}: {}", redact_url(url.as_str())) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redirect_rules() {
        let https = Url::parse("https://a.example/x").unwrap();
        let http = Url::parse("http://a.example/x").unwrap();
        assert_eq!(redirect_target(&https, "http://b.example/"), Err(CoreError::InsecureRedirect));
        assert_eq!(redirect_target(&https, "file:///etc/passwd"), Err(CoreError::InsecureRedirect));
        assert_eq!(redirect_target(&http, "content://x"), Err(CoreError::InsecureRedirect));
        assert_eq!(redirect_target(&https, "/neu").unwrap().as_str(), "https://a.example/neu");
        assert_eq!(redirect_target(&http, "https://b.example/").unwrap().as_str(), "https://b.example/");
        assert_eq!(redirect_target(&https, "//c.example/p").unwrap().as_str(), "https://c.example/p");
    }

    #[test]
    fn local_targets() {
        for u in ["http://127.0.0.1/x", "http://localhost/x", "http://LOCALHOST./x", "http://169.254.169.254/latest",
                  "http://[::1]/x", "http://[::ffff:127.0.0.1]/x", "http://0.0.0.0/x", "http://2130706433/x", "http://0x7f.1/x"] {
            assert!(is_local_target(&Url::parse(u).unwrap()), "{u}");
        }
        for u in ["http://192.168.1.10/logo.png", "https://cdn.example/x.png", "http://10.0.0.5/x"] {
            assert!(!is_local_target(&Url::parse(u).unwrap()), "{u}");
        }
    }
}
