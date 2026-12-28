//! File work through a real connection to the real host.

mod phone;

use std::ffi::OsStr;
use std::fs;
use std::io::{Cursor, Read};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{PermissionsExt, symlink};
use std::path::{Path, PathBuf};
use std::time::Duration;

use lace_client::Connection;
use lace_link::Exchange;
use lace_proto::{
    Empty, EntryKind, ErrorCode, Event, Expected, FsArchive, FsArchiveParams, FsArchiveResult,
    FsCopy, FsCreate, FsMkdir, FsMoveParams, FsRead, FsReadParams, FsReadResult, FsRename,
    FsRestore, FsRestoreParams, FsStage, FsStat, FsStatParams, FsTrash, FsUnstage, FsWrite,
    FsWriteParams, FsWriteResult, Method, OnConflict, PathParams, RpcError, Version, WatchChanged,
    WatchSet, WatchSetParams,
};
use phone::{Phone, TIMEOUT};
use serde_json::to_value;
use tokio::process::Child;
use tokio::sync::mpsc::UnboundedReceiver;
use zip::ZipArchive;

struct Setup {
    phone: Phone,
    connection: Connection,
    _host: Child,
}

impl Setup {
    async fn new() -> Self {
        let phone = Phone::new();
        let (connection, host) = phone.start().await;
        Self {
            phone,
            connection,
            _host: host,
        }
    }

    fn put(&self, path: &str, content: &str) {
        let path = self.phone.at(path);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, content).unwrap();
    }

    fn text(&self, path: &str) -> String {
        fs::read_to_string(self.phone.at(path)).unwrap()
    }

    fn exists(&self, path: &str) -> bool {
        fs::symlink_metadata(self.phone.at(path)).is_ok()
    }

    /// Names in a folder, to notice forgotten temporary files.
    fn names(&self, folder: &str) -> Vec<String> {
        let mut names: Vec<_> = fs::read_dir(self.phone.at(folder))
            .unwrap()
            .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        names
    }

    async fn call<M: Method>(&self, params: M::Params) -> Result<M::Output, ErrorCode> {
        let answer = self.connection.link.call::<M>(&params).await;
        answer.map_err(|error| error.code)
    }

    async fn read(
        &self,
        path: &str,
        limit: Option<u64>,
    ) -> Result<(Vec<u8>, FsReadResult), RpcError> {
        let params = FsReadParams {
            path: home(path),
            limit,
        };
        let Exchange {
            mut output, answer, ..
        } = self
            .connection
            .link
            .open(FsRead::NAME, to_value(params).unwrap())?;
        let mut content = Vec::new();
        while let Some(bytes) = output.next().await {
            content.extend(bytes);
        }
        let result = serde_json::from_value(answer.wait().await?).unwrap();
        Ok((content, result))
    }

    fn begin_write(&self, path: &str, expected: Expected, direct: bool) -> Exchange {
        let params = FsWriteParams {
            path: home(path),
            expected,
            direct,
        };
        self.connection
            .link
            .open(FsWrite::NAME, to_value(params).unwrap())
            .unwrap()
    }

    async fn write(
        &self,
        path: &str,
        expected: Expected,
        content: &[u8],
    ) -> Result<Version, ErrorCode> {
        finish(self.begin_write(path, expected, false), content).await
    }

    async fn version(&self, path: &str) -> Version {
        let params = FsStatParams {
            path: home(path),
            version: true,
        };
        self.call::<FsStat>(params).await.unwrap().version.unwrap()
    }

    async fn rename(
        &self,
        from: &str,
        to: &str,
        on_conflict: OnConflict,
    ) -> Result<String, ErrorCode> {
        let moved = self.call::<FsRename>(moving(from, to, on_conflict)).await?;
        Ok(self.relative(moved.path.as_path()))
    }

    async fn copy(
        &self,
        from: &str,
        to: &str,
        on_conflict: OnConflict,
    ) -> Result<String, ErrorCode> {
        let copied = self.call::<FsCopy>(moving(from, to, on_conflict)).await?;
        Ok(self.relative(copied.path.as_path()))
    }

    fn relative(&self, path: &Path) -> String {
        let home = self.phone.home.path().canonicalize().unwrap();
        path.strip_prefix(home).unwrap().display().to_string()
    }

    async fn trash(&self, path: &str) -> Result<String, ErrorCode> {
        let params = PathParams { path: home(path) };
        Ok(self.call::<FsTrash>(params).await?.id)
    }

    async fn restore(&self, id: &str) -> Result<(), ErrorCode> {
        let params = FsRestoreParams { id: id.into() };
        self.call::<FsRestore>(params).await.map(drop)
    }
}

