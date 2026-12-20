use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::thread;

use iptv_core::update::{check_with, download_with, Source, UpdateInfo, UpdateProgress};
use sha2::{Digest, Sha256};

type Handler = Arc<dyn Fn(&str, u16) -> Vec<u8> + Send + Sync>;

fn server(handler: Handler) -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            let h = handler.clone();
            thread::spawn(move || {
                let mut buf = [0u8; 4096];
                let n = s.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let path = req.split_whitespace().nth(1).unwrap_or("/").to_string();
                let _ = s.write_all(&h(&path, port));
            });
        }
    });
    port
}

fn ok(body: &[u8]) -> Vec<u8> {
    let mut r = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len()).into_bytes();
    r.extend_from_slice(body);
    r
}

fn redirect(loc: &str) -> Vec<u8> {
    format!("HTTP/1.1 302 Found\r\nLocation: {loc}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").into_bytes()
}

fn not_found() -> Vec<u8> {
    b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec()
}

fn src(port: u16) -> Source {
    Source {
        api_url: format!("http://127.0.0.1:{port}/api"),
        asset_prefix: format!("http://127.0.0.1:{port}/dl/"),
        allowed_hosts: vec!["127.0.0.1".into()],
        require_https: false,
    }
}

fn hex(data: &[u8]) -> String {
    Sha256::digest(data).iter().map(|b| format!("{b:02x}")).collect()
}

const APK: &[u8] = b"PK\x03\x04 fake apk content for tests";

fn release_json(port: u16, tag: &str, apk_url: Option<String>, sha: bool, extra: &str) -> String {
    let apk_url = apk_url.unwrap_or_else(|| format!("http://127.0.0.1:{port}/dl/{tag}/iptv-player.apk"));
    let mut assets = vec![format!(
        r#"{{"name":"iptv-player.apk","browser_download_url":"{apk_url}","size":{}}}"#,
        APK.len()
    )];
    if sha {
        assets.push(format!(
            r#"{{"name":"iptv-player.apk.sha256","browser_download_url":"http://127.0.0.1:{port}/dl/{tag}/iptv-player.apk.sha256","size":90}}"#
        ));
    }
    format!(r#"{{"tag_name":"{tag}","body":"Neu:\r\n- Update-Funktion\u202e","assets":[{}]{extra}}}"#, assets.join(","))
}

fn github_like(tag: &'static str, apk: &'static [u8], sha_of: &'static [u8]) -> u16 {
    server(Arc::new(move |p, port| match p {
        "/api" => ok(release_json(port, tag, None, true, "").as_bytes()),
        p if p.ends_with(".sha256") => ok(format!("{}  iptv-player.apk\n", hex(sha_of)).as_bytes()),
        p if p.ends_with(".apk") => redirect(&format!("http://127.0.0.1:{port}/cdn/blob")),
        "/cdn/blob" => ok(apk),
        _ => not_found(),
    }))
}

struct Count(AtomicU64);
impl UpdateProgress for Count {
    fn on_progress(&self, done: u64, _total: u64) -> bool {
        self.0.store(done, Ordering::SeqCst);
        true
    }
}

fn tmp(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("iptv-update-test-{}-{name}", std::process::id()));
    std::fs::create_dir_all(&d).unwrap();
    d.join("update.apk")
}

#[test]
fn finds_newer_release_and_downloads_verified_apk() {
    let port = github_like("v0.8.0", APK, APK);
    let info = check_with(&src(port), "0.7.1").unwrap().expect("Update erwartet");
    assert_eq!(info.version, "0.8.0");
    assert_eq!(info.sha256, hex(APK));
    assert!(!info.notes.contains('\u{202e}') && !info.notes.contains('\r'), "{:?}", info.notes);
    let dest = tmp("ok");
    let c = Count(AtomicU64::new(0));
    download_with(&src(port), &info, &dest, &c).unwrap();
    assert_eq!(std::fs::read(&dest).unwrap(), APK);
    assert_eq!(c.0.load(Ordering::SeqCst), APK.len() as u64);
}

