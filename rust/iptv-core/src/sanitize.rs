//! Validierung von URLs und Bereinigung von Texten aus nicht vertrauenswürdigen Quellen.

use url::Url;

pub const MAX_URL_LEN: usize = 8 * 1024;

/// Schemes, die als Stream-Quelle erlaubt sind. Alles andere (file:, content:,
/// javascript:, data:, intent:, …) wird verworfen, damit eine Playlist den
/// Player nicht auf lokale Dateien oder fremde Content-Provider lenken kann.
const STREAM_SCHEMES: &[&str] = &["http", "https", "rtsp", "rtmp", "rtmps", "udp", "rtp"];

/// Entfernt Steuerzeichen (C0/C1, DEL) und Unicode-Bidi-Steuerzeichen, die
/// zum Verschleiern von Namen genutzt werden können, und kürzt auf `max_chars`.
pub fn clean_text(s: &str, max_chars: usize) -> String {
    s.chars()
        .filter(|&c| !is_forbidden_char(c))
        .take(max_chars)
        .collect::<String>()
        .trim()
        .to_string()
}

fn is_forbidden_char(c: char) -> bool {
    c.is_control()
        || matches!(c,
            '\u{200E}' | '\u{200F}'              // LRM/RLM
            | '\u{202A}'..='\u{202E}'            // Embedding/Override
            | '\u{2066}'..='\u{2069}'            // Isolates
            | '\u{FEFF}')
}

fn validate_with(raw: &str, schemes: &[&str]) -> Option<String> {
    let raw = raw.trim();
    if raw.is_empty() || raw.len() > MAX_URL_LEN || raw.chars().any(is_forbidden_char) {
        return None;
    }
    let url = Url::parse(raw).ok()?;
    if !schemes.contains(&url.scheme()) {
        return None;
    }
    // Ohne Host ist keine der erlaubten Quellen sinnvoll.
    url.host_str().filter(|h| !h.is_empty())?;
    // Original-String zurückgeben (nicht normalisiert), damit z. B. Token-Signaturen
    // in der Query exakt erhalten bleiben.
    Some(raw.to_string())
}

pub fn validate_stream_url(raw: &str) -> Option<String> {
    validate_with(raw, STREAM_SCHEMES)
}

/// Für Logos, EPG und Playlist-Downloads: nur HTTP(S).
pub fn validate_logo_url(raw: &str) -> Option<String> {
    validate_with(raw, &["http", "https"])
}

/// Ersetzt Zugangsdaten in einer URL (Userinfo und typische Query-Parameter
/// wie `username`/`password`) durch `***`, damit sie nicht in Logs oder
/// Fehlermeldungen landen.
pub fn redact_url(raw: &str) -> String {
    let Ok(mut url) = Url::parse(raw.trim()) else {
        return "<ungültige URL>".to_string();
    };
    if !url.username().is_empty() {
        let _ = url.set_username("***");
    }
    if url.password().is_some() {
        let _ = url.set_password(Some("***"));
    }
    if url.query().is_some() {
        let pairs: Vec<(String, String)> = url
            .query_pairs()
            .map(|(k, v)| {
                let secret = matches!(
                    k.to_ascii_lowercase().as_str(),
                    "username" | "user" | "password" | "pass" | "pwd" | "token" | "key" | "auth" | "apikey" | "api_key"
                );
                (k.into_owned(), if secret { "***".to_string() } else { v.into_owned() })
            })
            .collect();
        url.query_pairs_mut().clear().extend_pairs(pairs);
    }
    url.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stream_schemes() {
        assert!(validate_stream_url("http://a.example/x.ts").is_some());
        assert!(validate_stream_url("HTTPS://a.example/x.m3u8").is_some());
        assert!(validate_stream_url("rtsp://a.example/s").is_some());
        assert!(validate_stream_url("udp://@239.0.0.1:1234").is_some());
        for bad in [
            "file:///etc/passwd",
            "content://x/y",
            "javascript:alert(1)",
            "data:text/plain,hi",
            "intent://x#Intent;end",
            "ftp://a.example/x",
            "http://",
            "/relative/path.ts",
            "http://a.example/\u{202E}x",
            "http://a.example/a\u{0000}b",
        ] {
            assert!(validate_stream_url(bad).is_none(), "sollte abgelehnt werden: {bad:?}");
        }
        assert!(validate_stream_url(&format!("http://a.example/{}", "a".repeat(MAX_URL_LEN))).is_none());
    }

    #[test]
    fn logo_only_http() {
        assert!(validate_logo_url("rtsp://a.example/x").is_none());
        assert!(validate_logo_url("https://a.example/x.png").is_some());
    }

    #[test]
    fn keeps_original_url() {
        let u = "http://a.example/x.ts?token=AbC%2Fdef&x=1";
        assert_eq!(validate_stream_url(u).as_deref(), Some(u));
    }

    #[test]
    fn redacts_credentials() {
        let r = redact_url("http://user:secret@host.example:8080/get.php?username=chris&password=geheim&type=m3u_plus");
        assert!(!r.contains("secret") && !r.contains("chris") && !r.contains("geheim"), "{r}");
        assert!(r.contains("type=m3u_plus"));
        assert_eq!(redact_url("kein url"), "<ungültige URL>");
    }
}