fn home(path: &str) -> lace_proto::WirePath {
    Path::new("~").join(path).into()
}

fn moving(from: &str, to: &str, on_conflict: OnConflict) -> FsMoveParams {
    FsMoveParams {
        from: home(from),
        to: home(to),
        on_conflict,
    }
}

async fn finish(exchange: Exchange, content: &[u8]) -> Result<Version, ErrorCode> {
    for piece in content.chunks(50_000) {
        // The host may refuse before it has read everything.
        if exchange.input.send(piece).await.is_err() {
            break;
        }
    }
    exchange.input.finish();
    let value = exchange.answer.wait().await.map_err(|error| error.code)?;
    let result: FsWriteResult = serde_json::from_value(value).unwrap();
    Ok(result.version)
}

fn mode(path: &Path) -> u32 {
    fs::metadata(path).unwrap().permissions().mode() & 0o777
}

#[tokio::test]
async fn content_travels_both_ways_and_versions_agree() {
    let setup = Setup::new().await;
    let content: Vec<u8> = (0..3_000_000u32).map(|n| (n / 7) as u8).collect();
    let written = setup
        .write("big.bin", Expected::Absent, &content)
        .await
        .unwrap();
    let (read, result) = setup.read("big.bin", None).await.unwrap();
    assert!(read == content);
    assert_eq!(result.version, written);
    assert_eq!(setup.version("big.bin").await, written);
    assert_eq!(written.size, content.len() as u64);
    assert!(result.writable);

    let error = setup.read("big.bin", Some(1000)).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::TooLarge);
    let error = setup.read("", None).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::NotAFile);
    let error = setup.read("missing", None).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::NotFound);
}

#[tokio::test]
async fn a_save_never_overwrites_a_change_it_has_not_seen() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one");
    let seen = setup.version("p/a.txt").await;

    // Written again with the same text: not a change.
    setup.put("p/a.txt", "one");
    let saved = setup
        .write("p/a.txt", Expected::Version(seen.clone()), b"two")
        .await
        .unwrap();
    assert_eq!(setup.text("p/a.txt"), "two");

    setup.put("p/a.txt", "2.0");
    let write = |expected| setup.write("p/a.txt", expected, b"mine");
    assert_eq!(
        write(Expected::Version(saved.clone())).await,
        Err(ErrorCode::Conflict)
    );
    assert_eq!(write(Expected::Absent).await, Err(ErrorCode::Exists));
    assert_eq!(setup.text("p/a.txt"), "2.0");
    write(Expected::Any).await.unwrap();
    assert_eq!(setup.text("p/a.txt"), "mine");

    fs::remove_file(setup.phone.at("p/a.txt")).unwrap();
    assert_eq!(
        write(Expected::Version(saved)).await,
        Err(ErrorCode::NotFound)
    );
    assert!(setup.names("p").is_empty());
}

#[tokio::test]
async fn a_change_while_the_content_arrives_is_noticed() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one");
    let seen = setup.version("p/a.txt").await;
    let old = setup.begin_write("p/a.txt", Expected::Version(seen), false);
    let new = setup.begin_write("p/new.txt", Expected::Absent, false);
    old.input.send(b"mi").await.unwrap();
    new.input.send(b"mi").await.unwrap();
    while setup.names("p").len() < 3 {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    setup.put("p/a.txt", "theirs");
    setup.put("p/new.txt", "theirs");
    assert_eq!(finish(old, b"ne").await, Err(ErrorCode::Conflict));
    assert_eq!(finish(new, b"ne").await, Err(ErrorCode::Exists));
    assert_eq!(setup.text("p/a.txt"), "theirs");
    assert_eq!(setup.text("p/new.txt"), "theirs");
    assert_eq!(setup.names("p"), ["a.txt", "new.txt"]);
}

