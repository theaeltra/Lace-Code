//! A host behind a real `sshd`, with its own keys and home folder.

mod phone;

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use lace_client::{Connection, Launch, ServerBinaries};
use lace_link::{Output, Pending, Sender};
use lace_proto::{
    Empty, ErrorCode, HostInfo, HostPing, Method, RpcError, SshAnswer, SshHosts, SshReport, SshRun,
    SshRunParams, SshRunResult,
};
use phone::{HOST, Phone, TIMEOUT};
use tokio::process::{Child, Command};
use tokio::time::{sleep, timeout};

const PASSPHRASE: &str = "open sesame";

fn program(name: &str) -> Option<PathBuf> {
    let path = std::env::var_os("PATH").unwrap_or_default();
    std::env::split_paths(&path)
        .chain(["/usr/sbin".into()])
        .map(|folder| folder.join(name))
        .find(|file| file.is_file())
}

/// A phone whose `ssh` knows one server, and that server.
struct Pair {
    phone: Phone,
    server: Phone,
    sshd: Child,
    connection: Connection,
}

impl Drop for Pair {
    fn drop(&mut self) {
        // It has left the process group of the test.
        let _ = std::process::Command::new(HOST)
            .arg("shutdown")
            .env("HOME", self.server.home.path())
            .output();
    }
}

async fn keygen(file: &Path, passphrase: &str) {
    let status = Command::new("ssh-keygen")
        .args(["-q", "-t", "ed25519", "-N", passphrase, "-f"])
        .arg(file)
        .status()
        .await
        .unwrap();
    assert!(status.success());
}

impl Pair {
    /// `None` without an `sshd` on this machine.
    async fn new(passphrase: &str, extra: &str) -> Option<Self> {
        let (Some(sshd), Some(ssh), Some(bash)) =
            (program("sshd"), program("ssh"), program("bash"))
        else {
            assert!(std::env::var_os("CI").is_none(), "CI needs sshd");
            eprintln!("skipped: no sshd");
            return None;
        };
        let (phone, server) = (Phone::new(), Phone::new());
        keygen(&server.at("host_key"), "").await;
        keygen(&phone.at("key"), passphrase).await;
        std::fs::copy(phone.at("key.pub"), server.at("keys")).unwrap();
        let port = {
            let free = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            free.local_addr().unwrap().port()
        };
        let home = server.home.path().display();
        let config = format!(
            "{extra}\nListenAddress 127.0.0.1\nPort {port}\nHostKey {home}/host_key\n\
             AuthorizedKeysFile {home}/keys\nPidFile none\nStrictModes no\n\
             PasswordAuthentication no\nKbdInteractiveAuthentication no\n\
             SetEnv HOME={home} LACE_HOST_IDLE_MS=600000\n"
        );
        std::fs::write(server.at("sshd_config"), config).unwrap();
        let sshd = server
            .command(sshd.to_str().unwrap())
            .args(["-D", "-e", "-f"])
            .arg(server.at("sshd_config"))
            .spawn()
            .unwrap();
        for _ in 0..100 {
            if std::net::TcpStream::connect(("127.0.0.1", port)).is_ok() {
                break;
            }
            sleep(Duration::from_millis(50)).await;
        }

        // `ssh` finds its folder through the user database, not through HOME.
        let home = phone.home.path().display();
        let config = format!(
            "Host work\n  HostName 127.0.0.1\n  Port {port}\n  IdentityFile {home}/key\n  \
             IdentitiesOnly yes\n  IdentityAgent none\n  UserKnownHostsFile {home}/known\n  \
             GlobalKnownHostsFile none\n"
        );
        std::fs::create_dir(phone.at(".ssh")).unwrap();
        std::fs::write(phone.at(".ssh/config"), config).unwrap();
        std::fs::create_dir(phone.at("bin")).unwrap();
        let wrapper = format!(
            "#!{}\nexec {} -F {home}/.ssh/config \"$@\"\n",
            bash.display(),
            ssh.display()
        );
        std::fs::write(phone.at("bin/ssh"), wrapper).unwrap();
        make_executable(&phone.at("bin/ssh"));

        let path = std::env::var("PATH").unwrap();
        let connection = start_with_path(&phone, &format!("{home}/bin:{path}")).await;
        Some(Self {
            phone,
            server,
            sshd,
            connection,
        })
    }

    async fn launch(&self) -> Launch {
        Launch::bind_for_server(ServerBinaries {
            x86_64: self.server.host.clone(),
            aarch64: self.server.host.clone(),
        })
        .await
        .unwrap()
    }

