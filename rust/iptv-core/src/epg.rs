//! XMLTV-Programmführer (EPG): Streaming-Parser mit festen Grenzen.
//!
//! EPG-Dateien von Xtream-Panels sind oft mehrere hundert MB groß. Gelesen wird
//! deshalb streamend; jede Sendung geht direkt an einen Callback und landet in
//! der Datenbank. Nur Sendungen der gewünschten Sender und im Zeitfenster werden
//! behalten.
//!
//! Sicherheit: quick-xml löst keine eigenen Entities aus der DTD auf (keine
//! „Billion Laughs“, kein XXE). Riesige Text- oder Tag-Blöcke ohne `<`/`>`
//! werden vom [`GuardReader`] abgebrochen, bevor sie den Speicher füllen.

use std::io::{self, BufRead, BufReader, Read};

use quick_xml::events::{BytesStart, Event};
use quick_xml::Reader;

use crate::sanitize::clean_text;

pub const MAX_TITLE: usize = 256;
pub const MAX_DESC: usize = 2_000;
pub const MAX_CHANNEL_ID: usize = 256;
/// Längster erlaubter Block ohne `<` oder `>` (Text, Tag mit Attributen).
pub const MAX_RUN: usize = 1024 * 1024;
/// Höchstmenge entpackter Daten pro Quelle (gzip-Bombe).
pub const MAX_UNPACKED: u64 = 3 * 1024 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Programme {
    /// XMLTV-Kanal-ID, klein geschrieben (Zuordnung über `tvg-id`).
    pub channel_id: String,
    /// Unix-Zeit in Sekunden (UTC).
    pub start: i64,
    pub stop: i64,
    pub title: String,
    pub description: Option<String>,
}

/// XMLTV-Zeitangabe (UTC) zu Unix-Zeit, für Tests.
#[doc(hidden)]
pub fn format_time_for_tests(t: i64) -> String {
    let (d, s) = (t.div_euclid(86_400), t.rem_euclid(86_400));
    let z = d + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!("{y:04}{m:02}{day:02}{:02}{:02}{:02} +0000", s / 3600, s % 3600 / 60, s % 60)
}

/// Vorschlag für eine öffentliche EPG-Quelle (Auswahl in der App).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EpgPreset {
    pub name: String,
    pub url: String,
    pub info: String,
}