#[tokio::test]
async fn a_save_that_stops_halfway_leaves_the_old_file() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one");
    for direct in [false, true] {
        let Exchange { input, answer, .. } = setup.begin_write("p/a.txt", Expected::Any, direct);
        input.send(b"half of").await.unwrap();
        drop(answer);
    }
    // A connection that breaks while a file is on its way.
    let other = setup.begin_write("p/a.txt", Expected::Any, false);
    other.input.send(b"half of").await.unwrap();
    setup.connection.link.close();
    setup.connection.link.closed().await;
    let clean = async {
        while setup.names("p") != ["a.txt"] {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    };
    tokio::time::timeout(TIMEOUT, clean).await.unwrap();
    assert_eq!(setup.text("p/a.txt"), "one");
}

#[tokio::test]
async fn a_save_keeps_links_and_modes() {
    let setup = Setup::new().await;
    setup.put("p/run.sh", "one");
    let script = setup.phone.at("p/run.sh");
    fs::set_permissions(&script, fs::Permissions::from_mode(0o751)).unwrap();
    symlink("run.sh", setup.phone.at("p/inner")).unwrap();
    symlink("p/inner", setup.phone.at("outer")).unwrap();
    setup.write("outer", Expected::Any, b"two").await.unwrap();
    assert_eq!(setup.text("p/run.sh"), "two");
    assert_eq!(mode(&script), 0o751);
    assert_eq!(
        fs::read_link(setup.phone.at("outer")).unwrap(),
        Path::new("p/inner")
    );

    // A new file gets the same mode as from any other program.
    fs::write(setup.phone.at("other"), "").unwrap();
    setup.write("new", Expected::Absent, b"").await.unwrap();
    assert_eq!(mode(&setup.phone.at("new")), mode(&setup.phone.at("other")));

    symlink("loop", setup.phone.at("loop")).unwrap();
    assert_eq!(
        setup.write("loop", Expected::Any, b"").await,
        Err(ErrorCode::NotFound)
    );
}

#[tokio::test]
async fn read_only_files_and_folders_are_told_apart() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "a long text");
    let lock = |path: &str, mode| {
        fs::set_permissions(setup.phone.at(path), fs::Permissions::from_mode(mode)).unwrap();
    };
    lock("p/a.txt", 0o444);
    let (_, result) = setup.read("p/a.txt", None).await.unwrap();
    assert!(!result.writable);
    let write = |path, direct| finish(setup.begin_write(path, Expected::Any, direct), b"new");
    assert_eq!(
        write("p/a.txt", false).await,
        Err(ErrorCode::PermissionDenied)
    );
    assert_eq!(
        write("p/a.txt", true).await,
        Err(ErrorCode::PermissionDenied)
    );

    lock("p/a.txt", 0o644);
    lock("p", 0o555);
    assert_eq!(
        write("p/a.txt", false).await,
        Err(ErrorCode::FolderReadOnly)
    );
    assert_eq!(setup.text("p/a.txt"), "a long text");
    assert_eq!(
        write("p/b.txt", false).await,
        Err(ErrorCode::PermissionDenied)
    );
    write("p/a.txt", true).await.unwrap();
    assert_eq!(setup.text("p/a.txt"), "new");
    lock("p", 0o755);
}

#[tokio::test]
async fn new_files_and_folders_do_not_replace_anything() {
    let setup = Setup::new().await;
    let params = |path| PathParams { path: home(path) };
    setup.call::<FsCreate>(params("a/b/c.txt")).await.unwrap();
    assert_eq!(setup.text("a/b/c.txt"), "");
    setup.call::<FsMkdir>(params("a/d/e")).await.unwrap();
    assert_eq!(setup.names("a/d"), ["e"]);
    for path in ["a/b/c.txt", "a/d"] {
        let create = setup.call::<FsCreate>(params(path)).await;
        assert_eq!(create.unwrap_err(), ErrorCode::Exists);
        let mkdir = setup.call::<FsMkdir>(params(path)).await;
        assert_eq!(mkdir.unwrap_err(), ErrorCode::Exists);
    }
}

