//! Home-Assistant-Anbindung über MQTT (Phase 6).
//!
//! Die App ist nur **Client**: Sie verbindet sich ausgehend mit dem MQTT-Broker
//! (z. B. dem Mosquitto-Add-on von Home Assistant). Es wird kein Port geöffnet.
//! Über MQTT Discovery legt Home Assistant Sensoren (Sender, Sendung, Zustand),
//! Knöpfe (Play/Pause, Stop, Sender ±), ein Textfeld (Sender wählen), einen
//! Lautstärkeregler und ein Ereignis (Erinnerung) automatisch an.
//!
//! Absicherung:
//! - nur Broker im Heimnetz (private/link-lokale Adressen, alle DNS-Antworten geprüft,
//!   verbunden wird mit der geprüften Adresse – kein DNS-Rebinding),
//! - Benutzer/Passwort des Brokers, optional TLS (öffentliche CA oder fest
//!   hinterlegter SHA-256-Fingerabdruck für selbst signierte Zertifikate),
//! - eigener, kleiner MQTT-3.1.1-Client: nur QoS 0, eingehende Pakete max. 64 KiB,
//!   nur bekannte Befehls-Topics, Werte geprüft, Befehle begrenzt (10 pro 5 s).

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

/// Größtes eingehendes MQTT-Paket (Befehle sind wenige Bytes).
pub const MAX_PACKET: usize = 64 * 1024;
const KEEP_ALIVE_SECS: u16 = 30;
const PING_EVERY: Duration = Duration::from_secs(20);
const DEAD_AFTER: Duration = Duration::from_secs(65);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const RATE_WINDOW: Duration = Duration::from_secs(5);
const RATE_MAX: usize = 10;
const MAX_NAME: usize = 100;

/// TLS zum Broker.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum HaTls {
    /// Unverschlüsselt (Port 1883) – nur im eigenen Heimnetz sinnvoll.
    Off,
    /// TLS mit öffentlich gültigem Zertifikat (z. B. Let's Encrypt).
    System,
    /// TLS mit fest hinterlegtem SHA-256-Fingerabdruck des Server-Zertifikats
    /// (für selbst signierte Zertifikate des Mosquitto-Add-ons).
    Pinned { sha256_hex: String },
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct HaConfig {
    /// IP-Adresse oder Name des Brokers im Heimnetz (z. B. 192.168.1.10 oder homeassistant.local).
    pub host: String,
    pub port: u16,
    pub username: Option<String>,
    pub password: Option<String>,
    pub tls: HaTls,
    /// Anzeigename des Geräts in Home Assistant (z. B. „Fire TV Wohnzimmer“).
    pub device_name: String,
    /// Feste Geräte-ID (6–32 Zeichen a–z, 0–9), bleibt über Neustarts gleich.
    pub device_id: String,
}

/// Debug-Ausgabe ohne Passwort (falls die Einstellungen je geloggt werden).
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

/// Befehl aus Home Assistant (bereits geprüft).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum HaCommand {
    ChannelNumber { number: u32 },
    ChannelName { name: String },
    PlayPause,
    Stop,
    NextChannel,
    PreviousChannel,
    Volume { percent: u8 },
    /// Hinweis im Bild (z. B. „Waschmaschine fertig“), optional mit Bild aus dem Heimnetz.
    Notify { title: Option<String>, message: String, image_url: Option<String>, seconds: u32 },
}

/// Zustand der App für die Sensoren.
#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct HaState {
    /// „idle“, „playing“, „paused“, „buffering“ oder „error“.
    pub status: String,
    pub channel: Option<String>,
    pub channel_number: Option<u32>,
    pub programme: Option<String>,
    /// Film-/Folgentitel bei VOD und Catch-up.
    pub title: Option<String>,
    pub volume: u8,
    /// Senderlogo (nur http(s); Zugangsdaten und Query werden nicht weitergegeben).
    pub logo: Option<String>,
    /// Fortschritt in Sekunden: Film/Folge oder laufende Sendung.
    pub position_secs: Option<u32>,
    pub duration_secs: Option<u32>,
    /// Verbindung zum Anbieter: zuletzt ok / Fehler, `None` = unbekannt.
    pub provider_ok: Option<bool>,
    pub watch_minutes_today: u32,
    pub favourite_channel: Option<String>,
}

