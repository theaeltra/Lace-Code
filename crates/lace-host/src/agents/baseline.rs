//! What the files of a project were before a turn of an agent, so that its
//! changes can be shown and reverted without touching the user's Git.
//!
//! During a turn, its folder holds `index.json` and `pack`, the contents of all
//! files one after another. Afterwards it holds `changes.json` and the earlier
//! content of each changed file.

use std::collections::HashSet;
use std::fs::{self, DirBuilder, File, Metadata, OpenOptions, Permissions};
use std::io::{self, BufWriter, Read, Write};
use std::os::unix::fs::{DirBuilderExt, FileExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime};

use lace_proto::{
    AgentRevertResult, Discarded, ErrorCode, Expected, FailedFile, FsWriteParams, RpcError,
    Version, WirePath,
};
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use similar::{Algorithm, DiffTag, capture_diff_slices_deadline};
use tokio_util::sync::CancellationToken;

use crate::files::{self, Trash};
use crate::find::walk;

/// The content of larger files is not kept.
const MAX_FILE: u64 = 5 * 1024 * 1024;
const MAX_TOTAL: u64 = 100 * 1024 * 1024;
const MAX_FILES: usize = 50_000;
/// Larger files are not read after the turn.
const MAX_READ: u64 = 20 * 1024 * 1024;
const MAX_CHANGES: usize = 10_000;
/// How many changes an event names.
const MAX_LISTED: usize = 500;
/// The lines of larger files are not counted.
const MAX_COUNTED: usize = 1024 * 1024;
const COUNTING: Duration = Duration::from_secs(10);
const KEPT_TURNS: usize = 30;
/// The kernel's clock for files can be a little behind.
const CLOCK_ERROR: i64 = 2_000_000_000;

const INDEX: &str = "index.json";
const PACK: &str = "pack";
const CHANGES: &str = "changes.json";

#[derive(Serialize, Deserialize)]
struct Index {
    /// In nanoseconds since 1970, like all times here.
    started: i64,
    is_complete: bool,
    files: Vec<Known>,
}

#[derive(Serialize, Deserialize)]
struct Known {
    path: WirePath,
    stamp: Stamp,
    mode: u32,
    /// Where the content is in the pack, and its length.
    content: Option<(u64, u64)>,
}

/// Differs when a file was written to.
#[derive(Serialize, Deserialize, PartialEq, Eq)]
struct Stamp {
    size: u64,
    modified: i64,
    changed: i64,
    inode: u64,
}

impl Stamp {
    fn new(metadata: &Metadata) -> Self {
        Self {
            size: metadata.len(),
            modified: nanoseconds(metadata.mtime(), metadata.mtime_nsec()),
            changed: nanoseconds(metadata.ctime(), metadata.ctime_nsec()),
            inode: metadata.ino(),
        }
    }
}

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum Kind {
    Created,
    Changed,
    Deleted,
}

#[derive(Serialize, Deserialize)]
struct Change {
    path: WirePath,
    change: Kind,
    mode: u32,
    /// The name of the file with the earlier content.
    before: Option<usize>,
    after: Option<Version>,
    added: Option<usize>,
    removed: Option<usize>,
}

impl Change {
    fn can_revert(&self) -> bool {
        match self.change {
            Kind::Created => self.after.is_some(),
            Kind::Changed => self.before.is_some() && self.after.is_some(),
            Kind::Deleted => self.before.is_some(),
        }
    }
}

/// The folder of one turn of a session.
pub fn folder_of(session: &Path, turn: u64) -> PathBuf {
    session.join("turns").join(turn.to_string())
}

/// Stores what the files of `project` are now.
pub fn take(
    session: &Path,
    turn: u64,
    project: &Path,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    let folder = folder_of(session, turn);
    // Never creates the folder of the session, which may be deleted by now.
    for folder in [&session.join("turns"), &folder] {
        match DirBuilder::new().mode(0o700).create(folder) {
            Err(error) if error.kind() != io::ErrorKind::AlreadyExists => return Err(error.into()),
            _ => {}
        }
    }
    forget_old(session);
    let taken = take_into(&folder, project, cancel);
    if taken.is_err() {
        forget(session, turn);
    }
    taken
}

