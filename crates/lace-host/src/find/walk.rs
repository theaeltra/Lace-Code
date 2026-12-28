use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use ignore::{DirEntry, WalkBuilder};

use crate::files::TEMPORARY;

const THREADS: usize = 4;

/// Never searched, as in VS Code.
const LEFT_OUT: [&str; 6] = [
    ".git",
    ".svn",
    ".hg",
    ".DS_Store",
    "node_modules",
    "bower_components",
];

/// Walks the files of a project without those that Git ignores. Linked files
/// are included, linked folders are not. Ignore files are only read, so this is
/// safe in a folder that nobody trusts yet.
pub fn walk(folder: &Path) -> io::Result<(PathBuf, WalkBuilder)> {
    let folder = folder.canonicalize()?;
    if !folder.is_dir() {
        return Err(io::ErrorKind::NotADirectory.into());
    }
    let mut walk = WalkBuilder::new(&folder);
    walk.hidden(false)
        .require_git(false)
        .threads(THREADS)
        .filter_entry(|entry| entry.depth() == 0 || !is_left_out(entry));
    Ok((folder, walk))
}

fn is_left_out(entry: &DirEntry) -> bool {
    let name = entry.file_name();
    LEFT_OUT.iter().any(|left_out| name == *left_out)
        || name.as_encoded_bytes().starts_with(TEMPORARY.as_bytes())
}

pub fn is_file(entry: &DirEntry) -> bool {
    entry.file_type().is_some_and(|kind| {
        kind.is_file()
            || kind.is_symlink()
                && fs::metadata(entry.path()).is_ok_and(|metadata| metadata.is_file())
    })
}
