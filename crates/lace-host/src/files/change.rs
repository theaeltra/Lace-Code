use std::ffi::{OsStr, OsString};
use std::fs;
use std::io;
use std::os::unix::ffi::{OsStrExt, OsStringExt};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

use lace_proto::{ErrorCode, FsMoveParams, FsMoveResult, OnConflict, RpcError};
use tokio_util::sync::CancellationToken;

use super::{TEMPORARY, Trash, expand, locate, random_name, split, tree};

const MAX_COPIES: u32 = 10_000;

pub fn create(home: &Path, path: &Path) -> Result<(), RpcError> {
    let path = expand(home, path)?;
    fs::create_dir_all(split(&path)?.0)?;
    fs::File::create_new(path)?;
    Ok(())
}

pub fn mkdir(home: &Path, path: &Path) -> Result<(), RpcError> {
    let path = expand(home, path)?;
    fs::create_dir_all(split(&path)?.0)?;
    fs::create_dir(path)?;
    Ok(())
}

pub fn rename(
    home: &Path,
    trash: &Trash,
    params: &FsMoveParams,
    cancel: &CancellationToken,
) -> Result<FsMoveResult, RpcError> {
    let (from, to) = ends(home, params)?;
    trash.refuse_protected(&from)?;
    if from == to {
        return Ok(moved(to));
    }
    if changes_only_case(&from, &to) {
        // Both names lead to the same file, so a direct rename does nothing.
        let between = from.with_file_name(format!("{TEMPORARY}{}", random_name()));
        fs::rename(&from, &between)?;
        if let Err(error) = fs::rename(&between, &to) {
            fs::rename(&between, &from)?;
            return Err(error.into());
        }
        return Ok(moved(to));
    }
    place(trash, params.on_conflict, &from, &to, cancel, |to| {
        tree::relocate(&from, tree::reserve(&from, to)?, cancel)?;
        Ok(())
    })
}

pub fn copy(
    home: &Path,
    trash: &Trash,
    params: &FsMoveParams,
    cancel: &CancellationToken,
) -> Result<FsMoveResult, RpcError> {
    let (from, to) = ends(home, params)?;
    if from == to && params.on_conflict == OnConflict::Replace {
        return Ok(moved(to));
    }
    place(trash, params.on_conflict, &from, &to, cancel, |to| {
        tree::copy(&from, to, false, cancel)
    })
}

fn ends(home: &Path, params: &FsMoveParams) -> Result<(PathBuf, PathBuf), RpcError> {
    let from = locate(&expand(home, params.from.as_path())?)?;
    let to = locate(&expand(home, params.to.as_path())?)?;
    let is_folder = fs::symlink_metadata(&from)?.is_dir();
    if is_folder && to != from && to.starts_with(&from) {
        return Err(RpcError::new(
            ErrorCode::InsideItself,
            "the target is inside the folder",
        ));
    }
    Ok((from, to))
}

fn moved(path: PathBuf) -> FsMoveResult {
    FsMoveResult {
        path: path.into(),
        replaced: None,
    }
}

/// Runs `work` with the final name. It must fail with `exists` if that name is
/// taken, so nothing is overwritten even when another program is faster.
fn place(
    trash: &Trash,
    on_conflict: OnConflict,
    from: &Path,
    to: &Path,
    cancel: &CancellationToken,
    work: impl Fn(&Path) -> Result<(), RpcError>,
) -> Result<FsMoveResult, RpcError> {
    let result = work(to);
    let Err(error) = result else {
        return Ok(moved(to.into()));
    };
    if error.code != ErrorCode::Exists {
        return Err(error);
    }
    match on_conflict {
        OnConflict::Fail => Err(error),
        OnConflict::KeepBoth => {
            let (folder, name) = split(to)?;
            let is_folder = fs::symlink_metadata(from)?.is_dir();
            let mut name = name.to_owned();
            for _ in 0..MAX_COPIES {
                name = next_name(&name, is_folder);
                let to = folder.join(&name);
                match work(&to) {
                    Err(error) if error.code == ErrorCode::Exists => {}
                    Err(error) => return Err(error),
                    Ok(()) => return Ok(moved(to)),
                }
            }
            Err(error)
        }
        OnConflict::Replace => {
            if from.starts_with(to) {
                return Err(RpcError::new(
                    ErrorCode::InsideItself,
                    "the target holds what is moved",
                ));
            }
            let id = trash.put(to, cancel)?;
            if let Err(error) = work(to) {
                // If this fails too, the old one is still in the trash.
                let _ = trash.restore(&id);
                return Err(error);
            }
            Ok(FsMoveResult {
                path: to.into(),
                replaced: Some(id),
            })
        }
    }
}

/// `a.rs` to `A.rs`. Storage that ignores case says that the target exists,
/// although it is the same file.
fn changes_only_case(from: &Path, to: &Path) -> bool {
    let same_name = match (from.file_name(), to.file_name()) {
        (Some(from), Some(to)) => {
            from.to_string_lossy().to_lowercase() == to.to_string_lossy().to_lowercase()
        }
        _ => false,
    };
    let id = |path: &Path| -> io::Result<_> {
        let metadata = fs::symlink_metadata(path)?;
        Ok((metadata.dev(), metadata.ino()))
    };
    same_name
        && from.parent() == to.parent()
        && matches!((id(from), id(to)), (Ok(from), Ok(to)) if from == to)
}

/// `a.txt`, `a copy.txt`, `a copy 2.txt`, like VS Code.
fn next_name(name: &OsStr, is_folder: bool) -> OsString {
    const COPY: &[u8] = b" copy";
    let bytes = name.as_bytes();
    // The dot of a hidden file starts its name, not an extension.
    let dot = bytes.iter().rposition(|byte| *byte == b'.');
    let end = dot
        .filter(|dot| !is_folder && *dot > 0)
        .unwrap_or(bytes.len());
    let (stem, extension) = bytes.split_at(end);

    let digits = stem.iter().rev().take_while(|b| b.is_ascii_digit()).count();
    let (before, number) = stem.split_at(stem.len() - digits);
    let number = std::str::from_utf8(number)
        .ok()
        .and_then(|n| n.parse::<u32>().ok());
    let mut result = match (before.strip_suffix(b" "), number) {
        (Some(before), Some(number)) if before.ends_with(COPY) && number < u32::MAX => {
            [before, format!(" {}", number + 1).as_bytes()].concat()
        }
        _ if stem.ends_with(COPY) => [stem, b" 2"].concat(),
        _ => [stem, COPY].concat(),
    };
    result.extend(extension);
    OsString::from_vec(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn copies_are_named_like_in_vs_code() {
        for (name, is_folder, expected) in [
            ("a.txt", false, "a copy.txt"),
            ("a copy.txt", false, "a copy 2.txt"),
            ("a copy 9.txt", false, "a copy 10.txt"),
            ("a 9.txt", false, "a 9 copy.txt"),
            (".env", false, ".env copy"),
            ("a.tar.gz", false, "a.tar copy.gz"),
            ("Makefile", false, "Makefile copy"),
            ("v1.2", true, "v1.2 copy"),
            ("v1.2 copy", true, "v1.2 copy 2"),
        ] {
            assert_eq!(next_name(name.as_ref(), is_folder), expected);
        }
        let raw = next_name(OsStr::from_bytes(b"\xff.txt"), false);
        assert_eq!(raw.as_bytes(), b"\xff copy.txt");
    }
}