/// Rückmeldungen an die App (in Kotlin implementiert). Wird aus dem MQTT-Thread aufgerufen.
#[uniffi::export(with_foreign)]
pub trait HaListener: Send + Sync {
    fn on_command(&self, command: HaCommand);
    fn on_connection(&self, connected: bool, message: String);
}

enum Outbound {
    State(String),
    Event(String),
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
    last_state: Arc<Mutex<Option<String>>>,
}

#[uniffi::export]
impl HaClient {
    /// Prüft die Einstellungen (ohne zu verbinden).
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
            last_state: Arc::new(Mutex::new(None)),
        }))
    }

    /// Startet die Verbindung im Hintergrund (verbindet bei Abbruch selbst neu).
    pub fn start(&self) {
        if self.running.swap(true, Ordering::SeqCst) {
            return;
        }
        let Some(rx) = self.rx.lock().unwrap_or_else(|e| e.into_inner()).take() else { return };
        let (cfg, listener, stop, last) = (self.cfg.clone(), self.listener.clone(), self.stop.clone(), self.last_state.clone());
        let handle = std::thread::Builder::new()
            .name("ha-mqtt".into())
            .spawn(move || run(cfg, listener, stop, rx, last))
            .ok();
        *self.thread.lock().unwrap_or_else(|e| e.into_inner()) = handle;
    }

    /// Trennt (meldet „offline“) und wartet, bis der Hintergrund-Thread beendet ist –
    /// sonst könnte das „offline“ der alten Verbindung nach dem „online“ einer neuen
    /// ankommen. Nicht im Main-Thread aufrufen (kann einige Sekunden dauern).
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(h) = self.thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = h.join();
        }
    }

    /// Aktuellen Zustand senden (der letzte wird nach einem Neuverbinden wiederholt).
    pub fn publish_state(&self, state: HaState) {
        let s = state_json(&state);
        *self.last_state.lock().unwrap_or_else(|e| e.into_inner()) = Some(s.clone());
        self.send(Outbound::State(s));
    }

    /// Erinnerung an eine gemerkte Sendung als Ereignis an Home Assistant.
    pub fn publish_reminder(&self, title: String, channel: String, start_unix: i64) {
        let ev = json!({
            "event_type": "reminder",
            "title": clean_text(&title, MAX_NAME),
            "channel": clean_text(&channel, MAX_NAME),
            "start": start_unix,
        });
        self.send(Outbound::Event(ev.to_string()));
    }
}

impl HaClient {
    fn send(&self, m: Outbound) {
        // Voll (Broker nicht erreichbar): verwerfen statt Speicher zu füllen.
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

/// Einstellungen prüfen und vereinheitlichen.
pub fn check_config(mut c: HaConfig) -> Result<HaConfig, CoreError> {
    c.host = c.host.trim().trim_start_matches('[').trim_end_matches(']').to_string();
    let host_ok = !c.host.is_empty()
        && c.host.len() <= 253
        && c.host.chars().all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, '.' | '-' | ':'));
    if !host_ok {
        return Err(ha_err("Ungültiger Broker-Name (nur Buchstaben, Ziffern, Punkt, Bindestrich)"));
    }
    if c.port == 0 {
        return Err(ha_err("Ungültiger Port"));
    }
    let id_ok = (6..=32).contains(&c.device_id.len()) && c.device_id.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit());
    if !id_ok {
        return Err(ha_err("Ungültige Geräte-ID"));
    }
    c.device_name = clean_text(c.device_name.trim(), 40);
    if c.device_name.is_empty() {
        c.device_name = "IPTV Player".into();
    }
    c.username = c.username.map(|u| u.trim().to_string()).filter(|u| !u.is_empty());
    c.password = c.password.filter(|p| !p.is_empty());
    if c.username.as_ref().is_some_and(|u| u.len() > 256) || c.password.as_ref().is_some_and(|p| p.len() > 256) {
        return Err(ha_err("Benutzername/Passwort zu lang"));
    }
    if let HaTls::Pinned { sha256_hex } = &c.tls {
        let hex: String = sha256_hex.chars().filter(|ch| !matches!(ch, ':' | ' ')).collect::<String>().to_ascii_lowercase();
        if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(ha_err("Fingerabdruck muss 64 Hex-Zeichen (SHA-256) haben"));
        }
        c.tls = HaTls::Pinned { sha256_hex: hex };
    }
    Ok(c)
}

