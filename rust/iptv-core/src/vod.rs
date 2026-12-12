//! Filme und Serien (Phase 4) über die Xtream-API.
//!
//! Listen (`get_vod_streams`, `get_series`) werden streamend in eine eigene
//! Datenbankdatei (`playlist.db.vod`) geschrieben; Details (`get_vod_info`,
//! `get_series_info`) werden bei Bedarf geladen. Stream-URLs enthalten wie bei
//! Live-TV den Platzhalter `/{U}/{P}/` statt der Zugangsdaten.
//!
//! Merkliste und Wiedergabeposition liegen in der Hauptdatenbank (`vod_pref`),
//! Schlüssel `m:<id>` (Film), `s:<id>` (Serie), `e:<id>` (Folge).

use std::collections::HashMap;
use std::fmt;
use std::io::{self, BufReader, Read};
use std::marker::PhantomData;

use rusqlite::{params, Connection, OptionalExtension};
use serde::de::{DeserializeOwned, DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;

use crate::display::search_key;
use crate::net::{self, FetchLimits};
use crate::sanitize::{clean_text, validate_logo_url};
use crate::store::{db_err, now, PlaylistStore};
use crate::xtream::{json_error, Account, Id, CRED_PLACEHOLDER};
use crate::CoreError;

pub(crate) const VOD_SCHEMA: &str = "
PRAGMA journal_mode = WAL;
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS vcat (id INTEGER PRIMARY KEY, kind INTEGER NOT NULL, ext_id TEXT NOT NULL, name TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS vitem (
    id INTEGER PRIMARY KEY, kind INTEGER NOT NULL, ext_id TEXT NOT NULL, cat INTEGER,
    name TEXT NOT NULL, search TEXT NOT NULL, poster TEXT, year INTEGER, rating REAL,
    added INTEGER, ext TEXT, plot TEXT);
CREATE UNIQUE INDEX IF NOT EXISTS vitem_ext ON vitem (kind, ext_id);
CREATE INDEX IF NOT EXISTS vitem_cat ON vitem (cat, id);
";

/// Fehlertext des [`JsonGuard`] (wird in `json_error` erkannt).
pub(crate) const JSON_GUARD_MSG: &str = "JSON-Text zu lang";
/// Längster erlaubter JSON-Text (Schlüssel oder Wert) in Panel-Antworten.
pub const MAX_JSON_STRING: usize = 256 * 1024;
/// Höchstgröße einer Film-/Serienliste (streamend gelesen).
const MAX_LIST_BYTES: u64 = 512 * 1024 * 1024;
/// Höchstgröße einer Detail-Antwort (wird komplett gelesen).
const MAX_DETAIL_BYTES: u64 = 8 * 1024 * 1024;
const MAX_CATEGORIES: usize = 20_000;
pub const MAX_MOVIES: usize = 500_000;
pub const MAX_SERIES: usize = 200_000;
const MAX_SEASONS: usize = 100;
const MAX_EPISODES: usize = 5_000;
const MAX_NAME: usize = 256;
const MAX_PLOT: usize = 4_000;
const MAX_SHORT: usize = 512;
/// Seitengröße für Listen an die App.
const MAX_PAGE: u32 = 5_000;
/// Höchstzahl Merkliste-/Fortschrittseinträge.
pub const MAX_VOD_PREFS: i64 = 20_000;
/// Positionen über 48 Stunden sind unsinnig.
/// Längste Suchanfrage (Zeichen nach Normalisierung).
const MAX_QUERY_CHARS: usize = 64;
const MAX_POSITION_MS: u64 = 48 * 3600 * 1000;

/// Verhindert, dass ein einzelner Riesen-String (z. B. 500 MB „Beschreibung“)
/// komplett im Speicher landet: serde_json puffert Strings vollständig.
pub(crate) struct JsonGuard<R> {
    inner: R,
    in_string: bool,
    escaped: bool,
    run: usize,
}

impl<R> JsonGuard<R> {
    pub(crate) fn new(inner: R) -> Self {
        Self { inner, in_string: false, escaped: false, run: 0 }
    }
}

impl<R: Read> Read for JsonGuard<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        for &b in &buf[..n] {
            if self.in_string {
                if self.escaped {
                    self.escaped = false;
                } else if b == b'\\' {
                    self.escaped = true;
                } else if b == b'"' {
                    self.in_string = false;
                    continue;
                }
                self.run += 1;
                if self.run > MAX_JSON_STRING {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, JSON_GUARD_MSG));
                }
            } else if b == b'"' {
                self.in_string = true;
                self.run = 0;
            }
        }
        Ok(n)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum VodKind {
    Movie,
    Series,
}

impl VodKind {
    fn code(self) -> i64 {
        match self {
            VodKind::Movie => 0,
            VodKind::Series => 1,
        }
    }
    fn from_code(c: i64) -> Self {
        if c == 1 {
            VodKind::Series
        } else {
            VodKind::Movie
        }
    }
}

/// Film oder Serie in Listen.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VodItem {
    pub kind: VodKind,
    /// Panel-ID (`stream_id` bzw. `series_id`, nur Ziffern).
    pub id: String,
    pub name: String,
    pub poster: Option<String>,
    pub year: Option<u32>,
    /// Bewertung 0–10.
    pub rating: Option<f32>,
    pub category: Option<String>,
    /// Kurzbeschreibung (bei Serien schon in der Liste).
    pub plot: Option<String>,
    /// Abspiel-URL mit Platzhalter (nur Filme).
    pub url: Option<String>,
}

/// Sortierung der Film-/Serienlisten.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum VodSort {
    /// Zuletzt hinzugefügt zuerst (Reihenfolge des Panels, wenn es kein Datum liefert).
    Added,
    Name,
    /// Neueste Jahre zuerst.
    Year,
    /// Beste Bewertung zuerst.
    Rating,
}

