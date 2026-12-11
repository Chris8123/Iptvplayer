#![no_main]
use iptv_core::sanitize::{redact_url, validate_stream_url};
use libfuzzer_sys::fuzz_target;

const SECRET_KEYS: &[&str] = &["username", "user", "password", "pass", "pwd", "token", "key", "auth", "apikey", "api_key"];

fuzz_target!(|s: &str| {
    let _ = validate_stream_url(s);
    let r = redact_url(s);
    // Invariante: Die redigierte URL enthält keine Zugangsdaten mehr –
    // weder in der Userinfo noch in den bekannten Query-Parametern.
    if let Ok(u) = url::Url::parse(&r) {
        assert!(u.username().is_empty() || u.username() == "***", "Benutzer: {r}");
        assert!(matches!(u.password(), None | Some("***")), "Passwort: {r}");
        for (k, v) in u.query_pairs() {
            if SECRET_KEYS.contains(&k.to_ascii_lowercase().as_str()) {
                assert_eq!(v, "***", "Query {k}: {r}");
            }
        }
    }
});