    fn run(&self, launch: &Launch) -> Run {
        let params = SshRunParams {
            host: "work".into(),
            port: launch.port(),
            script: launch.script(),
        };
        let params = serde_json::to_value(&params).unwrap();
        let exchange = self.connection.link.open(SshRun::NAME, params).unwrap();
        Run {
            input: exchange.input,
            output: exchange.output,
            answer: exchange.answer,
            rest: Vec::new(),
        }
    }

    /// Connects without questions.
    async fn connect(&self) -> (Connection, Run) {
        let launch = self.launch().await;
        let mut run = self.run(&launch);
        let accept = launch.accept(TIMEOUT);
        let follow = async {
            while let Some(report) = run.next().await {
                match report {
                    SshReport::Question { id, text, confirm } => {
                        assert!(confirm, "{text}");
                        run.reply(id, Some("yes")).await;
                    }
                    SshReport::Started => break,
                }
            }
        };
        let (connection, ()) = tokio::join!(accept, follow);
        (connection.unwrap(), run)
    }
}

fn make_executable(file: &Path) {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(file, std::fs::Permissions::from_mode(0o755)).unwrap();
}

async fn start_with_path(phone: &Phone, path: &str) -> Connection {
    use tokio::io::AsyncWriteExt;
    let launch = Launch::bind(phone.host.clone()).await.unwrap();
    let mut bash = phone.command("bash");
    let mut child = bash
        .arg("-s")
        .env("PATH", path)
        .env("LACE_HOST_IDLE_MS", "300")
        .kill_on_drop(false)
        .stdin(Stdio::piped())
        .spawn()
        .unwrap();
    let mut stdin = child.stdin.take().unwrap();
    stdin.write_all(launch.script().as_bytes()).await.unwrap();
    drop(stdin);
    launch.accept(TIMEOUT).await.unwrap()
}

struct Run {
    input: Sender,
    output: Output,
    answer: Pending,
    rest: Vec<u8>,
}

impl Run {
    async fn next(&mut self) -> Option<SshReport> {
        loop {
            if let Some(end) = self.rest.iter().position(|byte| *byte == b'\n') {
                let line: Vec<u8> = self.rest.drain(..=end).collect();
                return Some(serde_json::from_slice(&line).unwrap());
            }
            let bytes = timeout(TIMEOUT, self.output.next()).await.unwrap()?;
            self.rest.extend(bytes);
        }
    }

    async fn question(&mut self) -> (u32, String, bool) {
        match self.next().await {
            Some(SshReport::Question { id, text, confirm }) => (id, text, confirm),
            _ => panic!("expected a question"),
        }
    }

    async fn reply(&self, id: u32, text: Option<&str>) {
        let text = text.map(Into::into);
        let mut line = serde_json::to_vec(&SshAnswer { id, text }).unwrap();
        line.push(b'\n');
        self.input.send(&line).await.unwrap();
    }

    async fn end(self) -> Result<SshRunResult, RpcError> {
        let value = timeout(TIMEOUT, self.answer.wait()).await.unwrap()?;
        Ok(serde_json::from_value(value).unwrap())
    }
}

async fn pid(connection: &Connection) -> u32 {
    connection
        .link
        .call::<HostInfo>(&Empty {})
        .await
        .unwrap()
        .pid
}

#[tokio::test]
async fn the_host_of_a_server_outlives_the_connection() {
    let Some(pair) = Pair::new("", "").await else {
        return;
    };
    let hosts = pair.connection.link.call::<SshHosts>(&Empty {}).await;
    let hosts = hosts.unwrap();
    assert_eq!((hosts.hosts, hosts.installed), (vec!["work".into()], true));

    let (remote, run) = pair.connect().await;
    assert!(remote.timings.installed.is_some());
    let first = pid(&remote).await;
    assert_ne!(first, pid(&pair.connection).await);
    // The script is over by now, and the tunnel still works.
    sleep(Duration::from_millis(1500)).await;
    remote.link.call::<HostPing>(&Empty {}).await.unwrap();

    drop(remote);
    let result = run.end().await.unwrap();
    assert_eq!(
        (result.code, result.started),
        (Some(0), true),
        "{}",
        result.words
    );

    let (remote, run) = pair.connect().await;
    assert_eq!(remote.timings.installed, None);
    assert_eq!(pid(&remote).await, first);
    drop(remote);
    assert_eq!(run.end().await.unwrap().code, Some(0));
}

