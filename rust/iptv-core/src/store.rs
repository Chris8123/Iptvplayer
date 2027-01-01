use crate::lang::{t, tf};
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OptionalExtension, Transaction};

use crate::catchup::{self, Catchup};
use crate::m3u::{self, Channel, Group};
use crate::net::{self, FetchLimits};
use crate::xtream::{self, Account};
use crate::player::ChannelPosition;
use crate::CoreError;

pub const MAX_LIVE: usize = 300_000;

const MAX_M3U_ENTRIES: usize = 5_000_000;

const MAX_PAGE: u32 = 50_000;

const SCHEMA: &str = "
PRAGMA journal_mode = WAL;
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS grp (id INTEGER PRIMARY KEY, name TEXT);
CREATE TABLE IF NOT EXISTS channel (
    id INTEGER PRIMARY KEY, grp INTEGER NOT NULL, name TEXT NOT NULL, url TEXT NOT NULL,
    tvg_id TEXT, tvg_name TEXT, logo TEXT, user_agent TEXT, referrer TEXT, number INTEGER);
CREATE INDEX IF NOT EXISTS channel_grp ON channel (grp, id);
CREATE INDEX IF NOT EXISTS channel_url ON channel (url);
CREATE TABLE IF NOT EXISTS channel_pref (
    url TEXT PRIMARY KEY, favorite_at INTEGER, audio_delay_ms INTEGER NOT NULL DEFAULT 0,
    audio_lang TEXT, subtitle_lang TEXT, name TEXT);