impl VodSort {
    /// Feste SQL-Teile (keine Nutzereingabe im SQL-Text).
    fn order_by(self) -> &'static str {
        match self {
            VodSort::Added => "i.added DESC NULLS LAST, i.id DESC",
            VodSort::Name => "i.search, i.id",
            VodSort::Year => "i.year DESC NULLS LAST, i.search",
            VodSort::Rating => "i.rating DESC NULLS LAST, i.search",
        }
    }

    fn code(self) -> &'static str {
        match self {
            VodSort::Added => "added",
            VodSort::Name => "name",
            VodSort::Year => "year",
            VodSort::Rating => "rating",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct VodCategory {
    pub name: String,
    pub count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct VodSummary {
    pub movies: u32,
    pub series: u32,
    pub movie_categories: u32,
    pub series_categories: u32,
    pub skipped: u32,
    pub truncated: bool,
    pub imported_at_unix: u64,
    /// Hinweis, wenn eine Art leer blieb (ohne URL), z. B. „Serien: 812 Einträge vom Panel, keiner lesbar“.
    pub note: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct VodDetails {
    pub name: String,
    pub plot: Option<String>,
    pub genre: Option<String>,
    pub cast: Option<String>,
    pub director: Option<String>,
    pub release: Option<String>,
    pub duration_secs: Option<u32>,
    pub rating: Option<f32>,
    pub poster: Option<String>,
    pub backdrop: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MovieDetails {
    pub info: VodDetails,
    /// Abspiel-URL mit Platzhalter (Dateiendung aus den Details).
    pub url: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct Episode {
    pub id: String,
    pub season: u32,
    pub number: u32,
    pub title: String,
    pub plot: Option<String>,
    pub duration_secs: Option<u32>,
    pub image: Option<String>,
    pub url: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Season {
    pub number: u32,
    pub name: String,
    pub episodes: Vec<Episode>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct SeriesDetails {
    pub info: VodDetails,
    pub seasons: Vec<Season>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct VodPosition {
    pub key: String,
    pub position_ms: u64,
    pub duration_ms: u64,
}

/// Eintrag für „Weiterschauen“.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct VodResume {
    pub item: VodItem,
    /// Bei Serien die angefangene Folge.
    pub episode: Option<Episode>,
    pub position_ms: u64,
    pub duration_ms: u64,
}

// ---------------------------------------------------------------- Listen

/// Zahl oder Text (Panels liefern beides).
#[derive(Deserialize)]
#[serde(untagged)]
enum Flex {
    Num(f64),
    Str(String),
    #[allow(dead_code)]
    Other(IgnoredAny),
}

impl Flex {
    fn as_f64(&self) -> Option<f64> {
        match self {
            Flex::Num(n) => Some(*n),
            Flex::Str(s) => s.trim().parse().ok(),
            Flex::Other(_) => None,
        }
        .filter(|v: &f64| v.is_finite())
    }

    /// Text auch dann, wenn das Panel eine Zahl schickt (z. B. Titel „1917“).
    fn into_text(self) -> Option<String> {
        match self {
            Flex::Str(s) => Some(s),
            Flex::Num(n) if n.is_finite() => Some(n.to_string()),
            _ => None,
        }
    }
}

fn flex_text(v: Option<Flex>) -> Option<String> {
    v.and_then(Flex::into_text)
}

#[derive(Deserialize)]
struct RawCategory {
    category_id: Option<Id>,
    category_name: Option<Flex>,
}

#[derive(Deserialize)]
/// Alle Textfelder als `Flex` (Zahl oder Text) und keine `serde(alias)`: Stehen
/// beide Schlüssel eines Alias im selben Eintrag (XUI-Panels schicken `releaseDate`
/// *und* `release_date`), verwirft serde den ganzen Eintrag – so blieben bei Chris
/// alle Serien leer.
struct RawVod {
    name: Option<Flex>,
    title: Option<Flex>,
    stream_id: Option<Id>,
    series_id: Option<Id>,
    stream_icon: Option<Flex>,
    cover: Option<Flex>,
    rating: Option<Flex>,
    year: Option<Flex>,
    release_date: Option<Flex>,
    #[serde(rename = "releaseDate")]
    release_date_camel: Option<Flex>,
    category_id: Option<Id>,
    container_extension: Option<Flex>,
    plot: Option<Flex>,
    /// Filme: Zeitpunkt der Aufnahme ins Panel (Unix-Sekunden).
    added: Option<Flex>,
    /// Serien: letzte Änderung (Unix-Sekunden).
    last_modified: Option<Flex>,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Entry<T> {
    Val(T),
    #[allow(dead_code)]
    Other(IgnoredAny),
}

/// Liest eine JSON-Liste (oder ein Objekt `{"1": {...}}`) Element für Element.
struct ListSeed<'a, T> {
    f: &'a mut dyn FnMut(T) -> bool,
    skipped: u32,
    stopped: bool,
    _t: PhantomData<T>,
}

impl<T> ListSeed<'_, T> {
    fn take(&mut self, e: Entry<T>) {
        if self.stopped {
            return;
        }
        match e {
            Entry::Val(v) => {
                if !(self.f)(v) {
                    self.stopped = true;
                }
            }
            Entry::Other(_) => self.skipped = self.skipped.saturating_add(1),
        }
    }
}

impl<'de, T: DeserializeOwned> DeserializeSeed<'de> for &mut ListSeed<'_, T> {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, d: D) -> Result<(), D::Error> {
        d.deserialize_any(self)
    }
}

impl<'de, T: DeserializeOwned> Visitor<'de> for &mut ListSeed<'_, T> {
    type Value = ();
    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("Liste")
    }
    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        while let Some(e) = seq.next_element::<Entry<T>>()? {
            self.take(e);
        }
        Ok(())
    }
    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        while let Some((_, e)) = map.next_entry::<IgnoredAny, Entry<T>>()? {
            self.take(e);
        }
        Ok(())
    }
}

/// Lädt eine API-Liste streamend; `f` gibt `false` zurück → nichts mehr speichern.
fn stream_list<T: DeserializeOwned>(
    agent: &ureq::Agent,
    url: &str,
    limits: &FetchLimits,
    f: &mut dyn FnMut(T) -> bool,
) -> Result<(u32, bool), CoreError> {
    let (reader, final_url) = net::open(agent, url, limits)?;
    let mut seed = ListSeed { f, skipped: 0, stopped: false, _t: PhantomData };
    let mut de = serde_json::Deserializer::from_reader(BufReader::with_capacity(64 * 1024, JsonGuard::new(reader)));
    (&mut seed).deserialize(&mut de).map_err(|e| json_error(e, &final_url, limits))?;
    Ok((seed.skipped, seed.stopped))
}

/// Dateiendung aus der Panel-Antwort: nur kurze alphanumerische Werte.
fn clean_ext(v: Option<&str>, default: &str) -> String {
    match v.map(str::trim) {
        Some(e) if !e.is_empty() && e.len() <= 5 && e.bytes().all(|b| b.is_ascii_alphanumeric()) => e.to_ascii_lowercase(),
        _ => default.to_string(),
    }
}

fn year_of(year: Option<&Flex>, date: Option<&str>) -> Option<u32> {
    let y = year
        .and_then(Flex::as_f64)
        .map(|v| v as i64)
        .or_else(|| date.and_then(|d| d.get(..4)).and_then(|d| d.parse().ok()))?;
    (1880..=2100).contains(&y).then_some(y as u32)
}

/// Unix-Zeit (Sekunden) für „zuletzt hinzugefügt“; Unsinn (negativ, > Jahr 2100) wird verworfen.
fn added_of(a: Option<&Flex>, b: Option<&Flex>) -> Option<i64> {
    a.or(b).and_then(Flex::as_f64).map(|v| v as i64).filter(|t| (1..=4_102_444_800).contains(t))
}

