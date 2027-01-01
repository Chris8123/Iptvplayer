use crate::lang::t;
use std::collections::VecDeque;
use std::io::{ErrorKind, Read, Write};
use std::net::{IpAddr, SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{sync_channel, Receiver, SyncSender, TrySendError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::json;
use sha2::{Digest, Sha256};

use crate::sanitize::clean_text;
use crate::CoreError;

pub const MAX_PACKET: usize = 64 * 1024;
const KEEP_ALIVE_SECS: u16 = 30;
const PING_EVERY: Duration = Duration::from_secs(20);
const DEAD_AFTER: Duration = Duration::from_secs(65);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const RATE_WINDOW: Duration = Duration::from_secs(5);
const RATE_MAX: usize = 10;
const MAX_NAME: usize = 100;
const MAX_FAVOURITES: usize = 100;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum HaTls {
    Off,

    System,

    Pinned { sha256_hex: String },
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct HaConfig {
    pub host: String,
    pub port: u16,
    pub username: Option<String>,
    pub password: Option<String>,
    pub tls: HaTls,

    pub device_name: String,

    pub device_id: String,
}

impl std::fmt::Debug for HaConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HaConfig")
            .field("host", &self.host)
            .field("port", &self.port)
            .field("username", &self.username)
            .field("password", &self.password.as_ref().map(|_| "***"))
            .field("tls", &self.tls)
            .field("device_name", &self.device_name)
            .field("device_id", &self.device_id)
            .finish()
    }
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Enum)]
pub enum HaNoticeIcon {
    #[default]
    Bell,
    Kitchen,
    Washer,
    Heating,
    Door,
    Light,
    Package,
    Camera,
    Warning,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct HaGauge {
    pub value: f64,
    pub min: f64,
    pub max: f64,
    pub unit: String,
    pub current: Option<f64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HaAction {
    pub id: String,
    pub label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HaIntro {
    pub url: String,
    pub frames: u32,
    pub frame_ms: u32,
}

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct HaNoticeSpec {
    pub key: String,
    pub title: Option<String>,
    pub label: Option<String>,
    pub message: String,
    pub image_url: Option<String>,
    pub refresh_secs: Option<u32>,
    pub intro: Option<HaIntro>,
    pub icon: HaNoticeIcon,
    pub countdown_secs: Option<u32>,
    pub gauge: Option<HaGauge>,
    pub action: Option<HaAction>,
    pub warning: bool,
    pub important: bool,
    pub seconds: u32,
}

#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum HaCommand {
    ChannelNumber { number: u32 },
    ChannelName { name: String },
    Favourite { name: String },
    PlayPause,
    Play,
    Pause,
    Stop,
    NextChannel,
    PreviousChannel,
    Volume { percent: u8 },

    Notify { notice: HaNoticeSpec },
    Dismiss { key: Option<String> },
}

#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct HaState {
    pub status: String,
    pub channel: Option<String>,
    pub channel_number: Option<u32>,
    pub programme: Option<String>,

    pub title: Option<String>,
    pub volume: u8,

    pub logo: Option<String>,

    pub position_secs: Option<u32>,
    pub duration_secs: Option<u32>,

    pub provider_ok: Option<bool>,
    pub watch_minutes_today: Option<u32>,
    pub favourite_channel: Option<String>,

    pub next_programme: Option<String>,
    pub next_start: Option<i64>,
    pub sleep_minutes: Option<u32>,

    pub dropped_frames: Option<u32>,
    pub reconnects: Option<u32>,
    pub seamless_reconnects: Option<u32>,
    pub buffer_secs: Option<u32>,
}

#[uniffi::export(with_foreign)]
pub trait HaListener: Send + Sync {
    fn on_command(&self, command: HaCommand);
    fn on_connection(&self, connected: bool, message: String);
}

enum Outbound {
    State(String),
    Logo(String),
    Event(String),
    Action(String),
    Visible(bool),
    Favourites(Vec<String>),
}

#[derive(Default)]
struct Retained {
    state: Option<String>,
    logo: Option<String>,
    visible: bool,
    favourites: Vec<String>,
}

#[derive(uniffi::Object)]
pub struct HaClient {
    cfg: HaConfig,
    listener: Arc<dyn HaListener>,
    stop: Arc<AtomicBool>,
    running: AtomicBool,
    thread: Mutex<Option<std::thread::JoinHandle<()>>>,
    tx: SyncSender<Outbound>,
    rx: Mutex<Option<Receiver<Outbound>>>,
    retained: Arc<Mutex<Retained>>,
}

#[uniffi::export]
impl HaClient {
    #[uniffi::constructor]
    pub fn new(config: HaConfig, listener: Arc<dyn HaListener>) -> Result<Arc<Self>, CoreError> {
        let cfg = check_config(config)?;
        let (tx, rx) = sync_channel(64);
        Ok(Arc::new(Self {
            cfg,
            listener,
            stop: Arc::new(AtomicBool::new(false)),
            running: AtomicBool::new(false),
            thread: Mutex::new(None),
            tx,
            rx: Mutex::new(Some(rx)),
            retained: Arc::default(),
        }))
    }

    pub fn start(&self) {
        if self.running.swap(true, Ordering::SeqCst) {
            return;
        }
        let Some(rx) = self.rx.lock().unwrap_or_else(|e| e.into_inner()).take() else { return };
        let (cfg, listener, stop, last) = (self.cfg.clone(), self.listener.clone(), self.stop.clone(), self.retained.clone());
        let handle = std::thread::Builder::new()
            .name("ha-mqtt".into())
            .spawn(move || run(cfg, listener, stop, rx, last))
            .ok();
        *self.thread.lock().unwrap_or_else(|e| e.into_inner()) = handle;
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(h) = self.thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = h.join();
        }
    }

    pub fn publish_state(&self, state: HaState) {
        let mut r = self.retained();
        let s = state_json(&state, &r.favourites);
        r.state = Some(s.clone());
        let logo = state.logo.as_deref().and_then(public_logo).filter(|l| r.logo.as_ref() != Some(l));
        if logo.is_some() {
            r.logo.clone_from(&logo);
        }
        drop(r);
        self.send(Outbound::State(s));
        if let Some(l) = logo {
            self.send(Outbound::Logo(l));
        }
    }

    pub fn publish_reminder(&self, title: String, channel: String, start_unix: i64) {
        let ev = json!({
            "event_type": "reminder",
            "title": clean_text(&title, MAX_NAME),
            "channel": clean_text(&channel, MAX_NAME),
            "start": start_unix,
        });
        self.send(Outbound::Event(ev.to_string()));
    }

    pub fn publish_notice_action(&self, id: String, title: String) {
        let ev = json!({"event_type": "action", "action": clean_text(&id, MAX_NAME), "title": clean_text(&title, MAX_NAME)});
        self.send(Outbound::Action(ev.to_string()));
    }

    pub fn set_visible(&self, visible: bool) {
        let mut r = self.retained();
        if std::mem::replace(&mut r.visible, visible) != visible {
            drop(r);
            self.send(Outbound::Visible(visible));
        }
    }

    pub fn set_favourites(&self, names: Vec<String>) {
        let mut seen = std::collections::HashSet::new();
        let names: Vec<String> =
            names.iter().map(|n| clean_text(n, MAX_NAME)).filter(|n| !n.is_empty() && seen.insert(n.clone())).take(MAX_FAVOURITES).collect();
        let mut r = self.retained();
        if r.favourites != names {
            r.favourites = names.clone();
            drop(r);
            self.send(Outbound::Favourites(names));
        }
    }
}

impl HaClient {
    fn retained(&self) -> std::sync::MutexGuard<'_, Retained> {
        self.retained.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn send(&self, m: Outbound) {
        if let Err(TrySendError::Full(_)) = self.tx.try_send(m) {}
    }
}

impl Drop for HaClient {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
    }
}

fn ha_err(m: impl Into<String>) -> CoreError {
    CoreError::Network { message: m.into() }
}

