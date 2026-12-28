//! Copying, moving, and removing files with everything inside. Symlinks are
//! handled as links and never followed.

use std::fs::{self, File, Metadata, Permissions};
use std::io::{self, Read};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt, symlink};
use std::path::{Path, PathBuf};

use lace_proto::{ErrorCode, RpcError};
use tokio_util::sync::CancellationToken;

use super::cancelled;
use super::content::Reserved;

/// Between two looks at the cancel token.
const CHUNK: u64 = 8 * 1024 * 1024;

/// Holds a free name for `from`. Fails with `exists` when it is taken.
pub fn reserve(from: &Path, to: &Path) -> io::Result<Reserved> {
    if fs::symlink_metadata(from)?.is_dir() {
        Reserved::folder(to)
    } else {
        Reserved::file(to)
    }
}

/// Moves something to a reserved name, also to another filesystem.
pub fn relocate(
    from: &Path,
    to: Reserved,
    cancel: &CancellationToken,
) -> Result<PathBuf, RpcError> {
    match fs::rename(from, to.path()) {
        Ok(()) => return Ok(to.keep()),
        Err(error) if error.kind() == io::ErrorKind::CrossesDevices => {}
        Err(error) => return Err(error.into()),
    }
    let path = to.path().to_owned();
    drop(to);
    copy(from, &path, true, cancel)?;
    // From here on both exist until the old one is gone, so nothing is lost.
    remove(from)?;
    Ok(path)
}

/// Copies to a name that must be free. A failure leaves nothing behind. With
/// `sync` the copy is on disk before this returns.
pub fn copy(
    from: &Path,
    to: &Path,
    sync: bool,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    let mut started = false;
    let result = copy_entry(from, to, sync, cancel, &mut started);
    // Before it started, whatever is there belongs to someone else.
    if result.is_err() && started {
        let _ = remove(to);
    }
    result
}

fn copy_entry(
    from: &Path,
    to: &Path,
    sync: bool,
    cancel: &CancellationToken,
    started: &mut bool,
) -> Result<(), RpcError> {
    if cancel.is_cancelled() {
        return Err(cancelled());
    }
    let metadata = fs::symlink_metadata(from)?;
    if metadata.is_symlink() {
        symlink(fs::read_link(from)?, to)?;
        *started = true;
    } else if metadata.is_dir() {
        fs::create_dir(to)?;
        *started = true;
        for entry in fs::read_dir(from)? {
            let entry = entry?;
            let name = entry.file_name();
            copy_entry(&entry.path(), &to.join(name), sync, cancel, started)?;
        }
        finish(&File::open(to)?, &metadata);
    } else if metadata.is_file() {
        let mut source = File::open(from)?;
        let mut target = File::options()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(to)?;
        *started = true;
        while io::copy(&mut source.by_ref().take(CHUNK), &mut target)? > 0 {
            if cancel.is_cancelled() {
                return Err(cancelled());
            }
        }
        finish(&target, &metadata);
        if sync {
            target.sync_all()?;
        }
    } else {
        return Err(RpcError::new(
            ErrorCode::Unsupported,
            format!("cannot copy {}, it is not a file", from.display()),
        ));
    }
    Ok(())
}

/// Shared storage refuses modes, and the content matters more than either.
fn finish(target: &File, metadata: &Metadata) {
    let _ = target.set_permissions(metadata.permissions());
    if let Ok(modified) = metadata.modified() {
        let _ = target.set_modified(modified);
    }
}

/// Deletes for good. Only for copies made here and for the trash.
pub fn remove(path: &Path) -> io::Result<()> {
    if !fs::symlink_metadata(path)?.is_dir() {
        return fs::remove_file(path);
    }
    match fs::remove_dir_all(path) {
        // Some tools make their folders read-only, such as Go's module cache.
        Err(error) if error.kind() == io::ErrorKind::PermissionDenied => {
            unlock(path)?;
            fs::remove_dir_all(path)
        }
        result => result,
    }
}

fn unlock(folder: &Path) -> io::Result<()> {
    fs::set_permissions(folder, Permissions::from_mode(0o700))?;
    for entry in fs::read_dir(folder)? {
        let entry = entry?;
        if entry.file_type()?.is_dir() {
            unlock(&entry.path())?;
        }
    }
    Ok(())
}

/// Space taken by everything inside, as far as it can be read.
pub fn size(path: &Path) -> u64 {
    let Ok(metadata) = fs::symlink_metadata(path) else {
        return 0;
    };
    if !metadata.is_dir() {
        return metadata.len();
    }
    fs::read_dir(path).map_or(0, |entries| {
        entries.flatten().map(|entry| size(&entry.path())).sum()
    })
}
