#![no_main]
use iptv_core::m3u::{parse, Limits, MAX_ATTR_LEN, MAX_GROUP_LEN, MAX_NAME_LEN};
use iptv_core::sanitize::validate_stream_url;
use libfuzzer_sys::fuzz_target;

fn clean(s: &str) -> bool {
    !s.chars().any(|c| c.is_control() || ('\u{202A}'..='\u{202E}').contains(&c))
}

fuzz_target!(|data: &[u8]| {
    let limits = Limits { max_channels: 1000, max_groups: 100, ..Limits::default() };
    let Ok(pl) = parse(data, &limits) else { return };
    assert!(pl.channels.len() <= 1000);
    assert!(pl.groups.len() <= 100);
    let sum: u64 = pl.groups.iter().map(|g| g.channel_count as u64).sum();
    assert_eq!(sum, pl.channels.len() as u64);
    for c in &pl.channels {
        // Invarianten: nur erlaubte Schemes, keine Steuerzeichen, Längen begrenzt.
        assert!(validate_stream_url(&c.url).is_some(), "unsichere URL: {:?}", c.url);
        assert!(!c.name.is_empty() && c.name.chars().count() <= MAX_NAME_LEN && clean(&c.name));
        if let Some(g) = &c.group { assert!(g.chars().count() <= MAX_GROUP_LEN && clean(g)); }
        if let Some(l) = &c.logo { assert!(l.starts_with("http://") || l.starts_with("https://") || l.to_ascii_lowercase().starts_with("http")); }
        for v in [&c.tvg_id, &c.user_agent, &c.referrer].into_iter().flatten() {
            assert!(v.chars().count() <= MAX_ATTR_LEN && clean(v));
        }
    }
});
