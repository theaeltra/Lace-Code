//! Searching a project through a real connection to the real host.

mod phone;

use std::ffi::OsStr;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::symlink;

use lace_client::Connection;
use lace_proto::{
    ErrorCode, FindFiles, FindFilesParams, FindFilesResult, FindReplace, FindReplaceParams,
    FindReplaceResult, FindText, FindTextParams, FindTextResult, FindUndo, FindUndoParams,
    FoundText, Method, ReplaceIn, TextQuery,
};
use phone::Phone;
use serde_json::{from_slice, from_value, to_value};
use tokio::process::Child;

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

    async fn files(
        &self,
        folder: &str,
        query: &str,
        refresh: bool,
    ) -> Result<FindFilesResult, ErrorCode> {
        let params = FindFilesParams {
            folder: self.phone.at(folder).into(),
            query: query.into(),
            limit: 50,
            refresh,
        };
        let answer = self.connection.link.call::<FindFiles>(&params).await;
        answer.map_err(|error| error.code)
    }

    fn text(&self, path: &str) -> String {
        fs::read_to_string(self.phone.at(path)).unwrap()
    }

    /// Searches the folder `p`.
    async fn search(
        &self,
        change: impl FnOnce(&mut FindTextParams),
    ) -> Result<(Vec<FoundText>, FindTextResult), ErrorCode> {
        let mut params = FindTextParams {
            folder: self.phone.at("p").into(),
            query: query("one"),
            include: String::new(),
            exclude: String::new(),
            replacement: None,
            skip: Vec::new(),
        };
        change(&mut params);
        let link = &self.connection.link;
        let params = to_value(params).unwrap();
        let mut exchange = link.open(FindText::NAME, params).unwrap();
        let mut output = Vec::new();
        while let Some(bytes) = exchange.output.next().await {
            output.extend(bytes);
        }
        let answer = exchange.answer.wait().await.map_err(|error| error.code)?;
        let lines = output.split(|&byte| byte == b'\n');
        let mut found: Vec<FoundText> = lines
            .filter(|line| !line.is_empty())
            .map(|line| from_slice(line).unwrap())
            .collect();
        found.sort_by(|a, b| a.path.as_path().cmp(b.path.as_path()));
        Ok((found, from_value(answer).unwrap()))
    }

    async fn replace(&self, files: Vec<ReplaceIn>) -> FindReplaceResult {
        let params = FindReplaceParams {
            folder: self.phone.at("p").into(),
            query: query("one"),
            replacement: "two".into(),
            files,
        };
        let answer = self.connection.link.call::<FindReplace>(&params).await;
        answer.unwrap()
    }

    async fn undo(&self, id: &str) -> Result<(u32, Vec<ErrorCode>), ErrorCode> {
        let params = FindUndoParams { id: id.into() };
        let answer = self.connection.link.call::<FindUndo>(&params).await;
        let undone = answer.map_err(|error| error.code)?;
        let failed = undone.failed.iter().map(|file| file.error.code).collect();
        Ok((undone.files, failed))
    }
}

fn query(text: &str) -> TextQuery {
    TextQuery {
        text: text.into(),
        match_case: false,
        whole_word: false,
        regex: false,
    }
}

fn names(found: &[FoundText]) -> Vec<&str> {
    found
        .iter()
        .map(|file| file.path.as_path().to_str().unwrap())
        .collect()
}

/// All matches of these files.
fn all(found: &[FoundText]) -> Vec<ReplaceIn> {
    found
        .iter()
        .map(|file| ReplaceIn {
            path: file.path.clone(),
            version: file.version.clone(),
            matches: Vec::new(),
        })
        .collect()
}

fn paths(found: &FindFilesResult) -> Vec<String> {
    let mut paths: Vec<_> = found
        .files
        .iter()
        .map(|file| file.path.as_path().to_string_lossy().into_owned())
        .collect();
    paths.sort();
    paths
}

