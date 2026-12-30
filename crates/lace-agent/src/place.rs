//! Where a path written by the model really leads.

use std::{
    io,
    path::{Component, Path, PathBuf},
};

/// Both folders are free of links.
pub struct Project {
    pub root: PathBuf,
    pub home: PathBuf,
}

pub struct Place {
    /// Free of links, so that a link cannot lead out of the project unnoticed.
    pub path: PathBuf,
    /// Relative to the project where possible.
    pub shown: String,
    pub is_inside: bool,
}

impl Project {
    pub fn new(root: &Path, home: &Path) -> io::Result<Self> {
        Ok(Self {
            root: root.canonicalize()?,
            home: home.canonicalize()?,
        })
    }

    pub fn place(&self, written: &str) -> io::Result<Place> {
        let written = written.trim();
        let full = match written.strip_prefix('~') {
            Some("") => self.home.clone(),
            Some(rest) if rest.starts_with('/') => self.home.join(&rest[1..]),
            _ => self.root.join(written),
        };
        let mut path = PathBuf::from("/");
        for part in full.components() {
            match part {
                Component::Normal(name) => {
                    path.push(name);
                    if path.symlink_metadata().is_ok() {
                        path = path.canonicalize()?;
                    }
                }
                Component::ParentDir => {
                    path.pop();
                }
                _ => {}
            }
        }
        Ok(self.at(path))
    }

    /// For a path that is known to be free of links.
    pub fn at(&self, path: PathBuf) -> Place {
        let inside = path.strip_prefix(&self.root).ok();
        let shown = match inside {
            Some(rest) if rest.as_os_str().is_empty() => ".".into(),
            Some(rest) => rest.to_string_lossy().into_owned(),
            None => path.to_string_lossy().into_owned(),
        };
        let is_inside = inside.is_some();
        Place {
            path,
            shown,
            is_inside,
        }
    }
}

impl Place {
    /// Usually contains a password or a key.
    pub fn is_secret(&self) -> bool {
        is_secret(&self.path)
    }

    /// A change here can start a program later, or change what agents may do.
    pub fn is_powerful(&self) -> bool {
        const FOLDERS: [&str; 9] = [
            ".git",
            ".lace",
            ".vscode",
            ".idea",
            ".husky",
            ".opencode",
            ".claude",
            ".gemini",
            ".codex",
        ];
        const FILES: [&str; 5] = [
            ".mcp.json",
            "opencode.json",
            "opencode.jsonc",
            ".envrc",
            ".gitmodules",
        ];
        Path::new(&self.shown).components().any(|part| {
            let name = part.as_os_str().to_string_lossy().to_lowercase();
            FOLDERS.contains(&&*name) || FILES.contains(&&*name)
        })
    }
}

pub fn is_secret(path: &Path) -> bool {
    const FILES: [&str; 9] = [
        "id_rsa",
        "id_ed25519",
        "id_ecdsa",
        "id_dsa",
        ".netrc",
        ".npmrc",
        ".pypirc",
        ".git-credentials",
        "credentials.json",
    ];
    const ENDINGS: [&str; 7] = ["pem", "p12", "pfx", "jks", "keystore", "key", "kdbx"];
    const EXAMPLES: [&str; 4] = [".example", ".sample", ".template", ".dist"];
    let lower = |name: &std::ffi::OsStr| name.to_string_lossy().to_lowercase();
    let name = path.file_name().map(lower).unwrap_or_default();
    let is_env = name == ".env"
        || name.starts_with(".env.") && !EXAMPLES.iter().any(|end| name.ends_with(end));
    is_env
        || FILES.contains(&&*name)
        || path
            .extension()
            .is_some_and(|end| ENDINGS.contains(&&*lower(end)))
        || path
            .components()
            .any(|part| [".ssh", ".gnupg"].contains(&&*lower(part.as_os_str())))
}
