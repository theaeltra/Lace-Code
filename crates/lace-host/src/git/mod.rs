//! Source control through the user's own Git, with its settings, hooks, and
//! credentials.

mod change;
mod run;
mod status;
mod sync;

use std::ffi::{OsStr, OsString};
use std::os::unix::ffi::OsStrExt;
use std::path::{Component, Path};

use lace_proto::{ErrorCode, GitSide, RpcError, WirePath};
use tokio_util::sync::CancellationToken;

pub use change::{commit, discard, stage, stage_content, unstage};
use run::Git;
pub use run::MAX_OUTPUT;
pub use status::status;
pub use sync::{branches, clone, run, switch};

/// The content of a file in the last commit or in the index, and its id.
pub async fn content(
    folder: &Path,
    path: &WirePath,
    side: GitSide,
    cancel: &CancellationToken,
) -> Result<(Vec<u8>, String), RpcError> {
    let path = relative(path)?;
    let mut name = OsString::from(match side {
        GitSide::Head => "HEAD:",
        GitSide::Index => ":0:",
    });
    name.push(path);
    let found = Git::new(folder, &["rev-parse", "--verify", "-q"])
        .arg(name)
        .reading()
        .attempt(cancel)
        .await?;
    if !found.succeeded {
        return Err(RpcError::new(ErrorCode::NotFound, "not in this version"));
    }
    let id = String::from_utf8_lossy(&found.output).trim().to_owned();
    let blob = Git::new(folder, &["cat-file", "blob", &id])
        .reading()
        .run(cancel)
        .await?;
    if blob.is_cut {
        return Err(RpcError::new(ErrorCode::TooLarge, "too large to compare"));
    }
    Ok((blob.output, id))
}

/// A path inside the repository, as Git names it.
fn relative(path: &WirePath) -> Result<&OsStr, RpcError> {
    let path = path.as_path();
    let is_inside = path
        .components()
        .all(|part| matches!(part, Component::Normal(_)));
    if is_inside && !path.as_os_str().is_empty() {
        Ok(path.as_os_str())
    } else {
        Err(RpcError::new(
            ErrorCode::PermissionDenied,
            "not a path inside the repository",
        ))
    }
}

/// Paths for `--pathspec-from-file=- --pathspec-file-nul`.
fn list(paths: &[WirePath]) -> Result<Vec<u8>, RpcError> {
    let mut list = Vec::new();
    for path in paths {
        list.extend_from_slice(relative(path)?.as_bytes());
        list.push(0);
    }
    Ok(list)
}
