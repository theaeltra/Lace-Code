//! The real host, started by the real script, with a temporary home folder.

use std::io::Write;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{ExitStatus, Stdio};
use std::sync::Arc;
use std::time::Duration;

use lace_client::{Connection, Event, HostBinary, Launch, LaunchError, Session, Stage};
use lace_proto::control::{Command as Control, Status};
use lace_proto::{
    Empty, ErrorCode, FsList, FsListParams, HostInfo, HostInfoResult, HostPing, HostReplace,
    HostShutdown, PROTOCOL_VERSION,
};
use tempfile::TempDir;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, UnixListener};
use tokio::process::{Child, Command};

const HOST: &str = env!("CARGO_BIN_EXE_lace-host");
const TIMEOUT: Duration = Duration::from_secs(20);

struct Phone {
    home: TempDir,
    host: Arc<HostBinary>,
}

impl Phone {
    fn new() -> Self {
        let bytes = std::fs::read(HOST).unwrap();
        Self {
            home: tempfile::tempdir().unwrap(),
            host: Arc::new(HostBinary::new("dev", bytes).unwrap()),
        }
    }

    fn at(&self, path: &str) -> PathBuf {
        self.home.path().join(path)
    }

    fn installed(&self) -> PathBuf {
        self.at(".local/share/lace-code/bin/dev/lace-host")
    }

    fn state(&self, name: &str) -> PathBuf {
        self.at(".local/state/lace-code").join(name)
    }

    fn command(&self, program: &str) -> Command {
        let mut command = Command::new(program);
        command
            .env("HOME", self.home.path())
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        command
    }

    /// What Termux does with the intent.
    async fn run_script(&self, script: &str) -> Child {
        self.run_script_with(script, "600000").await
    }

    async fn run_script_with(&self, script: &str, idle_ms: &str) -> Child {
        let mut bash = self.command("bash");
        let mut child = bash
            .arg("-s")
            .env("LACE_HOST_IDLE_MS", idle_ms)
            .spawn()
            .unwrap();
        child
            .stdin
            .take()
            .unwrap()
            .write_all(script.as_bytes())
            .await
            .unwrap();
        child
    }

    async fn start(&self) -> (Connection, Child) {
        let launch = Launch::bind(self.host.clone()).await.unwrap();
        let child = self.run_script(&launch.script()).await;
        (launch.accept(TIMEOUT).await.unwrap(), child)
    }

    /// Something that holds the lock and the socket like a host of another
    /// version. Ends when told to shut down, and reports the commands it got.
    fn fake_host(&self, status: Status) -> tokio::task::JoinHandle<Vec<String>> {
        std::fs::create_dir_all(self.state("")).unwrap();
        let lock = std::fs::File::create(self.state("host.lock")).unwrap();
        lock.try_lock().unwrap();
        let listener = UnixListener::bind(self.state("host.sock")).unwrap();
        tokio::spawn(async move {
            let _lock = lock;
            let mut seen = Vec::new();
            loop {
                let (stream, _) = listener.accept().await.unwrap();
                let mut stream = BufReader::new(stream);
                let mut line = String::new();
                stream.read_line(&mut line).await.unwrap();
                let command = serde_json::from_str(&line).unwrap();
                let reply = serde_json::to_string(&status).unwrap() + "\n";
                stream.write_all(reply.as_bytes()).await.unwrap();
                match command {
                    Control::Status => seen.push("status".into()),
                    Control::Attach { .. } => seen.push("attach".into()),
                    Control::Shutdown => {
                        seen.push("shutdown".into());
                        return seen;
                    }
                }
            }
        })
    }
}

fn old_host(protocol: u32, terminals: u32) -> Status {
    Status {
        protocol,
        version: "old".into(),
        pid: 1,
        terminals,
        agents: 0,
    }
}

async fn info(connection: &Connection) -> HostInfoResult {
    connection.link.call::<HostInfo>(&Empty {}).await.unwrap()
}

async fn ended(mut child: Child) -> ExitStatus {
    tokio::time::timeout(TIMEOUT, child.wait())
        .await
        .expect("it did not end")
        .unwrap()
}

fn files_in(dir: &Path) -> Vec<String> {
    let entries = std::fs::read_dir(dir).into_iter().flatten();
    entries
        .map(|entry| entry.unwrap().file_name().into_string().unwrap())
        .collect()
}

