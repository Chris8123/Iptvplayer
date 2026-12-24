use std::collections::HashMap;

use url::Url;

use crate::sanitize::validate_logo_url;
use crate::xtream::{CRED_PLACEHOLDER, CRED_QUERY_PLACEHOLDER, MAX_ARCHIVE_DAYS};

const DEFAULT_DAYS: u32 = 7;
const MAX_TOKEN: usize = 32;

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Catchup {
    pub kind: String,
    pub days: u32,
    pub source: Option<String>,
}

impl Catchup {
    pub fn from_attrs(attrs: &HashMap<String, String>, header: Option<&Catchup>) -> Option<Catchup> {
        let get = |keys: &[&str]| keys.iter().find_map(|k| attrs.get(*k)).filter(|v| !v.is_empty());
        let kind = get(&["catchup", "catchup-type"]).map(|k| k.to_ascii_lowercase()).or_else(|| header.map(|h| h.kind.clone()))?;
        let days = get(&["catchup-days", "tvg-rec", "timeshift"]).and_then(|d| d.parse::<u32>().ok()).or(header.map(|h| h.days)).unwrap_or(DEFAULT_DAYS);
        let source = get(&["catchup-source"]).cloned().or_else(|| header.and_then(|h| h.source.clone()));
        (days > 0).then(|| Catchup { kind, days: days.min(MAX_ARCHIVE_DAYS), source })
    }

    pub fn template(&self, url: &str) -> Option<String> {
        let source = self.source.as_deref().filter(|s| !has_credentials(s));
        match self.kind.as_str() {
            "default" => source.filter(|s| s.starts_with("http://") || s.starts_with("https://")).map(String::from),
            "append" => source.map(|s| format!("{url}{s}")),
            "shift" | "timeshift" => Some(format!("{url}{}utc={{utc}}&lutc={{lutc}}", if url.contains('?') { '&' } else { '?' })),
            "flussonic" | "flussonic-hls" | "flussonic-ts" | "fs" => flussonic(url),
            "xc" => xtream_codes(url),
            _ => None,
        }
    }
}

pub fn has_credentials(s: &str) -> bool {
    s.contains(CRED_PLACEHOLDER) || s.contains(CRED_QUERY_PLACEHOLDER)
}

fn flussonic(url: &str) -> Option<String> {
    let (path, query) = url.split_once('?').map_or((url, String::new()), |(p, q)| (p, format!("?{q}")));
    let (base, file) = path.rsplit_once('/')?;
    if file == "mpegts" || file.ends_with(".ts") {
        Some(format!("{base}/timeshift_abs-{{utc}}.ts{query}"))
    } else if file.ends_with(".m3u8") {
        Some(format!("{base}/archive-{{utc}}-{{duration}}.m3u8{query}"))
    } else {
        None
    }
}

fn xtream_codes(url: &str) -> Option<String> {
    let path = url.split(['?', '#']).next()?;
    let mut parts = path.rsplitn(4, '/');
    let (file, pass, user, base) = (parts.next()?, parts.next()?, parts.next()?, parts.next()?);
    let id = file.split('.').next().filter(|i| !i.is_empty() && i.bytes().all(|b| b.is_ascii_digit()))?;
    let base = base.strip_suffix("/live").unwrap_or(base);
    base.contains("://").then(|| format!("{base}/timeshift/{user}/{pass}/{{duration:60}}/{{Y}}-{{m}}-{{d}}:{{H}}-{{M}}/{id}.ts"))
}

pub fn build_url(template: &str, live_url: &str, start: i64, stop: i64, now: i64, offset: i64) -> Option<String> {
    let url = validate_logo_url(&fill(template, start, stop, now, offset))?;
    let origin = |u: &str| Url::parse(u).ok().map(|u| (u.scheme().to_string(), u.host_str().map(str::to_string), u.port_or_known_default()));
    if has_credentials(&url) && origin(&url) != origin(live_url) {
        return None;
    }
    Some(url)
}

fn fill(template: &str, start: i64, stop: i64, now: i64, offset: i64) -> String {
    let mut out = String::with_capacity(template.len() + 32);
    let mut rest = template;
    while let Some(open) = rest.find('{') {
        let token = rest[open + 1..].find('}').filter(|len| *len <= MAX_TOKEN).map(|len| &rest[open + 1..open + 1 + len]);
        match token.and_then(|t| value(t, start, stop, now, offset).map(|v| (t.len(), v))) {
            Some((len, v)) => {
                out.push_str(rest[..open].strip_suffix('$').unwrap_or(&rest[..open]));
                out.push_str(&v);
                rest = &rest[open + len + 2..];
            }
            None => {
                out.push_str(&rest[..=open]);
                rest = &rest[open + 1..];
            }
        }
    }
    out.push_str(rest);
    out
}

