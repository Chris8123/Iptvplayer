use iptv_core::media::MediaKind;
use iptv_core::media_smb::SmbBrowser;
use iptv_core::smb::SmbTarget;

fn target() -> Option<SmbTarget> {
    Some(SmbTarget {
        host: std::env::var("FERNVIO_SMB_HOST").ok()?,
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
fn browse_and_range_read_against_real_samba() {
    let b = SmbBrowser::connect(target().expect("FERNVIO_SMB_* nicht gesetzt")).unwrap();
    let root = b.list(String::new()).unwrap();
    let names: Vec<_> = root.iter().map(|e| e.name.as_str()).collect();
    assert!(names.contains(&"Filme") && names.contains(&"Fotos"), "{names:?}");
    assert!(root.iter().all(|e| e.kind == MediaKind::Folder));
    let fotos = b.list("Fotos".into()).unwrap();
    assert_eq!(fotos.iter().map(|e| e.name.as_str()).collect::<Vec<_>>(), ["a.jpg"]);
    let filme = b.list("/Filme/".into()).unwrap();
    assert!(filme.iter().any(|e| e.name == "big.mkv" && e.kind == MediaKind::Video && e.size == 3_000_000));

    let h = b.open("Filme/big.mkv".into()).unwrap();
    assert_eq!(h.size, 3_000_000);
    let whole = b.read_whole("Filme/big.mkv".into(), 10_000_000).unwrap();
    assert_eq!(whole.len(), 3_000_000);
    let a = b.read(h.id, 1_000_000, 4096).unwrap();
    assert_eq!(a, whole[1_000_000..1_004_096]);
    let big = b.read(h.id, 100, 2_000_000).unwrap();
    assert_eq!(big, whole[100..2_000_100]);
    assert_eq!(b.read(h.id, 2_999_000, 50_000).unwrap(), whole[2_999_000..]);
    assert!(b.read(h.id, 3_000_000, 10).unwrap().is_empty());
    b.close(h.id);
    assert!(b.read(h.id, 0, 10).is_err());
    assert!(b.read_whole("Filme/big.mkv".into(), 1000).is_err());
    assert!(b.open("Filme".into()).is_err());
    assert!(b.open("Filme/gibtsnicht.mkv".into()).is_err());
    assert!(b.list("../x".into()).is_err());
    assert!(b.list("Filme/..\\..".into()).is_err());
}

#[test]
fn rejects_without_server() {
    let t = SmbTarget { host: "8.8.8.8".into(), port: 445, share: "s".into(), folder: String::new(), username: "u".into(), password: "p".into(), domain: String::new() };
    assert!(SmbBrowser::connect(t).is_err());
}

#[test]
#[ignore]
fn error_messages_are_specific() {
    let base = target().unwrap();
    let run = |f: &dyn Fn(&mut SmbTarget)| {
        let mut t = base.clone();
        f(&mut t);
        SmbBrowser::connect(t).and_then(|b| b.list(String::new()).map(|v| v.len())).unwrap_err().to_string()
    };
    let folder = run(&|t| t.folder = "share".into());
    assert!(folder.contains("Ordner") || folder.contains("folder"), "{folder}");
    let pass = run(&|t| t.password = "qx7-wrong-pw".into());
    assert!(pass.contains("Anmeldung") || pass.contains("Sign-in"), "{pass}");
    assert!(!pass.contains("qx7-wrong-pw"));
    let share = run(&|t| t.share = "nope".into());
    assert!(share.contains("Freigabe") || share.contains("share"), "{share}");
    let mut ok = base.clone();
    ok.username = base.username.to_uppercase();
    assert!(SmbBrowser::connect(ok).unwrap().list(String::new()).is_ok());
}