#[tokio::test]
async fn questions_reach_the_app_and_answers_reach_ssh() {
    let Some(pair) = Pair::new(PASSPHRASE, "").await else {
        return;
    };
    let launch = pair.launch().await;
    let mut run = pair.run(&launch);
    let accept = tokio::spawn(launch.accept(TIMEOUT));
    let (id, text, confirm) = run.question().await;
    assert!(confirm && text.contains("authenticity"), "{text}");
    run.reply(id, Some("yes")).await;
    let (id, text, confirm) = run.question().await;
    assert!(!confirm && text.contains("passphrase"), "{text}");
    run.reply(id, Some("wrong")).await;
    let (id, ..) = run.question().await;
    run.reply(id, Some(PASSPHRASE)).await;
    assert!(matches!(run.next().await, Some(SshReport::Started)));
    let remote = accept.await.unwrap().unwrap();
    remote.link.call::<HostPing>(&Empty {}).await.unwrap();
}

#[tokio::test]
async fn a_declined_server_is_not_connected() {
    let Some(pair) = Pair::new("", "").await else {
        return;
    };
    let launch = pair.launch().await;
    let mut run = pair.run(&launch);
    let (id, ..) = run.question().await;
    run.reply(id, None).await;
    let result = run.end().await.unwrap();
    assert_eq!((result.code, result.started), (Some(255), false));
    assert!(
        result.words.contains("verification failed"),
        "{}",
        result.words
    );
    assert!(!pair.phone.at("known").exists());
    assert!(!pair.server.installed().exists());
}

#[tokio::test]
async fn cancelling_ends_ssh() {
    let Some(pair) = Pair::new("", "").await else {
        return;
    };
    let launch = pair.launch().await;
    let mut run = pair.run(&launch);
    run.question().await;
    let Run { answer, .. } = run;
    drop(answer);
    let sockets = || {
        let entries = std::fs::read_dir(pair.phone.state("")).unwrap();
        let names = entries.map(|entry| entry.unwrap().file_name().into_string().unwrap());
        names.filter(|name| name.starts_with("ssh-")).count()
    };
    for _ in 0..100 {
        if sockets() == 0 {
            break;
        }
        sleep(Duration::from_millis(50)).await;
    }
    assert_eq!(sockets(), 0, "ssh still runs");
    pair.connection
        .link
        .call::<HostPing>(&Empty {})
        .await
        .unwrap();
}

#[tokio::test]
async fn a_server_can_forbid_the_tunnel() {
    let Some(pair) = Pair::new("", "AllowTcpForwarding no").await else {
        return;
    };
    let launch = pair.launch().await;
    let mut run = pair.run(&launch);
    let (id, ..) = run.question().await;
    run.reply(id, Some("yes")).await;
    let result = run.end().await.unwrap();
    assert!(!result.started);
    assert!(
        result.words.contains("forwarding failed"),
        "{}",
        result.words
    );
    assert!(!pair.server.installed().exists());
}

#[tokio::test]
async fn a_lost_server_ends_the_connection() {
    let Some(mut pair) = Pair::new("", "").await else {
        return;
    };
    let (remote, run) = pair.connect().await;
    pair.sshd.kill().await.unwrap();
    // The process for this connection is another one, and goes on.
    remote.link.call::<HostPing>(&Empty {}).await.unwrap();
    drop(remote);
    assert!(run.end().await.unwrap().started);
}

#[tokio::test]
async fn without_ssh_and_with_odd_names_nothing_starts() {
    let phone = Phone::new();
    let bin = phone.at("bin");
    std::fs::create_dir(&bin).unwrap();
    for name in ["bash", "sha256sum", "mkdir", "cat", "chmod", "mv", "rm"] {
        std::os::unix::fs::symlink(program(name).unwrap(), bin.join(name)).unwrap();
    }
    let connection = start_with_path(&phone, bin.to_str().unwrap()).await;
    let hosts = connection.link.call::<SshHosts>(&Empty {}).await.unwrap();
    assert!(!hosts.installed);
    for (host, code) in [
        ("work", ErrorCode::ToolMissing),
        ("-oProxyCommand=x", ErrorCode::NotFound),
    ] {
        let params = SshRunParams {
            host: host.into(),
            port: 1,
            script: String::new(),
        };
        let params = serde_json::to_value(&params).unwrap();
        let exchange = connection.link.open(SshRun::NAME, params).unwrap();
        assert_eq!(exchange.answer.wait().await.unwrap_err().code, code);
    }
}