/// Öffentliche XMLTV-Quellen für deutsche Sender (Stand 12/2026 erreichbar).
/// Keine der Quellen nennt eine Lizenz: nur privat nutzen, nicht weitergeben.
#[uniffi::export]
pub fn epg_presets() -> Vec<EpgPreset> {
    let p = |name: &str, url: &str, info: &str| EpgPreset { name: name.into(), url: url.into(), info: info.into() };
    vec![
        p(
            "epgshare01 Deutschland",
            "https://epgshare01.online/epgshare01/epg_ripper_DE1.xml.gz",
            "ca. 3,5 MB, viele deutsche Sender, täglich aktualisiert",
        ),
        p("open-epg Deutschland", "https://www.open-epg.com/files/germany.xml.gz", "ca. 2 MB, Alternative zu epgshare01"),
    ]
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ParseStats {
    pub programmes: u64,
    /// Ungültige Sendungen (Zeit kaputt, kein Titel, Ende vor Beginn …).
    pub invalid: u64,
}

#[derive(Debug, thiserror::Error)]
pub enum EpgError {
    #[error("EPG-Daten sind kein gültiges XMLTV")]
    NotXmltv,
    #[error("EPG-Datei ist beschädigt (Block zu groß)")]
    BlockTooLarge,
    #[error("{0}")]
    Io(#[from] io::Error),
}

/// Parst eine XMLTV-Zeit: `YYYYMMDDhhmm[ss] [±hhmm]`. Ohne Zone = UTC.
pub fn parse_time(s: &str) -> Option<i64> {
    let s = s.trim();
    let (dt, zone) = match s.find([' ', '+', '-']) {
        Some(i) => (&s[..i], s[i..].trim()),
        None => (s, ""),
    };
    if !(dt.len() == 12 || dt.len() == 14) || !dt.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let n = |a: usize, b: usize| dt[a..b].parse::<i64>().ok();
    let (y, mo, d, h, mi) = (n(0, 4)?, n(4, 6)?, n(6, 8)?, n(8, 10)?, n(10, 12)?);
    let sec = if dt.len() == 14 { n(12, 14)? } else { 0 };
    if !(1970..=2200).contains(&y) || !(1..=12).contains(&mo) || d < 1 || d > days_in_month(y, mo) || h > 23 || mi > 59 || sec > 60 {
        return None;
    }
    let offset = if zone.is_empty() {
        0
    } else {
        let (sign, digits) = match zone.as_bytes()[0] {
            b'+' => (1, &zone[1..]),
            b'-' => (-1, &zone[1..]),
            _ => return None,
        };
        let digits = digits.replace(':', "");
        if digits.len() != 4 || !digits.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let (oh, om) = (digits[..2].parse::<i64>().ok()?, digits[2..].parse::<i64>().ok()?);
        if oh > 14 || om > 59 {
            return None;
        }
        sign * (oh * 3600 + om * 60)
    };
    Some(days_from_civil(y, mo, d) * 86_400 + h * 3600 + mi * 60 + sec - offset)
}

fn days_in_month(y: i64, m: i64) -> i64 {
    match m {
        2 if (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

/// Tage seit 1970-01-01 (Algorithmus von Howard Hinnant).
pub(crate) fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// Bricht ab, wenn zwischen zwei `<`/`>` mehr als [`MAX_RUN`] Bytes liegen.
pub struct GuardReader<R> {
    inner: R,
    run: usize,
}

impl<R: Read> GuardReader<R> {
    pub fn new(inner: R) -> Self {
        Self { inner, run: 0 }
    }
}

impl<R: Read> Read for GuardReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        for &b in &buf[..n] {
            if b == b'<' || b == b'>' {
                self.run = 0;
            } else {
                self.run += 1;
                if self.run > MAX_RUN {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "block too large"));
                }
            }
        }
        Ok(n)
    }
}

/// Zählt gelesene Bytes und bricht über `limit` ab (statt still abzuschneiden).
pub struct LimitReader<R> {
    inner: R,
    left: u64,
}

impl<R: Read> LimitReader<R> {
    pub fn new(inner: R, limit: u64) -> Self {
        Self { inner, left: limit }
    }
}

impl<R: Read> Read for LimitReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.left = self.left.checked_sub(n as u64).ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "too large"))?;
        Ok(n)
    }
}

/// Ersetzt ungültige UTF-8-Folgen durch U+FFFD, damit ein einzelnes kaputtes
/// Zeichen nicht den ganzen Programmführer unlesbar macht.
pub struct LossyUtf8<R> {
    inner: R,
    pending: Vec<u8>,
    out: Vec<u8>,
    pos: usize,
    eof: bool,
}

impl<R: Read> LossyUtf8<R> {
    pub fn new(inner: R) -> Self {
        Self { inner, pending: Vec::new(), out: Vec::new(), pos: 0, eof: false }
    }

