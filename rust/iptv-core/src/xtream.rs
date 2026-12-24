use crate::lang::t;
use std::collections::HashMap;
use std::fmt;
use std::io::BufReader;

use percent_encoding::{utf8_percent_encode, AsciiSet, CONTROLS};
use serde::de::{DeserializeSeed, IgnoredAny, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer};
use url::Url;

use crate::m3u::{Channel, MAX_ATTR_LEN, MAX_GROUP_LEN, MAX_NAME_LEN};
use crate::net::{self, FetchLimits};
use crate::sanitize::{clean_text, validate_logo_url};
use crate::CoreError;

pub const CRED_PLACEHOLDER: &str = "/{U}/{P}/";

pub const CRED_QUERY_PLACEHOLDER: &str = "username={U}&password={P}";

const SEGMENT: &AsciiSet = &CONTROLS.add(b' ').add(b'"').add(b'#').add(b'<').add(b'>').add(b'`')
    .add(b'?').add(b'{').add(b'}').add(b'/').add(b'%').add(b'\\').add(b'^').add(b'|').add(b'[').add(b']');

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Account {
    pub base: String,
    pub username: String,
    pub password: String,

    pub ext: &'static str,
}

impl Account {
    pub fn from_url(raw: &str) -> Option<Account> {
        let url = Url::parse(raw).ok()?;
        if !url.path().ends_with("/get.php") {
            return None;
        }
        let q: HashMap<_, _> = url.query_pairs().collect();
        let username = q.get("username").filter(|v| !v.is_empty())?.to_string();
        let password = q.get("password").filter(|v| !v.is_empty())?.to_string();
        let ext = match q.get("output").map(|o| o.to_ascii_lowercase()) {
            Some(o) if o == "m3u8" || o == "hls" => "m3u8",
            _ => "ts",
        };
        let mut base = format!("{}://{}", url.scheme(), url.host_str()?);
        if let Some(p) = url.port() {
            base.push_str(&format!(":{p}"));
        }

        base.push_str(url.path().trim_end_matches("/get.php"));
        Some(Account { base, username, password, ext })
    }

    pub fn xmltv_url(&self) -> String {
        let mut u = Url::parse(&format!("{}/xmltv.php", self.base)).expect("Basis-URL ist gültig");
        u.query_pairs_mut().append_pair("username", &self.username).append_pair("password", &self.password);
        u.into()
    }

    pub(crate) fn api_url(&self, action: &str) -> String {
        let mut u = Url::parse(&format!("{}/player_api.php", self.base)).expect("Basis-URL ist gültig");
        u.query_pairs_mut()
            .append_pair("username", &self.username)
            .append_pair("password", &self.password)
            .append_pair("action", action);
        u.into()
    }

    pub(crate) fn info_url(&self) -> String {
        let mut u = Url::parse(&format!("{}/player_api.php", self.base)).expect("Basis-URL ist gültig");
        u.query_pairs_mut().append_pair("username", &self.username).append_pair("password", &self.password);
        u.into()
    }

    fn cred_segments(&self) -> String {
        format!(
            "/{}/{}/",
            utf8_percent_encode(&self.username, SEGMENT),
            utf8_percent_encode(&self.password, SEGMENT)
        )
    }

