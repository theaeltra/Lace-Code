use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};

use lace_proto::{
    EntryKind, ErrorCode, Expected, FsReadParams, FsReadResult, FsStatParams, FsStatResult,
    FsWriteParams, FsWriteResult, RpcError, Version,
};
use rustix::fs::Access;
use sha2::{Digest, Sha256};
use tokio_util::sync::CancellationToken;

use super::{TEMPORARY, cancelled, expand, kind, modified_ms, random_name, split};

const CHUNK: usize = 64 * 1024;

/// A direct write keeps the whole content in memory, so a connection that ends
/// halfway leaves the file as it was.
const MAX_DIRECT: usize = 64 * 1024 * 1024;

const MAX_LINKS: usize = 40;

pub fn stat(
    home: &Path,
    params: &FsStatParams,
    cancel: &CancellationToken,
) -> Result<FsStatResult, RpcError> {
    let path = expand(home, params.path.as_path())?;
    let metadata = fs::metadata(&path)?;
    let kind = kind(&metadata);
    let version = if params.version && kind == EntryKind::File {
        Some(version(&path, cancel)?)
    } else {
        None
    };
    Ok(FsStatResult {
        kind,
        size: metadata.len(),
        modified: modified_ms(&metadata),
        writable: writable(&path),
        version,
        path: path.into(),
    })
}

/// Hands the content to `send` in pieces.
pub fn read(
    home: &Path,
    params: &FsReadParams,
    cancel: &CancellationToken,
    mut send: impl FnMut(&[u8]) -> Result<(), RpcError>,
) -> Result<FsReadResult, RpcError> {
    let path = expand(home, params.path.as_path())?;
    let too_large = || RpcError::new(ErrorCode::TooLarge, "the file is above the limit");
    let mut file = open(&path)?;
    if params
        .limit
        .is_some_and(|limit| file.metadata().is_ok_and(|metadata| metadata.len() > limit))
    {
        return Err(too_large());
    }
    let version = digest(&mut file, cancel, |bytes, size| {
        // It can grow while it is read.
        if params.limit.is_some_and(|limit| size > limit) {
            return Err(too_large());
        }
        send(bytes)
    })?;
    Ok(FsReadResult {
        writable: writable(&path),
        path: path.into(),
        version,
    })
}

/// Saves a file. `next` gives the content in pieces, then `None`, or an error
/// if the rest will not come.
pub fn write(
    home: &Path,
    params: &FsWriteParams,
    cancel: &CancellationToken,
    next: impl FnMut() -> Result<Option<Vec<u8>>, RpcError>,
) -> Result<FsWriteResult, RpcError> {
    let path = follow(expand(home, params.path.as_path())?)?;
    let exists = check(&path, &params.expected, cancel)?;
    if exists && !writable(&path) {
        return Err(RpcError::new(
            ErrorCode::PermissionDenied,
            "the file is read-only",
        ));
    }
    if params.direct {
        write_direct(&path, &params.expected, cancel, next)
    } else {
        write_safely(&path, exists, &params.expected, cancel, next)
    }
}

/// The file is complete on disk before it takes the place of the old one.
fn write_safely(
    path: &Path,
    exists: bool,
    expected: &Expected,
    cancel: &CancellationToken,
    mut next: impl FnMut() -> Result<Option<Vec<u8>>, RpcError>,
) -> Result<FsWriteResult, RpcError> {
    let (folder, _) = split(path)?;
    let mut temporary = Temporary::create(folder).map_err(|error| {
        let error = RpcError::from(error);
        if exists && error.code == ErrorCode::PermissionDenied {
            return RpcError::new(ErrorCode::FolderReadOnly, error.message);
        }
        error
    })?;
    let mut hasher = Sha256::new();
    let mut size = 0;
    while let Some(bytes) = next()? {
        temporary.file.write_all(&bytes)?;
        hasher.update(&bytes);
        size += bytes.len() as u64;
    }

    // The file may have changed or appeared while the content arrived.
    let reserved = if check(path, expected, cancel)? {
        None
    } else {
        Some(Reserved::file(path)?)
    };
    // Shared storage has no modes and refuses to change them.
    if let Ok(metadata) = fs::metadata(path) {
        let _ = temporary.file.set_permissions(metadata.permissions());
    }
    temporary.file.sync_all()?;
    fs::rename(&temporary.path, path)?;
    temporary.moved = true;
    if let Some(reserved) = reserved {
        reserved.keep();
    }
    // The content is safe already. This makes the new name last as well.
    let _ = File::open(folder).and_then(|folder| folder.sync_all());
    Ok(FsWriteResult {
        version: Version {
            size,
            hash: hex(hasher),
        },
    })
}

fn write_direct(
    path: &Path,
    expected: &Expected,
    cancel: &CancellationToken,
    mut next: impl FnMut() -> Result<Option<Vec<u8>>, RpcError>,
) -> Result<FsWriteResult, RpcError> {
    let mut content = Vec::new();
    while let Some(bytes) = next()? {
        if content.len() + bytes.len() > MAX_DIRECT {
            return Err(RpcError::new(
                ErrorCode::TooLarge,
                "too large to write directly",
            ));
        }
        content.extend(bytes);
    }
    let exists = check(path, expected, cancel)?;
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(!exists)
        .open(path)?;
    // Not truncated first, so running out of space keeps more of the old text.
    file.write_all(&content)?;
    file.set_len(content.len() as u64)?;
    file.sync_all()?;
    Ok(FsWriteResult {
        version: version_of(&content),
    })
}