#[test]
fn versioned_apk_is_preferred_over_fixed_name_copy() {
    let port = server(Arc::new(move |p, port| match p {
        "/api" => ok(format!(
            r#"{{"tag_name":"v0.8.0","assets":[
            {{"name":"fernvio-latest.apk","browser_download_url":"http://127.0.0.1:{port}/dl/v0.8.0/fernvio-latest.apk","size":{n}}},
            {{"name":"iptv-player-0.8.0.apk","browser_download_url":"http://127.0.0.1:{port}/dl/v0.8.0/iptv-player-0.8.0.apk","size":{n}}},
            {{"name":"fernvio-latest.apk.sha256","browser_download_url":"http://127.0.0.1:{port}/dl/v0.8.0/fernvio-latest.apk.sha256","size":90}},
            {{"name":"iptv-player-0.8.0.apk.sha256","browser_download_url":"http://127.0.0.1:{port}/dl/v0.8.0/iptv-player-0.8.0.apk.sha256","size":90}}]}}"#,
            n = APK.len()
        )
        .as_bytes()),
        p if p.ends_with("iptv-player-0.8.0.apk.sha256") => ok(format!("{}  iptv-player-0.8.0.apk\n", hex(APK)).as_bytes()),
        _ => not_found(),
    }));
    let info = check_with(&src(port), "0.7.1").unwrap().unwrap();
    assert!(info.apk_url.ends_with("/iptv-player-0.8.0.apk"), "{}", info.apk_url);
}

#[test]
fn same_or_older_version_is_no_update() {
    let port = github_like("v0.7.1", APK, APK);
    assert_eq!(check_with(&src(port), "0.7.1").unwrap(), None);
    assert_eq!(check_with(&src(port), "0.8.0").unwrap(), None, "Downgrade darf nicht angeboten werden");
}

#[test]
fn prerelease_and_draft_are_ignored() {
    for extra in [r#","prerelease":true"#, r#","draft":true"#] {
        let port = server(Arc::new(move |p, port| match p {
            "/api" => ok(release_json(port, "v9.0.0", None, true, extra).as_bytes()),
            _ => not_found(),
        }));
        assert_eq!(check_with(&src(port), "0.7.1").unwrap(), None);
    }
}

#[test]
fn manipulated_apk_is_rejected_and_deleted() {
    let port = github_like("v0.8.0", b"PK\x03\x04 fake apk content for testZ", APK);
    let info = check_with(&src(port), "0.7.1").unwrap().unwrap();
    let dest = tmp("evil");
    let e = download_with(&src(port), &info, &dest, &Count(AtomicU64::new(0))).unwrap_err();
    assert!(e.to_string().contains("Prüfsumme"), "{e}");
    assert!(!dest.exists() && !dest.with_extension("part").exists());
}

#[test]
fn missing_checksum_blocks_update() {
    let port = server(Arc::new(|p, port| match p {
        "/api" => ok(release_json(port, "v0.8.0", None, false, "").as_bytes()),
        _ => not_found(),
    }));
    let e = check_with(&src(port), "0.7.1").unwrap_err();
    assert!(e.to_string().contains(".sha256"), "{e}");
}

#[test]
fn apk_from_foreign_repo_or_release_is_ignored() {
    for url in [
        "https://evil.example/iptv-player.apk".to_string(),
        "http://127.0.0.1:{port}/dl/v0.0.1/iptv-player.apk".to_string(),
    ] {
        let port = server(Arc::new(move |p, port| match p {
            "/api" => ok(release_json(port, "v0.8.0", Some(url.replace("{port}", &port.to_string())), true, "").as_bytes()),
            _ => not_found(),
        }));
        let e = check_with(&src(port), "0.7.1").unwrap_err();
        assert!(e.to_string().contains("keine APK"), "{e}");
    }
}

