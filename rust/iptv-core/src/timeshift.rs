//! Timeshift: Live-TV pausieren und zurückspulen.
//!
//! Der laufende Sender (MPEG-TS) wird auf dem Gerät mitgeschnitten und in kurze
//! Stücke (~4 s, an Videoanfängen) geteilt. Daraus entsteht eine lokale HLS-Liste
//! (`live.m3u8`) mit gleitendem Fenster, die der Player wie einen Live-Stream mit
//! Zurückspulen abspielt. Eine einzige Verbindung zum Anbieter (wie beim normalen
//! Live-TV), Größe und Dauer sind begrenzt, alles liegt im Cache der App und wird
//! beim Beenden gelöscht.

use std::collections::VecDeque;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::net::FetchLimits;
use crate::CoreError;

const PACKET: usize = 188;
/// Zieldauer eines Stücks in Sekunden.
const TARGET_SECS: f64 = 4.0;
/// Ohne passenden Schnittpunkt spätestens hier schneiden (Bytes).
const MAX_SEGMENT_BYTES: u64 = 16 * 1024 * 1024;
/// Mehr Fehlversuche hintereinander beenden die Aufnahme.
const MAX_RECONNECTS: u32 = 8;
pub const PLAYLIST_NAME: &str = "live.m3u8";

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct TimeshiftStatus {
    /// Pfad der lokalen HLS-Liste.
    pub playlist: String,
    /// Aufgenommene Stücke im Fenster.
    pub segments: u32,
    /// Gepufferte Dauer in Sekunden.
    pub buffered_secs: f64,
    /// Aufnahme läuft (noch verbunden oder verbindet neu).
    pub recording: bool,
    /// Letzter Fehler (ohne Zugangsdaten), falls die Aufnahme endete.
    pub error: Option<String>,
}

// ------------------------------------------------------------ Ringpuffer

#[derive(Debug, Clone)]
struct Segment {
    seq: u64,
    secs: f64,
    bytes: u64,
    discontinuity: bool,
}

/// Fertige Stücke im Fenster plus HLS-Liste.
struct Window {
    dir: PathBuf,
    segs: VecDeque<Segment>,
    max_secs: f64,
    max_bytes: u64,
    /// Zahl der aus dem Fenster gefallenen Diskontinuitäten (EXT-X-DISCONTINUITY-SEQUENCE).
    dropped_discontinuities: u64,
}

impl Window {
    fn push(&mut self, seg: Segment) -> std::io::Result<()> {
        self.segs.push_back(seg);
        // Ältestes entfernen, solange Dauer oder Größe zu groß sind (mind. 3 Stücke behalten).
        while self.segs.len() > 3
            && (self.secs() > self.max_secs || self.bytes() > self.max_bytes)
        {
            if let Some(old) = self.segs.pop_front() {
                if old.discontinuity {
                    self.dropped_discontinuities += 1;
                }
                let _ = fs::remove_file(self.dir.join(segment_name(old.seq)));
            }
        }
        self.write_playlist()
    }

    fn secs(&self) -> f64 {
        self.segs.iter().map(|s| s.secs).sum()
    }

    fn bytes(&self) -> u64 {
        self.segs.iter().map(|s| s.bytes).sum()
    }

    fn playlist(&self) -> String {
        let target = self.segs.iter().map(|s| s.secs.ceil() as u64).max().unwrap_or(TARGET_SECS as u64).max(1);
        let first = self.segs.front().map_or(0, |s| s.seq);
        let mut out = format!(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:{target}\n#EXT-X-MEDIA-SEQUENCE:{first}\n#EXT-X-DISCONTINUITY-SEQUENCE:{}\n",
            self.dropped_discontinuities
        );
        for s in &self.segs {
            if s.discontinuity {
                out.push_str("#EXT-X-DISCONTINUITY\n");
            }
            out.push_str(&format!("#EXTINF:{:.3},\n{}\n", s.secs, segment_name(s.seq)));
        }
        out
    }

