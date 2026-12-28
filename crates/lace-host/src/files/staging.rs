use std::fs::{self, DirBuilder};
use std::io;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, PoisonError};

use lace_proto::{ErrorCode, RpcError};

use super::{random_name, tree};

/// Private folders for imports that are still arriving.
pub struct Staging {
    root: PathBuf,
    /// Tells the folders of this process from what an earlier one left behind.
    own: PathBuf,
}

impl Staging {
    pub fn new(root: PathBuf) -> Self {
        Self {
            own: root.join(random_name()),
            root,
        }
    }

    /// Deletes what is left of a host that was killed.
    pub fn remove_abandoned(&self) -> io::Result<()> {
        for entry in fs::read_dir(&self.root)? {
            let path = entry?.path();
            if path != self.own {
                tree::remove(&path)?;
            }
        }
        Ok(())
    }
}

/// The folders of one connection. They are deleted together with this.
#[derive(Default)]
pub struct Staged(Mutex<Vec<PathBuf>>);

impl Staged {
    pub fn add(&self, staging: &Staging) -> io::Result<PathBuf> {
        let path = staging.own.join(random_name());
        DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(&path)?;
        self.paths(|paths| paths.push(path.clone()));
        Ok(path)
    }

    pub fn remove(&self, path: &Path) -> Result<(), RpcError> {
        let known = self.paths(|paths| {
            let index = paths.iter().position(|known| known == path);
            index.map(|index| paths.swap_remove(index))
        });
        // Nothing else may be deleted for good this way.
        let known = known.ok_or_else(|| RpcError::new(ErrorCode::NotFound, "no such folder"))?;
        Ok(tree::remove(&known)?)
    }

    fn paths<T>(&self, work: impl FnOnce(&mut Vec<PathBuf>) -> T) -> T {
        work(&mut self.0.lock().unwrap_or_else(PoisonError::into_inner))
    }
}

impl Drop for Staged {
    fn drop(&mut self) {
        for path in self.paths(std::mem::take) {
            let _ = tree::remove(&path);
        }
    }
}
