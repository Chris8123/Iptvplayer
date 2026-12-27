pub mod catchup;
pub mod catrun;
pub mod backup;
pub mod display;
pub mod epg;
pub mod groups;
pub mod ha;
pub mod ha_image;
pub mod lang;
pub mod library;
pub mod lang_tr;
pub mod logos;
pub mod media;
pub mod media_smb;
pub mod media_state;
pub mod mp2;
pub mod m3u;
pub mod net;
pub mod pacing;
pub mod pin;
pub mod player;
pub mod playlists;
pub mod smb;
pub mod sanitize;
pub mod splice;
pub mod store;
pub mod timeshift;
pub mod update;
pub mod vod;
pub mod xtream;

pub use m3u::{Channel, Group, Playlist};

use crate::lang::{t, tf};

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error, PartialEq, Eq)]
#[uniffi(flat_error)]
pub enum CoreError {
    #[error("{}", t("Ungültige URL (nur http:// und https:// erlaubt)", "Invalid URL (only http:// and https:// allowed)"))]
    InvalidUrl,
    #[error("{}", t("Unsichere Weiterleitung blockiert (HTTPS → HTTP oder fremdes Schema)", "Insecure redirect blocked (HTTPS → HTTP or foreign scheme)"))]
    InsecureRedirect,
    #[error("{}", t("Ziel-Adresse ist nicht erlaubt (lokales Gerät)", "Target address is not allowed (local device)"))]
    BlockedHost,
    #[error("{}", t("Zu viele Weiterleitungen", "Too many redirects"))]
    TooManyRedirects,
    #[error("{}", tf("Server antwortete mit HTTP {status}", "Server answered with HTTP {status}", &[("status", &.status)]))]
    Http { status: u16 },
    #[error("{}", tf("Playlist ist zu groß (Grenze: {mb} MB)", "Playlist is too large (limit: {mb} MB)", &[("mb", &.limit_mb)]))]
    TooLarge { limit_mb: u64 },
    #[error("{}", t("Die Daten sind keine M3U-Playlist", "The data is not an M3U playlist"))]
    NotAPlaylist,
    #[error("{message}")]
    Network { message: String },
    #[error("{}: {message}", t("Datenbankfehler", "Database error"))]
    Database { message: String },
    #[error("{}: {message}", t("Programmführer", "Programme guide"))]
    Epg { message: String },
    #[error("{message}")]
    Vod { message: String },
    #[error("{message}")]
    Update { message: String },
    #[error("{message}")]
    Backup { message: String },
    #[error("{message}")]
    Media { message: String },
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

    pub insecure: bool,
}

#[uniffi::export]
pub fn check_playlist_url(url: String) -> UrlCheck {
    match net::parse_playlist_url(&url) {
        Ok(u) => UrlCheck { valid: true, insecure: u.scheme() == "http" },
        Err(_) => UrlCheck { valid: false, insecure: false },
    }
}