    /// Atomar schreiben: Der Player liest nie eine halbe Liste.
    fn write_playlist(&self) -> std::io::Result<()> {
        let tmp = self.dir.join("live.m3u8.tmp");
        fs::write(&tmp, self.playlist())?;
        fs::rename(tmp, self.dir.join(PLAYLIST_NAME))
    }
}

fn segment_name(seq: u64) -> String {
    format!("seg{seq}.ts")
}

// ------------------------------------------------------------ TS teilen

/// Teilt einen MPEG-TS-Datenstrom in HLS-Stücke. Jedes Stück beginnt mit PAT und PMT
/// und (wenn erkennbar) mit einem Videoanfang, damit der Player überall einsteigen kann.
struct Segmenter {
    carry: Vec<u8>,
    synced: bool,
    pat: Option<[u8; PACKET]>,
    pmt_pid: Option<u16>,
    pmt: Option<[u8; PACKET]>,
    seen_video: bool,
    seen_rai: bool,
    cur: Option<Open>,
    next_seq: u64,
    pending_discontinuity: bool,
}

struct Open {
    file: File,
    seq: u64,
    bytes: u64,
    first_pts: Option<u64>,
    last_pts: Option<u64>,
    started: Instant,
    discontinuity: bool,
}

impl Segmenter {
    fn new() -> Self {
        Segmenter {
            carry: Vec::with_capacity(PACKET * 2),
            synced: false,
            pat: None,
            pmt_pid: None,
            pmt: None,
            seen_video: false,
            seen_rai: false,
            cur: None,
            next_seq: 0,
            pending_discontinuity: false,
        }
    }

    /// Neue Verbindung: Reste verwerfen, nächstes Stück als Diskontinuität markieren.
    fn reconnect(&mut self, dir: &Path) -> std::io::Result<Option<Segment>> {
        self.carry.clear();
        self.synced = false;
        let done = self.finish(dir)?;
        self.pending_discontinuity = true;
        Ok(done)
    }

    /// Daten einspeisen; liefert fertig geschriebene Stücke.
    fn feed(&mut self, data: &[u8], dir: &Path) -> std::io::Result<Vec<Segment>> {
        let mut out = Vec::new();
        self.carry.extend_from_slice(data);
        let mut i = 0;
        while self.carry.len() - i >= PACKET {
            if !self.synced {
                // Drei Sync-Bytes im Abstand von 188 Bytes (bzw. bis zum Pufferende).
                let ok = self.carry[i] == 0x47
                    && (1..3).all(|k| self.carry.get(i + k * PACKET).is_none_or(|b| *b == 0x47));
                if !ok {
                    i += 1;
                    continue;
                }
                self.synced = true;
            }
            if self.carry[i] != 0x47 {
                self.synced = false;
                continue;
            }
            let mut pkt = [0u8; PACKET];
            pkt.copy_from_slice(&self.carry[i..i + PACKET]);
            i += PACKET;
            if let Some(seg) = self.packet(&pkt, dir)? {
                out.push(seg);
            }
        }
        self.carry.drain(..i);
        Ok(out)
    }