fn rating_of(v: Option<&Flex>) -> Option<f32> {
    v.and_then(Flex::as_f64).filter(|r| *r > 0.0 && *r <= 10.0).map(|r| (r * 10.0).round() as f32 / 10.0)
}

fn text(v: Option<String>, max: usize) -> Option<String> {
    v.map(|s| clean_text(&s.replace(['\n', '\r', '\t'], " "), max)).filter(|s| !s.is_empty())
}

pub(crate) fn movie_url(acc: &Account, id: &str, ext: &str) -> String {
    format!("{}/movie{}{id}.{ext}", acc.base, CRED_PLACEHOLDER)
}

fn episode_url(acc: &Account, id: &str, ext: &str) -> String {
    format!("{}/series{}{id}.{ext}", acc.base, CRED_PLACEHOLDER)
}

fn row_to_item(r: &rusqlite::Row) -> rusqlite::Result<VodItem> {
    Ok(VodItem {
        kind: VodKind::from_code(r.get(0)?),
        id: r.get(1)?,
        name: r.get(2)?,
        poster: r.get(3)?,
        year: r.get(4)?,
        rating: r.get::<_, Option<f64>>(5)?.map(|v| v as f32),
        category: r.get(6)?,
        plot: r.get(7)?,
        url: r.get(8)?,
    })
}

const ITEM_COLUMNS: &str = "i.kind, i.ext_id, i.name, i.poster, i.year, i.rating, c.name, i.plot, i.ext";

/// `ext` speichert bei Filmen die fertige URL (mit Platzhalter).
fn fix_item(mut it: VodItem) -> VodItem {
    if it.kind == VodKind::Series {
        it.url = None;
    }
    it
}

/// Prüft einen Merkliste-/Fortschrittsschlüssel: `m:`, `s:` oder `e:` + Ziffern.
fn valid_key(key: &str) -> bool {
    let Some((p, id)) = key.split_once(':') else { return false };
    matches!(p, "m" | "s" | "e") && !id.is_empty() && id.len() <= 20 && id.bytes().all(|b| b.is_ascii_digit())
}

/// Gespeicherte Anzeige-Daten säubern (kommen aus der App zurück).
fn sanitize_item(it: &VodItem) -> Option<VodItem> {
    if it.id.is_empty() || it.id.len() > 20 || !it.id.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some(VodItem {
        kind: it.kind,
        id: it.id.clone(),
        name: clean_text(&it.name, MAX_NAME),
        poster: it.poster.as_deref().and_then(validate_logo_url),
        year: it.year.filter(|y| (1880..=2100).contains(y)),
        rating: it.rating.filter(|r| r.is_finite() && (0.0..=10.0).contains(r)),
        category: it.category.as_deref().map(|c| clean_text(c, MAX_NAME)),
        plot: it.plot.as_deref().map(|p| clean_text(p, MAX_PLOT)),
        url: it.url.as_deref().filter(|u| u.len() <= 2048).and_then(validate_logo_url),
    })
}

fn sanitize_episode(e: &Episode) -> Option<Episode> {
    if e.id.is_empty() || e.id.len() > 20 || !e.id.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some(Episode {
        id: e.id.clone(),
        season: e.season.min(10_000),
        number: e.number.min(100_000),
        title: clean_text(&e.title, MAX_NAME),
        plot: e.plot.as_deref().map(|p| clean_text(p, MAX_PLOT)),
        duration_secs: e.duration_secs,
        image: e.image.as_deref().and_then(validate_logo_url),
        url: validate_logo_url(&e.url)?,
    })
}

#[uniffi::export]
impl PlaylistStore {
    /// Lädt Filme und Serien des Xtream-Zugangs (Kategorien + Listen) und ersetzt
    /// den gespeicherten Stand. Dauert bei großen Panels Minuten; im Hintergrund aufrufen.
    pub fn import_vod(&self, playlist_url: String) -> Result<VodSummary, CoreError> {
        let limits = FetchLimits { total_timeout: std::time::Duration::from_secs(1200), ..FetchLimits::default() };
        self.import_vod_with(&playlist_url, &limits)
    }