    fn refill(&mut self) -> io::Result<()> {
        let mut chunk = vec![0u8; 64 * 1024];
        let n = self.inner.read(&mut chunk)?;
        chunk.truncate(n);
        if n == 0 {
            self.eof = true;
        }
        let mut data = std::mem::take(&mut self.pending);
        data.extend_from_slice(&chunk);
        self.out.clear();
        self.pos = 0;
        let mut rest: &[u8] = &data;
        loop {
            match std::str::from_utf8(rest) {
                Ok(s) => {
                    self.out.extend_from_slice(s.as_bytes());
                    break;
                }
                Err(e) => {
                    let (ok, bad) = rest.split_at(e.valid_up_to());
                    self.out.extend_from_slice(ok);
                    match e.error_len() {
                        Some(len) => {
                            self.out.extend_from_slice("\u{FFFD}".as_bytes());
                            rest = &bad[len..];
                        }
                        // Unvollständige Folge am Ende: auf den nächsten Block warten.
                        None if !self.eof => {
                            self.pending = bad.to_vec();
                            break;
                        }
                        None => {
                            self.out.extend_from_slice("\u{FFFD}".as_bytes());
                            break;
                        }
                    }
                }
            }
        }
        Ok(())
    }
}

impl<R: Read> Read for LossyUtf8<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        while self.pos >= self.out.len() {
            if self.eof && self.pending.is_empty() {
                return Ok(0);
            }
            self.refill()?;
        }
        let n = buf.len().min(self.out.len() - self.pos);
        buf[..n].copy_from_slice(&self.out[self.pos..self.pos + n]);
        self.pos += n;
        Ok(n)
    }
}

/// Entpackt gzip automatisch (`.xml.gz`), erkannt an den ersten zwei Bytes.
pub fn maybe_gunzip<R: Read + 'static>(r: R) -> io::Result<Box<dyn BufRead>> {
    let mut br = BufReader::with_capacity(64 * 1024, r);
    let head = br.fill_buf()?;
    let gz = head.len() >= 2 && head[0] == 0x1f && head[1] == 0x8b;
    Ok(if gz {
        let dec = flate2::bufread::MultiGzDecoder::new(br);
        Box::new(BufReader::with_capacity(64 * 1024, LossyUtf8::new(GuardReader::new(LimitReader::new(dec, MAX_UNPACKED)))))
    } else {
        Box::new(BufReader::with_capacity(64 * 1024, LossyUtf8::new(GuardReader::new(br))))
    })
}

#[derive(PartialEq)]
enum Field {
    None,
    Title,
    Desc,
    DisplayName,
}

/// Höchstzahl Anzeigenamen pro `<channel>`, die gemeldet werden.
const MAX_DISPLAY_NAMES: u32 = 8;

struct Current {
    channel_id: String,
    start: i64,
    stop: i64,
    title: Option<String>,
    title_is_de: bool,
    desc: Option<String>,
    desc_is_de: bool,
}

fn attr(e: &BytesStart, name: &str) -> Option<String> {
    e.attributes()
        .flatten()
        .find(|a| a.key.as_ref() == name)
        .and_then(|a| a.normalized_value(quick_xml::XmlVersion::Implicit1_0).ok().map(|v| v.into_owned()))
}

fn is_german(e: &BytesStart) -> bool {
    attr(e, "lang").is_some_and(|l| l.eq_ignore_ascii_case("de") || l.to_ascii_lowercase().starts_with("de-"))
}

