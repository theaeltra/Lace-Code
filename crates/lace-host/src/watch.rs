use std::collections::BTreeSet;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use lace_link::Link;
use lace_proto::WatchChanged;
use notify::event::{EventKind, Flag};
use notify::{RecommendedWatcher, RecursiveMode, Watcher};
use tokio::sync::Notify;

use crate::files::TEMPORARY;

/// Programs change files in bursts. One event per burst is enough.
const PAUSE: Duration = Duration::from_millis(100);

/// Above this the app looks at everything it shows anyway.
const MAX_PATHS: usize = 1000;

/// The folders one connection wants to hear about.
pub struct Watch {
    folders: Mutex<Folders>,
    changes: Arc<Changes>,
}

#[derive(Default)]
struct Folders {
    /// Created with the first folder.
    watcher: Option<RecommendedWatcher>,
    paths: BTreeSet<PathBuf>,
}

#[derive(Default)]
struct Changes {
    waiting: Mutex<Waiting>,
    any: Notify,
}

#[derive(Default)]
struct Waiting {
    paths: BTreeSet<PathBuf>,
    rescan: bool,
}

impl Watch {
    /// Sends events until the link closes.
    pub fn new(link: Link) -> Self {
        let changes = Arc::new(Changes::default());
        tokio::spawn(report(link, changes.clone()));
        Self {
            folders: Mutex::default(),
            changes,
        }
    }

    /// Replaces the watched set and returns the folders that failed. Blocks.
    pub fn set(&self, wanted: BTreeSet<PathBuf>) -> Vec<PathBuf> {
        let mut folders = guard(&self.folders);
        let Folders { watcher, paths } = &mut *folders;
        if watcher.is_none() {
            let changes = self.changes.clone();
            *watcher = notify::recommended_watcher(move |event| changes.add(event)).ok();
        }
        let Some(watcher) = watcher else {
            return wanted.into_iter().collect();
        };
        for path in paths.difference(&wanted) {
            // A deleted folder is not watched any more.
            let _ = watcher.unwatch(path);
        }
        let mut failed = Vec::new();
        let mut watched = BTreeSet::new();
        for path in wanted {
            // Watching again also covers a folder that was deleted and is back.
            if watcher.watch(&path, RecursiveMode::NonRecursive).is_ok() {
                watched.insert(path);
            } else {
                failed.push(path);
            }
        }
        *paths = watched;
        failed
    }
}

impl Changes {
    fn add(&self, event: notify::Result<notify::Event>) {
        let mut waiting = guard(&self.waiting);
        match event {
            // Reading a file counts as access, also when Lace does it.
            Ok(event) if matches!(event.kind, EventKind::Access(_)) => return,
            Ok(event) => {
                waiting.rescan |= event.flag() == Some(Flag::Rescan);
                let paths = event.paths.into_iter().filter(|path| !is_temporary(path));
                waiting.paths.extend(paths);
            }
            Err(_) => waiting.rescan = true,
        }
        if waiting.paths.len() > MAX_PATHS {
            waiting.paths.clear();
            waiting.rescan = true;
        }
        if waiting.rescan || !waiting.paths.is_empty() {
            self.any.notify_one();
        }
    }
}

async fn report(link: Link, changes: Arc<Changes>) {
    loop {
        tokio::select! {
            () = changes.any.notified() => {}
            () = link.closed() => return,
        }
        tokio::time::sleep(PAUSE).await;
        let Waiting { paths, rescan } = std::mem::take(&mut *guard(&changes.waiting));
        if paths.is_empty() && !rescan {
            continue;
        }
        let changed = WatchChanged {
            paths: paths.into_iter().map(Into::into).collect(),
            rescan,
        };
        if let Ok(data) = serde_json::to_value(changed) {
            link.emit(WatchChanged::NAME, data);
        }
    }
}

fn is_temporary(path: &Path) -> bool {
    path.file_name()
        .is_some_and(|name| name.as_encoded_bytes().starts_with(TEMPORARY.as_bytes()))
}

fn guard<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}