    /// Stand des letzten Imports (`None` = noch keiner).
    pub fn vod_summary(&self) -> Result<Option<VodSummary>, CoreError> {
        let json: Option<String> = self
            .lock_vod()
            .query_row("SELECT value FROM meta WHERE key = 'vod'", [], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        Ok(json.and_then(|j| {
            let v: Value = serde_json::from_str(&j).ok()?;
            let n = |k: &str| v.get(k).and_then(Value::as_u64).unwrap_or(0);
            Some(VodSummary {
                movies: n("movies") as u32,
                series: n("series") as u32,
                movie_categories: n("movie_categories") as u32,
                series_categories: n("series_categories") as u32,
                skipped: n("skipped") as u32,
                truncated: v.get("truncated").and_then(Value::as_bool).unwrap_or(false),
                imported_at_unix: n("at"),
                note: v.get("note").and_then(Value::as_str).map(|t| clean_text(t, 300)),
            })
        }))
    }

    /// Kategorien in Panel-Reihenfolge mit Anzahl (leere fehlen).
    pub fn vod_categories(&self, kind: VodKind) -> Result<Vec<VodCategory>, CoreError> {
        let db = self.lock_vod();
        let mut st = db
            .prepare_cached(
                "SELECT c.name, COUNT(i.id) FROM vcat c JOIN vitem i ON i.cat = c.id
                 WHERE c.kind = ?1 GROUP BY c.id ORDER BY c.id",
            )
            .map_err(db_err)?;
        let rows = st
            .query_map([kind.code()], |r| Ok(VodCategory { name: r.get(0)?, count: r.get::<_, i64>(1)? as u32 }))
            .map_err(db_err)?;
        rows.collect::<Result<_, _>>().map_err(db_err)
    }

    /// Titel einer Kategorie (`None` = alle sichtbaren außer `hidden`), seitenweise.
    pub fn vod_items(
        &self,
        kind: VodKind,
        category: Option<String>,
        hidden: Vec<String>,
        sort: VodSort,
        offset: u32,
        limit: u32,
    ) -> Result<Vec<VodItem>, CoreError> {
        let order = sort.order_by();
        let db = self.lock_vod();
        let limit = limit.min(MAX_PAGE);
        let items: Vec<VodItem> = match category {
            Some(cat) => {
                let mut st = db
                    .prepare_cached(&format!(
                        // CROSS JOIN: erst die Kategorie, dann ihre Titel über `vitem_cat`
                        // (sonst werden alle Titel durchsucht, ~50× langsamer).
                        "SELECT {ITEM_COLUMNS} FROM vcat c CROSS JOIN vitem i ON i.cat = c.id
                         WHERE i.kind = ?1 AND c.name = ?2 ORDER BY {order} LIMIT ?3 OFFSET ?4"
                    ))
                    .map_err(db_err)?;
                let rows = st.query_map(params![kind.code(), cat, limit, offset], row_to_item).map_err(db_err)?;
                rows.collect::<Result<_, _>>().map_err(db_err)?
            }
            None => {
                let hidden: std::collections::HashSet<String> = hidden.into_iter().collect();
                let mut st = db
                    .prepare_cached(&format!(
                        "SELECT {ITEM_COLUMNS} FROM vitem i LEFT JOIN vcat c ON c.id = i.cat
                         WHERE i.kind = ?1 ORDER BY {order}"
                    ))
                    .map_err(db_err)?;
                let rows = st.query_map(params![kind.code()], row_to_item).map_err(db_err)?;
                let mut out = Vec::new();
                let mut skip = offset as usize;
                for r in rows {
                    let it = r.map_err(db_err)?;
                    if it.category.as_ref().is_some_and(|c| hidden.contains(c)) {
                        continue;
                    }
                    if skip > 0 {
                        skip -= 1;
                        continue;
                    }
                    out.push(it);
                    if out.len() >= limit as usize {
                        break;
                    }
                }
                out
            }
        };
        Ok(items.into_iter().map(fix_item).collect())
    }

    /// Gespeicherte Sortierung für Filme bzw. Serien (Standard: zuletzt hinzugefügt).
    pub fn vod_sort(&self, kind: VodKind) -> VodSort {
        let key = if kind == VodKind::Movie { "vod_sort_m" } else { "vod_sort_s" };
        let v: Option<String> = self
            .lock()
            .query_row("SELECT value FROM setting WHERE key = ?1", [key], |r| r.get(0))
            .ok();
        match v.as_deref() {
            Some("name") => VodSort::Name,
            Some("year") => VodSort::Year,
            Some("rating") => VodSort::Rating,
            _ => VodSort::Added,
        }
    }

    pub fn set_vod_sort(&self, kind: VodKind, sort: VodSort) -> Result<(), CoreError> {
        let key = if kind == VodKind::Movie { "vod_sort_m" } else { "vod_sort_s" };
        self.set_setting(key, sort.code())
    }

    /// Suche im Titel (Groß-/Kleinschreibung, Umlaute und Satzzeichen egal). Mit `category`
    /// nur in dieser Kategorie, sonst in allen außer den ausgeblendeten. Höchstens `limit` (≤ 500) Treffer.
    pub fn vod_search(
        &self,
        kind: VodKind,
        query: String,
        category: Option<String>,
        hidden: Vec<String>,
        limit: u32,
    ) -> Result<Vec<VodItem>, CoreError> {
        // Lange Eingaben kürzen: Jeder Treffer-Vergleich läuft über alle Titel (Pentest F-50).
        let key: String = search_key(&query).chars().take(MAX_QUERY_CHARS).collect();
        if key.is_empty() {
            return Ok(Vec::new());
        }
        let limit = limit.min(500) as usize;
        let db = self.lock_vod();
        // `key` besteht nur aus Buchstaben/Ziffern: keine LIKE-Platzhalter möglich.
        if let Some(cat) = category {
            // CROSS JOIN wie in vod_items: nur die Titel dieser Kategorie prüfen.
            let mut st = db
                .prepare_cached(&format!(
                    "SELECT {ITEM_COLUMNS} FROM vcat c CROSS JOIN vitem i ON i.cat = c.id
                     WHERE i.kind = ?1 AND c.name = ?3 AND i.search LIKE '%' || ?2 || '%'
                     ORDER BY (i.search LIKE ?2 || '%') DESC, i.id LIMIT ?4"
                ))
                .map_err(db_err)?;
            let rows = st.query_map(params![kind.code(), key, cat, limit as i64], row_to_item).map_err(db_err)?;
            return rows.map(|r| r.map(fix_item)).collect::<Result<_, _>>().map_err(db_err);
        }
        let hidden: std::collections::HashSet<String> = hidden.into_iter().collect();
        let mut st = db
            .prepare_cached(&format!(
                "SELECT {ITEM_COLUMNS} FROM vitem i LEFT JOIN vcat c ON c.id = i.cat
                 WHERE i.kind = ?1 AND i.search LIKE '%' || ?2 || '%' ORDER BY (i.search LIKE ?2 || '%') DESC, i.id"
            ))
            .map_err(db_err)?;
        let rows = st.query_map(params![kind.code(), key], row_to_item).map_err(db_err)?;
        let mut out = Vec::new();
        for r in rows {
            let it = r.map_err(db_err)?;
            if it.category.as_ref().is_some_and(|c| hidden.contains(c)) {
                continue;
            }
            out.push(fix_item(it));
            if out.len() >= limit {
                break;
            }
        }
        Ok(out)
    }

    /// Merkliste: Titel merken oder entfernen.
    pub fn vod_set_favorite(&self, item: VodItem, favorite: bool) -> Result<(), CoreError> {
        let item = sanitize_item(&item).ok_or(CoreError::InvalidUrl)?;
        let key = format!("{}:{}", if item.kind == VodKind::Movie { "m" } else { "s" }, item.id);
        let db = self.lock();
        if favorite {
            let json = serde_json::to_string(&item).map_err(|e| CoreError::Vod { message: e.to_string() })?;
            db.execute(
                "INSERT INTO vod_pref (key, kind, item, favorite_at) VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(key) DO UPDATE SET item = ?3, favorite_at = COALESCE(favorite_at, ?4)",
                params![key, item.kind.code(), json, now() as i64],
            )
            .map_err(db_err)?;
            trim_prefs(&db)?;
        } else {
            db.execute("UPDATE vod_pref SET favorite_at = NULL WHERE key = ?1", [&key]).map_err(db_err)?;
            db.execute("DELETE FROM vod_pref WHERE key = ?1 AND watched_at IS NULL", [&key]).map_err(db_err)?;
        }
        Ok(())
    }

    /// Merkliste einer Art, zuletzt gemerkte zuerst.
    pub fn vod_favorites(&self, kind: VodKind) -> Result<Vec<VodItem>, CoreError> {
        let db = self.lock();
        let mut st = db
            .prepare_cached("SELECT item FROM vod_pref WHERE kind = ?1 AND favorite_at IS NOT NULL ORDER BY favorite_at DESC, rowid DESC LIMIT 5000")
            .map_err(db_err)?;
        let rows = st.query_map([kind.code()], |r| r.get::<_, String>(0)).map_err(db_err)?;
        let mut out = Vec::new();
        for r in rows {
            if let Some(it) = serde_json::from_str::<VodItem>(&r.map_err(db_err)?).ok().and_then(|i| sanitize_item(&i)) {
                out.push(it);
            }
        }
        Ok(out)
    }

    pub fn vod_is_favorite(&self, kind: VodKind, id: String) -> Result<bool, CoreError> {
        let key = format!("{}:{id}", if kind == VodKind::Movie { "m" } else { "s" });
        self.lock()
            .query_row("SELECT favorite_at IS NOT NULL FROM vod_pref WHERE key = ?1", [key], |r| r.get(0))
            .optional()
            .map(|v| v.unwrap_or(false))
            .map_err(db_err)
    }

    /// Wiedergabeposition speichern (Film oder Folge). Fast am Ende (≥ 95 %) gilt als gesehen;
    /// ist dann `next` (nächste Folge) bekannt, steht sie ab jetzt in „Weiterschauen“.
    pub fn vod_save_progress(
        &self,
        item: VodItem,
        episode: Option<Episode>,
        position_ms: u64,
        duration_ms: u64,
        next: Option<Episode>,
    ) -> Result<(), CoreError> {
        let item = sanitize_item(&item).ok_or(CoreError::InvalidUrl)?;
        let episode = match episode {
            Some(e) => Some(sanitize_episode(&e).ok_or(CoreError::InvalidUrl)?),
            None => None,
        };
        let next = match next {
            Some(e) if episode.is_some() => Some(sanitize_episode(&e).ok_or(CoreError::InvalidUrl)?),
            _ => None,
        };
        let key = match (&episode, item.kind) {
            (Some(e), _) => format!("e:{}", e.id),
            (None, VodKind::Movie) => format!("m:{}", item.id),
            (None, VodKind::Series) => return Err(CoreError::InvalidUrl),
        };
        let (pos, dur) = (position_ms.min(MAX_POSITION_MS), duration_ms.min(MAX_POSITION_MS));
        let item_json = serde_json::to_string(&item).map_err(|e| CoreError::Vod { message: e.to_string() })?;
        let ep_json = episode.as_ref().and_then(|e| serde_json::to_string(e).ok());
        let db = self.lock();
        db.execute(
            "INSERT INTO vod_pref (key, kind, item, episode, position_ms, duration_ms, watched_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(key) DO UPDATE SET item = ?3, episode = ?4, position_ms = ?5, duration_ms = ?6, watched_at = ?7",
            params![key, item.kind.code(), item_json, ep_json, pos as i64, dur as i64, now() as i64],
        )
        .map_err(db_err)?;
        let finished = dur > 0 && pos >= dur * 95 / 100;
        if let (true, Some(n)) = (finished, next.filter(|n| episode.as_ref().is_some_and(|e| e.id != n.id))) {
            // „Als Nächstes“: Position 0/0; eine angefangene Position bleibt, eine fertige beginnt neu.
            let n_json = serde_json::to_string(&n).map_err(|e| CoreError::Vod { message: e.to_string() })?;
            db.execute(
                "INSERT INTO vod_pref (key, kind, item, episode, position_ms, duration_ms, watched_at) VALUES (?1, ?2, ?3, ?4, 0, 0, ?5)
                 ON CONFLICT(key) DO UPDATE SET item = ?3, episode = ?4, watched_at = ?5,
                   position_ms = CASE WHEN duration_ms > 0 AND position_ms >= duration_ms * 95 / 100 THEN 0 ELSE position_ms END,
                   duration_ms = CASE WHEN duration_ms > 0 AND position_ms >= duration_ms * 95 / 100 THEN 0 ELSE duration_ms END",
                params![format!("e:{}", n.id), item.kind.code(), item_json, n_json, now() as i64 + 1],
            )
            .map_err(db_err)?;
        }
        trim_prefs(&db)
    }

    /// Positionen zu Schlüsseln (`m:<id>`, `e:<id>`); unbekannte fehlen.
    pub fn vod_positions(&self, keys: Vec<String>) -> Result<Vec<VodPosition>, CoreError> {
        let db = self.lock();
        let mut st = db
            .prepare_cached("SELECT position_ms, duration_ms FROM vod_pref WHERE key = ?1 AND watched_at IS NOT NULL")
            .map_err(db_err)?;
        let mut out = Vec::new();
        for key in keys.into_iter().filter(|k| valid_key(k)).take(MAX_EPISODES) {
            if let Some((p, d)) = st.query_row([&key], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))).optional().map_err(db_err)? {
                out.push(VodPosition { key, position_ms: p.max(0) as u64, duration_ms: d.max(0) as u64 });
            }
        }
        Ok(out)
    }

    /// „Weiterschauen“: angefangene Filme/Folgen (≥ 30 s, < 95 %) und bei Serien die
    /// nächste Folge nach einer fertig gesehenen (Position 0), neueste zuerst, pro Serie
    /// nur die zuletzt gesehene Folge.
    pub fn vod_continue(&self, limit: u32) -> Result<Vec<VodResume>, CoreError> {
        let db = self.lock();
        let mut st = db
            .prepare_cached(
                "SELECT item, episode, position_ms, duration_ms FROM vod_pref
                 WHERE watched_at IS NOT NULL AND (
                     (position_ms >= 30000 AND (duration_ms = 0 OR position_ms < duration_ms * 95 / 100))
                     OR (episode IS NOT NULL AND position_ms = 0 AND duration_ms = 0))
                 ORDER BY watched_at DESC, rowid DESC LIMIT 2000",
            )
            .map_err(db_err)?;
        let rows = st
            .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?, r.get::<_, i64>(2)?, r.get::<_, i64>(3)?)))
            .map_err(db_err)?;
        let mut seen = std::collections::HashSet::new();
        let mut out = Vec::new();
        for r in rows {
            let (item, ep, p, d) = r.map_err(db_err)?;
            let Some(item) = serde_json::from_str::<VodItem>(&item).ok().and_then(|i| sanitize_item(&i)) else { continue };
            if !seen.insert((item.kind, item.id.clone())) {
                continue;
            }
            let episode = ep.and_then(|e| serde_json::from_str::<Episode>(&e).ok()).and_then(|e| sanitize_episode(&e));
            out.push(VodResume { item, episode, position_ms: p.max(0) as u64, duration_ms: d.max(0) as u64 });
            if out.len() >= limit.min(200) as usize {
                break;
            }
        }
        Ok(out)
    }

    /// Eintrag aus „Weiterschauen“ entfernen (Film oder alle Folgen einer Serie).
    pub fn vod_forget_progress(&self, kind: VodKind, id: String) -> Result<(), CoreError> {
        let db = self.lock();
        let rows: Vec<(String, String)> = {
            let mut st = db.prepare("SELECT key, item FROM vod_pref WHERE kind = ?1 AND watched_at IS NOT NULL").map_err(db_err)?;
            let r = st.query_map([kind.code()], |r| Ok((r.get(0)?, r.get(1)?))).map_err(db_err)?;
            r.collect::<Result<_, _>>().map_err(db_err)?
        };
        for (key, item) in rows {
            if serde_json::from_str::<VodItem>(&item).is_ok_and(|i| i.id == id) {
                db.execute("UPDATE vod_pref SET watched_at = NULL, position_ms = 0 WHERE key = ?1", [&key]).map_err(db_err)?;
                db.execute("DELETE FROM vod_pref WHERE key = ?1 AND favorite_at IS NULL", [&key]).map_err(db_err)?;
            }
        }
        Ok(())
    }
}

