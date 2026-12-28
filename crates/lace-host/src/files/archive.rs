use std::fs::{self, File, Metadata};
use std::io::{self, BufWriter, Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use ignore::WalkBuilder;
use lace_proto::{FsArchiveParams, FsArchiveResult, RpcError};
use tokio_util::sync::CancellationToken;
use zip::write::SimpleFileOptions;
use zip::{DateTime, ZipWriter};

use super::{cancelled, expand, split};

const CHUNK: usize = 64 * 1024;

/// Larger files need a newer form of ZIP, which some programs cannot read. The
/// margin is for files that grow while they are read.
const LARGE: u64 = 3 * 1024 * 1024 * 1024;

/// Hands a ZIP file to `send` in pieces. Symlinks stay links, so nothing from
/// outside the chosen folders gets in.
pub fn archive(
    home: &Path,
    params: &FsArchiveParams,
    cancel: &CancellationToken,
    send: impl FnMut(&[u8]) -> Result<(), RpcError>,
) -> Result<FsArchiveResult, RpcError> {
    let mut paths = Vec::new();
    for path in &params.paths {
        let path = expand(home, path.as_path())?;
        fs::symlink_metadata(&path)?;
        paths.push(path);
    }
    let base = common_folder(&paths)?;
    let mut archive = Archive {
        zip: ZipWriter::new_stream(BufWriter::with_capacity(CHUNK, Sink(send))),
        buffer: vec![0; CHUNK],
        result: FsArchiveResult {
            files: 0,
            skipped: 0,
        },
        cancel,
    };
    let result = paths
        .iter()
        .try_for_each(|path| archive.add_all(&base, path, params.skip_ignored))
        .and_then(|()| archive.zip.finish()?.into_inner().flush());
    match result {
        Ok(()) => Ok(archive.result),
        Err(_) if cancel.is_cancelled() => Err(cancelled()),
        Err(error) => Err(error.into()),
    }
}

struct Archive<'a, W: Write> {
    zip: ZipWriter<zip::write::StreamWriter<W>>,
    buffer: Vec<u8>,
    result: FsArchiveResult,
    cancel: &'a CancellationToken,
}

impl<W: Write> Archive<'_, W> {
    fn add_all(&mut self, base: &Path, path: &Path, skip_ignored: bool) -> io::Result<()> {
        // A link that was chosen by itself stands for what it leads to.
        let start = if fs::metadata(path).is_ok_and(|metadata| metadata.is_dir()) {
            path.canonicalize()?
        } else {
            path.to_owned()
        };
        let name = path.strip_prefix(base).unwrap_or(path);
        let mut walk = WalkBuilder::new(&start);
        walk.standard_filters(false)
            .git_ignore(skip_ignored)
            .git_exclude(skip_ignored)
            .git_global(skip_ignored)
            .parents(skip_ignored)
            .sort_by_file_name(|a, b| a.cmp(b));
        if skip_ignored {
            walk.filter_entry(|entry| entry.file_name() != ".git");
        }
        for entry in walk.build() {
            let Ok(entry) = entry else {
                self.result.skipped += 1;
                continue;
            };
            let inside = entry.path().strip_prefix(&start).unwrap_or(entry.path());
            let name = if inside.as_os_str().is_empty() {
                name.to_owned()
            } else {
                name.join(inside)
            };
            self.add(entry.path(), &name.to_string_lossy(), entry.depth() == 0)?;
        }
        Ok(())
    }

    fn add(&mut self, path: &Path, name: &str, is_chosen: bool) -> io::Result<()> {
        if self.cancel.is_cancelled() {
            return Err(io::ErrorKind::Interrupted.into());
        }
        let metadata = if is_chosen {
            fs::metadata(path).or_else(|_| fs::symlink_metadata(path))
        } else {
            fs::symlink_metadata(path)
        };
        let Ok(metadata) = metadata else {
            self.result.skipped += 1;
            return Ok(());
        };
        let options = options(&metadata);
        if metadata.is_dir() {
            // The home folder itself has no name in the archive.
            if !name.is_empty() {
                self.zip.add_directory(name, options)?;
            }
        } else if metadata.is_symlink() {
            let target = fs::read_link(path)?;
            self.zip
                .add_symlink(name, target.to_string_lossy(), options)?;
            self.result.files += 1;
        } else if let Some(mut file) = File::open(path).ok().filter(|_| metadata.is_file()) {
            self.zip.start_file(name, options)?;
            self.fill(&mut file)?;
            self.result.files += 1;
        } else {
            self.result.skipped += 1;
        }
        Ok(())
    }

    fn fill(&mut self, file: &mut File) -> io::Result<()> {
        loop {
            if self.cancel.is_cancelled() {
                return Err(io::ErrorKind::Interrupted.into());
            }
            match file.read(&mut self.buffer) {
                Ok(0) => return Ok(()),
                Ok(count) => self.zip.write_all(&self.buffer[..count])?,
                Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
                Err(error) => return Err(error),
            }
        }
    }
}

struct Sink<F>(F);

impl<F: FnMut(&[u8]) -> Result<(), RpcError>> Write for Sink<F> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        (self.0)(bytes).map_err(|error| io::Error::other(error.message))?;
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// The deepest folder that holds all of the paths.
fn common_folder(paths: &[PathBuf]) -> Result<PathBuf, RpcError> {
    let mut common: Option<&Path> = None;
    for path in paths {
        // The root has no folder around it.
        let folder = split(path)?.0;
        common = match common {
            None => Some(folder),
            Some(common) => common.ancestors().find(|parent| folder.starts_with(parent)),
        };
    }
    Ok(common.unwrap_or(Path::new("/")).to_owned())
}

fn options(metadata: &Metadata) -> SimpleFileOptions {
    let options = SimpleFileOptions::default()
        .unix_permissions(metadata.permissions().mode())
        .large_file(metadata.len() > LARGE);
    match metadata.modified().ok().and_then(local_time) {
        Some(time) => options.last_modified_time(time),
        None => options,
    }
}

/// ZIP files hold local time without a zone.
fn local_time(time: SystemTime) -> Option<DateTime> {
    let seconds = time.duration_since(UNIX_EPOCH).ok()?.as_secs();
    let seconds = libc::time_t::try_from(seconds).ok()?;
    // SAFETY: all zeros is a valid `tm`, and both pointers live long enough.
    let local = unsafe {
        let mut local: libc::tm = std::mem::zeroed();
        if libc::localtime_r(&seconds, &mut local).is_null() {
            return None;
        }
        local
    };
    DateTime::from_date_and_time(
        (local.tm_year + 1900).try_into().ok()?,
        (local.tm_mon + 1).try_into().ok()?,
        local.tm_mday.try_into().ok()?,
        local.tm_hour.try_into().ok()?,
        local.tm_min.try_into().ok()?,
        local.tm_sec.try_into().ok()?,
    )
    .ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_start_at_the_folder_all_share() {
        let common = |paths: &[&str]| {
            let paths: Vec<_> = paths.iter().map(PathBuf::from).collect();
            common_folder(&paths).unwrap()
        };
        assert_eq!(common(&["/p/src"]), Path::new("/p"));
        assert_eq!(common(&["/p/src/a", "/p/src/b"]), Path::new("/p/src"));
        assert_eq!(common(&["/p/src/a", "/p/srcs/b"]), Path::new("/p"));
        assert_eq!(common(&["/p/a", "/q"]), Path::new("/"));
        assert!(common_folder(&["/".into()]).is_err());
    }
}
