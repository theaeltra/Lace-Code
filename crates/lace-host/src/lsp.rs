//! Runs language servers for the app. The app speaks the protocol. This part
//! finds and starts the programs, and turns lines into framed messages and back.

use std::os::unix::fs::PermissionsExt;
use std::os::unix::process::ExitStatusExt;
use std::path::Path;
use std::process::{ExitStatus, Stdio};
use std::time::Duration;

use lace_agent::group::Group;
use lace_link::{Input, Sender};
use lace_proto::{ErrorCode, LspRunParams, LspRunResult, RpcError};
use rustix::process::Signal;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::process::{Child, Command};
use tokio::sync::watch;
use tokio::time::{Instant, sleep, sleep_until, timeout};
use tokio_util::sync::CancellationToken;

use crate::files;
use crate::paths::search_path;

const MAX_MESSAGE: usize = 32 << 20;
const MAX_HEADER: u64 = 8 << 10;
const MAX_WORDS: usize = 2_000;
const PATIENCE: Duration = Duration::from_secs(2);

/// The language servers of one connection. They end with it.
#[derive(Default)]
pub struct Servers {
    deadline: watch::Sender<Option<Instant>>,
}

pub fn find(home: &Path, programs: Vec<String>) -> Vec<String> {
    let path = search_path(home);
    let is_there = |program: &String| {
        std::env::split_paths(&path).any(|folder| {
            folder
                .join(program)
                .metadata()
                .is_ok_and(|file| file.is_file() && file.permissions().mode() & 0o111 != 0)
        })
    };
    programs.into_iter().filter(is_there).collect()
}

impl Servers {
    /// All servers end after this time, unless this is called again before.
    /// Android can freeze the app, so it cannot keep the time itself.
    pub fn rest(&self, seconds: Option<u64>) {
        let deadline = seconds.map(|seconds| Instant::now() + Duration::from_secs(seconds));
        self.deadline.send_replace(deadline);
    }

    /// Returns when the server has ended.
    pub async fn run(
        &self,
        home: &Path,
        params: &LspRunParams,
        cancel: &CancellationToken,
        input: &mut Input,
        output: &Sender,
    ) -> Result<LspRunResult, RpcError> {
        let folder = files::expand(home, params.folder.as_path())?;
        if !folder.is_dir() {
            return Err(RpcError::new(ErrorCode::NotFound, "no such folder"));
        }
        let (program, arguments) = params
            .command
            .split_first()
            .ok_or_else(|| RpcError::new(ErrorCode::ToolMissing, "no command"))?;
        let mut child = Command::new(program)
            .args(arguments)
            .current_dir(folder)
            .env("PATH", search_path(home))
            .env_remove("LACE_HOST_IDLE_MS")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .process_group(0)
            .kill_on_drop(true)
            .spawn()
            .map_err(|error| match error.kind() {
                std::io::ErrorKind::NotFound => {
                    RpcError::new(ErrorCode::ToolMissing, program.as_str())
                }
                _ => error.into(),
            })?;
        let group = Group::of(&child);
        let (Some(stdin), Some(stdout), Some(stderr)) =
            (child.stdin.take(), child.stdout.take(), child.stderr.take())
        else {
            return Err(RpcError::new(ErrorCode::Internal, "no pipes"));
        };
        let words = tokio::spawn(last_words(stderr));

        let (is_rested, problem) = tokio::select! {
            read = forward(stdout, output) => (false, read.err()),
            () = feed(stdin, input) => (false, None),
            () = passed(self.deadline.subscribe()) => (true, None),
            () = cancel.cancelled() => (false, None),
        };
        // A server that closed its output is probably about to end by itself.
        let is_leaving = !is_rested && problem.is_none() && !cancel.is_cancelled();
        let status = end(&mut child, &group, is_leaving).await?;
        if cancel.is_cancelled() {
            return Err(files::cancelled());
        }
        let words = timeout(PATIENCE, words).await;
        Ok(LspRunResult {
            code: status.code(),
            signal: status.signal(),
            rested: is_rested,
            problem,
            words: words.ok().and_then(Result::ok).unwrap_or_default(),
        })
    }
}

/// Puts each line from the app into a frame. After the last one the server
/// has a moment to leave by itself.
async fn feed(mut stdin: impl AsyncWrite + Unpin, input: &mut Input) {
    // When the server no longer reads, its output tells what happened.
    let _ = write_frames(&mut stdin, input).await;
    drop(stdin);
    sleep(PATIENCE).await;
}