/// Hält `vod_pref` klein: älteste Einträge über [`MAX_VOD_PREFS`] fliegen raus.
fn trim_prefs(db: &Connection) -> Result<(), CoreError> {
    db.execute(
        "DELETE FROM vod_pref WHERE key IN (SELECT key FROM vod_pref
         ORDER BY MAX(COALESCE(watched_at, 0), COALESCE(favorite_at, 0)) DESC LIMIT -1 OFFSET ?1)",
        [MAX_VOD_PREFS],
    )
    .map_err(db_err)?;
    Ok(())
}

impl PlaylistStore {
    pub(crate) fn lock_vod(&self) -> std::sync::MutexGuard<'_, Connection> {
        self.vod.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn import_vod_with(&self, playlist_url: &str, limits: &FetchLimits) -> Result<VodSummary, CoreError> {
        let acc = Account::from_url(playlist_url)
            .ok_or_else(|| CoreError::Vod { message: "Filme und Serien gibt es nur bei Xtream-Zugängen (get.php mit Benutzer und Passwort)".into() })?;
        let agent = net::make_agent(limits);
        let cat_limits = FetchLimits { max_bytes: 16 * 1024 * 1024, ..*limits };
        let list_limits = FetchLimits { max_bytes: limits.max_bytes.min(MAX_LIST_BYTES), ..*limits };

        let mut conn = Connection::open(&self.vod_path).map_err(db_err)?;
        let _ = conn.busy_timeout(std::time::Duration::from_secs(30));
        let tx = conn.transaction().map_err(db_err)?;
        tx.execute_batch("DELETE FROM vitem; DELETE FROM vcat;").map_err(db_err)?;

        let mut summary = VodSummary { movies: 0, series: 0, movie_categories: 0, series_categories: 0, skipped: 0, truncated: false, imported_at_unix: now(), note: None };
        for kind in [VodKind::Movie, VodKind::Series] {
            let (cat_action, list_action, max) = match kind {
                VodKind::Movie => ("get_vod_categories", "get_vod_streams", MAX_MOVIES),
                VodKind::Series => ("get_series_categories", "get_series", MAX_SERIES),
            };
            // Kategorien: Panel-ID → Datenbank-ID.
            let mut cats: HashMap<String, i64> = HashMap::new();
            let mut db_err_slot = None;
            stream_list::<RawCategory>(&agent, &acc.api_url(cat_action), &cat_limits, &mut |c| {
                let (Some(id), Some(name)) = (c.category_id.as_ref().and_then(Id::digits), flex_text(c.category_name)) else { return true };
                let name = clean_text(&name, MAX_NAME);
                if name.is_empty() || cats.contains_key(&id) || cats.len() >= MAX_CATEGORIES {
                    return true;
                }
                match tx.execute("INSERT INTO vcat (kind, ext_id, name) VALUES (?1, ?2, ?3)", params![kind.code(), id, name]) {
                    Ok(_) => {
                        cats.insert(id, tx.last_insert_rowid());
                        true
                    }
                    Err(e) => {
                        db_err_slot = Some(e);
                        false
                    }
                }
            })?;
            if let Some(e) = db_err_slot.take() {
                return Err(db_err(e));
            }
            let mut count = 0usize;
            let mut skipped = 0u32;
            let mut truncated = false;
            {
                let mut ins = tx
                    .prepare_cached(
                        "INSERT OR IGNORE INTO vitem (kind, ext_id, cat, name, search, poster, year, rating, ext, plot, added)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
                    )
                    .map_err(db_err)?;
                let (sk, _) = stream_list::<RawVod>(&agent, &acc.api_url(list_action), &list_limits, &mut |v| {
                    let id = match kind {
                        VodKind::Movie => v.stream_id.as_ref(),
                        VodKind::Series => v.series_id.as_ref(),
                    }
                    .and_then(Id::digits);
                    let name = text(flex_text(v.name).or(flex_text(v.title)), MAX_NAME);
                    let (Some(id), Some(name)) = (id, name) else {
                        skipped = skipped.saturating_add(1);
                        return true;
                    };
                    if crate::display::is_separator(&name) {
                        skipped = skipped.saturating_add(1);
                        return true;
                    }
                    if count >= max {
                        truncated = true;
                        return false;
                    }
                    let cat = v.category_id.as_ref().and_then(Id::digits).and_then(|c| cats.get(&c).copied());
                    let poster = match kind {
                        VodKind::Movie => flex_text(v.stream_icon).or(flex_text(v.cover)),
                        VodKind::Series => flex_text(v.cover).or(flex_text(v.stream_icon)),
                    }
                    .and_then(|p| validate_logo_url(&p));
                    let date = flex_text(v.release_date).or(flex_text(v.release_date_camel));
                    let year = year_of(v.year.as_ref(), date.as_deref());
                    let rating = rating_of(v.rating.as_ref());
                    // Filme: fertige URL mit Platzhalter; Serien: nichts (URL pro Folge).
                    let url = (kind == VodKind::Movie).then(|| movie_url(&acc, &id, &clean_ext(flex_text(v.container_extension).as_deref(), "mp4")));
                    let plot = if kind == VodKind::Series { text(flex_text(v.plot), MAX_PLOT) } else { None };
                    let added = added_of(v.added.as_ref(), v.last_modified.as_ref());
                    match ins.execute(params![kind.code(), id, cat, name, search_key(&name), poster, year, rating.map(f64::from), url, plot, added]) {
                        Ok(n) => {
                            count += n;
                            if n == 0 {
                                skipped = skipped.saturating_add(1);
                            }
                            true
                        }
                        Err(e) => {
                            db_err_slot = Some(e);
                            false
                        }
                    }
                })?;
                skipped = skipped.saturating_add(sk);
            }
            if let Some(e) = db_err_slot.take() {
                return Err(db_err(e));
            }
            summary.skipped = summary.skipped.saturating_add(skipped);
            // Leer geblieben: sichtbar machen, ob das Panel nichts schickt oder ob wir nichts lesen konnten.
            if count == 0 {
                let what = if kind == VodKind::Movie { "Filme" } else { "Serien" };
                let msg = if skipped == 0 {
                    format!("{what}: Der Server liefert keine Einträge")
                } else {
                    format!("{what}: {skipped} Einträge vom Server, keiner lesbar")
                };
                summary.note = Some(match summary.note.take() {
                    Some(prev) => format!("{prev}; {msg}"),
                    None => msg,
                });
            }
            summary.truncated |= truncated;
            match kind {
                VodKind::Movie => {
                    summary.movies = count as u32;
                    summary.movie_categories = cats.len() as u32;
                }
                VodKind::Series => {
                    summary.series = count as u32;
                    summary.series_categories = cats.len() as u32;
                }
            }
        }
        let json = serde_json::json!({
            "movies": summary.movies, "series": summary.series, "movie_categories": summary.movie_categories,
            "series_categories": summary.series_categories, "skipped": summary.skipped, "truncated": summary.truncated,
            "at": summary.imported_at_unix, "note": summary.note,
        });
        tx.execute("INSERT OR REPLACE INTO meta (key, value) VALUES ('vod', ?1)", [json.to_string()]).map_err(db_err)?;
        tx.commit().map_err(db_err)?;
        Ok(summary)
    }
}