#[tokio::test]
async fn first_start_installs_and_the_next_one_does_not() {
    let phone = Phone::new();
    std::fs::create_dir(phone.at("projects")).unwrap();
    let old = phone.at(".local/share/lace-code/bin/old");
    std::fs::create_dir_all(&old).unwrap();
    std::fs::write(old.join("lace-host"), "old").unwrap();

    let (connection, child) = phone.start().await;
    assert!(connection.timings.installed.is_some());
    let info = info(&connection).await;
    assert_eq!((info.version.as_str(), info.outdated), ("dev", None));
    assert_eq!(info.home.as_path(), phone.home.path());
    let params = FsListParams { path: "~".into() };
    let list = connection.link.call::<FsList>(&params).await.unwrap();
    assert!(
        list.entries
            .iter()
            .any(|entry| entry.name.as_path() == "projects")
    );
    let missing = FsListParams {
        path: "~/missing".into(),
    };
    let error = connection.link.call::<FsList>(&missing).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::NotFound);

    let mode = |path: &Path| std::fs::metadata(path).unwrap().permissions().mode() & 0o777;
    assert_eq!(mode(&phone.installed()), 0o700);
    assert_eq!(mode(&phone.state("")), 0o700);
    assert_eq!(files_in(phone.installed().parent().unwrap()), ["lace-host"]);

    connection
        .link
        .call::<HostShutdown>(&Empty {})
        .await
        .unwrap();
    assert!(ended(child).await.success());
    assert!(!old.exists(), "other versions are removed");
    assert!(!phone.state("host.sock").exists());

    let (connection, _child) = phone.start().await;
    assert_eq!(connection.timings.installed, None);
}

#[tokio::test]
async fn a_running_host_takes_the_next_connection() {
    let phone = Phone::new();
    let (first, _child) = phone.start().await;
    let pid = info(&first).await.pid;
    drop(first);

    let (second, helper) = phone.start().await;
    assert_eq!(info(&second).await.pid, pid);
    assert!(
        ended(helper).await.success(),
        "the second process only hands over"
    );
}

#[tokio::test]
async fn two_starts_at_once_end_with_one_host() {
    let phone = Phone::new();
    let ((first, _a), (second, _b)) = tokio::join!(phone.start(), phone.start());
    assert_eq!(info(&first).await.pid, info(&second).await.pid);
}

#[tokio::test]
async fn a_host_that_was_killed_does_not_block_the_next() {
    let phone = Phone::new();
    let (connection, mut child) = phone.start().await;
    child.kill().await.unwrap();
    connection.link.closed().await;
    assert!(phone.state("host.sock").exists(), "left behind");
    let (connection, _child) = phone.start().await;
    connection.link.call::<HostPing>(&Empty {}).await.unwrap();
}

#[tokio::test]
async fn a_damaged_binary_is_replaced() {
    let phone = Phone::new();
    let (connection, child) = phone.start().await;
    connection
        .link
        .call::<HostShutdown>(&Empty {})
        .await
        .unwrap();
    ended(child).await;
    let file = std::fs::OpenOptions::new()
        .append(true)
        .open(phone.installed())
        .unwrap();
    { file }.write_all(b"x").unwrap();

    let (connection, _child) = phone.start().await;
    assert!(connection.timings.installed.is_some());
}

/// Runs the script against a fake app that sends `reply` as the binary.
async fn install_with(phone: &Phone, reply: &[u8]) -> ExitStatus {
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    let fake = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = format!("port={}", fake.local_addr().unwrap().port());
    let script = launch.script();
    let start = script.find("port=").unwrap();
    let end = start + script[start..].find(' ').unwrap();
    let child = phone
        .run_script(&(script[..start].to_string() + &port + &script[end..]))
        .await;
    let (mut stream, _) = fake.accept().await.unwrap();
    stream.write_all(reply).await.unwrap();
    drop(stream);
    ended(child).await
}

#[tokio::test]
async fn wrong_and_interrupted_downloads_are_not_installed() {
    let phone = Phone::new();
    let whole = std::fs::read(HOST).unwrap();
    for reply in [&b""[..], b"#!/bin/sh\n", &whole[..whole.len() / 2]] {
        assert_eq!(install_with(&phone, reply).await.code(), Some(21));
        assert_eq!(files_in(phone.installed().parent().unwrap()), [""; 0]);
    }
}

#[tokio::test]
async fn install_failures_have_their_own_exit_codes() {
    let phone = Phone::new();
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    let script = launch.script();
    drop(launch);
    assert_eq!(
        ended(phone.run_script(&script).await).await.code(),
        Some(20)
    );

    let phone = Phone::new();
    std::fs::write(phone.at(".local"), "a file in the way").unwrap();
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    assert_eq!(
        ended(phone.run_script(&launch.script()).await).await.code(),
        Some(22)
    );
    let result = launch.accept(Duration::from_millis(1)).await;
    assert!(matches!(result, Err(LaunchError::Timeout(Stage::Waiting))));
}

#[tokio::test]
async fn an_idle_old_host_is_ended() {
    for protocol in [PROTOCOL_VERSION, PROTOCOL_VERSION + 1] {
        let phone = Phone::new();
        let old = phone.fake_host(old_host(protocol, 0));
        let (connection, _child) = phone.start().await;
        assert_eq!(info(&connection).await.version, "dev");
        assert_eq!(old.await.unwrap(), ["status", "shutdown"]);
    }
}

