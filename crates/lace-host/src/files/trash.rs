use std::fs::{self, DirBuilder};
use std::io;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, PoisonError};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use lace_proto::{ErrorCode, RpcError, WirePath};
use serde::{Deserialize, Serialize};
use tokio_util::sync::CancellationToken;

use super::{locate, random_name, tree};

const MAX_AGE: Duration = Duration::from_secs(30 * 24 * 60 * 60);
const MAX_SIZE: u64 = 1024 * 1024 * 1024;
/// Marks what is being deleted, so half of it can never be restored.
const LEAVING: &str = ".leaving";

/// Deleted files, each in `<id>/item` next to `<id>/info.json`. An id starts
/// with the time of deletion.
pub struct Trash {
    root: PathBuf,
    /// Moving or deleting one of these would break Termux or the host.
    protected: Vec<PathBuf>,
    /// Keeps restoring and purging apart.
    busy: Mutex<()>,
    max_size: u64,
}

#[derive(Serialize, Deserialize)]
struct Info {
    path: WirePath,
}

impl Trash {
    pub fn new(root: PathBuf, protected: Vec<PathBuf>) -> Self {
        let mut protected: Vec<_> = protected
            .into_iter()
            .map(|path| path.canonicalize().unwrap_or(path))
            .collect();
        protected.push(root.clone());
        Self {
            root,
            protected,
            busy: Mutex::new(()),
            max_size: MAX_SIZE,
        }
    }

    /// Takes a path from [`locate`].
    pub fn refuse_protected(&self, path: &Path) -> Result<(), RpcError> {
        if self.protected.iter().any(|kept| kept.starts_with(path)) || path.starts_with(&self.root)
        {
            return Err(RpcError::new(
                ErrorCode::PermissionDenied,
                "Termux or Lace Code needs this folder",
            ));
        }
        Ok(())
    }

    /// Moves something to the trash and returns its id.
    pub fn put(&self, path: &Path, cancel: &CancellationToken) -> Result<String, RpcError> {
        let path = locate(path)?;
        fs::symlink_metadata(&path)?;
        self.refuse_protected(&path)?;
        let id = new_id();
        let folder = self.root.join(&id);
        private_folder(&folder)?;
        let result = self.fill(&folder, &path, cancel);
        if result.is_err() && fs::symlink_metadata(folder.join("item")).is_err() {
            let _ = tree::remove(&folder);
        }
        result.map(|()| id)
    }

    fn fill(&self, folder: &Path, path: &Path, cancel: &CancellationToken) -> Result<(), RpcError> {
        // First, so nothing is ever in the trash without its origin.
        let info = Info { path: path.into() };
        fs::write(
            folder.join("info.json"),
            serde_json::to_vec(&info).map_err(io::Error::from)?,
        )?;
        let item = tree::reserve(path, &folder.join("item"))?;
        tree::relocate(path, item, cancel)?;
        Ok(())
    }

    /// Puts an item back. Fails with `exists` if its place is taken.
    pub fn restore(&self, id: &str) -> Result<PathBuf, RpcError> {
        let _busy = self.busy.lock().unwrap_or_else(PoisonError::into_inner);
        if deleted_at(id).is_none() {
            return Err(RpcError::new(ErrorCode::NotFound, "no such trash id"));
        }
        let folder = self.root.join(id);
        let info: Info = serde_json::from_slice(&fs::read(folder.join("info.json"))?)
            .map_err(io::Error::from)?;
        let path = info.path.as_path();
        let item = folder.join("item");
        fs::symlink_metadata(&item)?;
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        // Stopping halfway would help nobody.
        let path = tree::relocate(
            &item,
            tree::reserve(&item, path)?,
            &CancellationToken::new(),
        )?;
        let _ = tree::remove(&folder);
        Ok(path)
    }

    /// Makes a folder for the old content of files that are about to change. It
    /// ages like a deleted file. The content belongs into its folder `item`.
    pub fn keep(&self) -> io::Result<(String, PathBuf)> {
        let id = new_id();
        let folder = self.root.join(&id);
        private_folder(&folder.join("item"))?;
        Ok((id, folder))
    }

    /// The folder that [`Trash::keep`] has made.
    pub fn kept(&self, id: &str) -> Result<PathBuf, RpcError> {
        let folder = self.root.join(id);
        if deleted_at(id).is_none() || !folder.is_dir() {
            return Err(RpcError::new(ErrorCode::NotFound, "no such trash id"));
        }
        Ok(folder)
    }