/// Nur Heimnetz: private IPv4 (10/8, 172.16/12, 192.168/16), link-lokal, IPv6 ULA/link-lokal.
/// Kein Loopback (das wäre das Gerät selbst), keine öffentlichen Adressen.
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

/// Löst den Broker auf; alle Adressen müssen im Heimnetz liegen.
pub fn resolve_home(host: &str, port: u16) -> Result<Vec<SocketAddr>, CoreError> {
    let addrs: Vec<SocketAddr> = (host, port)
        .to_socket_addrs()
        .map_err(|_| ha_err("Broker nicht gefunden (Name/IP prüfen)"))?
        .take(8)
        .collect();
    if addrs.is_empty() {
        return Err(ha_err("Broker nicht gefunden (Name/IP prüfen)"));
    }
    #[cfg(test)]
    if port == tests::LOOPBACK_PORT.load(Ordering::SeqCst) && addrs.iter().all(|a| a.ip().is_loopback()) {
        return Ok(addrs); // nur für den Test-Broker (nicht in der App enthalten)
    }
    if addrs.iter().any(|a| !is_home_network(a.ip())) {
        return Err(ha_err("Broker liegt nicht im Heimnetz – aus Sicherheitsgründen gesperrt"));
    }
    Ok(addrs)
}

// ---------------------------------------------------------------------------
// MQTT 3.1.1 (Ausschnitt)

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
    b.push(4); // 3.1.1
    let mut flags = 0x02 | 0x04 | 0x20; // clean session, will, will retain (QoS 0)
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
    b.push(0); // QoS 0
    packet(0x82, &b)
}

/// Ein vollständiges Paket aus dem Puffer lösen. `Ok(None)` = noch unvollständig.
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
            return Err(ha_err("Broker schickte ein zu großes Paket"));
        }
        i += 1;
        if b & 0x80 == 0 {
            break;
        }
        mult *= 128;
        if i > 4 {
            return Err(ha_err("Ungültiges MQTT-Paket"));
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

/// Eingehendes PUBLISH zerlegen: (Topic, Nutzdaten, Paket-ID bei QoS 1).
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

/// Befehl aus Topic + Nutzdaten (nur bekannte Topics, Werte geprüft).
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
        "play_pause" if press => Some(HaCommand::PlayPause),
        "stop" if press => Some(HaCommand::Stop),
        "next" if press => Some(HaCommand::NextChannel),
        "previous" if press => Some(HaCommand::PreviousChannel),
        _ => None,
    }
}

/// Größte Nutzlast eines Hinweises (Text + Bild-URL als JSON).
const MAX_NOTIFY_PAYLOAD: usize = 2048;
const MAX_NOTIFY_TEXT: usize = 300;
const NOTIFY_DEFAULT_SECS: u32 = 10;

/// Hinweis: reiner Text oder JSON `{"title", "message", "image", "seconds"}`.
fn parse_notify(text: &str) -> Option<HaCommand> {
    let (title, message, image, seconds) = match serde_json::from_str::<serde_json::Value>(text) {
        Ok(serde_json::Value::Object(o)) => {
            let s = |k: &str| o.get(k).and_then(|v| v.as_str()).map(str::to_string);
            let secs = o.get("seconds").and_then(|v| v.as_f64()).filter(|v| v.is_finite());
            (s("title"), s("message").unwrap_or_default(), s("image"), secs)
        }
        _ => (None, text.to_string(), None, None),
    };
    let title = title.map(|t| clean_text(&t, MAX_NAME)).filter(|t| !t.is_empty());
    let message = clean_text(&message, MAX_NOTIFY_TEXT);
    // Ungültige Bild-URL: Hinweis trotzdem zeigen, nur ohne Bild.
    let image_url = image.and_then(|u| crate::ha_image::check_image_url(&u)).map(|u| u.to_string());
    if message.is_empty() && title.is_none() && image_url.is_none() {
        return None;
    }
    let seconds = seconds.map_or(NOTIFY_DEFAULT_SECS, |v| v.clamp(3.0, 120.0) as u32);
    Some(HaCommand::Notify { title, message, image_url, seconds })
}

/// Logo-URL für Home Assistant: nur http(s), ohne Zugangsdaten, Query und Fragment
/// (Anbieter hängen dort manchmal Tokens an).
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

