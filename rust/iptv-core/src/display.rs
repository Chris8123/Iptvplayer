//! Aufbereitung von Sender- und Gruppennamen für die Anzeige.
//!
//! Anbieter-Listen schreiben Länderkennungen und Qualitätsangaben in den Namen
//! („|DE| 4K+ PAKET“, „DE - SKY NATURE 4K“). Für eine ruhige Liste werden sie
//! abgetrennt und von der App als kleine Kennzeichen gezeigt.

/// Höchstlänge der Eingabe (Namen sind beim Import schon begrenzt).
const MAX_INPUT: usize = 512;

/// Qualitäts-/Technik-Kennungen am Namensende (Großschreibung).
const QUALITY_TAGS: &[&str] = &[
    "8K", "4K", "UHD", "FHD", "HD", "SD", "HEVC", "H265", "H.265", "HDR", "50FPS", "60FPS", "RAW", "4K+",
];

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct DisplayName {
    /// Name ohne Länderpräfix und ohne Qualitätsangaben (nie leer, sonst Original).
    pub name: String,
    /// Länderkennung, z. B. `DE` (nur 2–3 Großbuchstaben).
    pub country: Option<String>,
    /// Qualitätsangaben in Originalreihenfolge, z. B. `["4K"]`.
    pub tags: Vec<String>,
}

fn is_country(s: &str) -> bool {
    (2..=3).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_uppercase())
}

/// Trennt ein Länderpräfix ab: `|DE| x`, `DE| x`, `DE - x`, `DE: x`, `[DE] x`.
fn split_country(s: &str) -> (Option<String>, &str) {
    let t = s.trim_start();
    // Mit umschließenden Zeichen: |DE|, [DE], (DE)
    for (open, close) in [('|', '|'), ('[', ']'), ('(', ')')] {
        if let Some(rest) = t.strip_prefix(open) {
            if let Some(end) = rest.find(close) {
                let code = rest[..end].trim();
                if is_country(code) {
                    return (Some(code.to_string()), rest[end + close.len_utf8()..].trim_start_matches([' ', '-', ':', '|']));
                }
            }
        }
    }
    // Ohne öffnendes Zeichen: DE| x, DE - x, DE: x
    let code_len = t.bytes().take_while(|b| b.is_ascii_uppercase()).count();
    if (2..=3).contains(&code_len) {
        let rest = &t[code_len..];
        let sep = rest.trim_start_matches(' ');
        // „ARD-alpha“ ist kein Präfix: Bindestrich nur mit Leerzeichen danach.
        if sep.starts_with(['|', ':']) || sep.starts_with("- ") {
            return (Some(t[..code_len].to_string()), sep.trim_start_matches(['|', '-', ':', ' ']));
        }
    }
    (None, t)
}

/// Bereitet einen Sender- oder Gruppennamen für die Anzeige auf.
#[uniffi::export]
pub fn display_name(raw: String) -> DisplayName {
    let raw: String = raw.chars().take(MAX_INPUT).collect();
    let (country, rest) = split_country(&raw);
    let mut words: Vec<&str> = rest.split_whitespace().collect();
    let mut tags = Vec::new();
    // Qualitätsangaben am Ende abtrennen, mindestens ein Wort bleibt stehen.
    while words.len() > 1 {
        let last = words[words.len() - 1].trim_matches(|c| c == '(' || c == ')' || c == '[' || c == ']');
        let upper = last.to_ascii_uppercase();
        if QUALITY_TAGS.contains(&upper.as_str()) {
            tags.insert(0, upper);
            words.pop();
        } else {
            break;
        }
    }
    let name = pretty_case(words.join(" ").trim_end_matches([' ', '-', '|', ':']));
    if name.is_empty() {
        return DisplayName { name: raw.trim().to_string(), country: None, tags: Vec::new() };
    }
    DisplayName { name, country, tags }
}

