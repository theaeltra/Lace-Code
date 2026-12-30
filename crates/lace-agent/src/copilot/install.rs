//! Puts GitHub's engine on the phone, when the user asks for it. It is far larger than Lace, so it
//! is not part of the app.

use std::fs::{self, DirBuilder, Permissions};
use std::io;
use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use sha2::{Digest, Sha512};
use tokio::fs::File;
use tokio::io::AsyncWriteExt;
use tokio::process::Command;
use tokio::sync::{Mutex, watch};
use tokio::time::sleep;

use super::engine::{CERTIFICATES, LOADER, PROGRAM};
use crate::http::{ApiError, Call, Http};

const VERSION: &str = "2.0.16";
/// A connection of a phone breaks now and then.
const ATTEMPTS: usize = 5;

/// One download, and the files that are taken out of it.
struct Archive<'a> {
    url: &'a str,
    sha512: &'a str,
    size: u64,
    files: &'a [(&'a str, &'a str)],
}

/// The engine is made for Linux and not for Android, so it comes with the C library, the TLS
/// library, and the certificates of a small Linux.
const ARCHIVES: [Archive<'static>; 2] = [
    Archive {
        url: "https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.1-aarch64.tar.gz",
        sha512: "1d5a6f3634c6645dc84ee5d99395ae28d2202b752c19ee82601f92897a6a9d732715639966df64e6b39d97c7045583aab1b23942b829352be29ca4d0869ec22e",
        size: 4_048_131,
        files: &[
            ("./lib/ld-musl-aarch64.so.1", LOADER),
            ("./usr/lib/libssl.so.3", "usr/lib/libssl.so.3"),
            ("./usr/lib/libcrypto.so.3", "usr/lib/libcrypto.so.3"),
            ("./etc/ssl/certs/ca-certificates.crt", CERTIFICATES),
        ],
    },
    Archive {
        url: "https://registry.npmjs.org/@microsoft/copilot-sdk-linuxmusl-arm64/-/copilot-sdk-linuxmusl-arm64-2.0.16.tgz",
        sha512: "d3b2a37491cce150c442b548cf922461a31d553d8dd9451eff136ff2445a2062910f114d0dc5658522fcb976e208d8494828264351d16b129ed34377647aa5ef",
        size: 107_807_664,
        files: &[
            ("package/prebuilds/linuxmusl-arm64/copilot-runtime", PROGRAM),
            (
                "package/prebuilds/linuxmusl-arm64/runtime.node",
                "lib/runtime.node",
            ),
            (
                "package/prebuilds/linuxmusl-arm64/Unicode.LICENSE.txt",
                "Unicode.LICENSE.txt",
            ),
            ("package/package.json", "package.json"),
        ],
    },
];

/// Only one change at a time.
static CHANGING: Mutex<()> = Mutex::const_new(());

#[derive(Debug)]
pub enum Trouble {
    Disk(io::Error),
    Download(String),
    /// What arrived is not what was asked for.
    Damaged,
    /// It is being installed or removed at this moment.
    Busy,
}

impl From<io::Error> for Trouble {
    fn from(error: io::Error) -> Self {
        Self::Disk(error)
    }
}

/// The folder that belongs to Copilot.
pub struct Install(PathBuf);

/// Goes when the work ends, however it ends.
struct Staging(PathBuf);

impl Drop for Staging {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

impl Install {
    pub fn new(folder: PathBuf) -> Self {
        Self(folder)
    }

    pub fn is_supported() -> bool {
        cfg!(all(target_os = "android", target_arch = "aarch64"))
    }

    /// How many bytes are downloaded.
    pub fn download_size() -> u64 {
        ARCHIVES.iter().map(|archive| archive.size).sum()
    }

    pub fn files(&self) -> PathBuf {
        self.0.join(format!("engine-{VERSION}"))
    }

    pub fn is_installed(&self) -> bool {
        self.files().join(PROGRAM).is_file()
    }

    /// `done` counts the bytes that arrived.
    pub async fn install(&self, http: &Http, done: &watch::Sender<u64>) -> Result<(), Trouble> {
        self.install_from(http, &ARCHIVES, done).await
    }