fn state_json(s: &HaState) -> String {
    let status = match s.status.as_str() {
        "playing" | "paused" | "buffering" | "error" => s.status.as_str(),
        _ => "idle",
    };
    let t = |v: &Option<String>| v.as_deref().map(|x| clean_text(x, MAX_NAME));
    let (pos, dur) = match (s.position_secs, s.duration_secs) {
        (Some(p), Some(d)) if d > 0 => (Some(p.min(d)), Some(d)),
        _ => (None, None),
    };
    let progress = pos.zip(dur).map(|(p, d)| (u64::from(p) * 100 / u64::from(d)) as u32);
    json!({
        "status": status,
        "channel": t(&s.channel),
        "channel_number": s.channel_number,
        "programme": t(&s.programme),
        "title": t(&s.title),
        "volume": s.volume.min(100),
        // 0–1 für den Universal Media Player (Attribut am Sender-Sensor).
        "volume_level": f64::from(s.volume.min(100)) / 100.0,
        "logo": s.logo.as_deref().and_then(public_logo),
        "position": pos,
        "duration": dur,
        "progress": progress,
        "provider": s.provider_ok.map(|ok| if ok { "ON" } else { "OFF" }),
        "watch_minutes_today": s.watch_minutes_today,
        "favourite_channel": t(&s.favourite_channel),
    })
    .to_string()
}

/// Discovery-Nachrichten (Topic, JSON) für Home Assistant.
pub fn discovery_messages(cfg: &HaConfig) -> Vec<(String, String)> {
    let id = &cfg.device_id;
    let base = format!("iptvplayer/{id}");
    let device = json!({
        "identifiers": [format!("iptvplayer_{id}")],
        "name": cfg.device_name,
        "manufacturer": "IPTV Player",
        "model": "Android / Fire TV",
        "sw_version": env!("CARGO_PKG_VERSION"),
    });
    let avail = format!("{base}/availability");
    let state = format!("{base}/state");
    let mut out = Vec::new();
    let mut add = |component: &str, obj: &str, name: &str, mut extra: serde_json::Value| {
        let o = extra.as_object_mut().expect("Objekt");
        o.insert("name".into(), json!(name));
        o.insert("unique_id".into(), json!(format!("iptvplayer_{id}_{obj}")));
        // „object_id“ ist seit HA 2025.10 abgelöst.
        o.insert("default_entity_id".into(), json!(format!("{component}.iptvplayer_{obj}")));
        o.insert("availability_topic".into(), json!(avail));
        o.insert("device".into(), device.clone());
        out.push((format!("homeassistant/{component}/iptvplayer_{id}/{obj}/config"), extra.to_string()));
    };
    add("sensor", "status", "Zustand", json!({"state_topic": state, "value_template": "{{ value_json.status }}", "icon": "mdi:television-play"}));
    add("sensor", "channel", "Sender", json!({"state_topic": state, "value_template": "{{ value_json.channel }}",
        "json_attributes_topic": state, "icon": "mdi:television-classic"}));
    add("sensor", "programme", "Sendung", json!({"state_topic": state, "value_template": "{{ value_json.programme }}", "icon": "mdi:television-guide"}));
    add("sensor", "title", "Titel", json!({"state_topic": state, "value_template": "{{ value_json.title }}", "icon": "mdi:movie-open"}));
    add("text", "select_channel", "Sender wählen", json!({"command_topic": format!("{base}/set/channel"), "max": MAX_NAME, "icon": "mdi:numeric"}));
    for (obj, name, icon) in [
        ("play_pause", "Play/Pause", "mdi:play-pause"),
        ("stop", "Stop", "mdi:stop"),
        ("next", "Sender weiter", "mdi:skip-next"),
        ("previous", "Sender zurück", "mdi:skip-previous"),
    ] {
        add("button", obj, name, json!({"command_topic": format!("{base}/set/{obj}"), "payload_press": "PRESS", "icon": icon}));
    }
    add("number", "volume", "Lautstärke", json!({"command_topic": format!("{base}/set/volume"), "state_topic": state,
        "value_template": "{{ value_json.volume }}", "min": 0, "max": 100, "step": 1, "unit_of_measurement": "%", "icon": "mdi:volume-high"}));
    add("sensor", "progress", "Fortschritt", json!({"state_topic": state, "value_template": "{{ value_json.progress }}",
        "unit_of_measurement": "%", "icon": "mdi:progress-clock"}));
    add("image", "logo", "Senderlogo", json!({"url_topic": state, "url_template": "{{ value_json.logo }}"}));
    add("binary_sensor", "provider", "Anbieter-Verbindung", json!({"state_topic": state, "value_template": "{{ value_json.provider }}",
        "device_class": "connectivity"}));
    add("sensor", "watch_today", "Sehdauer heute", json!({"state_topic": state, "value_template": "{{ value_json.watch_minutes_today }}",
        "unit_of_measurement": "min", "device_class": "duration", "state_class": "total_increasing", "icon": "mdi:timer-outline"}));
    add("sensor", "favourite", "Lieblingssender (30 Tage)", json!({"state_topic": state, "value_template": "{{ value_json.favourite_channel }}",
        "icon": "mdi:heart"}));
    add("notify", "notify", "Hinweis im Bild", json!({"command_topic": format!("{base}/set/notify"), "icon": "mdi:message-alert"}));
    add("event", "reminder", "Erinnerung", json!({"state_topic": format!("{base}/reminder"), "event_types": ["reminder"], "icon": "mdi:bell-ring"}));
    out
}

