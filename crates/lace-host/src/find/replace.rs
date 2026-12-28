use std::fs;
use std::io;
use std::path::{Component, Path, PathBuf};

use lace_find::Query;
use lace_proto::{
    ErrorCode, Expected, FailedFile, FindReplaceParams, FindReplaceResult, FindUndoParams,
    FindUndoResult, FsReadParams, FsWriteParams, ReplaceIn, RpcError, Version, WirePath,
};
use serde::{Deserialize, Serialize};
use tokio_util::sync::CancellationToken;

use super::{MAX_SIZE, compile};
use crate::files::{self, Trash};

const LIST: &str = "replaced.json";

/// What was changed. The old content of each file is in `item/<number>`.
#[derive(Serialize, Deserialize)]
struct Replaced {
    folder: WirePath,
    files: Vec<Changed>,
}

#[derive(Serialize, Deserialize)]
struct Changed {
    path: WirePath,
    /// After the change. Anything newer must not be overwritten.
    version: Version,
}

/// Goes on after a file that failed. Stopping puts everything back, because the
/// app would not learn how to undo it.
pub fn replace(
    home: &Path,
    trash: &Trash,
    params: &FindReplaceParams,
    cancel: &CancellationToken,
) -> Result<FindReplaceResult, RpcError> {
    let query = compile(&params.query)?;
    let folder = files::expand(home, params.folder.as_path())?;
    let (id, kept) = trash.keep()?;
    let mut done = Replaced {
        folder: folder.clone().into(),
        files: Vec::new(),
    };
    let mut matches = 0;
    let mut failed = Vec::new();
    for file in &params.files {
        if cancel.is_cancelled() {
            take_back(home, trash, &kept, &done);
            return Err(files::cancelled());
        }
        let original = original(&kept, done.files.len());
        match replace_in(home, &folder, file, &query, &params.replacement, &original) {
            Ok(Some((version, count))) => {
                matches += count;
                done.files.push(Changed {
                    path: file.path.clone(),
                    version,
                });
            }
            Ok(None) => {}
            Err(error) => failed.push(FailedFile {
                path: file.path.clone(),
                error,
            }),
        }
    }
    if done.files.is_empty() {
        trash.forget(&kept);
    } else if let Err(error) = note(&kept, &done) {
        take_back(home, trash, &kept, &done);
        return Err(error.into());
    }
    Ok(FindReplaceResult {
        id: (!done.files.is_empty()).then_some(id),
        files: done.files.len() as u32,
        matches,
        failed,
    })
}

/// Returns nothing when the file stays the same.
fn replace_in(
    home: &Path,
    folder: &Path,
    file: &ReplaceIn,
    query: &Query,
    template: &str,
    original: &Path,
) -> Result<Option<(Version, u32)>, RpcError> {
    let path = inside(folder, file.path.as_path())?;
    let mut content = Vec::new();
    let params = FsReadParams {
        path: path.clone().into(),
        limit: Some(MAX_SIZE),
    };
    let read = files::read(home, &params, &CancellationToken::new(), |bytes| {
        content.extend_from_slice(bytes);
        Ok(())
    })?;
    if read.version != file.version {
        return Err(RpcError::new(
            ErrorCode::Conflict,
            "the file has changed since the search",
        ));
    }
    let text = String::from_utf8(content)
        .map_err(|_| RpcError::new(ErrorCode::Unsupported, "the file is not text"))?;
    let (new, count) = lace_find::replace(&text, query, template, &file.matches);
    if new == text {
        return Ok(None);
    }
    fs::write(original, &text)?;
    let version = write(home, path, new.into_bytes(), file.version.clone())?;
    Ok(Some((version, count)))
}

/// Files that have changed again stay as they are. Those can be tried again.
pub fn undo(
    home: &Path,
    trash: &Trash,
    params: &FindUndoParams,
) -> Result<FindUndoResult, RpcError> {
    let kept = trash.kept(&params.id)?;
    let done: Replaced =
        serde_json::from_slice(&fs::read(kept.join(LIST))?).map_err(io::Error::from)?;
    let result = put_back(home, &kept, &done);
    if result.failed.is_empty() {
        trash.forget(&kept);
    }
    Ok(result)
}

fn put_back(home: &Path, kept: &Path, done: &Replaced) -> FindUndoResult {
    let mut result = FindUndoResult {
        files: 0,
        failed: Vec::new(),
    };
    for (number, file) in done.files.iter().enumerate() {
        let restored = inside(done.folder.as_path(), file.path.as_path()).and_then(|path| {
            let content = fs::read(original(kept, number))?;
            write(home, path, content, file.version.clone())
        });
        match restored {
            Ok(_) => result.files += 1,
            Err(error) => result.failed.push(FailedFile {
                path: file.path.clone(),
                error,
            }),
        }
    }
    result
}

/// Keeps the old content when some of it could not be put back.
fn take_back(home: &Path, trash: &Trash, kept: &Path, done: &Replaced) {
    if put_back(home, kept, done).failed.is_empty() {
        trash.forget(kept);
    }
}

fn note(kept: &Path, done: &Replaced) -> io::Result<()> {
    fs::write(kept.join(LIST), serde_json::to_vec(done)?)
}

fn original(kept: &Path, number: usize) -> PathBuf {
    kept.join("item").join(number.to_string())
}

fn write(
    home: &Path,
    path: PathBuf,
    content: Vec<u8>,
    expected: Version,
) -> Result<Version, RpcError> {
    let params = FsWriteParams {
        path: path.into(),
        expected: Expected::Version(expected),
        direct: false,
    };
    let mut content = Some(content);
    let next = || Ok(content.take());
    Ok(files::write(home, &params, &CancellationToken::new(), next)?.version)
}

/// The search returns paths inside the folder, so nothing else is accepted.
fn inside(folder: &Path, path: &Path) -> Result<PathBuf, RpcError> {
    let is_inside = path
        .components()
        .all(|part| matches!(part, Component::Normal(_)));
    if !is_inside {
        return Err(RpcError::new(
            ErrorCode::PermissionDenied,
            "the path leaves the folder",
        ));
    }
    Ok(folder.join(path))
}