// ---------------------------------------------------------------- Details

fn detail_limits() -> FetchLimits {
    FetchLimits { max_bytes: MAX_DETAIL_BYTES, total_timeout: std::time::Duration::from_secs(30), ..FetchLimits::default() }
}

fn fetch_json(acc: &Account, action: &str, param: (&str, &str), limits: &FetchLimits) -> Result<Value, CoreError> {
    let mut u = url::Url::parse(&acc.api_url(action)).map_err(|_| CoreError::InvalidUrl)?;
    u.query_pairs_mut().append_pair(param.0, param.1);
    let agent = net::make_agent(limits);
    let (reader, final_url) = net::open(&agent, u.as_str(), limits)?;
    serde_json::from_reader(BufReader::new(JsonGuard::new(reader))).map_err(|e| json_error(e, &final_url, limits))
}

fn v_str(v: &Value, keys: &[&str], max: usize) -> Option<String> {
    keys.iter().find_map(|k| match v.get(*k)? {
        Value::String(s) => text(Some(s.clone()), max),
        Value::Number(n) => Some(n.to_string()),
        Value::Array(a) => a.iter().find_map(|x| x.as_str()).and_then(|s| text(Some(s.to_string()), max)),
        _ => None,
    })
}

fn v_num(v: &Value, keys: &[&str]) -> Option<f64> {
    keys.iter().find_map(|k| match v.get(*k)? {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse().ok(),
        _ => None,
    })
    .filter(|x: &f64| x.is_finite())
}

