use std::collections::HashMap;
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex};

use smb::{Directory, FileCreateArgs, FileDirectoryInformation, GetLen, ReadAt};

use crate::lang::t;
use crate::media::{kind_of, split_path, valid_item_name, MediaEntry, MediaKind, MAX_IMAGE_BYTES};
use crate::smb::{connect, map_smb, panic_error, Session, SmbTarget};
use crate::CoreError;

const MAX_LISTED: usize = 20_000;
const MAX_OPEN_FILES: usize = 8;
const MAX_RANGE: u32 = 4 * 1024 * 1024;
const BIG_CHUNK: usize = 512 * 1024;
const SAFE_CHUNK: usize = 60 * 1024;

fn fail(de: &str, en: &str) -> CoreError {
    CoreError::Media { message: t(de, en) }
}

fn is_noise(name: &str) -> bool {
    name.starts_with('.')
        || name.starts_with('$')
        || name.starts_with('@')
        || name.starts_with('#')
        || name.eq_ignore_ascii_case("System Volume Information")
        || name.eq_ignore_ascii_case("Thumbs.db")
        || name.eq_ignore_ascii_case("desktop.ini")
}

struct Open {
    path: Vec<String>,
    file: smb::File,
    size: u64,
}

struct Worker {
    target: SmbTarget,
    session: Session,
    files: HashMap<u32, Open>,
    next: u32,
    chunk: usize,
}

type Job = Box<dyn FnOnce(&mut Worker) + Send>;

impl Worker {
    fn reconnect(&mut self) -> Result<(), CoreError> {
        self.session = connect(&self.target)?;
        let ids: Vec<u32> = self.files.keys().copied().collect();
        for id in ids {
            let old = self.files.remove(&id);
            if let Some(o) = old {
                if let Ok(f) = self.open_path(&o.path) {
                    self.files.insert(id, f);
                }
            }
        }
        Ok(())
    }

    fn list(&mut self, path: &[String]) -> Result<Vec<MediaEntry>, CoreError> {
        let unc = self.session.path_in(path)?;
        let res = self.session.client.create_file(&unc, &FileCreateArgs::make_list_dir()).map_err(map_smb)?;
        let smb::Resource::Directory(dir) = res else {
            return Err(fail("Das ist kein Ordner", "This is not a folder"));
        };
        let dir = Arc::new(dir);
        let mut out = Vec::new();
        let iter = Directory::query::<FileDirectoryInformation>(&dir, "*").map_err(map_smb)?;
        for entry in iter {
            let entry = entry.map_err(map_smb)?;
            let name = entry.file_name.to_string();
            if !valid_item_name(&name) || is_noise(&name) || entry.file_attributes.hidden() || entry.file_attributes.system() {
                continue;
            }
            let modified = (*entry.last_write_time / 10_000_000).saturating_sub(11_644_473_600);
            if entry.file_attributes.directory() {
                out.push(MediaEntry { name, size: 0, modified, kind: MediaKind::Folder });
            } else {
                let kind = kind_of(&name);
                if kind != MediaKind::Other {
                    out.push(MediaEntry { name, size: entry.end_of_file, modified, kind });
                }
            }
            if out.len() >= MAX_LISTED {
                break;
            }
        }
        Ok(out)
    }

    fn open_path(&mut self, path: &[String]) -> Result<Open, CoreError> {
        let unc = self.session.path_in(path)?;
        let args = FileCreateArgs::make_open_existing(smb::FileAccessMask::new().with_generic_read(true));
        let res = self.session.client.create_file(&unc, &args).map_err(map_smb)?;
        let smb::Resource::File(file) = res else {
            return Err(fail("Das ist keine Datei", "This is not a file"));
        };
        let size = file.get_len().map_err(map_smb)?;
        Ok(Open { path: path.to_vec(), file, size })
    }

    fn open(&mut self, path: &[String]) -> Result<(u32, u64), CoreError> {
        if path.is_empty() {
            return Err(fail("Ungültiger Pfad", "Invalid path"));
        }
        if self.files.len() >= MAX_OPEN_FILES {
            return Err(fail("Zu viele geöffnete Dateien", "Too many open files"));
        }
        let o = match self.open_path(path) {
            Ok(o) => o,
            Err(_) => {
                self.reconnect()?;
                self.open_path(path)?
            }
        };
        let size = o.size;
        self.next = self.next.wrapping_add(1);
        let id = self.next;
        self.files.insert(id, o);
        Ok((id, size))
    }

