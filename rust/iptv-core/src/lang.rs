use std::sync::atomic::{AtomicBool, Ordering};

static ENGLISH: AtomicBool = AtomicBool::new(false);

pub fn set_english(on: bool) {
    ENGLISH.store(on, Ordering::Relaxed);
}

pub fn is_english() -> bool {
    ENGLISH.load(Ordering::Relaxed)
}

fn pick<'a>(english: bool, de: &'a str, en: &'a str) -> &'a str {
    if english { en } else { de }
}

pub fn t(de: &str, en: &str) -> String {
    pick(is_english(), de, en).to_string()
}

fn is_english_code(code: &str) -> bool {
    !code.trim().to_ascii_lowercase().starts_with("de")
}

#[uniffi::export]
pub fn set_language(code: String) {
    set_english(is_english_code(&code));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn switches_language() {
        assert_eq!(pick(false, "Hallo", "Hello"), "Hallo");
        assert_eq!(pick(true, "Hallo", "Hello"), "Hello");
        assert!(!is_english_code("de-AT"));
        assert!(!is_english_code(" DE "));
        assert!(is_english_code("en"));
        assert!(is_english_code("fr"));
    }
}
