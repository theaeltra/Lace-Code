//! Reaches servers through the user's own `ssh`, with its keys and settings.
//!
//! `ssh` opens a port on the server that leads to the app, and runs the script
//! that starts a host there. That host dials the app like the one on the phone.
//! For a password, `ssh` starts this program again, which passes the question on.

use std::io;
use std::path::{Path, PathBuf};
use std::process::{ExitCode, Stdio};
use std::time::Duration;

use lace_agent::group::Group;
use lace_link::{Input, Sender};
use lace_proto::{
    ErrorCode, RpcError, SshAnswer, SshHostsResult, SshReport, SshRunParams, SshRunResult,
};
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{UnixListener, UnixStream};
use tokio::process::{ChildStdin, Command};
use tokio::time::sleep;
use tokio_util::sync::CancellationToken;

use crate::{files, lsp};

/// Names the socket for questions. Set for `ssh` and what it starts.
pub const QUESTIONS: &str = "LACE_SSH_QUESTIONS";

const MAX_WORDS: usize = 2_000;
const MAX_LINE: u64 = 16 << 10;
const MAX_INCLUDES: usize = 4;

/// Its last words may arrive after it has ended.
const PATIENCE: Duration = Duration::from_millis(500);

const OPTIONS: [&str; 10] = [
    // The app needs these, whatever the configuration says.
    "RemoteCommand=none",
    "SessionType=default",
    "ForkAfterAuthentication=no",
    "StdinNull=no",
    // A shared connection would keep the port open after the end.
    "ControlMaster=no",
    "ControlPath=none",
    // The port of the server is only named at this level.
    "LogLevel=INFO",
    // Notices a phone that has changed its network.
    "ServerAliveInterval=15",
    "ServerAliveCountMax=3",
    "ConnectTimeout=20",
];

#[derive(Serialize, Deserialize)]
struct Prompt {
    text: String,
}

/// Runs until the connection to the server ends.
pub async fn run(
    questions: &Path,
    params: &SshRunParams,
    cancel: &CancellationToken,
    input: Input,
    output: &Sender,
) -> Result<SshRunResult, RpcError> {
    let (host, port) = parse(&params.host)
        .ok_or_else(|| RpcError::new(ErrorCode::NotFound, "not the name of a server"))?;
    let questions = Questions::open(questions)?;
    let mut command = Command::new("ssh");
    command.arg("-T");
    for option in OPTIONS {
        command.args(["-o", option]);
    }
    // The server picks a free port.
    command.args(["-R", &format!("127.0.0.1:0:127.0.0.1:{}", params.port)]);
    if let Some(port) = port {
        command.args(["-p", &port.to_string()]);
    }
    let mut child = command
        .args(["--", host, "bash -s"])
        .env("SSH_ASKPASS", std::env::current_exe()?)
        .env("SSH_ASKPASS_REQUIRE", "force")
        .env(QUESTIONS, &questions.path)
        .env_remove("LACE_HOST_IDLE_MS")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .process_group(0)
        .kill_on_drop(true)
        .spawn()
        .map_err(|error| match error.kind() {
            io::ErrorKind::NotFound => RpcError::new(ErrorCode::ToolMissing, "ssh"),
            _ => error.into(),
        })?;
    let group = Group::of(&child);
    let (Some(stdin), Some(stderr)) = (child.stdin.take(), child.stderr.take()) else {
        return Err(RpcError::new(ErrorCode::Internal, "no pipes"));
    };

    let mut progress = Progress::default();
    let is_leaving = tokio::select! {
        is_leaving = progress.follow(stderr, stdin, params, output) => is_leaving,
        // Something it has started can keep its output open.
        () = async { let _ = child.wait().await; sleep(PATIENCE).await } => true,
        () = questions.pass_on(input, output) => false,
        () = cancel.cancelled() => false,
    };
    let status = lsp::end(&mut child, &group, is_leaving).await?;
    if cancel.is_cancelled() {
        return Err(files::cancelled());
    }
    Ok(SshRunResult {
        code: status.code(),
        started: progress.has_started,
        words: progress.words.trim().into(),
    })
}

/// A name for `ssh` and the port behind it. The name must not look like an
/// option.
fn parse(text: &str) -> Option<(&str, Option<u16>)> {
    let text = text.trim();
    let is_odd = |c: char| c.is_whitespace() || c.is_control();
    if text.is_empty() || text.starts_with('-') || text.contains(is_odd) {
        return None;
    }
    let (user, server) = match text.rsplit_once('@') {
        Some((user, server)) => (user.len() + 1, server),
        None => (0, text),
    };
    if let Some(rest) = server.strip_prefix('[') {
        // An address like `[::1]:22`. Without a user, `ssh` takes no brackets.
        let (address, port) = rest.split_once(']')?;
        let port = match port.strip_prefix(':') {
            Some(port) => Some(port.parse().ok()?),
            None if port.is_empty() => None,
            None => return None,
        };
        return (user == 0 && !address.is_empty()).then_some((address, port));
    }
    match server.split_once(':') {
        Some((name, port)) if !port.contains(':') => {
            let port = port.parse().ok()?;
            (!name.is_empty()).then_some((&text[..user + name.len()], Some(port)))
        }
        _ => (!server.is_empty()).then_some((text, None)),
    }
}

