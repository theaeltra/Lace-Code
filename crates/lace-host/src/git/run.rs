use std::ffi::{OsStr, OsString};
use std::io;
use std::path::Path;
use std::process::Stdio;
use std::time::Duration;

use lace_link::Sender;
use lace_proto::{ErrorCode, RpcError};
use rustix::process::{Pid, Signal, kill_process_group};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt};
use tokio::process::Command;
use tokio_util::sync::CancellationToken;

use crate::files;

/// Larger output is cut off. See [`Done::is_cut`].
pub const MAX_OUTPUT: usize = 64 << 20;
const MAX_MESSAGE: usize = 4_000;
/// How long Git may clean up after it was asked to stop.
const PATIENCE: Duration = Duration::from_secs(2);
/// A hook can leave a program behind that keeps the output open.
const LEFTOVERS: Duration = Duration::from_secs(1);

/// One run of Git, without a shell and without a terminal to ask questions.
pub struct Git<'a> {
    folder: &'a Path,
    arguments: Vec<OsString>,
    input: Vec<u8>,
    is_reading: bool,
    is_literal: bool,
    progress: Option<&'a Sender>,
}

#[derive(Debug)]
pub struct Done {
    pub output: Vec<u8>,
    pub is_cut: bool,
    pub succeeded: bool,
    errors: Vec<u8>,
}

impl<'a> Git<'a> {
    pub fn new(folder: &'a Path, arguments: &[&str]) -> Self {
        Self {
            folder,
            arguments: arguments.iter().map(OsString::from).collect(),
            input: Vec::new(),
            is_reading: false,
            is_literal: false,
            progress: None,
        }
    }

    pub fn arg(mut self, argument: impl AsRef<OsStr>) -> Self {
        self.arguments.push(argument.as_ref().into());
        self
    }

    pub fn input(mut self, input: Vec<u8>) -> Self {
        self.input = input;
        self
    }

    /// Takes no locks, so the user's own commands are not disturbed.
    pub fn reading(mut self) -> Self {
        self.is_reading = true;
        self
    }

    /// Takes `*` and `:` in paths as they are. Not for commands that run hooks,
    /// because these would get the setting too.
    pub fn literal(mut self) -> Self {
        self.is_literal = true;
        self
    }

    /// Passes on what Git prints about its progress.
    pub fn progress(mut self, output: &'a Sender) -> Self {
        self.progress = Some(output);
        self
    }

    /// Runs Git and turns a failure into an error with Git's own words.
    pub async fn run(self, cancel: &CancellationToken) -> Result<Done, RpcError> {
        let done = self.attempt(cancel).await?;
        if done.succeeded {
            Ok(done)
        } else {
            Err(done.failure())
        }
    }

    /// Runs Git and leaves it to the caller what a failure means.
    pub async fn attempt(self, cancel: &CancellationToken) -> Result<Done, RpcError> {
        if cancel.is_cancelled() {
            return Err(files::cancelled());
        }
        let mut child = self.command().spawn().map_err(|error| {
            if error.kind() == io::ErrorKind::NotFound {
                RpcError::new(ErrorCode::ToolMissing, "Git is not installed")
            } else {
                error.into()
            }
        })?;
        let mut group = Group(child.id().and_then(|id| Pid::from_raw(id.cast_signed())));
        let stdin = child.stdin.take();
        let stdout = child.stdout.take();
        let stderr = child.stderr.take();

        let mut output = Vec::new();
        let mut errors = Vec::new();
        let mut is_cut = false;
        let status = {
            let write = async {
                if let Some(mut stdin) = stdin {
                    // Git may end without reading everything.
                    let _ = stdin.write_all(&self.input).await;
                }
            };
            let read = async {
                if let Some(stdout) = stdout {
                    is_cut = collect(stdout, &mut output).await;
                }
            };
            let follow = async {
                if let Some(stderr) = stderr {
                    follow(stderr, &mut errors, self.progress).await;
                }
            };
            let pipes = async { tokio::join!(write, read, follow) };
            tokio::pin!(pipes);
            let mut is_read = false;
            let status = loop {
                tokio::select! {
                    status = child.wait() => break status?,
                    _ = &mut pipes, if !is_read => is_read = true,
                    () = cancel.cancelled() => {
                        group.signal(Signal::TERM);
                        if tokio::time::timeout(PATIENCE, child.wait()).await.is_err() {
                            group.signal(Signal::KILL);
                            let _ = child.wait().await;
                        }
                        group.0 = None;
                        return Err(files::cancelled());
                    }
                }
            };
            group.0 = None;
            if !is_read {
                let _ = tokio::time::timeout(LEFTOVERS, &mut pipes).await;
            }
            status
        };
        Ok(Done {
            output,
            is_cut,
            succeeded: status.success(),
            errors,
        })
    }

