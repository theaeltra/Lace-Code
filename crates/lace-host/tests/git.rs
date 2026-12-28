//! Git through a real connection to the real host.

mod phone;

use std::ffi::OsStr;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::Duration;

use lace_client::Connection;
use lace_proto::{
    Empty, ErrorCode, FsRestore, FsRestoreParams, GitAction, GitBranches, GitClone, GitCloneParams,
    GitCommit, GitCommitParams, GitContent, GitContentParams, GitContentResult, GitDiscard,
    GitFolder, GitOperation, GitPathsParams, GitRun, GitRunParams, GitSide, GitStage,
    GitStageContent, GitStageContentParams, GitStatus, GitStatusResult, GitSwitch, GitSwitchAction,
    GitSwitchParams, GitUnstage, Method, RpcError, WirePath,
};
use phone::Phone;
use serde_json::{from_value, to_value};
use tokio::process::Child;

struct Setup {
    phone: Phone,
    connection: Connection,
    _host: Child,
}

impl Setup {
    /// A phone with an empty repository in the folder `p`.
    async fn new() -> Self {
        let phone = Phone::new();
        let settings = "[user]\nname = Lace\nemail = lace@example.com\n\
            [init]\ndefaultBranch = main\n[commit]\ngpgSign = false\n";
        fs::write(phone.at(".gitconfig"), settings).unwrap();
        fs::create_dir(phone.at("p")).unwrap();
        let (connection, host) = phone.start().await;
        let setup = Self {
            phone,
            connection,
            _host: host,
        };
        setup.git("p", &["init", "-q"]);
        setup
    }

    /// What the user does in a terminal.
    fn git(&self, folder: &str, arguments: &[&str]) -> String {
        let done = Command::new("git")
            .args(arguments)
            .current_dir(self.phone.at(folder))
            .env("HOME", self.phone.home.path())
            .stderr(Stdio::inherit())
            .output()
            .unwrap();
        String::from_utf8(done.stdout).unwrap().trim_end().into()
    }

    fn put(&self, path: &str, content: &str) {
        let path = self.phone.at(path);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, content).unwrap();
    }

    fn text(&self, path: &str) -> String {
        fs::read_to_string(self.phone.at(path)).unwrap()
    }

    /// Commits everything in `p`.
    fn save(&self, message: &str) {
        self.git("p", &["add", "-A"]);
        self.git("p", &["commit", "-q", "-m", message]);
    }

    fn hook(&self, name: &str, script: &str) {
        let path = format!("p/.git/hooks/{name}");
        self.put(&path, &format!("#!/usr/bin/env bash\n{script}\n"));
        // Termux has no `/usr/bin/env`, and Android no shebang support for it
        // without the help of Termux.
        let bash = std::env::var("PREFIX").map(|prefix| format!("{prefix}/bin/bash"));
        if let Ok(bash) = bash {
            self.put(&path, &format!("#!{bash}\n{script}\n"));
        }
        fs::set_permissions(self.phone.at(&path), fs::Permissions::from_mode(0o755)).unwrap();
    }

    async fn call<M: Method>(&self, params: &M::Params) -> Result<M::Output, RpcError> {
        self.connection.link.call::<M>(params).await
    }

    fn folder(&self) -> WirePath {
        self.phone.at("p").into()
    }

    async fn status(&self) -> GitStatusResult {
        let folder = self.folder();
        self.call::<GitStatus>(&GitFolder { folder }).await.unwrap()
    }

    /// The changes as `XY path`, sorted.
    async fn changes(&self) -> Vec<String> {
        let entries = self.status().await.entries;
        let mut changes: Vec<String> = entries
            .iter()
            .map(|entry| {
                let path = entry.path.as_path().to_string_lossy();
                format!("{}{} {path}", entry.index, entry.worktree)
            })
            .collect();
        changes.sort();
        changes
    }

    fn paths(&self, paths: &[&str]) -> GitPathsParams {
        GitPathsParams {
            folder: self.folder(),
            paths: paths.iter().map(|&path| wire(path)).collect(),
        }
    }

    async fn content(&self, path: &str, from: GitSide) -> Result<(String, String), ErrorCode> {
        let params = GitContentParams {
            folder: self.folder(),
            path: wire(path),
            from,
        };
        let link = &self.connection.link;
        let mut exchange = link
            .open(GitContent::NAME, to_value(params).unwrap())
            .unwrap();
        let mut output = Vec::new();
        while let Some(part) = exchange.output.next().await {
            output.extend(part);
        }
        let answer = exchange.answer.wait().await.map_err(|error| error.code)?;
        let answer: GitContentResult = from_value(answer).unwrap();
        Ok((String::from_utf8(output).unwrap(), answer.id))
    }

    async fn stage_content(
        &self,
        path: &str,
        expected: Option<&str>,
        content: &str,
    ) -> Result<(), ErrorCode> {
        let params = GitStageContentParams {
            folder: self.folder(),
            path: wire(path),
            expected: expected.map(Into::into),
        };
        let link = &self.connection.link;
        let exchange = link
            .open(GitStageContent::NAME, to_value(params).unwrap())
            .unwrap();
        exchange.input.send(content.as_bytes()).await.unwrap();
        exchange.input.finish();
        let answer = exchange.answer.wait().await;
        answer.map(|_| ()).map_err(|error| error.code)
    }

    async fn commit(&self, message: &str, amend: bool) -> Result<Empty, RpcError> {
        let params = GitCommitParams {
            folder: self.folder(),
            message: message.into(),
            amend,
        };
        self.call::<GitCommit>(&params).await
    }

    async fn run(&self, folder: &str, action: GitAction) -> Result<Empty, RpcError> {
        let folder = self.phone.at(folder).into();
        self.call::<GitRun>(&GitRunParams { folder, action }).await
    }

    async fn switch(&self, branch: &str, action: GitSwitchAction) -> Result<Empty, RpcError> {
        let params = GitSwitchParams {
            folder: self.folder(),
            branch: branch.into(),
            action,
        };
        self.call::<GitSwitch>(&params).await
    }

    async fn clone(&self, url: &str, path: &str) -> Result<(), ErrorCode> {
        let params = GitCloneParams {
            url: url.into(),
            path: self.phone.at(path).into(),
        };
        let answer = self.call::<GitClone>(&params).await;
        answer.map(|_| ()).map_err(|error| error.code)
    }

    fn origin(&self) -> String {
        self.git(".", &["init", "-q", "--bare", "origin.git"]);
        self.phone.at("origin.git").to_str().unwrap().to_owned()
    }
}