pub fn check_config(mut c: HaConfig) -> Result<HaConfig, CoreError> {
    c.host = c.host.trim().trim_start_matches('[').trim_end_matches(']').to_string();
    let host_ok = !c.host.is_empty()
        && c.host.len() <= 253
        && c.host.chars().all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, '.' | '-' | ':'));
    if !host_ok {
        return Err(ha_err(t("Ungültiger Broker-Name (nur Buchstaben, Ziffern, Punkt, Bindestrich)", "Invalid broker name (letters, digits, dot, hyphen only)")));
    }
    if c.port == 0 {
        return Err(ha_err(t("Ungültiger Port", "Invalid port")));
    }
    let id_ok = (6..=32).contains(&c.device_id.len()) && c.device_id.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit());
    if !id_ok {
        return Err(ha_err(t("Ungültige Geräte-ID", "Invalid device ID")));
    }
    c.device_name = clean_text(c.device_name.trim(), 40);
    if c.device_name.is_empty() {
        c.device_name = "Fernvio".into();
    }
    c.username = c.username.map(|u| u.trim().to_string()).filter(|u| !u.is_empty());
    c.password = c.password.filter(|p| !p.is_empty());
    if c.username.as_ref().is_some_and(|u| u.len() > 256) || c.password.as_ref().is_some_and(|p| p.len() > 256) {
        return Err(ha_err(t("Benutzername/Passwort zu lang", "Username/password too long")));
    }
    if let HaTls::Pinned { sha256_hex } = &c.tls {
        let hex: String = sha256_hex.chars().filter(|ch| !matches!(ch, ':' | ' ')).collect::<String>().to_ascii_lowercase();
        if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(ha_err(t("Fingerabdruck muss 64 Hex-Zeichen (SHA-256) haben", "Fingerprint must be 64 hex characters (SHA-256)")));
        }
        c.tls = HaTls::Pinned { sha256_hex: hex };
    }
    Ok(c)
}

pub fn is_home_network(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => a.is_private() || a.is_link_local(),
        IpAddr::V6(a) => {
            if let Some(v4) = a.to_ipv4_mapped() {
                return v4.is_private() || v4.is_link_local();
            }
            let s0 = a.segments()[0];
            (s0 & 0xfe00) == 0xfc00 || (s0 & 0xffc0) == 0xfe80
        }
    }
}

pub fn resolve_home(host: &str, port: u16) -> Result<Vec<SocketAddr>, CoreError> {
    let addrs: Vec<SocketAddr> = (host, port)
        .to_socket_addrs()
        .map_err(|_| ha_err(t("Broker nicht gefunden (Name/IP prüfen)", "Broker not found (check name/IP)")))?
        .take(8)
        .collect();
    if addrs.is_empty() {
        return Err(ha_err(t("Broker nicht gefunden (Name/IP prüfen)", "Broker not found (check name/IP)")));
    }
    #[cfg(test)]
    if port == tests::LOOPBACK_PORT.load(Ordering::SeqCst) && addrs.iter().all(|a| a.ip().is_loopback()) {
        return Ok(addrs);
    }
    if addrs.iter().any(|a| !is_home_network(a.ip())) {
        return Err(ha_err(t("Broker liegt nicht im Heimnetz – aus Sicherheitsgründen gesperrt", "Broker is not on the home network – blocked for security")));
    }
    Ok(addrs)
}

fn put_str(out: &mut Vec<u8>, s: &[u8]) {
    out.extend_from_slice(&(s.len().min(u16::MAX as usize) as u16).to_be_bytes());
    out.extend_from_slice(&s[..s.len().min(u16::MAX as usize)]);
}

fn packet(header: u8, body: &[u8]) -> Vec<u8> {
    let mut out = vec![header];
    let mut len = body.len();
    loop {
        let mut b = (len % 128) as u8;
        len /= 128;
        if len > 0 {
            b |= 0x80;
        }
        out.push(b);
        if len == 0 {
            break;
        }
    }
    out.extend_from_slice(body);
    out
}

pub(crate) fn connect_packet(cfg: &HaConfig, will_topic: &str) -> Vec<u8> {
    let mut b = Vec::new();
    put_str(&mut b, b"MQTT");
    b.push(4);
    let mut flags = 0x02 | 0x04 | 0x20;
    if cfg.username.is_some() {
        flags |= 0x80;
    }
    if cfg.password.is_some() {
        flags |= 0x40;
    }
    b.push(flags);
    b.extend_from_slice(&KEEP_ALIVE_SECS.to_be_bytes());
    put_str(&mut b, format!("iptvplayer-{}", cfg.device_id).as_bytes());
    put_str(&mut b, will_topic.as_bytes());
    put_str(&mut b, b"offline");
    if let Some(u) = &cfg.username {
        put_str(&mut b, u.as_bytes());
    }
    if let Some(p) = &cfg.password {
        put_str(&mut b, p.as_bytes());
    }
    packet(0x10, &b)
}

pub(crate) fn publish_packet(topic: &str, payload: &[u8], retain: bool) -> Vec<u8> {
    let mut b = Vec::new();
    put_str(&mut b, topic.as_bytes());
    b.extend_from_slice(payload);
    packet(0x30 | u8::from(retain), &b)
}

fn subscribe_packet(filter: &str) -> Vec<u8> {
    let mut b = vec![0, 1];
    put_str(&mut b, filter.as_bytes());
    b.push(0);
    packet(0x82, &b)
}

pub(crate) fn take_packet(buf: &mut VecDeque<u8>) -> Result<Option<(u8, Vec<u8>)>, CoreError> {
    if buf.len() < 2 {
        return Ok(None);
    }
    let mut len = 0usize;
    let mut mult = 1usize;
    let mut i = 1;
    loop {
        let Some(&b) = buf.get(i) else { return Ok(None) };
        len += usize::from(b & 0x7f) * mult;
        if len > MAX_PACKET {
            return Err(ha_err(t("Broker schickte ein zu großes Paket", "Broker sent a packet that is too large")));
        }
        i += 1;
        if b & 0x80 == 0 {
            break;
        }
        mult *= 128;
        if i > 4 {
            return Err(ha_err(t("Ungültiges MQTT-Paket", "Invalid MQTT packet")));
        }
    }
    if buf.len() < i + len {
        return Ok(None);
    }
    let header = buf[0];
    buf.drain(..i);
    let body: Vec<u8> = buf.drain(..len).collect();
    Ok(Some((header, body)))
}

pub(crate) fn parse_publish(header: u8, body: &[u8]) -> Option<(String, Vec<u8>, Option<u16>)> {
    let tl = usize::from(u16::from_be_bytes([*body.first()?, *body.get(1)?]));
    let topic = std::str::from_utf8(body.get(2..2 + tl)?).ok()?.to_string();
    let mut rest = 2 + tl;
    let qos = (header >> 1) & 0x03;
    let id = if qos > 0 {
        let id = u16::from_be_bytes([*body.get(rest)?, *body.get(rest + 1)?]);
        rest += 2;
        Some(id)
    } else {
        None
    };
    Some((topic, body.get(rest..)?.to_vec(), id))
}

pub fn parse_command(base: &str, topic: &str, payload: &[u8]) -> Option<HaCommand> {
    let name = topic.strip_prefix(base)?.strip_prefix("/set/")?;
    let limit = if name == "notify" { MAX_NOTIFY_PAYLOAD } else { 256 };
    if payload.len() > limit {
        return None;
    }
    let text = std::str::from_utf8(payload).ok()?.trim();
    if name == "notify" {
        return parse_notify(text);
    }
    let press = text.eq_ignore_ascii_case("PRESS");
    match name {
        "channel" => {
            if !text.is_empty() && text.len() <= 5 && text.bytes().all(|b| b.is_ascii_digit()) {
                let n: u32 = text.parse().ok()?;
                (n > 0).then_some(HaCommand::ChannelNumber { number: n })
            } else {
                let n = clean_text(text, MAX_NAME);
                (!n.trim().is_empty()).then(|| HaCommand::ChannelName { name: n.trim().to_string() })
            }
        }
        "volume" => {
            let v: f64 = text.parse().ok()?;
            (v.is_finite() && (0.0..=100.0).contains(&v)).then(|| HaCommand::Volume { percent: v.round() as u8 })
        }
        "favourite" => {
            let n = clean_text(text, MAX_NAME);
            (!n.is_empty()).then_some(HaCommand::Favourite { name: n })
        }
        "play" if press => Some(HaCommand::Play),
        "pause" if press => Some(HaCommand::Pause),
        "play_pause" if press => Some(HaCommand::PlayPause),
        "stop" if press => Some(HaCommand::Stop),
        "next" if press => Some(HaCommand::NextChannel),
        "previous" if press => Some(HaCommand::PreviousChannel),
        _ => None,
    }
}

const MAX_NOTIFY_PAYLOAD: usize = 2048;
const MAX_NOTIFY_TEXT: usize = 300;
const NOTIFY_DEFAULT_SECS: u32 = 10;
const MAX_ACTION: usize = 40;
const INTRO_FRAMES: u32 = 6;
const INTRO_FRAME_MS: u32 = 500;
const MAX_COUNTDOWN_SECS: f64 = 86_400.0;
const MAX_GAUGE: f64 = 1e9;
const REFRESH_MIN_SECS: f64 = 2.0;
const REFRESH_MAX_SECS: f64 = 60.0;