#[test]
fn redirect_to_foreign_host_is_blocked() {
    let port = server(Arc::new(|p, port| match p {
        "/api" => ok(release_json(port, "v0.8.0", None, true, "").as_bytes()),
        p if p.ends_with(".sha256") => ok(format!("{}  iptv-player.apk\n", hex(APK)).as_bytes()),

        p if p.ends_with(".apk") => redirect(&format!("http://localhost:{port}/cdn/blob")),
        _ => ok(APK),
    }));
    let info = check_with(&src(port), "0.7.1").unwrap().unwrap();
    let dest = tmp("redir");
    let e = download_with(&src(port), &info, &dest, &Count(AtomicU64::new(0))).unwrap_err();
    assert!(e.to_string().contains("fremdem Server"), "{e}");
    assert!(!dest.exists());
}

#[test]
fn tampered_info_from_app_is_rechecked() {
    let port = github_like("v0.8.0", APK, APK);
    let good = check_with(&src(port), "0.7.1").unwrap().unwrap();
    let dest = tmp("tamper");
    let c = Count(AtomicU64::new(0));
    let cases = [
        UpdateInfo { apk_url: "https://evil.example/x.apk".into(), ..good.clone() },
        UpdateInfo { apk_url: format!("http://127.0.0.1:{port}/dl/../../etc/passwd"), ..good.clone() },
        UpdateInfo { apk_url: format!("http://127.0.0.1:{port}/dl/v0.8.0/../../anderes/repo/evil.apk"), ..good.clone() },
        UpdateInfo { apk_url: format!("{}?x=.apk", good.apk_url), ..good.clone() },
        UpdateInfo { sha256: "abc".into(), ..good.clone() },
        UpdateInfo { sha256: "g".repeat(64), ..good.clone() },
        UpdateInfo { apk_size: 0, ..good.clone() },
        UpdateInfo { apk_size: u64::MAX, ..good.clone() },
    ];
    for info in cases {
        assert!(download_with(&src(port), &info, &dest, &c).is_err(), "{info:?}");
        assert!(!dest.exists());
    }
}

#[test]
fn oversized_download_is_cut_off() {
    let port = server(Arc::new(|p, port| match p {
        "/api" => ok(release_json(port, "v0.8.0", None, true, "").as_bytes()),
        p if p.ends_with(".sha256") => ok(format!("{}  iptv-player.apk\n", hex(APK)).as_bytes()),
        _ => {
            let mut r = b"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".to_vec();
            r.extend(std::iter::repeat_n(b'A', 1_000_000));
            r
        }
    }));
    let info = check_with(&src(port), "0.7.1").unwrap().unwrap();
    let dest = tmp("big");
    assert!(download_with(&src(port), &info, &dest, &Count(AtomicU64::new(0))).is_err());
    assert!(!dest.exists() && !dest.with_extension("part").exists());
}

#[test]
fn huge_or_broken_api_answers_fail_cleanly() {
    let port = server(Arc::new(|p, _| match p {
        "/api" => ok(&vec![b'['; 2 * 1024 * 1024]),
        _ => not_found(),
    }));
    assert!(check_with(&src(port), "0.7.1").is_err());
    let port = server(Arc::new(|p, _| match p {
        "/api" => ok(br#"{"tag_name":"v0.8.0/../../x","assets":[]}"#),
        _ => not_found(),
    }));
    assert!(check_with(&src(port), "0.7.1").unwrap_err().to_string().contains("Versionsnummer"));
    let port = server(Arc::new(|_, _| b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".to_vec()));
    assert!(check_with(&src(port), "0.7.1").unwrap_err().to_string().contains("Abfragegrenze"));
}

#[test]
fn cancel_removes_partial_file() {
    struct Cancel;
    impl UpdateProgress for Cancel {
        fn on_progress(&self, _: u64, _: u64) -> bool {
            false
        }
    }
    let port = github_like("v0.8.0", APK, APK);
    let info = check_with(&src(port), "0.7.1").unwrap().unwrap();
    let dest = tmp("cancel");
    assert!(download_with(&src(port), &info, &dest, &Cancel).is_err());
    assert!(!dest.exists() && !dest.with_extension("part").exists());
}

#[test]
#[ignore]
fn live_github() {
    println!("{:?}", iptv_core::update::check_for_update("0.0.1".into()));
}