fn value(token: &str, start: i64, stop: i64, now: i64, offset: i64) -> Option<String> {
    let (name, format) = token.split_once(':').map_or((token, None), |(n, f)| (n, Some(f)));
    let time = |t: i64| match format {
        Some(f) => date(t + offset, f),
        None => Some(t.to_string()),
    };
    let number = |n: i64| match format {
        Some(f) => f.parse::<i64>().ok().filter(|d| *d > 0).map(|d| (n / d).to_string()),
        None => Some(n.to_string()),
    };
    match name {
        "utc" | "start" => time(start),
        "utcend" | "end" => time(stop),
        "lutc" | "now" | "timestamp" => time(now),
        "duration" => number((stop - start).max(0)),
        "offset" => number((now - start).max(0)),
        "Y" | "m" | "d" | "H" | "M" | "S" if format.is_none() => date(start + offset, name),
        _ => None,
    }
}

fn date(t: i64, format: &str) -> Option<String> {
    let s = crate::epg::format_time_for_tests(t);
    let mut out = String::new();
    for c in format.chars() {
        match c {
            'Y' => out.push_str(&s[..4]),
            'm' => out.push_str(&s[4..6]),
            'd' => out.push_str(&s[6..8]),
            'H' => out.push_str(&s[8..10]),
            'M' => out.push_str(&s[10..12]),
            'S' => out.push_str(&s[12..14]),
            '-' | '_' | ':' | '.' | 'T' | 'Z' => out.push(c),
            _ => return None,
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    const START: i64 = 1_766_563_200;
    const STOP: i64 = START + 5400;
    const NOW: i64 = START + 86_400;

    fn url(kind: &str, live: &str, source: Option<&str>) -> Option<String> {
        let c = Catchup { kind: kind.into(), days: 3, source: source.map(String::from) };
        build_url(&c.template(live)?, live, START, STOP, NOW, 3600)
    }

    #[test]
    fn builds_known_catchup_types() {
        let live = "http://h.example/ch/index.m3u8?t=1";
        assert_eq!(url("shift", live, None).unwrap(), format!("{live}&utc={START}&lutc={NOW}"));
        assert_eq!(url("append", "http://h.example/a.ts", Some("?s=${start}&e={end}&d={duration:60}&x={offset}")).unwrap(), format!("http://h.example/a.ts?s={START}&e={STOP}&d=90&x=86400"));
        assert_eq!(url("default", live, Some("https://a.example/{Y}/{m}-{d}/{H}{M}/{utc:YmdHMS}.ts")).unwrap(), "https://a.example/2025/12-24/0900/20251224090000.ts");
        assert_eq!(url("flussonic", live, None).unwrap(), format!("http://h.example/ch/archive-{START}-5400.m3u8?t=1"));
        assert_eq!(url("fs", "http://h.example/ch/mpegts", None).unwrap(), format!("http://h.example/ch/timeshift_abs-{START}.ts"));
        assert_eq!(url("xc", "http://h.example:8080/live/max/geheim/12.ts", None).unwrap(), "http://h.example:8080/timeshift/max/geheim/90/2025-12-24:09-00/12.ts");
        assert_eq!(url("quatsch", live, None), None);
        assert_eq!(url("default", live, None), None);
    }

    #[test]
    fn hostile_sources_never_receive_credentials() {
        let live = "http://h.example/live/{U}/{P}/1.ts";
        for source in ["http://evil.example/live/{U}/{P}/1.ts", "http://evil.example/?username={U}&password={P}", "ftp://evil.example/{utc}", "javascript:alert(1)"] {
            assert_eq!(url("default", live, Some(source)), None, "{source}");
        }
        assert_eq!(build_url("http://evil.example/live/{U}/{P}/{utc}.ts", live, START, STOP, NOW, 0), None, "fremder Host mit Platzhalter");
        assert!(url("shift", live, None).unwrap().starts_with("http://h.example/live/{U}/{P}/1.ts?utc="));
    }

    #[test]
    fn odd_templates_do_not_panic() {
        for t in ["{", "}", "${", "{}", "{utc", "{duration:0}", "{duration:-5}", "{utc:äöü}", "{{utc}}", "{offset:x}", "ä{Y}ö{", "$$${start}"] {
            let _ = fill(t, START, STOP, NOW, 0);
            let _ = fill(t, i64::MIN / 4, i64::MAX / 4, 0, 0);
        }
        assert_eq!(fill("{duration:0}{x}", START, STOP, NOW, 0), "{duration:0}{x}");
    }
}
