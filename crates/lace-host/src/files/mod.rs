//! Everything the app can do with files. All of it blocks.

mod archive;
mod change;
mod content;
mod list;
mod staging;
mod trash;
mod tree;

use std::fs::Metadata;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use lace_proto::{EntryKind, ErrorCode, RpcError};

pub use archive::archive;
pub use change::{copy, create, mkdir, rename};
pub use content::{read, stat, version_of, write};
pub use list::list;
pub use staging::{Staged, Staging};
pub use trash::Trash;

/// Temporary files of a save. The watcher does not report them.
pub const TEMPORARY: &str = ".lace-save-";

/// Turns `~` into the home folder and refuses relative paths.
pub fn expand(home: &Path, path: &Path) -> Result<PathBuf, RpcError> {
    if let Ok(rest) = path.strip_prefix("~") {
        // Joining an empty path would add a slash.
        return Ok(if rest.as_os_str().is_empty() {
            home.into()
        } else {
            home.join(rest)
        });
    }
    if path.is_absolute() {
        return Ok(path.into());
    }
    Err(RpcError::new(
        ErrorCode::Unsupported,
        "the path is not absolute",
    ))
}

/// The folder and the name of something that can be created, moved, or deleted.
fn split(path: &Path) -> Result<(&Path, &std::ffi::OsStr), RpcError> {
    match (path.parent(), path.file_name()) {
        (Some(parent), Some(name)) => Ok((parent, name)),
        _ => Err(RpcError::new(
            ErrorCode::Unsupported,
            "the path has no name",
        )),
    }
}

/// Resolves the folder but not the last part, which may be a symlink.
fn locate(path: &Path) -> Result<PathBuf, RpcError> {
    let (parent, name) = split(path)?;
    Ok(parent.canonicalize()?.join(name))
}

fn kind(metadata: &Metadata) -> EntryKind {
    if metadata.is_dir() {
        EntryKind::Folder
    } else if metadata.is_file() {
        EntryKind::File
    } else {
        EntryKind::Other
    }
}

fn modified_ms(metadata: &Metadata) -> i64 {
    let Ok(time) = metadata.modified() else {
        return 0;
    };
    match time.duration_since(UNIX_EPOCH) {
        Ok(after) => after.as_millis() as i64,
        Err(before) => -(before.duration().as_millis() as i64),
    }
}

pub fn cancelled() -> RpcError {
    RpcError::new(ErrorCode::Cancelled, "stopped by the app")
}

/// For names that must not exist yet.
pub fn random_name() -> String {
    lace_proto::auth::random()[..8]
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn paths_are_expanded_or_refused() {
        let home = Path::new("/home/me");
        let expand = |path: &str| expand(home, Path::new(path));
        assert_eq!(expand("~").unwrap().as_os_str(), "/home/me");
        assert_eq!(expand("~/a").unwrap(), Path::new("/home/me/a"));
        assert_eq!(expand("/a").unwrap(), Path::new("/a"));
        for path in ["", "a", "./a", "~me"] {
            assert_eq!(
                expand(path).unwrap_err().code,
                ErrorCode::Unsupported,
                "{path}"
            );
        }
    }
}
