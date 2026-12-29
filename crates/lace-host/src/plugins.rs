//! Extensions with a program. They live in Termux, where Node can run them.
//! This part only stores them. The app decides which ones are started.

use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, PoisonError};

use lace_proto::{ErrorCode, PluginEntry, PluginListResult, RpcError};
use serde_json::Value;
use tokio_util::sync::CancellationToken;
use zip::ZipArchive;
use zip::result::ZipError;

use crate::files;

const MAX_ENTRIES: usize = 20_000;
const MAX_FILE: u64 = 100 << 20;
const MAX_TOTAL: u64 = 500 << 20;
const MAX_ARCHIVE: u64 = 200 << 20;
const MAX_MANIFEST: u64 = 5 << 20;
const LINKED: &str = "linked";

macro_rules! program {
    ($($name:literal),* $(,)?) => {
        [$(($name, include_str!(concat!("../../../extension-host/src/", $name)))),*]
    };
}

/// The program that runs the extensions. It always fits this host.
const PROGRAM: [(&str, &str); 18] = program![
    "api.mjs",
    "check.mjs",
    "commands.mjs",
    "config.mjs",
    "convert.mjs",
    "documents.mjs",
    "exports.mjs",
    "glob.mjs",
    "languages.mjs",
    "loader.mjs",
    "main.mjs",
    "names.mjs",
    "session.mjs",
    "types.mjs",
    "when.mjs",
    "window.mjs",
    "wire.mjs",
    "workspace.mjs",
];

pub struct Plugins {
    root: PathBuf,
    program: PathBuf,
    storage: PathBuf,
    turns: Mutex<()>,
}

impl Plugins {
    pub fn new(root: PathBuf, program: PathBuf, storage: PathBuf) -> Self {
        Self {
            root,
            program,
            storage,
            turns: Mutex::new(()),
        }
    }

    /// Deletes what is left of a host that was killed.
    pub fn remove_abandoned(&self) -> io::Result<()> {
        for entry in fs::read_dir(&self.root)? {
            let entry = entry?;
            if entry.file_name().as_encoded_bytes().starts_with(b".") {
                remove(&entry.path())?;
            }
        }
        Ok(())
    }

    pub fn list(&self) -> Result<PluginListResult, RpcError> {
        self.write_program()?;
        create_private(&self.storage)?;
        let mut plugins: Vec<PluginEntry> = self
            .folders()?
            .into_iter()
            // One that was damaged by hand must not hide the others.
            .filter_map(|folder| entry(&folder).ok())
            .collect();
        plugins.sort_by(|a, b| a.id.cmp(&b.id));
        Ok(PluginListResult {
            plugins,
            program: self.program.join("main.mjs").into(),
            storage: self.storage.clone().into(),
        })
    }

