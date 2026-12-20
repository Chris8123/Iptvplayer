use iptv_core::smb::{smb_list, smb_read, smb_test, smb_write, SmbTarget};

fn target() -> Option<SmbTarget> {
    let host = std::env::var("FERNVIO_SMB_HOST").ok()?;
    Some(SmbTarget {
        host,
        port: std::env::var("FERNVIO_SMB_PORT").ok()?.parse().ok()?,
        share: std::env::var("FERNVIO_SMB_SHARE").ok()?,
        folder: std::env::var("FERNVIO_SMB_FOLDER").unwrap_or_default(),
        username: std::env::var("FERNVIO_SMB_USER").ok()?,
        password: std::env::var("FERNVIO_SMB_PASS").ok()?,
        domain: String::new(),
    })
}

#[test]
#[ignore]
fn write_list_read_roundtrip_against_real_samba() {
    let t = target().expect("FERNVIO_SMB_* nicht gesetzt");
    smb_test(t.clone()).unwrap();
    let data: Vec<u8> = (0..300_000u32).map(|i| (i % 251) as u8).collect();
    smb_write(t.clone(), "fernvio-test-1.fvbak".into(), data.clone()).unwrap();
    smb_write(t.clone(), "fernvio-test-2.fvbak".into(), vec![1, 2, 3]).unwrap();
    let list = smb_list(t.clone()).unwrap();
    let names: Vec<_> = list.iter().map(|f| f.name.as_str()).collect();
    assert_eq!(names, ["fernvio-test-2.fvbak", "fernvio-test-1.fvbak"]);
    assert_eq!(list[1].size, 300_000);
    assert_eq!(smb_read(t.clone(), "fernvio-test-1.fvbak".into()).unwrap(), data);
    smb_write(t.clone(), "fernvio-test-1.fvbak".into(), vec![9; 10]).unwrap();
    assert_eq!(smb_read(t, "fernvio-test-1.fvbak".into()).unwrap(), vec![9; 10]);
}

#[test]
#[ignore]
fn wrong_password_wrong_share_and_unreachable_are_clean_errors() {
    let t = target().expect("FERNVIO_SMB_* nicht gesetzt");
    let mut bad = t.clone();
    bad.password = "qx7-wrong-pw".into();
    let e = smb_test(bad).unwrap_err().to_string();
    assert!(!e.contains("qx7-wrong-pw"), "Passwort im Fehlertext: {e}");
    assert!(e.len() < 200 && !e.contains('\u{1b}'), "Fehlertext zu lang oder mit Steuerzeichen: {e}");
    let mut bad = t.clone();
    bad.share = "gibtsnicht".into();
    assert!(smb_test(bad).is_err());
    let mut bad = t.clone();
    bad.port = 1;
    assert!(smb_test(bad).is_err());
    let mut bad = t.clone();
    bad.password = String::new();
    assert!(smb_test(bad).is_err());
}

#[test]
fn input_validation_without_server() {
    let base = SmbTarget { host: "127.0.0.1".into(), port: 1, share: "s".into(), folder: String::new(), username: "u".into(), password: "p".into(), domain: String::new() };
    for (host, share, folder) in [
        ("", "s", ""),
        ("a b", "s", ""),
        ("h\\x", "s", ""),
        ("127.0.0.1", "", ""),
        ("127.0.0.1", "IPC$", ""),
        ("127.0.0.1", "a/b", ""),
        ("127.0.0.1", "s", "../etc"),
        ("127.0.0.1", "s", "a/./b"),
        ("127.0.0.1", "s", "a\\..\\b"),
        ("127.0.0.1", "s", "a:b"),
    ] {
        let t = SmbTarget { host: host.into(), share: share.into(), folder: folder.into(), ..base.clone() };
        assert!(smb_test(t).is_err(), "{host:?} {share:?} {folder:?} wurde akzeptiert");
    }
    for host in ["8.8.8.8", "127.0.0.1", "1.1.1.1", "172.32.0.1", "0.0.0.0"] {
        let t = SmbTarget { host: host.into(), ..base.clone() };
        let started = std::time::Instant::now();
        assert!(smb_test(t).is_err(), "{host}");
        assert!(started.elapsed().as_millis() < 500, "{host} wurde kontaktiert");
    }
    for name in ["../x.fvbak", "a/b.fvbak", "a\\b.fvbak", ".hidden.fvbak", "x.txt", ".fvbak", "a..b.fvbak", "x.fvbak:stream", "x y.fvbak"] {
        assert!(smb_read(base.clone(), name.into()).is_err(), "{name}");
        assert!(smb_write(base.clone(), name.into(), vec![1]).is_err(), "{name}");
    }
    assert!(smb_write(base.clone(), "ok.fvbak".into(), vec![]).is_err());
    assert!(smb_test(SmbTarget { username: String::new(), ..base.clone() }).is_err());
    assert!(smb_test(SmbTarget { password: String::new(), ..base.clone() }).is_err());
    assert!(smb_test(SmbTarget { username: "a@b".into(), ..base }).is_err());
}