#[derive(Default)]
struct Progress {
    has_started: bool,
    words: String,
}

impl Progress {
    /// Reads what `ssh` prints and sends the script when the port is open.
    /// Returns whether `ssh` is about to end by itself.
    async fn follow(
        &mut self,
        stderr: impl AsyncRead + Unpin,
        stdin: ChildStdin,
        params: &SshRunParams,
        output: &Sender,
    ) -> bool {
        let mut stderr = BufReader::new(stderr);
        let mut stdin = Some(stdin);
        loop {
            let mut line = Vec::new();
            match (&mut stderr)
                .take(MAX_LINE)
                .read_until(b'\n', &mut line)
                .await
            {
                Ok(0) | Err(_) => return true,
                Ok(_) => {}
            }
            let line = String::from_utf8_lossy(&line);
            let line = line.trim_end();
            if let Some(port) = opened(line, params.port) {
                if let Some(mut stdin) = stdin.take() {
                    let script = format!("LACE_PORT={port}\n{}", params.script);
                    // If this fails, `ssh` tells why.
                    if stdin.write_all(script.as_bytes()).await.is_ok() {
                        self.has_started = true;
                        report(output, &SshReport::Started).await;
                    }
                }
                continue;
            }
            self.words.push_str(line);
            self.words.push('\n');
            let excess = self.words.len().saturating_sub(MAX_WORDS);
            let start = self.words.ceil_char_boundary(excess);
            self.words.drain(..start);
            if !self.has_started && line.contains("remote port forwarding failed") {
                return false;
            }
        }
    }
}

/// The port of the server, if this line names the one that leads to `port`.
fn opened(line: &str, port: u16) -> Option<u16> {
    let (opened, target) = line
        .strip_prefix("Allocated port ")?
        .split_once(" for remote forward to ")?;
    (target.rsplit_once(':')?.1 == port.to_string())
        .then(|| opened.parse().ok())
        .flatten()
}

async fn report(output: &Sender, report: &SshReport) {
    if let Ok(mut line) = serde_json::to_vec(report) {
        line.push(b'\n');
        // Fails only when the request is over.
        let _ = output.send(&line).await;
    }
}

/// Where [`ask`] finds the host. Only the user may enter the folder.
struct Questions {
    path: PathBuf,
    listener: UnixListener,
}

impl Questions {
    fn open(path: &Path) -> io::Result<Self> {
        Ok(Self {
            listener: UnixListener::bind(path)?,
            path: path.into(),
        })
    }

    /// Asks the user one question after the other. Does not end by itself.
    async fn pass_on(&self, input: Input, output: &Sender) {
        let mut answers = Answers {
            input,
            rest: Vec::new(),
        };
        let mut id = 0;
        loop {
            let Ok((stream, _)) = self.listener.accept().await else {
                sleep(PATIENCE).await;
                continue;
            };
            let mut stream = BufReader::new(stream);
            let mut line = String::new();
            let read = (&mut stream).take(MAX_LINE).read_line(&mut line).await;
            let Some(prompt) = read.ok().and_then(|_| serde_json::from_str(&line).ok()) else {
                continue;
            };
            let Prompt { text } = prompt;
            id += 1;
            let confirm = text.contains("(yes/no");
            report(output, &SshReport::Question { id, text, confirm }).await;
            // Closing the stream means that there is no answer.
            if let Some(answer) = answers.to(id).await
                && let Ok(line) = serde_json::to_vec(&answer)
            {
                let _ = stream.write_all(&line).await;
            }
        }
    }
}

impl Drop for Questions {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
    }
}

struct Answers {
    input: Input,
    rest: Vec<u8>,
}

impl Answers {
    async fn to(&mut self, id: u32) -> Option<SshAnswer> {
        loop {
            while let Some(end) = self.rest.iter().position(|byte| *byte == b'\n') {
                let line: Vec<u8> = self.rest.drain(..=end).collect();
                if let Ok(answer) = serde_json::from_slice::<SshAnswer>(&line)
                    && answer.id == id
                {
                    return answer.text.is_some().then_some(answer);
                }
            }
            self.rest.extend(self.input.next().await.ok().flatten()?);
        }
    }
}

/// What `ssh` starts when it has a question. Prints the answer.
pub async fn ask(socket: &Path) -> ExitCode {
    // It only wants to tell something, such as to touch a security key.
    if std::env::var("SSH_ASKPASS_PROMPT").is_ok_and(|kind| kind == "none") {
        return ExitCode::SUCCESS;
    }
    let text = std::env::args().nth(1).unwrap_or_default();
    match answer(socket, text).await {
        Ok(text) => {
            println!("{text}");
            ExitCode::SUCCESS
        }
        Err(_) => ExitCode::FAILURE,
    }
}