#[tokio::test]
async fn renaming_asks_before_it_replaces() {
    use OnConflict::{Fail, KeepBoth, Replace};
    let setup = Setup::new().await;
    setup.put("a.txt", "a");
    setup.put("b.txt", "b");
    setup.put("d/x/y.txt", "y");
    assert_eq!(
        setup.rename("a.txt", "b.txt", Fail).await,
        Err(ErrorCode::Exists)
    );
    assert_eq!(setup.text("b.txt"), "b");
    assert_eq!(
        setup.rename("a.txt", "b.txt", KeepBoth).await.unwrap(),
        "b copy.txt"
    );
    assert_eq!(setup.text("b copy.txt"), "a");
    assert!(!setup.exists("a.txt"));

    let moved = setup
        .call::<FsRename>(moving("b copy.txt", "b.txt", Replace))
        .await
        .unwrap();
    assert_eq!(setup.text("b.txt"), "a");
    // The replaced file can come back once its place is free.
    let id = moved.replaced.unwrap();
    assert_eq!(setup.restore(&id).await, Err(ErrorCode::Exists));
    setup.rename("b.txt", "B.txt", Fail).await.unwrap();
    setup.restore(&id).await.unwrap();
    assert_eq!(setup.text("b.txt"), "b");
    assert_eq!(setup.text("B.txt"), "a");

    assert_eq!(setup.rename("d", "e", Fail).await.unwrap(), "e");
    assert_eq!(setup.text("e/x/y.txt"), "y");
    assert_eq!(
        setup.rename("e", "e/x/e", Fail).await,
        Err(ErrorCode::InsideItself)
    );
    assert_eq!(
        setup.rename("e/x", "e", Replace).await,
        Err(ErrorCode::InsideItself)
    );
    assert_eq!(setup.text("e/x/y.txt"), "y");
    assert_eq!(
        setup.rename("missing", "f", Fail).await,
        Err(ErrorCode::NotFound)
    );
    assert!(!setup.exists("f"));
}

#[tokio::test]
async fn names_that_are_not_text_can_be_renamed() {
    let setup = Setup::new().await;
    let name = OsStr::from_bytes(b"\xff.txt");
    fs::write(setup.phone.home.path().join(name), "raw").unwrap();
    let params = FsMoveParams {
        from: Path::new("~").join(name).into(),
        to: home("good.txt"),
        on_conflict: OnConflict::Fail,
    };
    setup.call::<FsRename>(params).await.unwrap();
    assert_eq!(setup.text("good.txt"), "raw");
}

#[tokio::test]
async fn copies_keep_links_and_modes() {
    use OnConflict::{Fail, KeepBoth};
    let setup = Setup::new().await;
    setup.put("d/run.sh", "run");
    fs::set_permissions(
        setup.phone.at("d/run.sh"),
        fs::Permissions::from_mode(0o755),
    )
    .unwrap();
    symlink("/", setup.phone.at("d/root")).unwrap();
    symlink("missing", setup.phone.at("d/broken")).unwrap();

    assert_eq!(setup.copy("d", "d", KeepBoth).await.unwrap(), "d copy");
    assert_eq!(setup.names("d copy"), ["broken", "root", "run.sh"]);
    assert_eq!(mode(&setup.phone.at("d copy/run.sh")), 0o755);
    assert_eq!(
        fs::read_link(setup.phone.at("d copy/root")).unwrap(),
        Path::new("/")
    );
    assert_eq!(
        setup.copy("d", "d copy", Fail).await,
        Err(ErrorCode::Exists)
    );
    assert_eq!(
        setup.copy("d", "d/inner", Fail).await,
        Err(ErrorCode::InsideItself)
    );
    assert_eq!(setup.text("d/run.sh"), "run");
}

#[tokio::test]
async fn a_failed_copy_leaves_nothing() {
    let setup = Setup::new().await;
    setup.put("d/a", "a");
    setup.put("d/secret", "s");
    let secret = setup.phone.at("d/secret");
    fs::set_permissions(&secret, fs::Permissions::from_mode(0o000)).unwrap();
    assert_eq!(
        setup.copy("d", "e", OnConflict::Fail).await,
        Err(ErrorCode::PermissionDenied)
    );
    assert!(!setup.exists("e"));
}