    fn read_once(&self, id: u32, offset: u64, len: usize) -> Result<Vec<u8>, CoreError> {
        let o = self.files.get(&id).ok_or_else(|| fail("Datei ist nicht geöffnet", "File is not open"))?;
        if offset >= o.size {
            return Ok(Vec::new());
        }
        let len = len.min((o.size - offset) as usize);
        let mut out = vec![0u8; len];
        let mut got = 0usize;
        while got < len {
            let end = (got + self.chunk).min(len);
            let n = o.file.read_at(&mut out[got..end], offset + got as u64).map_err(map_smb)?;
            if n == 0 {
                break;
            }
            got += n;
        }
        out.truncate(got);
        Ok(out)
    }

    fn read(&mut self, id: u32, offset: u64, len: usize) -> Result<Vec<u8>, CoreError> {
        match self.read_once(id, offset, len) {
            Ok(v) => Ok(v),
            Err(_) => {
                if self.chunk > SAFE_CHUNK {
                    self.chunk = SAFE_CHUNK;
                    if let Ok(v) = self.read_once(id, offset, len) {
                        return Ok(v);
                    }
                }
                self.reconnect()?;
                self.read_once(id, offset, len)
            }
        }
    }
}

#[derive(uniffi::Object)]
pub struct SmbBrowser {
    tx: Mutex<Sender<Job>>,
}

impl SmbBrowser {
    fn call<R: Send + 'static>(&self, f: impl FnOnce(&mut Worker) -> Result<R, CoreError> + Send + 'static) -> Result<R, CoreError> {
        let (rtx, rrx) = channel();
        let job: Job = Box::new(move |w| {
            let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(w))).unwrap_or_else(|p| Err(panic_error(p)));
            let _ = rtx.send(r);
        });
        self.tx.lock().map_err(|_| fail("Interner Fehler", "Internal error"))?.send(job).map_err(|_| fail("Die Verbindung wurde beendet", "The connection was closed"))?;
        rrx.recv().map_err(|_| fail("Die Verbindung wurde beendet", "The connection was closed"))?
    }
}

#[uniffi::export]
impl SmbBrowser {
    #[uniffi::constructor]
    pub fn connect(target: SmbTarget) -> Result<Arc<Self>, CoreError> {
        let session = connect(&target)?;
        let (tx, rx) = channel::<Job>();
        std::thread::Builder::new()
            .name("fernvio-smb".into())
            .spawn(move || {
                let mut w = Worker { target, session, files: HashMap::new(), next: 0, chunk: BIG_CHUNK };
                while let Ok(job) = rx.recv() {
                    job(&mut w);
                }
            })
            .map_err(|_| fail("Interner Fehler", "Internal error"))?;
        Ok(Arc::new(Self { tx: Mutex::new(tx) }))
    }

    pub fn list(&self, path: String) -> Result<Vec<MediaEntry>, CoreError> {
        let p = split_path(&path)?;
        self.call(move |w| match w.list(&p) {
            Ok(v) => Ok(v),
            Err(_) => {
                w.reconnect()?;
                w.list(&p)
            }
        })
    }

    pub fn open(&self, path: String) -> Result<SmbHandle, CoreError> {
        let p = split_path(&path)?;
        let (id, size) = self.call(move |w| w.open(&p))?;
        Ok(SmbHandle { id, size })
    }

    pub fn read(&self, handle: u32, offset: u64, length: u32) -> Result<Vec<u8>, CoreError> {
        if length == 0 || length > MAX_RANGE {
            return Err(fail("Ungültige Lesegröße", "Invalid read size"));
        }
        self.call(move |w| w.read(handle, offset, length as usize))
    }

    pub fn close(&self, handle: u32) {
        let _ = self.call(move |w| {
            w.files.remove(&handle);
            Ok(())
        });
    }

    pub fn read_whole(&self, path: String, max_bytes: u64) -> Result<Vec<u8>, CoreError> {
        let h = self.open(path)?;
        let limit = max_bytes.min(MAX_IMAGE_BYTES as u64);
        let result = if h.size > limit {
            Err(fail("Die Datei ist zu groß", "The file is too large"))
        } else {
            let mut out = Vec::with_capacity(h.size as usize);
            loop {
                let want = (h.size - out.len() as u64).min(1024 * 1024) as u32;
                if want == 0 {
                    break Ok(out);
                }
                match self.read(h.id, out.len() as u64, want) {
                    Ok(b) if b.is_empty() => break Ok(out),
                    Ok(b) => out.extend_from_slice(&b),
                    Err(e) => break Err(e),
                }
            }
        };
        self.close(h.id);
        result
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SmbHandle {
    pub id: u32,
    pub size: u64,
}