/// Kleine Wörter, die in Namen klein geschrieben werden (außer am Anfang).
const SMALL_WORDS: &[&str] = &["und", "der", "die", "das", "den", "dem", "des", "für", "von", "mit", "im", "am", "in", "auf", "zu", "and", "of", "the"];
/// Normale Wörter mit 3 Buchstaben (keine Abkürzungen): werden wie längere behandelt.
const WORDS3: &[&str] = &["SKY", "ONE", "TWO", "NEW", "NEU", "TOP", "FOX", "BOX", "MAX", "ALL", "BIG", "HOT", "POP"];
/// Marken mit mehr als 3 Buchstaben, die in Großbuchstaben bleiben.
const KEEP_UPPER: &[&str] = &["DMAX", "DAZN", "RTLZWEI", "RTLUP", "WDR", "NDR", "MDR", "SWR", "HBO", "MTV", "ESPN", "BBC", "CNN", "UEFA", "NBA", "NFL", "NHL", "UFC", "WWE"];

/// „SKY FILM UND SERIE“ → „Sky Film und Serie“: Namen, die komplett in Großbuchstaben
/// stehen, lesbarer schreiben. Kurze Wörter (≤ 3 Buchstaben: TV, RTL, ZDF), Wörter mit
/// Ziffern (SAT.1, PRO7) und bekannte Marken bleiben groß. Gemischt geschriebene Namen
/// („ProSieben“, „ARD-alpha“) bleiben unverändert.
pub fn pretty_case(name: &str) -> String {
    let letters = name.chars().filter(|c| c.is_alphabetic()).count();
    if letters < 4 || name.chars().any(char::is_lowercase) {
        return name.to_string();
    }
    let mut out = String::with_capacity(name.len());
    for (i, word) in name.split(' ').enumerate() {
        if i > 0 {
            out.push(' ');
        }
        let core: String = word.chars().filter(|c| c.is_alphabetic()).collect();
        let lower = word.to_lowercase();
        if SMALL_WORDS.contains(&lower.as_str()) && i > 0 {
            out.push_str(&lower);
        } else if (core.chars().count() <= 3 && !WORDS3.contains(&core.as_str())) || word.chars().any(|c| c.is_ascii_digit()) || KEEP_UPPER.contains(&word) {
            out.push_str(word);
        } else {
            let mut cs = lower.chars();
            if let Some(f) = cs.next() {
                out.extend(f.to_uppercase());
                out.push_str(cs.as_str());
            }
        }
    }
    // Groß/klein kann bei wenigen Zeichen die Länge ändern: dann lieber das Original.
    if out.len() > name.len() { name.to_string() } else { out }
}

/// Film-/Serientitel fürs Raster und die Detailseite: „DE-[4K] - Star Trek: Strange
/// New Worlds (2022) (US)“ → Name „Star Trek: Strange New Worlds“, Land „DE“, Tags
/// „4K“. Das Jahr steht ohnehin separat da; das Herkunftsland in Klammern entfällt.
#[uniffi::export]
pub fn vod_display_name(raw: String) -> DisplayName {
    let raw: String = raw.chars().take(MAX_INPUT).collect();
    let mut t = raw.trim();
    let mut country = None;
    let mut tags: Vec<String> = Vec::new();
    // Präfixe: „DE-“, „DE -“, „[4K]“, „|DE|“ … in beliebiger Folge (höchstens 4).
    for _ in 0..4 {
        let code_len = t.bytes().take_while(|b| b.is_ascii_uppercase()).count();
        if country.is_none() && (2..=3).contains(&code_len) && t[code_len..].trim_start().starts_with(['-', '|', ':']) {
            country = Some(t[..code_len].to_string());
            t = t[code_len..].trim_start().trim_start_matches(['-', '|', ':', ' ']);
            continue;
        }
        if let Some(rest) = t.strip_prefix(['[', '|', '(']) {
            if let Some(end) = rest.find([']', '|', ')']).filter(|&e| (1..=8).contains(&e)) {
                let code = rest[..end].trim().to_string();
                t = rest[end + 1..].trim_start_matches(['-', '|', ':', ' ']);
                if is_country(&code) && country.is_none() && !QUALITY_TAGS.contains(&code.as_str()) {
                    country = Some(code);
                } else if !code.is_empty() {
                    tags.push(code.to_ascii_uppercase());
                }
                continue;
            }
        }
        break;
    }
    // Endungen: „(2022)“, „(US)“, „[4K]“.
    for _ in 0..4 {
        let Some(open) = t.rfind(['(', '[']).filter(|_| t.ends_with([')', ']'])) else { break };
        let inner = t[open + 1..t.len() - 1].trim();
        let is_year = inner.len() == 4 && inner.bytes().all(|b| b.is_ascii_digit());
        let upper = inner.to_ascii_uppercase();
        if is_year || is_country(inner) {
            // nur weglassen
        } else if QUALITY_TAGS.contains(&upper.as_str()) {
            tags.push(upper);
        } else {
            break;
        }
        t = t[..open].trim_end();
    }
    let rest = display_name(t.to_string());
    let name = if rest.name.is_empty() { raw.trim().to_string() } else { rest.name };
    tags.extend(rest.tags);
    tags.dedup();
    DisplayName { name, country: country.or(rest.country), tags }
}