#[tokio::test]
async fn a_cancelled_copy_leaves_nothing() {
    let setup = Setup::new().await;
    for folder in 0..40 {
        for file in 0..50 {
            setup.put(&format!("d/{folder}/{file}"), "text");
        }
    }
    let params = to_value(moving("d", "e", OnConflict::Fail)).unwrap();
    let copy = setup.connection.link.open(FsCopy::NAME, params).unwrap();
    while !setup.exists("e") {
        tokio::time::sleep(Duration::from_millis(1)).await;
    }
    drop(copy);
    let gone = async {
        while setup.exists("e") {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    };
    tokio::time::timeout(TIMEOUT, gone).await.unwrap();
    assert_eq!(setup.names("d").len(), 40);
}

#[tokio::test]
async fn trash_can_be_undone() {
    let setup = Setup::new().await;
    setup.put("p/d/a.txt", "a");
    symlink("d", setup.phone.at("p/link")).unwrap();
    let link = setup.trash("p/link").await.unwrap();
    assert!(!setup.exists("p/link"));
    assert_eq!(setup.text("p/d/a.txt"), "a");
    let folder = setup.trash("p").await.unwrap();
    assert!(!setup.exists("p"));
    let trash = setup.phone.at(".local/share/lace-code/trash");
    assert_eq!(mode(&trash), 0o700);

    // Its folder is gone too, so it is created again.
    setup.restore(&link).await.unwrap();
    assert!(setup.exists("p/link"));
    assert_eq!(setup.restore(&folder).await, Err(ErrorCode::Exists));
    fs::remove_dir_all(setup.phone.at("p")).unwrap();
    setup.restore(&folder).await.unwrap();
    assert_eq!(setup.text("p/d/a.txt"), "a");
    assert!(setup.names(".local/share/lace-code/trash").is_empty());
    for id in [folder.as_str(), "", "..", "../../x", "1-../x"] {
        assert_eq!(setup.restore(id).await, Err(ErrorCode::NotFound), "{id}");
    }
}

#[tokio::test]
async fn important_folders_stay() {
    let setup = Setup::new().await;
    setup.put("p/a", "a");
    let id = setup.trash("p/a").await.unwrap();
    let inside = format!(".local/share/lace-code/trash/{id}");
    for path in ["", ".local", ".local/share/lace-code", inside.as_str()] {
        let error = setup.trash(path).await.unwrap_err();
        assert_eq!(error, ErrorCode::PermissionDenied, "{path}");
        let error = setup.rename(path, "x", OnConflict::Fail).await;
        assert!(
            matches!(
                error,
                Err(ErrorCode::PermissionDenied | ErrorCode::InsideItself)
            ),
            "{path}"
        );
    }
    let root = PathParams { path: "/".into() };
    assert_eq!(
        setup.call::<FsTrash>(root).await.unwrap_err(),
        ErrorCode::Unsupported
    );
    setup.restore(&id).await.unwrap();
}

#[tokio::test]
async fn stat_describes_without_reading() {
    let setup = Setup::new().await;
    setup.put("a.txt", "12345");
    let stat = |path, version| {
        setup.call::<FsStat>(FsStatParams {
            path: home(path),
            version,
        })
    };
    let file = stat("a.txt", false).await.unwrap();
    assert_eq!((file.kind, file.size), (EntryKind::File, 5));
    assert!(file.writable && file.version.is_none());
    let folder = stat("", true).await.unwrap();
    assert_eq!(folder.kind, EntryKind::Folder);
    assert!(folder.version.is_none());
    assert_eq!(stat("no", true).await.unwrap_err(), ErrorCode::NotFound);
}

/// Names and contents of a ZIP file, folders with an empty content.
async fn unpack(
    setup: &Setup,
    paths: &[&str],
    skip_ignored: bool,
) -> Result<(Vec<(String, String)>, FsArchiveResult), RpcError> {
    let params = FsArchiveParams {
        paths: paths.iter().map(|path| home(path)).collect(),
        skip_ignored,
    };
    let params = to_value(params).unwrap();
    let mut exchange = setup.connection.link.open(FsArchive::NAME, params)?;
    let mut bytes = Vec::new();
    while let Some(piece) = exchange.output.next().await {
        bytes.extend(piece);
    }
    let result = serde_json::from_value(exchange.answer.wait().await?).unwrap();
    let mut archive = ZipArchive::new(Cursor::new(bytes)).unwrap();
    let mut entries = Vec::new();
    for index in 0..archive.len() {
        let mut entry = archive.by_index(index).unwrap();
        let mut text = String::new();
        entry.read_to_string(&mut text).unwrap();
        entries.push((entry.name().unwrap().into_owned(), text));
    }
    Ok((entries, result))
}

#[tokio::test]
async fn folders_leave_as_a_zip_file() {
    let setup = Setup::new().await;
    let long = "line\n".repeat(100_000);
    setup.put("p/src/main.rs", &long);
    setup.put("p/.gitignore", "/target\n");
    setup.put("p/.git/HEAD", "ref");
    setup.put("p/target/out", "out");
    setup.put("outside.txt", "outside");
    symlink("../outside.txt", setup.phone.at("p/link")).unwrap();

    let names = |entries: &[(String, String)]| -> Vec<String> {
        entries.iter().map(|(name, _)| name.clone()).collect()
    };
    let (entries, result) = unpack(&setup, &["p"], true).await.unwrap();
    assert_eq!(
        names(&entries),
        ["p/", "p/.gitignore", "p/link", "p/src/", "p/src/main.rs"]
    );
    assert_eq!((result.files, result.skipped), (3, 0));
    // The link itself, not what it leads to.
    assert_eq!(entries[2].1, "../outside.txt");
    assert!(entries[4].1 == long);

    let (entries, _) = unpack(&setup, &["p"], false).await.unwrap();
    assert!(names(&entries).contains(&"p/target/out".into()));
    assert!(names(&entries).contains(&"p/.git/HEAD".into()));

    // Several items, with names from the folder they share.
    let (entries, _) = unpack(&setup, &["p/src", "p/link"], true).await.unwrap();
    assert_eq!(names(&entries), ["src/", "src/main.rs", "link"]);
    assert_eq!(entries[2].1, "outside");

    let error = unpack(&setup, &["p", "missing"], true).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::NotFound);
}