fn take_into(folder: &Path, project: &Path, cancel: &CancellationToken) -> Result<(), RpcError> {
    let started = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map_or(0, |time| i64::try_from(time.as_nanos()).unwrap_or(i64::MAX));
    let mut index = Index {
        started,
        is_complete: true,
        files: Vec::new(),
    };
    let mut pack = BufWriter::with_capacity(256 * 1024, private_file(&folder.join(PACK))?);
    let mut total = 0;
    let (project, walk) = walk::walk(project)?;
    let mut content = Vec::new();
    for entry in walk.build() {
        if cancel.is_cancelled() {
            return Err(files::cancelled());
        }
        let Ok(entry) = entry else { continue };
        if !entry.file_type().is_some_and(|kind| kind.is_file()) {
            continue;
        }
        if index.files.len() == MAX_FILES {
            index.is_complete = false;
            break;
        }
        let (Ok(metadata), Ok(path)) = (entry.metadata(), entry.path().strip_prefix(&project))
        else {
            continue;
        };
        let size = metadata.len();
        let mut place = None;
        if size <= MAX_FILE && total + size <= MAX_TOTAL {
            content.clear();
            // One byte more tells whether the file grew.
            let read = File::open(entry.path())
                .and_then(|file| file.take(size + 1).read_to_end(&mut content));
            if read.is_ok_and(|read| read as u64 == size) {
                pack.write_all(&content)?;
                place = Some((total, size));
                total += size;
            }
        }
        index.files.push(Known {
            path: path.to_owned().into(),
            stamp: Stamp::new(&metadata),
            mode: metadata.mode() & 0o7777,
            content: place,
        });
    }
    pack.flush()?;
    store(folder, INDEX, &index)
}

/// Compares the files with those before the turn and gives the fields of the
/// `changes` event, or nothing when nothing changed.
pub fn finish(session: &Path, turn: u64, project: &Path) -> Result<Option<Value>, RpcError> {
    let folder = folder_of(session, turn);
    let index: Index = match load(&folder, INDEX) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        index => index?,
    };
    let compared = Comparison {
        folder: &folder,
        pack: File::open(folder.join(PACK))?,
        until: Instant::now() + COUNTING,
        changes: Vec::new(),
        is_incomplete: !index.is_complete,
    }
    .run(&index, project)?;
    if compared.changes.is_empty() && !compared.is_incomplete {
        forget(session, turn);
        return Ok(None);
    }
    let (changes, is_incomplete) = (compared.changes, compared.is_incomplete);
    store(&folder, CHANGES, &changes)?;
    let _ = fs::remove_file(folder.join(INDEX));
    let _ = fs::remove_file(folder.join(PACK));
    let listed: Vec<Value> = changes
        .iter()
        .take(MAX_LISTED)
        .map(|change| {
            json!({
                "path": change.path,
                "change": change.change,
                "added": change.added,
                "removed": change.removed,
                "can_revert": change.can_revert(),
            })
        })
        .collect();
    Ok(Some(json!({
        "turn": turn,
        "files": listed,
        "count": changes.len(),
        "incomplete": is_incomplete,
    })))
}

struct Comparison<'a> {
    folder: &'a Path,
    pack: File,
    until: Instant,
    changes: Vec<Change>,
    is_incomplete: bool,
}

