use std::fs;
use std::path::Path;
use std::sync::{Mutex, PoisonError};

use ignore::WalkState;
use ignore::gitignore::{Gitignore, GitignoreBuilder};
use lace_find::Query;
use lace_proto::{ErrorCode, FindTextParams, FindTextResult, FoundText, RpcError};
use tokio_util::sync::CancellationToken;

use super::walk::walk;
use super::{MAX_SIZE, compile};
use crate::files;

const MOST: usize = 20_000;
/// A file with a zero byte near its start is not text.
const LOOK_AHEAD: usize = 8_000;

struct Progress {
    found: FindTextResult,
    error: Option<RpcError>,
}

/// Hands each file with matches to `send` as soon as it was read.
pub fn search(
    home: &Path,
    params: &FindTextParams,
    cancel: &CancellationToken,
    send: impl Fn(&[u8]) -> Result<(), RpcError> + Sync,
) -> Result<FindTextResult, RpcError> {
    let query = compile(&params.query)?;
    let include = patterns(&params.include)?;
    let exclude = patterns(&params.exclude)?;
    let folder = files::expand(home, params.folder.as_path())?;
    let (start, walk) = walk(&folder)?;
    let progress = Mutex::new(Progress {
        found: FindTextResult {
            files: 0,
            matches: 0,
            truncated: false,
            skipped: Vec::new(),
        },
        error: None,
    });
    walk.build_parallel().run(|| {
        Box::new(|entry| {
            if cancel.is_cancelled() {
                return WalkState::Quit;
            }
            let Ok(entry) = entry else {
                return WalkState::Continue;
            };
            let Ok(path) = entry.path().strip_prefix(&start) else {
                return WalkState::Continue;
            };
            let kind = entry.file_type();
            let is_folder = kind.is_some_and(|kind| kind.is_dir());
            if entry.depth() == 0 {
                return WalkState::Continue;
            }
            if covers(&exclude, path, is_folder) {
                return WalkState::Skip;
            }
            // Linked files are left out, or a match would be listed twice.
            if !kind.is_some_and(|kind| kind.is_file())
                || !include.is_empty() && !covers(&include, path, false)
            {
                return WalkState::Continue;
            }
            if params.skip.iter().any(|skip| skip.as_path() == path) {
                let mut progress = progress.lock().unwrap_or_else(PoisonError::into_inner);
                progress.found.skipped.push(path.into());
                return WalkState::Continue;
            }
            let Some(mut found) = search_file(entry.path(), &query, params) else {
                return WalkState::Continue;
            };
            found.path = path.into();
            let mut progress = progress.lock().unwrap_or_else(PoisonError::into_inner);
            if progress.found.truncated || progress.error.is_some() {
                return WalkState::Quit;
            }
            let room = MOST - progress.found.matches as usize;
            if found.matches.len() > room {
                found.matches.truncate(room);
                progress.found.truncated = true;
            }
            if !found.matches.is_empty() {
                progress.found.files += 1;
                progress.found.matches += found.matches.len() as u32;
                if let Err(error) = line(&found).and_then(|line| send(&line)) {
                    progress.error = Some(error);
                }
            }
            if progress.found.truncated || progress.error.is_some() {
                WalkState::Quit
            } else {
                WalkState::Continue
            }
        })
    });
    let progress = progress
        .into_inner()
        .unwrap_or_else(PoisonError::into_inner);
    match progress.error {
        _ if cancel.is_cancelled() => Err(files::cancelled()),
        Some(error) => Err(error),
        None => Ok(progress.found),
    }
}

/// Files that cannot be read are left out like those that are not text.
fn search_file(path: &Path, query: &Query, params: &FindTextParams) -> Option<FoundText> {
    if fs::metadata(path).ok()?.len() > MAX_SIZE {
        return None;
    }
    let content = fs::read(path).ok()?;
    if content.iter().take(LOOK_AHEAD).any(|&byte| byte == 0) {
        return None;
    }
    let text = str::from_utf8(&content).ok()?;
    // One more than fits, to notice that there are more.
    let matches = lace_find::search(text, query, params.replacement.as_deref(), MOST + 1);
    (!matches.is_empty()).then(|| FoundText {
        path: path.into(),
        version: files::version_of(&content),
        matches,
    })
}

fn line(found: &FoundText) -> Result<Vec<u8>, RpcError> {
    let mut line = serde_json::to_vec(found).map_err(std::io::Error::from)?;
    line.push(b'\n');
    Ok(line)
}

/// Reads patterns such as `src, *.{js,ts}`.
fn patterns(text: &str) -> Result<Gitignore, RpcError> {
    let bad = |error: ignore::Error| RpcError::new(ErrorCode::BadPattern, error.to_string());
    let mut builder = GitignoreBuilder::new("");
    let mut depth = 0;
    let parts = text.split(|c| {
        match c {
            '{' => depth += 1,
            '}' => depth -= 1,
            _ => {}
        }
        c == ',' && depth <= 0
    });
    for part in parts {
        let part = part.trim();
        // As people write it for the top folder.
        let part = match part.strip_prefix("./") {
            Some(rest) => format!("/{rest}"),
            None => part.to_owned(),
        };
        builder.add_line(None, &part).map_err(bad)?;
    }
    builder.build().map_err(bad)
}

fn covers(patterns: &Gitignore, path: &Path, is_folder: bool) -> bool {
    patterns
        .matched_path_or_any_parents(path, is_folder)
        .is_ignore()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn patterns_work_like_in_ignore_files() {
        let matches =
            |text: &str, path: &str| covers(&patterns(text).unwrap(), Path::new(path), false);
        assert!(matches("*.rs", "a/b.rs"));
        assert!(matches("src", "a/src/b.rs"));
        assert!(matches("a, *.{js,ts}", "b/c.ts"));
        assert!(matches("./src", "src/a.rs"));
        assert!(!matches("./src", "b/src/a.rs"));
        assert!(!matches("", "a"));
        assert_eq!(patterns("a{b").unwrap_err().code, ErrorCode::BadPattern);
    }
}