    fn packet(&mut self, pkt: &[u8; PACKET], dir: &Path) -> std::io::Result<Option<Segment>> {
        let p = Packet::parse(pkt);
        if p.pid == 0 && p.pusi {
            if let Some(pmt) = pat_pmt_pid(p.payload) {
                self.pat = Some(*pkt);
                if self.pmt_pid != Some(pmt) {
                    self.pmt_pid = Some(pmt);
                    self.pmt = None;
                }
            }
        } else if Some(p.pid) == self.pmt_pid && p.pusi {
            self.pmt = Some(*pkt);
        }
        let pes = if p.pusi { pes_start(p.payload) } else { None };
        if let Some((sid, _)) = pes {
            if (0xE0..=0xEF).contains(&sid) {
                self.seen_video = true;
            }
        }
        self.seen_rai |= p.rai;
        // Schnittpunkt: Anfang eines Video-PES (bei Sendern mit Kennzeichnung nur Keyframes);
        // Radio ohne Video: Anfang eines Audio-PES.
        let candidate = match pes {
            Some((sid, _)) if (0xE0..=0xEF).contains(&sid) => p.rai || !self.seen_rai,
            Some((sid, _)) if (0xC0..=0xDF).contains(&sid) => !self.seen_video,
            _ => false,
        };
        let pts = match pes {
            Some((sid, pts)) if candidate || ((0xE0..=0xEF).contains(&sid) || !self.seen_video) => pts,
            _ => None,
        };
        let mut done = None;
        let have_tables = self.pat.is_some() && self.pmt.is_some();
        let cut = match &self.cur {
            None => candidate && have_tables,
            Some(c) => (candidate && c.secs(pts) >= TARGET_SECS) || c.bytes >= MAX_SEGMENT_BYTES,
        };
        if cut {
            done = self.finish_at(dir, pts)?;
            self.open(dir)?;
        }
        if let Some(c) = self.cur.as_mut() {
            if let Some(t) = pts {
                c.first_pts.get_or_insert(t);
                c.last_pts = Some(t);
            }
            c.file.write_all(pkt)?;
            c.bytes += PACKET as u64;
        }
        Ok(done)
    }

    fn open(&mut self, dir: &Path) -> std::io::Result<()> {
        let seq = self.next_seq;
        self.next_seq += 1;
        let mut file = File::create(dir.join(segment_name(seq)))?;
        let mut bytes = 0;
        for t in [self.pat, self.pmt].into_iter().flatten() {
            file.write_all(&t)?;
            bytes += PACKET as u64;
        }
        self.cur = Some(Open {
            file,
            seq,
            bytes,
            first_pts: None,
            last_pts: None,
            started: Instant::now(),
            discontinuity: std::mem::take(&mut self.pending_discontinuity),
        });
        Ok(())
    }

    fn finish(&mut self, dir: &Path) -> std::io::Result<Option<Segment>> {
        self.finish_at(dir, None)
    }

    /// Schließt das offene Stück; `end_pts` = Zeitstempel des ersten Pakets danach.
    fn finish_at(&mut self, dir: &Path, end_pts: Option<u64>) -> std::io::Result<Option<Segment>> {
        let Some(mut c) = self.cur.take() else { return Ok(None) };
        c.file.flush()?;
        let secs = c.secs(end_pts);
        if c.bytes <= 2 * PACKET as u64 || secs <= 0.0 {
            // Nur Tabellen oder keine Dauer: verwerfen.
            let _ = fs::remove_file(dir.join(segment_name(c.seq)));
            return Ok(None);
        }
        Ok(Some(Segment { seq: c.seq, secs, bytes: c.bytes, discontinuity: c.discontinuity }))
    }
}

impl Open {
    /// Dauer bis `end_pts` (sonst bis zum letzten PTS); ohne brauchbare Zeitstempel die
    /// verstrichene Zeit (Live kommt in Echtzeit).
    fn secs(&self, end_pts: Option<u64>) -> f64 {
        let by_pts = match (self.first_pts, end_pts.or(self.last_pts)) {
            (Some(a), Some(b)) => {
                let d = b.wrapping_sub(a) & ((1u64 << 33) - 1); // 33-Bit-Uhr läuft über
                Some(d as f64 / 90_000.0)
            }
            _ => None,
        };
        match by_pts {
            Some(s) if s > 0.0 && s < 60.0 => s,
            _ => self.started.elapsed().as_secs_f64(),
        }
    }
}

struct Packet<'a> {
    pid: u16,
    pusi: bool,
    rai: bool,
    payload: &'a [u8],
}

impl<'a> Packet<'a> {
    fn parse(p: &'a [u8; PACKET]) -> Self {
        let pusi = p[1] & 0x40 != 0;
        let pid = (u16::from(p[1] & 0x1F) << 8) | u16::from(p[2]);
        let afc = (p[3] >> 4) & 0x3;
        let mut start = 4usize;
        let mut rai = false;
        if afc & 0x2 != 0 {
            let len = usize::from(p[4]);
            if len > 0 {
                rai = p[5] & 0x40 != 0;
            }
            start = 5 + len;
        }
        let payload = if afc & 0x1 != 0 && start < PACKET { &p[start..] } else { &[] };
        Packet { pid, pusi, rai, payload }
    }
}

