use std::collections::HashSet;
use std::io::{Read, Write};

use argon2::{Algorithm, Argon2, Params, Version};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression;
use rusqlite::params;
use serde::{Deserialize, Serialize};
#[cfg(test)]
use std::time::Duration;
use zeroize::{Zeroize, Zeroizing};

use crate::lang::{t, tf};
use crate::m3u::MAX_GROUP_LEN;
use crate::playlists::{PlaylistKind, MAX_PLAYLISTS};
use crate::sanitize::{clean_text, MAX_URL_LEN};
use crate::store::{
    db_err, GlobalAudioDelay, LastPlayed, PlayerSettings, PlaylistStore, Reminder, MAX_CHANNEL_PREFS, MAX_GROUP_ORDER,
    MAX_RECENT, MAX_REMINDERS,
};
use crate::vod::{sanitize_episode, sanitize_item, Episode, VodItem, MAX_VOD_PREFS};
use crate::CoreError;

pub const MAX_BACKUP_BYTES: usize = 32 * 1024 * 1024;
const MAX_PLAIN_BYTES: u64 = 64 * 1024 * 1024;
const MAGIC: &[u8; 4] = b"FVBK";
const FORMAT_VERSION: u8 = 1;
const ALG_XCHACHA20POLY1305: u8 = 1;
const SALT_LEN: usize = 16;
const NONCE_LEN: usize = 24;
const HEADER_LEN: usize = 4 + 1 + 1 + 4 + 4 + 4 + SALT_LEN + NONCE_LEN;
const TAG_LEN: usize = 16;

const KDF_MEM_KIB: u32 = 64 * 1024;
const KDF_TIME: u32 = 3;
const KDF_LANES: u32 = 1;
const KDF_MEM_KIB_MAX: u32 = 128 * 1024;
const KDF_TIME_MAX: u32 = 8;
const KDF_LANES_MAX: u32 = 4;

pub const MIN_PASSWORD_CHARS: usize = 8;
const MAX_PASSWORD_BYTES: usize = 1024;

const MAX_LIST: usize = 20_000;
const MAX_HIDDEN_NAME: usize = MAX_GROUP_LEN;
const MAX_PLAYLIST_NAME: usize = 60;
const MAX_SOURCE_LEN: usize = 8192;

fn err(de: &str, en: &str) -> CoreError {
    CoreError::Backup { message: t(de, en) }
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize, uniffi::Record)]
pub struct BackupPrefRow {
    pub url: String,
    pub favorite_at: Option<i64>,
    pub audio_delay_ms: i32,
    pub audio_lang: Option<String>,
    pub subtitle_lang: Option<String>,
    pub name: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize, uniffi::Record)]
pub struct BackupVodRow {
    pub key: String,
    pub kind: i64,
    pub item: String,
    pub episode: Option<String>,
    pub position_ms: i64,
    pub duration_ms: i64,
    pub watched_at: Option<i64>,
    pub favorite_at: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize, uniffi::Record)]