fn wire(path: &str) -> WirePath {
    Path::new(path).into()
}

#[tokio::test]
async fn a_folder_without_a_repository_says_so_and_can_get_one() {
    let setup = Setup::new().await;
    fs::create_dir(setup.phone.at("plain")).unwrap();
    let folder = GitFolder {
        folder: setup.phone.at("plain").into(),
    };
    let status = setup.call::<GitStatus>(&folder).await.unwrap();
    assert_eq!(status, GitStatusResult::default());
    setup.run("plain", GitAction::Init).await.unwrap();
    let status = setup.call::<GitStatus>(&folder).await.unwrap();
    assert_eq!(status.branch.as_deref(), Some("main"));
    assert!(status.root.is_some() && status.commit.is_none());

    let missing = GitFolder {
        folder: setup.phone.at("none").into(),
    };
    let error = setup.call::<GitStatus>(&missing).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::NotFound);
}

#[tokio::test]
async fn changes_are_listed_with_their_letters_and_any_name() {
    let setup = Setup::new().await;
    setup.put("p/kept.txt", "one\n");
    setup.put("p/gone.txt", "two\n");
    setup.put("p/old name.txt", "a longer text that Git finds again\n");
    setup.save("first");
    setup.put("p/kept.txt", "changed\n");
    fs::remove_file(setup.phone.at("p/gone.txt")).unwrap();
    setup.git("p", &["mv", "old name.txt", "new name.txt"]);
    setup.put("p/sub/:(top) *.txt", "new\n");
    let strange = OsStr::from_bytes(b"\xff.txt");
    fs::write(setup.phone.at("p").join(strange), "").unwrap();

    let status = setup.status().await;
    let renamed = status.entries.iter().find(|entry| entry.index == 'R');
    let original = renamed.unwrap().original.as_ref().unwrap();
    assert_eq!(original.as_path(), Path::new("old name.txt"));
    assert!(
        status
            .entries
            .iter()
            .any(|entry| entry.path.as_path() == Path::new(strange))
    );
    let expected = [
        ".? sub/:(top) *.txt",
        ".? \u{fffd}.txt",
        ".D gone.txt",
        ".M kept.txt",
        "R. new name.txt",
    ];
    assert_eq!(setup.changes().await, expected);

    // From a folder below, the paths still start at the top.
    let folder = setup.phone.at("p/sub").into();
    let below = setup.call::<GitStatus>(&GitFolder { folder }).await;
    assert_eq!(below.unwrap(), status);
}