/// PMT-PID des ersten Programms aus einer PAT.
fn pat_pmt_pid(payload: &[u8]) -> Option<u16> {
    let ptr = usize::from(*payload.first()?);
    let sec = payload.get(1 + ptr..)?;
    if *sec.first()? != 0x00 {
        return None;
    }
    let len = (usize::from(*sec.get(1)? & 0x0F) << 8) | usize::from(*sec.get(2)?);
    let end = (3 + len).saturating_sub(4).min(sec.len());
    let mut i = 8;
    while i + 4 <= end {
        let program = (u16::from(sec[i]) << 8) | u16::from(sec[i + 1]);
        let pid = (u16::from(sec[i + 2] & 0x1F) << 8) | u16::from(sec[i + 3]);
        if program != 0 {
            return Some(pid);
        }
        i += 4;
    }
    None
}

/// Stream-ID und PTS am Anfang eines PES-Pakets.
fn pes_start(payload: &[u8]) -> Option<(u8, Option<u64>)> {
    if payload.len() < 9 || payload[0..3] != [0, 0, 1] {
        return None;
    }
    let sid = payload[3];
    let has_pts = payload[7] & 0x80 != 0;
    let pts = if has_pts && payload.len() >= 14 {
        let b = &payload[9..14];
        Some(
            (u64::from(b[0] & 0x0E) << 29)
                | (u64::from(b[1]) << 22)
                | (u64::from(b[2] & 0xFE) << 14)
                | (u64::from(b[3]) << 7)
                | (u64::from(b[4]) >> 1),
        )
    } else {
        None
    };
    Some((sid, pts))
}

// ------------------------------------------------------------ Aufnahme

struct Shared {
    window: Mutex<Window>,
    stop: AtomicBool,
    recording: AtomicBool,
    error: Mutex<Option<String>>,
}

/// Laufende Aufnahme eines Senders. Endet mit `stop()` (oder beim Freigeben).
#[derive(uniffi::Object)]
pub struct Timeshift {
    shared: Arc<Shared>,
    dir: PathBuf,
}

#[uniffi::export]
impl Timeshift {
    /// Startet die Aufnahme von `stored_url` (Platzhalter erlaubt) in `dir` (wird geleert).
    /// `max_secs`/`max_bytes`: Fenstergröße; die App rechnet freien Speicher ein.
    #[uniffi::constructor]
    pub fn start(stored_url: String, playlist_url: String, dir: String, max_secs: u32, max_bytes: u64) -> Result<Arc<Self>, CoreError> {
        let src = crate::player::prepare_stream(stored_url, playlist_url, None, None)?;
        if src.is_hls {
            // HLS-Sender haben eigene Stücke; dafür gibt es hier keinen Mitschnitt.
            return Err(CoreError::Vod { message: "Timeshift gibt es nur für TS-Sender".into() });
        }
        // Eigener Unterordner je Aufnahme: Eine alte Aufnahme, die gerade noch endet,
        // kann so nie in den neuen Puffer schreiben. Reste früherer Aufnahmen weg.
        let base = PathBuf::from(dir);
        let _ = fs::remove_dir_all(&base);
        static SESSION: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let dir = base.join(format!("s{}", SESSION.fetch_add(1, Ordering::Relaxed)));
        fs::create_dir_all(&dir).map_err(|e| CoreError::Vod { message: format!("Timeshift-Ordner: {e}") })?;
        let window = Window {
            dir: dir.clone(),
            segs: VecDeque::new(),
            max_secs: f64::from(max_secs.clamp(60, 4 * 3600)),
            max_bytes: max_bytes.clamp(32 * 1024 * 1024, 8 * 1024 * 1024 * 1024),
            dropped_discontinuities: 0,
        };
        let shared = Arc::new(Shared {
            window: Mutex::new(window),
            stop: AtomicBool::new(false),
            recording: AtomicBool::new(true),
            error: Mutex::new(None),
        });
        let (s, d, url) = (shared.clone(), dir.clone(), src.url);
        std::thread::Builder::new()
            .name("timeshift".into())
            .spawn(move || record(&url, &d, &s))
            .map_err(|e| CoreError::Vod { message: e.to_string() })?;
        Ok(Arc::new(Timeshift { shared, dir }))
    }