/// Folgentitel ohne Serienname: „DE - Westend Girl (2026) (DE) - S01E02 - Shibuya Dreams“
/// → „Shibuya Dreams“. Ohne verwertbaren Rest: „Folge {n}“.
pub fn episode_title(raw: &str, number: u32) -> String {
    let t = raw.trim();
    let b = t.as_bytes();
    let mut cut = None;
    for i in 0..b.len() {
        // Muster S<Ziffern>E<Ziffern> (Groß/klein egal), davor Anfang oder Nicht-Buchstabe.
        if (b[i] == b'S' || b[i] == b's') && (i == 0 || !b[i - 1].is_ascii_alphanumeric()) {
            let mut j = i + 1;
            while j < b.len() && b[j].is_ascii_digit() { j += 1; }
            if j > i + 1 && j < b.len() && (b[j] == b'E' || b[j] == b'e') {
                let mut k = j + 1;
                while k < b.len() && b[k].is_ascii_digit() { k += 1; }
                if k > j + 1 && (k == b.len() || !b[k].is_ascii_alphanumeric()) {
                    cut = Some(k);
                }
            }
        }
    }
    let rest = match cut {
        Some(k) => t[k..].trim_start_matches(['-', '–', ':', '|', ' ', '.']).trim(),
        None => t,
    };
    if rest.is_empty() { format!("Folge {number}") } else { rest.to_string() }
}

/// Trenner-Einträge der Anbieter („##### DE ALLGEMEINES #####“, „===== SPORT =====“):
/// keine Sender, werden beim Import übersprungen.
pub fn is_separator(name: &str) -> bool {
    let t = name.trim();
    let mut chars = t.chars();
    let Some(first) = chars.next() else { return false };
    matches!(first, '#' | '=' | '*' | '-' | '~' | '_' | '•' | '★' | '▬' | '█')
        && t.chars().take_while(|&c| c == first).count() >= 3
}

/// Vergleichsschlüssel für die EPG-Zuordnung über den Sendernamen:
/// „DE: Das Erste HD“, „Das Erste“ und „Das Erste.de“ ergeben alle `daserste`.
pub fn epg_name_key(raw: &str) -> String {
    let name = display_name(raw.to_string()).name;
    let mut n = name.trim();
    // Sprach-/Regionszusatz am Ende: „euronews (ger)“, „ZDF [DE]“.
    if let Some(i) = n.rfind([' ', '(', '[']).filter(|_| n.ends_with([')', ']'])) {
        let tail = &n[i..];
        if tail.len() <= 8 && i > 0 {
            n = n[..i].trim_end_matches([' ', '(', '[']);
        }
    }
    // XMLTV-Anzeigenamen mancher Quellen enden auf das Land („ZDF.de“).
    for suffix in [".de", ".at", ".ch"] {
        if n.len() > suffix.len() && n.to_ascii_lowercase().ends_with(suffix) {
            n = &n[..n.len() - suffix.len()];
        }
    }
    let mut key = String::with_capacity(n.len());
    for c in n.chars().flat_map(char::to_lowercase) {
        match c {
            'ä' => key.push_str("ae"),
            'ö' => key.push_str("oe"),
            'ü' => key.push_str("ue"),
            'ß' => key.push_str("ss"),
            c if c.is_alphanumeric() => key.push(c),
            _ => {}
        }
        if key.len() > 64 {
            break;
        }
    }
    // Übliche Kurzformen deutscher Sender.
    let alias = match key.as_str() {
        "ard" | "ardaserste" | "ard1" => "daserste",
        "pro7" => "prosieben",
        "pro7maxx" => "prosiebenmaxx",
        "kabel1" => "kabeleins",
        "rtl2" => "rtlzwei",
        "srtl" => "superrtl",
        "sat1" => "sat1",
        _ => return key,
    };
    alias.to_string()
}