#[tokio::test]
async fn staging_takes_only_the_named_files() {
    let setup = Setup::new().await;
    setup.put("p/*.txt", "star\n");
    setup.put("p/a.txt", "one\n");
    let star = setup.paths(&["*.txt"]);
    // Before the first commit too.
    setup.call::<GitStage>(&star).await.unwrap();
    assert_eq!(setup.changes().await, [".? a.txt", "A. *.txt"]);
    setup.call::<GitUnstage>(&star).await.unwrap();
    assert_eq!(setup.changes().await, [".? *.txt", ".? a.txt"]);

    setup.save("first");
    setup.put("p/a.txt", "two\n");
    fs::remove_file(setup.phone.at("p/*.txt")).unwrap();
    let both = setup.paths(&["a.txt", "*.txt"]);
    setup.call::<GitStage>(&both).await.unwrap();
    assert_eq!(setup.changes().await, ["D. *.txt", "M. a.txt"]);
    setup.call::<GitUnstage>(&both).await.unwrap();
    assert_eq!(setup.changes().await, [".D *.txt", ".M a.txt"]);

    // Nothing named is nothing done.
    setup.call::<GitStage>(&setup.paths(&[])).await.unwrap();
    assert_eq!(setup.changes().await, [".D *.txt", ".M a.txt"]);
    for outside in ["../x", "/etc/passwd", ""] {
        let error = setup.call::<GitStage>(&setup.paths(&[outside])).await;
        assert_eq!(error.unwrap_err().code, ErrorCode::PermissionDenied);
    }
}

#[tokio::test]
async fn a_part_of_a_file_can_be_staged() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one\ntwo\n");
    fs::set_permissions(setup.phone.at("p/a.txt"), fs::Permissions::from_mode(0o755)).unwrap();
    setup.save("first");
    setup.put("p/a.txt", "ONE\nTWO\n");
    let (text, id) = setup.content("a.txt", GitSide::Index).await.unwrap();
    assert_eq!(text, "one\ntwo\n");
    let staged = setup.stage_content("a.txt", Some(&id), "ONE\ntwo\n").await;
    assert_eq!(staged, Ok(()));
    assert_eq!(setup.text("p/a.txt"), "ONE\nTWO\n");
    assert_eq!(setup.changes().await, ["MM a.txt"]);
    let (text, _) = setup.content("a.txt", GitSide::Index).await.unwrap();
    assert_eq!(text, "ONE\ntwo\n");
    let (text, _) = setup.content("a.txt", GitSide::Head).await.unwrap();
    assert_eq!(text, "one\ntwo\n");
    let listed = setup.git("p", &["ls-files", "-s"]);
    assert!(listed.starts_with("100755 "), "{listed}");

    // Somebody else staged in between.
    let late = setup.stage_content("a.txt", Some(&id), "lost\n").await;
    assert_eq!(late, Err(ErrorCode::Conflict));

    setup.put("p/new.txt", "a\nb\n");
    let missing = setup.content("new.txt", GitSide::Index).await;
    assert_eq!(missing, Err(ErrorCode::NotFound));
    let new = setup.stage_content("new.txt", None, "a\n").await;
    assert_eq!(new, Ok(()));
    assert_eq!(setup.changes().await, ["AM new.txt", "MM a.txt"]);
}

#[tokio::test]
async fn discarded_changes_can_be_taken_back() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one\n");
    setup.put("p/b.txt", "two\n");
    setup.save("first");
    setup.put("p/a.txt", "staged\n");
    setup.git("p", &["add", "a.txt"]);
    setup.put("p/a.txt", "precious\n");
    fs::remove_file(setup.phone.at("p/b.txt")).unwrap();
    setup.put("p/new.txt", "new\n");

    let params = setup.paths(&["a.txt", "b.txt", "new.txt", "unknown.txt"]);
    let answer = setup.call::<GitDiscard>(&params).await.unwrap();
    assert_eq!(answer.discarded.len(), 3);
    assert_eq!(setup.text("p/a.txt"), "staged\n");
    assert_eq!(setup.text("p/b.txt"), "two\n");
    assert!(!setup.phone.at("p/new.txt").exists());
    assert_eq!(setup.changes().await, ["M. a.txt"]);

    let id = |path: &str| {
        let found = answer
            .discarded
            .iter()
            .find(|item| item.path == wire(path))
            .unwrap();
        found.id.clone()
    };
    assert_eq!(id("b.txt"), None);
    fs::remove_file(setup.phone.at("p/a.txt")).unwrap();
    for path in ["a.txt", "new.txt"] {
        let id = id(path).unwrap();
        let restored = setup.call::<FsRestore>(&FsRestoreParams { id }).await;
        restored.unwrap();
    }
    assert_eq!(setup.text("p/a.txt"), "precious\n");
    assert_eq!(setup.text("p/new.txt"), "new\n");
}

