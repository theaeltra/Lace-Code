use std::collections::HashMap;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use lace_proto::{
    Discarded, ErrorCode, GitCommitParams, GitStageContentParams, RpcError, WirePath,
};
use tokio_util::sync::CancellationToken;

use super::run::Git;
use super::{list, relative, status};
use crate::files::Trash;

const FROM_INPUT: [&str; 2] = ["--pathspec-from-file=-", "--pathspec-file-nul"];

pub async fn stage(
    folder: &Path,
    paths: &[WirePath],
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    on_paths(folder, &["add", "-A"], paths, cancel).await
}

pub async fn unstage(
    folder: &Path,
    paths: &[WirePath],
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    on_paths(folder, &["reset", "-q"], paths, cancel).await
}

/// Without paths Git would act on everything, so nothing is done then.
async fn on_paths(
    folder: &Path,
    command: &[&str],
    paths: &[WirePath],
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    if !paths.is_empty() {
        let arguments = [command, &FROM_INPUT].concat();
        let git = Git::new(folder, &arguments).input(list(paths)?).literal();
        git.run(cancel).await?;
    }
    Ok(())
}

/// Puts `content` into the index and leaves the file alone. The app uses this
/// to stage a part of the changes in a file.
pub async fn stage_content(
    folder: &Path,
    params: &GitStageContentParams,
    content: Vec<u8>,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    let path = relative(&params.path)?;
    let listed = Git::new(folder, &["ls-files", "-s", "-z", "--"])
        .arg(path)
        .literal()
        .reading()
        .run(cancel)
        .await?;
    // Mode, id, and stage, then a tab and the path.
    let listed = String::from_utf8_lossy(&listed.output).into_owned();
    let fields: Vec<&str> = listed.split([' ', '\t']).take(3).collect();
    let (mode, id) = match fields[..] {
        [mode, id, "0"] => (mode.to_owned(), Some(id)),
        [_, _, _] => return Err(changed()),
        _ => {
            let metadata = tokio::fs::metadata(folder.join(path)).await;
            let runs = metadata.is_ok_and(|file| file.permissions().mode() & 0o111 != 0);
            (if runs { "100755" } else { "100644" }.to_owned(), None)
        }
    };
    if id != params.expected.as_deref() {
        return Err(changed());
    }
    let stored = Git::new(folder, &["hash-object", "-w", "--stdin"])
        .input(content)
        .run(cancel)
        .await?;
    let stored = String::from_utf8_lossy(&stored.output).trim().to_owned();
    let mut entry = std::ffi::OsString::from(format!("{mode},{stored},"));
    entry.push(path);
    Git::new(folder, &["update-index", "--add", "--cacheinfo"])
        .arg(entry)
        .run(cancel)
        .await?;
    Ok(())
}

fn changed() -> RpcError {
    RpcError::new(ErrorCode::Conflict, "the staged version has changed")
}

/// Brings files back to their staged version. What they contain now goes to
/// the trash first, and so do files that Git does not know.
pub async fn discard(
    folder: &Path,
    trash: &Trash,
    paths: &[WirePath],
    cancel: &CancellationToken,
) -> Result<Vec<Discarded>, RpcError> {
    if paths.is_empty() {
        return Ok(Vec::new());
    }
    let status = status(folder, cancel).await?;
    let entries: HashMap<&Path, _> = status
        .entries
        .iter()
        .map(|entry| (entry.path.as_path(), entry))
        .collect();
    let mut discarded = Vec::new();
    let mut to_trash = Vec::new();
    let mut to_restore = Vec::new();
    for path in paths {
        relative(path)?;
        let Some(entry) = entries.get(path.as_path()) else {
            continue;
        };
        if entry.conflict {
            let message = "a file with conflicts cannot be discarded";
            return Err(RpcError::new(ErrorCode::Conflict, message));
        }
        let is_folder = path
            .as_path()
            .as_os_str()
            .as_encoded_bytes()
            .ends_with(b"/");
        match entry.worktree {
            '.' => continue,
            _ if entry.submodule || is_folder => return Err(unsupported()),
            '?' => to_trash.push(discarded.len()),
            'M' | 'T' => {
                to_trash.push(discarded.len());
                to_restore.push(path.clone());
            }
            'D' => to_restore.push(path.clone()),
            _ => return Err(unsupported()),
        }
        discarded.push(Discarded {
            path: path.clone(),
            id: None,
        });
    }

    let result = tokio::task::block_in_place(|| {
        to_trash.iter().try_for_each(|&index| {
            let item: &mut Discarded = &mut discarded[index];
            item.id = Some(trash.put(&folder.join(item.path.as_path()), cancel)?);
            Ok(())
        })
    });
    let result = match result {
        // From here on it is quick, and half of it would be worse than all.
        Ok(()) => {
            on_paths(
                folder,
                &["restore", "--worktree"],
                &to_restore,
                &CancellationToken::new(),
            )
            .await
        }
        Err(error) => Err(error),
    };
    if let Err(error) = result {
        tokio::task::block_in_place(|| put_back(folder, trash, &discarded));
        return Err(error);
    }
    Ok(discarded)
}

fn unsupported() -> RpcError {
    RpcError::new(
        ErrorCode::Unsupported,
        "only changes in files can be discarded",
    )
}

fn put_back(folder: &Path, trash: &Trash, discarded: &[Discarded]) {
    for item in discarded {
        if let Some(id) = &item.id {
            let path: PathBuf = folder.join(item.path.as_path());
            // Git may have written the staged version there already.
            if path.symlink_metadata().is_ok() {
                let _ = trash.put(&path, &CancellationToken::new());
            }
            let _ = trash.restore(id);
        }
    }
}

pub async fn commit(
    folder: &Path,
    params: &GitCommitParams,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    let mut arguments = vec!["commit"];
    if params.amend {
        arguments.push("--amend");
    }
    let message = params.message.trim();
    let git = if message.is_empty() && params.amend {
        arguments.push("--no-edit");
        Git::new(folder, &arguments)
    } else {
        arguments.extend(["-F", "-"]);
        // Without a message Git explains what is missing.
        Git::new(folder, &arguments).input(format!("{message}\n").into_bytes())
    };
    git.run(cancel).await?;
    Ok(())
}