#[tokio::test]
async fn a_zip_file_counts_what_it_could_not_read() {
    let setup = Setup::new().await;
    setup.put("p/a", "a");
    setup.put("p/secret", "s");
    let secret = setup.phone.at("p/secret");
    fs::set_permissions(&secret, fs::Permissions::from_mode(0o000)).unwrap();
    let (entries, result) = unpack(&setup, &["p"], true).await.unwrap();
    assert_eq!(entries.len(), 2);
    assert_eq!((result.files, result.skipped), (1, 1));
}

#[tokio::test]
async fn an_import_shows_up_only_when_it_is_complete() {
    let setup = Setup::new().await;
    fs::create_dir(setup.phone.at("p")).unwrap();
    let staged = setup.call::<FsStage>(Empty {}).await.unwrap().path;
    let staged_name = setup.relative(staged.as_path());
    assert!(staged_name.starts_with(".local/share/lace-code/staging/"));
    assert_eq!(mode(staged.as_path()), 0o700);

    let file = format!("{staged_name}/0/pictures/a.png");
    let folder = PathParams {
        path: home(&format!("{staged_name}/0/pictures")),
    };
    setup.call::<FsMkdir>(folder).await.unwrap();
    setup.write(&file, Expected::Absent, b"png").await.unwrap();
    assert!(setup.names("p").is_empty());
    let from = format!("{staged_name}/0/pictures");
    setup
        .rename(&from, "p/pictures", OnConflict::Fail)
        .await
        .unwrap();
    assert_eq!(setup.text("p/pictures/a.png"), "png");

    let unstage = |path| setup.call::<FsUnstage>(PathParams { path });
    unstage(staged.clone()).await.unwrap();
    assert!(!setup.exists(&staged_name));
    // Only for folders that this connection was given.
    for path in [staged, home("p")] {
        assert_eq!(unstage(path).await.unwrap_err(), ErrorCode::NotFound);
    }
    assert_eq!(setup.text("p/pictures/a.png"), "png");
}