fn parse_notify(text: &str) -> Option<HaCommand> {
    let o = match serde_json::from_str::<serde_json::Value>(text) {
        Ok(serde_json::Value::Object(o)) => o,
        _ => serde_json::Map::from_iter([("message".to_string(), text.into())]),
    };
    let string = |k: &str| o.get(k).and_then(|v| v.as_str());
    let number = |k: &str| o.get(k).and_then(|v| v.as_f64()).filter(|v| v.is_finite());
    let name = |k: &str| string(k).map(|t| clean_text(t, MAX_NAME)).filter(|t| !t.is_empty());
    let id = name("id");
    if o.get("dismiss").and_then(|v| v.as_bool()) == Some(true) {
        return Some(HaCommand::Dismiss { key: id });
    }
    let title = name("title");
    let message = clean_text(string("message").unwrap_or_default(), MAX_NOTIFY_TEXT);

    let image_url = string("image").and_then(crate::ha_image::check_image_url).map(|u| u.to_string());
    let limited = |k: &str| number(k).filter(|v| v.abs() <= MAX_GAUGE);
    let gauge = limited("value").map(|value| {
        let (min, max) = (limited("min").unwrap_or(0.0), limited("max").unwrap_or(100.0));
        let (min, max) = if min < max { (min, max) } else { (0.0, 100.0) };
        HaGauge { value, min, max, unit: string("unit").map(|u| clean_text(u, 10)).unwrap_or_default(), current: limited("current") }
    });
    let intro = string("intro").and_then(crate::ha_image::check_image_url).map(|u| HaIntro {
        url: u.to_string(),
        frames: number("intro_frames").map_or(INTRO_FRAMES, |v| v.clamp(1.0, f64::from(crate::ha_image::MAX_INTRO_FRAMES)) as u32),
        frame_ms: number("intro_ms").map_or(INTRO_FRAME_MS, |v| v.clamp(100.0, 2000.0) as u32),
    });
    if message.is_empty() && title.is_none() && image_url.is_none() && gauge.is_none() {
        return None;
    }
    let icon = match string("icon") {
        Some("kitchen") => HaNoticeIcon::Kitchen,
        Some("washer") => HaNoticeIcon::Washer,
        Some("heating") => HaNoticeIcon::Heating,
        Some("door") => HaNoticeIcon::Door,
        Some("light") => HaNoticeIcon::Light,
        Some("package") => HaNoticeIcon::Package,
        Some("camera") => HaNoticeIcon::Camera,
        Some("warning") => HaNoticeIcon::Warning,
        _ => HaNoticeIcon::Bell,
    };
    let countdown_secs = number("countdown").filter(|v| *v >= 1.0).map(|v| v.min(MAX_COUNTDOWN_SECS) as u32);
    let seconds = number("seconds").map_or(NOTIFY_DEFAULT_SECS, |v| v.clamp(3.0, 120.0) as u32);
    let label = name("label");
    let action = o.get("action").and_then(|a| {
        let field = |k: &str| a.get(k).and_then(|v| v.as_str()).map(|t| clean_text(t, MAX_ACTION)).filter(|t| !t.is_empty());
        Some(HaAction { id: field("id")?, label: field("label")? })
    });
    let flag = |k: &str| o.get(k).and_then(|v| v.as_bool()) == Some(true);
    let key = id.unwrap_or_else(|| match (&title, &label, countdown_secs) {
        (None, None, None) => format!("\u{1}{message}"),
        (t, l, c) => format!("\u{1}{}\u{1}{}\u{1}{}", t.as_deref().unwrap_or_default(), l.as_deref().unwrap_or_default(), c.is_some()),
    });
    let refresh_secs = image_url.as_ref().and(number("refresh")).filter(|v| *v > 0.0).map(|v| v.clamp(REFRESH_MIN_SECS, REFRESH_MAX_SECS) as u32);
    let warning = flag("warning");
    let notice = HaNoticeSpec {
        key,
        title,
        label,
        message,
        image_url,
        refresh_secs,
        intro,
        icon,
        countdown_secs,
        gauge,
        action,
        warning,
        important: warning || flag("important"),
        seconds,
    };
    Some(HaCommand::Notify { notice })
}

fn public_logo(raw: &str) -> Option<String> {
    let mut u = url::Url::parse(raw).ok()?;
    if !matches!(u.scheme(), "http" | "https") || u.host_str().is_none() {
        return None;
    }
    u.set_username("").ok()?;
    u.set_password(None).ok()?;
    u.set_query(None);
    u.set_fragment(None);
    let s = u.to_string();
    (s.len() <= 500).then_some(s)
}

fn state_json(s: &HaState, favourites: &[String]) -> String {
    let status = match s.status.as_str() {
        "playing" | "paused" | "buffering" | "error" => s.status.as_str(),
        _ => "idle",
    };
    let t = |v: &Option<String>| v.as_deref().map(|x| clean_text(x, MAX_NAME));
    let (pos, dur) = match (s.position_secs, s.duration_secs) {
        (Some(p), Some(d)) if d > 0 => (Some(p.min(d)), Some(d)),
        _ => (None, None),
    };
    let remaining = pos.zip(dur).map(|(p, d)| (d - p).div_ceil(60));
    let progress = pos.zip(dur).map(|(p, d)| (u64::from(p) * 100 / u64::from(d)) as u32);
    json!({
        "status": status,
        "channel": t(&s.channel),
        "channel_number": s.channel_number,
        "programme": t(&s.programme),
        "title": t(&s.title),
        "volume": s.volume.min(100),

        "volume_level": f64::from(s.volume.min(100)) / 100.0,
        "logo": s.logo.as_deref().and_then(public_logo),
        "position": pos,
        "duration": dur,
        "progress": progress,
        "provider": s.provider_ok.map(|ok| if ok { "ON" } else { "OFF" }),
        "watch_minutes_today": s.watch_minutes_today,
        "favourite_channel": t(&s.favourite_channel),
        "favourite": t(&s.channel).filter(|c| favourites.contains(c)),
        "media_title": t(&s.title).or_else(|| t(&s.programme)),
        "remaining": remaining,
        "next_programme": t(&s.next_programme),
        "next_start": s.next_programme.as_ref().and(s.next_start),
        "sleep_minutes": s.sleep_minutes.unwrap_or(0),
        "dropped_frames": s.dropped_frames,
        "reconnects": s.reconnects,
        "seamless_reconnects": s.seamless_reconnects,
        "buffer": s.buffer_secs,
    })
    .to_string()
}