#[tokio::test]
async fn files_are_found_without_ignored_ones() {
    let setup = Setup::new().await;
    for path in [
        "p/src/main.rs",
        "p/.github/build.yml",
        "p/target/main.o",
        "p/.git/main",
        "p/node_modules/a/main.js",
        "p/.lace-save-1/main",
        "outside/main.rs",
    ] {
        setup.put(path, "");
    }
    setup.put("p/.gitignore", "/target\n");
    symlink(setup.phone.at("outside"), setup.phone.at("p/linked")).unwrap();
    symlink(
        setup.phone.at("outside/main.rs"),
        setup.phone.at("p/link-main.rs"),
    )
    .unwrap();

    let found = setup.files("p", "main", false).await.unwrap();
    assert_eq!(paths(&found), ["link-main.rs", "src/main.rs"]);
    assert_eq!(found.total, 2);
    let all = setup.files("p", "", false).await.unwrap();
    assert_eq!(
        paths(&all),
        [
            ".github/build.yml",
            ".gitignore",
            "link-main.rs",
            "src/main.rs"
        ]
    );
}

#[tokio::test]
async fn the_list_is_read_again_only_when_asked() {
    let setup = Setup::new().await;
    setup.put("p/one.txt", "");
    setup.put("q/one.txt", "");
    assert_eq!(setup.files("p", "txt", true).await.unwrap().total, 1);
    setup.put("p/two.txt", "");
    assert_eq!(setup.files("p", "txt", false).await.unwrap().total, 1);
    assert_eq!(setup.files("p", "txt", true).await.unwrap().total, 2);
    assert_eq!(setup.files("q", "txt", false).await.unwrap().total, 1);
}

#[tokio::test]
async fn unusual_names_and_missing_folders() {
    let setup = Setup::new().await;
    setup.put("p/a", "");
    let name = OsStr::from_bytes(b"na\xffme");
    fs::write(setup.phone.at("p").join(name), "").unwrap();
    let found = setup.files("p", "name", false).await;
    // The broken letter is replaced for the search, but the path stays usable.
    let found = found.unwrap();
    assert_eq!(found.files[0].path.as_path(), name);
    assert!(found.files[0].matches.is_empty());

    let missing = setup.files("nowhere", "a", false).await;
    assert_eq!(missing.unwrap_err(), ErrorCode::NotFound);
    let file = setup.files("p/a", "a", false).await;
    assert_eq!(file.unwrap_err(), ErrorCode::NotADirectory);
}

#[tokio::test]
async fn text_is_found_in_files_that_git_would_keep() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "zero\n  One, one\n");
    setup.put("p/src/b.rs", "fn one() {}");
    setup.put("p/target/c.rs", "one");
    setup.put("p/node_modules/d.js", "one");
    setup.put("p/image", "\0one");
    setup.put("p/.gitignore", "/target");
    fs::write(setup.phone.at("p/latin"), b"one \xe9").unwrap();
    symlink(setup.phone.at("p/a.txt"), setup.phone.at("p/link")).unwrap();

    let (found, total) = setup.search(|_| {}).await.unwrap();
    assert_eq!(names(&found), ["a.txt", "src/b.rs"]);
    assert_eq!((total.files, total.matches, total.truncated), (2, 3, false));
    let second = &found[0].matches[1];
    assert_eq!((second.line, second.column), (2, 8));
    assert_eq!(second.text, "One, one");
    assert_eq!((second.start, second.end), (5, 8));
    assert_eq!(second.replacement, None);

    let (found, _) = setup.search(|p| p.include = "src".into()).await.unwrap();
    assert_eq!(names(&found), ["src/b.rs"]);
    let (found, _) = setup.search(|p| p.exclude = "*.rs".into()).await.unwrap();
    assert_eq!(names(&found), ["a.txt"]);
    let case = setup.search(|p| {
        p.query.match_case = true;
        p.replacement = Some("1".into());
    });
    let (found, total) = case.await.unwrap();
    assert_eq!(total.matches, 2);
    assert_eq!(found[0].matches[0].replacement.as_deref(), Some("1"));
}

#[tokio::test]
async fn searches_that_cannot_work_or_find_too_much() {
    let setup = Setup::new().await;
    setup.put("p/a", &"one\n".repeat(15_000));
    setup.put("p/b", &"one\n".repeat(15_000));
    let bad = setup.search(|p| {
        p.query.regex = true;
        p.query.text = "(".into();
    });
    assert_eq!(bad.await.unwrap_err(), ErrorCode::BadPattern);
    let missing = setup.search(|p| p.folder = "~/nowhere".into());
    assert_eq!(missing.await.unwrap_err(), ErrorCode::NotFound);
    let (found, total) = setup.search(|_| {}).await.unwrap();
    assert_eq!(found.len(), 2);
    assert_eq!((total.matches, total.truncated), (20_000, true));
}