#[tokio::test]
async fn an_import_that_breaks_off_leaves_nothing() {
    let setup = Setup::new().await;
    let staged = setup.call::<FsStage>(Empty {}).await.unwrap().path;
    let staged = setup.relative(staged.as_path());
    let file = format!("{staged}/a");
    setup.write(&file, Expected::Absent, b"a").await.unwrap();
    setup.connection.link.close();
    let gone = async {
        while setup.exists(&staged) {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    };
    tokio::time::timeout(TIMEOUT, gone).await.unwrap();
}

/// Collects reports until one names the path.
async fn reported(events: &mut UnboundedReceiver<Event>, path: &Path) -> Vec<PathBuf> {
    let mut seen = Vec::new();
    while !seen.iter().any(|seen| seen == path) {
        let event = tokio::time::timeout(TIMEOUT, events.recv())
            .await
            .unwrap_or_else(|_| panic!("no report of {path:?}, only {seen:?}"))
            .unwrap();
        assert_eq!(event.event, WatchChanged::NAME);
        let changed: WatchChanged = serde_json::from_value(event.data).unwrap();
        seen.extend(changed.paths.iter().map(|path| path.as_path().to_owned()));
    }
    seen
}

#[tokio::test]
async fn watched_folders_report_changes() {
    let mut setup = Setup::new().await;
    setup.put("p/a.txt", "a");
    setup.put("p/sub/deep.txt", "a");
    setup.put("other/b.txt", "b");
    let watch = |paths: &[&str]| WatchSetParams {
        paths: paths.iter().map(|path| home(path)).collect(),
    };
    let result = setup.call::<WatchSet>(watch(&["p", "missing"])).await;
    let failed = result.unwrap().failed;
    assert_eq!(failed.len(), 1);
    assert!(failed[0].as_path().ends_with("missing"));

    // Reading, and folders nobody asked for, are not reported.
    setup.read("p/a.txt", None).await.unwrap();
    setup.put("p/sub/deep.txt", "changed");
    setup.put("other/b.txt", "changed");
    setup.write("p/a.txt", Expected::Any, b"new").await.unwrap();
    let path = setup.phone.at("p/a.txt");
    let seen = reported(&mut setup.connection.events, &path).await;
    assert!(seen.iter().all(|seen| *seen == path), "{seen:?}");

    fs::remove_file(&path).unwrap();
    reported(&mut setup.connection.events, &path).await;

    setup.call::<WatchSet>(watch(&["other"])).await.unwrap();
    setup.put("p/late.txt", "x");
    setup.put("other/b.txt", "again");
    let path = setup.phone.at("other/b.txt");
    let seen = reported(&mut setup.connection.events, &path).await;
    assert!(!seen.contains(&setup.phone.at("p/late.txt")));
}

/// Another filesystem, without modes or links, and slower.
#[tokio::test]
#[ignore = "needs Termux with ~/storage/shared"]
async fn shared_storage_works() {
    let shared = Path::new(&std::env::var_os("HOME").unwrap()).join("storage/shared");
    let shared = tempfile::tempdir_in(shared).unwrap();
    let setup = Setup::new().await;
    symlink(shared.path(), setup.phone.at("shared")).unwrap();

    let version = setup.write("shared/a.txt", Expected::Absent, b"a").await;
    let expected = Expected::Version(version.unwrap());
    setup.write("shared/a.txt", expected, b"b").await.unwrap();
    assert_eq!(setup.text("shared/a.txt"), "b");
    assert_eq!(setup.names("shared"), ["a.txt"]);

    let rename = moving("shared/a.txt", "shared/A.txt", OnConflict::Fail);
    setup.call::<FsRename>(rename).await.unwrap();
    assert_eq!(setup.names("shared"), ["A.txt"]);

    setup.put("p/sub/a.txt", "a");
    let there = moving("p", "shared/p", OnConflict::Fail);
    setup.call::<FsRename>(there).await.unwrap();
    assert!(!setup.exists("p"));
    let again = moving("shared/p", "shared/p", OnConflict::KeepBoth);
    setup.call::<FsCopy>(again).await.unwrap();
    assert_eq!(setup.names("shared"), ["A.txt", "p", "p copy"]);

    let id = setup.trash("shared/p").await.unwrap();
    assert!(!setup.exists("shared/p"));
    setup.restore(&id).await.unwrap();
    assert_eq!(setup.text("shared/p/sub/a.txt"), "a");
    setup
        .rename("shared/p", "p", OnConflict::Fail)
        .await
        .unwrap();
    assert_eq!(setup.names("shared"), ["A.txt", "p copy"]);
}
