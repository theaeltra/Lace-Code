use std::ffi::OsString;
use std::fs::{DirBuilder, File, TryLockError};
use std::io;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

const QUESTIONS: &str = "ssh-";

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

    /// A new socket for the questions of one `ssh`.
    pub fn questions(&self) -> PathBuf {
        static NEXT: AtomicU32 = AtomicU32::new(1);
        let number = NEXT.fetch_add(1, Ordering::Relaxed);
        self.state.join(format!("{QUESTIONS}{number}.sock"))
    }

    /// Removes what a host that was killed has left.
    pub fn remove_questions(&self) -> io::Result<()> {
        for entry in std::fs::read_dir(&self.state)? {
            let entry = entry?;
            if entry.file_name().to_string_lossy().starts_with(QUESTIONS) {
                std::fs::remove_file(entry.path())?;
            }
        }
        Ok(())
    }

    fn data(&self) -> PathBuf {
        self.home.join(".local/share/lace-code")
    }

    pub fn trash(&self) -> PathBuf {
        self.data().join("trash")
    }

    pub fn agents(&self) -> PathBuf {
        self.data().join("agents")
    }

    /// What the built-in agent remembers.
    pub fn conversations(&self) -> PathBuf {
        self.data().join("conversations")
    }

    /// Extensions with a program.
    pub fn extensions(&self) -> PathBuf {
        self.data().join("extensions")
    }

    /// The program that runs them.
    pub fn extension_host(&self) -> PathBuf {
        self.data().join("extension-host")
    }

    /// What they store.
    pub fn extension_storage(&self) -> PathBuf {
        self.data().join("extension-storage")
    }

    /// The engine of GitHub Copilot and what it stores.
    pub fn copilot(&self) -> PathBuf {
        self.data().join("copilot")
    }

    pub fn staging(&self) -> PathBuf {
        self.data().join("staging")
    }

    /// Folders that must not be moved or deleted, nor what contains them.
    pub fn protected(&self) -> Vec<PathBuf> {
        let mut paths = vec![
            self.home.clone(),
            self.data(),
            self.state.clone(),
            self.home.join("storage/shared"),
        ];
        paths.extend(std::env::var_os("PREFIX").map(PathBuf::from));
        paths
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
        let bin = self.data().join("bin").canonicalize()?;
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

/// Installers add their folders to the settings of an interactive shell, which
/// the host does not read.
pub fn search_path(home: &Path) -> OsString {
    let path = std::env::var_os("PATH").unwrap_or_default();
    let known: Vec<PathBuf> = std::env::split_paths(&path).collect();
    let more = [
        ".local/bin",
        ".opencode/bin",
        ".bun/bin",
        ".cargo/bin",
        ".npm-global/bin",
        "go/bin",
    ];
    let more = more.map(|folder| home.join(folder));
    let more = more.into_iter().filter(|folder| !known.contains(folder));
    std::env::join_paths(known.iter().cloned().chain(more)).unwrap_or(path)
}
