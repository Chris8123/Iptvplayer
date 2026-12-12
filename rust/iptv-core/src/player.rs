//! Logik für die Wiedergabe (Phase 2): Stream-URL freigeben, Redirects prüfen,
//! Kanalnummern auflösen und Einstellungen begrenzen.
//!
//! Die eigentliche Wiedergabe macht Media3/ExoPlayer in der App. Alles, was
//! Eingaben aus der Playlist oder vom Nutzer prüft, liegt hier.

use url::Url;

use crate::net::{is_local_target, redirect_target};
use crate::sanitize::{clean_text, validate_logo_url};
use crate::xtream::{Account, CRED_PLACEHOLDER, CRED_QUERY_PLACEHOLDER};
use crate::CoreError;

/// Grenzen für den Audio-Versatz (Lip-Sync) in Millisekunden.
pub const MAX_AUDIO_DELAY_MS: i32 = 5_000;
/// Höchstlänge für Header-Werte (User-Agent, Referer).
const MAX_HEADER_LEN: usize = 512;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct StreamSource {
    /// Abspielbare URL (mit Zugangsdaten). Nie loggen; zur Anzeige `redact_url`.
    pub url: String,
    /// HLS (`.m3u8`): adaptive Bitrate möglich. Sonst MPEG-TS/progressiv.
    pub is_hls: bool,
    pub user_agent: Option<String>,
    pub referrer: Option<String>,
}

/// Macht aus einer gespeicherten Sender-URL eine abspielbare Quelle.
///
/// Der Platzhalter `/{U}/{P}/` steht nur in URLs, in denen beim Import echte
/// Zugangsdaten standen: Playlist-Einträge, die ihn schon enthalten, verwirft
/// der Import. Eine Playlist kann so keine Zugangsdaten an fremde Server lenken.
#[uniffi::export]
pub fn prepare_stream(
    stored_url: String,
    playlist_url: String,
    user_agent: Option<String>,
    referrer: Option<String>,
) -> Result<StreamSource, CoreError> {
    let url = if stored_url.contains(CRED_PLACEHOLDER) || stored_url.contains(CRED_QUERY_PLACEHOLDER) {
        // Ohne Xtream-Zugang bliebe der Platzhalter stehen → sinnloser Abruf.
        Account::from_url(&playlist_url).ok_or(CoreError::InvalidUrl)?;
        crate::xtream::resolve_stream_url(stored_url, playlist_url)
    } else {
        stored_url
    };
    // Wiedergabe nur über HTTP(S); andere Protokolle (rtmp, udp, …) sind nicht eingebaut.
    let checked = validate_logo_url(&url).ok_or(CoreError::InvalidUrl)?;
    let parsed = Url::parse(&checked).map_err(|_| CoreError::InvalidUrl)?;
    // Kein Zugriff auf Dienste auf dem Gerät selbst (127.0.0.1, localhost, …).
    // Heimnetz-Adressen (192.168.x.x) bleiben erlaubt, z. B. für einen TV-Server.
    if is_local_target(&parsed) {
        return Err(CoreError::BlockedHost);
    }
    let path = parsed.path().to_ascii_lowercase();
    let is_hls = path.ends_with(".m3u8") || path.ends_with(".m3u");
    let header = |v: Option<String>| v.map(|s| clean_text(&s, MAX_HEADER_LEN)).filter(|s| !s.is_empty());
    let referrer = header(referrer).and_then(|r| validate_logo_url(&r));
    // Die normalisierte Form zurückgeben: So fragt der Player genau die Adresse
    // an, die hier geprüft wurde (kein Unterschied zwischen Rust- und OkHttp-Parser).
    Ok(StreamSource { url: parsed.into(), is_hls, user_agent: header(user_agent), referrer })
}

/// Prüft eine Weiterleitung während der Wiedergabe: nur http/https, kein
/// Wechsel von HTTPS auf HTTP (sonst gingen Zugangsdaten im Klartext raus) und
/// kein Sprung auf das Gerät selbst.
#[uniffi::export]
pub fn stream_redirect_allowed(from: String, to: String) -> bool {
    let Ok(current) = Url::parse(&from) else { return false };
    match redirect_target(&current, &to) {
        Ok(next) => !is_local_target(&next),
        Err(_) => false,
    }
}

/// Prüft jede Anfrage des Players (auch HLS-Segmente und Schlüssel, deren URLs
/// aus der Stream-Antwort stammen): nur http/https und nicht das Gerät selbst.
#[uniffi::export]
pub fn stream_url_allowed(url: String) -> bool {
    validate_logo_url(&url)
        .and_then(|u| Url::parse(&u).ok())
        .is_some_and(|u| !is_local_target(&u))
}

