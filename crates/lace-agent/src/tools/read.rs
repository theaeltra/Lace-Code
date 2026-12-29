use std::{
    cmp::Reverse,
    fmt::Write,
    fs::File,
    io::Read,
    path::{Path, PathBuf},
};

use ignore::{
    WalkBuilder,
    overrides::{Override, OverrideBuilder},
};
use lace_find::Query;

use super::{Action, Done, Front, Trouble, blocking, failed, mark};
use crate::{cut, place};

pub const MAX_FILE: u64 = 20 * 1024 * 1024;
const MAX_LINES: usize = 2_000;
const MAX_LINE: usize = 2_000;
const MAX_OUTPUT: usize = 50 * 1024;
const MAX_ENTRIES: usize = 500;
const MAX_FOUND: usize = 200;
const MAX_SEARCHED: u64 = 2 * 1024 * 1024;

/// A whole regular file. Pipes and devices would never end.
pub fn content(path: &Path) -> Result<Vec<u8>, Trouble> {
    let about = path.metadata()?;
    if about.is_dir() {
        return failed("This is a folder.");
    }
    if !about.is_file() {
        return failed("This is not a regular file.");
    }
    if about.len() > MAX_FILE {
        return failed("The file is larger than 20 MB.");
    }
    let mut content = Vec::new();
    File::open(path)?.take(MAX_FILE).read_to_end(&mut content)?;
    Ok(content)
}

fn is_binary(content: &[u8]) -> bool {
    content[..content.len().min(8_000)].contains(&0)
}

fn numbered(text: &str, first: usize, limit: usize) -> Result<String, Trouble> {
    let total = text.lines().count();
    if total == 0 {
        return Ok("(The file is empty.)".into());
    }
    if first > total {
        return failed(format!("The file has only {total} lines."));
    }
    let mut output = String::new();
    let mut next = first;
    for line in text.lines().skip(first - 1).take(limit) {
        if output.len() > MAX_OUTPUT {
            break;
        }
        let start = cut(line, MAX_LINE);
        let more = if start.len() < line.len() { "…" } else { "" };
        let _ = writeln!(output, "{next}\t{start}{more}");
        next += 1;
    }
    if next <= total {
        let _ = write!(
            output,
            "(Lines {first} to {} of {total}. Read on with offset {next}.)",
            next - 1
        );
    }
    Ok(output)
}

/// Files below a folder, as Git sees them.
fn walk(folder: &Path) -> ignore::Walk {
    const LEFT_OUT: [&str; 6] = [
        ".git",
        ".svn",
        ".hg",
        ".DS_Store",
        "node_modules",
        "bower_components",
    ];
    WalkBuilder::new(folder)
        .hidden(false)
        .require_git(false)
        .filter_entry(|entry| {
            let name = entry.file_name().to_string_lossy();
            entry.depth() == 0
                || !(LEFT_OUT.contains(&&*name) || name.starts_with(super::write::TEMPORARY))
        })
        .build()
}

fn glob(folder: &Path, pattern: &str) -> Result<Override, Trouble> {
    // A pattern that starts with `!` would turn the meaning around.
    let pattern = pattern.trim().trim_start_matches(['!']);
    let pattern = pattern.strip_prefix("./").unwrap_or(pattern);
    let mut builder = OverrideBuilder::new(folder);
    match builder.add(pattern).and_then(|builder| builder.build()) {
        Ok(glob) => Ok(glob),
        Err(error) => failed(error),
    }
}