pub struct UserData {
    pub group_order: Vec<String>,
    pub player: Option<PlayerSettings>,
    pub lipsync: Option<GlobalAudioDelay>,
    pub last: Option<LastPlayed>,
    pub epg_url: Option<String>,
    pub channel_prefs: Vec<BackupPrefRow>,
    pub vod_prefs: Vec<BackupVodRow>,
    pub reminders: Vec<Reminder>,
    pub recent: Vec<String>,
    #[serde(default)]
    pub protect_groups: Vec<String>,
    #[serde(default)]
    pub protect_channels: Vec<String>,
    #[serde(default)]
    pub protect_vcats: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct BackupPin {
    pub hash: String,
    pub generation: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct BackupHa {
    pub enabled: bool,
    pub host: String,
    pub port: u16,
    pub username: String,
    pub tls: String,
    pub pin: String,
    pub device_name: String,
    pub password: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct BackupPlaylist {
    pub id: u32,
    pub name: String,
    pub kind: PlaylistKind,
    pub source: String,
    pub hidden_groups: Vec<String>,
    pub hidden_movies: Vec<String>,
    pub hidden_series: Vec<String>,
    pub data: UserData,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct BackupDocument {
    pub created_unix: u64,
    pub app_version: String,
    pub active: Option<u32>,
    pub theme: Option<String>,
    pub language: Option<String>,
    pub ha: Option<BackupHa>,
    #[serde(default)]
    pub pin: Option<BackupPin>,
    pub playlists: Vec<BackupPlaylist>,
}

fn short(s: &str, max: usize) -> String {
    clean_text(s, max)
}

fn token(s: Option<String>, max: usize) -> Option<String> {
    s.map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty() && v.len() <= max && v.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-'))
}

fn clean_list(list: Vec<String>) -> Vec<String> {
    let mut seen = HashSet::new();
    list.into_iter()
        .take(MAX_LIST)
        .map(|n| short(&n, MAX_HIDDEN_NAME))
        .filter(|n| seen.insert(n.clone()))
        .collect()
}

fn valid_url(u: &str) -> bool {
    !u.is_empty() && u.len() <= MAX_URL_LEN && !u.chars().any(|c| c.is_control())
}

fn valid_ts(v: i64) -> bool {
    (0..=4_102_444_800).contains(&v)
}

fn valid_vod_key(k: &str) -> bool {
    let Some((p, id)) = k.split_once(':') else { return false };
    matches!(p, "m" | "s" | "e") && !id.is_empty() && id.len() <= 20 && id.bytes().all(|b| b.is_ascii_digit())
}

impl UserData {
    pub fn sanitized(self) -> UserData {
        let mut seen = HashSet::new();
        let channel_prefs: Vec<BackupPrefRow> = self
            .channel_prefs
            .into_iter()
            .filter(|r| valid_url(&r.url) && r.favorite_at.is_none_or(valid_ts) && seen.insert(r.url.clone()))
            .take(MAX_CHANNEL_PREFS as usize)
            .map(|r| BackupPrefRow {
                audio_delay_ms: crate::player::clamp_audio_delay(r.audio_delay_ms),
                audio_lang: r.audio_lang.map(|l| short(&l, 64)).filter(|l| !l.is_empty()),
                subtitle_lang: r.subtitle_lang.map(|l| short(&l, 64)).filter(|l| !l.is_empty()),
                name: r.name.map(|n| short(&n, 300)).filter(|n| !n.is_empty()),
                ..r
            })
            .collect();

        let mut seen = HashSet::new();
        let vod_prefs: Vec<BackupVodRow> = self
            .vod_prefs
            .into_iter()
            .filter(|r| valid_vod_key(&r.key) && r.item.len() <= 32 * 1024 && seen.insert(r.key.clone()))
            .filter_map(|r| {
                let item: VodItem = serde_json::from_str(&r.item).ok()?;
                let item = sanitize_item(&item)?;
                let episode = match r.episode.as_deref() {
                    Some(e) if e.len() <= 32 * 1024 => {
                        let e: Episode = serde_json::from_str(e).ok()?;
                        Some(serde_json::to_string(&sanitize_episode(&e)?).ok()?)
                    }
                    Some(_) => return None,
                    None => None,
                };
                if r.watched_at.is_some_and(|v| !valid_ts(v)) || r.favorite_at.is_some_and(|v| !valid_ts(v)) {
                    return None;
                }
                Some(BackupVodRow {
                    key: r.key,
                    kind: match item.kind {
                        crate::vod::VodKind::Movie => 0,
                        crate::vod::VodKind::Series => 1,
                    },
                    item: serde_json::to_string(&item).ok()?,
                    episode,
                    position_ms: r.position_ms.clamp(0, 86_400_000),
                    duration_ms: r.duration_ms.clamp(0, 86_400_000),
                    watched_at: r.watched_at,
                    favorite_at: r.favorite_at,
                })
            })
            .take(MAX_VOD_PREFS as usize)
            .collect();

        let mut seen = HashSet::new();
        let reminders: Vec<Reminder> = self
            .reminders
            .into_iter()
            .filter(|r| valid_url(&r.url) && valid_ts(r.start) && valid_ts(r.stop) && r.stop > r.start && seen.insert((r.url.clone(), r.start)))
            .take(MAX_REMINDERS as usize)
            .map(|r| Reminder { channel: short(&r.channel, 100), title: short(&r.title, 200), ..r })
            .collect();

        let mut seen = HashSet::new();
        let recent: Vec<String> = self.recent.into_iter().filter(|u| valid_url(u) && seen.insert(u.clone())).take(MAX_RECENT as usize).collect();

        let mut seen = HashSet::new();
        let group_order: Vec<String> = self
            .group_order
            .into_iter()
            .take(MAX_GROUP_ORDER)
            .map(|n| short(&n, MAX_GROUP_LEN))
            .filter(|n| seen.insert(n.clone()))
            .collect();

        let mut seen = HashSet::new();
        let protect_channels: Vec<String> =
            self.protect_channels.into_iter().filter(|u| valid_url(u) && seen.insert(u.clone())).take(MAX_LIST).collect();
        let protect_groups = clean_list(self.protect_groups);
        let protect_vcats: Vec<String> = clean_list(self.protect_vcats).into_iter().filter(|k| k.starts_with("m:") || k.starts_with("s:")).collect();

        UserData {
            group_order,
            protect_groups,
            protect_channels,
            protect_vcats,
            player: self.player.map(|p| PlayerSettings { buffer_profile: p.buffer_profile.min(2), aspect_mode: p.aspect_mode.min(4), ..p }),
            lipsync: self.lipsync.map(|l| GlobalAudioDelay { ms: crate::player::clamp_audio_delay(l.ms), ..l }),
            last: self.last.filter(|l| valid_url(&l.url)).map(|l| LastPlayed { group: l.group.map(|g| short(&g, MAX_GROUP_LEN)), ..l }),
            epg_url: self.epg_url.map(|u| u.trim().to_string()).filter(|u| u.len() <= 2048 && crate::net::parse_playlist_url(u).is_ok()),
            channel_prefs,
            vod_prefs,
            reminders,
            recent,
        }
    }
}

fn valid_source(kind: PlaylistKind, source: &str) -> bool {
    source.len() <= MAX_SOURCE_LEN
        && match kind {
            PlaylistKind::Url | PlaylistKind::Xtream => crate::net::parse_playlist_url(source).is_ok(),
            PlaylistKind::File => false,
        }
}

impl BackupDocument {
    pub fn sanitized(self) -> Result<BackupDocument, CoreError> {
        if self.playlists.len() > MAX_PLAYLISTS {
            return Err(err("Die Sicherung enthält zu viele Playlists", "The backup contains too many playlists"));
        }
        let mut ids = HashSet::new();
        let mut playlists = Vec::new();
        for p in self.playlists {
            if p.id == 0 || !ids.insert(p.id) {
                return Err(err("Die Sicherung ist beschädigt (Playlist-Kennung)", "The backup is damaged (playlist id)"));
            }
            if !valid_source(p.kind, &p.source) {
                return Err(err("Die Sicherung enthält eine ungültige Playlist-Adresse", "The backup contains an invalid playlist address"));
            }
            let name = short(&p.name, MAX_PLAYLIST_NAME);
            playlists.push(BackupPlaylist {
                name: if name.is_empty() { format!("Playlist {}", p.id) } else { name },
                hidden_groups: clean_list(p.hidden_groups),
                hidden_movies: clean_list(p.hidden_movies),
                hidden_series: clean_list(p.hidden_series),
                data: p.data.sanitized(),
                ..p
            });
        }
        let active = self.active.filter(|a| ids.contains(a));
        let ha = match self.ha {
            None => None,
            Some(h) => {
                let tls = match h.tls.as_str() {
                    "OFF" | "SYSTEM" | "PINNED" => h.tls,
                    _ => "OFF".to_string(),
                };
                Some(BackupHa {
                    enabled: h.enabled,
                    host: short(&h.host, 253),
                    port: h.port,
                    username: short(&h.username, 128),
                    tls,
                    pin: short(&h.pin, 200),
                    device_name: short(&h.device_name, 60),
                    password: h.password.filter(|p| !p.is_empty() && p.len() <= 256 && !p.chars().any(|c| c.is_control())),
                })
            }
        };
        Ok(BackupDocument {
            created_unix: self.created_unix,
            app_version: short(&self.app_version, 32),
            active,
            theme: token(self.theme, 24),
            language: token(self.language, 8),
            ha,
            pin: self.pin.filter(|p| crate::pin::valid_hash(&p.hash) && crate::pin::valid_generation(&p.generation)),
            playlists,
        })
    }
}

fn derive_key(password: &[u8], salt: &[u8], mem_kib: u32, time: u32, lanes: u32) -> Result<Zeroizing<[u8; 32]>, CoreError> {
    let params = Params::new(mem_kib, time, lanes, Some(32)).map_err(|_| err("Ungültige Schlüsselparameter", "Invalid key parameters"))?;
    let mut key = Zeroizing::new([0u8; 32]);
    Argon2::new(Algorithm::Argon2id, Version::V0x13, params)
        .hash_password_into(password, salt, key.as_mut())
        .map_err(|_| err("Schlüsselableitung fehlgeschlagen", "Key derivation failed"))?;
    Ok(key)
}

fn check_password(password: &str) -> Result<(), CoreError> {
    if password.chars().count() < MIN_PASSWORD_CHARS {
        return Err(CoreError::Backup {
            message: tf("Das Passwort braucht mindestens {n} Zeichen", "The password needs at least {n} characters", &[("n", &MIN_PASSWORD_CHARS)]),
        });
    }
    if password.len() > MAX_PASSWORD_BYTES {
        return Err(err("Das Passwort ist zu lang", "The password is too long"));
    }
    Ok(())
}

fn encrypt_with(doc: &BackupDocument, password: &str, mem_kib: u32, time: u32, lanes: u32) -> Result<Vec<u8>, CoreError> {
    check_password(password)?;
    let mut json = Zeroizing::new(serde_json::to_vec(doc).map_err(|e| CoreError::Backup { message: e.to_string() })?);
    let mut packed = Vec::new();
    {
        let mut gz = GzEncoder::new(&mut packed, Compression::default());
        gz.write_all(&json).and_then(|_| gz.try_finish()).map_err(|e| CoreError::Backup { message: e.to_string() })?;
    }
    json.zeroize();
    let packed = Zeroizing::new(packed);

    let mut salt = [0u8; SALT_LEN];
    let mut nonce = [0u8; NONCE_LEN];
    getrandom::fill(&mut salt).map_err(|_| err("Zufallsquelle nicht verfügbar", "Random source unavailable"))?;
    getrandom::fill(&mut nonce).map_err(|_| err("Zufallsquelle nicht verfügbar", "Random source unavailable"))?;

    let mut out = Vec::with_capacity(HEADER_LEN + packed.len() + TAG_LEN);
    out.extend_from_slice(MAGIC);
    out.push(FORMAT_VERSION);
    out.push(ALG_XCHACHA20POLY1305);
    out.extend_from_slice(&mem_kib.to_be_bytes());
    out.extend_from_slice(&time.to_be_bytes());
    out.extend_from_slice(&lanes.to_be_bytes());
    out.extend_from_slice(&salt);
    out.extend_from_slice(&nonce);

    let key = derive_key(password.as_bytes(), &salt, mem_kib, time, lanes)?;
    let cipher = XChaCha20Poly1305::new_from_slice(key.as_ref()).map_err(|_| err("Verschlüsselung fehlgeschlagen", "Encryption failed"))?;
    let ct = cipher
        .encrypt(&XNonce::try_from(&nonce[..]).map_err(|_| err("Verschlüsselung fehlgeschlagen", "Encryption failed"))?, Payload { msg: &packed, aad: &out })
        .map_err(|_| err("Verschlüsselung fehlgeschlagen", "Encryption failed"))?;
    out.extend_from_slice(&ct);
    if out.len() > MAX_BACKUP_BYTES {
        return Err(err("Die Sicherung ist zu groß", "The backup is too large"));
    }
    Ok(out)
}

#[uniffi::export]
pub fn backup_encrypt(doc: BackupDocument, password: String) -> Result<Vec<u8>, CoreError> {
    let doc = doc.sanitized()?;
    encrypt_with(&doc, &password, KDF_MEM_KIB, KDF_TIME, KDF_LANES)
}

fn be32(b: &[u8]) -> u32 {
    u32::from_be_bytes([b[0], b[1], b[2], b[3]])
}

#[uniffi::export]
pub fn backup_decrypt(data: Vec<u8>, password: String) -> Result<BackupDocument, CoreError> {
    if data.len() > MAX_BACKUP_BYTES {
        return Err(err("Die Datei ist zu groß für eine Sicherung", "The file is too large to be a backup"));
    }
    if data.len() < HEADER_LEN + TAG_LEN || &data[..4] != MAGIC {
        return Err(err("Das ist keine Fernvio-Sicherung", "This is not a Fernvio backup"));
    }
    if data[4] != FORMAT_VERSION {
        return Err(err("Die Sicherung stammt von einer neueren App-Version", "The backup was created by a newer app version"));
    }
    if data[5] != ALG_XCHACHA20POLY1305 {
        return Err(err("Unbekanntes Verschlüsselungsverfahren", "Unknown encryption method"));
    }
    let (mem, time, lanes) = (be32(&data[6..10]), be32(&data[10..14]), be32(&data[14..18]));
    if !(8..=KDF_MEM_KIB_MAX).contains(&mem) || !(1..=KDF_TIME_MAX).contains(&time) || !(1..=KDF_LANES_MAX).contains(&lanes) {
        return Err(err("Die Schlüsselparameter der Sicherung sind nicht zulässig", "The backup's key parameters are not allowed"));
    }
    if password.is_empty() || password.len() > MAX_PASSWORD_BYTES {
        return Err(err("Falsches Passwort oder beschädigte Datei", "Wrong password or damaged file"));
    }
    let salt = &data[18..18 + SALT_LEN];
    let nonce = &data[18 + SALT_LEN..HEADER_LEN];
    let key = derive_key(password.as_bytes(), salt, mem, time, lanes)?;
    let cipher = XChaCha20Poly1305::new_from_slice(key.as_ref()).map_err(|_| err("Entschlüsselung fehlgeschlagen", "Decryption failed"))?;
    let packed = Zeroizing::new(
        cipher
            .decrypt(&XNonce::try_from(nonce).map_err(|_| err("Entschlüsselung fehlgeschlagen", "Decryption failed"))?, Payload { msg: &data[HEADER_LEN..], aad: &data[..HEADER_LEN] })
            .map_err(|_| err("Falsches Passwort oder beschädigte Datei", "Wrong password or damaged file"))?,
    );
    let mut json = Zeroizing::new(Vec::new());
    let mut limited = GzDecoder::new(&packed[..]).take(MAX_PLAIN_BYTES + 1);
    limited.read_to_end(&mut json).map_err(|_| err("Die Sicherung ist beschädigt", "The backup is damaged"))?;
    if json.len() as u64 > MAX_PLAIN_BYTES {
        return Err(err("Die Sicherung ist beschädigt (zu groß entpackt)", "The backup is damaged (unpacks too large)"));
    }
    let doc: BackupDocument = serde_json::from_slice(&json).map_err(|_| err("Die Sicherung ist beschädigt", "The backup is damaged"))?;
    doc.sanitized()
}

#[uniffi::export]
pub fn backup_file_name(unix: u64) -> String {
    let days = (unix / 86_400) as i64;
    let secs = unix % 86_400;
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("fernvio-{y:04}{m:02}{d:02}-{:02}{:02}.fvbak", secs / 3600, (secs % 3600) / 60)
}

#[uniffi::export]
impl PlaylistStore {
    pub fn export_user_data(&self) -> Result<UserData, CoreError> {
        let db = self.lock();
        let mut channel_prefs = Vec::new();
        {
            let mut st = db
                .prepare(
                    "SELECT url, favorite_at, audio_delay_ms, audio_lang, subtitle_lang, name FROM channel_pref LIMIT ?1",
                )
                .map_err(db_err)?;
            let rows = st
                .query_map([MAX_CHANNEL_PREFS], |r| {
                    Ok(BackupPrefRow {
                        url: r.get(0)?,
                        favorite_at: r.get(1)?,
                        audio_delay_ms: r.get(2)?,
                        audio_lang: r.get(3)?,
                        subtitle_lang: r.get(4)?,
                        name: r.get(5)?,
                    })
                })
                .map_err(db_err)?;
            for r in rows {
                channel_prefs.push(r.map_err(db_err)?);
            }
        }
        let mut vod_prefs = Vec::new();
        {
            let mut st = db
                .prepare(
                    "SELECT key, kind, item, episode, position_ms, duration_ms, watched_at, favorite_at FROM vod_pref LIMIT ?1",
                )
                .map_err(db_err)?;
            let rows = st
                .query_map([MAX_VOD_PREFS], |r| {
                    Ok(BackupVodRow {
                        key: r.get(0)?,
                        kind: r.get(1)?,
                        item: r.get(2)?,
                        episode: r.get(3)?,
                        position_ms: r.get(4)?,
                        duration_ms: r.get(5)?,
                        watched_at: r.get(6)?,
                        favorite_at: r.get(7)?,
                    })
                })
                .map_err(db_err)?;
            for r in rows {
                vod_prefs.push(r.map_err(db_err)?);
            }
        }
        let mut reminders = Vec::new();
        {
            let mut st = db.prepare("SELECT url, channel, title, start, stop FROM reminder LIMIT ?1").map_err(db_err)?;
            let rows = st
                .query_map([MAX_REMINDERS], |x| Ok(Reminder { url: x.get(0)?, channel: x.get(1)?, title: x.get(2)?, start: x.get(3)?, stop: x.get(4)? }))
                .map_err(db_err)?;
            for r in rows {
                reminders.push(r.map_err(db_err)?);
            }
        }
        let recent: Vec<String> = {
            let mut st = db.prepare("SELECT url FROM recent ORDER BY at ASC LIMIT ?1").map_err(db_err)?;
            let rows = st.query_map([MAX_RECENT], |r| r.get(0)).map_err(db_err)?;
            rows.collect::<Result<_, _>>().map_err(db_err)?
        };
        drop(db);
        let (protect_groups, protect_channels) = self.protection_lists()?;
        let protect_vcats = self.all_vcats()?;
        Ok(UserData {
            protect_groups,
            protect_channels,
            protect_vcats,
            group_order: self.group_order()?,
            player: Some(self.player_settings()?),
            lipsync: Some(self.global_audio_delay()?),
            last: self.last_played()?,
            epg_url: self.epg_source_url()?,
            channel_prefs,
            vod_prefs,
            reminders,
            recent,
        }
        .sanitized())
    }

    pub fn import_user_data(&self, data: UserData) -> Result<(), CoreError> {
        let data = data.sanitized();
        {
            let mut db = self.lock();
            let tx = db.transaction().map_err(db_err)?;
            for table in ["channel_pref", "vod_pref", "reminder", "recent"] {
                tx.execute(&format!("DELETE FROM {table}"), []).map_err(db_err)?;
            }
            tx.execute("DELETE FROM setting WHERE key IN ('group_order', 'player', 'lipsync', 'last', 'epg_url')", []).map_err(db_err)?;
            for r in &data.channel_prefs {
                tx.execute(
                    "INSERT INTO channel_pref (url, favorite_at, audio_delay_ms, audio_lang, subtitle_lang, name)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                    params![r.url, r.favorite_at, r.audio_delay_ms, r.audio_lang, r.subtitle_lang, r.name],
                )
                .map_err(db_err)?;
            }
            for r in &data.vod_prefs {
                tx.execute(
                    "INSERT INTO vod_pref (key, kind, item, episode, position_ms, duration_ms, watched_at, favorite_at)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
                    params![r.key, r.kind, r.item, r.episode, r.position_ms, r.duration_ms, r.watched_at, r.favorite_at],
                )
                .map_err(db_err)?;
            }
            for r in &data.reminders {
                tx.execute(
                    "INSERT OR REPLACE INTO reminder (url, start, stop, channel, title) VALUES (?1, ?2, ?3, ?4, ?5)",
                    params![r.url, r.start, r.stop, r.channel, r.title],
                )
                .map_err(db_err)?;
            }
            tx.execute_batch("DELETE FROM protect_group; DELETE FROM protect_channel; DELETE FROM protect_vcat;").map_err(db_err)?;
            tx.execute("DELETE FROM setting WHERE key = 'protect_gen'", []).map_err(db_err)?;
            if let Some(generation) = crate::pin::generation() {
                for g in &data.protect_groups {
                    tx.execute("INSERT OR IGNORE INTO protect_group (name) VALUES (?1)", [g]).map_err(db_err)?;
                }
                for k in &data.protect_vcats {
                    tx.execute("INSERT OR IGNORE INTO protect_vcat (key) VALUES (?1)", [k]).map_err(db_err)?;
                }
                for u in &data.protect_channels {
                    tx.execute("INSERT OR IGNORE INTO protect_channel (url) VALUES (?1)", [u]).map_err(db_err)?;
                }
                tx.execute("INSERT OR REPLACE INTO setting (key, value) VALUES ('protect_gen', ?1)", [generation]).map_err(db_err)?;
            }
            for (i, url) in data.recent.iter().enumerate() {
                tx.execute("INSERT OR REPLACE INTO recent (url, at) VALUES (?1, ?2)", params![url, i as i64 + 1]).map_err(db_err)?;
            }
            tx.commit().map_err(db_err)?;
        }
        self.set_group_order(data.group_order)?;
        if let Some(p) = data.player {
            self.set_player_settings(p)?;
        }
        if let Some(l) = data.lipsync {
            self.set_global_audio_delay(l)?;
        }
        if let Some(l) = data.last {
            self.set_last_played(l)?;
        }
        self.set_epg_source_url(data.epg_url)?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PW: &str = "correct horse battery";

    fn sample() -> BackupDocument {
        let item = VodItem {
            kind: crate::vod::VodKind::Movie,
            id: "42".into(),
            name: "Film".into(),
            poster: Some("https://img.example/p.jpg".into()),
            year: Some(2020),
            rating: Some(7.5),
            category: Some("Drama".into()),
            plot: None,
            url: None,
        };
        BackupDocument {
            created_unix: 1_800_000_000,
            app_version: "0.16.0".into(),
            active: Some(2),
            theme: Some("cinema".into()),
            language: Some("de".into()),
            pin: Some(BackupPin { hash: format!("{}${}", "c2FsdHNhbHRzYWx0", "A".repeat(43)), generation: "gen1".into() }),
            ha: Some(BackupHa {
                enabled: true,
                host: "ha.local".into(),
                port: 8883,
                username: "u".into(),
                tls: "PINNED".into(),
                pin: "AB:CD".into(),
                device_name: "Wohnzimmer".into(),
                password: Some("geheim".into()),
            }),
            playlists: vec![
                BackupPlaylist {
                    id: 2,
                    name: "Zuhause".into(),
                    kind: PlaylistKind::Xtream,
                    source: "http://panel.example/get.php?username=a&password=b&type=m3u_plus".into(),
                    hidden_groups: vec!["Adult".into(), "Adult".into()],
                    hidden_movies: vec![],
                    hidden_series: vec!["X".into()],
                    data: UserData {
                        group_order: vec!["A".into(), "B".into()],
                        player: Some(PlayerSettings { prefer_software_decoder: true, buffer_profile: 2, aspect_mode: 1, reverse_zapping: true, resume_last_channel: true, match_frame_rate: false }),
                        lipsync: Some(GlobalAudioDelay { enabled: true, ms: 120 }),
                        last: Some(LastPlayed { url: "http://x/1".into(), group: Some("A".into()), from_favorites: true }),
                        epg_url: Some("https://epg.example/guide.xml.gz".into()),
                        channel_prefs: vec![BackupPrefRow { url: "http://x/1".into(), favorite_at: Some(1_700_000_000), audio_delay_ms: 80, audio_lang: Some("de".into()), subtitle_lang: None, name: Some("Eins".into()) }],
                        vod_prefs: vec![BackupVodRow {
                            key: "m:42".into(),
                            kind: 0,
                            item: serde_json::to_string(&item).unwrap(),
                            episode: None,
                            position_ms: 5000,
                            duration_ms: 90_000,
                            watched_at: Some(1_700_000_001),
                            favorite_at: Some(1_700_000_002),
                        }],
                        reminders: vec![Reminder { url: "http://x/1".into(), channel: "Eins".into(), title: "Show".into(), start: 1_900_000_000, stop: 1_900_003_600 }],
                        recent: vec!["http://x/1".into(), "http://x/2".into()],
                        protect_groups: vec!["18+".into()],
                        protect_channels: vec!["http://x/2".into()],
                        protect_vcats: vec!["m:Erotik".into()],
                    },
                },
            ],
        }
    }

    fn enc(doc: &BackupDocument) -> Vec<u8> {
        encrypt_with(doc, PW, 8, 1, 1).unwrap()
    }

    #[test]
    fn roundtrip_keeps_everything_and_dedupes() {
        let doc = sample();
        let blob = enc(&doc);
        assert_eq!(&blob[..4], MAGIC);
        let back = backup_decrypt(blob, PW.into()).unwrap();
        let mut expect = doc.sanitized().unwrap();
        assert_eq!(back, expect);
        assert_eq!(back.playlists[0].hidden_groups, vec!["Adult"]);
        expect.playlists[0].data.recent.reverse();
        assert_ne!(back, expect);
    }

    #[test]
    fn old_backups_without_protection_still_load() {
        let mut v = serde_json::to_value(sample()).unwrap();
        v.as_object_mut().unwrap().remove("pin");
        for p in v["playlists"].as_array_mut().unwrap() {
            let d = p["data"].as_object_mut().unwrap();
            d.remove("protect_groups");
            d.remove("protect_channels");
        }
        let doc: BackupDocument = serde_json::from_value(v).unwrap();
        let doc = doc.sanitized().unwrap();
        assert!(doc.pin.is_none());
        assert!(doc.playlists[0].data.protect_groups.is_empty());
    }

    #[test]
    fn hostile_pin_data_is_dropped() {
        let mut doc = sample();
        doc.pin = Some(BackupPin { hash: "nicht$gültig".into(), generation: "g".into() });
        doc.playlists[0].data.protect_channels = vec!["".into(), "http://x/a\nb".into(), "http://x/ok".into()];
        let doc = doc.sanitized().unwrap();
        assert!(doc.pin.is_none());
        assert_eq!(doc.playlists[0].data.protect_channels, vec!["http://x/ok"]);
    }

    #[test]
    fn production_parameters_roundtrip() {
        let blob = backup_encrypt(sample(), PW.into()).unwrap();
        assert_eq!(be32(&blob[6..10]), KDF_MEM_KIB);
        assert!(backup_decrypt(blob, PW.into()).is_ok());
    }

    #[test]
    fn wrong_password_and_no_plaintext_leak() {
        let blob = enc(&sample());
        assert!(backup_decrypt(blob.clone(), "wrong password!".into()).is_err());
        assert!(backup_decrypt(blob.clone(), String::new()).is_err());
        let hay = String::from_utf8_lossy(&blob);
        for needle in ["panel.example", "geheim", "Zuhause", "username"] {
            assert!(!hay.contains(needle), "{needle} im Klartext");
        }
    }

    #[test]
    fn every_single_byte_flip_is_rejected() {
        let blob = enc(&sample());
        for i in 0..blob.len() {
            let mut bad = blob.clone();
            bad[i] ^= 0x01;
            assert!(backup_decrypt(bad, PW.into()).is_err(), "Byte {i} unbemerkt verändert");
        }
    }

    #[test]
    fn truncation_extension_and_garbage_are_rejected() {
        let blob = enc(&sample());
        for len in [0, 3, 4, HEADER_LEN, HEADER_LEN + TAG_LEN, blob.len() - 1] {
            assert!(backup_decrypt(blob[..len].to_vec(), PW.into()).is_err(), "Länge {len}");
        }
        let mut longer = blob.clone();
        longer.push(0);
        assert!(backup_decrypt(longer, PW.into()).is_err());
        assert!(backup_decrypt(vec![0u8; 1000], PW.into()).is_err());
        assert!(backup_decrypt(b"FVBK".to_vec(), PW.into()).is_err());
        assert!(backup_decrypt(vec![0xff; MAX_BACKUP_BYTES + 1], PW.into()).is_err());
    }

    #[test]
    fn hostile_kdf_parameters_are_refused_before_any_work() {
        let blob = enc(&sample());
        for (off, val) in [(6usize, KDF_MEM_KIB_MAX + 1), (6, 0), (6, u32::MAX), (10, KDF_TIME_MAX + 1), (10, 0), (14, KDF_LANES_MAX + 1), (14, 0)] {
            let mut bad = blob.clone();
            bad[off..off + 4].copy_from_slice(&val.to_be_bytes());
            let started = std::time::Instant::now();
            assert!(backup_decrypt(bad, PW.into()).is_err());
            assert!(started.elapsed() < Duration::from_millis(500));
        }
    }

    #[test]
    fn version_and_algorithm_are_checked() {
        let blob = enc(&sample());
        let mut v = blob.clone();
        v[4] = 2;
        assert!(backup_decrypt(v, PW.into()).is_err());
        let mut a = blob.clone();
        a[5] = 9;
        assert!(backup_decrypt(a, PW.into()).is_err());
    }

    #[test]
    fn short_and_huge_passwords_are_refused_on_export() {
        assert!(backup_encrypt(sample(), "kurz".into()).is_err());
        assert!(backup_encrypt(sample(), "x".repeat(MAX_PASSWORD_BYTES + 1)).is_err());
    }

    #[test]
    fn nonce_and_salt_are_fresh_each_time() {
        let a = enc(&sample());
        let b = enc(&sample());
        assert_ne!(a[18..HEADER_LEN], b[18..HEADER_LEN]);
        assert_ne!(a, b);
    }

    fn seal(plain: &[u8]) -> Vec<u8> {
        let mut packed = Vec::new();
        {
            let mut gz = GzEncoder::new(&mut packed, Compression::best());
            gz.write_all(plain).unwrap();
            gz.try_finish().unwrap();
        }
        let salt = [7u8; SALT_LEN];
        let nonce = [9u8; NONCE_LEN];
        let mut out = Vec::new();
        out.extend_from_slice(MAGIC);
        out.push(FORMAT_VERSION);
        out.push(ALG_XCHACHA20POLY1305);
        out.extend_from_slice(&8u32.to_be_bytes());
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(&salt);
        out.extend_from_slice(&nonce);
        let key = derive_key(PW.as_bytes(), &salt, 8, 1, 1).unwrap();
        let cipher = XChaCha20Poly1305::new_from_slice(key.as_ref()).unwrap();
        let ct = cipher.encrypt(&XNonce::try_from(&nonce[..]).unwrap(), Payload { msg: &packed, aad: &out }).unwrap();
        out.extend_from_slice(&ct);
        out
    }

    #[test]
    fn decompression_bomb_is_stopped() {
        let bomb = vec![b' '; (MAX_PLAIN_BYTES + 10) as usize];
        let blob = seal(&bomb);
        assert!(blob.len() < MAX_BACKUP_BYTES);
        let started = std::time::Instant::now();
        assert!(backup_decrypt(blob, PW.into()).is_err());
        assert!(started.elapsed() < Duration::from_secs(20));
    }

    #[test]
    fn authentic_but_hostile_documents_are_sanitized_or_refused() {
        assert!(backup_decrypt(seal(b"not json"), PW.into()).is_err());
        assert!(backup_decrypt(seal(b"{}"), PW.into()).is_err());

        let mut doc = sample();
        doc.playlists[0].source = "file:///data/data/de.iptvplayer.app/secret".into();
        assert!(backup_decrypt(seal(&serde_json::to_vec(&doc).unwrap()), PW.into()).is_err());

        let mut doc = sample();
        doc.playlists[0].source = "content://x/y".into();
        doc.playlists[0].kind = PlaylistKind::File;
        assert!(backup_decrypt(seal(&serde_json::to_vec(&doc).unwrap()), PW.into()).is_err());

        let mut doc = sample();
        doc.playlists.push(doc.playlists[0].clone());
        assert!(backup_decrypt(seal(&serde_json::to_vec(&doc).unwrap()), PW.into()).is_err());

        let mut doc = sample();
        doc.playlists[0].id = 0;
        assert!(backup_decrypt(seal(&serde_json::to_vec(&doc).unwrap()), PW.into()).is_err());

        let mut doc = sample();
        let p = doc.playlists[0].clone();
        doc.playlists = (1..=MAX_PLAYLISTS as u32 + 1).map(|i| BackupPlaylist { id: i, ..p.clone() }).collect();
        assert!(backup_decrypt(seal(&serde_json::to_vec(&doc).unwrap()), PW.into()).is_err());

        let mut doc = sample();
        doc.active = Some(99);
        doc.theme = Some("../../etc/passwd".into());
        doc.language = Some("x".repeat(500));
        doc.playlists[0].name = "\u{202e}evil\n".repeat(50);
        let ha = doc.ha.as_mut().unwrap();
        ha.tls = "NONE".into();
        ha.host = "h\u{0}ost".into();
        let d = &mut doc.playlists[0].data;
        d.channel_prefs.push(BackupPrefRow { url: "x".repeat(MAX_URL_LEN + 1), ..Default::default() });
        d.channel_prefs.push(BackupPrefRow { url: "http://ok/1".into(), audio_delay_ms: i32::MAX, favorite_at: Some(-5), ..Default::default() });
        d.vod_prefs.push(BackupVodRow { key: "x:1; DROP TABLE vod_pref".into(), ..Default::default() });
        d.vod_prefs.push(BackupVodRow { key: "m:7".into(), item: "{".into(), ..Default::default() });
        d.reminders.push(Reminder { url: "u".into(), channel: "c".into(), title: "t".into(), start: 10, stop: 5 });
        d.epg_url = Some("file:///etc/passwd".into());
        d.recent = (0..100).map(|i| format!("http://x/{i}")).collect();
        d.group_order = (0..30_000).map(|i| format!("g{i}")).collect();
        let back = backup_decrypt(seal(&serde_json::to_vec(&doc).unwrap()), PW.into()).unwrap();
        assert_eq!(back.active, None);
        assert_eq!(back.theme, None);
        assert_eq!(back.language, None);
        assert_eq!(back.ha.as_ref().unwrap().tls, "OFF");
        assert_eq!(back.ha.as_ref().unwrap().host, "host");
        let p = &back.playlists[0];
        assert!(p.name.chars().count() <= MAX_PLAYLIST_NAME && !p.name.contains('\u{202e}') && !p.name.contains('\n'));
        let d = &p.data;
        assert_eq!(d.channel_prefs.iter().filter(|r| r.url.len() > MAX_URL_LEN).count(), 0);
        assert!(d.channel_prefs.iter().all(|r| r.audio_delay_ms.abs() <= 10_000));
        assert!(d.vod_prefs.iter().all(|r| r.key == "m:42"));
        assert!(d.reminders.iter().all(|r| r.stop > r.start));
        assert_eq!(d.epg_url, None);
        assert_eq!(d.recent.len(), MAX_RECENT as usize);
        assert_eq!(d.group_order.len(), MAX_GROUP_ORDER);
    }

    #[test]
    fn mutated_and_random_blobs_never_panic() {
        let blob = enc(&sample());
        let mut x: u64 = 0x9E37_79B9_7F4A_7C15;
        let mut next = move || {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            x
        };
        for _ in 0..1500 {
            let mut b = blob.clone();
            match next() % 5 {
                0 => b.truncate((next() as usize) % b.len()),
                1 => {
                    let i = (next() as usize) % b.len();
                    b[i] = next() as u8;
                }
                2 => {
                    let i = (next() as usize) % b.len();
                    b.insert(i, next() as u8);
                }
                3 => b = (0..(next() % 400) as usize).map(|_| next() as u8).collect(),
                _ => {
                    let i = (next() as usize) % HEADER_LEN.min(b.len());
                    b[i] = next() as u8;
                    b[4] = FORMAT_VERSION;
                }
            }
            let _ = backup_decrypt(b, PW.into());
        }
    }

    #[test]
    fn file_name_is_dated_and_safe() {
        assert_eq!(backup_file_name(0), "fernvio-19700101-0000.fvbak");
        assert_eq!(backup_file_name(1_800_000_000 + 3600 * 5 + 60 * 7), "fernvio-20270115-1307.fvbak");
        assert!(crate::smb::valid_file_name(&backup_file_name(1_800_000_000)));
    }

    fn tmp_store(name: &str) -> PlaylistStore {
        let dir = std::env::temp_dir().join(format!("iptv-bk-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        PlaylistStore::new(dir.join("playlist.db").to_string_lossy().into_owned()).unwrap()
    }

    #[test]
    fn store_export_import_roundtrip_replaces_existing_data() {
        let _l = crate::pin::test_lock();
        let src = tmp_store("src");
        let mut data = sample().playlists.remove(0).data;
        data.reminders[0].start = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64 + 3600;
        data.reminders[0].stop = data.reminders[0].start + 3600;
        src.import_user_data(data.clone()).unwrap();
        let exported = src.export_user_data().unwrap();
        assert_eq!(exported.group_order, data.group_order);
        assert_eq!(exported.player, data.player);
        assert_eq!(exported.lipsync, data.lipsync);
        assert_eq!(exported.last, data.last);
        assert_eq!(exported.epg_url, data.epg_url);
        assert_eq!(exported.channel_prefs, data.channel_prefs);
        assert_eq!(exported.vod_prefs, data.vod_prefs);
        assert_eq!(exported.reminders, data.reminders);
        assert_eq!(exported.recent, data.recent);

        let dst = tmp_store("dst");
        dst.set_channel_prefs("http://old/9".into(), crate::store::ChannelPrefs { favorite: true, ..Default::default() }).unwrap();
        dst.import_user_data(exported.clone()).unwrap();
        assert_eq!(dst.export_user_data().unwrap(), exported);
        assert!(!dst.export_user_data().unwrap().channel_prefs.iter().any(|r| r.url == "http://old/9"));
        assert_eq!(dst.vod_favorites(crate::vod::VodKind::Movie).unwrap().len(), 1);

        dst.import_user_data(UserData::default()).unwrap();
        let empty = dst.export_user_data().unwrap();
        assert!(empty.channel_prefs.is_empty() && empty.vod_prefs.is_empty() && empty.recent.is_empty() && empty.epg_url.is_none());
    }

    #[test]
    fn hostile_user_data_never_reaches_the_database() {
        let st = tmp_store("hostile");
        let bad = UserData {
            channel_prefs: vec![BackupPrefRow { url: "http://a/'); DROP TABLE channel_pref;--".into(), favorite_at: Some(1), ..Default::default() }],
            vod_prefs: vec![BackupVodRow { key: "m:1".into(), item: "{\"kind\":\"Movie\",\"id\":\"../x\",\"name\":\"n\"}".into(), ..Default::default() }],
            epg_url: Some("javascript:alert(1)".into()),
            ..Default::default()
        };
        st.import_user_data(bad).unwrap();
        let out = st.export_user_data().unwrap();
        assert_eq!(out.channel_prefs.len(), 1);
        assert!(out.vod_prefs.is_empty());
        assert_eq!(out.epg_url, None);
    }
}
