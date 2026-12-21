use std::net::{IpAddr, ToSocketAddrs};
use std::str::FromStr;
use std::time::Duration;

use smb::connection::EncryptionMode;
use smb::{
    Client, ClientConfig, ConnectionConfig, CreateOptions, Directory, FileAttributes, FileCreateArgs, FileDirectoryInformation,
    ReadAt, Status, UncPath, WriteAt,
};

use crate::backup::MAX_BACKUP_BYTES;
use crate::lang::{t, tf};
use crate::CoreError;

const CHUNK: usize = 60 * 1024;
const MAX_LISTED: usize = 200;
const EXTENSION: &str = ".fvbak";

#[derive(Clone, uniffi::Record)]
pub struct SmbTarget {
    pub host: String,
    pub port: u16,
    pub share: String,
    pub folder: String,
    pub username: String,
    pub password: String,
    pub domain: String,
}

impl std::fmt::Debug for SmbTarget {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SmbTarget").field("host", &self.host).field("share", &self.share).finish_non_exhaustive()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SmbFile {
    pub name: String,
    pub size: u64,
}

fn fail(de: &str, en: &str) -> CoreError {
    CoreError::Backup { message: t(de, en) }
}

pub(crate) fn map_smb(e: smb::Error) -> CoreError {
    let status = match &e {
        smb::Error::ReceivedErrorMessage(s, _) | smb::Error::UnexpectedMessageStatus(s) => Some(*s),
        _ => None,
    };
    let is = |s: Status| status == Some(s as u32);
    let unsigned = matches!(&e, smb::Error::InvalidMessage(m) if m.contains("signed"));
    if is(Status::LogonFailure) || unsigned {
        return fail(
            "Anmeldung fehlgeschlagen: Benutzer oder Passwort falsch. Bei Home Assistant gelten die Zugangsdaten aus der Samba-Add-on-Konfiguration, nicht das Home-Assistant-Login",
            "Sign-in failed: wrong user or password. With Home Assistant use the credentials from the Samba add-on configuration, not the Home Assistant login",
        );
    }
    if is(Status::BadNetworkName) {
        return fail(
            "Die Freigabe wurde auf dem Server nicht gefunden. Nur den Freigabenamen eintragen, z. B. share, media oder backup",
            "The share was not found on the server. Enter only the share name, e.g. share, media or backup",
        );
    }
    if is(Status::AccessDenied) {
        return fail("Zugriff auf die Freigabe oder den Ordner verweigert", "Access to the share or folder was denied");
    }
    if is(Status::ObjectNameNotFound) || is(Status::ObjectPathNotFound) {
        return fail(
            "Datei oder Ordner nicht gefunden. Das Feld „Ordner in der Freigabe“ leer lassen, wenn es keinen Unterordner gibt",
            "File or folder not found. Leave the “Folder in the share” field empty if there is no subfolder",
        );
    }
    if matches!(e, smb::Error::TransportError(_)) || matches!(e, smb::Error::IoError(_)) {
        return fail("Der Server ist nicht erreichbar (Adresse, Port, Netzwerk prüfen)", "The server is unreachable (check address, port and network)");
    }
    let dbg = format!("{e:?}");
    let variant: String = dbg.chars().take_while(|c| c.is_alphanumeric()).take(40).collect();
    let code = status.map(|c| format!(" 0x{c:08X}")).unwrap_or_default();
    let detail = match &e {
        smb::Error::InvalidMessage(m) => format!(": {}", crate::sanitize::clean_text(m, 80)),
        _ => String::new(),
    };
    CoreError::Backup {
        message: tf(
            "Die Verbindung zum Server ist fehlgeschlagen (SMB 2/3 mit Signierung nötig, kein SMB 1, kein Gastzugang). Technisch: {tech}",
            "The connection to the server failed (needs SMB 2/3 with signing, no SMB 1, no guest access). Technical: {tech}",
            &[("tech", &format!("{variant}{code}{detail}"))],
        ),
    }
}

fn valid_host(h: &str) -> bool {
    !h.is_empty()
        && h.len() <= 253
        && h.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b':' | b'_' | b'[' | b']'))
}

fn valid_segment(s: &str, max: usize) -> bool {
    !s.is_empty()
        && s.chars().count() <= max
        && s != "."
        && s != ".."
        && !s.ends_with(' ')
        && !s.ends_with('.')
        && !s.chars().any(|c| c.is_control() || matches!(c, '\\' | '/' | ':' | '*' | '?' | '"' | '<' | '>' | '|'))
}

pub fn valid_file_name(n: &str) -> bool {
    n.len() > EXTENSION.len()
        && n.len() <= 80
        && n.ends_with(EXTENSION)
        && !n.starts_with('.')
        && n.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
        && !n.contains("..")
}

fn is_local_network(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => crate::ha::is_home_network(ip) || (a.octets()[0] == 100 && (a.octets()[1] & 0xc0) == 64),
        IpAddr::V6(_) => crate::ha::is_home_network(ip),
    }
}