/// Fragt eine Stream-Adresse kurz an und prüft die ersten Bytes, ohne abzuspielen
/// (für Catch-up: Panels antworten bei falschem Format oder falscher Zeit oft mit
/// „200 OK“ und einer Textseite). Erfolg = MPEG-TS, HLS-Liste oder MP4. Der Fehler
/// beschreibt die Antwort ohne Zugangsdaten. Blockiert bis zu ~20 s: nicht im UI-Thread.
#[uniffi::export]
pub fn probe_stream(stored_url: String, playlist_url: String) -> Result<(), CoreError> {
    use std::io::Read;
    let secrets: Vec<String> = Account::from_url(&playlist_url)
        .map(|a| vec![a.username, a.password])
        .unwrap_or_default();
    let src = prepare_stream(stored_url, playlist_url, None, None)?;
    let limits = crate::net::FetchLimits {
        connect_timeout: std::time::Duration::from_secs(8),
        // Panels starten die Archiv-Wiedergabe teils erst nach einigen Sekunden.
        total_timeout: std::time::Duration::from_secs(20),
        block_local: true,
        ..Default::default()
    };
    let agent = crate::net::make_agent(&limits);
    let (reader, _) = crate::net::open(&agent, &src.url, &limits)?;
    // Höchstens 2 KB lesen; die Verbindung schließt beim Verlassen (Panels erlauben oft nur eine).
    let mut head = Vec::with_capacity(PROBE_BYTES);
    let read = reader.take(PROBE_BYTES as u64).read_to_end(&mut head);
    match media_kind(&head) {
        Some(_) => Ok(()),
        None if head.is_empty() && read.is_err() => {
            Err(CoreError::Vod { message: "Archiv: Server antwortet nicht rechtzeitig".into() })
        }
        None => Err(CoreError::Vod { message: describe_non_media(&head, &secrets) }),
    }
}

const PROBE_BYTES: usize = 2048;

/// Erkennt Videodaten am Anfang einer Antwort.
fn media_kind(head: &[u8]) -> Option<&'static str> {
    let text = String::from_utf8_lossy(&head[..head.len().min(64)]);
    let trimmed = text.trim_start_matches('\u{feff}').trim_start();
    if trimmed.starts_with("#EXTM3U") {
        return Some("hls");
    }
    // MPEG-TS: Sync-Byte 0x47 alle 188 Bytes (zweites prüfen, wenn schon da).
    if head.first() == Some(&0x47) && head.get(188).is_none_or(|b| *b == 0x47) && head.len() >= 4 {
        return Some("ts");
    }
    if head.get(4..8) == Some(b"ftyp") {
        return Some("mp4");
    }
    None
}