pub fn discovery_messages(cfg: &HaConfig, favourites: &[String]) -> Vec<(String, String)> {
    let id = &cfg.device_id;
    let base = format!("iptvplayer/{id}");
    let device = json!({
        "identifiers": [format!("iptvplayer_{id}")],
        "name": cfg.device_name,
        "manufacturer": "Fernvio",
        "model": "Android / Fire TV",
        "sw_version": env!("CARGO_PKG_VERSION"),
    });
    let avail = format!("{base}/availability");
    let state = format!("{base}/state");
    let mut out = Vec::new();
    let mut add = |component: &str, obj: &str, name: String, mut extra: serde_json::Value| {
        let o = extra.as_object_mut().expect("Objekt");
        o.insert("name".into(), json!(name));
        o.insert("unique_id".into(), json!(format!("iptvplayer_{id}_{obj}")));

        o.insert("default_entity_id".into(), json!(format!("{component}.iptvplayer_{obj}")));
        o.insert("availability_topic".into(), json!(avail));
        o.insert("device".into(), device.clone());
        out.push((format!("homeassistant/{component}/iptvplayer_{id}/{obj}/config"), extra.to_string()));
    };
    add("sensor", "status", t("Zustand", "State"), json!({"state_topic": state, "value_template": "{{ value_json.status }}", "icon": "mdi:television-play"}));
    add("sensor", "channel", t("Sender","Channel"), json!({"state_topic": state, "value_template": "{{ value_json.channel }}",
        "json_attributes_topic": state, "icon": "mdi:television-classic"}));
    add("sensor", "programme", t("Sendung","Programme"), json!({"state_topic": state, "value_template": "{{ value_json.programme }}", "icon": "mdi:television-guide"}));
    add("sensor", "title", t("Titel","Title"), json!({"state_topic": state, "value_template": "{{ value_json.title }}", "icon": "mdi:movie-open"}));
    add("text", "select_channel", t("Sender wählen", "Select channel"), json!({"command_topic": format!("{base}/set/channel"), "max": MAX_NAME, "icon": "mdi:numeric"}));
    for (obj, name, icon) in [
        ("play_pause", "Play/Pause".to_string(), "mdi:play-pause"),
        ("play", "Play".to_string(), "mdi:play"),
        ("pause", "Pause".to_string(), "mdi:pause"),
        ("stop", "Stop".to_string(), "mdi:stop"),
        ("next", t("Sender weiter", "Next channel"), "mdi:skip-next"),
        ("previous", t("Sender zurück", "Previous channel"), "mdi:skip-previous"),
    ] {
        add("button", obj, name.clone(), json!({"command_topic": format!("{base}/set/{obj}"), "payload_press": "PRESS", "icon": icon}));
    }
    add("number", "volume", t("Lautstärke", "Volume"), json!({"command_topic": format!("{base}/set/volume"), "state_topic": state,
        "value_template": "{{ value_json.volume }}", "min": 0, "max": 100, "step": 1, "unit_of_measurement": "%", "icon": "mdi:volume-high"}));
    add("sensor", "progress", t("Fortschritt", "Progress"), json!({"state_topic": state, "value_template": "{{ value_json.progress }}",
        "unit_of_measurement": "%", "icon": "mdi:progress-clock"}));
    add("image", "logo", t("Senderlogo", "Channel logo"), json!({"url_topic": format!("{base}/logo")}));
    add("binary_sensor", "provider", t("Anbieter-Verbindung", "Provider connection"), json!({"state_topic": state, "value_template": "{{ value_json.provider }}",
        "device_class": "connectivity"}));
    add("sensor", "watch_today", t("Sehdauer heute", "Watch time today"), json!({"state_topic": state, "value_template": "{{ value_json.watch_minutes_today }}",
        "unit_of_measurement": "min", "device_class": "duration", "state_class": "total_increasing", "icon": "mdi:timer-outline"}));
    add("sensor", "favourite", t("Lieblingssender (30 Tage)", "Favourite channel (30 days)"), json!({"state_topic": state, "value_template": "{{ value_json.favourite_channel }}",
        "icon": "mdi:heart"}));
    add("notify", "notify", t("Hinweis im Bild", "On-screen notice"), json!({"command_topic": format!("{base}/set/notify"), "icon": "mdi:message-alert"}));
    add("event", "reminder", t("Erinnerung", "Reminder"), json!({"state_topic": format!("{base}/reminder"), "event_types": ["reminder"], "icon": "mdi:bell-ring"}));
    add("event", "notice_action", t("Hinweis beantwortet", "Notice answered"), json!({"state_topic": format!("{base}/action"), "event_types": ["action"], "icon": "mdi:gesture-tap-button"}));
    add("binary_sensor", "visible", t("App sichtbar", "App visible"), json!({"state_topic": format!("{base}/visible"), "icon": "mdi:television"}));
    add("sensor", "next_programme", t("Nächste Sendung", "Next programme"), json!({"state_topic": state, "value_template": "{{ value_json.next_programme }}", "icon": "mdi:skip-next-circle-outline"}));
    add("sensor", "remaining", t("Restzeit", "Time left"), json!({"state_topic": state, "value_template": "{{ value_json.remaining }}",
        "unit_of_measurement": "min", "device_class": "duration", "icon": "mdi:timer-sand"}));
    add("sensor", "sleep", t("Sleep-Timer", "Sleep timer"), json!({"state_topic": state, "value_template": "{{ value_json.sleep_minutes }}",
        "unit_of_measurement": "min", "device_class": "duration", "icon": "mdi:sleep"}));
    add("sensor", "dropped_frames", t("Verlorene Bilder", "Dropped frames"), json!({"state_topic": state, "value_template": "{{ value_json.dropped_frames }}",
        "state_class": "total_increasing", "entity_category": "diagnostic", "icon": "mdi:filmstrip-off"}));
    add("sensor", "reconnects", t("Neuverbindungen", "Reconnects"), json!({"state_topic": state, "value_template": "{{ value_json.reconnects }}",
        "state_class": "total_increasing", "entity_category": "diagnostic", "icon": "mdi:connection"}));
    add("sensor", "seamless_reconnects", t("Nahtlose Neuverbindungen", "Seamless reconnects"), json!({"state_topic": state, "value_template": "{{ value_json.seamless_reconnects }}",
        "state_class": "total_increasing", "entity_category": "diagnostic", "icon": "mdi:transit-connection-variant"}));
    add("sensor", "buffer", t("Puffer", "Buffer"), json!({"state_topic": state, "value_template": "{{ value_json.buffer }}",
        "unit_of_measurement": "s", "device_class": "duration", "state_class": "measurement", "entity_category": "diagnostic", "icon": "mdi:tray-full"}));
    add("select", "favourite_channel", t("Favorit wählen", "Select favourite"), json!({"command_topic": format!("{base}/set/favourite"), "state_topic": state,
        "value_template": "{{ value_json.favourite }}",
        "options": favourites, "icon": "mdi:star"}));
    if let Some(select) = out.last_mut().filter(|_| favourites.is_empty()) {
        select.1.clear();
    }
    out
}

trait Conn: Read + Write + Send {}
impl<T: Read + Write + Send> Conn for T {}

fn open_conn(cfg: &HaConfig) -> Result<Box<dyn Conn>, CoreError> {
    let addrs = resolve_home(&cfg.host, cfg.port)?;
    let mut last = None;
    let mut tcp = None;
    for a in &addrs {
        match TcpStream::connect_timeout(a, CONNECT_TIMEOUT) {
            Ok(s) => {
                tcp = Some(s);
                break;
            }
            Err(e) => last = Some(e),
        }
    }
    let tcp = tcp.ok_or_else(|| {
        ha_err(match last.map(|e| e.kind()) {
            Some(ErrorKind::ConnectionRefused) => t("Broker lehnt ab (Port prüfen)", "Broker refused (check port)"),
            Some(ErrorKind::TimedOut) => t("Broker antwortet nicht (Zeitüberschreitung)", "Broker not responding (timeout)"),
            _ => t("Keine Verbindung zum Broker", "No connection to broker"),
        })
    })?;
    tcp.set_read_timeout(Some(Duration::from_millis(200))).ok();
    tcp.set_write_timeout(Some(Duration::from_secs(10))).ok();
    tcp.set_nodelay(true).ok();
    match &cfg.tls {
        HaTls::Off => Ok(Box::new(tcp)),
        tls => {
            let conf = tls_config(tls)?;
            let name = rustls::pki_types::ServerName::try_from(cfg.host.clone()).map_err(|_| ha_err(t("Ungültiger Broker-Name für TLS", "Invalid broker name for TLS")))?;
            let mut conn = rustls::ClientConnection::new(Arc::new(conf), name).map_err(|_| ha_err(t("TLS konnte nicht starten", "TLS could not start")))?;

            let mut tcp = tcp;
            tcp.set_read_timeout(Some(Duration::from_secs(10))).ok();
            while conn.is_handshaking() {
                conn.complete_io(&mut tcp).map_err(|e| tls_or_io(&e))?;
            }
            tcp.set_read_timeout(Some(Duration::from_millis(200))).ok();
            Ok(Box::new(rustls::StreamOwned::new(conn, tcp)))
        }
    }
}

fn provider() -> Arc<rustls::crypto::CryptoProvider> {
    Arc::new(rustls::crypto::aws_lc_rs::default_provider())
}

fn tls_config(tls: &HaTls) -> Result<rustls::ClientConfig, CoreError> {
    let builder = rustls::ClientConfig::builder_with_provider(provider())
        .with_safe_default_protocol_versions()
        .map_err(|_| ha_err(t("TLS nicht verfügbar", "TLS unavailable")))?;
    Ok(match tls {
        HaTls::Pinned { sha256_hex } => builder
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(PinnedVerifier { pin: sha256_hex.clone(), provider: provider() }))
            .with_no_client_auth(),
        _ => {
            let roots = rustls::RootCertStore { roots: webpki_roots::TLS_SERVER_ROOTS.to_vec() };
            builder.with_root_certificates(roots).with_no_client_auth()
        }
    })
}

#[derive(Debug)]
struct PinnedVerifier {
    pin: String,
    provider: Arc<rustls::crypto::CryptoProvider>,
}

pub fn cert_fingerprint(der: &[u8]) -> String {
    Sha256::digest(der).iter().map(|b| format!("{b:02x}")).collect()
}

impl rustls::client::danger::ServerCertVerifier for PinnedVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &rustls::pki_types::CertificateDer<'_>,
        _intermediates: &[rustls::pki_types::CertificateDer<'_>],
        _server_name: &rustls::pki_types::ServerName<'_>,
        _ocsp: &[u8],
        _now: rustls::pki_types::UnixTime,
    ) -> Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        if cert_fingerprint(end_entity.as_ref()) == self.pin {
            Ok(rustls::client::danger::ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::General(t("Fingerabdruck passt nicht", "Fingerprint mismatch")))
        }
    }
    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &rustls::pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &self.provider.signature_verification_algorithms)
    }
    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &rustls::pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &self.provider.signature_verification_algorithms)
    }
    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        self.provider.signature_verification_algorithms.supported_schemes()
    }
}

fn fill(conn: &mut dyn Conn, buf: &mut VecDeque<u8>) -> Result<bool, CoreError> {
    let mut tmp = [0u8; 4096];
    match conn.read(&mut tmp) {
        Ok(0) => Err(ha_err(t("Broker hat die Verbindung getrennt", "Broker closed the connection"))),
        Ok(n) => {
            if buf.len() + n > 2 * MAX_PACKET {
                return Err(ha_err(t("Broker schickt zu viele Daten", "Broker sends too much data")));
            }
            buf.extend(&tmp[..n]);
            Ok(true)
        }
        Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut | ErrorKind::Interrupted) => Ok(false),
        Err(e) => Err(tls_or_io(&e)),
    }
}