    async fn install_from(
        &self,
        http: &Http,
        archives: &[Archive<'_>],
        done: &watch::Sender<u64>,
    ) -> Result<(), Trouble> {
        let _changing = CHANGING.try_lock().map_err(|_| Trouble::Busy)?;
        if self.is_installed() {
            return Ok(());
        }
        let staging = Staging(self.0.join("new"));
        remove(&staging.0)?;
        let ready = staging.0.join("ready");
        folder(&ready)?;
        for archive in archives {
            let packed = staging.0.join("packed");
            download(http, archive, &packed, done).await?;
            let unpacked = staging.0.join("unpacked");
            folder(&unpacked)?;
            unpack(&packed, &unpacked, archive).await?;
            fs::remove_file(&packed)?;
            for (from, to) in archive.files {
                let (from, to) = (unpacked.join(from), ready.join(to));
                if !fs::symlink_metadata(&from)?.is_file() {
                    return Err(Trouble::Damaged);
                }
                folder(to.parent().unwrap_or(&ready))?;
                fs::set_permissions(&from, Permissions::from_mode(0o700))?;
                fs::rename(from, to)?;
            }
            fs::remove_dir_all(&unpacked)?;
        }
        self.remove_engines()?;
        fs::rename(&ready, self.files())?;
        Ok(())
    }

    /// Removes the engine and what it stored. One that runs keeps its files until it ends.
    pub fn remove(&self) -> Result<(), Trouble> {
        let _changing = CHANGING.try_lock().map_err(|_| Trouble::Busy)?;
        self.remove_engines()?;
        remove(&self.0.join("home"))?;
        Ok(())
    }

    fn remove_engines(&self) -> io::Result<()> {
        let entries = match fs::read_dir(&self.0) {
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
            entries => entries?,
        };
        for entry in entries {
            let entry = entry?;
            if entry.file_name().as_encoded_bytes().starts_with(b"engine-") {
                remove(&entry.path())?;
            }
        }
        Ok(())
    }
}

fn folder(path: &Path) -> io::Result<()> {
    DirBuilder::new().recursive(true).mode(0o700).create(path)
}

fn remove(path: &Path) -> io::Result<()> {
    match fs::remove_dir_all(path) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

async fn download(
    http: &Http,
    archive: &Archive<'_>,
    to: &Path,
    done: &watch::Sender<u64>,
) -> Result<(), Trouble> {
    let mut file = File::create(to).await?;
    let mut hash = Sha512::new();
    let mut arrived = 0;
    let mut attempt = 1;
    loop {
        match go_on(http, archive, &mut file, &mut hash, &mut arrived, done).await {
            Ok(()) => break,
            Err(Broken::Network(error)) if error.can_retry && attempt < ATTEMPTS => {
                attempt += 1;
                sleep(Duration::from_secs(1)).await;
            }
            Err(Broken::Network(error)) => return Err(Trouble::Download(error.message)),
            Err(Broken::Disk(error)) => return Err(error.into()),
        }
    }
    file.flush().await?;
    let hash: String = hash
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect();
    if arrived == archive.size && hash == archive.sha512 {
        Ok(())
    } else {
        Err(Trouble::Damaged)
    }
}

enum Broken {
    Network(ApiError),
    Disk(io::Error),
}

/// Gets what is still missing.
async fn go_on(
    http: &Http,
    archive: &Archive<'_>,
    file: &mut File,
    hash: &mut Sha512,
    arrived: &mut u64,
    done: &watch::Sender<u64>,
) -> Result<(), Broken> {
    let mut headers = Vec::new();
    if *arrived > 0 {
        headers.push(("range", format!("bytes={arrived}-")));
    }
    let call = Call {
        url: archive.url.into(),
        headers,
        body: None,
    };
    let mut answer = http.download(call).await.map_err(Broken::Network)?;
    if *arrived > 0 && !answer.is_rest() {
        let error = ApiError::new("The download broke off and could not go on.");
        return Err(Broken::Network(error));
    }
    while *arrived <= archive.size {
        let Some(part) = answer.next().await.map_err(Broken::Network)? else {
            break;
        };
        file.write_all(&part).await.map_err(Broken::Disk)?;
        hash.update(&part);
        *arrived += part.len() as u64;
        done.send_modify(|done| *done += part.len() as u64);
    }
    Ok(())
}

async fn unpack(packed: &Path, to: &Path, archive: &Archive<'_>) -> Result<(), Trouble> {
    let output = Command::new("tar")
        .args(["--no-same-owner", "-xzf"])
        .arg(packed)
        .arg("-C")
        .arg(to)
        .arg("--")
        .args(archive.files.iter().map(|file| file.0))
        .env("LC_ALL", "C")
        .stdin(Stdio::null())
        .kill_on_drop(true)
        .output()
        .await?;
    if output.status.success() {
        return Ok(());
    }
    let words = String::from_utf8_lossy(&output.stderr);
    let kind = if words.contains("No space left") {
        io::ErrorKind::StorageFull
    } else {
        io::ErrorKind::Other
    };
    Err(io::Error::new(kind, words.trim()).into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fake::{Fake, bytes};

    const FILES: &[(&str, &str)] = &[
        ("package/a/program", PROGRAM),
        ("package/a/library", "lib/library"),
    ];

    struct Packed {
        content: Vec<u8>,
        sha512: String,
    }

    /// Only one test may install at a time, like the host.
    static ALONE: Mutex<()> = Mutex::const_new(());

    fn packed() -> Packed {
        let folder = tempfile::tempdir().unwrap();
        let inner = folder.path().join("package/a");
        fs::create_dir_all(&inner).unwrap();
        for name in ["program", "library", "other"] {
            fs::write(inner.join(name), name).unwrap();
        }
        let output = std::process::Command::new("tar")
            .args(["-czf", "-", "-C"])
            .arg(folder.path())
            .arg("package")
            .output()
            .unwrap();
        assert!(output.status.success());
        let hash = Sha512::digest(&output.stdout);
        Packed {
            sha512: hash.iter().map(|byte| format!("{byte:02x}")).collect(),
            content: output.stdout,
        }
    }

    impl Packed {
        fn archive<'a>(&'a self, fake: &'a Fake) -> [Archive<'a>; 1] {
            [Archive {
                url: &fake.url,
                sha512: &self.sha512,
                size: self.content.len() as u64,
                files: FILES,
            }]
        }
    }

    fn names(folder: &Path) -> Vec<String> {
        let entries = fs::read_dir(folder).unwrap();
        let mut names: Vec<_> = entries
            .map(|entry| entry.unwrap().file_name().into_string().unwrap())
            .collect();
        names.sort();
        names
    }

    #[tokio::test]
    async fn it_is_installed_and_removed() {
        let _alone = ALONE.lock().await;
        let own = tempfile::tempdir().unwrap();
        let install = Install::new(own.path().join("copilot"));
        let packed = packed();
        let fake = Fake::new([bytes(200, "", &packed.content)]).await;
        folder(&install.0.join("engine-1.0.0")).unwrap();
        assert!(!install.is_installed());

        let done = watch::Sender::new(0);
        let http = Http::new();
        install
            .install_from(&http, &packed.archive(&fake), &done)
            .await
            .unwrap();
        assert!(install.is_installed());
        assert_eq!(*done.borrow(), packed.content.len() as u64);
        assert_eq!(names(&install.0), [format!("engine-{VERSION}")]);
        assert_eq!(names(&install.files()), [PROGRAM, "lib"]);

        // Nothing is downloaded twice.
        install
            .install_from(&http, &packed.archive(&fake), &done)
            .await
            .unwrap();
        install.remove().unwrap();
        assert!(!install.is_installed());
        assert!(names(&install.0).is_empty());
    }

    #[tokio::test]
    async fn a_broken_download_goes_on() {
        let _alone = ALONE.lock().await;
        let own = tempfile::tempdir().unwrap();
        let install = Install::new(own.path().into());
        let packed = packed();
        let (start, rest) = packed.content.split_at(20);
        let length = format!("content-length: {}\r\n", packed.content.len());
        let fake = Fake::new([bytes(200, &length, start), bytes(206, "", rest)]).await;
        install
            .install_from(&Http::new(), &packed.archive(&fake), &watch::Sender::new(0))
            .await
            .unwrap();
        assert!(install.is_installed());
        let asked = fake.asked.lock().unwrap();
        assert!(asked[1].headers.contains("range: bytes=20-"));
    }

    #[tokio::test]
    async fn damaged_files_are_not_used() {
        let _alone = ALONE.lock().await;
        let own = tempfile::tempdir().unwrap();
        let install = Install::new(own.path().into());
        let packed = packed();
        let mut wrong = packed.content.clone();
        wrong[15] ^= 1;
        let fake = Fake::new([bytes(200, "", &wrong), bytes(404, "", b"gone")]).await;
        let (http, done) = (Http::new(), watch::Sender::new(0));
        let archive = packed.archive(&fake);
        let result = install.install_from(&http, &archive, &done).await;
        assert!(matches!(result, Err(Trouble::Damaged)));
        let result = install.install_from(&http, &archive, &done).await;
        assert!(matches!(result, Err(Trouble::Download(_))));
        assert!(names(own.path()).is_empty());
    }

    #[tokio::test]
    async fn stopping_leaves_nothing() {
        let _alone = ALONE.lock().await;
        let own = tempfile::tempdir().unwrap();
        let install = Install::new(own.path().into());
        let packed = packed();
        let length = format!("content-length: {}\r\n", packed.content.len());
        let start = bytes(200, &length, &packed.content[..20]).hanging();
        let fake = Fake::new([start]).await;
        let done = watch::Sender::new(0);
        let mut seen = done.subscribe();
        let http = Http::new();
        let archive = packed.archive(&fake);
        tokio::select! {
            _ = install.install_from(&http, &archive, &done) => panic!("it must wait"),
            _ = seen.wait_for(|done| *done > 0) => {}
        }
        assert!(names(own.path()).is_empty());
        assert!(install.remove().is_ok());
    }

    /// Downloads more than 100 MB.
    #[tokio::test]
    #[ignore = "downloads the engine"]
    async fn the_real_engine_arrives() {
        let _alone = ALONE.lock().await;
        let own = tempfile::tempdir().unwrap();
        let install = Install::new(own.path().into());
        let done = watch::Sender::new(0);
        install.install(&Http::new(), &done).await.unwrap();
        assert_eq!(*done.borrow(), Install::download_size());
        assert_eq!(names(&install.files().join("lib")).len(), 2);
        let work = own.path().to_path_buf();
        super::super::engine::Engine::start(&install.files(), &work, "1.0.0")
            .await
            .unwrap();
    }
}