    pub fn status(&self) -> TimeshiftStatus {
        let w = self.shared.window.lock().unwrap_or_else(|e| e.into_inner());
        TimeshiftStatus {
            playlist: self.dir.join(PLAYLIST_NAME).to_string_lossy().into_owned(),
            segments: w.segs.len() as u32,
            buffered_secs: w.secs(),
            recording: self.shared.recording.load(Ordering::Relaxed),
            error: self.shared.error.lock().unwrap_or_else(|e| e.into_inner()).clone(),
        }
    }

    /// Beendet die Aufnahme und löscht den Puffer.
    pub fn stop(&self) {
        self.shared.stop.store(true, Ordering::Relaxed);
        let _ = fs::remove_dir_all(&self.dir);
    }
}

impl Drop for Timeshift {
    fn drop(&mut self) {
        self.stop();
    }
}

fn record(url: &str, dir: &Path, shared: &Shared) {
    let limits = FetchLimits {
        max_bytes: u64::MAX,
        connect_timeout: Duration::from_secs(15),
        total_timeout: Duration::from_secs(24 * 3600),
        block_local: true,
        ..FetchLimits::default()
    };
    let agent = crate::net::make_agent(&limits);
    let mut seg = Segmenter::new();
    let mut failures = 0u32;
    let mut buf = vec![0u8; 64 * 1024];
    let result: Result<(), String> = 'outer: loop {
        if shared.stop.load(Ordering::Relaxed) {
            break Ok(());
        }
        let mut reader = match crate::net::open(&agent, url, &limits) {
            Ok((r, _)) => r,
            Err(e) => {
                failures += 1;
                if failures > MAX_RECONNECTS {
                    break Err(e.to_string());
                }
                std::thread::sleep(Duration::from_secs(u64::from(failures.min(5))));
                continue;
            }
        };
        let mut got_data = false;
        loop {
            if shared.stop.load(Ordering::Relaxed) {
                break 'outer Ok(());
            }
            let n = match reader.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => n,
            };
            if !got_data {
                got_data = true;
                failures = 0;
            }
            match seg.feed(&buf[..n], dir) {
                Ok(done) => {
                    let mut w = shared.window.lock().unwrap_or_else(|e| e.into_inner());
                    for s in done {
                        if let Err(e) = w.push(s) {
                            break 'outer Err(format!("Speichern fehlgeschlagen: {e}"));
                        }
                    }
                }
                Err(e) => break 'outer Err(format!("Speichern fehlgeschlagen: {e}")),
            }
        }
        // Verbindung weg: neu verbinden, im Puffer als Diskontinuität markieren.
        if let Ok(Some(s)) = seg.reconnect(dir) {
            let mut w = shared.window.lock().unwrap_or_else(|e| e.into_inner());
            let _ = w.push(s);
        }
        if !got_data {
            failures += 1;
            if failures > MAX_RECONNECTS {
                break Err("Sender liefert keine Daten".into());
            }
            std::thread::sleep(Duration::from_secs(u64::from(failures.min(5))));
        }
    };
    if let Err(e) = result {
        *shared.error.lock().unwrap_or_else(|p| p.into_inner()) = Some(e);
    }
    shared.recording.store(false, Ordering::Relaxed);
    if shared.stop.load(Ordering::Relaxed) {
        let _ = fs::remove_dir_all(dir);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("ts-test-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        d
    }

    fn pkt(pid: u16, pusi: bool, rai: bool, payload: &[u8]) -> [u8; PACKET] {
        let mut p = [0xFFu8; PACKET];
        p[0] = 0x47;
        p[1] = (if pusi { 0x40 } else { 0 }) | ((pid >> 8) as u8 & 0x1F);
        p[2] = pid as u8;
        let mut at = 4;
        if rai {
            p[3] = 0x30; // Adaptationsfeld + Nutzdaten
            p[4] = 1;
            p[5] = 0x40;
            at = 6;
        } else {
            p[3] = 0x10;
        }
        p[at..at + payload.len()].copy_from_slice(payload);
        p
    }

    fn pat() -> [u8; PACKET] {
        // pointer 0, table 0, Länge 13, tsid, Version, Sektion, letzte, Programm 1 → PMT-PID 0x100, CRC
        pkt(0, true, false, &[0, 0x00, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1, 0xE1, 0x00, 1, 2, 3, 4])
    }

    fn pes(pts: u64) -> Vec<u8> {
        let mut v = vec![0, 0, 1, 0xE0, 0, 0, 0x80, 0x80, 5];
        v.push(0x21 | (((pts >> 30) & 0x7) << 1) as u8);
        v.push((pts >> 22) as u8);
        v.push(0x01 | (((pts >> 15) & 0x7F) << 1) as u8);
        v.push((pts >> 7) as u8);
        v.push(0x01 | ((pts & 0x7F) << 1) as u8);
        v
    }

    /// TS mit PAT/PMT und je Sekunde einem Video-Keyframe (PTS in 90 kHz).
    fn stream(seconds: u64, start_pts: u64) -> Vec<u8> {
        let mut out = Vec::new();
        for s in 0..seconds {
            out.extend_from_slice(&pat());
            out.extend_from_slice(&pkt(0x100, true, false, &[0, 2, 0xB0, 0]));
            out.extend_from_slice(&pkt(0x101, true, true, &pes((start_pts + s * 90_000) & ((1 << 33) - 1))));
            for _ in 0..3 {
                out.extend_from_slice(&pkt(0x101, false, false, &[0xAA; 10]));
            }
        }
        out
    }

    #[test]
    fn parses_pat_and_pes() {
        assert_eq!(pat_pmt_pid(Packet::parse(&pat()).payload), Some(0x100));
        assert_eq!(pes_start(&pes(123_456)), Some((0xE0, Some(123_456))));
        assert_eq!(pes_start(&[0, 0, 2, 0xE0, 0, 0, 0, 0, 0]), None);
        assert_eq!(pat_pmt_pid(&[]), None);
        assert_eq!(pat_pmt_pid(&[200]), None, "Zeiger hinter dem Paket");
    }

    #[test]
    fn splits_into_segments_with_tables_and_playlist() {
        let dir = tmp("split");
        let mut seg = Segmenter::new();
        let mut w = Window { dir: dir.clone(), segs: VecDeque::new(), max_secs: 3600.0, max_bytes: u64::MAX, dropped_discontinuities: 0 };
        // Etwas Müll vorweg und Daten in krummen Häppchen (wie aus dem Netz).
        let mut data = vec![1, 2, 3];
        data.extend(stream(21, 0));
        for chunk in data.chunks(1000) {
            for s in seg.feed(chunk, &dir).unwrap() {
                w.push(s).unwrap();
            }
        }
        // 21 s Keyframes je Sekunde → Stücke à 4 s (das letzte ist noch offen).
        assert_eq!(w.segs.len(), 5);
        assert!(w.segs.iter().all(|s| (s.secs - 4.0).abs() < 0.01), "{:?}", w.segs);
        let first = fs::read(dir.join("seg0.ts")).unwrap();
        assert_eq!(&first[..PACKET], &pat()[..], "Stück beginnt mit PAT");
        assert_eq!(first[PACKET + 1] & 0x1F, 0x01, "dann PMT (PID 0x100)");
        assert_eq!(first.len() % PACKET, 0);
        let m3u = fs::read_to_string(dir.join(PLAYLIST_NAME)).unwrap();
        assert!(m3u.starts_with("#EXTM3U\n") && m3u.contains("#EXT-X-TARGETDURATION:4\n") && m3u.contains("#EXTINF:4.000,\nseg0.ts\n"));
        assert!(!m3u.contains("ENDLIST"), "läuft weiter (Live)");
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn window_drops_oldest_and_counts_discontinuities() {
        let dir = tmp("window");
        let mut seg = Segmenter::new();
        let mut w = Window { dir: dir.clone(), segs: VecDeque::new(), max_secs: 12.0, max_bytes: u64::MAX, dropped_discontinuities: 0 };
        for s in seg.feed(&stream(9, 0), &dir).unwrap() {
            w.push(s).unwrap();
        }
        // Verbindung neu: PTS springt (anderer Server), Uhr läuft über 2^33.
        if let Some(s) = seg.reconnect(&dir).unwrap() {
            w.push(s).unwrap();
        }
        for s in seg.feed(&stream(30, (1 << 33) - 90_000), &dir).unwrap() {
            w.push(s).unwrap();
        }
        assert!(w.secs() <= 12.0 + 0.01, "Fenster begrenzt: {}", w.secs());
        assert!(!dir.join("seg0.ts").exists(), "alte Stücke gelöscht");
        assert!(w.segs.iter().all(|s| s.secs > 0.0 && s.secs < 10.0), "Überlauf korrekt: {:?}", w.segs);
        let m3u = w.playlist();
        assert!(m3u.contains(&format!("#EXT-X-MEDIA-SEQUENCE:{}\n", w.segs[0].seq)));
        assert!(w.dropped_discontinuities + u64::from(m3u.contains("#EXT-X-DISCONTINUITY\n")) >= 1);
        fs::remove_dir_all(dir).unwrap();
    }

    /// Echte Aufnahme prüfen: `TS_SAMPLE=/pfad/datei.ts cargo test -- --ignored real_ts`;
    /// danach z. B. `ffprobe <ausgabe>/live.m3u8`.
    #[test]
    #[ignore]
    fn real_ts_sample() {
        let Ok(path) = std::env::var("TS_SAMPLE") else { return };
        let dir = std::env::temp_dir().join("ts-real");
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let mut seg = Segmenter::new();
        let mut w = Window { dir: dir.clone(), segs: VecDeque::new(), max_secs: 3600.0, max_bytes: u64::MAX, dropped_discontinuities: 0 };
        for chunk in fs::read(path).unwrap().chunks(64 * 1024) {
            for s in seg.feed(chunk, &dir).unwrap() {
                w.push(s).unwrap();
            }
        }
        eprintln!("{} Stücke, {:.1} s, Liste: {}", w.segs.len(), w.secs(), dir.join(PLAYLIST_NAME).display());
        assert!(w.segs.len() >= 3);
    }

    #[test]
    fn garbage_and_size_limits_are_safe() {
        let dir = tmp("garbage");
        let mut seg = Segmenter::new();
        // Zufällige Bytes ohne Tabellen: kein Stück, kein Absturz.
        let mut x: u32 = 12345;
        let junk: Vec<u8> = (0..200_000).map(|_| { x = x.wrapping_mul(1_103_515_245).wrapping_add(12345); (x >> 16) as u8 }).collect();
        assert!(seg.feed(&junk, &dir).unwrap().is_empty());
        // Kaputte Pakete mit Sync-Byte und unsinnigen Längen.
        let mut bad = [0x47u8; PACKET];
        bad[3] = 0x30;
        bad[4] = 250;
        assert!(seg.feed(&bad.repeat(10), &dir).unwrap().is_empty());
        let mut w = Window { dir: dir.clone(), segs: VecDeque::new(), max_secs: 3600.0, max_bytes: 3 * PACKET as u64 * 10, dropped_discontinuities: 0 };
        for s in seg.feed(&stream(40, 0), &dir).unwrap() {
            w.push(s).unwrap();
        }
        assert!(w.segs.len() <= 3 || w.bytes() <= w.max_bytes, "Größe begrenzt");
        fs::remove_dir_all(dir).unwrap();
    }
}