fn v_img(v: &Value, keys: &[&str]) -> Option<String> {
    v_str(v, keys, 2048).and_then(|u| validate_logo_url(&u))
}

/// Dauer in Sekunden. Panels liefern sie uneinheitlich: `duration` als „01:52:00“,
/// „1:52“ (Stunden:Minuten) oder Zahl, `duration_secs` manchmal in Minuten,
/// `episode_run_time`/`runtime` in Minuten. Reihenfolge: Uhrzeit-Format zuerst
/// (eindeutig), Zahlen unter 300 gelten als Minuten (Film/Folge < 5 min ist selten).
fn v_duration(v: &Value) -> Option<u32> {
    let ok = |s: i64| (1..=48 * 3600).contains(&s).then_some(s as u32);
    let mins_or_secs = |n: i64| if n < 300 { n.saturating_mul(60) } else { n };
    let clock = v_str(v, &["duration"], 16).and_then(|d| {
        let parts: Vec<i64> = d.split(':').map(|p| p.trim().parse().ok()).collect::<Option<_>>()?;
        match parts.as_slice() {
            [h, m, s] => Some(h.saturating_mul(3600).saturating_add(m.saturating_mul(60)).saturating_add(*s)),
            [h, m] => Some(h.saturating_mul(3600).saturating_add(m.saturating_mul(60))),
            [n] => Some(mins_or_secs(*n)),
            _ => None,
        }
    });
    clock
        .and_then(ok)
        .or_else(|| v_num(v, &["duration_secs"]).map(|s| mins_or_secs(s as i64)).and_then(ok))
        .or_else(|| v_num(v, &["episode_run_time", "runtime"]).map(|m| (m as i64).saturating_mul(60)).and_then(ok))
}

fn details_from(info: &Value, fallback_name: &str) -> VodDetails {
    VodDetails {
        name: v_str(info, &["name", "title", "o_name"], MAX_NAME).unwrap_or_else(|| clean_text(fallback_name, MAX_NAME)),
        plot: v_str(info, &["plot", "description", "overview"], MAX_PLOT),
        genre: v_str(info, &["genre"], MAX_SHORT),
        cast: v_str(info, &["cast", "actors"], MAX_SHORT),
        director: v_str(info, &["director"], MAX_SHORT),
        release: v_str(info, &["releasedate", "release_date", "releaseDate"], 32),
        duration_secs: v_duration(info),
        rating: v_num(info, &["rating"]).filter(|r| *r > 0.0 && *r <= 10.0).map(|r| (r * 10.0).round() as f32 / 10.0),
        poster: v_img(info, &["movie_image", "cover_big", "cover"]),
        backdrop: v_img(info, &["backdrop_path"]),
    }
}

fn digits_param(id: &str) -> Result<&str, CoreError> {
    if !id.is_empty() && id.len() <= 20 && id.bytes().all(|b| b.is_ascii_digit()) {
        Ok(id)
    } else {
        Err(CoreError::InvalidUrl)
    }
}

/// Details eines Films (Beschreibung, Besetzung, Laufzeit …). Blockiert.
#[uniffi::export]
pub fn vod_movie_details(playlist_url: String, movie_id: String) -> Result<MovieDetails, CoreError> {
    movie_details_with(&playlist_url, &movie_id, &detail_limits())
}

pub fn movie_details_with(playlist_url: &str, movie_id: &str, limits: &FetchLimits) -> Result<MovieDetails, CoreError> {
    let acc = Account::from_url(playlist_url).ok_or(CoreError::InvalidUrl)?;
    let id = digits_param(movie_id)?;
    let v = fetch_json(&acc, "get_vod_info", ("vod_id", id), limits)?;
    let empty = Value::Null;
    let info = v.get("info").filter(|i| i.is_object()).unwrap_or(&empty);
    let data = v.get("movie_data").filter(|i| i.is_object()).unwrap_or(&empty);
    if info.is_null() && data.is_null() {
        return Err(CoreError::Vod { message: "Der Server kennt diesen Film nicht (mehr)".into() });
    }
    let name = v_str(data, &["name"], MAX_NAME).unwrap_or_default();
    let ext = clean_ext(v_str(data, &["container_extension"], 8).as_deref(), "mp4");
    Ok(MovieDetails { info: details_from(info, &name), url: movie_url(&acc, id, &ext) })
}

/// Details einer Serie mit Staffeln und Folgen. Blockiert.
#[uniffi::export]
pub fn vod_series_details(playlist_url: String, series_id: String) -> Result<SeriesDetails, CoreError> {
    series_details_with(&playlist_url, &series_id, &detail_limits())
}