    /// Installs a `.vsix` file.
    pub fn install(
        &self,
        cancel: &CancellationToken,
        mut next: impl FnMut() -> Result<Option<Vec<u8>>, RpcError>,
    ) -> Result<PluginEntry, RpcError> {
        create_private(&self.root)?;
        let archive = Leftover(self.fresh());
        let mut file = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&archive.0)?;
        let mut size = 0;
        while let Some(part) = next()? {
            size += part.len() as u64;
            if size > MAX_ARCHIVE {
                return Err(too_large());
            }
            file.write_all(&part)?;
        }
        let fresh = Leftover(self.fresh());
        create_private(&fresh.0)?;
        unpack(file, &fresh.0, cancel)?;
        self.place(&fresh.0)
    }

    /// Uses an extension from the folder it is written in.
    pub fn link(&self, folder: &Path) -> Result<PluginEntry, RpcError> {
        create_private(&self.root)?;
        let folder = folder.canonicalize()?;
        if folder.starts_with(self.root.canonicalize()?) {
            return Err(bad("this folder is already an installed extension"));
        }
        let fresh = Leftover(self.fresh());
        std::os::unix::fs::symlink(&folder, &fresh.0)?;
        self.place(&fresh.0)
    }

    /// Where a repository can be cloned to before [`Self::adopt`].
    pub fn reserve(&self) -> Result<Leftover, RpcError> {
        create_private(&self.root)?;
        Ok(Leftover(self.fresh()))
    }

    pub fn adopt(&self, folder: &Leftover) -> Result<PluginEntry, RpcError> {
        self.place(&folder.0)
    }

    pub fn remove(&self, id: &str) -> Result<(), RpcError> {
        let _turn = self.turns.lock().unwrap_or_else(PoisonError::into_inner);
        let old = self.versions(id)?;
        if old.is_empty() {
            let message = format!("{id} is not installed");
            return Err(RpcError::new(ErrorCode::NotFound, message));
        }
        for folder in old {
            remove(&folder)?;
        }
        Ok(())
    }

    fn fresh(&self) -> PathBuf {
        self.root.join(format!(".new-{}", files::random_name()))
    }

    /// Moves a complete extension to its place, and removes other versions.
    fn place(&self, fresh: &Path) -> Result<PluginEntry, RpcError> {
        let new = entry(fresh)?;
        let _turn = self.turns.lock().unwrap_or_else(PoisonError::into_inner);
        let mut old = Vec::new();
        for folder in self.versions(&new.id)? {
            let aside = self.root.join(format!(".old-{}", files::random_name()));
            fs::rename(&folder, &aside)?;
            old.push((folder, aside));
        }
        let version = if new.linked { LINKED } else { &new.version };
        let target = self.root.join(format!("{}@{version}", new.id));
        if let Err(error) = fs::rename(fresh, &target) {
            for (folder, aside) in old {
                let _ = fs::rename(aside, folder);
            }
            return Err(error.into());
        }
        for (_, aside) in old {
            let _ = remove(&aside);
        }
        entry(&target)
    }

    fn versions(&self, id: &str) -> Result<Vec<PathBuf>, RpcError> {
        let mut folders = self.folders()?;
        folders.retain(|folder| {
            let name = folder.file_name().and_then(|name| name.to_str());
            // Neither an id nor a version can contain the `@`.
            name.and_then(|name| name.split_once('@'))
                .is_some_and(|(other, _)| other == id)
        });
        Ok(folders)
    }

    fn folders(&self) -> Result<Vec<PathBuf>, RpcError> {
        let entries = match fs::read_dir(&self.root) {
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            entries => entries?,
        };
        let mut folders = Vec::new();
        for entry in entries {
            let entry = entry?;
            if !entry.file_name().as_encoded_bytes().starts_with(b".") {
                folders.push(entry.path());
            }
        }
        Ok(folders)
    }

    fn write_program(&self) -> io::Result<()> {
        create_private(&self.program)?;
        for (name, text) in PROGRAM {
            let path = self.program.join(name);
            if fs::read(&path).is_ok_and(|old| old == text.as_bytes()) {
                continue;
            }
            // Another process may be reading the old one.
            let fresh = Leftover(self.program.join(format!(".{}", files::random_name())));
            fs::write(&fresh.0, text)?;
            fs::rename(&fresh.0, &path)?;
        }
        Ok(())
    }
}

/// Removed at the end, unless it was moved to its place.
pub struct Leftover(PathBuf);