/// Compares the disk with what the app saw last. Tells whether a file is there.
fn check(path: &Path, expected: &Expected, cancel: &CancellationToken) -> Result<bool, RpcError> {
    let exists = match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_file() => true,
        Ok(_) if *expected != Expected::Absent => return Err(not_a_file()),
        Ok(_) => true,
        Err(error) if error.kind() == io::ErrorKind::NotFound => false,
        Err(error) => return Err(error.into()),
    };
    match expected {
        Expected::Absent if exists => Err(RpcError::new(ErrorCode::Exists, "it exists already")),
        Expected::Version(_) if !exists => {
            Err(RpcError::new(ErrorCode::NotFound, "the file is gone"))
        }
        Expected::Version(expected) if version(path, cancel)? != *expected => Err(RpcError::new(
            ErrorCode::Conflict,
            "the file has changed on disk",
        )),
        _ => Ok(exists),
    }
}

/// Where a write through a symlink ends up. That file may not exist yet.
fn follow(mut path: PathBuf) -> Result<PathBuf, RpcError> {
    for _ in 0..MAX_LINKS {
        match fs::read_link(&path) {
            Ok(target) => path = split(&path)?.0.join(target),
            // Not a symlink, or nothing there.
            Err(_) => return Ok(path),
        }
    }
    Err(RpcError::new(
        ErrorCode::NotFound,
        "the symlink leads to itself",
    ))
}

pub fn version_of(content: &[u8]) -> Version {
    let mut hasher = Sha256::new();
    hasher.update(content);
    Version {
        size: content.len() as u64,
        hash: hex(hasher),
    }
}

fn version(path: &Path, cancel: &CancellationToken) -> Result<Version, RpcError> {
    digest(&mut open(path)?, cancel, |_, _| Ok(()))
}

/// Opening a pipe would wait for its other end, so only files are opened.
fn open(path: &Path) -> Result<File, RpcError> {
    if !fs::metadata(path)?.is_file() {
        return Err(not_a_file());
    }
    Ok(File::open(path)?)
}

fn digest(
    file: &mut File,
    cancel: &CancellationToken,
    mut each: impl FnMut(&[u8], u64) -> Result<(), RpcError>,
) -> Result<Version, RpcError> {
    let mut hasher = Sha256::new();
    let mut buffer = vec![0; CHUNK];
    let mut size = 0;
    loop {
        if cancel.is_cancelled() {
            return Err(cancelled());
        }
        let count = match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(count) => count,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error.into()),
        };
        size += count as u64;
        hasher.update(&buffer[..count]);
        each(&buffer[..count], size)?;
    }
    Ok(Version {
        size,
        hash: hex(hasher),
    })
}

fn hex(hasher: Sha256) -> String {
    hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Asks the system instead of opening the file, which the watcher would report.
fn writable(path: &Path) -> bool {
    rustix::fs::access(path, Access::WRITE_OK).is_ok()
}

fn not_a_file() -> RpcError {
    RpcError::new(ErrorCode::NotAFile, "it is not a file")
}

/// Removed again unless it was moved to its final place.
struct Temporary {
    file: File,
    path: PathBuf,
    moved: bool,
}

impl Temporary {
    fn create(folder: &Path) -> io::Result<Self> {
        let path = folder.join(format!("{TEMPORARY}{}", random_name()));
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&path)?;
        Ok(Self {
            file,
            path,
            moved: false,
        })
    }
}

impl Drop for Temporary {
    fn drop(&mut self) {
        if !self.moved {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// An empty file or folder that holds a name until the real one replaces it.
/// Renaming over it is safe, while renaming to a free name could overwrite what
/// another program puts there in between.
pub(super) struct Reserved {
    path: PathBuf,
    folder: bool,
    kept: bool,
}

impl Reserved {
    pub fn file(path: &Path) -> io::Result<Self> {
        File::create_new(path)?;
        Ok(Self::at(path, false))
    }

    pub fn folder(path: &Path) -> io::Result<Self> {
        fs::create_dir(path)?;
        Ok(Self::at(path, true))
    }

    fn at(path: &Path, folder: bool) -> Self {
        Self {
            path: path.into(),
            folder,
            kept: false,
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn keep(mut self) -> PathBuf {
        self.kept = true;
        std::mem::take(&mut self.path)
    }
}

impl Drop for Reserved {
    fn drop(&mut self) {
        if self.kept {
            return;
        }
        // Fails for a folder that is not empty, which is then not ours.
        let _ = if self.folder {
            fs::remove_dir(&self.path)
        } else {
            match fs::symlink_metadata(&self.path) {
                Ok(metadata) if metadata.is_file() && metadata.len() == 0 => {
                    fs::remove_file(&self.path)
                }
                _ => Ok(()),
            }
        };
    }
}
