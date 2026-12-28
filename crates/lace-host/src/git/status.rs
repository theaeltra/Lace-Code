use std::ffi::OsStr;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

use lace_proto::{ErrorCode, GitEntry, GitOperation, GitStatusResult, RpcError, WirePath};
use tokio_util::sync::CancellationToken;

use super::run::Git;

const MAX_ENTRIES: usize = 10_000;
const MAX_MESSAGE: u64 = 64 << 10;

pub async fn status(
    folder: &Path,
    cancel: &CancellationToken,
) -> Result<GitStatusResult, RpcError> {
    let Some((root, git_dir)) = repository(folder, cancel).await? else {
        return Ok(GitStatusResult::default());
    };
    let arguments = [
        "status",
        "--porcelain=v2",
        "-z",
        "--branch",
        "--untracked-files=all",
    ];
    let done = Git::new(&root, &arguments).reading().run(cancel).await?;
    let mut status = parse(&done.output);
    status.truncated |= done.is_cut;
    status.operation = operation(&git_dir);
    if status.operation.is_some() {
        status.message = suggestion(&git_dir);
    }
    status.root = Some(root.into());
    status.git_dir = Some(git_dir.into());
    Ok(status)
}

/// The top folder of the repository and the place of its data.
async fn repository(
    folder: &Path,
    cancel: &CancellationToken,
) -> Result<Option<(PathBuf, PathBuf)>, RpcError> {
    if !fs::metadata(folder)?.is_dir() {
        return Err(RpcError::new(ErrorCode::NotADirectory, "not a folder"));
    }
    let arguments = ["rev-parse", "--show-toplevel", "--absolute-git-dir"];
    let done = Git::new(folder, &arguments)
        .reading()
        .attempt(cancel)
        .await?;
    if !done.succeeded {
        let errors = done.errors();
        let has_none = ["not a git repository", "must be run in a work tree"];
        return if has_none.iter().any(|text| errors.contains(text)) {
            Ok(None)
        } else {
            Err(done.failure())
        };
    }
    let mut lines = done.output.split(|&byte| byte == b'\n');
    let mut path = || {
        lines
            .next()
            .map(|line| PathBuf::from(OsStr::from_bytes(line)))
    };
    Ok(path().zip(path()))
}

pub fn operation(git_dir: &Path) -> Option<GitOperation> {
    let marks = [
        ("rebase-merge", GitOperation::Rebase),
        ("rebase-apply", GitOperation::Rebase),
        ("MERGE_HEAD", GitOperation::Merge),
        ("CHERRY_PICK_HEAD", GitOperation::CherryPick),
        ("REVERT_HEAD", GitOperation::Revert),
    ];
    let found = marks.iter().find(|(name, _)| git_dir.join(name).exists());
    found.map(|&(_, operation)| operation)
}

/// The commit message that Git has prepared.
fn suggestion(git_dir: &Path) -> Option<String> {
    let path = git_dir.join("MERGE_MSG");
    if fs::metadata(&path).ok()?.len() > MAX_MESSAGE {
        return None;
    }
    let text = fs::read(path).ok()?;
    let text = String::from_utf8_lossy(&text);
    let lines: Vec<&str> = text.lines().filter(|line| !line.starts_with('#')).collect();
    let message = lines.join("\n").trim().to_owned();
    (!message.is_empty()).then_some(message)
}

/// Reads the output of `git status --porcelain=v2 -z --branch`.
fn parse(output: &[u8]) -> GitStatusResult {
    let mut status = GitStatusResult::default();
    // What follows the last NUL is empty, or a record that was cut off.
    let end = output.iter().rposition(|&byte| byte == 0).unwrap_or(0);
    let mut records = output[..end].split(|&byte| byte == 0);
    while let Some(record) = records.next() {
        let entry = match record.first() {
            Some(b'#') => {
                header(&String::from_utf8_lossy(record), &mut status);
                continue;
            }
            Some(b'1') => changed(record, 9, None),
            Some(b'2') => changed(record, 10, records.next()),
            Some(b'u') => changed(record, 11, None).map(|entry| GitEntry {
                conflict: true,
                ..entry
            }),
            Some(b'?') => record.get(2..).map(|path| GitEntry {
                path: wire(path),
                original: None,
                index: '.',
                worktree: '?',
                conflict: false,
                submodule: false,
            }),
            _ => None,
        };
        if let Some(entry) = entry {
            if status.entries.len() == MAX_ENTRIES {
                status.truncated = true;
                break;
            }
            status.entries.push(entry);
        }
    }
    status
}