fn tls_or_io(e: &std::io::Error) -> CoreError {
    let inner = e.get_ref().map(|i| i.to_string()).unwrap_or_default();
    if inner.contains("Fingerabdruck") {
        ha_err(t("TLS: Zertifikat passt nicht zum hinterlegten Fingerabdruck", "TLS: certificate does not match the stored fingerprint"))
    } else if e.get_ref().is_some_and(|i| i.is::<rustls::Error>()) {
        ha_err(t("TLS-Fehler (Zertifikat ungültig oder Broker ohne TLS)", "TLS error (invalid certificate or broker without TLS)"))
    } else {
        ha_err(t("Verbindung zum Broker abgebrochen", "Connection to broker aborted"))
    }
}

fn wait_for(conn: &mut dyn Conn, buf: &mut VecDeque<u8>, timeout: Duration) -> Result<(u8, Vec<u8>), CoreError> {
    let until = Instant::now() + timeout;
    loop {
        if let Some(p) = take_packet(buf)? {
            return Ok(p);
        }
        if Instant::now() > until {
            return Err(ha_err(t("Broker antwortet nicht (kein MQTT?)", "Broker not responding (not MQTT?)")));
        }
        fill(conn, buf)?;
    }
}

fn on_off(on: bool) -> &'static [u8] {
    if on {
        b"ON"
    } else {
        b"OFF"
    }
}

struct RateLimit(VecDeque<Instant>);

impl RateLimit {
    fn allow(&mut self, now: Instant) -> bool {
        while self.0.front().is_some_and(|t| now.duration_since(*t) > RATE_WINDOW) {
            self.0.pop_front();
        }
        if self.0.len() >= RATE_MAX {
            return false;
        }
        self.0.push_back(now);
        true
    }
}

fn run(cfg: HaConfig, listener: Arc<dyn HaListener>, stop: Arc<AtomicBool>, rx: Receiver<Outbound>, last: Arc<Mutex<Retained>>) {
    let mut backoff = Duration::from_secs(2);
    while !stop.load(Ordering::SeqCst) {
        let mut connected = false;
        let r = session(&cfg, &*listener, &stop, &rx, &last, &mut connected);
        if connected {
            backoff = Duration::from_secs(2);
        }
        match r {
            Ok(()) => {
                listener.on_connection(false, t("Getrennt", "Disconnected"));
                break;
            }
            Err(e) => listener.on_connection(false, e.to_string()),
        }
        let until = Instant::now() + backoff;
        while Instant::now() < until && !stop.load(Ordering::SeqCst) {
            std::thread::sleep(Duration::from_millis(100));
        }
        backoff = (backoff * 2).min(Duration::from_secs(60));
    }
}

