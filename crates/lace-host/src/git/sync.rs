use std::path::Path;

use lace_link::Sender;
use lace_proto::{ErrorCode, GitAction, GitBranch, GitOperation, GitSwitchAction, RpcError};
use tokio_util::sync::CancellationToken;

use super::run::Git;
use super::status;
use crate::files;

pub async fn branches(
    folder: &Path,
    cancel: &CancellationToken,
) -> Result<Vec<GitBranch>, RpcError> {
    let format = "--format=%(refname)%00%(HEAD)%00%(upstream:short)%00%(symref)%00\
        %(committerdate:unix)%00%(contents:subject)";
    let arguments = [
        "for-each-ref",
        "--sort=-committerdate",
        "--count=2000",
        format,
        "refs/heads",
        "refs/remotes",
    ];
    let done = Git::new(folder, &arguments).reading().run(cancel).await?;
    let text = String::from_utf8_lossy(&done.output);
    Ok(text.lines().filter_map(branch).collect())
}

fn branch(line: &str) -> Option<GitBranch> {
    let mut fields = line.splitn(6, '\0');
    let name = fields.next()?;
    let (name, remote) = match name.strip_prefix("refs/heads/") {
        Some(name) => (name, false),
        None => (name.strip_prefix("refs/remotes/")?, true),
    };
    let current = fields.next()? == "*";
    let upstream = Some(fields.next()?).filter(|name| !name.is_empty());
    // `origin/HEAD` only points at another branch.
    if !fields.next()?.is_empty() {
        return None;
    }
    Some(GitBranch {
        name: name.into(),
        remote,
        current,
        upstream: upstream.map(Into::into),
        time: fields.next()?.parse().unwrap_or(0),
        subject: fields.next()?.into(),
    })
}

pub async fn switch(
    folder: &Path,
    branch: &str,
    action: GitSwitchAction,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    // Would be read as an option. Git allows no such names either.
    if branch.is_empty() || branch.starts_with('-') {
        let message = format!("'{branch}' is not a valid branch name");
        return Err(RpcError::new(ErrorCode::GitFailed, message));
    }
    let option = match action {
        GitSwitchAction::Switch => "--no-guess",
        GitSwitchAction::Create => "--create",
        GitSwitchAction::Track => "--track",
    };
    let git = Git::new(folder, &["switch", option, branch]);
    git.run(cancel).await?;
    Ok(())
}

pub async fn run(
    folder: &Path,
    action: GitAction,
    output: &Sender,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    let remote;
    let arguments: Vec<&str> = match action {
        GitAction::Init => vec!["init"],
        GitAction::Fetch => vec!["fetch", "--progress"],
        GitAction::Pull => vec!["pull", "--progress"],
        GitAction::PullMerge => vec!["pull", "--progress", "--no-rebase"],
        GitAction::PullRebase => vec!["pull", "--progress", "--rebase"],
        GitAction::Push => vec!["push", "--progress"],
        GitAction::Publish => {
            remote = first_remote(folder, cancel).await?;
            vec!["push", "--progress", "-u", &remote, "HEAD"]
        }
        GitAction::Abort => vec![unfinished(folder, cancel).await?, "--abort"],
        GitAction::Continue => vec![unfinished(folder, cancel).await?, "--continue"],
    };
    let git = Git::new(folder, &arguments).progress(output);
    git.run(cancel).await?;
    Ok(())
}

async fn first_remote(folder: &Path, cancel: &CancellationToken) -> Result<String, RpcError> {
    let done = Git::new(folder, &["remote"]).reading().run(cancel).await?;
    let names = String::from_utf8_lossy(&done.output).into_owned();
    let origin = names.lines().find(|&name| name == "origin");
    let name = origin.or_else(|| names.lines().next());
    name.map(Into::into)
        .ok_or_else(|| RpcError::new(ErrorCode::NotFound, "no remote repository is set"))
}

async fn unfinished(folder: &Path, cancel: &CancellationToken) -> Result<&'static str, RpcError> {
    match status(folder, cancel).await?.operation {
        Some(GitOperation::Merge) => Ok("merge"),
        Some(GitOperation::Rebase) => Ok("rebase"),
        Some(GitOperation::CherryPick) => Ok("cherry-pick"),
        Some(GitOperation::Revert) => Ok("revert"),
        None => Err(RpcError::new(ErrorCode::NotFound, "nothing is in progress")),
    }
}

/// Clones next to the target first, so that a project is either complete or
/// not there.
pub async fn clone(
    url: &str,
    target: &Path,
    output: &Sender,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    if target.symlink_metadata().is_ok() {
        return Err(taken());
    }
    let parent = target
        .parent()
        .ok_or_else(|| RpcError::new(ErrorCode::NotFound, "no such folder"))?;
    tokio::fs::create_dir_all(parent).await?;
    let unfinished = parent.join(format!(".lace-clone-{}", files::random_name()));
    let cloned = Git::new(parent, &["clone", "--progress", "--"])
        .arg(url.trim())
        .arg(&unfinished)
        .progress(output)
        .run(cancel)
        .await;
    let result = match cloned {
        Ok(_) if target.symlink_metadata().is_ok() => Err(taken()),
        Ok(_) => tokio::fs::rename(&unfinished, target)
            .await
            .map_err(Into::into),
        Err(error) => Err(error),
    };
    if result.is_err() {
        let _ = tokio::fs::remove_dir_all(&unfinished).await;
    }
    result
}

fn taken() -> RpcError {
    RpcError::new(ErrorCode::Exists, "this name is taken")
}
