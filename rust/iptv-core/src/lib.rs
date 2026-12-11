//! Rust-Kern des IPTV-Players. Wird über UniFFI an die Android-App angebunden.

pub mod display;
pub mod epg;
pub mod game;
pub mod groups;
pub mod ha;
pub mod logos;
pub mod m3u;
pub mod net;
pub mod player;
pub mod playlists;
pub mod sanitize;
pub mod store;
pub mod update;
pub mod vod;
pub mod xtream;

pub use m3u::{Channel, Group, Playlist};

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error, PartialEq, Eq)]
#[uniffi(flat_error)] // Kotlin erhält die deutsche Fehlermeldung als `message`
pub enum CoreError {
    #[error("Ungültige URL (nur http:// und https:// erlaubt)")]
    InvalidUrl,
    #[error("Unsichere Weiterleitung blockiert (HTTPS → HTTP oder fremdes Schema)")]
    InsecureRedirect,
    #[error("Ziel-Adresse ist nicht erlaubt (lokales Gerät)")]
    BlockedHost,
    #[error("Zu viele Weiterleitungen")]
    TooManyRedirects,
    #[error("Server antwortete mit HTTP {status}")]
    Http { status: u16 },
    #[error("Playlist ist zu groß (Grenze: {limit_mb} MB)")]
    TooLarge { limit_mb: u64 },
    #[error("Die Daten sind keine M3U-Playlist")]
    NotAPlaylist,
    #[error("{message}")]
    Network { message: String },
    #[error("Datenbankfehler: {message}")]
    Database { message: String },
    #[error("Programmführer: {message}")]
    Epg { message: String },
    #[error("{message}")]
    Vod { message: String },
    #[error("{message}")]
    Update { message: String },
}

impl From<m3u::ParseError> for CoreError {
    fn from(e: m3u::ParseError) -> Self {
        match e {
            m3u::ParseError::NotAPlaylist => CoreError::NotAPlaylist,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct UrlCheck {
    pub valid: bool,
    /// `true` bei http:// – Zugangsdaten gehen unverschlüsselt über das Netz.
    pub insecure: bool,
}

/// Prüft eine eingegebene Playlist-URL, ohne sie abzurufen.
#[uniffi::export]
pub fn check_playlist_url(url: String) -> UrlCheck {
    match net::parse_playlist_url(&url) {
        Ok(u) => UrlCheck { valid: true, insecure: u.scheme() == "http" },
        Err(_) => UrlCheck { valid: false, insecure: false },
    }
}

/// Lädt und parst eine M3U-Playlist. Blockiert; aus einem Hintergrund-Thread aufrufen.
#[uniffi::export]
pub fn load_playlist(url: String) -> Result<Playlist, CoreError> {
    let limits = net::FetchLimits::default();
    net::load_playlist_with(&net::make_agent(&limits), &url, &limits, &m3u::Limits::default())
}

/// Parst eine bereits vorliegende Playlist (z. B. aus einer lokalen Datei).
#[uniffi::export]
pub fn parse_playlist(data: Vec<u8>) -> Result<Playlist, CoreError> {
    Ok(m3u::parse(&data, &m3u::Limits::default())?)
}

/// URL ohne Zugangsdaten, z. B. zur Anzeige oder für Logs.
#[uniffi::export]
pub fn redact_url(url: String) -> String {
    sanitize::redact_url(&url)
}