#[tokio::test]
async fn a_failed_discard_leaves_the_files_as_they_were() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one\n");
    setup.save("first");
    setup.put("p/a.txt", "precious\n");
    setup.put("p/new.txt", "new\n");
    // Another Git is at work, so the index cannot be updated. Git restores the
    // file only with the lock.
    setup.put("p/.git/index.lock", "");
    let params = setup.paths(&["a.txt", "new.txt"]);
    let error = setup.call::<GitDiscard>(&params).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::GitFailed);
    assert!(error.message.contains("index.lock"), "{}", error.message);
    assert_eq!(setup.text("p/a.txt"), "precious\n");
    assert_eq!(setup.text("p/new.txt"), "new\n");
}

#[tokio::test]
async fn commits_run_hooks_and_report_what_they_say() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one\n");
    setup.git("p", &["add", "-A"]);
    setup.hook("pre-commit", "echo 'Not on Fridays' >&2; exit 1");
    let error = setup.commit("first", false).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::GitFailed);
    assert_eq!(error.message, "Not on Fridays");

    // Patterns in hooks keep their meaning.
    setup.hook(
        "pre-commit",
        "[ \"$(git diff --cached --name-only -- '*.txt')\" = a.txt ]",
    );
    setup.commit("Überschrift\n\nmehr", false).await.unwrap();
    let log = setup.git("p", &["log", "--format=%B"]);
    assert_eq!(log.trim(), "Überschrift\n\nmehr");
    setup.hook("pre-commit", "exit 0");
    setup.commit("", true).await.unwrap();
    setup.commit("other", true).await.unwrap();
    assert_eq!(setup.git("p", &["log", "--format=%s"]), "other");
    let error = setup.commit("nothing", false).await.unwrap_err();
    assert!(error.message.contains("nothing to commit"));
}