    fn command(&self) -> Command {
        let mut command = Command::new("git");
        command
            .args(&self.arguments)
            .current_dir(self.folder)
            .process_group(0)
            .stdin(if self.input.is_empty() {
                Stdio::null()
            } else {
                Stdio::piped()
            })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .env("LC_ALL", "C.UTF-8")
            .env("GIT_TERMINAL_PROMPT", "0")
            .env("GIT_PAGER", "cat")
            // Texts come from the app. Git keeps its own suggestion otherwise.
            .env("GIT_EDITOR", "true")
            .env("GIT_SEQUENCE_EDITOR", "true")
            .env("SSH_ASKPASS_REQUIRE", "never");
        for name in [
            "GIT_ASKPASS",
            "SSH_ASKPASS",
            "GIT_DIR",
            "GIT_WORK_TREE",
            "GIT_INDEX_FILE",
        ] {
            command.env_remove(name);
        }
        if self.is_literal {
            command.env("GIT_LITERAL_PATHSPECS", "1");
        }
        if self.is_reading {
            command.env("GIT_OPTIONAL_LOCKS", "0");
        }
        command
    }
}

impl Done {
    pub fn errors(&self) -> String {
        String::from_utf8_lossy(&self.errors).into_owned()
    }

    pub fn failure(&self) -> RpcError {
        let errors = readable(&self.errors);
        let message = if errors.is_empty() {
            readable(&self.output)
        } else {
            errors
        };
        let needs_credentials = [
            "terminal prompts disabled",
            "could not read Username",
            "could not read Password",
            "Authentication failed",
            "Permission denied (publickey",
            "Host key verification failed",
        ];
        let code = if needs_credentials.iter().any(|text| message.contains(text)) {
            ErrorCode::CredentialsNeeded
        } else {
            ErrorCode::GitFailed
        };
        RpcError::new(code, message)
    }
}

/// Ends the programs that Git has started, also when the work is dropped.
struct Group(Option<Pid>);

impl Group {
    fn signal(&self, signal: Signal) {
        if let Some(pid) = self.0 {
            let _ = kill_process_group(pid, signal);
        }
    }
}

impl Drop for Group {
    fn drop(&mut self) {
        self.signal(Signal::KILL);
    }
}

async fn collect(mut from: impl AsyncRead + Unpin, into: &mut Vec<u8>) -> bool {
    let mut is_cut = false;
    let mut part = vec![0; 64 << 10];
    while let Ok(size @ 1..) = from.read(&mut part).await {
        let room = MAX_OUTPUT.saturating_sub(into.len());
        is_cut |= size > room;
        into.extend_from_slice(&part[..size.min(room)]);
    }
    is_cut
}

/// Keeps the end, which is where Git says what went wrong.
async fn follow(
    mut from: impl AsyncRead + Unpin,
    into: &mut Vec<u8>,
    mut progress: Option<&Sender>,
) {
    let mut part = vec![0; 4 << 10];
    while let Ok(size @ 1..) = from.read(&mut part).await {
        into.extend_from_slice(&part[..size]);
        if into.len() > 256 << 10 {
            into.drain(..into.len() - (64 << 10));
        }
        if let Some(output) = progress
            && output.send(&part[..size]).await.is_err()
        {
            progress = None;
        }
    }
}

/// The lines as a terminal would show them at the end, without the steps of a
/// progress display.
fn readable(output: &[u8]) -> String {
    let text = String::from_utf8_lossy(output);
    let lines: Vec<&str> = text
        .lines()
        .map(|line| line.trim_end_matches('\r'))
        .map(|line| line.rsplit('\r').next().unwrap_or(line).trim_end())
        .collect();
    let text = lines.join("\n");
    let text = text.trim();
    let excess = text.chars().count().saturating_sub(MAX_MESSAGE);
    text.chars().skip(excess).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_progress_display_leaves_only_its_last_step() {
        let output = b"Counting: 10%\rCounting: 100%, done.\nfatal: no space\n\n";
        assert_eq!(readable(output), "Counting: 100%, done.\nfatal: no space");
    }

    #[test]
    fn missing_credentials_are_told_apart() {
        let done = |errors: &str| Done {
            output: Vec::new(),
            is_cut: false,
            succeeded: false,
            errors: errors.into(),
        };
        let asked =
            done("fatal: could not read Username for 'https://x': terminal prompts disabled");
        assert_eq!(asked.failure().code, ErrorCode::CredentialsNeeded);
        assert_eq!(done("fatal: bad").failure().code, ErrorCode::GitFailed);
    }
}