/// Kurze Beschreibung einer Antwort, die kein Video ist: Text ohne HTML-Tags und
/// Steuerzeichen, gekürzt; Benutzername/Passwort (falls vom Panel zurückgegeben) maskiert.
fn describe_non_media(head: &[u8], secrets: &[String]) -> String {
    if head.is_empty() {
        return "Archiv: Server lieferte keine Daten (Sendung oder Zeitzone passt nicht?)".into();
    }
    let mut in_tag = false;
    let mut text: String = String::from_utf8_lossy(head)
        .chars()
        .map(|c| match c {
            '<' => { in_tag = true; ' ' }
            '>' => { in_tag = false; ' ' }
            _ if in_tag || c.is_control() => ' ',
            _ => c,
        })
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    for s in secrets.iter().filter(|s| s.len() >= 2) {
        text = text.replace(s.as_str(), "***");
    }
    let text = clean_text(&text, 80);
    if text.is_empty() {
        "Archiv: Server lieferte kein Video".into()
    } else {
        format!("Archiv: Server lieferte kein Video („{text}“)")
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ChannelPosition {
    /// Index in der übergebenen Gruppenliste.
    pub group_index: u32,
    /// Index des Senders innerhalb der Gruppe.
    pub index: u32,
}

/// Löst eine eingetippte Kanalnummer (ab 1) auf. `counts` = Senderzahl je
/// sichtbarer Gruppe in Anzeigereihenfolge; die Nummern laufen durchgehend.
#[uniffi::export]
pub fn locate_channel_number(counts: Vec<u32>, number: u32) -> Option<ChannelPosition> {
    let mut rest = number.checked_sub(1)?;
    for (i, &c) in counts.iter().enumerate() {
        if rest < c {
            return Some(ChannelPosition { group_index: i as u32, index: rest });
        }
        rest -= c;
    }
    None
}

/// Begrenzt den Audio-Versatz auf ±[`MAX_AUDIO_DELAY_MS`].
#[uniffi::export]
pub fn clamp_audio_delay(ms: i32) -> i32 {
    ms.clamp(-MAX_AUDIO_DELAY_MS, MAX_AUDIO_DELAY_MS)
}

/// Wirksamer Versatz: global (für alle Sender) oder der des Senders/Titels.
#[uniffi::export]
pub fn effective_audio_delay(channel_ms: i32, global: crate::store::GlobalAudioDelay) -> i32 {
    clamp_audio_delay(if global.enabled { global.ms } else { channel_ms })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn probe_recognises_media_and_describes_errors() {
        let mut ts = vec![0u8; 376];
        ts[0] = 0x47;
        ts[188] = 0x47;
        assert_eq!(media_kind(&ts), Some("ts"));
        ts[188] = 0;
        assert_eq!(media_kind(&ts), None, "zweites Sync-Byte fehlt");
        assert_eq!(media_kind(b"\xef\xbb\xbf\n#EXTM3U\n#EXT-X-VERSION:3"), Some("hls"));
        assert_eq!(media_kind(b"\0\0\0\x18ftypmp42"), Some("mp4"));
        assert_eq!(media_kind(b"<html>Error</html>"), None);
        assert_eq!(media_kind(b""), None);
        let secrets = vec!["chris".to_string(), "geheim1".to_string()];
        let m = describe_non_media(b"<html><body>\x07Invalid user chris / geheim1</body></html>", &secrets);
        assert_eq!(m, "Archiv: Server lieferte kein Video („Invalid user *** / ***“)");
        assert!(describe_non_media(b"", &secrets).contains("keine Daten"));
        assert!(describe_non_media(&[b'x'; 2048], &[]).chars().count() < 140, "gekürzt");
    }

    #[test]
    fn effective_delay_prefers_global_when_enabled() {
        use crate::store::GlobalAudioDelay;
        assert_eq!(effective_audio_delay(120, GlobalAudioDelay { enabled: false, ms: -80 }), 120);
        assert_eq!(effective_audio_delay(120, GlobalAudioDelay { enabled: true, ms: -80 }), -80);
        assert_eq!(effective_audio_delay(0, GlobalAudioDelay { enabled: true, ms: i32::MAX }), MAX_AUDIO_DELAY_MS);
    }

    const PL: &str = "http://panel.example:8080/get.php?username=max&password=geheim&type=m3u_plus&output=ts";

    #[test]
    fn credentials_are_inserted() {
        let ok = prepare_stream("http://panel.example:8080/live/{U}/{P}/42.ts".into(), PL.into(), None, None).unwrap();
        assert_eq!(ok.url, "http://panel.example:8080/live/max/geheim/42.ts");
        assert!(!ok.is_hls);
        // Platzhalter ohne Xtream-Playlist: Fehler statt Abruf mit Platzhalter.
        assert!(prepare_stream("http://a.example/{U}/{P}/1.ts".into(), "http://a.example/list.m3u".into(), None, None).is_err());
    }

    #[test]
    fn rejects_bad_schemes_and_local_targets() {
        for bad in [
            "file:///data/data/de.iptvplayer.app/shared_prefs/secure_store.xml",
            "content://x/y",
            "rtmp://a.example/live",
            "http://127.0.0.1:8080/x.ts",
            "http://localhost/x.ts",
            "http://[::1]/x.ts",
            "http://169.254.169.254/latest/meta-data",
            "javascript:alert(1)",
            "http://a.example/\u{202E}x.ts",
        ] {
            assert!(prepare_stream(bad.into(), PL.into(), None, None).is_err(), "{bad}");
        }
        // Heimnetz ist erlaubt (eigener TV-Server).
        assert!(prepare_stream("http://192.168.1.10:9981/stream/1".into(), PL.into(), None, None).is_ok());
    }

    #[test]
    fn hls_detection_and_header_cleaning() {
        let s = prepare_stream(
            "https://cdn.example/live/index.M3U8?token=a".into(),
            PL.into(),
            Some("Agent\r\nX-Evil: 1".into()),
            Some("javascript:alert(1)".into()),
        )
        .unwrap();
        assert!(s.is_hls);
        assert_eq!(s.user_agent.as_deref(), Some("AgentX-Evil: 1"));
        assert_eq!(s.referrer, None);
        let long = "a".repeat(5000);
        let s = prepare_stream("http://a.example/1.ts".into(), PL.into(), Some(long), Some("https://r.example/".into())).unwrap();
        assert_eq!(s.user_agent.unwrap().len(), MAX_HEADER_LEN);
        assert_eq!(s.referrer.as_deref(), Some("https://r.example/"));
    }

    #[test]
    fn redirect_rules() {
        assert!(stream_redirect_allowed("http://a.example/1.ts".into(), "http://10.0.0.5:8000/x.ts".into()));
        assert!(stream_redirect_allowed("http://a.example/1.ts".into(), "https://b.example/x.ts".into()));
        assert!(stream_redirect_allowed("http://a.example/live/1.ts".into(), "/other/2.ts".into()));
        assert!(!stream_redirect_allowed("https://a.example/1.ts".into(), "http://b.example/x.ts".into()));
        assert!(!stream_redirect_allowed("http://a.example/1.ts".into(), "http://127.0.0.1/x".into()));
        assert!(!stream_redirect_allowed("http://a.example/1.ts".into(), "file:///etc/hosts".into()));
        assert!(!stream_redirect_allowed("kaputt".into(), "http://b.example/".into()));
    }

    #[test]
    fn every_request_is_checked() {
        assert!(stream_url_allowed("http://cdn.example/seg1.ts".into()));
        assert!(stream_url_allowed("http://192.168.0.5/seg1.ts".into()));
        assert!(!stream_url_allowed("http://127.0.0.1:5555/key".into()));
        assert!(!stream_url_allowed("http://[::ffff:127.0.0.1]/".into()));
        assert!(!stream_url_allowed("file:///sdcard/x".into()));
        assert!(!stream_url_allowed("".into()));
    }

    /// Einfacher Fuzz-Test: zufällige/zerstückelte Eingaben dürfen nie zu einer
    /// Panik führen und nie eine Nicht-HTTP(S)- oder lokale URL freigeben.
    #[test]
    fn fuzz_no_panic_and_only_http() {
        let seeds = [
            "http://panel.example:8080/live/{U}/{P}/42.ts", "https://a.example/x.m3u8?t=1", "file:///x",
            "http://[::1]:80/", "rtmp://x/y", "http://user:pw@h.example/{U}/{P}/", "%00", "http://\u{202E}x/",
        ];
        let alphabet: Vec<char> = "/:{}UP%[]@?#.\\ \n\0hxtps1é€\u{202E}".chars().collect();
        let mut state: u64 = 0x2545_F491_4F6C_DD1D;
        let mut rnd = |n: usize| {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            (state % n.max(1) as u64) as usize
        };
        for i in 0..50_000 {
            let mut s: Vec<char> = seeds[i % seeds.len()].chars().collect();
            for _ in 0..rnd(6) {
                let pos = rnd(s.len() + 1);
                match rnd(3) {
                    0 if pos < s.len() => {
                        s.remove(pos);
                    }
                    1 => s.insert(pos, alphabet[rnd(alphabet.len())]),
                    _ => s.truncate(pos),
                }
            }
            let u: String = s.into_iter().collect();
            if let Ok(src) = prepare_stream(u.clone(), PL.into(), Some(u.clone()), Some(u.clone())) {
                assert!(src.url.starts_with("http://") || src.url.starts_with("https://"), "{u}");
                assert!(stream_url_allowed(src.url.clone()), "{u}");
            }
            let _ = stream_redirect_allowed(u.clone(), u.clone());
            let counts = vec![rnd(10) as u32; rnd(4)];
            let _ = locate_channel_number(counts, rnd(50) as u32);
        }
    }

    #[test]
    fn channel_numbers() {
        let counts = vec![3, 0, 2];
        assert_eq!(locate_channel_number(counts.clone(), 0), None);
        assert_eq!(locate_channel_number(counts.clone(), 1), Some(ChannelPosition { group_index: 0, index: 0 }));
        assert_eq!(locate_channel_number(counts.clone(), 3), Some(ChannelPosition { group_index: 0, index: 2 }));
        assert_eq!(locate_channel_number(counts.clone(), 4), Some(ChannelPosition { group_index: 2, index: 0 }));
        assert_eq!(locate_channel_number(counts.clone(), 6), None);
        assert_eq!(locate_channel_number(counts.clone(), u32::MAX), None);
    }

    #[test]
    fn audio_delay_is_clamped() {
        assert_eq!(clamp_audio_delay(i32::MIN), -MAX_AUDIO_DELAY_MS);
        assert_eq!(clamp_audio_delay(120), 120);
        assert_eq!(clamp_audio_delay(i32::MAX), MAX_AUDIO_DELAY_MS);
    }
}
