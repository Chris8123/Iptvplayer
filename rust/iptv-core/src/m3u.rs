//! M3U/M3U8-Playlist-Parser (Extended M3U mit IPTV-Attributen).
//!
//! Reiner Parser ohne I/O. Alle Eingaben gelten als nicht vertrauenswürdig:
//! Größen sind begrenzt, Steuerzeichen werden entfernt und nur erlaubte
//! URL-Schemes werden übernommen.

use std::collections::HashMap;
use std::io::BufRead;

use crate::sanitize::{clean_text, validate_logo_url, validate_stream_url};

/// Obergrenzen gegen Speicher-/CPU-Erschöpfung durch präparierte Listen.
#[derive(Debug, Clone, Copy)]
pub struct Limits {
    /// Maximale Länge einer Zeile in Bytes; längere Zeilen werden verworfen.
    pub max_line_len: usize,
    /// Maximale Anzahl Kanäle; danach wird abgeschnitten (`truncated = true`).
    pub max_channels: usize,
    /// Maximale Anzahl unterschiedlicher Gruppen.
    pub max_groups: usize,
    /// Maximale Anzahl EPG-URLs aus dem Header.
    pub max_epg_urls: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            max_line_len: 64 * 1024,
            max_channels: 300_000,
            max_groups: 20_000,
            max_epg_urls: 16,
        }
    }
}