impl Comparison<'_> {
    fn run(mut self, index: &Index, project: &Path) -> Result<Self, RpcError> {
        let (project, walk) = walk::walk(project)?;
        for known in &index.files {
            self.compare(known, &project.join(known.path.as_path()))?;
        }
        // With a part of the files, a new one cannot be told from an old one.
        if index.is_complete {
            let known: HashSet<&Path> =
                index.files.iter().map(|file| file.path.as_path()).collect();
            for entry in walk.build().flatten() {
                let Ok(path) = entry.path().strip_prefix(&project) else {
                    continue;
                };
                if !entry.file_type().is_some_and(|kind| kind.is_file()) || known.contains(path) {
                    continue;
                }
                let Ok(metadata) = entry.metadata() else {
                    continue;
                };
                // An older file was only ignored by Git before.
                if Stamp::new(&metadata).changed >= index.started - CLOCK_ERROR {
                    let now = read_now(entry.path(), &metadata);
                    let mode = metadata.mode() & 0o7777;
                    self.add(path.to_owned().into(), Kind::Created, mode, None, now)?;
                }
            }
        }
        self.changes
            .sort_by(|a, b| a.path.as_path().cmp(b.path.as_path()));
        Ok(self)
    }

    fn compare(&mut self, known: &Known, path: &Path) -> Result<(), RpcError> {
        let metadata = match path.symlink_metadata() {
            Ok(metadata) if metadata.is_file() => Some(metadata),
            Ok(_) => None,
            Err(error)
                if matches!(
                    error.kind(),
                    io::ErrorKind::NotFound | io::ErrorKind::NotADirectory
                ) =>
            {
                None
            }
            Err(_) => {
                self.is_incomplete = true;
                return Ok(());
            }
        };
        if metadata
            .as_ref()
            .is_some_and(|metadata| Stamp::new(metadata) == known.stamp)
        {
            return Ok(());
        }
        let before = match known.content {
            Some((start, length)) => {
                let mut content = vec![0; usize::try_from(length).unwrap_or(0)];
                self.pack.read_exact_at(&mut content, start)?;
                Some(content)
            }
            None => None,
        };
        let Some(metadata) = metadata else {
            return self.add(known.path.clone(), Kind::Deleted, known.mode, before, None);
        };
        let now = read_now(path, &metadata);
        let is_same = match (&before, &now) {
            (Some(before), Some(now)) => before == now,
            (None, _) => {
                let now = Stamp::new(&metadata);
                now.size == known.stamp.size && now.modified == known.stamp.modified
            }
            _ => false,
        };
        if is_same {
            return Ok(());
        }
        self.add(known.path.clone(), Kind::Changed, known.mode, before, now)
    }

    fn add(
        &mut self,
        path: WirePath,
        change: Kind,
        mode: u32,
        before: Option<Vec<u8>>,
        now: Option<Vec<u8>>,
    ) -> Result<(), RpcError> {
        if self.changes.len() == MAX_CHANGES {
            self.is_incomplete = true;
            return Ok(());
        }
        let nothing = Vec::new();
        let (old, new) = match change {
            Kind::Created => (Some(&nothing), now.as_ref()),
            Kind::Changed => (before.as_ref(), now.as_ref()),
            Kind::Deleted => (before.as_ref(), Some(&nothing)),
        };
        let lines = old
            .zip(new)
            .and_then(|(old, new)| count_lines(old, new, self.until));
        let number = self.changes.len();
        if let Some(before) = &before {
            private_file(&self.folder.join(number.to_string()))?.write_all(before)?;
        }
        self.changes.push(Change {
            path,
            change,
            mode,
            before: before.map(|_| number),
            after: now.map(|now| files::version_of(&now)),
            added: lines.map(|(added, _)| added),
            removed: lines.map(|(_, removed)| removed),
        });
        Ok(())
    }
}

fn read_now(path: &Path, metadata: &Metadata) -> Option<Vec<u8>> {
    if metadata.len() > MAX_READ {
        return None;
    }
    fs::read(path).ok()
}

/// How many lines were added and removed.
fn count_lines(old: &[u8], new: &[u8], until: Instant) -> Option<(usize, usize)> {
    let is_text = |content: &[u8]| content.len() <= MAX_COUNTED && !content.contains(&0);
    if !is_text(old) || !is_text(new) || Instant::now() >= until {
        return None;
    }
    let lines = |content| <[u8]>::split_inclusive(content, |byte| *byte == b'\n').collect();
    let (old, new): (Vec<&[u8]>, Vec<&[u8]>) = (lines(old), lines(new));
    let (mut added, mut removed) = (0, 0);
    for part in capture_diff_slices_deadline(Algorithm::Histogram, &old, &new, Some(until)) {
        let (tag, old, new) = part.as_tag_tuple();
        if tag != DiffTag::Equal {
            removed += old.len();
            added += new.len();
        }
    }
    Some((added, removed))
}

/// The content of a file before the turn.
pub fn original(session: &Path, turn: u64, path: &Path) -> Result<Vec<u8>, RpcError> {
    let folder = folder_of(session, turn);
    let changes: Vec<Change> = load(&folder, CHANGES)?;
    let before = changes
        .iter()
        .find(|change| change.path.as_path() == path)
        .and_then(|change| change.before)
        .ok_or_else(|| RpcError::new(ErrorCode::NotFound, "no earlier content"))?;
    Ok(fs::read(folder.join(before.to_string()))?)
}