/// Suchschlüssel: klein, Umlaute ausgeschrieben, nur Buchstaben/Ziffern (max. 128 Zeichen).
/// Enthält keine SQL-Platzhalter (`%`, `_`).
pub fn search_key(raw: &str) -> String {
    let mut key = String::new();
    for c in raw.chars().flat_map(char::to_lowercase) {
        match c {
            'ä' => key.push_str("ae"),
            'ö' => key.push_str("oe"),
            'ü' => key.push_str("ue"),
            'ß' => key.push_str("ss"),
            c if c.is_alphanumeric() => key.push(c),
            _ => {}
        }
        if key.len() >= 128 {
            break;
        }
    }
    key
}

/// Passt `text` zur Suche `query`? Gleiche Regeln wie die Datenbanksuche
/// (Groß/klein, Umlaute, Satzzeichen egal). Leere Suche passt immer.
#[uniffi::export]
pub fn search_matches(query: String, text: String) -> bool {
    let q = search_key(&query);
    q.is_empty() || search_key(&text).contains(&q)
}

/// Schlüssel, unter dem der Programmführer eines Senders gespeichert wird:
/// die `tvg-id` oder, wenn keine da ist, `~` + Namensschlüssel.
pub fn epg_key(tvg_id: Option<String>, name: &str) -> Option<String> {
    match tvg_id.filter(|t| !t.trim().is_empty()) {
        Some(t) => Some(t),
        None => {
            let k = epg_name_key(name);
            (!k.is_empty()).then(|| format!("~{k}"))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn search_matches_like_the_database() {
        assert!(search_matches("ÄRZTE".into(), "Die Ärzte – Live".into()));
        assert!(search_matches("".into(), "x".into()));
        assert!(!search_matches("pate".into(), "Dark".into()));
    }

    #[test]
    fn epg_name_keys() {
        for (a, b) in [
            ("DE: Das Erste HD", "Das Erste"),
            ("|DE| ZDFNEO UHD", "ZDFneo"),
            ("DE - PHOENIX HD", "PHOENIX"),
            ("ARD", "Das Erste.de"),
            ("PRO 7 HD", "ProSieben"),
            ("DE: SAT.1 FHD", "SAT.1"),
            ("Allgäu TV", "Allgaeu TV.de"),
            ("WELT", "WELT"),
            ("DE: EURONEWS", "euronews (ger)"),
            ("ZDF [DE]", "ZDF"),
        ] {
            assert_eq!(epg_name_key(a), epg_name_key(b), "{a} / {b}");
        }
        assert_ne!(epg_name_key("WELT"), epg_name_key("Welt der Wunder TV"));
        assert_eq!(epg_key(None, "DE: ZDF HD").as_deref(), Some("~zdf"));
        assert_eq!(epg_key(Some("ZDF.de".into()), "x").as_deref(), Some("ZDF.de"));
        assert_eq!(epg_key(Some(" ".into()), "###"), None);
        assert!(epg_name_key(&"A".repeat(10_000)).len() <= 70);
    }

    #[test]
    fn separators() {
        for s in ["##### DE ALLGEMEINES #####", "=====SPORT=====", "*** VIP ***", "-----", " ### x"] {
            assert!(is_separator(s), "{s}");
        }
        for s in ["# 1 Sender", "|DE| Sport", "DAS ERSTE HD", "--x", "", "#"] {
            assert!(!is_separator(s), "{s}");
        }
    }

    fn d(s: &str) -> DisplayName {
        display_name(s.into())
    }

    #[test]
    fn splits_country_and_quality() {
        assert_eq!(d("DE - SKY NATURE 4K"), DisplayName { name: "Sky Nature".into(), country: Some("DE".into()), tags: vec!["4K".into()] });
        assert_eq!(d("|DE| 4K+ PAKET"), DisplayName { name: "4K+ Paket".into(), country: Some("DE".into()), tags: vec![] });
        assert_eq!(d("DE| ALLGEMEINES").name, "Allgemeines");
        assert_eq!(d("[UK] BBC One HD (HEVC)"), DisplayName { name: "BBC One".into(), country: Some("UK".into()), tags: vec!["HD".into(), "HEVC".into()] });
        assert_eq!(d("DE: Das Erste UHD").tags, vec!["UHD"]);
        assert_eq!(d("Das Erste").country, None);
    }

    #[test]
    fn never_returns_empty_or_mangles_normal_names() {
        assert_eq!(d("4K").name, "4K");
        assert_eq!(d("DE - ").name, "DE -");
        assert_eq!(d("").name, "");
        assert_eq!(d("ZDF").name, "ZDF"); // 3 Großbuchstaben ohne Trennzeichen = kein Länderpräfix
        assert_eq!(d("ARD-alpha").name, "ARD-alpha");
        assert_eq!(d("ProSieben").name, "ProSieben");
        assert_eq!(d("|DE"), DisplayName { name: "|DE".into(), country: None, tags: vec![] });
    }

    #[test]
    fn pretty_case_for_shouting_names() {
        assert_eq!(pretty_case("SKY FILM UND SERIE"), "Sky Film und Serie");
        assert_eq!(pretty_case("RTL CRIME"), "RTL Crime");
        assert_eq!(pretty_case("ROMANCE TV"), "Romance TV");
        assert_eq!(pretty_case("SAT.1 GOLD"), "SAT.1 Gold");
        assert_eq!(pretty_case("DMAX"), "DMAX");
        assert_eq!(pretty_case("NETFLIX [ES]"), "Netflix [ES]");
        assert_eq!(pretty_case("SPORT DEUTSCHLAND PPV"), "Sport Deutschland PPV");
        assert_eq!(pretty_case("ÄRZTE IM EINSATZ"), "Ärzte im Einsatz");
        assert_eq!(pretty_case("ProSieben MAXX"), "ProSieben MAXX");
        assert_eq!(pretty_case("ZDF"), "ZDF");
        assert_eq!(pretty_case("İİİİ"), "İİİİ"); // Länge würde wachsen → Original
    }

    #[test]
    fn vod_titles_and_episodes() {
        let v = vod_display_name("DE-[4K] - Star Trek: Strange New Worlds (2022) (US)".into());
        assert_eq!((v.name.as_str(), v.country.as_deref(), v.tags.clone()), ("Star Trek: Strange New Worlds", Some("DE"), vec!["4K".to_string()]));
        let v = vod_display_name("DE - Westend Girl (2026) (DE)".into());
        assert_eq!((v.name.as_str(), v.country.as_deref()), ("Westend Girl", Some("DE")));
        assert_eq!(vod_display_name("Ray Donovan (2013) (US)".into()).name, "Ray Donovan");
        assert_eq!(vod_display_name("Der Pate".into()).name, "Der Pate");
        assert_eq!(vod_display_name("(2022)".into()).name, "(2022)");
        assert_eq!(vod_display_name("[".into()).name, "[");
        assert_eq!(episode_title("DE - Westend Girl (2026) (DE) - S01E02 - Shibuya Dreams", 2), "Shibuya Dreams");
        assert_eq!(episode_title("DE-[4K] - Star Trek: SNW (2022) (US) - S03E01 - Hegemonie (2)", 1), "Hegemonie (2)");
        assert_eq!(episode_title("Dark - S01E01", 1), "Folge 1");
        assert_eq!(episode_title("Pilot", 1), "Pilot");
        assert_eq!(episode_title("Classic S1E2: Rückkehr", 2), "Rückkehr");
        assert_eq!(episode_title("Sse - S", 3), "Sse - S");
    }

    #[test]
    fn fuzz_no_panic() {
        let parts = ["|", "DE", " ", "-", "4K", "é", "[", "]", "€", "x", ":", "(", "HD"];
        let mut state: u32 = 12345;
        for _ in 0..50_000 {
            let mut s = String::new();
            for _ in 0..(state % 8) {
                state = state.wrapping_mul(1_103_515_245).wrapping_add(12345);
                s.push_str(parts[(state >> 16) as usize % parts.len()]);
            }
            state = state.wrapping_mul(1_103_515_245).wrapping_add(12345);
            let _ = vod_display_name(s.clone());
            let _ = episode_title(&s, 1);
            let r = display_name(s.clone());
            assert!(!r.name.is_empty() || s.trim().is_empty(), "{s:?}");
        }
        let long = "DE - ".to_string() + &"a".repeat(100_000);
        assert!(display_name(long).name.len() <= MAX_INPUT);
    }
}