#[tokio::test]
async fn a_search_can_be_stopped() {
    let setup = Setup::new().await;
    for number in 0..40 {
        setup.put(&format!("p/{number}"), &"one\n".repeat(400));
    }
    let params = to_value(FindTextParams {
        folder: setup.phone.at("p").into(),
        query: query("one"),
        include: String::new(),
        exclude: String::new(),
        replacement: None,
        skip: Vec::new(),
    });
    // Nobody takes the output, so the search waits in the middle.
    let exchange = setup.connection.link.open(FindText::NAME, params.unwrap());
    drop(exchange.unwrap());
    let (_, total) = setup.search(|p| p.include = "/7".into()).await.unwrap();
    assert_eq!(total.matches, 400);
}

#[tokio::test]
async fn replacing_and_putting_back() {
    let setup = Setup::new().await;
    setup.put("p/a", "one One\r\n");
    setup.put("p/b", "one one one");
    setup.put("p/c", "none");
    let (found, _) = setup.search(|_| {}).await.unwrap();
    let mut files = all(&found);
    files[1].matches = vec![1];
    let done = setup.replace(files).await;
    assert_eq!((done.files, done.matches), (3, 4));
    assert!(done.failed.is_empty());
    assert_eq!(setup.text("p/a"), "two two\r\n");
    assert_eq!(setup.text("p/b"), "one two one");
    assert_eq!(setup.text("p/c"), "ntwo");

    let id = done.id.unwrap();
    assert_eq!(setup.undo(&id).await, Ok((3, vec![])));
    assert_eq!(setup.text("p/a"), "one One\r\n");
    assert_eq!(setup.text("p/b"), "one one one");
    assert_eq!(setup.undo(&id).await, Err(ErrorCode::NotFound));
    assert_eq!(setup.undo("../bin").await, Err(ErrorCode::NotFound));
}

#[tokio::test]
async fn files_that_have_changed_are_left_alone() {
    let setup = Setup::new().await;
    for path in ["p/a", "p/b", "p/c"] {
        setup.put(path, "one");
    }
    let (found, _) = setup.search(|_| {}).await.unwrap();
    setup.put("p/b", "one, and more");
    let mut files = all(&found);
    files.push(ReplaceIn {
        path: "../outside".into(),
        ..files[0].clone()
    });
    setup.put("outside", "one");
    let done = setup.replace(files).await;
    let failed: Vec<_> = done.failed.iter().map(|file| file.error.code).collect();
    assert_eq!(failed, [ErrorCode::Conflict, ErrorCode::PermissionDenied]);
    assert_eq!(setup.text("p/b"), "one, and more");
    assert_eq!(setup.text("outside"), "one");

    // The newer text of a file wins over the undo, which can be tried again.
    setup.put("p/c", "newer");
    let id = done.id.unwrap();
    assert_eq!(setup.undo(&id).await, Ok((1, vec![ErrorCode::Conflict])));
    assert_eq!(setup.text("p/a"), "one");
    assert_eq!(setup.text("p/c"), "newer");
}

#[tokio::test]
async fn nothing_to_replace_leaves_nothing_behind() {
    let setup = Setup::new().await;
    setup.put("p/a", "two");
    let (found, _) = setup.search(|p| p.query = query("two")).await.unwrap();
    let done = setup.replace(all(&found)).await;
    assert_eq!((done.id, done.files, done.failed.len()), (None, 0, 0));
    let trash = setup.phone.at(".local/share/lace-code/trash");
    assert_eq!(fs::read_dir(trash).map_or(0, |items| items.count()), 0);
}

#[tokio::test]
async fn files_with_unsaved_text_are_left_to_the_app() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one");
    setup.put("p/b.txt", "one");
    setup.put("p/target/c.rs", "one");
    setup.put("p/.gitignore", "/target");
    let skip = || vec!["a.txt".into(), "target/c.rs".into()];
    let (found, total) = setup.search(|p| p.skip = skip()).await.unwrap();
    assert_eq!(names(&found), ["b.txt"]);
    assert_eq!(total.skipped, ["a.txt".into()]);
    let narrow = setup.search(|p| {
        p.skip = skip();
        p.include = "b.txt".into();
    });
    let (_, total) = narrow.await.unwrap();
    assert!(total.skipped.is_empty());
}