/// Gives files the content from before the turn. Files that changed again
/// afterwards are left alone.
pub fn revert(
    session: &Path,
    turn: u64,
    project: &Path,
    trash: &Trash,
    paths: &[WirePath],
    cancel: &CancellationToken,
) -> Result<AgentRevertResult, RpcError> {
    let folder = folder_of(session, turn);
    let changes: Vec<Change> = load(&folder, CHANGES)?;
    let mut result = AgentRevertResult {
        reverted: Vec::new(),
        failed: Vec::new(),
    };
    for path in paths {
        let change = changes.iter().find(|change| change.path == *path);
        let reverted = match change {
            Some(change) => revert_one(&folder, project, trash, change, cancel),
            None => Err(RpcError::new(
                ErrorCode::NotFound,
                "not changed in this turn",
            )),
        };
        let path = path.clone();
        match reverted {
            Ok(id) => result.reverted.push(Discarded { path, id }),
            Err(error) => result.failed.push(FailedFile { path, error }),
        }
    }
    Ok(result)
}

/// Returns where the content that was replaced is in the trash.
fn revert_one(
    folder: &Path,
    project: &Path,
    trash: &Trash,
    change: &Change,
    cancel: &CancellationToken,
) -> Result<Option<String>, RpcError> {
    if !change.can_revert() {
        return Err(RpcError::new(
            ErrorCode::Unsupported,
            "the earlier content was not kept",
        ));
    }
    let path = project.join(change.path.as_path());
    let before = match change.before {
        Some(number) => Some(fs::read(folder.join(number.to_string()))?),
        None => None,
    };
    if change.change == Kind::Deleted {
        if path.symlink_metadata().is_ok() {
            return Err(changed_again());
        }
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        put_back(&path, before.unwrap_or_default(), change.mode, cancel)?;
        return Ok(None);
    }
    let is_unchanged = path
        .symlink_metadata()
        .is_ok_and(|metadata| metadata.is_file() && metadata.len() <= MAX_READ)
        && fs::read(&path).is_ok_and(|now| change.after == Some(files::version_of(&now)));
    if !is_unchanged {
        return Err(changed_again());
    }
    let id = trash.put(&path, cancel)?;
    if let Some(before) = before
        && let Err(error) = put_back(&path, before, change.mode, cancel)
    {
        trash.restore(&id)?;
        return Err(error);
    }
    Ok(Some(id))
}

fn put_back(
    path: &Path,
    content: Vec<u8>,
    mode: u32,
    cancel: &CancellationToken,
) -> Result<(), RpcError> {
    let params = FsWriteParams {
        path: path.to_owned().into(),
        expected: Expected::Absent,
        direct: false,
    };
    let mut content = Some(content);
    // The path is absolute, so the home folder is not used.
    files::write(Path::new("/"), &params, cancel, || Ok(content.take()))?;
    // Shared storage has no modes.
    let _ = fs::set_permissions(path, Permissions::from_mode(mode));
    Ok(())
}

fn changed_again() -> RpcError {
    RpcError::new(ErrorCode::Conflict, "the file changed after the turn")
}

/// Turns that were cut off before their files were compared.
pub fn unfinished(session: &Path) -> Vec<u64> {
    let mut turns = turns(session);
    turns.retain(|turn| {
        let folder = folder_of(session, *turn);
        folder.join(INDEX).exists() && !folder.join(CHANGES).exists()
    });
    turns
}

pub fn forget(session: &Path, turn: u64) {
    let _ = fs::remove_dir_all(folder_of(session, turn));
}

fn forget_old(session: &Path) {
    let turns = turns(session);
    for turn in turns.iter().rev().skip(KEPT_TURNS) {
        forget(session, *turn);
    }
}

fn turns(session: &Path) -> Vec<u64> {
    let Ok(entries) = fs::read_dir(session.join("turns")) else {
        return Vec::new();
    };
    let mut turns: Vec<u64> = entries
        .flatten()
        .filter_map(|entry| entry.file_name().to_str()?.parse().ok())
        .collect();
    turns.sort_unstable();
    turns
}

fn nanoseconds(seconds: i64, rest: i64) -> i64 {
    seconds.saturating_mul(1_000_000_000).saturating_add(rest)
}

fn private_file(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(path)
}

fn store(folder: &Path, name: &str, value: &impl Serialize) -> Result<(), RpcError> {
    let temporary = folder.join("new.json");
    let mut file = BufWriter::new(private_file(&temporary)?);
    serde_json::to_writer(&mut file, value).map_err(io::Error::from)?;
    file.flush()?;
    fs::rename(temporary, folder.join(name))?;
    Ok(())
}

fn load<T: DeserializeOwned>(folder: &Path, name: &str) -> io::Result<T> {
    Ok(serde_json::from_slice(&fs::read(folder.join(name))?)?)
}