async fn write_frames(
    stdin: &mut (impl AsyncWrite + Unpin),
    input: &mut Input,
) -> Result<(), RpcError> {
    let mut message = Vec::new();
    while let Some(part) = input.next().await? {
        let mut rest = part.as_slice();
        while let Some(end) = rest.iter().position(|byte| *byte == b'\n') {
            message.extend_from_slice(&rest[..end]);
            rest = &rest[end + 1..];
            let header = format!("Content-Length: {}\r\n\r\n", message.len());
            stdin.write_all(header.as_bytes()).await?;
            stdin.write_all(&message).await?;
            stdin.flush().await?;
            message.clear();
        }
        if message.len() + rest.len() > MAX_MESSAGE {
            return Err(RpcError::new(ErrorCode::TooLarge, "message too large"));
        }
        message.extend_from_slice(rest);
    }
    Ok(())
}

/// Sends each message of the server as one line. The error says what was
/// wrong with its output.
async fn forward(stdout: impl AsyncRead + Unpin, output: &Sender) -> Result<(), String> {
    let mut stdout = BufReader::with_capacity(64 << 10, stdout);
    while let Some(length) = read_header(&mut stdout).await? {
        let mut message = Vec::new();
        let mut body = (&mut stdout).take(length as u64);
        let read = body.read_to_end(&mut message).await;
        if read.map_err(|error| error.to_string())? < length {
            return Err("the output ended in the middle of a message".into());
        }
        // Line breaks inside of texts are escaped, so these are only layout.
        for byte in &mut message {
            if matches!(byte, b'\n' | b'\r') {
                *byte = b' ';
            }
        }
        message.push(b'\n');
        if output.send(&message).await.is_err() {
            return Ok(());
        }
    }
    Ok(())
}

/// The length of the next message, or `None` at the end of the output.
async fn read_header(stdout: &mut (impl AsyncBufReadExt + Unpin)) -> Result<Option<usize>, String> {
    let mut header = stdout.take(MAX_HEADER);
    let mut length = None;
    let mut is_first = true;
    loop {
        let mut line = Vec::new();
        let read = header.read_until(b'\n', &mut line).await;
        if read.map_err(|error| error.to_string())? == 0 && is_first {
            return Ok(None);
        }
        is_first = false;
        let line = String::from_utf8_lossy(&line);
        if !line.ends_with('\n') {
            return Err(format!("not a message: {}", start_of(&line)));
        }
        let line = line.trim_end();
        if line.is_empty() {
            let length = length.ok_or("a message without a length")?;
            return if length > MAX_MESSAGE {
                Err("message too large".into())
            } else {
                Ok(Some(length))
            };
        }
        let Some((name, value)) = line.split_once(':') else {
            return Err(format!("not a message: {}", start_of(line)));
        };
        if name.eq_ignore_ascii_case("content-length") {
            length = value.trim().parse().ok();
        }
    }
}

fn start_of(line: &str) -> String {
    line.chars().take(200).collect()
}

async fn passed(mut deadline: watch::Receiver<Option<Instant>>) {
    loop {
        let until = *deadline.borrow_and_update();
        let wait = async {
            match until {
                Some(until) => sleep_until(until).await,
                None => std::future::pending().await,
            }
        };
        tokio::select! {
            () = wait => return,
            changed = deadline.changed() => if changed.is_err() {
                std::future::pending::<()>().await;
            },
        }
    }
}

pub async fn end(
    child: &mut Child,
    group: &Group,
    is_leaving: bool,
) -> std::io::Result<ExitStatus> {
    let mut status = None;
    if is_leaving {
        status = timeout(PATIENCE, child.wait()).await.ok();
    }
    if status.is_none() {
        group.signal(Signal::TERM);
        status = timeout(PATIENCE, child.wait()).await.ok();
    }
    // Servers start helpers, which must not outlive them.
    group.signal(Signal::KILL);
    let status = match status {
        Some(status) => status,
        None => child.wait().await,
    };
    group.forget();
    status
}

async fn last_words(mut stderr: impl AsyncRead + Unpin) -> String {
    let mut words = Vec::new();
    let mut part = vec![0; 8 << 10];
    while let Ok(size @ 1..) = stderr.read(&mut part).await {
        words.extend_from_slice(&part[..size]);
        let excess = words.len().saturating_sub(MAX_WORDS);
        words.drain(..excess);
    }
    String::from_utf8_lossy(&words).trim().into()
}
