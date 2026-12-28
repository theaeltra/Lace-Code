use std::fs::{DirBuilder, File, TryLockError};
use std::io;
use std::os::unix::fs::DirBuilderExt;
use std::path::PathBuf;

/// Where the host keeps its own files.
#[derive(Clone)]
pub struct Paths {
    pub home: PathBuf,
    /// Only the user may enter it, which protects the socket.
    state: PathBuf,
    pub socket: PathBuf,
}

/// Held for as long as this process is the host.
pub struct Lock(#[expect(dead_code, reason = "closing the file releases the lock")] File);

impl Paths {
    pub fn find() -> io::Result<Self> {
        let home = std::env::home_dir()
            .filter(|home| home.is_absolute())
            .ok_or_else(|| io::Error::other("HOME is not set"))?;
        let state = home.join(".local/state/lace-code");
        Ok(Self {
            socket: state.join("host.sock"),
            home,
            state,
        })
    }

    pub fn create(&self) -> io::Result<()> {
        DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(&self.state)
    }

    /// `None` while another process is the host. The system releases the lock
    /// even if that process is killed.
    pub fn try_lock(&self) -> io::Result<Option<Lock>> {
        let file = File::create(self.state.join("host.lock"))?;
        match file.try_lock() {
            Ok(()) => Ok(Some(Lock(file))),
            Err(TryLockError::WouldBlock) => Ok(None),
            Err(TryLockError::Error(error)) => Err(error),
        }
    }

    /// Removes the binaries of other versions. Does nothing when this program
    /// was not started from the folder the bootstrap script installs to.
    pub fn remove_other_versions(&self) -> io::Result<()> {
        let bin = self
            .home
            .join(".local/share/lace-code/bin")
            .canonicalize()?;
        let program = std::env::current_exe()?.canonicalize()?;
        let Some(current) = program.parent().filter(|dir| dir.parent() == Some(&bin)) else {
            return Ok(());
        };
        for entry in std::fs::read_dir(&bin)? {
            let entry = entry?;
            if entry.file_type()?.is_dir() && entry.path() != current {
                std::fs::remove_dir_all(entry.path())?;
            }
        }
        Ok(())
    }
}