// ---------------------------------------------------------------------------
// Verbindung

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
            Some(ErrorKind::ConnectionRefused) => "Broker lehnt ab (Port prüfen)",
            Some(ErrorKind::TimedOut) => "Broker antwortet nicht (Zeitüberschreitung)",
            _ => "Keine Verbindung zum Broker",
        })
    })?;
    tcp.set_read_timeout(Some(Duration::from_millis(200))).ok();
    tcp.set_write_timeout(Some(Duration::from_secs(10))).ok();
    tcp.set_nodelay(true).ok();
    match &cfg.tls {
        HaTls::Off => Ok(Box::new(tcp)),
        tls => {
            let conf = tls_config(tls)?;
            let name = rustls::pki_types::ServerName::try_from(cfg.host.clone()).map_err(|_| ha_err("Ungültiger Broker-Name für TLS"))?;
            let mut conn = rustls::ClientConnection::new(Arc::new(conf), name).map_err(|_| ha_err("TLS konnte nicht starten"))?;
            // Handshake vollständig mit langer Zeitgrenze (die kurze Lese-Zeitgrenze würde ihn abbrechen).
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
        .map_err(|_| ha_err("TLS nicht verfügbar"))?;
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

/// Akzeptiert genau das Zertifikat mit dem hinterlegten SHA-256-Fingerabdruck;
/// die Handshake-Signatur wird trotzdem normal geprüft.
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
            Err(rustls::Error::General("Fingerabdruck passt nicht".into()))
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

/// Liest, was da ist (Zeitüberschreitung = nichts Neues). `Err` = Verbindung weg.
fn fill(conn: &mut dyn Conn, buf: &mut VecDeque<u8>) -> Result<bool, CoreError> {
    let mut tmp = [0u8; 4096];
    match conn.read(&mut tmp) {
        Ok(0) => Err(ha_err("Broker hat die Verbindung getrennt")),
        Ok(n) => {
            if buf.len() + n > 2 * MAX_PACKET {
                return Err(ha_err("Broker schickt zu viele Daten"));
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
        ha_err("TLS: Zertifikat passt nicht zum hinterlegten Fingerabdruck")
    } else if e.get_ref().is_some_and(|i| i.is::<rustls::Error>()) {
        ha_err("TLS-Fehler (Zertifikat ungültig oder Broker ohne TLS)")
    } else {
        ha_err("Verbindung zum Broker abgebrochen")
    }
}

fn wait_for(conn: &mut dyn Conn, buf: &mut VecDeque<u8>, timeout: Duration) -> Result<(u8, Vec<u8>), CoreError> {
    let until = Instant::now() + timeout;
    loop {
        if let Some(p) = take_packet(buf)? {
            return Ok(p);
        }
        if Instant::now() > until {
            return Err(ha_err("Broker antwortet nicht (kein MQTT?)"));
        }
        fill(conn, buf)?;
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

fn run(cfg: HaConfig, listener: Arc<dyn HaListener>, stop: Arc<AtomicBool>, rx: Receiver<Outbound>, last: Arc<Mutex<Option<String>>>) {
    let mut backoff = Duration::from_secs(2);
    while !stop.load(Ordering::SeqCst) {
        let mut connected = false;
        let r = session(&cfg, &*listener, &stop, &rx, &last, &mut connected);
        if connected {
            backoff = Duration::from_secs(2);
        }
        match r {
            Ok(()) => {
                listener.on_connection(false, "Getrennt".into());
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
    last: &Mutex<Option<String>>,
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
        return Err(ha_err("Kein MQTT-Broker an dieser Adresse"));
    }
    match body[1] {
        0 => {}
        4 | 5 => return Err(ha_err("Broker: Benutzername/Passwort falsch oder nicht berechtigt")),
        2 => return Err(ha_err("Broker lehnt die Geräte-ID ab")),
        _ => return Err(ha_err("Broker lehnt die Verbindung ab")),
    }
    *connected = true;
    for (topic, payload) in discovery_messages(cfg) {
        w(&mut conn, &publish_packet(&topic, payload.as_bytes(), true))?;
    }
    w(&mut conn, &subscribe_packet(&format!("{base}/set/+")))?;
    w(&mut conn, &publish_packet(&avail, b"online", true))?;
    if let Some(s) = last.lock().unwrap_or_else(|e| e.into_inner()).clone() {
        w(&mut conn, &publish_packet(&format!("{base}/state"), s.as_bytes(), true))?;
    }
    listener.on_connection(true, format!("Verbunden mit {}", cfg.host));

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
                Outbound::Event(e) => (format!("{base}/reminder"), e, false),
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
                        w(&mut conn, &packet(0x40, &id.to_be_bytes()))?; // PUBACK
                    }
                    if let Some(cmd) = parse_command(&base, &topic, &payload) {
                        if rate.allow(Instant::now()) {
                            listener.on_command(cmd);
                        }
                    }
                }
                9 if body.get(2) == Some(&0x80) => {
                    return Err(ha_err("Broker verweigert das Abo (Berechtigungen/ACL prüfen)"));
                }
                _ => {}
            }
        }
        if last_ping.elapsed() >= PING_EVERY {
            w(&mut conn, &[0xC0, 0x00])?;
            last_ping = Instant::now();
        }
        if last_rx.elapsed() >= DEAD_AFTER {
            return Err(ha_err("Broker antwortet nicht mehr"));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::atomic::AtomicU16;

    /// Port des Test-Brokers, für den Loopback erlaubt ist (nur Test-Build).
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

    /// Startet Client + Test-Broker; `broker` bekommt den Socket nach dem CONNECT.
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
        assert_eq!(msgs.iter().filter(|m| m.0.starts_with("homeassistant/") && m.2).count(), 17, "Discovery retained");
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
                // PUBLISH mit angeblich 100 000 Bytes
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
        // richtiger Fingerabdruck → verbunden
        let (rec, client) = with_broker(HaTls::Pinned { sha256_hex: pin.clone() }, |s, _| {
            s.write_all(&[0x20, 2, 0, 0]).unwrap();
            s.flush().unwrap();
            std::thread::sleep(Duration::from_secs(1));
        }, Some(srv.clone()));
        wait_until("TLS verbunden", || rec.conns.lock().unwrap().iter().any(|c| c.0));
        client.stop();
        // falscher Fingerabdruck → abgelehnt, kein CONNECT (Passwort) gesendet
        let wrong = "0".repeat(64);
        let (rec, client) = with_broker(HaTls::Pinned { sha256_hex: wrong }, |_, _| panic!("CONNECT trotz falschem Zertifikat"), Some(srv.clone()));
        wait_until("TLS abgelehnt", || !rec.conns.lock().unwrap().is_empty());
        client.stop();
        let (ok, m) = rec.conns.lock().unwrap()[0].clone();
        assert!(!ok && m.contains("Fingerabdruck"), "{m}");
        // System-CAs → selbst signiert abgelehnt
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
        // unvollständig → warten
        let mut q: VecDeque<u8> = p[..10].iter().copied().collect();
        assert_eq!(take_packet(&mut q).unwrap(), None);
        // zu groß / kaputte Längenangabe
        let mut q: VecDeque<u8> = [0x30, 0xff, 0xff, 0xff, 0x7f].into_iter().collect();
        assert!(take_packet(&mut q).is_err());
        let mut q: VecDeque<u8> = [0x30, 0x80, 0x80, 0x80, 0x80, 0x01].into_iter().collect();
        assert!(take_packet(&mut q).is_err());
        // kaputtes PUBLISH (Topic länger als Paket)
        assert_eq!(parse_publish(0x30, &[0xff, 0xff, b'a']), None);
        assert_eq!(parse_publish(0x32, &[0, 1, b'a']), None, "QoS 1 ohne Paket-ID");
        // CONNECT enthält Will + Login
        let c = connect_packet(&check_config(cfg()).unwrap(), "iptvplayer/x/availability");
        assert_eq!(c[0], 0x10);
        assert!(c.windows(7).any(|w| w == b"offline"));
    }

    #[test]
    fn parser_survives_garbage() {
        // Einfacher Zufallsgenerator (reproduzierbar, ohne zusätzliche Abhängigkeit).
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
        let msgs = discovery_messages(&c);
        assert_eq!(msgs.len(), 17);
        for (topic, json) in &msgs {
            assert!(topic.starts_with("homeassistant/") && topic.ends_with("/config"), "{topic}");
            let v: serde_json::Value = serde_json::from_str(json).unwrap();
            assert_eq!(v["device"]["name"], "TV \"quote\" <x>");
            assert_eq!(v["availability_topic"], "iptvplayer/a1b2c3d4e5f6/availability");
        }
        let s = state_json(&HaState { status: "evil".into(), channel: Some("ARD\u{0}".into()), volume: 250, ..Default::default() });
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!((v["status"].as_str(), v["channel"].as_str(), v["volume"].as_u64()), (Some("idle"), Some("ARD"), Some(100)));
        assert!(v["provider"].is_null() && v["progress"].is_null() && v["logo"].is_null());
        let s = state_json(&HaState {
            logo: Some("http://u:p@logo.example/a.png?token=geheim#x".into()),
            position_secs: Some(5000),
            duration_secs: Some(3600),
            provider_ok: Some(false),
            ..Default::default()
        });
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!(v["logo"], "http://logo.example/a.png", "ohne Zugangsdaten/Token");
        assert_eq!((v["position"].as_u64(), v["progress"].as_u64(), v["provider"].as_str()), (Some(3600), Some(100), Some("OFF")));
        for bad in ["javascript:alert(1)", "file:///x.png", "data:image/png;base64,AA"] {
            let s = state_json(&HaState { logo: Some(bad.into()), ..Default::default() });
            assert!(serde_json::from_str::<serde_json::Value>(&s).unwrap()["logo"].is_null(), "{bad}");
        }
    }

    #[test]
    fn notify_payloads() {
        let b = "iptvplayer/a1b2c3d4e5f6";
        let t = format!("{b}/set/notify");
        assert_eq!(
            parse_command(b, &t, "Waschmaschine fertig".as_bytes()),
            Some(HaCommand::Notify { title: None, message: "Waschmaschine fertig".into(), image_url: None, seconds: 10 })
        );
        let j = br#"{"title":"T\u00fcr","message":"Es klingelt\u0007","image":"http://192.168.1.5:8123/api/camera_proxy/camera.tuer?token=x","seconds":999}"#;
        assert_eq!(
            parse_command(b, &t, j),
            Some(HaCommand::Notify {
                title: Some("Tür".into()),
                message: "Es klingelt".into(),
                image_url: Some("http://192.168.1.5:8123/api/camera_proxy/camera.tuer?token=x".into()),
                seconds: 120,
            })
        );
        // Ungültiges Bild wird verworfen, Text bleibt.
        assert_eq!(
            parse_command(b, &t, br#"{"message":"x","image":"file:///etc/passwd","seconds":-5}"#),
            Some(HaCommand::Notify { title: None, message: "x".into(), image_url: None, seconds: 3 })
        );
        assert_eq!(parse_command(b, &t, b""), None);
        assert_eq!(parse_command(b, &t, br#"{"message":""}"#), None);
        assert_eq!(parse_command(b, &t, &[b'a'; MAX_NOTIFY_PAYLOAD + 1]), None);
        let long = "a".repeat(2000);
        match parse_command(b, &t, long.as_bytes()) {
            Some(HaCommand::Notify { message, .. }) => assert_eq!(message.chars().count(), MAX_NOTIFY_TEXT),
            other => panic!("{other:?}"),
        }
    }
}