#[tokio::test]
async fn a_cancelled_commit_leaves_no_program_behind() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one\n");
    setup.git("p", &["add", "-A"]);
    let mark = setup.phone.at("started");
    let script = format!("echo $$ > '{}'; sleep 300", mark.display());
    setup.hook("pre-commit", &script);
    let commit = setup.commit("first", false);
    let started = async {
        while !fs::read_to_string(&mark).is_ok_and(|text| text.ends_with('\n')) {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    };
    tokio::select! {
        answer = commit => panic!("{answer:?}"),
        () = started => {}
    }
    let hook = fs::read_to_string(&mark).unwrap();
    let running = Path::new("/proc").join(hook.trim());
    tokio::time::timeout(phone::TIMEOUT, async {
        while running.exists() {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();
    assert!(setup.status().await.commit.is_none());
}

#[tokio::test]
async fn branches_are_created_switched_and_followed() {
    let setup = Setup::new().await;
    setup.put("p/a.txt", "one\n");
    setup.save("first");
    let origin = setup.origin();
    let missing = setup.run("p", GitAction::Publish).await.unwrap_err();
    assert_eq!(missing.code, ErrorCode::NotFound);
    setup.git("p", &["remote", "add", "origin", &origin]);
    setup.run("p", GitAction::Publish).await.unwrap();

    setup
        .switch("topic/x", GitSwitchAction::Create)
        .await
        .unwrap();
    setup.put("p/a.txt", "two\n");
    setup.save("second");
    setup.run("p", GitAction::Publish).await.unwrap();
    setup.switch("main", GitSwitchAction::Switch).await.unwrap();
    setup.git("p", &["branch", "-q", "-D", "topic/x"]);
    assert_eq!(setup.text("p/a.txt"), "one\n");
    let folder = setup.folder();
    let listed = setup.call::<GitBranches>(&GitFolder { folder }).await;
    let branches = listed.unwrap().branches;
    let mut names: Vec<_> = branches
        .iter()
        .map(|branch| (branch.name.as_str(), branch.remote, branch.current))
        .collect();
    names.sort_unstable();
    let expected = [
        ("main", false, true),
        ("origin/main", true, false),
        ("origin/topic/x", true, false),
    ];
    assert_eq!(names, expected);

    let guess = setup.switch("topic/x", GitSwitchAction::Switch).await;
    assert_eq!(guess.unwrap_err().code, ErrorCode::GitFailed);
    let track = setup.switch("origin/topic/x", GitSwitchAction::Track).await;
    track.unwrap();
    let status = setup.status().await;
    assert_eq!(status.branch.as_deref(), Some("topic/x"));
    assert_eq!(status.upstream.as_deref(), Some("origin/topic/x"));

    // Changes that would be lost keep Git from switching.
    setup.put("p/a.txt", "precious\n");
    let error = setup.switch("main", GitSwitchAction::Switch).await;
    assert_eq!(error.unwrap_err().code, ErrorCode::GitFailed);
    assert_eq!(setup.text("p/a.txt"), "precious\n");
    let option = setup.switch("--detach", GitSwitchAction::Switch).await;
    assert_eq!(option.unwrap_err().code, ErrorCode::GitFailed);
}

#[tokio::test]
async fn work_goes_to_a_remote_and_comes_back() {
    let setup = Setup::new().await;
    let origin = setup.origin();
    setup.put("p/a.txt", "one\n");
    setup.save("first");
    setup.git("p", &["remote", "add", "origin", &origin]);
    setup.run("p", GitAction::Publish).await.unwrap();
    setup
        .clone(&format!(" {origin}\n"), "new/copy")
        .await
        .unwrap();
    assert_eq!(setup.text("new/copy/a.txt"), "one\n");
    let taken = setup.clone(&origin, "new/copy").await;
    assert_eq!(taken, Err(ErrorCode::Exists));

    setup.put("new/copy/a.txt", "theirs\n");
    setup.git("new/copy", &["commit", "-q", "-a", "-m", "theirs"]);
    setup.run("new/copy", GitAction::Push).await.unwrap();
    setup.run("p", GitAction::Fetch).await.unwrap();
    assert_eq!(setup.status().await.behind, 1);
    setup.run("p", GitAction::Pull).await.unwrap();
    assert_eq!(setup.text("p/a.txt"), "theirs\n");

    // Both sides went on, and in the same line.
    setup.put("new/copy/a.txt", "theirs again\n");
    setup.git("new/copy", &["commit", "-q", "-a", "-m", "again"]);
    setup.run("new/copy", GitAction::Push).await.unwrap();
    setup.put("p/a.txt", "mine\n");
    setup.save("mine");
    let refused = setup.run("p", GitAction::Push).await.unwrap_err();
    assert_eq!(refused.code, ErrorCode::GitFailed);
    let refused = setup.run("p", GitAction::Pull).await.unwrap_err();
    assert_eq!(refused.code, ErrorCode::GitFailed);
    let status = setup.status().await;
    assert_eq!((status.ahead, status.behind), (1, 1));
    setup.run("p", GitAction::PullMerge).await.unwrap_err();
    let status = setup.status().await;
    assert_eq!(status.operation, Some(GitOperation::Merge));
    assert!(status.message.unwrap().starts_with("Merge branch"));
    assert!(status.entries[0].conflict);
    let discard = setup.call::<GitDiscard>(&setup.paths(&["a.txt"])).await;
    assert_eq!(discard.unwrap_err().code, ErrorCode::Conflict);

    setup.run("p", GitAction::Abort).await.unwrap();
    assert_eq!(setup.text("p/a.txt"), "mine\n");
    let nothing = setup.run("p", GitAction::Abort).await.unwrap_err();
    assert_eq!(nothing.code, ErrorCode::NotFound);

    setup.run("p", GitAction::PullRebase).await.unwrap_err();
    let status = setup.status().await;
    assert_eq!(status.operation, Some(GitOperation::Rebase));
    setup.put("p/a.txt", "both\n");
    setup
        .call::<GitStage>(&setup.paths(&["a.txt"]))
        .await
        .unwrap();
    setup.run("p", GitAction::Continue).await.unwrap();
    setup.run("p", GitAction::Push).await.unwrap();
    let status = setup.status().await;
    assert_eq!((status.ahead, status.behind), (0, 0));
    assert_eq!(status.operation, None);
}

#[tokio::test]
async fn a_failed_clone_leaves_nothing_behind() {
    let setup = Setup::new().await;
    fs::create_dir(setup.phone.at("new")).unwrap();
    let missing = setup.phone.at("none.git").to_str().unwrap().to_owned();
    for url in [missing.as_str(), "--upload-pack=touch x"] {
        let failed = setup.clone(url, "new/copy").await;
        assert_eq!(failed, Err(ErrorCode::GitFailed));
    }
    assert_eq!(fs::read_dir(setup.phone.at("new")).unwrap().count(), 0);
}