async fn answer(socket: &Path, text: String) -> io::Result<String> {
    let mut stream = UnixStream::connect(socket).await?;
    let mut line = serde_json::to_vec(&Prompt { text })?;
    line.push(b'\n');
    stream.write_all(&line).await?;
    let mut reply = Vec::new();
    stream.read_to_end(&mut reply).await?;
    let answer: SshAnswer = serde_json::from_slice(&reply)?;
    answer.text.ok_or_else(|| io::ErrorKind::NotFound.into())
}

pub fn hosts(home: &Path) -> SshHostsResult {
    let mut hosts = Vec::new();
    let folder = home.join(".ssh");
    read_hosts(home, &folder, &folder.join("config"), 0, &mut hosts);
    let path = std::env::var_os("PATH").unwrap_or_default();
    SshHostsResult {
        hosts,
        installed: std::env::split_paths(&path).any(|folder| folder.join("ssh").is_file()),
    }
}

fn read_hosts(home: &Path, folder: &Path, file: &Path, depth: usize, hosts: &mut Vec<String>) {
    // A file that `ssh` cannot read is a matter for `ssh`.
    let Ok(text) = std::fs::read(file) else {
        return;
    };
    for line in String::from_utf8_lossy(&text).lines() {
        let line = line.trim();
        let Some((keyword, values)) = line.split_once([' ', '\t', '=']) else {
            continue;
        };
        let values = values.trim_start_matches([' ', '\t', '=']);
        let values = values
            .split_whitespace()
            .map(|value| value.trim_matches('"'));
        if keyword.eq_ignore_ascii_case("host") {
            for name in values.take_while(|value| !value.starts_with('#')) {
                let is_known = hosts.iter().any(|host| host == name);
                if !name.contains(['*', '?', '!']) && parse(name).is_some() && !is_known {
                    hosts.push(name.into());
                }
            }
        } else if keyword.eq_ignore_ascii_case("include") && depth < MAX_INCLUDES {
            for pattern in values {
                let pattern = match pattern.strip_prefix("~/") {
                    Some(rest) => home.join(rest),
                    None => folder.join(pattern),
                };
                for file in matching(&pattern) {
                    read_hosts(home, folder, &file, depth + 1, hosts);
                }
            }
        }
    }
}

/// The files for a path whose last part may have one `*`.
fn matching(pattern: &Path) -> Vec<PathBuf> {
    let name = pattern.file_name().and_then(|name| name.to_str());
    let (Some((start, end)), Some(folder)) =
        (name.and_then(|name| name.split_once('*')), pattern.parent())
    else {
        return vec![pattern.into()];
    };
    let entries = std::fs::read_dir(folder).into_iter().flatten().flatten();
    let mut files: Vec<PathBuf> = entries
        .filter(|entry| {
            let name = entry.file_name();
            let name = name.to_string_lossy();
            let rest = name.strip_prefix(start);
            rest.is_some_and(|rest| rest.ends_with(end)) && !name.starts_with('.')
        })
        .map(|entry| entry.path())
        .collect();
    files.sort();
    files
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_server_can_have_a_user_and_a_port() {
        let cases = [
            ("work", Some(("work", None))),
            (" me@work ", Some(("me@work", None))),
            ("me@example.org:2222", Some(("me@example.org", Some(2222)))),
            ("example.org:22", Some(("example.org", Some(22)))),
            ("me@fe80::1", Some(("me@fe80::1", None))),
            ("[::1]:22", Some(("::1", Some(22)))),
            ("[::1]", Some(("::1", None))),
        ];
        for (text, expected) in cases {
            assert_eq!(parse(text), expected, "{text}");
        }
    }

    #[test]
    fn odd_names_are_refused() {
        for text in [
            "",
            " ",
            "-oProxyCommand=x",
            "a b",
            "a\nb",
            "me@",
            ":22",
            "work:",
            "work:99999",
            "[::1",
            "[]",
        ] {
            assert_eq!(parse(text), None, "{text:?}");
        }
    }

    #[test]
    fn only_the_port_of_the_app_counts() {
        let line = "Allocated port 40123 for remote forward to 127.0.0.1:5000";
        assert_eq!(opened(line, 5000), Some(40123));
        assert_eq!(opened(line, 500), None);
        assert_eq!(opened("Allocated port x", 5000), None);
    }

    #[test]
    fn hosts_come_from_the_configuration_and_its_includes() {
        let home = tempfile::tempdir().unwrap();
        let folder = home.path().join(".ssh");
        std::fs::create_dir_all(folder.join("more")).unwrap();
        assert!(hosts(home.path()).hosts.is_empty(), "no file");
        let config = "Include more/*.conf\n# Host no\nHost work home # note\n  HostName x\n\
                      host=\"quoted\"\nHost *\nHost !bad web?\nHost work\nHost -oX\nInclude config\n";
        std::fs::write(folder.join("config"), config).unwrap();
        std::fs::write(folder.join("more/a.conf"), "Host\tfirst\n").unwrap();
        std::fs::write(folder.join("more/a.bak"), "Host old\n").unwrap();
        assert_eq!(
            hosts(home.path()).hosts,
            ["first", "work", "home", "quoted"]
        );
    }
}