#[tokio::test]
async fn a_busy_old_host_is_replaced_only_on_request() {
    let phone = Phone::new();
    let status = old_host(PROTOCOL_VERSION + 1, 2);
    let old = phone.fake_host(status.clone());
    let (connection, _child) = phone.start().await;
    let before = info(&connection).await;
    assert_eq!(before.outdated, Some(status));
    let params = FsListParams { path: "~".into() };
    let error = connection.link.call::<FsList>(&params).await.unwrap_err();
    assert_eq!(error.code, ErrorCode::HostOutdated);
    assert!(!old.is_finished());

    connection
        .link
        .call::<HostReplace>(&Empty {})
        .await
        .unwrap();
    assert_eq!(old.await.unwrap(), ["status", "shutdown"]);
    let after = info(&connection).await;
    assert_eq!((after.outdated, after.pid), (None, before.pid));
    connection.link.call::<FsList>(&params).await.unwrap();

    // It is a full host now.
    let (next, _helper) = phone.start().await;
    assert_eq!(info(&next).await.pid, after.pid);
}

#[tokio::test]
async fn declining_to_replace_leaves_the_old_host_alone() {
    let phone = Phone::new();
    let old = phone.fake_host(old_host(PROTOCOL_VERSION + 1, 1));
    let (connection, child) = phone.start().await;
    drop(connection);
    assert!(ended(child).await.success());
    assert!(!old.is_finished());
    assert!(phone.state("host.sock").exists());
}

#[tokio::test]
async fn an_unused_host_ends() {
    let phone = Phone::new();
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    let child = phone.run_script_with(&launch.script(), "300").await;
    let connection = launch.accept(TIMEOUT).await.unwrap();
    tokio::time::sleep(Duration::from_millis(900)).await;
    connection.link.call::<HostPing>(&Empty {}).await.unwrap();
    drop(connection);
    assert!(ended(child).await.success());
}

#[tokio::test]
async fn the_command_line_reaches_the_host() {
    let phone = Phone::new();
    let run = |argument: &'static str| {
        let mut command = phone.command(HOST);
        command
            .arg(argument)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        async move { command.output().await.unwrap() }
    };
    let output = run("status").await;
    assert!(!output.status.success());
    assert!(
        String::from_utf8(output.stderr)
            .unwrap()
            .contains("no host is running")
    );

    let (_connection, child) = phone.start().await;
    let output = run("status").await;
    assert!(
        String::from_utf8(output.stdout)
            .unwrap()
            .starts_with("lace-host dev (pid ")
    );
    assert!(run("shutdown").await.status.success());
    assert!(ended(child).await.success());
}

#[tokio::test]
async fn a_wrong_secret_is_refused_and_does_not_reach_a_running_host() {
    let phone = Phone::new();
    let (connection, _child) = phone.start().await;
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    let port = {
        let script = launch.script();
        let rest = &script[script.find("port=").unwrap() + 5..];
        rest[..rest.find(' ').unwrap()].to_string()
    };
    let waiting = tokio::spawn(launch.accept(Duration::from_secs(2)));
    let mut child = phone.command(HOST).arg("connect").spawn().unwrap();
    let line = format!("{port} {}\n", "ab".repeat(32));
    child
        .stdin
        .take()
        .unwrap()
        .write_all(line.as_bytes())
        .await
        .unwrap();
    assert!(!ended(child).await.success());
    assert!(matches!(
        waiting.await.unwrap(),
        Err(LaunchError::Timeout(Stage::Waiting))
    ));
    connection.link.call::<HostPing>(&Empty {}).await.unwrap();
}

#[tokio::test]
async fn a_session_reports_the_whole_connection_as_events() {
    let phone = Phone::new();
    let session = Session::start(phone.host.clone(), TIMEOUT).await.unwrap();
    let child = phone.run_script(session.script()).await;
    assert!(matches!(
        session.next().await,
        Some(Event::Connected {
            installed_ms: Some(_),
            ..
        })
    ));

    session.request(1, "fs.list".into(), serde_json::json!({ "path": "~" }));
    let Some(Event::Result { id: 1, value }) = session.next().await else {
        panic!("no answer");
    };
    assert_eq!(value["entries"][0]["name"], ".local");

    session.request(2, "fs.list".into(), serde_json::json!({ "path": "~/no" }));
    let Some(Event::Error { id: 2, error }) = session.next().await else {
        panic!("no error");
    };
    assert_eq!(error.code, ErrorCode::NotFound);

    session.request(3, "host.shutdown".into(), serde_json::json!({}));
    loop {
        match session.next().await.unwrap() {
            Event::Closed => break,
            Event::Result { id: 3, .. } | Event::Error { id: 3, .. } => {}
            event => panic!("unexpected {event:?}"),
        }
    }
    assert!(ended(child).await.success());
}