impl<F: Front> Action<'_, F> {
    pub async fn read_file(&mut self) -> Result<Done, Trouble> {
        let place = self.project.place(self.text("path")?)?;
        self.show(&place.shown, "read", Some(&place.path), None);
        self.permit_reading(&place).await?;
        let path = place.path.clone();
        let content = blocking(move || content(&path)).await?;
        if is_binary(&content) {
            return failed("This is a binary file.");
        }
        let first = self.number("offset").unwrap_or(1).max(1);
        let limit = self
            .number("limit")
            .unwrap_or(MAX_LINES)
            .clamp(1, MAX_LINES);
        self.memory.seen.insert(place.path, mark(&content));
        numbered(&String::from_utf8_lossy(&content), first, limit).map(Done::new)
    }

    /// The folder of a call, after the user agreed to it if need be.
    async fn folder(&mut self, title: &str) -> Result<PathBuf, Trouble> {
        let place = self
            .project
            .place(self.input["path"].as_str().unwrap_or("."))?;
        self.show(title, "search", Some(&place.path), None);
        self.permit_reading(&place).await?;
        Ok(place.path)
    }

    pub async fn list_files(&mut self) -> Result<Done, Trouble> {
        let title = self.input["path"].as_str().unwrap_or(".").to_owned();
        let folder = self.folder(&title).await?;
        let entries = blocking(move || {
            let mut entries = Vec::new();
            for entry in folder.read_dir()? {
                let entry = entry?;
                let is_folder = entry.path().is_dir();
                let mut name = entry.file_name().to_string_lossy().into_owned();
                if is_folder {
                    name.push('/');
                }
                entries.push((!is_folder, name));
            }
            entries.sort();
            Ok(entries)
        })
        .await?;
        if entries.is_empty() {
            return Ok(Done::new("(The folder is empty.)".into()));
        }
        let mut output = String::new();
        for (_, name) in entries.iter().take(MAX_ENTRIES) {
            let _ = writeln!(output, "{name}");
        }
        if entries.len() > MAX_ENTRIES {
            let _ = write!(output, "(Only {MAX_ENTRIES} of {} entries.)", entries.len());
        }
        Ok(Done::new(output))
    }

    pub async fn find_files(&mut self) -> Result<Done, Trouble> {
        let pattern = self.text("pattern")?.to_owned();
        let folder = self.folder(&pattern).await?;
        let root = self.project.root.clone();
        let stopped = self.stopped.clone();
        blocking(move || {
            let glob = glob(&folder, &pattern)?;
            let mut found = Vec::new();
            for entry in walk(&folder).flatten() {
                if stopped.is_cancelled() {
                    return Err(Trouble::Stopped);
                }
                if entry.file_type().is_some_and(|kind| !kind.is_dir())
                    && glob.matched(entry.path(), false).is_whitelist()
                {
                    let changed = entry.metadata().ok().and_then(|it| it.modified().ok());
                    found.push((Reverse(changed), entry.into_path()));
                }
            }
            found.sort();
            let mut output = String::new();
            for (_, path) in found.iter().take(MAX_FOUND) {
                let _ = writeln!(
                    output,
                    "{}",
                    path.strip_prefix(&root).unwrap_or(path).display()
                );
            }
            if found.is_empty() {
                output += "(No files found.)";
            } else if found.len() > MAX_FOUND {
                let _ = write!(
                    output,
                    "(Only the {MAX_FOUND} files changed last, of {}.)",
                    found.len()
                );
            }
            Ok(Done::new(output))
        })
        .await
    }

    pub async fn search_text(&mut self) -> Result<Done, Trouble> {
        let pattern = self.text("pattern")?.to_owned();
        let ignores_case = self.input["ignore_case"].as_bool().unwrap_or(false);
        let include = self.input["include"].as_str().map(str::to_owned);
        let folder = self.folder(&pattern).await?;
        let root = self.project.root.clone();
        let stopped = self.stopped.clone();
        blocking(move || {
            let query = match Query::new(&pattern, !ignores_case, false, true) {
                Ok(query) => query,
                Err(error) => return failed(format!("The pattern is wrong: {error}")),
            };
            let include = match include.filter(|include| !include.trim().is_empty()) {
                Some(include) => Some(glob(&folder, &include)?),
                None => None,
            };
            let mut output = String::new();
            let mut left = MAX_FOUND;
            for entry in walk(&folder).flatten() {
                if stopped.is_cancelled() {
                    return Err(Trouble::Stopped);
                }
                if left == 0 || output.len() > MAX_OUTPUT {
                    output += "(There are more matches. Search more precisely.)";
                    break;
                }
                let path = entry.path();
                let is_asked_for = entry.depth() == 0;
                if !entry.file_type().is_some_and(|kind| kind.is_file())
                    || entry.metadata().map_or(true, |it| it.len() > MAX_SEARCHED)
                    || !is_asked_for
                        && (place::is_secret(path)
                            || include
                                .as_ref()
                                .is_some_and(|glob| !glob.matched(path, false).is_whitelist()))
                {
                    continue;
                }
                let Ok(content) = std::fs::read(path) else {
                    continue;
                };
                if is_binary(&content) {
                    continue;
                }
                let text = String::from_utf8_lossy(&content);
                let shown = path.strip_prefix(&root).unwrap_or(path).display();
                let mut last = 0;
                for found in lace_find::search(&text, &query, None, left) {
                    left -= 1;
                    if found.line != last {
                        let _ = writeln!(output, "{shown}:{}: {}", found.line, found.text);
                        last = found.line;
                    }
                }
            }
            if output.is_empty() {
                output += "(No matches.)";
            }
            Ok(Done::new(output))
        })
        .await
    }
}