/// Liest XMLTV streamend. `wanted` entscheidet über die (klein geschriebene)
/// Kanal-ID; nur Sendungen, die `[from, to)` überlappen, gehen an `sink`.
/// Gibt `sink` `false` zurück, wird abgebrochen. `on_channel` erhält für jedes
/// `<channel>` die (klein geschriebene) ID und jeden Anzeigenamen (für die
/// Zuordnung über den Sendernamen; XMLTV nennt Kanäle vor den Sendungen).
pub fn parse_stream<R: BufRead>(
    input: R,
    wanted: &dyn Fn(&str) -> bool,
    on_channel: &mut dyn FnMut(&str, &str),
    from: i64,
    to: i64,
    sink: &mut dyn FnMut(Programme) -> bool,
) -> Result<ParseStats, EpgError> {
    let mut reader = Reader::from_reader(input);
    reader.config_mut().trim_text(false);
    let mut buf = Vec::with_capacity(4096);
    let mut stats = ParseStats::default();
    let mut seen_root = false;
    let mut cur: Option<Current> = None;
    let mut field = Field::None;
    let mut text = String::new();
    let mut field_is_de = false;
    let mut channel: Option<(String, u32)> = None;

    loop {
        let ev = reader.read_event_into(&mut buf).map_err(|e| match e {
            quick_xml::Error::Io(io) => match io.kind() {
                io::ErrorKind::InvalidData if io.to_string().contains("block too large") => EpgError::BlockTooLarge,
                _ => EpgError::Io(io::Error::new(io.kind(), io.to_string())),
            },
            _ => EpgError::NotXmltv,
        })?;
        match ev {
            Event::Start(e) | Event::Empty(e) if e.name().as_ref() == "tv" => seen_root = true,
            Event::Start(e) if e.name().as_ref() == "channel" => {
                channel = attr(&e, "id").map(|c| (clean_text(&c, MAX_CHANNEL_ID).to_lowercase(), 0)).filter(|(c, _)| !c.is_empty());
            }
            Event::End(e) if e.name().as_ref() == "channel" => channel = None,
            Event::Start(e) if channel.is_some() && e.name().as_ref() == "display-name" => {
                field = Field::DisplayName;
                text.clear();
            }
            Event::End(e) if field == Field::DisplayName && e.name().as_ref() == "display-name" => {
                field = Field::None;
                if let Some((id, n)) = channel.as_mut() {
                    let name = clean_text(&text, MAX_TITLE);
                    if *n < MAX_DISPLAY_NAMES && !name.is_empty() {
                        *n += 1;
                        on_channel(id, &name);
                    }
                }
            }
            Event::Start(e) if e.name().as_ref() == "programme" => {
                cur = None;
                channel = None;
                let id = attr(&e, "channel").map(|c| clean_text(&c, MAX_CHANNEL_ID).to_lowercase());
                let start = attr(&e, "start").and_then(|s| parse_time(&s));
                let stop = attr(&e, "stop").and_then(|s| parse_time(&s));
                match (id, start, stop) {
                    (Some(id), Some(start), Some(stop)) if !id.is_empty() && stop > start && stop - start <= 86_400 => {
                        if stop > from && start < to && wanted(&id) {
                            cur = Some(Current { channel_id: id, start, stop, title: None, title_is_de: false, desc: None, desc_is_de: false });
                        }
                    }
                    _ => stats.invalid += 1,
                }
            }
            Event::Start(e) if cur.is_some() && (e.name().as_ref() == "title" || e.name().as_ref() == "desc") => {
                field = if e.name().as_ref() == "title" { Field::Title } else { Field::Desc };
                field_is_de = is_german(&e);
                text.clear();
            }
            Event::Text(t) if field != Field::None => {
                if text.len() < MAX_DESC * 4 {
                    text.push_str(&t);
                }
            }
            Event::CData(t) if field != Field::None => {
                if text.len() < MAX_DESC * 4 {
                    text.push_str(&t);
                }
            }
            Event::GeneralRef(r) if field != Field::None => {
                // Nur vordefinierte und Zeichen-Referenzen; eigene Entities werden ignoriert.
                let name: &str = &r;
                let c = match name {
                    "amp" => Some('&'),
                    "lt" => Some('<'),
                    "gt" => Some('>'),
                    "quot" => Some('"'),
                    "apos" => Some('\''),
                    _ => r.resolve_char_ref().ok().flatten(),
                };
                if let Some(c) = c {
                    text.push(c);
                }
            }
            Event::End(e) if field != Field::None && (e.name().as_ref() == "title" || e.name().as_ref() == "desc") => {
                if let Some(c) = cur.as_mut() {
                    let (limit, slot, de) = match field {
                        Field::Title => (MAX_TITLE, &mut c.title, &mut c.title_is_de),
                        _ => (MAX_DESC, &mut c.desc, &mut c.desc_is_de),
                    };
                    let v = clean_text(&text.replace(['\n', '\r', '\t'], " "), limit);
                    // Erste Angabe nehmen, eine deutsche ersetzt eine fremdsprachige.
                    if !v.is_empty() && (slot.is_none() || (field_is_de && !*de)) {
                        *slot = Some(v);
                        *de = field_is_de;
                    }
                }
                field = Field::None;
            }
            Event::End(e) if e.name().as_ref() == "programme" => {
                field = Field::None;
                if let Some(c) = cur.take() {
                    match c.title {
                        Some(title) => {
                            stats.programmes += 1;
                            let p = Programme { channel_id: c.channel_id, start: c.start, stop: c.stop, title, description: c.desc };
                            if !sink(p) {
                                return Ok(stats);
                            }
                        }
                        None => stats.invalid += 1,
                    }
                }
            }
            Event::Eof => break,
            _ => {}
        }
        buf.clear();
    }
    if !seen_root {
        return Err(EpgError::NotXmltv);
    }
    Ok(stats)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn collect(xml: &[u8], wanted: &[&str], from: i64, to: i64) -> Result<(Vec<Programme>, ParseStats), EpgError> {
        let mut out = Vec::new();
        let w: Vec<String> = wanted.iter().map(|s| s.to_string()).collect();
        let stats = parse_stream(maybe_gunzip(io::Cursor::new(xml.to_vec()))?, &|id| w.iter().any(|x| x == id), &mut |_, _| {}, from, to, &mut |p| {
            out.push(p);
            true
        })?;
        Ok((out, stats))
    }

    const XML: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE tv SYSTEM "xmltv.dtd">
<tv generator-info-name="x">
  <channel id="DasErste.de"><display-name>Das Erste</display-name></channel>
  <programme start="20261211200000 +0100" stop="20261211201500 +0100" channel="DasErste.de">
    <title lang="en">News</title><title lang="de">Tagesschau</title>
    <desc lang="de">Nachrichten &amp; Wetter &#x263A;</desc>
  </programme>
  <programme start="20261211201500 +0100" stop="20261211214500 +0100" channel="daserste.de">
    <title><![CDATA[Tatort: <Spezial>]]></title>
  </programme>
  <programme start="20261211201500 +0100" stop="20261211214500 +0100" channel="other"><title>X</title></programme>
  <programme start="kaputt" stop="20261211214500" channel="DasErste.de"><title>Y</title></programme>
  <programme start="20261211220000 +0100" stop="20261211210000 +0100" channel="DasErste.de"><title>Rückwärts</title></programme>
  <programme start="20261211220000 +0100" stop="20261211230000 +0100" channel="DasErste.de"></programme>
</tv>"#;

    #[test]
    fn parses_programmes_and_prefers_german() {
        let (p, stats) = collect(XML.as_bytes(), &["daserste.de"], 0, i64::MAX).unwrap();
        assert_eq!(p.len(), 2);
        assert_eq!(p[0].title, "Tagesschau");
        assert_eq!(p[0].description.as_deref(), Some("Nachrichten & Wetter ☺"));
        assert_eq!(p[0].start, parse_time("20261211190000 +0000").unwrap());
        assert_eq!(p[0].stop - p[0].start, 900);
        assert_eq!(p[1].title, "Tatort: <Spezial>");
        assert_eq!(p[1].channel_id, "daserste.de");
        assert_eq!(stats.invalid, 3, "kaputte Zeit, rückwärts, ohne Titel");
    }

    #[test]
    fn reports_channel_display_names() {
        let xml = r#"<tv><channel id="Das.Erste.de"><display-name lang="de">Das Erste</display-name><display-name>ARD</display-name></channel>
<channel id=""><display-name>Leer</display-name></channel><display-name>Ohne Kanal</display-name>
<programme start="20261211200000" stop="20261211210000" channel="x"><title>T</title></programme></tv>"#;
        let mut seen = Vec::new();
        parse_stream(io::Cursor::new(xml.as_bytes()), &|_| true, &mut |id, n| seen.push((id.to_string(), n.to_string())), 0, i64::MAX, &mut |_| true).unwrap();
        assert_eq!(seen, [("das.erste.de".to_string(), "Das Erste".to_string()), ("das.erste.de".into(), "ARD".into())]);
        // Viele Anzeigenamen pro Kanal: höchstens MAX_DISPLAY_NAMES.
        let many = format!("<tv><channel id=\"a\">{}</channel></tv>", "<display-name>N</display-name>".repeat(10_000));
        let mut n = 0;
        parse_stream(io::Cursor::new(many.into_bytes()), &|_| true, &mut |_, _| n += 1, 0, 1, &mut |_| true).unwrap();
        assert_eq!(n, MAX_DISPLAY_NAMES);
    }

    #[test]
    fn time_window_filters() {
        let from = parse_time("20261211191000 +0000").unwrap();
        let (p, _) = collect(XML.as_bytes(), &["daserste.de"], from, from + 60).unwrap();
        assert_eq!(p.len(), 1, "nur die Sendung, die das Fenster überlappt");
    }

    #[test]
    fn invalid_utf8_does_not_abort_whole_guide() {
        let mut xml = b"<tv><programme start=\"20261211200000\" stop=\"20261211210000\" channel=\"x\"><title>A\xff\xfeB</title></programme>".to_vec();
        xml.extend_from_slice(b"<programme start=\"20261211210000\" stop=\"20261211220000\" channel=\"x\"><title>Gut</title></programme></tv>");
        let r = collect(&xml, &["x"], 0, i64::MAX);
        let (p, _) = r.expect("ein kaputtes Zeichen darf nicht den ganzen Import kippen");
        assert_eq!(p.last().unwrap().title, "Gut");
        assert_eq!(p[0].title, "A\u{FFFD}\u{FFFD}B");
        // Mehrbyte-Zeichen über Blockgrenzen bleiben heil.
        let mut big = b"<tv><programme start=\"20261211200000\" stop=\"20261211210000\" channel=\"x\"><title>".to_vec();
        while big.len() < 64 * 1024 + 7 {
            big.extend_from_slice("ä".as_bytes());
        }
        big.extend_from_slice(b"</title></programme></tv>");
        let (p, _) = collect(&big, &["x"], 0, i64::MAX).unwrap();
        assert!(!p[0].title.contains('\u{FFFD}'));
    }

    /// RUSTSEC-2026-0194: viele Attribute in einem Tag dürfen nicht quadratisch Zeit kosten.
    #[test]
    fn many_attributes_are_fast() {
        let mut xml = String::from("<tv><programme ");
        let mut i = 0;
        while xml.len() < MAX_RUN - 100 {
            xml.push_str(&format!("a{i}=\"1\" "));
            i += 1;
        }
        xml.push_str("start=\"20261211200000\" stop=\"20261211210000\" channel=\"x\"><title>T</title></programme></tv>");
        let t = std::time::Instant::now();
        let _ = collect(xml.as_bytes(), &["x"], 0, i64::MAX);
        assert!(t.elapsed() < std::time::Duration::from_secs(5), "{:?}", t.elapsed());
    }

    #[test]
    fn time_parsing() {
        assert_eq!(parse_time("19700101000000 +0000"), Some(0));
        assert_eq!(parse_time("197001010100"), Some(3600));
        assert_eq!(parse_time("20000301000000 -0130"), Some(951_868_800 + 5400));
        assert_eq!(parse_time("20240229120000 +01:00"), Some(1_709_204_400));
        for bad in [
            "", "2026", "20261311000000", "20260230000000", "20230229000000", "20261211250000",
            "20261211000000 +9999", "20261211000000 x0100", "2026121100000a", "99999999999999 +0000", "20261211000000 +01",
        ] {
            assert_eq!(parse_time(bad), None, "{bad}");
        }
    }

    #[test]
    fn billion_laughs_and_xxe_are_not_expanded() {
        let bomb = r#"<?xml version="1.0"?>
<!DOCTYPE tv [
 <!ENTITY a "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa">
 <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
 <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;">
 <!ENTITY d "&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;">
 <!ENTITY xxe SYSTEM "file:///etc/passwd">
]>
<tv><programme start="20261211200000" stop="20261211210000" channel="x"><title>&d;&xxe;T</title></programme></tv>"#;
        let (p, _) = collect(bomb.as_bytes(), &["x"], 0, i64::MAX).unwrap();
        assert_eq!(p[0].title, "T");
    }

    #[test]
    fn huge_blocks_and_garbage_are_rejected() {
        let mut big = b"<tv><programme start=\"20261211200000\" stop=\"20261211210000\" channel=\"x\"><title>".to_vec();
        big.extend(std::iter::repeat_n(b'a', MAX_RUN + 10));
        assert!(matches!(collect(&big, &["x"], 0, i64::MAX), Err(EpgError::BlockTooLarge)));
        assert!(matches!(collect(b"#EXTM3U\nhttp://x", &["x"], 0, i64::MAX), Err(EpgError::NotXmltv)));
        assert!(collect(b"<tv><programme", &["x"], 0, i64::MAX).is_err());
        // Lange Beschreibungen werden gekürzt.
        let long = format!(
            "<tv><programme start=\"20261211200000\" stop=\"20261211210000\" channel=\"x\"><title>{}</title><desc>{}</desc></programme></tv>",
            "t".repeat(5000),
            "d".repeat(50_000)
        );
        let (p, _) = collect(long.as_bytes(), &["x"], 0, i64::MAX).unwrap();
        assert_eq!(p[0].title.len(), MAX_TITLE);
        assert_eq!(p[0].description.as_ref().unwrap().len(), MAX_DESC);
    }

    #[test]
    fn gzip_is_detected_and_bomb_limited_by_guard() {
        use flate2::{write::GzEncoder, Compression};
        use std::io::Write;
        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(XML.as_bytes()).unwrap();
        let (p, _) = collect(&enc.finish().unwrap(), &["daserste.de"], 0, i64::MAX).unwrap();
        assert_eq!(p.len(), 2);
        // 50 MB Nullbytes ohne Tags: Guard bricht nach 1 MB entpackt ab.
        let mut enc = GzEncoder::new(Vec::new(), Compression::best());
        enc.write_all(b"<tv>").unwrap();
        enc.write_all(&vec![0u8; 50 * 1024 * 1024]).unwrap();
        let gz = enc.finish().unwrap();
        assert!(gz.len() < 200 * 1024);
        assert!(matches!(collect(&gz, &["x"], 0, i64::MAX), Err(EpgError::BlockTooLarge)));
    }

    #[test]
    fn fuzz_time_and_parser_no_panic() {
        let mut state: u64 = 88172645463325252;
        let mut rnd = |n: usize| {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            (state % n.max(1) as u64) as usize
        };
        let alphabet = b"0123456789 +-:aZ";
        for _ in 0..100_000 {
            let s: String = (0..rnd(22)).map(|_| alphabet[rnd(alphabet.len())] as char).collect();
            if let Some(t) = parse_time(&s) {
                assert!((-86_400..=7_258_204_800 + 86_400).contains(&t), "{s}");
            }
        }
        let base = XML.as_bytes();
        for _ in 0..3_000 {
            let mut v = base.to_vec();
            for _ in 0..rnd(8) {
                if v.is_empty() {
                    break;
                }
                let i = rnd(v.len());
                match rnd(3) {
                    0 => v[i] = b"<>&;\"/ x\x00"[rnd(9)],
                    1 => {
                        v.remove(i);
                    }
                    _ => v.truncate(i),
                }
            }
            let _ = collect(&v, &["daserste.de"], 0, i64::MAX);
        }
    }
}