    pub fn mask(&self, stream_url: &str) -> String {
        let mut out = stream_url.replacen(&self.cred_segments(), CRED_PLACEHOLDER, 1);
        if out == stream_url {
            let raw = format!("/{}/{}/", self.username, self.password);
            out = stream_url.replacen(&raw, CRED_PLACEHOLDER, 1);
        }
        out
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct XtreamLogin {
    pub server: String,
    pub username: String,
    pub password: String,
}

const MAX_LOGIN_LEN: usize = 256;

#[uniffi::export]
pub fn xtream_playlist_url(login: XtreamLogin) -> Result<String, CoreError> {
    let user = login.username.trim();
    let pass = login.password.trim();
    let bad = |v: &str| v.is_empty() || v.chars().count() > MAX_LOGIN_LEN || v.chars().any(char::is_control);
    if bad(user) || bad(pass) {
        return Err(CoreError::InvalidUrl);
    }
    let raw = login.server.trim();
    let with_scheme = if raw.contains("://") { raw.to_string() } else { format!("http://{raw}") };
    let server = Url::parse(&with_scheme).map_err(|_| CoreError::InvalidUrl)?;
    if !matches!(server.scheme(), "http" | "https")
        || server.host_str().is_none()
        || !server.username().is_empty()
        || server.password().is_some()
        || server.query().is_some()
        || server.fragment().is_some()
    {
        return Err(CoreError::InvalidUrl);
    }

    let path = server.path().trim_end_matches('/');
    let path = path.strip_suffix("/get.php").or_else(|| path.strip_suffix("/player_api.php")).unwrap_or(path);
    let mut url = server.clone();
    url.set_path(&format!("{path}/get.php"));
    url.query_pairs_mut()
        .append_pair("username", user)
        .append_pair("password", pass)
        .append_pair("type", "m3u_plus")
        .append_pair("output", "ts");
    let url: String = url.into();
    crate::net::parse_playlist_url(&url)?;
    Ok(url)
}

#[uniffi::export]
pub fn xtream_login(url: String) -> Option<XtreamLogin> {
    Account::from_url(&url).map(|a| XtreamLogin { server: a.base, username: a.username, password: a.password })
}

pub fn resolve_stream_url(stored_url: String, playlist_url: String) -> String {
    match Account::from_url(&playlist_url) {
        Some(acc) if stored_url.contains(CRED_PLACEHOLDER) => stored_url.replacen(CRED_PLACEHOLDER, &acc.cred_segments(), 1),
        Some(acc) if stored_url.contains(CRED_QUERY_PLACEHOLDER) => {
            let q = url::form_urlencoded::Serializer::new(String::new())
                .append_pair("username", &acc.username)
                .append_pair("password", &acc.password)
                .finish();
            stored_url.replacen(CRED_QUERY_PLACEHOLDER, &q, 1)
        }
        _ => stored_url,
    }
}

#[derive(Deserialize)]
#[serde(untagged)]
pub(crate) enum Id {
    Num(u64),
    Str(String),
    #[allow(dead_code)]
    Other(IgnoredAny),
}

impl Id {
    pub(crate) fn digits(&self) -> Option<String> {
        match self {
            Id::Num(n) => Some(n.to_string()),
            Id::Str(s) if !s.is_empty() && s.len() <= 20 && s.bytes().all(|b| b.is_ascii_digit()) => Some(s.clone()),
            _ => None,
        }
    }
}

#[derive(Deserialize)]
struct Category {
    category_id: Option<Id>,
    category_name: Option<String>,
}

#[derive(Deserialize)]
struct LiveStream {
    name: Option<String>,
    stream_id: Option<Id>,
    stream_icon: Option<String>,
    epg_channel_id: Option<String>,
    category_id: Option<Id>,

    tv_archive: Option<Id>,

    tv_archive_duration: Option<Id>,
}

pub const MAX_ARCHIVE_DAYS: u32 = 30;

pub struct LiveImport {
    pub categories: Vec<String>,
    pub skipped: u32,
    pub truncated: bool,
}

const MAX_CATEGORIES: usize = 20_000;
const MAX_API_BYTES: u64 = 64 * 1024 * 1024;

pub fn load_live(
    agent: &ureq::Agent,
    acc: &Account,
    limits: &FetchLimits,
    sink: &mut dyn FnMut(Channel, u32) -> bool,
) -> Result<LiveImport, CoreError> {
    let cat_limits = FetchLimits { max_bytes: limits.max_bytes.min(16 * 1024 * 1024), ..*limits };
    let (reader, url) = net::open(agent, &acc.api_url("get_live_categories"), &cat_limits)?;
    let cats: Vec<Category> = serde_json::from_reader(BufReader::new(reader))
        .map_err(|e| json_error(e, &url, &cat_limits))?;
    let mut names: HashMap<String, String> = HashMap::new();
    let mut categories = Vec::new();
    for c in cats.into_iter().take(MAX_CATEGORIES) {
        let (Some(id), Some(name)) = (c.category_id.as_ref().and_then(Id::digits), c.category_name) else { continue };
        let name = clean_text(&name, MAX_GROUP_LEN);
        if name.is_empty() || names.contains_key(&id) {
            continue;
        }
        categories.push(name.clone());
        names.insert(id, name);
    }

    let stream_limits = FetchLimits { max_bytes: limits.max_bytes.min(MAX_API_BYTES), ..*limits };
    let limits = &stream_limits;
    let (reader, url) = net::open(agent, &acc.api_url("get_live_streams"), limits)?;
    let mut state = StreamState { acc, names: &names, sink, skipped: 0, stopped: false };
    let mut de = serde_json::Deserializer::from_reader(BufReader::with_capacity(64 * 1024, crate::vod::JsonGuard::new(reader)));
    (&mut state).deserialize(&mut de).map_err(|e| json_error(e, &url, limits))?;
    Ok(LiveImport { categories, skipped: state.skipped, truncated: state.stopped })
}

pub fn server_offset(agent: &ureq::Agent, acc: &Account, limits: &FetchLimits) -> Option<i64> {
    let small = FetchLimits { max_bytes: 1024 * 1024, ..*limits };
    let (reader, _) = net::open(agent, &acc.info_url(), &small).ok()?;
    let v: serde_json::Value = serde_json::from_reader(BufReader::new(crate::vod::JsonGuard::new(reader))).ok()?;
    offset_from_server_info(v.get("server_info")?)
}

pub(crate) fn offset_from_server_info(si: &serde_json::Value) -> Option<i64> {
    let ts = match si.get("timestamp_now")? {
        serde_json::Value::Number(n) => n.as_i64()?,
        serde_json::Value::String(s) => s.trim().parse().ok()?,
        _ => return None,
    };
    let local = parse_local_time(si.get("time_now")?.as_str()?)?;

    let off = ((local - ts) as f64 / 900.0).round() as i64 * 900;
    (off.abs() <= 14 * 3600).then_some(off)
}

fn parse_local_time(t: &str) -> Option<i64> {
    let t = t.trim();
    if t.len() < 16 || !t.is_ascii() {
        return None;
    }
    let n = |r: std::ops::Range<usize>| t.get(r)?.parse::<i64>().ok();
    let (y, mo, d, h, mi) = (n(0..4)?, n(5..7)?, n(8..10)?, n(11..13)?, n(14..16)?);
    let sec = if t.len() >= 19 { n(17..19)? } else { 0 };
    if !(1..=12).contains(&mo) || !(1..=31).contains(&d) || h > 23 || mi > 59 || sec > 60 {
        return None;
    }
    Some(crate::epg::days_from_civil(y, mo, d) * 86_400 + h * 3600 + mi * 60 + sec)
}

pub(crate) fn timeshift_url(stored_live_url: &str, start_unix: i64, minutes: i64, offset: i64, hls: bool) -> Option<String> {
    let (base, id, _) = live_parts(stored_live_url)?;
    let stamp = timeshift_stamp(start_unix + offset);
    let ext = if hls { "m3u8" } else { "ts" };
    Some(format!("{base}/timeshift{CRED_PLACEHOLDER}{minutes}/{stamp}/{id}.{ext}"))
}

pub(crate) fn timeshift_php_url(stored_live_url: &str, start_unix: i64, minutes: i64, offset: i64) -> Option<String> {
    let (base, id, _) = live_parts(stored_live_url)?;
    let stamp = timeshift_stamp(start_unix + offset);
    Some(format!("{base}/streaming/timeshift.php?{CRED_QUERY_PLACEHOLDER}&stream={id}&start={stamp}&duration={minutes}"))
}

fn timeshift_stamp(local_unix: i64) -> String {
    let t = crate::epg::format_time_for_tests(local_unix);
    format!("{}-{}-{}:{}-{}", &t[0..4], &t[4..6], &t[6..8], &t[8..10], &t[10..12])
}

pub(crate) fn live_parts(stored_live_url: &str) -> Option<(&str, &str, bool)> {
    let marker = format!("/live{CRED_PLACEHOLDER}");
    let (base, rest) = stored_live_url.split_once(&marker)?;
    let (id, ext) = rest.split_once('.').unwrap_or((rest, ""));
    if id.is_empty() || id.len() > 20 || !id.bytes().all(|b| b.is_ascii_digit()) || !plain_base(base) {
        return None;
    }
    Some((base, id, ext.eq_ignore_ascii_case("m3u8")))
}

fn plain_base(base: &str) -> bool {
    base.split_once("://").is_some_and(|(scheme, rest)| {
        matches!(scheme, "http" | "https") && !rest.is_empty() && !rest.contains(['/', '{', '}', '?', '#', '@'])
    })
}

pub(crate) fn json_error(e: serde_json::Error, url: &Url, limits: &FetchLimits) -> CoreError {
    if e.is_io() && e.to_string().contains(crate::vod::JSON_GUARD_MSG) {
        return CoreError::Network { message: t("Antwort des Servers enthält einen zu langen Text (abgelehnt)", "Server response contains an overly long text (rejected)") };
    }
    if e.is_io() {
        return net::io_error(std::io::Error::from(e), url, limits);
    }
    CoreError::NotAPlaylist
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Item {
    Stream(LiveStream),
    #[allow(dead_code)]
    Other(IgnoredAny),
}

struct StreamState<'a> {
    acc: &'a Account,
    names: &'a HashMap<String, String>,
    sink: &'a mut dyn FnMut(Channel, u32) -> bool,
    skipped: u32,
    stopped: bool,
}

impl StreamState<'_> {
    fn handle(&mut self, s: LiveStream) {
        let Some(id) = s.stream_id.as_ref().and_then(Id::digits) else {
            self.skipped = self.skipped.saturating_add(1);
            return;
        };
        let name = s.name.map(|n| clean_text(&n, MAX_NAME_LEN)).filter(|n| !n.is_empty());
        let group = s.category_id.as_ref().and_then(Id::digits).and_then(|c| self.names.get(&c).cloned());
        let channel = Channel {
            name: name.clone().unwrap_or_else(|| format!("{} {id}", t("Sender", "Channel"))),
            url: format!("{}/live{}{id}.{}", self.acc.base, CRED_PLACEHOLDER, self.acc.ext),
            group,
            tvg_id: s.epg_channel_id.map(|v| clean_text(&v, MAX_ATTR_LEN)).filter(|v| !v.is_empty()),
            tvg_name: name,
            logo: s.stream_icon.and_then(|v| validate_logo_url(&v)),
            user_agent: None,
            referrer: None,
            number: None,
        };
        let archive = match s.tv_archive.as_ref().and_then(Id::digits).as_deref() {
            Some("1") => s.tv_archive_duration.as_ref().and_then(Id::digits).and_then(|d| d.parse::<u32>().ok()).unwrap_or(0).min(MAX_ARCHIVE_DAYS),
            _ => 0,
        };
        if !(self.sink)(channel, archive) {
            self.stopped = true;
        }
    }
}

impl<'de> DeserializeSeed<'de> for &mut StreamState<'_> {
    type Value = ();
    fn deserialize<D: Deserializer<'de>>(self, d: D) -> Result<(), D::Error> {
        d.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for &mut StreamState<'_> {
    type Value = ();
    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("Liste von Live-Sendern")
    }
    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
        while let Some(item) = seq.next_element::<Item>()? {
            if self.stopped {
                continue;
            }
            match item {
                Item::Stream(s) => self.handle(s),
                Item::Other(_) => self.skipped = self.skipped.saturating_add(1),
            }
        }
        Ok(())
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        while let Some((_, item)) = map.next_entry::<IgnoredAny, Item>()? {
            if self.stopped {
                continue;
            }
            match item {
                Item::Stream(s) => self.handle(s),
                Item::Other(_) => self.skipped = self.skipped.saturating_add(1),
            }
        }
        Ok(())
    }
}

