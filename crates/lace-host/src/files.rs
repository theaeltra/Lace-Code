use std::fs::{self, DirEntry, Metadata};
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use lace_proto::{Entry, EntryKind, ErrorCode, FsListResult, RpcError};
use tokio_util::sync::CancellationToken;

/// More than this is not useful in a list, and would exceed a message.
const MAX_ENTRIES: usize = 50_000;

pub fn list(
    home: &Path,
    path: &Path,
    cancel: &CancellationToken,
) -> Result<FsListResult, RpcError> {
    let path = expand(home, path)?;
    let mut entries = Vec::new();
    let mut truncated = false;
    for entry in fs::read_dir(&path)? {
        if cancel.is_cancelled() {
            return Err(RpcError::new(ErrorCode::Cancelled, "fs.list"));
        }
        if entries.len() == MAX_ENTRIES {
            truncated = true;
            break;
        }
        entries.push(describe(&entry?));
    }
    entries.sort_by_cached_key(|entry| {
        let name = entry.name.as_path();
        (
            entry.kind != EntryKind::Folder,
            name.to_string_lossy().to_lowercase(),
            name.to_owned(),
        )
    });
    Ok(FsListResult {
        path: path.into(),
        entries,
        truncated,
    })
}

/// Turns `~` into the home folder and refuses relative paths.
fn expand(home: &Path, path: &Path) -> Result<PathBuf, RpcError> {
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

/// Never fails, because one unreadable file must not hide the others.
fn describe(entry: &DirEntry) -> Entry {
    let symlink = entry.file_type().is_ok_and(|kind| kind.is_symlink());
    let metadata = if symlink {
        fs::metadata(entry.path())
    } else {
        entry.metadata()
    }
    .ok();
    let kind = match &metadata {
        Some(metadata) if metadata.is_dir() => EntryKind::Folder,
        Some(metadata) if metadata.is_file() => EntryKind::File,
        _ => EntryKind::Other,
    };
    Entry {
        name: PathBuf::from(entry.file_name()).into(),
        kind,
        symlink,
        size: metadata.as_ref().map_or(0, Metadata::len),
        modified: metadata.as_ref().map_or(0, modified_ms),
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

#[cfg(test)]
mod tests {
    use std::ffi::OsStr;
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::fs::symlink;

    use super::*;

    fn run(home: &Path, path: &str) -> Result<FsListResult, RpcError> {
        list(home, Path::new(path), &CancellationToken::new())
    }

    #[test]
    fn lists_folders_first_and_describes_every_kind() {
        let home = tempfile::tempdir().unwrap();
        let at = |name: &str| home.path().join(name);
        fs::write(at("b.txt"), "12345").unwrap();
        fs::write(at("A.txt"), "").unwrap();
        fs::write(at(".hidden"), "").unwrap();
        fs::create_dir(at("zoo")).unwrap();
        symlink("zoo", at("link")).unwrap();
        symlink("missing", at("broken")).unwrap();
        fs::write(home.path().join(OsStr::from_bytes(b"\xff")), "").unwrap();

        let result = run(home.path(), "~").unwrap();
        assert_eq!(result.path.as_path(), home.path());
        assert!(!result.truncated);
        let seen: Vec<_> = result
            .entries
            .iter()
            .map(|e| (e.name.as_path().as_os_str().as_bytes(), e.kind, e.symlink))
            .collect();
        assert_eq!(
            seen,
            [
                (&b"link"[..], EntryKind::Folder, true),
                (b"zoo", EntryKind::Folder, false),
                (b".hidden", EntryKind::File, false),
                (b"A.txt", EntryKind::File, false),
                (b"b.txt", EntryKind::File, false),
                (b"broken", EntryKind::Other, true),
                (b"\xff", EntryKind::File, false),
            ]
        );
        assert_eq!(result.entries[4].size, 5);
        assert!(result.entries[4].modified > 1_600_000_000_000);
    }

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

    #[test]
    fn failures_have_codes() {
        let home = tempfile::tempdir().unwrap();
        fs::write(home.path().join("file"), "").unwrap();
        assert_eq!(
            run(home.path(), "~/missing").unwrap_err().code,
            ErrorCode::NotFound
        );
        assert_eq!(
            run(home.path(), "~/file").unwrap_err().code,
            ErrorCode::NotADirectory
        );
        let cancel = CancellationToken::new();
        cancel.cancel();
        assert_eq!(
            list(home.path(), Path::new("~"), &cancel).unwrap_err().code,
            ErrorCode::Cancelled
        );
    }
}