impl Leftover {
    pub fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for Leftover {
    fn drop(&mut self) {
        let _ = remove(&self.0);
    }
}

/// Does not follow a link.
fn remove(path: &Path) -> io::Result<()> {
    if path.symlink_metadata()?.is_dir() {
        fs::remove_dir_all(path)
    } else {
        fs::remove_file(path)
    }
}

fn create_private(folder: &Path) -> io::Result<()> {
    DirBuilder::new().recursive(true).mode(0o700).create(folder)
}

fn bad(message: impl Into<String>) -> RpcError {
    RpcError::new(ErrorCode::BadExtension, message)
}

fn too_large() -> RpcError {
    RpcError::new(ErrorCode::TooLarge, "the extension is too large")
}

/// Reads and checks an extension.
fn entry(folder: &Path) -> Result<PluginEntry, RpcError> {
    let linked = folder.symlink_metadata()?.is_symlink();
    let folder = folder
        .canonicalize()
        .map_err(|_| bad("its folder is gone"))?;
    let manifest = json(&folder.join("package.json"))?
        .ok_or_else(|| bad("it has no package.json, so it is not an extension"))?;
    let name = |field: &str| {
        let text = manifest[field].as_str().unwrap_or_default();
        if is_name(text) {
            Ok(text)
        } else {
            Err(bad(format!(
                "\"{field}\" in package.json is missing or not valid"
            )))
        }
    };
    let id = format!("{}.{}", name("publisher")?, name("name")?).to_lowercase();
    let version = name("version")?.to_owned();
    let main = manifest["main"]
        .as_str()
        .ok_or_else(|| bad("it has no program (\"main\" in package.json)"))?;
    if !has_main(&folder, main) {
        return Err(bad(format!("its program {main} is missing")));
    }
    Ok(PluginEntry {
        id,
        version,
        linked,
        names: json(&folder.join("package.nls.json")).ok().flatten(),
        manifest,
        folder: folder.into(),
    })
}

/// Also used as names of folders.
fn is_name(text: &str) -> bool {
    text.len() <= 128
        && text.starts_with(|c: char| c.is_ascii_alphanumeric())
        && !text.contains("..")
        && text
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-' | '+'))
}

fn has_main(folder: &Path, main: &str) -> bool {
    ["", ".js", ".mjs", ".cjs", "/index.js"].iter().any(|end| {
        folder
            .join(format!("{main}{end}"))
            .canonicalize()
            .is_ok_and(|file| file.is_file() && file.starts_with(folder))
    })
}

fn json(path: &Path) -> Result<Option<Value>, RpcError> {
    let file = match File::open(path) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        file => file?,
    };
    let mut text = String::new();
    let size = file.take(MAX_MANIFEST + 1).read_to_string(&mut text)?;
    if size as u64 > MAX_MANIFEST {
        return Err(too_large());
    }
    serde_json::from_str(text.trim_start_matches('\u{feff}'))
        .map(Some)
        .map_err(|error| bad(format!("its package.json cannot be read: {error}")))
}

/// The archive comes from a stranger. Sizes are counted while writing, and
/// every entry becomes a regular file, so that a link in it leads nowhere.
fn unpack(archive: File, folder: &Path, cancel: &CancellationToken) -> Result<(), RpcError> {
    let mut archive = ZipArchive::new(archive).map_err(broken)?;
    if archive.len() > MAX_ENTRIES {
        return Err(too_large());
    }
    let mut left = MAX_TOTAL;
    for index in 0..archive.len() {
        if cancel.is_cancelled() {
            return Err(files::cancelled());
        }
        let mut file = archive.by_index(index).map_err(broken)?;
        let name = file.name().map_err(broken)?.into_owned();
        let parts = name.strip_suffix('/').unwrap_or(&name);
        let is_unsafe = name.contains(['\\', '\0'])
            || parts.split('/').any(|part| matches!(part, "" | "." | ".."));
        if is_unsafe {
            return Err(bad("it contains unsafe file names"));
        }
        let Some(name) = name.strip_prefix("extension/") else {
            continue;
        };
        if name.is_empty() || file.is_dir() {
            continue;
        }
        let path = folder.join(name);
        if let Some(parent) = path.parent() {
            create_private(parent)?;
        }
        let is_program = file.unix_mode().is_some_and(|mode| mode & 0o111 != 0);
        let mut target = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(if is_program { 0o700 } else { 0o600 })
            .open(&path)?;
        let most = left.min(MAX_FILE);
        let size =
            io::copy(&mut (&mut file).take(most + 1), &mut target).map_err(|error| match error
                .kind()
            {
                io::ErrorKind::InvalidData | io::ErrorKind::UnexpectedEof => {
                    bad("the file is damaged")
                }
                _ => error.into(),
            })?;
        if size > most {
            return Err(too_large());
        }
        left -= size;
    }
    Ok(())
}

fn broken(error: ZipError) -> RpcError {
    match error {
        ZipError::Io(error) => error.into(),
        _ => bad("the file is damaged, or it is no extension"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_whole_program_is_included() {
        let source = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../extension-host/src");
        let mut there: Vec<String> = fs::read_dir(source)
            .unwrap()
            .map(|entry| entry.unwrap().file_name().into_string().unwrap())
            .collect();
        there.sort();
        assert_eq!(there, PROGRAM.map(|(name, _)| name));
    }

    #[test]
    fn names_cannot_lead_elsewhere() {
        for good in ["prettier-vscode", "1.2.3", "2.0.0-beta+1", "A_b"] {
            assert!(is_name(good), "{good}");
        }
        for wrong in ["", "..", "a..b", "a/b", ".a", "-a", "a b", "é"] {
            assert!(!is_name(wrong), "{wrong}");
        }
    }
}