pub const MAX_NAME_LEN: usize = 512;
pub const MAX_GROUP_LEN: usize = 256;
pub const MAX_ATTR_LEN: usize = 2048;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Channel {
    pub name: String,
    pub url: String,
    pub group: Option<String>,
    pub tvg_id: Option<String>,
    pub tvg_name: Option<String>,
    pub logo: Option<String>,
    pub user_agent: Option<String>,
    pub referrer: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Group {
    /// `None` = Kanäle ohne Gruppe.
    pub name: Option<String>,
    pub channel_count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Playlist {
    pub epg_urls: Vec<String>,
    /// Gruppen in Reihenfolge ihres ersten Auftretens.
    pub groups: Vec<Group>,
    pub channels: Vec<Channel>,
    /// Einträge, die wegen ungültiger/unsicherer Daten verworfen wurden.
    pub skipped_entries: u32,
    /// `true`, wenn die Liste wegen `max_channels` abgeschnitten wurde.
    pub truncated: bool,
}

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum ParseError {
    #[error("Die Daten sind keine M3U-Playlist")]
    NotAPlaylist,
}

#[derive(Default)]
struct PendingInfo {
    name: Option<String>,
    attrs: HashMap<String, String>,
    extgrp: Option<String>,
    user_agent: Option<String>,
    referrer: Option<String>,
}

/// Fehler beim streamenden Parsen: Formatfehler oder Lesefehler der Quelle.
#[derive(Debug)]
pub enum StreamError {
    Parse(ParseError),
    Io(std::io::Error),
}

pub fn parse(input: &[u8], limits: &Limits) -> Result<Playlist, ParseError> {
    parse_reader(input, limits).map_err(|e| match e {
        StreamError::Parse(p) => p,
        // Lesen aus einem Slice kann nicht fehlschlagen.
        StreamError::Io(_) => unreachable!(),
    })
}

/// Liest die nächste Zeile (ohne `\n`) nach `buf`. Zeilen über `max` Bytes werden
/// nicht gepuffert, sondern nur überlesen (Rückgabe `Some(true)`), damit eine
/// präparierte Riesenzeile keinen Speicher frisst. `None` = Ende der Daten.
fn next_line<R: BufRead>(r: &mut R, buf: &mut Vec<u8>, max: usize) -> std::io::Result<Option<bool>> {
    buf.clear();
    let mut too_long = false;
    let mut any = false;
    loop {
        let chunk = match r.fill_buf() {
            Ok(c) => c,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        if chunk.is_empty() {
            return Ok(any.then_some(too_long));
        }
        any = true;
        let nl = chunk.iter().position(|&b| b == b'\n');
        let part = &chunk[..nl.unwrap_or(chunk.len())];
        if !too_long {
            if buf.len() + part.len() > max {
                too_long = true;
                buf.clear();
            } else {
                buf.extend_from_slice(part);
            }
        }
        let used = nl.map_or(chunk.len(), |p| p + 1);
        r.consume(used);
        if nl.is_some() {
            return Ok(Some(too_long));
        }
    }
}

/// Parst eine Playlist zeilenweise aus `reader`, ohne sie komplett im Speicher
/// zu halten. Bei Erreichen von `max_channels` wird das Lesen abgebrochen.
pub fn parse_reader<R: BufRead>(reader: R, limits: &Limits) -> Result<Playlist, StreamError> {
    let mut channels: Vec<Channel> = Vec::new();
    let mut pl = parse_stream(reader, limits, |c| {
        channels.push(c);
        true
    })?;
    pl.channels = channels;
    Ok(pl)
}

/// Wie [`parse_reader`], gibt aber jeden Kanal sofort an `sink` weiter statt ihn
/// zu sammeln (z. B. direkt in die Datenbank). Gibt `sink` `false` zurück, wird
/// abgebrochen (`truncated = true`). Das Ergebnis enthält keine Kanäle.
pub fn parse_stream<R: BufRead, F: FnMut(Channel) -> bool>(
    mut reader: R,
    limits: &Limits,
    mut sink: F,
) -> Result<Playlist, StreamError> {
    let mut count: usize = 0;
    let mut buf: Vec<u8> = Vec::new();
    let mut first_line = true;

    let mut saw_header = false;
    let mut saw_extinf = false;
    let mut epg_urls: Vec<String> = Vec::new();
    let mut group_index: HashMap<Option<String>, usize> = HashMap::new();
    let mut groups: Vec<Group> = Vec::new();
    let mut skipped: u32 = 0;
    let mut truncated = false;
    let mut pending: Option<PendingInfo> = None;
    let mut first_content_line = true;

    while let Some(too_long) = next_line(&mut reader, &mut buf, limits.max_line_len).map_err(StreamError::Io)? {
        let raw: &[u8] = if first_line { buf.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(&buf) } else { &buf };
        first_line = false;
        if too_long {
            // Überlange Zeile: zugehörigen Eintrag verwerfen.
            if pending.take().is_some() || !raw.starts_with(b"#") {
                skipped = skipped.saturating_add(1);
            }
            first_content_line = false;
            continue;
        }
        let line = String::from_utf8_lossy(raw);
        let line = line.trim();
        if line.is_empty() {
            continue;
        }

        if first_content_line {
            first_content_line = false;
            if let Some(rest) = strip_prefix_ci(line, "#EXTM3U") {
                saw_header = true;
                let attrs = parse_attributes(rest).0;
                for key in ["url-tvg", "x-tvg-url"] {
                    if let Some(v) = attrs.get(key) {
                        for u in v.split(',') {
                            if epg_urls.len() >= limits.max_epg_urls {
                                break;
                            }
                            if let Some(u) = validate_logo_url(u.trim()) {
                                if !epg_urls.contains(&u) {
                                    epg_urls.push(u);
                                }
                            }
                        }
                    }
                }
                continue;
            }
        }

        if let Some(rest) = strip_prefix_ci(line, "#EXTINF:") {
            saw_extinf = true;
            if pending.is_some() {
                // Vorheriges #EXTINF ohne URL.
                skipped = skipped.saturating_add(1);
            }
            pending = Some(parse_extinf(rest));
            continue;
        }
        if let Some(rest) = strip_prefix_ci(line, "#EXTGRP:") {
            if let Some(p) = pending.as_mut() {
                p.extgrp = non_empty(clean_text(rest, MAX_GROUP_LEN));
            }
            continue;
        }
        if let Some(rest) = strip_prefix_ci(line, "#EXTVLCOPT:") {
            if let Some(p) = pending.as_mut() {
                if let Some((k, v)) = rest.split_once('=') {
                    let v = non_empty(clean_text(v, MAX_ATTR_LEN));
                    match k.trim().to_ascii_lowercase().as_str() {
                        "http-user-agent" => p.user_agent = v,
                        "http-referrer" | "http-referer" => p.referrer = v,
                        _ => {}
                    }
                }
            }
            continue;
        }
        if line.starts_with('#') {
            continue; // Andere Kommentare/Direktiven (#KODIPROP, #EXT-X-…) ignorieren.
        }

        // URL-Zeile
        let info = pending.take().unwrap_or_default();
        let Some(url) = validate_stream_url(line) else {
            skipped = skipped.saturating_add(1);
            continue;
        };
        if count >= limits.max_channels {
            truncated = true;
            break;
        }

        let mut attrs = info.attrs;
        let group = attrs
            .remove("group-title")
            .map(|g| clean_text(&g, MAX_GROUP_LEN))
            .and_then(non_empty)
            .or(info.extgrp);
        let tvg_name = attrs
            .remove("tvg-name")
            .map(|v| clean_text(&v, MAX_NAME_LEN))
            .and_then(non_empty);
        let name = info
            .name
            .or_else(|| tvg_name.clone())
            .unwrap_or_else(|| fallback_name(&url));

        let group_slot = match group_index.get(&group) {
            Some(&i) => i,
            None => {
                if groups.len() >= limits.max_groups {
                    skipped = skipped.saturating_add(1);
                    continue;
                }
                groups.push(Group { name: group.clone(), channel_count: 0 });
                group_index.insert(group.clone(), groups.len() - 1);
                groups.len() - 1
            }
        };
        groups[group_slot].channel_count = groups[group_slot].channel_count.saturating_add(1);

        let channel = Channel {
            name,
            url,
            group,
            tvg_id: attrs
                .remove("tvg-id")
                .map(|v| clean_text(&v, MAX_ATTR_LEN))
                .and_then(non_empty),
            tvg_name,
            logo: attrs.remove("tvg-logo").and_then(|v| validate_logo_url(&v)),
            user_agent: info.user_agent.or_else(|| {
                attrs
                    .remove("user-agent")
                    .map(|v| clean_text(&v, MAX_ATTR_LEN))
                    .and_then(non_empty)
            }),
            referrer: info.referrer,
        };
        count += 1;
        if !sink(channel) {
            truncated = true;
            break;
        }
    }
    if pending.is_some() {
        skipped = skipped.saturating_add(1);
    }

    if !saw_header && !saw_extinf && count == 0 {
        return Err(StreamError::Parse(ParseError::NotAPlaylist));
    }

    Ok(Playlist { epg_urls, groups, channels: Vec::new(), skipped_entries: skipped, truncated })
}

fn strip_prefix_ci<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    let head = s.get(..prefix.len())?;
    head.eq_ignore_ascii_case(prefix).then(|| &s[prefix.len()..])
}

fn non_empty(s: String) -> Option<String> {
    (!s.is_empty()).then_some(s)
}

fn fallback_name(url: &str) -> String {
    let tail = url
        .split(['?', '#'])
        .next()
        .unwrap_or(url)
        .trim_end_matches('/')
        .rsplit('/')
        .next()
        .unwrap_or(url);
    let n = clean_text(tail, MAX_NAME_LEN);
    if n.is_empty() { "Unbenannt".to_string() } else { n }
}

/// `#EXTINF:` bereits entfernt. Format: `<dauer> key="wert" key2=wert2,Titel`
fn parse_extinf(rest: &str) -> PendingInfo {
    // Dauer überspringen (bis Leerzeichen oder Komma).
    let after_dur = rest
        .find(|c: char| c.is_whitespace() || c == ',')
        .map(|i| &rest[i..])
        .unwrap_or("");
    let (attrs, title) = parse_attributes(after_dur);
    PendingInfo {
        name: title.map(|t| clean_text(t, MAX_NAME_LEN)).and_then(non_empty),
        attrs,
        ..Default::default()
    }
}

/// Liest `key="wert"`-Paare bis zum ersten Komma außerhalb von Anführungszeichen.
/// Liefert die Attribute (Schlüssel klein geschrieben, erster gewinnt) und den Titel.
/// Läuft in O(n) über die Eingabe.
fn parse_attributes(s: &str) -> (HashMap<String, String>, Option<&str>) {
    let mut attrs = HashMap::new();
    let b = s.as_bytes();
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b',' => return (attrs, Some(&s[i + 1..])),
            c if c.is_ascii_whitespace() => i += 1,
            _ => {
                let key_start = i;
                while i < b.len() && b[i] != b'=' && b[i] != b',' && !b[i].is_ascii_whitespace() {
                    i += 1;
                }
                let key = &s[key_start..i];
                if i >= b.len() || b[i] != b'=' {
                    continue; // Schlüssel ohne Wert: ignorieren.
                }
                i += 1; // '='
                let value = if i < b.len() && (b[i] == b'"' || b[i] == b'\'') {
                    let q = b[i];
                    i += 1;
                    let vs = i;
                    while i < b.len() && b[i] != q {
                        i += 1;
                    }
                    let v = &s[vs..i];
                    if i < b.len() {
                        i += 1; // schließendes Anführungszeichen
                    }
                    v
                } else {
                    let vs = i;
                    while i < b.len() && b[i] != b',' && !b[i].is_ascii_whitespace() {
                        i += 1;
                    }
                    &s[vs..i]
                };
                let key = key.to_ascii_lowercase();
                if !key.is_empty() && attrs.len() < 64 {
                    attrs.entry(key).or_insert_with(|| clean_text(value, MAX_ATTR_LEN));
                }
            }
        }
    }
    (attrs, None)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(s: &str) -> Playlist {
        parse(s.as_bytes(), &Limits::default()).unwrap()
    }

    #[test]
    fn parses_typical_iptv_list() {
        let pl = p(concat!(
            "#EXTM3U url-tvg=\"http://epg.example/guide.xml.gz\"\n",
            "#EXTINF:-1 tvg-id=\"das.erste\" tvg-name=\"Das Erste HD\" tvg-logo=\"https://logo.example/ard.png\" group-title=\"Deutschland\",Das Erste HD\n",
            "http://provider.example/live/u/p/1.ts\n",
            "#EXTINF:-1 tvg-id=\"zdf\" group-title=\"Deutschland\",ZDF, HD\n",
            "http://provider.example/live/u/p/2.ts\n",
            "#EXTINF:-1 group-title=\"Sport\",Sport 1\n",
            "#EXTVLCOPT:http-user-agent=MyAgent/1.0\n",
            "#EXTVLCOPT:http-referrer=https://ref.example/\n",
            "https://provider.example/live/3.m3u8\n",
        ));
        assert_eq!(pl.epg_urls, vec!["http://epg.example/guide.xml.gz"]);
        assert_eq!(pl.channels.len(), 3);
        assert_eq!(pl.channels[0].name, "Das Erste HD");
        assert_eq!(pl.channels[0].tvg_id.as_deref(), Some("das.erste"));
        assert_eq!(pl.channels[0].logo.as_deref(), Some("https://logo.example/ard.png"));
        assert_eq!(pl.channels[1].name, "ZDF, HD"); // Komma im Titel
        assert_eq!(pl.channels[2].user_agent.as_deref(), Some("MyAgent/1.0"));
        assert_eq!(pl.channels[2].referrer.as_deref(), Some("https://ref.example/"));
        assert_eq!(
            pl.groups,
            vec![
                Group { name: Some("Deutschland".into()), channel_count: 2 },
                Group { name: Some("Sport".into()), channel_count: 1 },
            ]
        );
        assert_eq!(pl.skipped_entries, 0);
        assert!(!pl.truncated);
    }

    #[test]
    fn handles_bom_crlf_and_comma_in_quoted_attr() {
        let pl = p("\u{FEFF}#EXTM3U\r\n#EXTINF:-1 group-title=\"News, Info\",N24\r\nhttp://a.example/1\r\n");
        assert_eq!(pl.channels[0].group.as_deref(), Some("News, Info"));
        assert_eq!(pl.channels[0].name, "N24");
        assert_eq!(pl.channels[0].url, "http://a.example/1");
    }

    #[test]
    fn extgrp_and_missing_group() {
        let pl = p("#EXTM3U\n#EXTINF:-1,A\n#EXTGRP:Filme\nhttp://a.example/1\n#EXTINF:-1,B\nhttp://a.example/2\n");
        assert_eq!(pl.channels[0].group.as_deref(), Some("Filme"));
        assert_eq!(pl.channels[1].group, None);
        assert_eq!(pl.groups.len(), 2);
    }

    #[test]
    fn plain_m3u_without_extinf() {
        let pl = p("http://a.example/live/kanal1.ts\nhttp://a.example/live/kanal2.ts\n");
        assert_eq!(pl.channels.len(), 2);
        assert_eq!(pl.channels[0].name, "kanal1.ts");
    }

    #[test]
    fn rejects_html_error_page() {
        let r = parse(b"<html><body>403 Forbidden</body></html>", &Limits::default());
        assert_eq!(r, Err(ParseError::NotAPlaylist));
        assert_eq!(parse(b"", &Limits::default()), Err(ParseError::NotAPlaylist));
    }

    #[test]
    fn rejects_dangerous_schemes() {
        let pl = p(concat!(
            "#EXTM3U\n",
            "#EXTINF:-1,Datei\nfile:///data/data/app/shared_prefs/x.xml\n",
            "#EXTINF:-1,Content\ncontent://com.android.contacts/contacts\n",
            "#EXTINF:-1,JS\njavascript:alert(1)\n",
            "#EXTINF:-1,Intent\nintent://scan/#Intent;scheme=zxing;end\n",
            "#EXTINF:-1,Data\ndata:text/html,<script>\n",
            "#EXTINF:-1,OK\nhttps://ok.example/1.m3u8\n",
        ));
        assert_eq!(pl.channels.len(), 1);
        assert_eq!(pl.channels[0].name, "OK");
        assert_eq!(pl.skipped_entries, 5);
    }

    #[test]
    fn logo_only_http_https() {
        let pl = p("#EXTM3U\n#EXTINF:-1 tvg-logo=\"file:///etc/passwd\",X\nhttp://a.example/1\n");
        assert_eq!(pl.channels[0].logo, None);
    }

    #[test]
    fn strips_control_and_bidi_chars() {
        let pl = p("#EXTM3U\n#EXTINF:-1,Evil\u{202E}gpj.exe\u{0007}\u{001b}[31m\nhttp://a.example/1\n");
        assert_eq!(pl.channels[0].name, "Evilgpj.exe[31m");
    }

    #[test]
    fn long_line_is_skipped() {
        let limits = Limits { max_line_len: 100, ..Limits::default() };
        let long = format!("#EXTINF:-1,{}\nhttp://a.example/1\n", "x".repeat(200));
        let input = format!("#EXTM3U\n{long}#EXTINF:-1,Kurz\nhttp://a.example/2\n");
        let pl = parse(input.as_bytes(), &limits).unwrap();
        // EXTINF-Zeile verworfen → URL ohne Info wird mit Fallback-Namen übernommen
        assert_eq!(pl.channels.len(), 2);
        assert_eq!(pl.channels[1].name, "Kurz");
        let input = format!("#EXTM3U\n#EXTINF:-1,A\nhttp://a.example/{}\n", "y".repeat(200));
        let pl = parse(input.as_bytes(), &limits).unwrap();
        assert_eq!(pl.channels.len(), 0);
        assert_eq!(pl.skipped_entries, 1);
    }

    #[test]
    fn giant_line_is_not_buffered() {
        // 20 MB ohne Zeilenumbruch: darf nicht im Zeilenpuffer landen.
        let data = vec![b'x'; 20 * 1024 * 1024];
        let mut r = std::io::BufReader::new(&data[..]);
        let mut buf = Vec::new();
        assert_eq!(next_line(&mut r, &mut buf, 1000).unwrap(), Some(true));
        assert!(buf.capacity() < 16 * 1024, "Puffer {}", buf.capacity());
        assert_eq!(next_line(&mut r, &mut buf, 1000).unwrap(), None);
    }

    #[test]
    fn crlf_and_missing_final_newline() {
        let pl = parse(b"\xEF\xBB\xBF#EXTM3U\r\n#EXTINF:-1,A\r\nhttp://a.example/1", &Limits::default()).unwrap();
        assert_eq!(pl.channels.len(), 1);
        assert_eq!(pl.channels[0].name, "A");
    }

    #[test]
    fn truncates_at_channel_limit() {
        let limits = Limits { max_channels: 2, ..Limits::default() };
        let input = "#EXTM3U\nhttp://a.example/1\nhttp://a.example/2\nhttp://a.example/3\n";
        let pl = parse(input.as_bytes(), &limits).unwrap();
        assert_eq!(pl.channels.len(), 2);
        assert!(pl.truncated);
    }

    #[test]
    fn group_limit() {
        let limits = Limits { max_groups: 1, ..Limits::default() };
        let input = "#EXTM3U\n#EXTINF:-1 group-title=\"A\",1\nhttp://a.example/1\n#EXTINF:-1 group-title=\"B\",2\nhttp://a.example/2\n";
        let pl = parse(input.as_bytes(), &limits).unwrap();
        assert_eq!(pl.channels.len(), 1);
        assert_eq!(pl.skipped_entries, 1);
    }

    #[test]
    fn invalid_utf8_is_lossy_not_panicking() {
        let input = b"#EXTM3U\n#EXTINF:-1,Caf\xE9\nhttp://a.example/1\n";
        let pl = parse(input, &Limits::default()).unwrap();
        assert_eq!(pl.channels[0].name, "Caf\u{FFFD}");
    }

    #[test]
    fn unterminated_quote_and_garbage_attrs() {
        let pl = p("#EXTM3U\n#EXTINF:-1 tvg-id=\"abc group-title=x ===,,,\nhttp://a.example/1\n");
        assert_eq!(pl.channels.len(), 1);
        let pl = p("#EXTM3U\n#EXTINF:\nhttp://a.example/1\n#EXTINF:-1 =\"\" a= b,\nhttp://a.example/2\n");
        assert_eq!(pl.channels.len(), 2);
    }

    #[test]
    fn header_epg_multiple_and_invalid() {
        let pl = p("#EXTM3U x-tvg-url=\"http://a.example/e1.xml,  javascript:x ,https://b.example/e2.xml\"\n");
        assert_eq!(pl.epg_urls, vec!["http://a.example/e1.xml", "https://b.example/e2.xml"]);
    }

    #[test]
    fn duplicate_attr_first_wins() {
        let pl = p("#EXTM3U\n#EXTINF:-1 group-title=\"A\" group-title=\"B\",X\nhttp://a.example/1\n");
        assert_eq!(pl.channels[0].group.as_deref(), Some("A"));
    }

    #[test]
    fn large_list_is_linear() {
        let mut s = String::from("#EXTM3U\n");
        for i in 0..100_000 {
            s.push_str(&format!("#EXTINF:-1 tvg-id=\"c{i}\" group-title=\"G{}\",Kanal {i}\nhttp://a.example/{i}.ts\n", i % 50));
        }
        let t = std::time::Instant::now();
        let pl = p(&s);
        assert_eq!(pl.channels.len(), 100_000);
        assert_eq!(pl.groups.len(), 50);
        assert!(t.elapsed().as_secs() < 5, "Parser zu langsam: {:?}", t.elapsed());
    }
}