fn resolve_local(host: &str, port: u16) -> Result<String, CoreError> {
    let addrs: Vec<std::net::SocketAddr> = (host.trim_matches(['[', ']']), port)
        .to_socket_addrs()
        .map_err(|_| fail("Server nicht gefunden (Name oder IP prüfen)", "Server not found (check name or IP)"))?
        .take(8)
        .collect();
    if addrs.is_empty() {
        return Err(fail("Server nicht gefunden (Name oder IP prüfen)", "Server not found (check name or IP)"));
    }
    if addrs.iter().any(|a| !is_local_network(a.ip())) {
        return Err(fail(
            "Der Server liegt nicht im Heimnetz und ist aus Sicherheitsgründen gesperrt",
            "The server is not on the home network and is blocked for security",
        ));
    }
    Ok(addrs
        .iter()
        .find(|a| a.is_ipv4())
        .map(|a| a.ip().to_string())
        .unwrap_or_else(|| host.to_string()))
}

pub(crate) struct Session {
    pub(crate) client: Client,
    pub(crate) root: String,
    pub(crate) folders: Vec<String>,
}

impl Session {
    pub(crate) fn path_in(&self, extra: &[String]) -> Result<UncPath, CoreError> {
        let mut p = self.root.clone();
        for f in self.folders.iter().chain(extra) {
            p.push('\\');
            p.push_str(f);
        }
        UncPath::from_str(&p).map_err(map_smb)
    }

    fn path(&self, name: Option<&str>) -> Result<UncPath, CoreError> {
        let mut p = self.root.clone();
        for f in &self.folders {
            p.push('\\');
            p.push_str(f);
        }
        if let Some(n) = name {
            p.push('\\');
            p.push_str(n);
        }
        UncPath::from_str(&p).map_err(map_smb)
    }
}

pub(crate) fn panic_error(p: Box<dyn std::any::Any + Send>) -> CoreError {
    let detail = p.downcast_ref::<&str>().map(|s| s.to_string()).or_else(|| p.downcast_ref::<String>().cloned()).unwrap_or_default();
    let detail = crate::sanitize::clean_text(&detail, 120);
    CoreError::Backup { message: tf("Interner Fehler im SMB-Modul: {detail}", "Internal error in the SMB module: {detail}", &[("detail", &detail)]) }
}

pub(crate) fn connect(target: &SmbTarget) -> Result<Session, CoreError> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| connect_inner(target))).unwrap_or_else(|p| Err(panic_error(p)))
}

fn connect_inner(target: &SmbTarget) -> Result<Session, CoreError> {
    let host = target.host.trim();
    if !valid_host(host) {
        return Err(fail("Ungültiger Servername", "Invalid server name"));
    }
    let share = target.share.trim();
    if !valid_segment(share, 80) || share.eq_ignore_ascii_case("IPC$") {
        return Err(fail("Ungültiger Freigabename", "Invalid share name"));
    }
    let folders: Vec<String> = target
        .folder
        .split(['/', '\\'])
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(String::from)
        .collect();
    if folders.len() > 8 || folders.iter().any(|f| !valid_segment(f, 80)) {
        return Err(fail("Ungültiger Ordnerpfad", "Invalid folder path"));
    }
    let user = target.username.trim();
    let domain = target.domain.trim();
    if user.is_empty() || target.password.is_empty() {
        return Err(fail(
            "Benutzer und Passwort sind erforderlich (kein Gastzugang)",
            "User and password are required (no guest access)",
        ));
    }
    if user.chars().any(|c| c.is_control() || c == '\\' || c == '/' || c == '@') || user.len() > 128 {
        return Err(fail("Ungültiger Benutzername", "Invalid user name"));
    }
    if domain.len() > 128 || domain.chars().any(|c| c.is_control() || matches!(c, '\\' | '/' | '@')) {
        return Err(fail("Ungültige Domäne", "Invalid domain"));
    }
    let login = if domain.is_empty() { user.to_string() } else { format!("{domain}\\{user}") };

    let port = if target.port == 0 { 445 } else { target.port };
    let server = resolve_local(host, port)?;

    let client = Client::new(ClientConfig {
        dfs: false,
        connection: ConnectionConfig {
            port: (target.port != 0).then_some(target.port),
            timeout: Some(Duration::from_secs(15)),
            min_dialect: Some(smb::Dialect::Smb021),
            encryption_mode: EncryptionMode::Allowed,
            allow_unsigned_guest_access: false,
            smb2_only_negotiate: false,
            ..Default::default()
        },
        ..Default::default()
    });
    let root = format!("\\\\{server}\\{share}");
    let unc = UncPath::from_str(&root).map_err(map_smb)?;
    client.share_connect(&unc, &login, target.password.clone()).map_err(map_smb)?;
    Ok(Session { client, root, folders })
}