fn session(
    cfg: &HaConfig,
    listener: &dyn HaListener,
    stop: &AtomicBool,
    rx: &Receiver<Outbound>,
    last: &Mutex<Retained>,
    connected: &mut bool,
) -> Result<(), CoreError> {
    let base = format!("iptvplayer/{}", cfg.device_id);
    let avail = format!("{base}/availability");
    let mut conn = open_conn(cfg)?;
    let w = |c: &mut Box<dyn Conn>, data: &[u8]| c.write_all(data).and_then(|_| c.flush()).map_err(|e| tls_or_io(&e));
    w(&mut conn, &connect_packet(cfg, &avail))?;
    let mut buf = VecDeque::new();
    let (h, body) = wait_for(&mut *conn, &mut buf, Duration::from_secs(10))?;
    if h != 0x20 || body.len() != 2 {
        return Err(ha_err(t("Kein MQTT-Broker an dieser Adresse", "No MQTT broker at this address")));
    }
    match body[1] {
        0 => {}
        4 | 5 => return Err(ha_err(t("Broker: Benutzername/Passwort falsch oder nicht berechtigt", "Broker: wrong username/password or not authorised"))),
        2 => return Err(ha_err(t("Broker lehnt die Geräte-ID ab", "Broker rejects the device ID"))),
        _ => return Err(ha_err(t("Broker lehnt die Verbindung ab", "Broker refuses the connection"))),
    }
    *connected = true;
    let (last_state, logo, visible, favourites) = {
        let r = last.lock().unwrap_or_else(|e| e.into_inner());
        (r.state.clone(), r.logo.clone(), r.visible, r.favourites.clone())
    };
    for (topic, payload) in discovery_messages(cfg, &favourites) {
        w(&mut conn, &publish_packet(&topic, payload.as_bytes(), true))?;
    }
    w(&mut conn, &subscribe_packet(&format!("{base}/set/+")))?;
    w(&mut conn, &publish_packet(&avail, b"online", true))?;
    w(&mut conn, &publish_packet(&format!("{base}/visible"), on_off(visible), true))?;
    if let Some(s) = last_state {
        w(&mut conn, &publish_packet(&format!("{base}/state"), s.as_bytes(), true))?;
    }
    if let Some(l) = logo {
        w(&mut conn, &publish_packet(&format!("{base}/logo"), l.as_bytes(), true))?;
    }
    listener.on_connection(true, format!("{} {}", t("Verbunden mit", "Connected to"), cfg.host));

    let mut rate = RateLimit(VecDeque::new());
    let mut last_rx = Instant::now();
    let mut last_ping = Instant::now();
    loop {
        if stop.load(Ordering::SeqCst) {
            let _ = w(&mut conn, &publish_packet(&avail, b"offline", true));
            let _ = w(&mut conn, &[0xE0, 0x00]);
            return Ok(());
        }
        while let Ok(m) = rx.try_recv() {
            let (topic, payload, retain) = match m {
                Outbound::State(s) => (format!("{base}/state"), s, true),
                Outbound::Logo(l) => (format!("{base}/logo"), l, true),
                Outbound::Event(e) => (format!("{base}/reminder"), e, false),
                Outbound::Action(e) => (format!("{base}/action"), e, false),
                Outbound::Visible(v) => {
                    w(&mut conn, &publish_packet(&format!("{base}/visible"), on_off(v), true))?;
                    continue;
                }
                Outbound::Favourites(f) => match discovery_messages(cfg, &f).pop() {
                    Some((topic, payload)) => (topic, payload, true),
                    None => continue,
                },
            };
            w(&mut conn, &publish_packet(&topic, payload.as_bytes(), retain))?;
        }
        if fill(&mut *conn, &mut buf)? {
            last_rx = Instant::now();
        }
        while let Some((h, body)) = take_packet(&mut buf)? {
            match h >> 4 {
                3 => {
                    let Some((topic, payload, id)) = parse_publish(h, &body) else { continue };
                    if let Some(id) = id {
                        w(&mut conn, &packet(0x40, &id.to_be_bytes()))?;
                    }
                    let retained = h & 1 == 1;
                    if let Some(cmd) = parse_command(&base, &topic, &payload).filter(|_| !retained) {
                        if rate.allow(Instant::now()) {
                            listener.on_command(cmd);
                        }
                    }
                }
                9 if body.get(2) == Some(&0x80) => {
                    return Err(ha_err(t("Broker verweigert das Abo (Berechtigungen/ACL prüfen)", "Broker denies the subscription (check permissions/ACL)")));
                }
                _ => {}
            }
        }
        if last_ping.elapsed() >= PING_EVERY {
            w(&mut conn, &[0xC0, 0x00])?;
            last_ping = Instant::now();
        }
        if last_rx.elapsed() >= DEAD_AFTER {
            return Err(ha_err(t("Broker antwortet nicht mehr", "Broker no longer responding")));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::atomic::AtomicU16;

    pub(super) static LOOPBACK_PORT: AtomicU16 = AtomicU16::new(0);
    static BROKER_LOCK: Mutex<()> = Mutex::new(());

    #[derive(Default)]
    struct Rec {
        cmds: Mutex<Vec<HaCommand>>,
        conns: Mutex<Vec<(bool, String)>>,
    }
    impl HaListener for Rec {
        fn on_command(&self, c: HaCommand) {
            self.cmds.lock().unwrap().push(c);
        }
        fn on_connection(&self, ok: bool, m: String) {
            self.conns.lock().unwrap().push((ok, m));
        }
    }

    fn read_packet(s: &mut dyn Read, buf: &mut VecDeque<u8>) -> (u8, Vec<u8>) {
        let mut tmp = [0u8; 4096];
        loop {
            if let Some(p) = take_packet(buf).unwrap() {
                return p;
            }
            let n = s.read(&mut tmp).expect("Broker liest");
            assert!(n > 0, "Client hat getrennt");
            buf.extend(&tmp[..n]);
        }
    }

    fn wait_until(what: &str, f: impl Fn() -> bool) {
        let until = Instant::now() + Duration::from_secs(10);
        while !f() {
            assert!(Instant::now() < until, "Zeitüberschreitung: {what}");
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    fn with_broker(tls: HaTls, broker: impl FnOnce(&mut dyn ReadWrite, Vec<u8>) + Send + 'static, srv_tls: Option<Arc<rustls::ServerConfig>>) -> (Arc<Rec>, Arc<HaClient>) {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        LOOPBACK_PORT.store(port, Ordering::SeqCst);
        std::thread::spawn(move || {
            let (tcp, _) = l.accept().unwrap();
            tcp.set_read_timeout(Some(Duration::from_secs(10))).ok();
            let mut s: Box<dyn ReadWrite> = match srv_tls {
                Some(c) => Box::new(rustls::StreamOwned::new(rustls::ServerConnection::new(c).unwrap(), tcp)),
                None => Box::new(tcp),
            };
            let mut buf = VecDeque::new();
            let (h, connect) = read_packet(&mut *s, &mut buf);
            assert_eq!(h, 0x10);
            broker(&mut *s, connect);
        });
        let rec = Arc::new(Rec::default());
        let c = HaClient::new(HaConfig { host: "127.0.0.1".into(), port, tls, ..cfg() }, rec.clone()).unwrap();
        c.start();
        (rec, c)
    }

    trait ReadWrite: Read + Write + Send {}
    impl<T: Read + Write + Send> ReadWrite for T {}

    #[test]
    fn broker_session_commands_and_rate_limit() {
        let _g = BROKER_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let (seen_tx, seen_rx) = std::sync::mpsc::channel::<(String, Vec<u8>, bool)>();
        let (rec, client) = with_broker(
            HaTls::Off,
            move |s, connect| {
                assert!(connect.windows(6).any(|w| w == b"geheim"), "Login im CONNECT");
                s.write_all(&[0x20, 2, 0, 0]).unwrap();
                let mut buf = VecDeque::new();
                loop {
                    let (h, body) = read_packet(s, &mut buf);
                    match h >> 4 {
                        3 => {
                            let (t, p, _) = parse_publish(h, &body).unwrap();
                            let done = t.ends_with("/state");
                            seen_tx.send((t, p, h & 1 == 1)).ok();
                            if done {
                                return;
                            }
                        }
                        8 => {
                            s.write_all(&[0x90, 3, 0, 1, 0]).unwrap();
                            let base = "iptvplayer/a1b2c3d4e5f6/set";
                            let mut out = Vec::new();
                            out.extend(publish_packet(&format!("{base}/channel"), b"7", false));
                            out.extend(publish_packet(&format!("{base}/play_pause"), b"PRESS", false));
                            out.extend(publish_packet(&format!("{base}/reboot"), b"PRESS", false));
                            out.extend(publish_packet(&format!("{base}/stop"), b"PRESS", true));
                            out.extend(publish_packet("iptvplayer/fremd/set/stop", b"PRESS", false));
                            for _ in 0..12 {
                                out.extend(publish_packet(&format!("{base}/next"), b"PRESS", false));
                            }
                            s.write_all(&out).unwrap();
                        }
                        _ => {}
                    }
                }
            },
            None,
        );
        wait_until("Befehle", || rec.cmds.lock().unwrap().len() >= RATE_MAX);
        client.publish_state(HaState { status: "playing".into(), channel: Some("Das Erste".into()), volume: 30, ..Default::default() });
        let mut msgs = Vec::new();
        while let Ok(m) = seen_rx.recv_timeout(Duration::from_secs(10)) {
            let end = m.0.ends_with("/state");
            msgs.push(m);
            if end {
                break;
            }
        }
        client.stop();
        let cmds = rec.cmds.lock().unwrap().clone();
        assert_eq!(cmds.len(), RATE_MAX, "Rate-Limit");
        assert_eq!(cmds[0], HaCommand::ChannelNumber { number: 7 });
        assert_eq!(cmds[1], HaCommand::PlayPause);
        assert!(cmds[2..].iter().all(|c| *c == HaCommand::NextChannel), "{cmds:?}");
        assert_eq!(msgs.iter().filter(|m| m.0.starts_with("homeassistant/") && m.2).count(), 29, "Discovery retained");
        assert!(msgs.iter().any(|m| m.0.ends_with("/availability") && m.1 == b"online" && m.2));
        let state = &msgs.last().unwrap().1;
        assert!(std::str::from_utf8(state).unwrap().contains("\"status\":\"playing\""));
        assert!(rec.conns.lock().unwrap().iter().any(|(ok, m)| *ok && !m.contains("geheim")));
    }

    #[test]
    fn broker_rejects_login_and_oversized_packets() {
        let _g = BROKER_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let (rec, client) = with_broker(HaTls::Off, |s, _| s.write_all(&[0x20, 2, 0, 5]).unwrap(), None);
        wait_until("Login-Fehler", || !rec.conns.lock().unwrap().is_empty());
        client.stop();
        let (ok, m) = rec.conns.lock().unwrap()[0].clone();
        assert!(!ok && m.contains("Passwort falsch"), "{m}");
        assert!(!m.contains("geheim"));

        let (rec, client) = with_broker(
            HaTls::Off,
            |s, _| {
                s.write_all(&[0x20, 2, 0, 0]).unwrap();

                s.write_all(&[0x30, 0xa0, 0x8d, 0x06]).unwrap();
                std::thread::sleep(Duration::from_secs(2));
            },
            None,
        );
        wait_until("Paket-Grenze", || rec.conns.lock().unwrap().iter().any(|(ok, _)| !ok));
        client.stop();
        let errs: Vec<String> = rec.conns.lock().unwrap().iter().filter(|c| !c.0).map(|c| c.1.clone()).collect();
        assert!(errs[0].contains("zu großes Paket"), "{errs:?}");
        assert!(rec.cmds.lock().unwrap().is_empty());
    }

    #[test]
    fn tls_pinning() {
        let _g = BROKER_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let ck = rcgen::generate_simple_self_signed(vec!["127.0.0.1".into()]).unwrap();
        let der = ck.cert.der().clone();
        let pin = cert_fingerprint(der.as_ref());
        let key = rustls::pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let srv = Arc::new(
            rustls::ServerConfig::builder_with_provider(provider())
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(vec![der], key)
                .unwrap(),
        );

        let (rec, client) = with_broker(HaTls::Pinned { sha256_hex: pin.clone() }, |s, _| {
            s.write_all(&[0x20, 2, 0, 0]).unwrap();
            s.flush().unwrap();
            std::thread::sleep(Duration::from_secs(1));
        }, Some(srv.clone()));
        wait_until("TLS verbunden", || rec.conns.lock().unwrap().iter().any(|c| c.0));
        client.stop();

        let wrong = "0".repeat(64);
        let (rec, client) = with_broker(HaTls::Pinned { sha256_hex: wrong }, |_, _| panic!("CONNECT trotz falschem Zertifikat"), Some(srv.clone()));
        wait_until("TLS abgelehnt", || !rec.conns.lock().unwrap().is_empty());
        client.stop();
        let (ok, m) = rec.conns.lock().unwrap()[0].clone();
        assert!(!ok && m.contains("Fingerabdruck"), "{m}");

        let (rec, client) = with_broker(HaTls::System, |_, _| panic!("CONNECT trotz ungültigem Zertifikat"), Some(srv));
        wait_until("TLS System abgelehnt", || !rec.conns.lock().unwrap().is_empty());
        client.stop();
        assert!(!rec.conns.lock().unwrap()[0].0);
    }

    fn cfg() -> HaConfig {
        HaConfig {
            host: "192.168.1.10".into(),
            port: 1883,
            username: Some("iptv".into()),
            password: Some("geheim".into()),
            tls: HaTls::Off,
            device_name: "Fire TV\u{0} Wohnzimmer".into(),
            device_id: "a1b2c3d4e5f6".into(),
        }
    }

    #[test]
    fn logo_is_only_sent_when_present_and_changed() {
        struct Quiet;
        impl HaListener for Quiet {
            fn on_command(&self, _: HaCommand) {}
            fn on_connection(&self, _: bool, _: String) {}
        }
        let c = HaClient::new(cfg(), Arc::new(Quiet)).unwrap();
        for logo in [None, Some("http://u:p@l.example/a.png?t=1"), Some("http://l.example/a.png"), None, Some("javascript:x"), Some("http://l.example/b.png")] {
            c.publish_state(HaState { logo: logo.map(String::from), ..Default::default() });
        }
        let rx = c.rx.lock().unwrap().take().unwrap();
        let logos: Vec<String> = rx.try_iter().filter_map(|m| if let Outbound::Logo(l) = m { Some(l) } else { None }).collect();
        assert_eq!(logos, ["http://l.example/a.png", "http://l.example/b.png"]);
        assert_eq!(c.retained().logo.as_deref(), Some("http://l.example/b.png"));
    }

    #[test]
    fn config_checks() {
        let c = check_config(cfg()).unwrap();
        assert_eq!(c.device_name, "Fire TV Wohnzimmer");
        for host in ["", "a b", "http://x", "x/../y", &"a".repeat(300)] {
            assert!(check_config(HaConfig { host: host.into(), ..cfg() }).is_err(), "{host}");
        }
        assert!(check_config(HaConfig { device_id: "../x".into(), ..cfg() }).is_err());
        assert!(check_config(HaConfig { device_id: "ABCDEF".into(), ..cfg() }).is_err());
        assert!(check_config(HaConfig { port: 0, ..cfg() }).is_err());
        assert!(check_config(HaConfig { tls: HaTls::Pinned { sha256_hex: "zz".into() }, ..cfg() }).is_err());
        let pin = "AB:".repeat(31) + "AB";
        let c = check_config(HaConfig { tls: HaTls::Pinned { sha256_hex: pin }, ..cfg() }).unwrap();
        assert_eq!(c.tls, HaTls::Pinned { sha256_hex: "ab".repeat(32) });
        assert_eq!(check_config(HaConfig { host: "[fd00::1]".into(), ..cfg() }).unwrap().host, "fd00::1");
    }

    #[test]
    fn only_home_network() {
        for ip in ["192.168.1.2", "10.0.0.1", "172.16.5.5", "169.254.1.1", "fd12::1", "fe80::1", "::ffff:192.168.1.1"] {
            assert!(is_home_network(ip.parse().unwrap()), "{ip}");
        }
        for ip in ["8.8.8.8", "127.0.0.1", "::1", "100.64.0.1", "2001:db8::1", "0.0.0.0", "::ffff:8.8.8.8", "172.32.0.1"] {
            assert!(!is_home_network(ip.parse().unwrap()), "{ip}");
        }
        assert!(resolve_home("8.8.8.8", 1883).is_err());
        assert!(resolve_home("127.0.0.1", 1883).is_err());
        assert!(resolve_home("192.168.1.10", 1883).is_ok());
    }

    #[test]
    fn packets_roundtrip_and_limits() {
        let p = publish_packet("a/b", &vec![b'x'; 300], true);
        let mut q: VecDeque<u8> = p.iter().copied().collect();
        let (h, body) = take_packet(&mut q).unwrap().unwrap();
        assert_eq!(h, 0x31);
        let (t, payload, id) = parse_publish(h, &body).unwrap();
        assert_eq!((t.as_str(), payload.len(), id), ("a/b", 300, None));

        let mut q: VecDeque<u8> = p[..10].iter().copied().collect();
        assert_eq!(take_packet(&mut q).unwrap(), None);

        let mut q: VecDeque<u8> = [0x30, 0xff, 0xff, 0xff, 0x7f].into_iter().collect();
        assert!(take_packet(&mut q).is_err());
        let mut q: VecDeque<u8> = [0x30, 0x80, 0x80, 0x80, 0x80, 0x01].into_iter().collect();
        assert!(take_packet(&mut q).is_err());

        assert_eq!(parse_publish(0x30, &[0xff, 0xff, b'a']), None);
        assert_eq!(parse_publish(0x32, &[0, 1, b'a']), None, "QoS 1 ohne Paket-ID");

        let c = connect_packet(&check_config(cfg()).unwrap(), "iptvplayer/x/availability");
        assert_eq!(c[0], 0x10);
        assert!(c.windows(7).any(|w| w == b"offline"));
    }

    #[test]
    fn parser_survives_garbage() {
        let mut x: u64 = 0x2545_f491_4f6c_dd1d;
        let mut next = || {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            x
        };
        let base = "iptvplayer/a1b2c3d4e5f6";
        for _ in 0..20_000 {
            let len = (next() % 64) as usize;
            let bytes: Vec<u8> = (0..len).map(|_| next() as u8).collect();
            let mut q: VecDeque<u8> = bytes.iter().copied().collect();
            while let Ok(Some((h, body))) = take_packet(&mut q) {
                if let Some((t, p, _)) = parse_publish(h, &body) {
                    let _ = parse_command(base, &t, &p);
                }
            }
            let _ = parse_publish(bytes.first().copied().unwrap_or(0x30), &bytes);
            for t in ["channel", "volume", "stop"] {
                let _ = parse_command(base, &format!("{base}/set/{t}"), &bytes);
            }
        }
        assert!(format!("{:?}", cfg()).contains("***") && !format!("{:?}", cfg()).contains("geheim"), "Passwort in Debug-Ausgabe");
    }

    #[test]
    fn commands_are_validated() {
        let b = "iptvplayer/a1b2c3d4e5f6";
        let t = |n: &str| format!("{b}/set/{n}");
        assert_eq!(parse_command(b, &t("channel"), b"12"), Some(HaCommand::ChannelNumber { number: 12 }));
        assert_eq!(parse_command(b, &t("channel"), b" ARD\x00 HD "), Some(HaCommand::ChannelName { name: "ARD HD".into() }));
        assert_eq!(parse_command(b, &t("channel"), b"0"), None);
        assert_eq!(parse_command(b, &t("channel"), b""), None);
        assert_eq!(parse_command(b, &t("channel"), &[0xff, 0xfe]), None);
        assert_eq!(parse_command(b, &t("channel"), &[b'a'; 300]), None);
        assert_eq!(parse_command(b, &t("volume"), b"42.4"), Some(HaCommand::Volume { percent: 42 }));
        for v in ["-1", "101", "NaN", "inf", "x"] {
            assert_eq!(parse_command(b, &t("volume"), v.as_bytes()), None, "{v}");
        }
        assert_eq!(parse_command(b, &t("play_pause"), b"PRESS"), Some(HaCommand::PlayPause));
        assert_eq!(parse_command(b, &t("play_pause"), b"rm -rf"), None);
        assert_eq!(parse_command(b, &t("reboot"), b"PRESS"), None);
        assert_eq!(parse_command(b, "iptvplayer/other/set/stop", b"PRESS"), None, "fremdes Gerät");
        assert_eq!(parse_command(b, &format!("{b}/set/stop/x"), b"PRESS"), None);
        let mut r = RateLimit(VecDeque::new());
        let now = Instant::now();
        assert_eq!((0..20).filter(|_| r.allow(now)).count(), RATE_MAX);
        assert!(r.allow(now + RATE_WINDOW + Duration::from_millis(1)));
    }

    #[test]
    fn discovery_is_complete_and_escaped() {
        let c = check_config(HaConfig { device_name: "TV \"quote\" <x>".into(), ..cfg() }).unwrap();
        let msgs = discovery_messages(&c, &["ARD".into(), "Pro \"7\"".into()]);
        assert_eq!(msgs.len(), 29);
        assert!(msgs[28].1.contains(r#""options":["ARD","Pro \"7\""]"#), "{}", msgs[28].1);
        assert!(discovery_messages(&c, &[])[28].1.is_empty(), "ohne Favoriten keine Auswahl");
        for (topic, json) in &msgs {
            assert!(topic.starts_with("homeassistant/") && topic.ends_with("/config"), "{topic}");
            let v: serde_json::Value = serde_json::from_str(json).unwrap();
            assert_eq!(v["device"]["name"], "TV \"quote\" <x>");
            assert_eq!(v["availability_topic"], "iptvplayer/a1b2c3d4e5f6/availability");
        }
        let s = state_json(&HaState { status: "evil".into(), channel: Some("ARD\u{0}".into()), volume: 250, ..Default::default() }, &[]);
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!((v["status"].as_str(), v["channel"].as_str(), v["volume"].as_u64()), (Some("idle"), Some("ARD"), Some(100)));
        assert!(v["provider"].is_null() && v["progress"].is_null() && v["logo"].is_null());
        assert!(v["watch_minutes_today"].is_null() && v["dropped_frames"].is_null() && v["reconnects"].is_null() && v["buffer"].is_null());
        let s = state_json(&HaState {
            logo: Some("http://u:p@logo.example/a.png?token=geheim#x".into()),
            position_secs: Some(5000),
            duration_secs: Some(3600),
            provider_ok: Some(false),
            next_programme: Some("Tagesschau".into()),
            next_start: Some(7),
            channel: Some("ARD".into()),
            programme: Some("Tatort".into()),
            dropped_frames: Some(3),
            reconnects: Some(0),
            buffer_secs: Some(12),
            ..Default::default()
        }, &["ARD".into()]);
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!((v["dropped_frames"].as_u64(), v["reconnects"].as_u64(), v["buffer"].as_u64()), (Some(3), Some(0), Some(12)));
        assert_eq!((v["favourite"].as_str(), v["media_title"].as_str(), v["next_start"].as_i64(), v["remaining"].as_u64()), (Some("ARD"), Some("Tatort"), Some(7), Some(0)));
        assert_eq!(v["logo"], "http://logo.example/a.png", "ohne Zugangsdaten/Token");
        assert_eq!((v["position"].as_u64(), v["progress"].as_u64(), v["provider"].as_str()), (Some(3600), Some(100), Some("OFF")));
        for bad in ["javascript:alert(1)", "file:///x.png", "data:image/png;base64,AA"] {
            let s = state_json(&HaState { logo: Some(bad.into()), ..Default::default() }, &[]);
            assert!(serde_json::from_str::<serde_json::Value>(&s).unwrap()["logo"].is_null(), "{bad}");
        }
    }

    fn want(key: &str) -> HaNoticeSpec {
        HaNoticeSpec { key: key.into(), ..Default::default() }
    }

    #[test]
    fn notify_payloads() {
        let b = "iptvplayer/a1b2c3d4e5f6";
        let t = format!("{b}/set/notify");
        assert_eq!(
            parse_command(b, &t, "Waschmaschine fertig".as_bytes()),
            Some(HaCommand::Notify {
                notice: HaNoticeSpec {
                    title: None,
                    label: None,
                    message: "Waschmaschine fertig".into(),
                    image_url: None,
                    icon: HaNoticeIcon::Bell,
                    countdown_secs: None,
                    seconds: 10,
                    ..want("\u{1}Waschmaschine fertig")
                },
            })
        );
        let j = br#"{"title":"T\u00fcr","message":"Es klingelt\u0007","image":"http://192.168.1.5:8123/api/camera_proxy/camera.tuer?token=x","seconds":999}"#;
        assert_eq!(
            parse_command(b, &t, j),
            Some(HaCommand::Notify {
                notice: HaNoticeSpec {
                    title: Some("Tür".into()),
                    label: None,
                    message: "Es klingelt".into(),
                    image_url: Some("http://192.168.1.5:8123/api/camera_proxy/camera.tuer?token=x".into()),
                    icon: HaNoticeIcon::Bell,
                    countdown_secs: None,
                    seconds: 120,
                    ..want("\u{1}Tür\u{1}\u{1}false")
                },
            })
        );

        assert_eq!(
            parse_command(b, &t, br#"{"message":"x","image":"file:///etc/passwd","seconds":-5}"#),
            Some(HaCommand::Notify {
                notice: HaNoticeSpec {
                    title: None,
                    label: None,
                    message: "x".into(),
                    image_url: None,
                    icon: HaNoticeIcon::Bell,
                    countdown_secs: None,
                    seconds: 3,
                    ..want("\u{1}x")
                },
            })
        );
        assert_eq!(parse_command(b, &t, b""), None);
        assert_eq!(parse_command(b, &t, br#"{"message":""}"#), None);
        assert_eq!(parse_command(b, &t, &[b'a'; MAX_NOTIFY_PAYLOAD + 1]), None);
        let long = "a".repeat(2000);
        match parse_command(b, &t, long.as_bytes()) {
            Some(HaCommand::Notify { notice }) => assert_eq!(notice.message.chars().count(), MAX_NOTIFY_TEXT),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn notify_countdown_payloads() {
        let b = "iptvplayer/a1b2c3d4e5f6";
        let t = format!("{b}/set/notify");
        let parse = |j: &str| parse_command(b, &t, j.as_bytes());
        assert_eq!(
            parse(r#"{"title":"Alexa-Timer","label":"K\u00fcche\u202e","message":"l\u00e4uft gleich ab","icon":"kitchen","countdown":30,"seconds":30}"#),
            Some(HaCommand::Notify {
                notice: HaNoticeSpec {
                    title: Some("Alexa-Timer".into()),
                    label: Some("Küche".into()),
                    message: "läuft gleich ab".into(),
                    image_url: None,
                    icon: HaNoticeIcon::Kitchen,
                    countdown_secs: Some(30),
                    seconds: 30,
                    ..want("\u{1}Alexa-Timer\u{1}Küche\u{1}true")
                },
            })
        );
        for (raw, want) in [
            ("120", Some(120)), ("1e300", Some(86_400)), ("0", None), ("-5", None), ("0.4", None),
            ("\"30\"", None), ("null", None), ("[30]", None), ("99999999999999999999", Some(86_400)),
        ] {
            match parse(&format!(r#"{{"message":"x","countdown":{raw}}}"#)) {
                Some(HaCommand::Notify { notice }) => assert_eq!(notice.countdown_secs, want, "{raw}"),
                other => panic!("{raw}: {other:?}"),
            }
        }
        for raw in [r#""../../etc/passwd""#, r#""KITCHEN""#, "7", "null", r#"{"a":1}"#] {
            match parse(&format!(r#"{{"message":"x","icon":{raw}}}"#)) {
                Some(HaCommand::Notify { notice }) => assert_eq!(notice.icon, HaNoticeIcon::Bell, "{raw}"),
                other => panic!("{raw}: {other:?}"),
            }
        }
        let long = format!(r#"{{"message":"x","label":"{}"}}"#, "a".repeat(1500));
        match parse(&long) {
            Some(HaCommand::Notify { notice }) => assert_eq!(notice.label.unwrap().chars().count(), MAX_NAME),
            other => panic!("{other:?}"),
        }
        assert_eq!(parse(r#"{"dismiss":true}"#), Some(HaCommand::Dismiss { key: None }));
        for raw in [r#"{"dismiss":false}"#, r#"{"dismiss":"true"}"#, r#"{"dismiss":1}"#, r#"{"countdown":30}"#, r#"{"label":"x"}"#] {
            assert_eq!(parse(raw), None, "{raw}");
        }
        let deep = "[".repeat(1900);
        assert!(matches!(parse(&deep), Some(HaCommand::Notify { notice }) if notice.countdown_secs.is_none()));
    }

    #[test]
    fn notify_gauge_action_and_id() {
        let b = "iptvplayer/a1b2c3d4e5f6";
        let t = format!("{b}/set/notify");
        let parse = |j: &str| match parse_command(b, &t, j.as_bytes()) {
            Some(HaCommand::Notify { notice }) => notice,
            other => panic!("{j}: {other:?}"),
        };
        let n = parse(r#"{"id":"heizung","title":"Wohnzimmer","value":21.5,"min":5,"max":30,"unit":"\u00b0C\u202e","current":20.3,"icon":"heating"}"#);
        assert_eq!((n.key.as_str(), n.icon), ("heizung", HaNoticeIcon::Heating));
        assert_eq!(n.gauge, Some(HaGauge { value: 21.5, min: 5.0, max: 30.0, unit: "°C".into(), current: Some(20.3) }));
        let g = parse(r#"{"value":1,"min":9,"max":9}"#).gauge.unwrap();
        assert_eq!((g.min, g.max), (0.0, 100.0));
        for bad in ["1e300", "null", "\"5\"", "[1]"] {
            assert_eq!(parse(&format!(r#"{{"message":"x","value":{bad}}}"#)).gauge, None, "{bad}");
        }
        let n = parse(r#"{"title":"T","intro":"http://192.168.1.5/a.gif","intro_frames":99,"intro_ms":1}"#);
        assert_eq!(n.intro, Some(HaIntro { url: "http://192.168.1.5/a.gif".into(), frames: 12, frame_ms: 100 }));
        assert_eq!(parse(r#"{"title":"T","intro":"file:///etc/passwd"}"#).intro, None);
        let n = parse(r#"{"title":"T","action":{"id":"licht","label":"Licht an"},"warning":true}"#);
        assert_eq!(n.action, Some(HaAction { id: "licht".into(), label: "Licht an".into() }));
        assert!(n.warning && n.important);
        for bad in [r#""licht""#, r#"{"id":"x"}"#, r#"{"id":"","label":"x"}"#, "7", "null"] {
            assert_eq!(parse(&format!(r#"{{"message":"x","action":{bad}}}"#)).action, None, "{bad}");
        }
        assert_eq!(parse(r#"{"title":"T","message":"a"}"#).key, parse(r#"{"title":"T","message":"b"}"#).key);
        assert_ne!(parse(r#"{"message":"a"}"#).key, parse(r#"{"message":"b"}"#).key);
        assert_eq!(parse(r#"{"message":"a","refresh":5}"#).refresh_secs, None, "nur mit Bild");
        assert_eq!(parse(r#"{"image":"http://192.168.1.5/a.png","refresh":0.1}"#).refresh_secs, Some(2));
        assert_eq!(parse_command(b, &t, br#"{"dismiss":true,"id":"heizung"}"#), Some(HaCommand::Dismiss { key: Some("heizung".into()) }));
        assert_eq!(parse_command(b, &format!("{b}/set/play"), b"PRESS"), Some(HaCommand::Play));
        assert_eq!(parse_command(b, &format!("{b}/set/pause"), b"PRESS"), Some(HaCommand::Pause));
        assert_eq!(parse_command(b, &format!("{b}/set/favourite"), b"3sat"), Some(HaCommand::Favourite { name: "3sat".into() }));
        assert_eq!(parse_command(b, &format!("{b}/set/favourite"), b" "), None);
    }
}