fn header(line: &str, status: &mut GitStatusResult) {
    if let Some(commit) = line.strip_prefix("# branch.oid ") {
        status.commit = (commit != "(initial)").then(|| commit.into());
    } else if let Some(branch) = line.strip_prefix("# branch.head ") {
        status.branch = (branch != "(detached)").then(|| branch.into());
    } else if let Some(upstream) = line.strip_prefix("# branch.upstream ") {
        status.upstream = Some(upstream.into());
    } else if let Some(counts) = line.strip_prefix("# branch.ab ") {
        for count in counts.split(' ') {
            if let Some(ahead) = count.strip_prefix('+') {
                status.ahead = ahead.parse().unwrap_or(0);
            } else if let Some(behind) = count.strip_prefix('-') {
                status.behind = behind.parse().unwrap_or(0);
            }
        }
    }
}

/// A record of `fields` parts, where the path is the last one and may contain
/// spaces.
fn changed(record: &[u8], fields: usize, original: Option<&[u8]>) -> Option<GitEntry> {
    let mut parts = record.splitn(fields, |&byte| byte == b' ').skip(1);
    let letters = parts.next()?;
    let submodule = parts.next()?;
    Some(GitEntry {
        index: char::from(*letters.first()?),
        worktree: char::from(*letters.get(1)?),
        path: wire(parts.last()?),
        original: original.map(wire),
        conflict: false,
        submodule: submodule.first() == Some(&b'S'),
    })
}

fn wire(path: &[u8]) -> WirePath {
    PathBuf::from(OsStr::from_bytes(path)).into()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_every_kind_of_record() {
        let output = "# branch.oid abc\0# branch.head main\0# branch.upstream origin/main\0\
            # branch.ab +2 -3\0\
            1 .M N... 100644 100644 100644 a b src/a b.rs\0\
            2 R. N... 100644 100644 100644 a b R100 new.rs\0old name.rs\0\
            u UU N... 100644 100644 100644 100644 a b c both.rs\0\
            1 .M S.M. 160000 160000 160000 a b lib\0\
            ? new file.txt\0? cut o";
        let status = parse(output.as_bytes());
        assert_eq!(status.branch.as_deref(), Some("main"));
        assert_eq!(status.upstream.as_deref(), Some("origin/main"));
        assert_eq!((status.ahead, status.behind), (2, 3));
        let entries: Vec<_> = status
            .entries
            .iter()
            .map(|entry| {
                let path = entry.path.as_path().to_str().unwrap().to_owned();
                (path, entry.index, entry.worktree)
            })
            .collect();
        let expected = [
            ("src/a b.rs", '.', 'M'),
            ("new.rs", 'R', '.'),
            ("both.rs", 'U', 'U'),
            ("lib", '.', 'M'),
            ("new file.txt", '.', '?'),
        ];
        assert_eq!(
            entries,
            expected.map(|(path, a, b)| (path.to_owned(), a, b))
        );
        let original = status.entries[1].original.as_ref().unwrap();
        assert_eq!(original.as_path(), Path::new("old name.rs"));
        assert!(status.entries[2].conflict && status.entries[3].submodule);
    }

    #[test]
    fn a_new_repository_has_no_commit() {
        let status = parse(b"# branch.oid (initial)\0# branch.head main\0");
        assert_eq!((status.commit, status.branch), (None, Some("main".into())));
        assert!(parse(b"").entries.is_empty());
    }
}