fn ensure_folders(s: &Session) -> Result<(), CoreError> {
    let mut p = s.root.clone();
    for f in &s.folders {
        p.push('\\');
        p.push_str(f);
        let unc = UncPath::from_str(&p).map_err(map_smb)?;
        let args = FileCreateArgs::make_create_new(FileAttributes::new().with_directory(true), CreateOptions::new().with_directory_file(true))
            .with_disposition(smb::CreateDisposition::OpenIf);
        let res = s.client.create_file(&unc, &args).map_err(map_smb)?;
        if let smb::Resource::Directory(d) = res {
            let _ = d.close();
        }
    }
    Ok(())
}

fn read_all(s: &Session, name: &str) -> Result<Vec<u8>, CoreError> {
    let unc = s.path(Some(name))?;
    let args = FileCreateArgs::make_open_existing(smb::FileAccessMask::new().with_generic_read(true));
    let res = s.client.create_file(&unc, &args).map_err(map_smb)?;
    let smb::Resource::File(file) = res else {
        return Err(fail("Das ist keine Datei", "This is not a file"));
    };
    let mut out = Vec::new();
    let mut buf = vec![0u8; CHUNK];
    let result = (|| -> Result<(), CoreError> {
        loop {
            let n = file.read_at(&mut buf, out.len() as u64).map_err(map_smb)?;
            if n == 0 {
                return Ok(());
            }
            out.extend_from_slice(&buf[..n]);
            if out.len() > MAX_BACKUP_BYTES {
                return Err(fail("Die Datei ist zu groß für eine Sicherung", "The file is too large to be a backup"));
            }
        }
    })();
    let _ = file.close();
    result.map(|_| out)
}

fn write_all(s: &Session, name: &str, data: &[u8]) -> Result<(), CoreError> {
    let unc = s.path(Some(name))?;
    let args = FileCreateArgs::make_overwrite(FileAttributes::new(), CreateOptions::new());
    let res = s.client.create_file(&unc, &args).map_err(map_smb)?;
    let smb::Resource::File(file) = res else {
        return Err(fail("Das ist keine Datei", "This is not a file"));
    };
    let result = (|| -> Result<(), CoreError> {
        let mut off = 0usize;
        while off < data.len() {
            let end = (off + CHUNK).min(data.len());
            let n = file.write_at(&data[off..end], off as u64).map_err(map_smb)?;
            if n == 0 {
                return Err(fail("Schreiben auf die Freigabe fehlgeschlagen", "Writing to the share failed"));
            }
            off += n;
        }
        Ok(())
    })();
    let _ = file.close();
    result
}

#[uniffi::export]
pub fn smb_test(target: SmbTarget) -> Result<(), CoreError> {
    let s = connect(&target)?;
    ensure_folders(&s)?;
    Ok(())
}

#[uniffi::export]
pub fn smb_list(target: SmbTarget) -> Result<Vec<SmbFile>, CoreError> {
    let s = connect(&target)?;
    let unc = s.path(None)?;
    let res = s.client.create_file(&unc, &FileCreateArgs::make_list_dir()).map_err(map_smb)?;
    let smb::Resource::Directory(dir) = res else {
        return Err(fail("Das ist kein Ordner", "This is not a folder"));
    };
    let dir = std::sync::Arc::new(dir);
    let mut out = Vec::new();
    let iter = Directory::query::<FileDirectoryInformation>(&dir, &format!("*{EXTENSION}")).map_err(map_smb)?;
    for entry in iter {
        let entry = entry.map_err(map_smb)?;
        let name = entry.file_name.to_string();
        if !entry.file_attributes.directory() && valid_file_name(&name) && entry.end_of_file <= MAX_BACKUP_BYTES as u64 {
            out.push(SmbFile { name, size: entry.end_of_file });
            if out.len() >= MAX_LISTED {
                break;
            }
        }
    }
    out.sort_by(|a, b| b.name.cmp(&a.name));
    Ok(out)
}

#[uniffi::export]
pub fn smb_read(target: SmbTarget, name: String) -> Result<Vec<u8>, CoreError> {
    if !valid_file_name(&name) {
        return Err(fail("Ungültiger Dateiname", "Invalid file name"));
    }
    let s = connect(&target)?;
    read_all(&s, &name)
}

#[uniffi::export]
pub fn smb_write(target: SmbTarget, name: String, data: Vec<u8>) -> Result<(), CoreError> {
    if !valid_file_name(&name) {
        return Err(fail("Ungültiger Dateiname", "Invalid file name"));
    }
    if data.is_empty() || data.len() > MAX_BACKUP_BYTES {
        return Err(fail("Die Sicherung hat eine ungültige Größe", "The backup has an invalid size"));
    }
    let s = connect(&target)?;
    ensure_folders(&s)?;
    write_all(&s, &name, &data)?;
    let back = read_all(&s, &name)?;
    if back != data {
        return Err(fail(
            "Die Prüfung nach dem Schreiben auf die Freigabe ist fehlgeschlagen",
            "Verification after writing to the share failed",
        ));
    }
    Ok(())
}