    /// Deletes a folder of [`Trash::keep`].
    pub fn forget(&self, folder: &Path) {
        if folder.parent() == Some(&self.root) {
            let _ = tree::remove(folder);
        }
    }

    /// Deletes what is old, then the oldest until the rest fits. The newest
    /// item always stays, because the user may still want to undo.
    pub fn purge(&self) -> io::Result<()> {
        let _busy = self.busy.lock().unwrap_or_else(PoisonError::into_inner);
        let mut items = Vec::new();
        for entry in fs::read_dir(&self.root)? {
            let entry = entry?;
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.ends_with(LEAVING) {
                let _ = tree::remove(&entry.path());
            } else if let Some(time) = deleted_at(&name) {
                items.push((time, name));
            }
        }
        items.sort_unstable();
        items.reverse();
        let mut total = 0;
        for (index, (time, name)) in items.iter().enumerate() {
            let folder = self.root.join(name);
            total += size(&folder);
            let expired = now().saturating_sub(*time) > MAX_AGE;
            if index > 0 && (expired || total > self.max_size) {
                let leaving = self.root.join(format!("{name}{LEAVING}"));
                fs::rename(&folder, &leaving)?;
                let _ = tree::remove(&leaving);
            }
        }
        Ok(())
    }
}

/// Counted once, because a folder of dependencies can hold many files.
fn size(folder: &Path) -> u64 {
    let note = folder.join("size");
    if let Some(size) = fs::read_to_string(&note)
        .ok()
        .and_then(|text| text.parse().ok())
    {
        return size;
    }
    let size = tree::size(&folder.join("item"));
    let _ = fs::write(note, size.to_string());
    size
}

/// Also checks that an id cannot lead out of the trash.
fn deleted_at(id: &str) -> Option<Duration> {
    let (time, random) = id.split_once('-')?;
    let valid = random.bytes().all(|byte| byte.is_ascii_hexdigit());
    let time = time.parse().ok().filter(|_| valid)?;
    Some(Duration::from_millis(time))
}

fn new_id() -> String {
    format!("{:013}-{}", now().as_millis(), random_name())
}

fn now() -> Duration {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
}

fn private_folder(path: &Path) -> io::Result<()> {
    DirBuilder::new().recursive(true).mode(0o700).create(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DAY: Duration = Duration::from_secs(24 * 60 * 60);

    fn trash(home: &Path, max_size: u64) -> Trash {
        Trash {
            max_size,
            ..Trash::new(home.join("trash"), vec![])
        }
    }

    /// An item as if it was deleted some time ago.
    fn put(trash: &Trash, age: Duration, len: usize) -> PathBuf {
        let id = format!("{:013}-{}", (now() - age).as_millis(), random_name());
        let folder = trash.root.join(id);
        fs::create_dir_all(&folder).unwrap();
        fs::write(folder.join("item"), vec![0; len]).unwrap();
        folder
    }

    #[test]
    fn old_items_leave() {
        let home = tempfile::tempdir().unwrap();
        let trash = trash(home.path(), MAX_SIZE);
        let old = put(&trash, 31 * DAY, 1);
        let recent = put(&trash, 29 * DAY, 1);
        let half = trash.root.join(format!("0000000000001-ab{LEAVING}"));
        fs::create_dir(&half).unwrap();
        let foreign = trash.root.join("notes");
        fs::create_dir(&foreign).unwrap();
        trash.purge().unwrap();
        assert!(!old.exists() && !half.exists());
        assert!(recent.exists() && foreign.exists());
    }

    #[test]
    fn the_oldest_leave_when_space_runs_out() {
        let home = tempfile::tempdir().unwrap();
        let trash = trash(home.path(), 10_000);
        let ages = [3, 2, 1].map(|days| put(&trash, days * DAY, 4_500));
        trash.purge().unwrap();
        assert_eq!(
            ages.each_ref().map(|path| path.exists()),
            [false, true, true]
        );
    }

    #[test]
    fn the_newest_item_always_stays() {
        let home = tempfile::tempdir().unwrap();
        let trash = trash(home.path(), 10);
        let older = put(&trash, 41 * DAY, 1);
        let newest = put(&trash, 40 * DAY, 100);
        trash.purge().unwrap();
        assert!(!older.exists() && newest.exists());
    }
}