const MAX_CHANNEL_EPG_BYTES: u64 = 4 * 1024 * 1024;

const MAX_CHANNEL_EPG_ITEMS: usize = 3_000;

#[derive(Deserialize)]
struct EpgTable {
    #[serde(default)]
    epg_listings: Vec<EpgItem>,
}

#[derive(Deserialize)]
struct EpgItem {
    title: Option<String>,
    description: Option<String>,
    start_timestamp: Option<Id>,

    stop_timestamp: Option<Id>,
    end_timestamp: Option<Id>,
}

fn b64_text(v: Option<String>, max: usize) -> Option<String> {
    use base64::Engine;
    let raw = v?;

    let limited: String = raw.chars().take(max * 2).collect();
    let compact: String = limited.chars().filter(|c| !c.is_whitespace()).collect();
    let decoded = base64::engine::general_purpose::STANDARD
        .decode(compact.as_bytes())
        .or_else(|_| base64::engine::general_purpose::STANDARD_NO_PAD.decode(compact.trim_end_matches('=').as_bytes()))
        .ok()
        .and_then(|b| String::from_utf8(b).ok())
        .filter(|t| !t.chars().any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t')));

    let text = decoded.unwrap_or(limited);
    let text = clean_text(&text.replace(['\n', '\r', '\t'], " "), max);
    (!text.is_empty()).then_some(text)
}

pub fn stream_id_of(url: &str) -> Option<String> {
    let path = url.split(['?', '#']).next()?;
    let last = path.rsplit('/').next()?;
    let id = last.split('.').next()?;
    (!id.is_empty() && id.len() <= 20 && id.bytes().all(|b| b.is_ascii_digit())).then(|| id.to_string())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EpgAction {
    Full,

    Short,
}

#[derive(Debug, Default)]
pub struct ChannelEpg {
    pub programmes: Vec<crate::epg::Programme>,

    pub listings: usize,

    pub no_time: usize,

    pub outside: usize,
}

pub fn load_channel_epg(
    agent: &ureq::Agent,
    acc: &Account,
    action: EpgAction,
    stream_id: &str,
    channel_id: &str,
    limits: &FetchLimits,
    (from, to): (i64, i64),
) -> Result<ChannelEpg, CoreError> {
    let lim = FetchLimits { max_bytes: MAX_CHANNEL_EPG_BYTES, ..*limits };
    let name = match action {
        EpgAction::Full => "get_simple_data_table",
        EpgAction::Short => "get_short_epg",
    };
    let mut u = Url::parse(&acc.api_url(name)).map_err(|_| CoreError::InvalidUrl)?;
    u.query_pairs_mut().append_pair("stream_id", stream_id);
    if action == EpgAction::Short {
        u.query_pairs_mut().append_pair("limit", "100");
    }
    let (reader, url) = net::open(agent, u.as_str(), &lim)?;
    let table: EpgTable = serde_json::from_reader(BufReader::new(crate::vod::JsonGuard::new(reader))).map_err(|e| json_error(e, &url, &lim))?;
    let ts = |v: Option<Id>| v.as_ref().and_then(Id::digits).and_then(|d| d.parse::<i64>().ok());
    let mut out = ChannelEpg { listings: table.epg_listings.len(), ..Default::default() };
    for it in table.epg_listings.into_iter().take(MAX_CHANNEL_EPG_ITEMS) {
        let (Some(start), Some(stop)) = (ts(it.start_timestamp), ts(it.stop_timestamp).or_else(|| ts(it.end_timestamp))) else {
            out.no_time += 1;
            continue;
        };
        if stop <= start || stop - start > 86_400 || stop <= from || start >= to {
            out.outside += 1;
            continue;
        }
        let Some(title) = b64_text(it.title, crate::epg::MAX_TITLE) else { continue };
        out.programmes.push(crate::epg::Programme {
            channel_id: channel_id.to_string(),
            start,
            stop,
            title,
            description: b64_text(it.description, crate::epg::MAX_DESC),
        });
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn login(server: &str, user: &str, pass: &str) -> XtreamLogin {
        XtreamLogin { server: server.into(), username: user.into(), password: pass.into() }
    }

    #[test]
    fn xtream_login_round_trip_and_validation() {
        let url = xtream_playlist_url(login(" panel.example:8080/ ", "max", "p&ss=1 x")).unwrap();
        assert!(url.starts_with("http://panel.example:8080/get.php?username=max&password=p%26ss%3D1+x&"), "{url}");
        assert_eq!(xtream_login(url.clone()), Some(login("http://panel.example:8080", "max", "p&ss=1 x")));
        let acc = Account::from_url(&url).unwrap();
        assert_eq!((acc.username.as_str(), acc.password.as_str(), acc.ext), ("max", "p&ss=1 x", "ts"));

        let u = xtream_playlist_url(login("https://p.example/iptv/player_api.php", "a", "b")).unwrap();
        assert!(u.starts_with("https://p.example/iptv/get.php?username=a&password=b"), "{u}");

        for (s, u, p) in [
            ("ftp://p.example", "a", "b"),
            ("file:///etc/passwd", "a", "b"),
            ("p.example", "", "b"),
            ("p.example", "a", " "),
            ("p.example", "a\nX-Header: 1", "b"),
            ("http://user:pw@p.example", "a", "b"),
            ("http://p.example/?x=1", "a", "b"),
            ("", "a", "b"),
        ] {
            let l = login(s, u, p);
            assert!(xtream_playlist_url(l).is_err(), "{s} {u} {p}");
        }
        assert!(xtream_playlist_url(login("p.example", &"x".repeat(300), "b")).is_err());
        assert_eq!(xtream_login("https://p.example/list.m3u".into()), None);
    }

    #[test]
    fn stream_id_and_base64_texts() {
        assert_eq!(stream_id_of("http://h/live/{U}/{P}/123.ts").as_deref(), Some("123"));
        assert_eq!(stream_id_of("http://h/{U}/{P}/77?x=1").as_deref(), Some("77"));
        for bad in ["http://h/x/abc.ts", "http://h/", "http://h/1234567890123456789012.ts"] {
            assert_eq!(stream_id_of(bad), None, "{bad}");
        }
        assert_eq!(b64_text(Some("VGFnZXNzY2hhdQ==".into()), 256).as_deref(), Some("Tagesschau"));
        assert_eq!(b64_text(Some("VGFnZXNzY2hhdQ".into()), 256).as_deref(), Some("Tagesschau"), "ohne Padding");
        assert_eq!(b64_text(Some("Tatort: Der Fall".into()), 256).as_deref(), Some("Tatort: Der Fall"), "Klartext bleibt");
        assert_eq!(b64_text(Some("  ".into()), 256), None);
        assert_eq!(b64_text(Some(String::new()), 256), None);

        assert_eq!(b64_text(Some("QQBC/w==".into()), 256).as_deref(), Some("QQBC/w=="), "Binärmüll → Rohtext");

        let huge = "QUFB".repeat(750_000);
        assert!(b64_text(Some(huge), 256).unwrap().chars().count() <= 256);
    }

    #[test]
    fn detects_account() {
        let a = Account::from_url("http://line.example.top:8080/get.php?username=chris&password=g%26heim&type=m3u_plus&output=ts").unwrap();
        assert_eq!(a.base, "http://line.example.top:8080");
        assert_eq!(a.password, "g&heim");
        assert_eq!(a.ext, "ts");
        assert_eq!(Account::from_url("https://x.example/p/get.php?username=u&password=p&output=m3u8").unwrap().ext, "m3u8");
        assert_eq!(Account::from_url("https://x.example/p/get.php?username=u&password=p").unwrap().base, "https://x.example/p");
        assert!(Account::from_url("http://x.example/list.m3u?username=u&password=p").is_none());
        assert!(Account::from_url("http://x.example/get.php?username=u").is_none());
    }

    #[test]
    fn server_offset_and_timeshift_url() {
        let si = serde_json::json!({"timestamp_now": 1_797_000_000, "time_now": "2026-12-11 18:00:05"});

        let off = offset_from_server_info(&si).unwrap();
        assert_eq!(off % 900, 0);
        assert_eq!(offset_from_server_info(&serde_json::json!({"timestamp_now": "1797000000", "time_now": "kaputt"})), None);
        assert_eq!(offset_from_server_info(&serde_json::json!({"timestamp_now": 0, "time_now": "2026-12-11 18:00:00"})), None, "> 14 h");
        assert_eq!(parse_local_time("2026-13-01 00:00"), None);
        assert_eq!(parse_local_time("2026-12-11 18:00:00ü"), None);
        let u = timeshift_url("http://h.example:8080/live/{U}/{P}/42.ts", 0, 60, 3600, false).unwrap();
        assert_eq!(u, "http://h.example:8080/timeshift/{U}/{P}/60/1970-01-01:01-00/42.ts");
        let u = timeshift_url("http://h.example:8080/live/{U}/{P}/42.ts", 0, 60, 0, true).unwrap();
        assert_eq!(u, "http://h.example:8080/timeshift/{U}/{P}/60/1970-01-01:00-00/42.m3u8");
        assert_eq!(live_parts("http://h.example/live/{U}/{P}/42.m3u8").map(|p| p.2), Some(true));
        let php = timeshift_php_url("http://h.example:8080/live/{U}/{P}/42.ts", 0, 60, 0).unwrap();
        assert_eq!(php, "http://h.example:8080/streaming/timeshift.php?username={U}&password={P}&stream=42&start=1970-01-01:00-00&duration=60");
        let resolved = resolve_stream_url(php, "http://h.example:8080/get.php?username=a%26b&password=p%3Dw".into());
        assert!(resolved.contains("?username=a%26b&password=p%3Dw&stream=42"), "{resolved}");
        assert_eq!(timeshift_url("http://h.example/live/{U}/{P}/../x.ts", 0, 60, 0, false), None);
        assert_eq!(timeshift_url("http://h.example/movie/{U}/{P}/42.mkv", 0, 60, 0, false), None);
        assert_eq!(timeshift_url("http://h/{U}/{P}/live/{U}/{P}/42.ts", 0, 60, 0, false), None);
    }

    #[test]
    fn api_url_encodes_credentials() {
        let a = Account::from_url("http://h.example/get.php?username=a%26b&password=c%3Dd").unwrap();
        let u = a.api_url("get_live_streams");
        assert_eq!(u, "http://h.example/player_api.php?username=a%26b&password=c%3Dd&action=get_live_streams");
    }

    #[test]
    fn mask_and_resolve_roundtrip() {
        let pl = "http://h.example/get.php?username=chris&password=g%2Fh%20x";
        let a = Account::from_url(pl).unwrap();
        let masked = a.mask("http://h.example/live/chris/g%2Fh%20x/42.ts");
        assert_eq!(masked, "http://h.example/live/{U}/{P}/42.ts");
        assert!(!masked.contains("chris"));
        assert_eq!(resolve_stream_url(masked, pl.into()), "http://h.example/live/chris/g%2Fh%20x/42.ts");

        assert_eq!(a.mask("http://cdn.example/a.ts"), "http://cdn.example/a.ts");
    }

    fn run(json: &str) -> (Vec<Channel>, u32) {
        let acc = Account::from_url("http://h.example/get.php?username=u&password=p").unwrap();
        let names: HashMap<String, String> = [("5".to_string(), "Sport".to_string())].into();
        let mut out = Vec::new();
        let mut sink = |c: Channel, _days: u32| {
            out.push(c);
            true
        };
        let mut st = StreamState { acc: &acc, names: &names, sink: &mut sink, skipped: 0, stopped: false };
        let mut de = serde_json::Deserializer::from_str(json);
        (&mut st).deserialize(&mut de).unwrap();
        let skipped = st.skipped;
        (out, skipped)
    }

    #[test]
    fn parses_streams_and_rejects_injection() {
        let (ch, skipped) = run(r#"[
            {"name":"Sport 1 HD","stream_id":"12","category_id":5,"stream_icon":"http://l.example/s.png","epg_channel_id":"sport1.de"},
            {"name":"Böse","stream_id":"../../etc/passwd","category_id":"5"},
            {"name":"Auch böse","stream_id":"1?x=","category_id":"5"},
            {"name":"\u202Egnipool","stream_id":13,"category_id":"99","stream_icon":"javascript:alert(1)"},
            null, 7, {"stream_id":14}
        ]"#);
        assert_eq!(ch.len(), 3);
        assert_eq!(ch[0].url, "http://h.example/live/{U}/{P}/12.ts");
        assert_eq!(ch[0].group.as_deref(), Some("Sport"));
        assert_eq!(ch[0].logo.as_deref(), Some("http://l.example/s.png"));
        assert_eq!(ch[1].name, "gnipool");
        assert_eq!(ch[1].group, None);
        assert_eq!(ch[1].logo, None);
        assert_eq!(ch[2].name, "Sender 14");
        assert_eq!(skipped, 4);
    }

    #[test]
    fn accepts_object_form() {
        let (ch, _) = run(r#"{"a":{"name":"X","stream_id":1},"b":{"name":"Y","stream_id":2}}"#);
        assert_eq!(ch.len(), 2);
    }
}