CREATE TABLE IF NOT EXISTS setting (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS archive (url TEXT PRIMARY KEY, days INTEGER NOT NULL, source TEXT);
CREATE TABLE IF NOT EXISTS vod_pref (
    key TEXT PRIMARY KEY, kind INTEGER NOT NULL, item TEXT NOT NULL, episode TEXT,
    position_ms INTEGER NOT NULL DEFAULT 0, duration_ms INTEGER NOT NULL DEFAULT 0,
    watched_at INTEGER, favorite_at INTEGER);
CREATE TABLE IF NOT EXISTS reminder (
    url TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL,
    channel TEXT NOT NULL, title TEXT NOT NULL, PRIMARY KEY (url, start));
CREATE TABLE IF NOT EXISTS recent (url TEXT PRIMARY KEY, at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS watch_time (day INTEGER NOT NULL, channel TEXT NOT NULL, secs INTEGER NOT NULL,
    PRIMARY KEY (day, channel));
CREATE TABLE IF NOT EXISTS protect_group (name TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS protect_channel (url TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS protect_vcat (key TEXT PRIMARY KEY);
";

const VISIBLE: &str = "c.url NOT IN (SELECT url FROM protect_channel)
    AND NOT EXISTS (SELECT 1 FROM channel c2 JOIN grp g2 ON g2.id = c2.grp
                    JOIN protect_group pg ON pg.name = COALESCE(g2.name, '') WHERE c2.url = c.url)";

pub const WATCH_DAYS: i64 = 30;
const MAX_PROTECTED: u32 = 20_000;
pub const MAX_GROUP_ORDER: usize = 20_000;

const MAX_WATCH_STEP: u32 = 120;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WatchStats {
    pub today_secs: u64,
    pub favourite: Option<String>,
}

pub const MAX_RECENT: u32 = 10;

pub const MAX_REMINDERS: u32 = 200;

const REMINDER_GRACE_SECS: i64 = 15 * 60;

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
pub struct Reminder {
    pub url: String,
    pub channel: String,
    pub title: String,
    pub start: i64,
    pub stop: i64,
}

const EPG_SCHEMA: &str = "
PRAGMA journal_mode = WAL;
CREATE TABLE IF NOT EXISTS epg (channel TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL,
    title TEXT NOT NULL, descr TEXT);
CREATE INDEX IF NOT EXISTS epg_ch ON epg (channel, start);
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
";

const EPG_PAST_SECS: i64 = 2 * 3600;
const EPG_FUTURE_SECS: i64 = 4 * 86_400;
pub const MAX_EPG_PAST_DAYS: i64 = 7;

pub const MAX_EPG_PROGRAMMES: u64 = 1_000_000;

const MAX_EPG_PAGE: u32 = 500;

const MAX_API_EPG_CHANNELS: usize = 3_000;

const API_EPG_DEADLINE: std::time::Duration = std::time::Duration::from_secs(600);

const API_EPG_GIVE_UP: usize = 20;

const MAX_NAME_TARGETS: usize = 8;

const MAX_XMLTV_ALIASES: usize = 50_000;

const MAX_NOW_NEXT: usize = 20_000;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EpgSummary {
    pub programmes: u64,

    pub channels: u64,
    pub imported_at_unix: u64,

    pub invalid: u64,

    pub truncated: bool,

    pub source: String,

    pub note: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NowNext {
    pub tvg_id: String,
    pub current: Option<crate::epg::Programme>,
    pub next: Option<crate::epg::Programme>,
}

pub const MAX_CHANNEL_PREFS: u32 = 50_000;

const MAX_LANG_LEN: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq, Default, uniffi::Record)]
pub struct ChannelPrefs {
    pub favorite: bool,

    pub audio_delay_ms: i32,

    pub audio_lang: Option<String>,

    pub subtitle_lang: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
pub struct PlayerSettings {
    pub prefer_software_decoder: bool,

    pub buffer_profile: u8,

    pub aspect_mode: u8,

    pub reverse_zapping: bool,

    pub resume_last_channel: bool,

    #[serde(default = "enabled")]
    pub match_frame_rate: bool,
}

fn enabled() -> bool {
    true
}

impl Default for PlayerSettings {
    fn default() -> Self {
        Self { prefer_software_decoder: false, buffer_profile: 1, aspect_mode: 0, reverse_zapping: false, resume_last_channel: false, match_frame_rate: true }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, serde::Serialize, serde::Deserialize, uniffi::Record)]
pub struct GlobalAudioDelay {
    pub enabled: bool,

    pub ms: i32,
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
pub struct LastPlayed {
    pub url: String,

    pub group: Option<String>,

    pub from_favorites: bool,
}

fn clean_lang(v: Option<String>) -> Option<String> {
    v.map(|s| crate::sanitize::clean_text(&s, MAX_LANG_LEN)).filter(|s| !s.is_empty())
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ImportSummary {
    pub live_channels: u32,
    pub groups: u32,

    pub vod_entries: u32,
    pub skipped_entries: u32,

    pub truncated: bool,

    pub via_xtream_api: bool,
    pub imported_at_unix: u64,
    pub epg_urls: Vec<String>,
}

#[derive(uniffi::Object)]
pub struct PlaylistStore {
    pub(crate) db: Mutex<Connection>,
    path: String,
    epg: Mutex<Connection>,
    epg_path: String,

    pub(crate) vod: Mutex<Connection>,
    pub(crate) vod_path: String,
}

const OPEN_TRIES: u32 = 3;

fn is_damaged(e: &rusqlite::Error) -> bool {
    use rusqlite::ErrorCode;
    matches!(e.sqlite_error_code(), Some(ErrorCode::DatabaseCorrupt | ErrorCode::NotADatabase | ErrorCode::Unknown))
}

pub(crate) fn open_or_recreate(path: &str, schema: &str, keep_damaged: bool) -> Result<Connection, CoreError> {
    let open = |p: &str| -> rusqlite::Result<Connection> {
        let c = Connection::open(p)?;
        c.execute_batch(schema)?;
        Ok(c)
    };
    let mut tries = 1;
    let conn = loop {
        match open(path) {
            Ok(c) => break c,
            Err(e) if is_damaged(&e) => {
                for suffix in ["", "-wal", "-shm"] {
                    let file = format!("{path}{suffix}");
                    if !keep_damaged || std::fs::rename(&file, format!("{path}.damaged{suffix}")).is_err() {
                        let _ = std::fs::remove_file(&file);
                    }
                }
                break open(path).map_err(db_err)?;
            }
            Err(e) if tries >= OPEN_TRIES => return Err(db_err(e)),
            Err(_) => {
                std::thread::sleep(std::time::Duration::from_millis(100 * u64::from(tries)));
                tries += 1;
            }
        }
    };
    let _ = conn.busy_timeout(std::time::Duration::from_secs(10));
    Ok(conn)
}

pub(crate) fn db_err(e: rusqlite::Error) -> CoreError {
    CoreError::Database { message: e.to_string() }
}

fn is_vod(url: &str) -> bool {
    let path = url.split(['?', '#']).next().unwrap_or(url);
    path.contains("/movie/") || path.contains("/series/")
}

struct Writer<'a> {
    tx: &'a Transaction<'a>,
    groups: HashMap<Option<String>, i64>,
    live: usize,
    vod: u32,
    error: Option<rusqlite::Error>,
    mask: Option<&'a Account>,

    separators: u32,
}

impl Writer<'_> {
    fn group_id(&mut self, name: Option<String>) -> rusqlite::Result<i64> {
        if let Some(&id) = self.groups.get(&name) {
            return Ok(id);
        }
        self.tx.execute("INSERT INTO grp (name) VALUES (?1)", params![name])?;
        let id = self.tx.last_insert_rowid();
        self.groups.insert(name, id);
        Ok(id)
    }

    fn add(&mut self, c: Channel, catchup: Option<Catchup>) -> bool {
        if is_vod(&c.url) {
            self.vod = self.vod.saturating_add(1);
            return true;
        }
        if crate::display::is_separator(&c.name) {
            self.separators = self.separators.saturating_add(1);
            return true;
        }
        if self.live >= MAX_LIVE {
            return false;
        }
        let url = match self.mask {
            Some(acc) => acc.mask(&c.url),
            None => c.url,
        };
        let res = self.group_id(c.group).and_then(|g| {
            self.tx
                .prepare_cached(
                    "INSERT INTO channel (grp, name, url, tvg_id, tvg_name, logo, user_agent, referrer, number)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                )?
                .execute(params![g, c.name, url, c.tvg_id, c.tvg_name, c.logo, c.user_agent, c.referrer, c.number])?;
            let Some((days, source)) = catchup.and_then(|k| k.template(&url).map(|t| (k.days, t))) else { return Ok(0) };
            let source = self.mask.map_or(source.clone(), |acc| acc.mask(&source));
            self.tx.prepare_cached("INSERT OR REPLACE INTO archive (url, days, source) VALUES (?1, ?2, ?3)")?.execute(params![url, days, source])
        });
        match res {
            Ok(_) => {
                self.live += 1;
                true
            }
            Err(e) => {
                self.error = Some(e);
                false
            }
        }
    }
}

#[uniffi::export]
impl PlaylistStore {
    #[uniffi::constructor]
    pub fn new(path: String) -> Result<Self, CoreError> {
        let conn = open_or_recreate(&path, SCHEMA, true)?;
        for column in ["channel_pref ADD COLUMN name TEXT", "channel ADD COLUMN number INTEGER", "archive ADD COLUMN source TEXT"] {
            let _ = conn.execute(&format!("ALTER TABLE {column}"), []);
        }
        let _ = relink_prefs(&conn, "");
        let epg_path = format!("{path}.epg");
        let epg = open_or_recreate(&epg_path, EPG_SCHEMA, false)?;
        let vod_path = format!("{path}.vod");
        let vod = open_or_recreate(&vod_path, crate::vod::VOD_SCHEMA, false)?;
        Ok(Self { db: Mutex::new(conn), path, epg: Mutex::new(epg), epg_path, vod: Mutex::new(vod), vod_path })
    }

    pub fn import_playlist(&self, url: String) -> Result<ImportSummary, CoreError> {
        self.import_with(&url, &FetchLimits::default())
    }

    pub fn import_playlist_fd(&self, fd: i32) -> Result<ImportSummary, CoreError> {
        self.import_fd(fd)
    }

    pub fn summary(&self) -> Result<Option<ImportSummary>, CoreError> {
        let db = self.lock();
        let json: Option<String> = db
            .query_row("SELECT value FROM meta WHERE key = 'summary'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        Ok(json.and_then(|j| decode_summary(&j)))
    }

    pub fn groups(&self) -> Result<Vec<Group>, CoreError> {
        let visible = self.visible_sql();
        let db = self.lock();
        let mut st = db
            .prepare(&format!(
                "SELECT g.name, COUNT(c.id) FROM grp g JOIN channel c ON c.grp = g.id WHERE {visible} GROUP BY g.id ORDER BY g.id"
            ))
            .map_err(db_err)?;
        let rows = st
            .query_map([], |r| Ok(Group { name: r.get(0)?, channel_count: r.get(1)? }))
            .map_err(db_err)?;
        let groups: Vec<Group> = rows.collect::<Result<_, _>>().map_err(db_err)?;
        drop(st);
        drop(db);
        Ok(apply_group_order(groups, &self.group_order()?))
    }

    pub fn group_order(&self) -> Result<Vec<String>, CoreError> {
        let stored: Option<String> = self
            .lock()
            .query_row("SELECT value FROM setting WHERE key = 'group_order'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        Ok(stored.and_then(|v| serde_json::from_str::<Vec<String>>(&v).ok()).unwrap_or_default())
    }

    pub fn set_group_order(&self, order: Vec<String>) -> Result<(), CoreError> {
        let mut seen = std::collections::HashSet::new();
        let clean: Vec<String> = order
            .into_iter()
            .take(MAX_GROUP_ORDER)
            .map(|n| crate::sanitize::clean_text(&n, crate::m3u::MAX_GROUP_LEN))
            .filter(|n| seen.insert(n.clone()))
            .collect();
        if clean.is_empty() {
            return self.lock().execute("DELETE FROM setting WHERE key = 'group_order'", []).map(|_| ()).map_err(db_err);
        }
        let json = serde_json::to_string(&clean).map_err(|_| CoreError::InvalidUrl)?;
        self.set_setting("group_order", &json)
    }

    pub fn channels(&self, group: Option<String>, offset: u32, limit: u32) -> Result<Vec<Channel>, CoreError> {
        let visible = self.visible_sql();
        let db = self.lock();
        let mut st = db
            .prepare_cached(&format!(
                "SELECT c.name, c.url, g.name, c.tvg_id, c.tvg_name, c.logo, c.user_agent, c.referrer, c.number
                 FROM grp g CROSS JOIN channel c ON c.grp = g.id
                 WHERE g.name IS ?1 AND {visible} ORDER BY g.id, c.id LIMIT ?2 OFFSET ?3"
            ))
            .map_err(db_err)?;
        let rows = st.query_map(params![group, limit.min(MAX_PAGE), offset], channel_row).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub fn channel_prefs(&self, url: String) -> Result<ChannelPrefs, CoreError> {
        let db = self.lock();
        let p = db
            .query_row(
                "SELECT favorite_at IS NOT NULL, audio_delay_ms, audio_lang, subtitle_lang FROM channel_pref WHERE url = ?1",
                [&url],
                |r| {
                    Ok(ChannelPrefs {
                        favorite: r.get(0)?,
                        audio_delay_ms: crate::player::clamp_audio_delay(r.get(1)?),
                        audio_lang: clean_lang(r.get(2)?),
                        subtitle_lang: clean_lang(r.get(3)?),
                    })
                },
            )
            .optional()
            .map_err(db_err)?;
        Ok(p.unwrap_or_default())
    }

    pub fn set_channel_prefs(&self, url: String, prefs: ChannelPrefs) -> Result<(), CoreError> {
        if url.is_empty() || url.len() > crate::sanitize::MAX_URL_LEN {
            return Err(CoreError::InvalidUrl);
        }
        let p = ChannelPrefs {
            favorite: prefs.favorite,
            audio_delay_ms: crate::player::clamp_audio_delay(prefs.audio_delay_ms),
            audio_lang: clean_lang(prefs.audio_lang),
            subtitle_lang: clean_lang(prefs.subtitle_lang),
        };
        let db = self.lock();
        if p == ChannelPrefs::default() {
            db.execute("DELETE FROM channel_pref WHERE url = ?1", [&url]).map_err(db_err)?;
            return Ok(());
        }
        let exists: bool = db
            .query_row("SELECT 1 FROM channel_pref WHERE url = ?1", [&url], |_| Ok(true))
            .optional()
            .map_err(db_err)?
            .unwrap_or(false);
        if !exists {
            let n: u32 = db.query_row("SELECT COUNT(*) FROM channel_pref", [], |r| r.get(0)).map_err(db_err)?;
            if n >= MAX_CHANNEL_PREFS {
                return Err(CoreError::Database { message: t("zu viele gespeicherte Sender-Einstellungen", "too many saved channel settings") });
            }
        }

        db.execute(
            "INSERT INTO channel_pref (url, favorite_at, audio_delay_ms, audio_lang, subtitle_lang, name)
             VALUES (?1, CASE WHEN ?2 THEN ?6 END, ?3, ?4, ?5, (SELECT name FROM channel WHERE url = ?1 LIMIT 1))
             ON CONFLICT(url) DO UPDATE SET
               favorite_at = CASE WHEN ?2 THEN COALESCE(favorite_at, ?6) END,
               audio_delay_ms = ?3, audio_lang = ?4, subtitle_lang = ?5,
               name = COALESCE((SELECT name FROM channel WHERE url = ?1 LIMIT 1), name)",
            params![url, p.favorite, p.audio_delay_ms, p.audio_lang, p.subtitle_lang, now() as i64],
        )
        .map_err(db_err)?;
        Ok(())
    }

    pub fn reorder_favorites(&self, urls: Vec<String>) -> Result<(), CoreError> {
        let mut db = self.lock();
        let tx = db.transaction().map_err(db_err)?;
        {
            let mut st = tx
                .prepare_cached("UPDATE channel_pref SET favorite_at = ?1 WHERE url = ?2 AND favorite_at IS NOT NULL")
                .map_err(db_err)?;
            for (i, url) in urls.iter().take(MAX_CHANNEL_PREFS as usize).enumerate() {
                st.execute(params![i as i64 + 1, url]).map_err(db_err)?;
            }
        }
        tx.commit().map_err(db_err)
    }

    pub fn remove_favorites(&self, urls: Vec<String>) -> Result<u32, CoreError> {
        let mut db = self.lock();
        let tx = db.transaction().map_err(db_err)?;
        let mut n = 0u32;
        {
            let mut st = tx
                .prepare_cached("UPDATE channel_pref SET favorite_at = NULL WHERE url = ?1 AND favorite_at IS NOT NULL")
                .map_err(db_err)?;
            for url in urls.iter().take(MAX_CHANNEL_PREFS as usize) {
                n += st.execute([url]).map_err(db_err)? as u32;
            }
        }
        tx.execute(
            "DELETE FROM channel_pref WHERE favorite_at IS NULL AND audio_delay_ms = 0 AND audio_lang IS NULL AND subtitle_lang IS NULL",
            [],
        )
        .map_err(db_err)?;
        tx.commit().map_err(db_err)?;
        Ok(n)
    }

    pub fn favorites(&self) -> Result<Vec<Channel>, CoreError> {
        let visible = self.visible_sql();
        let db = self.lock();
        let mut st = db
            .prepare_cached(&format!(
                "SELECT c.name, c.url, g.name, c.tvg_id, c.tvg_name, c.logo, c.user_agent, c.referrer, c.number
                 FROM channel_pref p
                 JOIN channel c ON c.id = (SELECT MIN(id) FROM channel WHERE url = p.url)
                 JOIN grp g ON g.id = c.grp
                 WHERE p.favorite_at IS NOT NULL AND {visible} ORDER BY p.favorite_at, p.rowid LIMIT ?1"
            ))
            .map_err(db_err)?;
        let rows = st.query_map([MAX_PAGE], channel_row).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub fn add_recent(&self, url: String) -> Result<(), CoreError> {
        if url.is_empty() || url.len() > crate::sanitize::MAX_URL_LEN {
            return Err(CoreError::InvalidUrl);
        }
        let mut db = self.lock();
        let tx = db.transaction().map_err(db_err)?;

        tx.execute(
            "INSERT INTO recent (url, at) VALUES (?1, (SELECT COALESCE(MAX(at), 0) + 1 FROM recent))
             ON CONFLICT(url) DO UPDATE SET at = excluded.at",
            [&url],
        )
        .map_err(db_err)?;
        tx.execute(
            "DELETE FROM recent WHERE url NOT IN (SELECT url FROM recent ORDER BY at DESC LIMIT ?1)",
            [MAX_RECENT],
        )
        .map_err(db_err)?;
        tx.commit().map_err(db_err)
    }

    pub fn recent_channels(&self) -> Result<Vec<Channel>, CoreError> {
        let visible = self.visible_sql();
        let db = self.lock();
        let mut st = db
            .prepare_cached(&format!(
                "SELECT c.name, c.url, g.name, c.tvg_id, c.tvg_name, c.logo, c.user_agent, c.referrer, c.number
                 FROM recent r
                 JOIN channel c ON c.id = (SELECT MIN(id) FROM channel WHERE url = r.url)
                 JOIN grp g ON g.id = c.grp
                 WHERE {visible} ORDER BY r.at DESC LIMIT ?1"
            ))
            .map_err(db_err)?;
        let rows = st.query_map([MAX_RECENT], channel_row).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub fn channel_by_url(&self, url: String) -> Result<Option<Channel>, CoreError> {
        let visible = self.visible_sql();
        self.lock()
            .query_row(
                &format!(
                    "SELECT c.name, c.url, g.name, c.tvg_id, c.tvg_name, c.logo, c.user_agent, c.referrer, c.number
                     FROM channel c JOIN grp g ON g.id = c.grp WHERE c.url = ?1 AND {visible} ORDER BY c.id LIMIT 1"
                ),
                [url],
                channel_row,
            )
            .optional()
            .map_err(db_err)
    }

    pub fn clear_recent(&self) -> Result<(), CoreError> {
        self.lock().execute("DELETE FROM recent", []).map(|_| ()).map_err(db_err)
    }

    pub fn player_settings(&self) -> Result<PlayerSettings, CoreError> {
        let json: Option<String> = self
            .lock()
            .query_row("SELECT value FROM setting WHERE key = 'player'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        let d = PlayerSettings::default();
        let Some(v) = json.and_then(|j| serde_json::from_str::<serde_json::Value>(&j).ok()) else { return Ok(d) };
        let b = |k: &str, def: bool| v.get(k).and_then(|x| x.as_bool()).unwrap_or(def);
        let n = |k: &str, def: u8, max: u8| v.get(k).and_then(|x| x.as_u64()).map(|x| x.min(max as u64) as u8).unwrap_or(def);
        Ok(PlayerSettings {
            prefer_software_decoder: b("sw", d.prefer_software_decoder),
            buffer_profile: n("buffer", d.buffer_profile, 2),
            aspect_mode: n("aspect", d.aspect_mode, 4),
            reverse_zapping: b("reverse", d.reverse_zapping),
            resume_last_channel: b("resume", d.resume_last_channel),
            match_frame_rate: b("afr", d.match_frame_rate),
        })
    }

    pub fn global_audio_delay(&self) -> Result<GlobalAudioDelay, CoreError> {
        let json: Option<String> = self
            .lock()
            .query_row("SELECT value FROM setting WHERE key = 'lipsync'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        let Some(v) = json.and_then(|j| serde_json::from_str::<serde_json::Value>(&j).ok()) else { return Ok(GlobalAudioDelay::default()) };
        let ms = v.get("ms").and_then(|x| x.as_i64()).unwrap_or(0).clamp(i32::MIN as i64, i32::MAX as i64) as i32;
        Ok(GlobalAudioDelay {
            enabled: v.get("all").and_then(|x| x.as_bool()).unwrap_or(false),
            ms: crate::player::clamp_audio_delay(ms),
        })
    }

    pub fn set_global_audio_delay(&self, d: GlobalAudioDelay) -> Result<(), CoreError> {
        let json = serde_json::json!({ "all": d.enabled, "ms": crate::player::clamp_audio_delay(d.ms) });
        self.set_setting("lipsync", &json.to_string())
    }

    pub fn set_player_settings(&self, s: PlayerSettings) -> Result<(), CoreError> {
        let json = serde_json::json!({
            "sw": s.prefer_software_decoder, "buffer": s.buffer_profile.min(2), "aspect": s.aspect_mode.min(4),
            "reverse": s.reverse_zapping, "resume": s.resume_last_channel, "afr": s.match_frame_rate,
        });
        self.set_setting("player", &json.to_string())
    }

    pub fn last_played(&self) -> Result<Option<LastPlayed>, CoreError> {
        let json: Option<String> = self
            .lock()
            .query_row("SELECT value FROM setting WHERE key = 'last'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        let last = json.and_then(|j| {
            let v: serde_json::Value = serde_json::from_str(&j).ok()?;
            Some(LastPlayed {
                url: v.get("url")?.as_str()?.to_string(),
                group: v.get("group").and_then(|g| g.as_str()).map(String::from),
                from_favorites: v.get("fav").and_then(|f| f.as_bool()).unwrap_or(false),
            })
        });
        Ok(last.filter(|l| !self.is_hidden_now(&l.url)))
    }

    pub fn set_last_played(&self, last: LastPlayed) -> Result<(), CoreError> {
        if last.url.is_empty() || last.url.len() > crate::sanitize::MAX_URL_LEN {
            return Err(CoreError::InvalidUrl);
        }
        let json = serde_json::json!({ "url": last.url, "group": last.group, "fav": last.from_favorites });
        self.set_setting("last", &json.to_string())
    }

    pub fn import_epg(&self, playlist_url: String, hidden_groups: Vec<String>) -> Result<EpgSummary, CoreError> {
        self.import_epg_with_auto(playlist_url, hidden_groups, AUTO_EPG_URL)
    }

    pub fn archive_days(&self, urls: Vec<String>) -> Result<Vec<u32>, CoreError> {
        let db = self.lock();
        let mut st = db.prepare_cached("SELECT days FROM archive WHERE url = ?1").map_err(db_err)?;
        urls.iter()
            .take(2000)
            .map(|u| {
                st.query_row([u], |r| r.get::<_, i64>(0))
                    .optional()
                    .map(|d| d.unwrap_or(0).clamp(0, i64::from(xtream::MAX_ARCHIVE_DAYS)) as u32)
                    .map_err(db_err)
            })
            .collect()
    }

    pub fn catchup_urls(&self, url: String, start_unix: i64, stop_unix: i64, fallback_offset_secs: i32) -> Result<Vec<String>, CoreError> {
        let days = self.archive_days(vec![url.clone()])?.first().copied().unwrap_or(0);
        let now = now() as i64;
        let len = stop_unix.saturating_sub(start_unix);

        if days == 0 || len <= 0 || len > 12 * 3600 || start_unix >= now || start_unix < now - i64::from(days) * 86_400 {
            return Ok(Vec::new());
        }
        let device = i64::from(fallback_offset_secs).clamp(-14 * 3600, 14 * 3600);
        let source: Option<String> = self
            .lock()
            .query_row("SELECT source FROM archive WHERE url = ?1", [&url], |r| r.get(0))
            .optional()
            .map_err(db_err)?
            .flatten();
        if let Some(source) = source {
            return Ok(catchup::build_url(&source, &url, start_unix, stop_unix, now, device).into_iter().collect());
        }
        let Some((_, _, live_hls)) = xtream::live_parts(&url) else { return Ok(Vec::new()) };
        let server = self
            .lock()
            .query_row("SELECT value FROM setting WHERE key = 'xt_tz_offset'", [], |r| r.get::<_, String>(0))
            .optional()
            .map_err(db_err)?
            .and_then(|v| v.parse::<i64>().ok())
            .filter(|o| o.abs() <= 14 * 3600);

        let mut offsets = Vec::new();
        for o in [server.unwrap_or(device), device, 0] {
            if !offsets.contains(&o) {
                offsets.push(o);
            }
        }
        let minutes = (len + 59) / 60;

        Ok(offsets
            .iter()
            .flat_map(|&o| {
                [
                    xtream::timeshift_url(&url, start_unix, minutes, o, live_hls),
                    xtream::timeshift_url(&url, start_unix, minutes, o, !live_hls),
                    xtream::timeshift_php_url(&url, start_unix, minutes, o),
                ]
            })
            .flatten()
            .collect())
    }

    pub fn epg_source_url(&self) -> Result<Option<String>, CoreError> {
        self.lock()
            .query_row("SELECT value FROM setting WHERE key = 'epg_url'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)
    }

    pub fn set_epg_source_url(&self, url: Option<String>) -> Result<(), CoreError> {
        match url.map(|u| u.trim().to_string()).filter(|u| !u.is_empty()) {
            None => self.lock().execute("DELETE FROM setting WHERE key = 'epg_url'", []).map(|_| ()).map_err(db_err),
            Some(u) => {
                if u.len() > 2048 {
                    return Err(CoreError::InvalidUrl);
                }
                let checked = net::parse_playlist_url(&u)?;
                self.set_setting("epg_url", checked.as_str())
            }
        }
    }

    pub fn epg_summary(&self) -> Result<Option<EpgSummary>, CoreError> {
        let json: Option<String> = self
            .lock_epg()
            .query_row("SELECT value FROM meta WHERE key = 'epg'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        Ok(json.and_then(|j| {
            let v: serde_json::Value = serde_json::from_str(&j).ok()?;
            let n = |k: &str| v.get(k).and_then(|x| x.as_u64()).unwrap_or(0);
            Some(EpgSummary {
                programmes: n("programmes"),
                channels: n("channels"),
                imported_at_unix: n("at"),
                invalid: n("invalid"),
                truncated: v.get("truncated").and_then(|x| x.as_bool()).unwrap_or(false),
                source: v.get("source").and_then(|x| x.as_str()).unwrap_or("XMLTV").to_string(),
                note: v.get("note").and_then(|x| x.as_str()).map(String::from),
            })
        }))
    }

    pub fn now_next(&self, tvg_ids: Vec<String>, now: i64) -> Result<Vec<NowNext>, CoreError> {
        let db = self.lock_epg();
        let mut st = db
            .prepare_cached("SELECT channel, start, stop, title, NULL FROM epg WHERE channel = ?1 AND stop > ?2 ORDER BY start LIMIT 2")
            .map_err(db_err)?;
        let mut out = Vec::with_capacity(tvg_ids.len().min(MAX_NOW_NEXT));
        for id in tvg_ids.into_iter().take(MAX_NOW_NEXT) {
            let key = id.to_lowercase();
            let rows: Vec<crate::epg::Programme> = st
                .query_map(params![key, now], row_to_programme)
                .map_err(db_err)?
                .collect::<Result<_, _>>()
                .map_err(db_err)?;
            let mut it = rows.into_iter();
            let first = it.next();
            let (current, next) = match first {
                Some(p) if p.start <= now => (Some(p), it.next()),
                other => (None, other),
            };
            out.push(NowNext { tvg_id: id, current, next });
        }
        Ok(out)
    }

    pub fn programmes(&self, tvg_id: String, from: i64, to: i64) -> Result<Vec<crate::epg::Programme>, CoreError> {
        let db = self.lock_epg();
        let mut st = db
            .prepare_cached(
                "SELECT channel, start, stop, title, descr FROM epg
                 WHERE channel = ?1 AND stop > ?2 AND start < ?3 ORDER BY start LIMIT ?4",
            )
            .map_err(db_err)?;
        let rows = st.query_map(params![tvg_id.to_lowercase(), from, to, MAX_EPG_PAGE], row_to_programme).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub fn find_channel(&self, query: String, groups: Vec<Option<String>>) -> Result<Option<ChannelPosition>, CoreError> {
        Ok(self.find_ranked(&query, &groups)?.map(|b| b.1))
    }

    pub fn search_channels(&self, query: String, hidden: Vec<String>, limit: u32) -> Result<Vec<Channel>, CoreError> {
        let key: String = crate::display::search_key(&query).chars().take(64).collect();
        if key.is_empty() {
            return Ok(Vec::new());
        }
        self.pick_channels(&hidden, limit.min(500) as usize, |name| {
            let name = crate::display::search_key(name);
            name.contains(&key).then(|| name.starts_with(&key))
        })
    }

    pub fn locate_number(&self, number: u32, groups: Vec<Option<String>>, counts: Vec<u32>) -> Result<Option<ChannelPosition>, CoreError> {
        if let Some(pos) = self.locate_own(number, &groups)? {
            return Ok(Some(pos));
        }
        let Some(pos) = crate::player::locate_channel_number(counts, number) else { return Ok(None) };
        let taken = match groups.get(pos.group_index as usize) {
            Some(group) => self.number_at(group, pos.index)?,
            None => None,
        };
        Ok(taken.is_none().then_some(pos))
    }

    pub fn favorites_count(&self) -> Result<u32, CoreError> {
        let visible = self.visible_sql();
        self.lock()
            .query_row(
                &format!("SELECT COUNT(*) FROM channel_pref p JOIN channel c ON c.id = (SELECT MIN(id) FROM channel WHERE url = p.url) WHERE p.favorite_at IS NOT NULL AND {visible}"),
                [],
                |r| r.get(0),
            )
            .map_err(db_err)
    }

    pub fn recent_count(&self) -> Result<u32, CoreError> {
        let visible = self.visible_sql();
        self.lock()
            .query_row(&format!("SELECT COUNT(*) FROM recent r JOIN channel c ON c.id = (SELECT MIN(id) FROM channel WHERE url = r.url) WHERE {visible}"), [], |r| r.get(0))
            .map_err(db_err)
    }

    pub fn add_reminder(&self, r: Reminder) -> Result<bool, CoreError> {
        let now = now() as i64;
        if r.start <= now || r.stop <= r.start || r.start > now + 30 * 86_400 || r.url.is_empty() || r.url.len() > 4096 {
            return Ok(false);
        }
        let db = self.lock();
        let n: u32 = db.query_row("SELECT COUNT(*) FROM reminder", [], |x| x.get(0)).map_err(db_err)?;
        let exists: bool = db
            .query_row("SELECT 1 FROM reminder WHERE url = ?1 AND start = ?2", params![r.url, r.start], |_| Ok(true))
            .optional()
            .map_err(db_err)?
            .is_some();
        if n >= MAX_REMINDERS && !exists {
            return Ok(false);
        }
        db.execute(
            "INSERT OR REPLACE INTO reminder (url, start, stop, channel, title) VALUES (?1, ?2, ?3, ?4, ?5)",
            params![r.url, r.start, r.stop, crate::sanitize::clean_text(&r.channel, 100), crate::sanitize::clean_text(&r.title, 200)],
        )
        .map_err(db_err)?;
        Ok(true)
    }

    pub fn remove_reminder(&self, url: String, start: i64) -> Result<(), CoreError> {
        self.lock().execute("DELETE FROM reminder WHERE url = ?1 AND start = ?2", params![url, start]).map_err(db_err)?;
        Ok(())
    }

    pub fn reminders(&self) -> Result<Vec<Reminder>, CoreError> {
        let all = self.all_reminders()?;
        if !crate::pin::filtering() {
            return Ok(all);
        }
        Ok(all.into_iter().filter(|r| !self.is_hidden_now(&r.url)).collect())
    }

    pub fn take_due_reminders(&self, now_unix: i64, lead_secs: u32) -> Result<Vec<Reminder>, CoreError> {
        let limit = now_unix.saturating_add(i64::from(lead_secs.min(3600)));
        let due: Vec<Reminder> = self.reminders()?.into_iter().filter(|r| r.start <= limit).collect();
        let db = self.lock();
        for r in &due {
            db.execute("DELETE FROM reminder WHERE url = ?1 AND start = ?2", params![r.url, r.start]).map_err(db_err)?;
        }
        db.execute("DELETE FROM reminder WHERE start < ?1", [now_unix - REMINDER_GRACE_SECS]).map_err(db_err)?;
        Ok(due.into_iter().filter(|r| r.start >= now_unix - REMINDER_GRACE_SECS).collect())
    }

    pub fn add_watch_time(&self, day: i64, channel: String, secs: u32) -> Result<(), CoreError> {
        let channel = crate::sanitize::clean_text(&channel, 100);
        if crate::pin::generation().is_some() && self.name_is_protected(&channel)? {
            return Ok(());
        }
        let db = self.lock();
        db.execute(
            "INSERT INTO watch_time (day, channel, secs) VALUES (?1, ?2, ?3)
             ON CONFLICT(day, channel) DO UPDATE SET secs = MIN(secs + excluded.secs, 86400)",
            rusqlite::params![day, channel, secs.min(MAX_WATCH_STEP)],
        )
        .map_err(db_err)?;

        db.execute("DELETE FROM watch_time WHERE day <= ?1 - ?2 OR day > ?1 + 1", rusqlite::params![day, WATCH_DAYS])
            .map_err(db_err)?;
        Ok(())
    }

    pub fn watch_stats(&self, day: i64) -> Result<WatchStats, CoreError> {
        let hidden: Vec<String> = if crate::pin::filtering() { self.protected_names()? } else { Vec::new() };
        self.watch_stats_without(day, &hidden)
    }

    pub fn vod_category_protected(&self, kind: crate::vod::VodKind, name: Option<String>) -> bool {
        let Some(name) = name else { return false };
        self.lock()
            .query_row("SELECT 1 FROM protect_vcat WHERE key = ?1", [crate::vod::vcat_key(kind, &name)], |_| Ok(()))
            .optional()
            .ok()
            .flatten()
            .is_some()
    }

    pub fn set_vod_category_protected(&self, kind: crate::vod::VodKind, name: String, protect: bool) -> Result<bool, CoreError> {
        if !self.may_edit_protection() {
            return Ok(false);
        }
        let key = crate::vod::vcat_key(kind, &crate::sanitize::clean_text(&name, crate::m3u::MAX_GROUP_LEN));
        let db = self.lock();
        if protect {
            let n: u32 = db.query_row("SELECT COUNT(*) FROM protect_vcat", [], |r| r.get(0)).map_err(db_err)?;
            if n >= MAX_PROTECTED {
                return Ok(false);
            }
            db.execute("INSERT OR IGNORE INTO protect_vcat (key) VALUES (?1)", [key]).map_err(db_err)?;
        } else {
            db.execute("DELETE FROM protect_vcat WHERE key = ?1", [key]).map_err(db_err)?;
        }
        Ok(true)
    }

    pub fn protected_vod_categories(&self, kind: crate::vod::VodKind) -> Result<Vec<String>, CoreError> {
        if !self.may_edit_protection() {
            return Ok(Vec::new());
        }
        let prefix = if kind == crate::vod::VodKind::Movie { "m:" } else { "s:" };
        Ok(self.all_vcats()?.into_iter().filter_map(|k| k.strip_prefix(prefix).map(String::from)).collect())
    }

    pub fn group_protected(&self, name: Option<String>) -> bool {
        self.lock()
            .query_row("SELECT 1 FROM protect_group WHERE name = ?1", [name.unwrap_or_default()], |_| Ok(()))
            .optional()
            .ok()
            .flatten()
            .is_some()
    }

    pub fn channel_protected(&self, url: String) -> bool {
        self.lock()
            .query_row(
                "SELECT 1 FROM protect_channel WHERE url = ?1 UNION ALL
                 SELECT 1 FROM channel c2 JOIN grp g2 ON g2.id = c2.grp JOIN protect_group pg ON pg.name = COALESCE(g2.name, '')
                 WHERE c2.url = ?1 LIMIT 1",
                [url],
                |_| Ok(()),
            )
            .optional()
            .ok()
            .flatten()
            .is_some()
    }

    pub fn set_group_protected(&self, name: Option<String>, protect: bool) -> Result<bool, CoreError> {
        if !self.may_edit_protection() {
            return Ok(false);
        }
        let key = crate::sanitize::clean_text(&name.unwrap_or_default(), crate::m3u::MAX_GROUP_LEN);
        let db = self.lock();
        if protect {
            let n: u32 = db.query_row("SELECT COUNT(*) FROM protect_group", [], |r| r.get(0)).map_err(db_err)?;
            if n >= MAX_PROTECTED {
                return Ok(false);
            }
            db.execute("INSERT OR IGNORE INTO protect_group (name) VALUES (?1)", [key]).map_err(db_err)?;
        } else {
            db.execute("DELETE FROM protect_group WHERE name = ?1", [key]).map_err(db_err)?;
        }
        Ok(true)
    }

    pub fn set_channel_protected(&self, url: String, protect: bool) -> Result<bool, CoreError> {
        if !self.may_edit_protection() || url.is_empty() || url.len() > crate::sanitize::MAX_URL_LEN {
            return Ok(false);
        }
        let db = self.lock();
        if protect {
            let n: u32 = db.query_row("SELECT COUNT(*) FROM protect_channel", [], |r| r.get(0)).map_err(db_err)?;
            if n >= MAX_PROTECTED {
                return Ok(false);
            }
            db.execute("INSERT OR IGNORE INTO protect_channel (url) VALUES (?1)", [url]).map_err(db_err)?;
        } else {
            db.execute("DELETE FROM protect_channel WHERE url = ?1", [url]).map_err(db_err)?;
        }
        Ok(true)
    }

    pub fn protected_group_names(&self) -> Result<Vec<String>, CoreError> {
        if !self.may_edit_protection() {
            return Ok(Vec::new());
        }
        let db = self.lock();
        let mut st = db.prepare("SELECT name FROM protect_group ORDER BY name").map_err(db_err)?;
        let rows = st.query_map([], |r| r.get(0)).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub fn clear(&self) -> Result<(), CoreError> {
        self.lock()
            .execute_batch("DELETE FROM channel; DELETE FROM grp; DELETE FROM meta; VACUUM;")
            .map_err(db_err)
    }
}

pub fn apply_group_order(groups: Vec<Group>, order: &[String]) -> Vec<Group> {
    if order.is_empty() {
        return groups;
    }
    let position: HashMap<&str, usize> = order.iter().enumerate().map(|(i, n)| (n.as_str(), i)).collect();
    let mut keyed: Vec<(usize, usize, Group)> = groups
        .into_iter()
        .enumerate()
        .map(|(i, g)| (position.get(g.name.as_deref().unwrap_or("")).copied().unwrap_or(usize::MAX), i, g))
        .collect();
    keyed.sort_by_key(|k| (k.0, k.1));
    keyed.into_iter().map(|k| k.2).collect()
}

fn short_error(e: &CoreError) -> String {
    match e {
        CoreError::Network { message } => message.split(": ").next().map(str::to_string).unwrap_or_else(|| t("Netzwerkfehler", "network error")),
        CoreError::Epg { message } => message.clone(),
        CoreError::NotAPlaylist => t("Antwort ist kein gültiges JSON/XML", "response is not valid JSON/XML"),
        other => other.to_string(),
    }
}

fn finish_epg(
    tx: Transaction,
    before: i64,
    invalid: u64,
    truncated: bool,
    now: i64,
    source: &str,
    note: Option<String>,
) -> Result<EpgSummary, CoreError> {
    if before > 0 {
        tx.execute_batch(&format!(
            "CREATE TEMP TABLE IF NOT EXISTS fresh (channel TEXT PRIMARY KEY, start INTEGER NOT NULL);
             DELETE FROM fresh;
             INSERT INTO fresh SELECT channel, MIN(start) FROM epg WHERE rowid > {before} GROUP BY channel;
             DELETE FROM epg WHERE rowid <= {before} AND stop > (SELECT f.start FROM fresh f WHERE f.channel = epg.channel);
             DROP TABLE fresh;"
        ))
        .map_err(db_err)?;
    }
    tx.execute("DELETE FROM epg WHERE rowid NOT IN (SELECT MIN(rowid) FROM epg GROUP BY channel, start)", []).map_err(db_err)?;
    let total: i64 = tx.query_row("SELECT COUNT(*) FROM epg", [], |r| r.get(0)).map_err(db_err)?;
    let total = total.max(0) as u64;
    let channels: i64 = tx.query_row("SELECT COUNT(DISTINCT channel) FROM epg", [], |r| r.get(0)).map_err(db_err)?;
    let summary = EpgSummary {
        programmes: total,
        channels: channels.max(0) as u64,
        imported_at_unix: now.max(0) as u64,
        invalid,
        truncated,
        source: source.to_string(),
        note,
    };
    let json = serde_json::json!({
        "programmes": summary.programmes, "channels": summary.channels, "at": summary.imported_at_unix,
        "invalid": summary.invalid, "truncated": summary.truncated, "source": summary.source, "note": summary.note,
    });
    tx.execute("INSERT OR REPLACE INTO meta (key, value) VALUES ('epg', ?1)", [json.to_string()]).map_err(db_err)?;
    tx.commit().map_err(db_err)?;
    Ok(summary)
}

fn row_to_programme(r: &rusqlite::Row) -> rusqlite::Result<crate::epg::Programme> {
    Ok(crate::epg::Programme { channel_id: r.get(0)?, start: r.get(1)?, stop: r.get(2)?, title: r.get(3)?, description: r.get(4)? })
}

const AUTO_EPG_URL: &str = "https://epgshare01.online/epgshare01/epg_ripper_DE1.xml.gz";
const AUTO_EPG_MIN_CHANNELS: u64 = 20;

struct EpgKeep {
    default: i64,
    channels: HashMap<String, i64>,
}

impl EpgKeep {
    fn from(&self, channel: &str) -> i64 {
        self.channels.get(channel).copied().unwrap_or(self.default)
    }

    fn earliest(&self) -> i64 {
        self.channels.values().copied().min().unwrap_or(self.default).min(self.default)
    }

    fn prune(&self, tx: &Transaction) -> Result<i64, CoreError> {
        if self.channels.is_empty() {
            tx.execute("DELETE FROM epg", []).map_err(db_err)?;
            return Ok(0);
        }
        tx.execute_batch("CREATE TEMP TABLE IF NOT EXISTS keep (channel TEXT PRIMARY KEY, since INTEGER NOT NULL); DELETE FROM keep;").map_err(db_err)?;
        {
            let mut ins = tx.prepare("INSERT OR REPLACE INTO keep (channel, since) VALUES (?1, ?2)").map_err(db_err)?;
            for (channel, since) in &self.channels {
                ins.execute(params![channel, since]).map_err(db_err)?;
            }
        }
        tx.execute(
            "DELETE FROM epg WHERE stop > ?1 OR NOT EXISTS (SELECT 1 FROM keep k WHERE k.channel = epg.channel AND epg.stop > k.since)",
            [self.default],
        )
        .map_err(db_err)?;
        tx.execute_batch("DROP TABLE keep;").map_err(db_err)?;
        tx.query_row("SELECT COALESCE(MAX(rowid), 0) FROM epg", [], |r| r.get(0)).map_err(db_err)
    }
}

#[derive(Default)]
struct EpgWanted {
    keys: HashMap<String, Option<String>>,

    by_name: HashMap<String, Vec<String>>,
}

impl PlaylistStore {
    pub(crate) fn pick_channels(&self, hidden: &[String], limit: usize, rank: impl Fn(&str) -> Option<bool>) -> Result<Vec<Channel>, CoreError> {
        let hidden = serde_json::to_string(hidden).map_err(|_| CoreError::InvalidUrl)?;
        let visible = self.visible_sql();
        let db = self.lock();
        let (mut first, mut other) = (Vec::new(), Vec::new());
        {
            let mut st = db
                .prepare_cached(&format!(
                    "SELECT c.id, c.name FROM grp g CROSS JOIN channel c ON c.grp = g.id
                     WHERE COALESCE(g.name, '') NOT IN (SELECT value FROM json_each(?1)) AND {visible} ORDER BY g.id, c.id"
                ))
                .map_err(db_err)?;
            let mut rows = st.query([hidden]).map_err(db_err)?;
            while let Some(row) = rows.next().map_err(db_err)? {
                let list = match rank(row.get_ref(1).map_err(db_err)?.as_str().unwrap_or_default()) {
                    Some(true) => &mut first,
                    Some(false) => &mut other,
                    None => continue,
                };
                if list.len() < limit {
                    list.push(row.get::<_, i64>(0).map_err(db_err)?);
                }
            }
        }
        let mut st = db
            .prepare_cached(
                "SELECT c.name, c.url, g.name, c.tvg_id, c.tvg_name, c.logo, c.user_agent, c.referrer, c.number
                 FROM channel c JOIN grp g ON g.id = c.grp WHERE c.id = ?1",
            )
            .map_err(db_err)?;
        first.into_iter().chain(other).take(limit).map(|id| st.query_row([id], channel_row).map_err(db_err)).collect()
    }

    pub(crate) fn find_ranked(&self, query: &str, groups: &[Option<String>]) -> Result<Option<(u8, ChannelPosition)>, CoreError> {
        let q = crate::display::epg_name_key(&crate::sanitize::clean_text(query, 100));
        if q.is_empty() {
            return Ok(None);
        }
        let visible = self.visible_sql();
        let db = self.lock();
        let mut st = db
            .prepare_cached(&format!(
                "SELECT c.name FROM grp g CROSS JOIN channel c ON c.grp = g.id WHERE g.name IS ?1 AND {visible} ORDER BY g.id, c.id LIMIT ?2"
            ))
            .map_err(db_err)?;
        let mut best: Option<(u8, ChannelPosition)> = None;
        for (gi, g) in groups.iter().enumerate().take(5000) {
            let mut rows = st.query(params![g, MAX_PAGE]).map_err(db_err)?;
            let mut i = 0u32;
            while let Some(r) = rows.next().map_err(db_err)? {
                let key = crate::display::epg_name_key(&r.get::<_, String>(0).map_err(db_err)?);
                let rank = if key == q { 0 } else if key.starts_with(&q) { 1 } else if key.contains(&q) { 2 } else { 3 };
                if rank < best.as_ref().map_or(3, |b| b.0) {
                    best = Some((rank, ChannelPosition { group_index: gi as u32, index: i }));
                    if rank == 0 {
                        return Ok(best);
                    }
                }
                i += 1;
            }
        }
        Ok(best)
    }

    pub(crate) fn locate_own(&self, number: u32, groups: &[Option<String>]) -> Result<Option<ChannelPosition>, CoreError> {
        let visible = self.visible_sql();
        let db = self.lock();
        let own: Vec<(Option<String>, i64, i64)> = {
            let mut st = db
                .prepare_cached(&format!("SELECT g.name, g.id, c.id FROM channel c JOIN grp g ON g.id = c.grp WHERE c.number = ?1 AND {visible} ORDER BY g.id, c.id LIMIT 200"))
                .map_err(db_err)?;
            let rows = st.query_map([number], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?))).map_err(db_err)?;
            rows.collect::<Result<_, _>>().map_err(db_err)?
        };
        for (gi, group) in groups.iter().enumerate() {
            let Some((_, gid, cid)) = own.iter().find(|(name, _, _)| name == group) else { continue };
            let index: u32 = db
                .query_row(
                    &format!("SELECT COUNT(*) FROM grp g JOIN channel c ON c.grp = g.id WHERE g.name IS ?1 AND (g.id < ?2 OR (g.id = ?2 AND c.id < ?3)) AND {visible}"),
                    params![group, gid, cid],
                    |r| r.get(0),
                )
                .map_err(db_err)?;
            return Ok(Some(ChannelPosition { group_index: gi as u32, index }));
        }
        Ok(None)
    }

    pub(crate) fn watch_stats_without(&self, day: i64, hidden: &[String]) -> Result<WatchStats, CoreError> {
        let db = self.lock();
        let today: i64 = db
            .query_row("SELECT COALESCE(SUM(secs), 0) FROM watch_time WHERE day = ?1", [day], |r| r.get(0))
            .map_err(db_err)?;
        let mut st = db
            .prepare(
                "SELECT channel FROM watch_time WHERE channel <> '' AND day > ?1 - ?2
                 GROUP BY channel ORDER BY SUM(secs) DESC, channel LIMIT 50",
            )
            .map_err(db_err)?;
        let names: Vec<String> = st
            .query_map(rusqlite::params![day, WATCH_DAYS], |r| r.get(0))
            .map_err(db_err)?
            .collect::<Result<_, _>>()
            .map_err(db_err)?;
        let favourite = names.into_iter().find(|n| !hidden.contains(n));
        Ok(WatchStats { today_secs: today.max(0) as u64, favourite })
    }

    pub(crate) fn number_at(&self, group: &Option<String>, index: u32) -> Result<Option<u32>, CoreError> {
        let visible = self.visible_sql();
        self.lock()
            .query_row(
                &format!("SELECT c.number FROM grp g CROSS JOIN channel c ON c.grp = g.id WHERE g.name IS ?1 AND {visible} ORDER BY g.id, c.id LIMIT 1 OFFSET ?2"),
                params![group, index],
                |r| r.get(0),
            )
            .optional()
            .map(Option::flatten)
            .map_err(db_err)
    }

    pub fn import_epg_with_auto(&self, playlist_url: String, hidden_groups: Vec<String>, auto_url: &str) -> Result<EpgSummary, CoreError> {
        let wanted = self.epg_wanted(&hidden_groups)?;
        let ids: std::collections::HashSet<String> = wanted.keys.keys().cloned().collect();
        let limits = FetchLimits { total_timeout: std::time::Duration::from_secs(1200), ..FetchLimits::default() };
        let now = now() as i64;
        let acc = Account::from_url(&playlist_url);
        let mut reasons: Vec<String> = Vec::new();
        let custom = self.epg_source_url()?;
        let custom_label = t("Eigene EPG-Quelle", "Custom EPG source");
        if let Some(url) = &custom {
            match self.import_xmltv(&[(url.clone(), false)], &ids, &wanted.by_name, &limits, now, (&custom_label, None)) {
                Ok(s) => return Ok(s),
                Err(e) => reasons.push(format!("{custom_label}: {}", short_error(&e))),
            }
        }

        let (label, provider): (&str, Vec<(String, bool)>) = match &acc {
            Some(a) => ("xmltv.php", vec![(a.xmltv_url(), false)]),

            None => ("Playlist-EPG", self.summary()?.map(|s| s.epg_urls.into_iter().take(4).map(|u| (u, true)).collect()).unwrap_or_default()),
        };
        if !provider.is_empty() {
            match self.xmltv_with_retry(&provider, &ids, &wanted.by_name, &limits, now) {
                Ok(s) => return Ok(self.upgrade_sparse(s, custom.is_some(), &wanted, &limits, now, auto_url)),
                Err(e) => reasons.push(format!("{label}: {}", short_error(&e))),
            }
        }

        if let Some(acc) = &acc {
            let api_limits = FetchLimits { total_timeout: std::time::Duration::from_secs(30), ..FetchLimits::default() };
            match self.import_epg_api(acc, &wanted.keys, &api_limits, now, &reasons) {
                Ok(s) => return Ok(self.upgrade_sparse(s, custom.is_some(), &wanted, &limits, now, auto_url)),
                Err(e) => reasons.push(format!("API: {}", short_error(&e))),
            }
        }

        if custom.is_none() {
            if reasons.is_empty() {
                reasons.push(t("Die Playlist nennt keinen Programmführer", "The playlist names no programme guide"));
            }
            reasons.push(t("Tipp: In der EPG-Zeile eine eigene EPG-Quelle wählen", "Tip: choose your own EPG source in the EPG row"));
        }
        Err(CoreError::Epg { message: reasons.join("; ") })
    }

    fn upgrade_sparse(&self, s: EpgSummary, custom_set: bool, wanted: &EpgWanted, limits: &FetchLimits, now: i64, auto_url: &str) -> EpgSummary {
        let total = wanted.keys.len() as u64;
        if custom_set || total < AUTO_EPG_MIN_CHANNELS || s.channels * 10 >= total {
            return s;
        }
        let ids: std::collections::HashSet<String> = wanted.keys.keys().cloned().collect();
        let note = tf(
            "Anbieter lieferte nur {got} von {total} Sendern, automatisch auf epgshare01 umgeschaltet",
            "Provider delivered only {got} of {total} channels, switched to epgshare01 automatically",
            &[("got", &s.channels), ("total", &total)],
        );
        let label = t("epgshare01 (automatisch)", "epgshare01 (automatic)");
        match self.import_xmltv(&[(auto_url.to_string(), false)], &ids, &wanted.by_name, limits, now, (&label, Some(note))) {
            Ok(a) => a,
            Err(_) => s,
        }
    }

    fn xmltv_with_retry(
        &self,
        sources: &[(String, bool)],
        ids: &std::collections::HashSet<String>,
        by_name: &HashMap<String, Vec<String>>,
        limits: &FetchLimits,
        now: i64,
    ) -> Result<EpgSummary, CoreError> {
        let first = self.import_xmltv(sources, ids, by_name, limits, now, (&t("Anbieter (XMLTV)", "Provider (XMLTV)"), None));
        let retry = matches!(&first, Err(CoreError::Http { status }) if *status == 403 || *status == 429 || *status >= 500)
            || matches!(&first, Err(CoreError::Network { .. }));
        if !retry {
            return first;
        }
        std::thread::sleep(std::time::Duration::from_secs(2));
        let alt = FetchLimits { user_agent: Some(net::ALT_USER_AGENT), ..*limits };
        self.import_xmltv(sources, ids, by_name, &alt, now, (&t("Anbieter (XMLTV)", "Provider (XMLTV)"), Some(t("zweiter Versuch mit Player-Kennung", "second attempt with a player user agent"))))
            .map_err(|e| match (e, first) {
                (e2, Err(e1)) if e2 == e1 => e1,
                (e2, Err(e1)) => CoreError::Epg { message: tf("{first}, dann {second}", "{first}, then {second}", &[("first", &short_error(&e1)), ("second", &short_error(&e2))]) },
                (e2, Ok(_)) => e2,
            })
    }

    fn epg_keep(&self, now: i64) -> Result<EpgKeep, CoreError> {
        let default = now - EPG_PAST_SECS;
        let db = self.lock();
        let mut st = db
            .prepare("SELECT c.tvg_id, c.name, a.days FROM archive a JOIN channel c ON c.url = a.url WHERE a.days > 0")
            .map_err(db_err)?;
        let rows = st
            .query_map([], |r| Ok((r.get::<_, Option<String>>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?)))
            .map_err(db_err)?;
        let mut channels = HashMap::new();
        for row in rows {
            let (tvg, name, days) = row.map_err(db_err)?;
            let Some(key) = crate::display::epg_key(tvg, &name).map(|k| k.to_lowercase()) else { continue };
            let since = (now - days.clamp(1, MAX_EPG_PAST_DAYS) * 86_400).min(default);
            let entry = channels.entry(key).or_insert(since);
            *entry = since.min(*entry);
        }
        Ok(EpgKeep { default, channels })
    }

    fn epg_wanted(&self, hidden_groups: &[String]) -> Result<EpgWanted, CoreError> {
        let hidden: std::collections::HashSet<&str> = hidden_groups.iter().map(String::as_str).collect();
        let db = self.lock();
        let mut st = db
            .prepare(
                "SELECT c.tvg_id, c.url, COALESCE(g.name, ''), EXISTS(SELECT 1 FROM channel_pref p WHERE p.url = c.url AND p.favorite_at IS NOT NULL), c.name
                 FROM channel c JOIN grp g ON g.id = c.grp ORDER BY g.id, c.id",
            )
            .map_err(db_err)?;
        let rows = st
            .query_map([], |r| {
                Ok((r.get::<_, Option<String>>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?, r.get::<_, bool>(3)?, r.get::<_, String>(4)?))
            })
            .map_err(db_err)?;
        let mut out = EpgWanted::default();
        for row in rows {
            let (tvg, url, group, fav, name) = row.map_err(db_err)?;
            if !(fav || !hidden.contains(group.as_str())) {
                continue;
            }
            let Some(key) = crate::display::epg_key(tvg, &name).map(|k| k.to_lowercase()) else { continue };
            let sid = xtream::stream_id_of(&url);
            let e = out.keys.entry(key.clone()).or_insert(None);
            if e.is_none() {
                *e = sid;
            }
            let nk = crate::display::epg_name_key(&name);
            if !nk.is_empty() {
                let targets = out.by_name.entry(nk).or_default();
                if targets.len() < MAX_NAME_TARGETS && !targets.contains(&key) {
                    targets.push(key);
                }
            }
        }
        Ok(out)
    }

    fn import_epg_api(
        &self,
        acc: &Account,
        wanted: &HashMap<String, Option<String>>,
        limits: &FetchLimits,
        now: i64,
        reasons: &[String],
    ) -> Result<EpgSummary, CoreError> {
        use std::sync::atomic::{AtomicU8, AtomicUsize, Ordering::Relaxed};
        use xtream::EpgAction;
        let keep = self.epg_keep(now)?;
        let to = now + EPG_FUTURE_SECS;
        let mut jobs: Vec<(&String, &String)> = wanted.iter().filter_map(|(id, sid)| sid.as_ref().map(|s| (id, s))).collect();
        jobs.sort();
        let truncated_channels = jobs.len() > MAX_API_EPG_CHANNELS;
        jobs.truncate(MAX_API_EPG_CHANNELS);
        if jobs.is_empty() {
            return Err(CoreError::Epg { message: t("keine Sender mit Xtream-Stream-ID", "no channels with an Xtream stream ID") });
        }
        let agent = net::make_agent(limits);
        let next = AtomicUsize::new(0);

        let deadline = std::time::Instant::now() + API_EPG_DEADLINE;

        let mode = AtomicU8::new(0);
        let [done, useful, errs, listings, no_time, outside] = std::array::from_fn::<AtomicUsize, 6, _>(|_| AtomicUsize::new(0));
        let results: Vec<(Vec<crate::epg::Programme>, Option<CoreError>)> = std::thread::scope(|sc| {
            let handles: Vec<_> = (0..4)
                .map(|_| {
                    let agent = agent.clone();
                    let (jobs, next, mode, keep) = (&jobs, &next, &mode, &keep);
                    let (done, useful, errs, listings, no_time, outside) = (&done, &useful, &errs, &listings, &no_time, &outside);
                    sc.spawn(move || {
                        let mut progs = Vec::new();
                        let mut first_err = None;
                        loop {
                            let hopeless = useful.load(Relaxed) == 0 && done.load(Relaxed) >= API_EPG_GIVE_UP;
                            if progs.len() as u64 >= MAX_EPG_PROGRAMMES / 4 || hopeless || std::time::Instant::now() > deadline {
                                break;
                            }
                            let i = next.fetch_add(1, Relaxed);
                            let Some((id, sid)) = jobs.get(i) else { break };
                            let from = keep.from(id);
                            let m = mode.load(Relaxed);
                            let action = if m == 2 { EpgAction::Short } else { EpgAction::Full };
                            let mut res = xtream::load_channel_epg(&agent, acc, action, sid, id, limits, (from, to));
                            let first_empty = matches!(&res, Ok(c) if c.listings == 0);
                            if m == 0 && (first_empty || res.is_err()) {
                                if let Ok(c) = xtream::load_channel_epg(&agent, acc, EpgAction::Short, sid, id, limits, (from, to)) {
                                    if c.listings > 0 {
                                        mode.store(2, Relaxed);
                                    }
                                    res = Ok(c);
                                }
                            } else if m == 0 && action == EpgAction::Full {
                                let _ = mode.compare_exchange(0, 1, Relaxed, Relaxed);
                            }
                            match res {
                                Ok(c) => {
                                    listings.fetch_add(c.listings, Relaxed);
                                    no_time.fetch_add(c.no_time, Relaxed);
                                    outside.fetch_add(c.outside, Relaxed);
                                    if !c.programmes.is_empty() {
                                        useful.fetch_add(1, Relaxed);
                                    }
                                    progs.extend(c.programmes);
                                }
                                Err(e) => {
                                    errs.fetch_add(1, Relaxed);
                                    first_err.get_or_insert(e);
                                }
                            }
                            done.fetch_add(1, Relaxed);
                        }
                        (progs, first_err)
                    })
                })
                .collect();
            handles.into_iter().map(|h| h.join().unwrap_or_default()).collect()
        });
        let first_err = results.iter().find_map(|r| r.1.as_ref().map(short_error));
        let progs: Vec<crate::epg::Programme> = results.into_iter().flat_map(|r| r.0).collect();
        let (done, useful, errs) = (done.into_inner(), useful.into_inner(), errs.into_inner());
        let (listings, no_time, outside) = (listings.into_inner(), no_time.into_inner(), outside.into_inner());
        if progs.is_empty() {
            let message = if listings == 0 {
                match first_err {
                    Some(e) if errs == done => e,
                    _ => tf("{done} Sender abgefragt, der Server lieferte keine Einträge (get_simple_data_table und get_short_epg)", "{done} channels queried, the server returned no entries (get_simple_data_table and get_short_epg)", &[("done", &done)]),
                }
            } else {
                tf(
                    "{done} Sender abgefragt, {listings} Einträge erhalten, davon {no_time} ohne Zeitstempel und {outside} außerhalb des Zeitfensters (−2 h bis +4 Tage)",
                    "{done} channels queried, {listings} entries received, {no_time} without timestamp and {outside} outside the time window (−2 h to +4 days)",
                    &[("done", &done), ("listings", &listings), ("no_time", &no_time), ("outside", &outside)],
                )
            };
            return Err(CoreError::Epg { message });
        }
        let way = if mode.into_inner() == 2 { "get_short_epg" } else { "get_simple_data_table" };
        let mut parts: Vec<String> = reasons.to_vec();
        parts.push(tf("Programmführer über die Xtream-API ({way}) geladen: {useful} von {done} Sendern mit Sendungen", "Programme guide loaded via the Xtream API ({way}): {useful} of {done} channels with programmes", &[("way", &way), ("useful", &useful), ("done", &done)]));
        let skipped = jobs.len().saturating_sub(done);
        if skipped > 0 {
            parts.push(tf("{skipped} Sender wegen Zeitlimit übersprungen", "{skipped} channels skipped due to time limit", &[("skipped", &skipped)]));
        }
        if errs > 0 {
            parts.push(tf("{errs} Anfragen fehlgeschlagen", "{errs} requests failed", &[("errs", &errs)]));
        }
        if truncated_channels {
            parts.push(tf("nur die ersten {n} Sender", "only the first {n} channels", &[("n", &MAX_API_EPG_CHANNELS)]));
        }
        self.save_epg(progs, now, "Xtream-API", Some(parts.join("; ")), truncated_channels)
    }

    fn save_epg(
        &self,
        progs: Vec<crate::epg::Programme>,
        now: i64,
        source: &str,
        note: Option<String>,
        truncated: bool,
    ) -> Result<EpgSummary, CoreError> {
        let mut conn = Connection::open(&self.epg_path).map_err(db_err)?;
        let _ = conn.busy_timeout(std::time::Duration::from_secs(30));
        let tx = conn.transaction().map_err(db_err)?;
        let before = self.epg_keep(now)?.prune(&tx)?;
        {
            let mut ins = tx
                .prepare_cached("INSERT INTO epg (channel, start, stop, title, descr) VALUES (?1, ?2, ?3, ?4, ?5)")
                .map_err(db_err)?;
            for p in progs.into_iter().take(MAX_EPG_PROGRAMMES as usize) {
                ins.execute(params![p.channel_id, p.start, p.stop, p.title, p.description]).map_err(db_err)?;
            }
        }
        finish_epg(tx, before, 0, truncated, now, source, note)
    }

    pub fn import_epg_from(
        &self,
        sources: &[(String, bool)],
        wanted: &std::collections::HashSet<String>,
        limits: &FetchLimits,
        now: i64,
    ) -> Result<EpgSummary, CoreError> {
        self.import_xmltv(sources, wanted, &HashMap::new(), limits, now, ("XMLTV", None))
    }

    fn import_xmltv(
        &self,
        sources: &[(String, bool)],
        wanted: &std::collections::HashSet<String>,
        by_name: &HashMap<String, Vec<String>>,
        limits: &FetchLimits,
        now: i64,
        (source, note): (&str, Option<String>),
    ) -> Result<EpgSummary, CoreError> {
        let keep = self.epg_keep(now)?;
        let (from, to) = (keep.earliest(), now + EPG_FUTURE_SECS);
        let mut conn = Connection::open(&self.epg_path).map_err(db_err)?;
        let _ = conn.busy_timeout(std::time::Duration::from_secs(30));
        let tx = conn.transaction().map_err(db_err)?;
        let before = keep.prune(&tx)?;
        let mut total = 0u64;
        let mut invalid = 0u64;
        let mut truncated = false;
        let mut db_error = None;
        let mut last_error = None;
        let mut ok_sources = 0;
        for (url, untrusted) in sources {
            let lim = FetchLimits { block_local: *untrusted, ..*limits };
            let agent = net::make_agent(&lim);
            let (reader, final_url) = match net::open(&agent, url, &lim) {
                Ok(r) => r,
                Err(e) => {
                    last_error = Some(e);
                    continue;
                }
            };
            let input = crate::epg::maybe_gunzip(reader).map_err(|e| net::io_error(e, &final_url, &lim))?;
            let mut ins = tx
                .prepare_cached("INSERT INTO epg (channel, start, stop, title, descr) VALUES (?1, ?2, ?3, ?4, ?5)")
                .map_err(db_err)?;

            let aliases: std::cell::RefCell<HashMap<String, Vec<String>>> = Default::default();
            let mut claimed: std::collections::HashSet<String> = Default::default();
            let mut on_channel = |id: &str, name: &str| {
                if wanted.contains(id) {
                    claimed.insert(id.to_string());
                    return;
                }
                let mut a = aliases.borrow_mut();
                if a.len() >= MAX_XMLTV_ALIASES || a.contains_key(id) {
                    return;
                }
                if let Some(targets) = by_name.get(&crate::display::epg_name_key(name)) {
                    let free: Vec<String> = targets.iter().filter(|t| !claimed.contains(*t)).cloned().collect();
                    if !free.is_empty() {
                        claimed.extend(free.iter().cloned());
                        a.insert(id.to_string(), free);
                    }
                }
            };
            let is_wanted = |id: &str| wanted.contains(id) || aliases.borrow().contains_key(id);
            let res = crate::epg::parse_stream(input, &is_wanted, &mut on_channel, from, to, &mut |p| {
                let targets = if wanted.contains(&p.channel_id) {
                    vec![p.channel_id.clone()]
                } else {
                    aliases.borrow().get(&p.channel_id).cloned().unwrap_or_default()
                };
                for t in targets {
                    if p.stop <= keep.from(&t) {
                        continue;
                    }
                    if total >= MAX_EPG_PROGRAMMES {
                        truncated = true;
                        return false;
                    }
                    if let Err(e) = ins.execute(params![t, p.start, p.stop, p.title, p.description]) {
                        db_error = Some(e);
                        return false;
                    }
                    total += 1;
                }
                true
            });
            if let Some(e) = db_error.take() {
                return Err(db_err(e));
            }
            match res {
                Ok(stats) => {
                    invalid += stats.invalid;
                    ok_sources += 1;
                }
                Err(crate::epg::EpgError::Io(io)) => last_error = Some(net::io_error(io, &final_url, &lim)),
                Err(e) => last_error = Some(CoreError::Epg { message: e.to_string() }),
            }
            if truncated {
                break;
            }
        }
        if ok_sources == 0 {
            return Err(last_error.unwrap_or(CoreError::Epg { message: t("keine Daten", "no data") }));
        }
        if total == 0 {
            return Err(CoreError::Epg { message: t("keine Sendungen zu deinen Sendern", "no programmes for your channels") });
        }
        finish_epg(tx, before, invalid, truncated, now, source, note)
    }

    pub(crate) fn protection_lists(&self) -> Result<(Vec<String>, Vec<String>), CoreError> {
        self.sync_generation();
        let db = self.lock();
        let groups: Vec<String> = {
            let mut st = db.prepare("SELECT name FROM protect_group ORDER BY name").map_err(db_err)?;
            let rows = st.query_map([], |r| r.get(0)).map_err(db_err)?;
            rows.collect::<Result<_, _>>().map_err(db_err)?
        };
        let channels: Vec<String> = {
            let mut st = db.prepare("SELECT url FROM protect_channel ORDER BY url").map_err(db_err)?;
            let rows = st.query_map([], |r| r.get(0)).map_err(db_err)?;
            rows.collect::<Result<_, _>>().map_err(db_err)?
        };
        Ok((groups, channels))
    }

    pub(crate) fn hidden_vcats(&self) -> Result<std::collections::HashSet<String>, CoreError> {
        if !crate::pin::filtering() {
            return Ok(Default::default());
        }
        self.sync_generation();
        Ok(self.all_vcats()?.into_iter().collect())
    }

    pub(crate) fn all_vcats(&self) -> Result<Vec<String>, CoreError> {
        let db = self.lock();
        let mut st = db.prepare("SELECT key FROM protect_vcat ORDER BY key").map_err(db_err)?;
        let rows = st.query_map([], |r| r.get(0)).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    fn visible_sql(&self) -> &'static str {
        if crate::pin::filtering() {
            self.sync_generation();
            VISIBLE
        } else {
            "1"
        }
    }

    fn sync_generation(&self) {
        let Some(current) = crate::pin::generation() else { return };
        let db = self.lock();
        let stored: Option<String> =
            db.query_row("SELECT value FROM setting WHERE key = 'protect_gen'", [], |r| r.get(0)).optional().ok().flatten();
        if stored.as_deref() == Some(current.as_str()) {
            return;
        }
        let _ = db.execute_batch("DELETE FROM protect_group; DELETE FROM protect_channel; DELETE FROM protect_vcat;");
        let _ = db.execute("INSERT OR REPLACE INTO setting (key, value) VALUES ('protect_gen', ?1)", [current]);
    }

    fn may_edit_protection(&self) -> bool {
        if !crate::pin::is_unlocked_and_set() {
            return false;
        }
        self.sync_generation();
        true
    }

    fn is_hidden_now(&self, url: &str) -> bool {
        if !crate::pin::filtering() {
            return false;
        }
        self.sync_generation();
        self.lock()
            .query_row(
                "SELECT 1 FROM protect_channel WHERE url = ?1 UNION ALL
                 SELECT 1 FROM channel c2 JOIN grp g2 ON g2.id = c2.grp JOIN protect_group pg ON pg.name = COALESCE(g2.name, '')
                 WHERE c2.url = ?1 LIMIT 1",
                [url],
                |_| Ok(()),
            )
            .optional()
            .map(|r| r.is_some())
            .unwrap_or(true)
    }

    pub(crate) fn protected_names(&self) -> Result<Vec<String>, CoreError> {
        self.sync_generation();
        let db = self.lock();
        let mut st = db
            .prepare(&format!("SELECT DISTINCT c.name FROM channel c WHERE NOT ({VISIBLE}) LIMIT 5000"))
            .map_err(db_err)?;
        let rows = st.query_map([], |r| r.get(0)).map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub(crate) fn name_is_protected(&self, name: &str) -> Result<bool, CoreError> {
        self.sync_generation();
        let db = self.lock();
        db.query_row(&format!("SELECT 1 FROM channel c WHERE c.name = ?1 AND NOT ({VISIBLE}) LIMIT 1"), [name], |_| Ok(()))
            .optional()
            .map(|r| r.is_some())
            .map_err(db_err)
    }

    fn all_reminders(&self) -> Result<Vec<Reminder>, CoreError> {
        let db = self.lock();
        let mut st = db.prepare_cached("SELECT url, channel, title, start, stop FROM reminder ORDER BY start LIMIT ?1").map_err(db_err)?;
        let rows = st
            .query_map([MAX_REMINDERS], |x| Ok(Reminder { url: x.get(0)?, channel: x.get(1)?, title: x.get(2)?, start: x.get(3)?, stop: x.get(4)? }))
            .map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    pub(crate) fn set_setting(&self, key: &str, value: &str) -> Result<(), CoreError> {
        self.lock()
            .execute("INSERT OR REPLACE INTO setting (key, value) VALUES (?1, ?2)", [key, value])
            .map_err(db_err)
            .map(|_| ())
    }

    pub(crate) fn lock_epg(&self) -> std::sync::MutexGuard<'_, Connection> {
        self.epg.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub(crate) fn lock(&self) -> std::sync::MutexGuard<'_, Connection> {
        self.db.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn import_with(&self, url: &str, limits: &FetchLimits) -> Result<ImportSummary, CoreError> {
        net::parse_playlist_url(url)?;
        let agent = net::make_agent(limits);
        let account = Account::from_url(url);

        let stage = Stage::open(&self.path)?;
        let mut db = stage.conn()?;
        let tx = db.transaction().map_err(db_err)?;

        if let Some(acc) = &account {
            let mut w = Writer { tx: &tx, groups: HashMap::new(), live: 0, vod: 0, error: None, mask: None, separators: 0 };

            let mut archive: Vec<(String, u32)> = Vec::new();
            let api = xtream::load_live(&agent, acc, limits, &mut |c, days| {
                if days > 0 {
                    archive.push((c.url.clone(), days));
                }
                w.add(c, None)
            });
            if let Some(e) = w.error.take() {
                return Err(db_err(e));
            }
            match api {
                Ok(r) if w.live > 0 => {
                    let summary = ImportSummary {
                        live_channels: w.live as u32,
                        groups: w.groups.len() as u32,
                        vod_entries: 0,
                        skipped_entries: r.skipped.saturating_add(w.separators),
                        truncated: r.truncated,
                        via_xtream_api: true,
                        imported_at_unix: now(),
                        epg_urls: vec![format!("{}/xmltv.php", acc.base)],
                    };
                    reorder_groups(&tx, &r.categories).map_err(db_err)?;
                    {
                        let mut st = tx.prepare_cached("INSERT OR REPLACE INTO archive (url, days) VALUES (?1, ?2)").map_err(db_err)?;
                        for (u, d) in &archive {
                            st.execute(params![u, d]).map_err(db_err)?;
                        }
                    }

                    if !archive.is_empty() {
                        let off = xtream::server_offset(&agent, acc, limits);
                        tx.execute(
                            "INSERT OR REPLACE INTO setting (key, value) VALUES ('xt_tz_offset', ?1)",
                            [off.map_or_else(|| "?".to_string(), |o| o.to_string())],
                        )
                        .map_err(db_err)?;
                    }
                    return finish(tx, summary);
                }

                _ => tx.execute_batch("DELETE FROM channel; DELETE FROM grp;").map_err(db_err)?,
            }
        }

        let (reader, final_url) = net::open(&agent, url, limits)?;
        let summary = import_m3u(&tx, reader, account.as_ref(), |io| net::io_error(io, &final_url, limits))?;
        finish(tx, summary)
    }

    pub(crate) fn import_fd(&self, fd: i32) -> Result<ImportSummary, CoreError> {
        use std::os::fd::FromRawFd;
        if fd < 0 {
            return Err(CoreError::NotAPlaylist);
        }

        let file = unsafe { std::fs::File::from_raw_fd(fd) };
        self.import_file(file, FetchLimits::default().max_bytes)
    }

    pub fn import_file(&self, file: std::fs::File, limit: u64) -> Result<ImportSummary, CoreError> {
        if file.metadata().is_ok_and(|m| m.len() > limit) {
            return Err(CoreError::TooLarge { limit_mb: limit.div_ceil(1024 * 1024) });
        }
        let stage = Stage::open(&self.path)?;
        let mut db = stage.conn()?;
        let tx = db.transaction().map_err(db_err)?;
        let summary = import_m3u(&tx, std::io::Read::take(file, limit), None, |io| CoreError::Network {
            message: format!("{}: {io}", t("Datei konnte nicht gelesen werden", "File could not be read")),
        })?;
        finish(tx, summary)
    }
}

fn import_m3u(
    tx: &Transaction,
    reader: impl std::io::Read,
    mask: Option<&Account>,
    io_err: impl Fn(std::io::Error) -> CoreError,
) -> Result<ImportSummary, CoreError> {
    let mut w = Writer { tx, groups: HashMap::new(), live: 0, vod: 0, error: None, mask, separators: 0 };
    let parse_limits = m3u::Limits { max_channels: MAX_M3U_ENTRIES, ..m3u::Limits::default() };

    let mut planted = 0u32;
    let pl = m3u::parse_stream(std::io::BufReader::with_capacity(64 * 1024, reader), &parse_limits, |c, catchup| {
        if c.url.contains(xtream::CRED_PLACEHOLDER) {
            planted = planted.saturating_add(1);
            true
        } else {
            w.add(c, catchup)
        }
    });
    if let Some(e) = w.error.take() {
        return Err(db_err(e));
    }
    let pl = pl.map_err(|e| match e {
        m3u::StreamError::Parse(p) => p.into(),
        m3u::StreamError::Io(io) => io_err(io),
    })?;
    Ok(ImportSummary {
        live_channels: w.live as u32,
        groups: w.groups.len() as u32,
        vod_entries: w.vod,
        skipped_entries: pl.skipped_entries.saturating_add(planted).saturating_add(w.separators),
        truncated: pl.truncated,
        via_xtream_api: false,
        imported_at_unix: now(),
        epg_urls: pl.epg_urls,
    })
}

fn reorder_groups(tx: &Transaction, categories: &[String]) -> rusqlite::Result<()> {
    let offset: i64 = 10_000_000;
    tx.execute("UPDATE grp SET id = id + ?1", [offset])?;
    tx.execute("UPDATE channel SET grp = grp + ?1", [offset])?;
    for (i, name) in categories.iter().enumerate() {
        let new_id = i as i64 + 1;
        let old: Option<i64> = tx.query_row("SELECT id FROM grp WHERE name = ?1", [name], |r| r.get(0)).optional()?;
        if let Some(old) = old {
            tx.execute("UPDATE grp SET id = ?1 WHERE id = ?2", params![new_id, old])?;
            tx.execute("UPDATE channel SET grp = ?1 WHERE grp = ?2", params![new_id, old])?;
        }
    }
    Ok(())
}

struct Stage {
    path: String,
    live: String,
}

impl Stage {
    fn open(live: &str) -> Result<Self, CoreError> {
        let s = Stage { path: format!("{live}.import"), live: live.to_string() };
        s.remove();
        Ok(s)
    }

    fn conn(&self) -> Result<Connection, CoreError> {
        let c = Connection::open(&self.path).map_err(db_err)?;
        c.execute_batch(
            "PRAGMA journal_mode = OFF;
             PRAGMA synchronous = OFF;
             CREATE TABLE grp (id INTEGER PRIMARY KEY, name TEXT);
             CREATE TABLE channel (
                 id INTEGER PRIMARY KEY, grp INTEGER NOT NULL, name TEXT NOT NULL, url TEXT NOT NULL,
                 tvg_id TEXT, tvg_name TEXT, logo TEXT, user_agent TEXT, referrer TEXT, number INTEGER);
             CREATE TABLE archive (url TEXT PRIMARY KEY, days INTEGER NOT NULL, source TEXT);",
        )
        .map_err(db_err)?;
        c.execute("ATTACH DATABASE ?1 AS live", [&self.live]).map_err(db_err)?;
        let _ = c.busy_timeout(std::time::Duration::from_secs(30));
        Ok(c)
    }

    fn remove(&self) {
        for suffix in ["", "-journal", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{suffix}", self.path));
        }
    }
}

impl Drop for Stage {
    fn drop(&mut self) {
        self.remove();
    }
}

fn url_stem(url: &str) -> &str {
    let path = url.split(['?', '#']).next().unwrap_or(url);
    let last = path.rsplit('/').next().unwrap_or(path);
    last.rsplit_once('.').map_or(last, |(s, _)| s)
}

fn relink_prefs(c: &Connection, p: &str) -> rusqlite::Result<()> {
    c.execute(
        &format!(
            "UPDATE {p}channel_pref SET name = (SELECT c.name FROM {p}channel c WHERE c.url = {p}channel_pref.url LIMIT 1)
             WHERE name IS NULL AND EXISTS (SELECT 1 FROM {p}channel c WHERE c.url = {p}channel_pref.url)"
        ),
        [],
    )?;
    let orphans: Vec<(String, String)> = {
        let mut st = c.prepare(&format!(
            "SELECT url, name FROM {p}channel_pref
             WHERE name IS NOT NULL AND url NOT IN (SELECT url FROM {p}channel)"
        ))?;
        let rows = st.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?;
        rows.collect::<Result<_, _>>()?
    };
    for (old, name) in orphans {
        let cands: Vec<String> = {
            let mut st = c.prepare(&format!(
                "SELECT DISTINCT url FROM {p}channel WHERE name = ?1 AND url NOT IN (SELECT url FROM {p}channel_pref) LIMIT 50"
            ))?;
            let rows = st.query_map([&name], |r| r.get(0))?;
            rows.collect::<Result<_, _>>()?
        };
        let pick = if cands.len() == 1 {
            Some(&cands[0])
        } else {
            let stem = url_stem(&old);
            cands.iter().find(|u| url_stem(u) == stem)
        };
        if let Some(new) = pick {
            c.execute(&format!("UPDATE {p}channel_pref SET url = ?1 WHERE url = ?2"), [new, &old])?;
        }
    }
    Ok(())
}

fn finish(tx: Transaction, summary: ImportSummary) -> Result<ImportSummary, CoreError> {
    tx.execute_batch(
        "DELETE FROM live.channel; DELETE FROM live.grp; DELETE FROM live.archive;
         INSERT INTO live.grp SELECT * FROM main.grp;
         INSERT INTO live.channel SELECT * FROM main.channel;
         INSERT INTO live.archive SELECT * FROM main.archive;",
    )
    .map_err(db_err)?;
    relink_prefs(&tx, "live.").map_err(db_err)?;
    tx.execute(
        "INSERT OR REPLACE INTO meta (key, value) VALUES ('summary', ?1)",
        [encode_summary(&summary)],
    )
    .map_err(db_err)?;
    tx.commit().map_err(db_err)?;
    Ok(summary)
}

fn channel_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Channel> {
    Ok(Channel {
        name: r.get(0)?,
        url: r.get(1)?,
        group: r.get(2)?,
        tvg_id: crate::display::epg_key(r.get(3)?, &r.get::<_, String>(0)?),
        tvg_name: r.get(4)?,
        logo: r.get(5)?,
        user_agent: r.get(6)?,
        referrer: r.get(7)?,
        number: r.get(8)?,
    })
}

pub(crate) fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

fn encode_summary(s: &ImportSummary) -> String {
    serde_json::json!({
        "live": s.live_channels, "groups": s.groups, "vod": s.vod_entries, "skipped": s.skipped_entries,
        "truncated": s.truncated, "xtream": s.via_xtream_api, "at": s.imported_at_unix, "epg": s.epg_urls,
    })
    .to_string()
}

fn decode_summary(j: &str) -> Option<ImportSummary> {
    let v: serde_json::Value = serde_json::from_str(j).ok()?;
    let n = |k: &str| v.get(k).and_then(|x| x.as_u64()).unwrap_or(0);
    Some(ImportSummary {
        live_channels: n("live") as u32,
        groups: n("groups") as u32,
        vod_entries: n("vod") as u32,
        skipped_entries: n("skipped") as u32,
        truncated: v.get("truncated").and_then(|x| x.as_bool()).unwrap_or(false),
        via_xtream_api: v.get("xtream").and_then(|x| x.as_bool()).unwrap_or(false),
        imported_at_unix: n("at"),
        epg_urls: v
            .get("epg")
            .and_then(|x| x.as_array())
            .map(|a| a.iter().filter_map(|u| u.as_str().map(String::from)).collect())
            .unwrap_or_default(),
    })
}