pub fn series_details_with(playlist_url: &str, series_id: &str, limits: &FetchLimits) -> Result<SeriesDetails, CoreError> {
    let acc = Account::from_url(playlist_url).ok_or(CoreError::InvalidUrl)?;
    let id = digits_param(series_id)?;
    let v = fetch_json(&acc, "get_series_info", ("series_id", id), limits)?;
    let empty = Value::Null;
    let info = v.get("info").filter(|i| i.is_object()).unwrap_or(&empty);
    // Staffelnamen (optional).
    let mut names: HashMap<u32, String> = HashMap::new();
    if let Some(Value::Array(seasons)) = v.get("seasons") {
        for s in seasons.iter().take(MAX_SEASONS) {
            if let (Some(n), Some(name)) = (v_num(s, &["season_number"]), v_str(s, &["name"], MAX_NAME)) {
                names.insert(n.clamp(0.0, 10_000.0) as u32, name);
            }
        }
    }
    // Folgen: {"1": [...], "2": [...]} oder [[...], [...]].
    let groups: Vec<(Option<u32>, &Vec<Value>)> = match v.get("episodes") {
        Some(Value::Object(m)) => m.iter().filter_map(|(k, e)| Some((k.parse().ok(), e.as_array()?))).collect(),
        Some(Value::Array(a)) => a.iter().filter_map(|e| Some((None, e.as_array()?))).collect(),
        _ => Vec::new(),
    };
    let mut by_season: std::collections::BTreeMap<u32, Vec<Episode>> = Default::default();
    let mut total = 0usize;
    'outer: for (season_key, eps) in groups.into_iter().take(MAX_SEASONS) {
        for e in eps {
            if total >= MAX_EPISODES {
                break 'outer;
            }
            let Some(eid) = v_str(e, &["id"], 24).filter(|i| !i.is_empty() && i.len() <= 20 && i.bytes().all(|b| b.is_ascii_digit())) else { continue };
            let season = v_num(e, &["season"]).map(|s| s.clamp(0.0, 10_000.0) as u32).or(season_key).unwrap_or(1);
            let number = v_num(e, &["episode_num"]).map(|n| n.clamp(0.0, 100_000.0) as u32).unwrap_or(0);
            let ei = e.get("info").filter(|i| i.is_object()).unwrap_or(&empty);
            let ext = clean_ext(v_str(e, &["container_extension"], 8).as_deref(), "mp4");
            by_season.entry(season).or_default().push(Episode {
                title: v_str(e, &["title"], MAX_NAME).map_or_else(|| format!("Folge {number}"), |t| crate::display::episode_title(&t, number)),
                plot: v_str(ei, &["plot", "overview"], MAX_PLOT),
                duration_secs: v_duration(ei),
                image: v_img(ei, &["movie_image", "cover_big"]),
                url: episode_url(&acc, &eid, &ext),
                id: eid,
                season,
                number,
            });
            total += 1;
        }
    }
    let seasons = by_season
        .into_iter()
        .take(MAX_SEASONS)
        .map(|(n, mut eps)| {
            eps.sort_by_key(|e| e.number);
            Season { number: n, name: names.remove(&n).unwrap_or_else(|| format!("Staffel {n}")), episodes: eps }
        })
        .collect();
    let name = v_str(info, &["name"], MAX_NAME).unwrap_or_default();
    Ok(SeriesDetails { info: details_from(info, &name), seasons })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn guard_read(data: &[u8]) -> io::Result<Vec<u8>> {
        let mut out = Vec::new();
        JsonGuard::new(io::Cursor::new(data.to_vec())).read_to_end(&mut out)?;
        Ok(out)
    }

    #[test]
    fn json_guard_limits_strings_only() {
        // Große Antwort mit vielen kurzen Strings: in Ordnung.
        let many = format!("[{}]", vec![r#"{"name":"Film","plot":"kurz \"zitiert\""}"#; 50_000].join(","));
        assert!(guard_read(many.as_bytes()).is_ok());
        // Ein langer String: abgelehnt – auch mit lauter maskierten Anführungszeichen.
        let long = format!("[\"{}\"]", "a".repeat(MAX_JSON_STRING + 10));
        assert!(guard_read(long.as_bytes()).is_err());
        let escaped = format!("[\"{}\"]", "\\\"".repeat(MAX_JSON_STRING));
        assert!(guard_read(escaped.as_bytes()).is_err());
        // Viel Leerraum/Zahlen außerhalb von Strings ist kein Problem für den Guard.
        let numbers = format!("[{}]", vec!["1"; 300_000].join(","));
        assert!(guard_read(numbers.as_bytes()).is_ok());
    }

    #[test]
    fn helpers() {
        assert_eq!(clean_ext(Some("MKV"), "mp4"), "mkv");
        assert_eq!(clean_ext(Some("../x"), "mp4"), "mp4");
        assert_eq!(clean_ext(Some("mp4?a=b"), "mp4"), "mp4");
        assert_eq!(year_of(None, Some("1972-03-15")), Some(1972));
        assert_eq!(year_of(Some(&Flex::Str("abc".into())), Some("x")), None);
        assert_eq!(year_of(Some(&Flex::Num(99999.0)), None), None);
        assert_eq!(rating_of(Some(&Flex::Str("7.45".into()))), Some(7.5));
        assert_eq!(rating_of(Some(&Flex::Num(f64::NAN))), None);
        assert_eq!(rating_of(Some(&Flex::Num(55.0))), None);
        assert!(valid_key("m:123") && valid_key("e:1") && !valid_key("x:1") && !valid_key("m:1;DROP") && !valid_key("m:"));
        let v: Value = serde_json::json!({"duration": "01:52:30"});
        assert_eq!(v_duration(&v), Some(6750));
        assert_eq!(v_duration(&serde_json::json!({"duration": "99999:00:00"})), None);
        assert_eq!(v_duration(&serde_json::json!({"duration_secs": "5400"})), Some(5400));
        // Bei Chris: „1 Min.“ für einen 75-min-Film (Minuten bzw. Stunden:Minuten).
        assert_eq!(v_duration(&serde_json::json!({"duration": "01:15"})), Some(4500));
        assert_eq!(v_duration(&serde_json::json!({"duration_secs": 75, "duration": ""})), Some(4500));
        assert_eq!(v_duration(&serde_json::json!({"duration_secs": "75", "duration": "01:15:00"})), Some(4500));
        assert_eq!(v_duration(&serde_json::json!({"episode_run_time": "45"})), Some(2700));
        assert_eq!(v_duration(&serde_json::json!({"duration": "-5:00:00"})), None);
        assert_eq!(v_duration(&serde_json::json!({"duration": "9223372036854775807:59"})), None);
    }
}
