use std::{
    collections::VecDeque,
    process::{ExitStatus, Stdio},
    time::Duration,
};

use rustix::process::Signal;
use serde_json::json;
use tokio::{
    io::AsyncReadExt,
    net::unix::pipe,
    process::Command,
    time::{Instant, sleep_until},
};

use super::{Action, Done, Front, Mode, Trouble, failed, text_content};
use crate::{group::Group, risk::is_risky};

const HEAD: usize = 10 * 1024;
const TAIL: usize = 20 * 1024;
const LIVE: usize = 4 * 1024;
/// Between the polite and the final signal.
const PATIENCE: Duration = Duration::from_secs(2);
const NEVER: Duration = Duration::from_secs(365 * 24 * 3600);

/// Start and end of an output of any length.
#[derive(Default)]
struct Output {
    head: Vec<u8>,
    tail: VecDeque<u8>,
    total: usize,
}

impl Output {
    fn push(&mut self, part: &[u8]) {
        self.total += part.len();
        let (head, rest) = part.split_at(part.len().min(HEAD - self.head.len()));
        self.head.extend(head);
        self.tail.extend(rest);
        let excess = self.tail.len().saturating_sub(TAIL);
        self.tail.drain(..excess);
    }

    fn text(&self) -> String {
        let left_out = self.total - self.head.len() - self.tail.len();
        let mut content = self.head.clone();
        if left_out > 0 {
            content.extend(format!("\n[… {left_out} bytes left out …]\n").bytes());
        }
        content.extend(&self.tail);
        String::from_utf8_lossy(&content).into_owned()
    }

    fn latest(&self) -> String {
        let all = self.head.iter().chain(&self.tail);
        let skipped = (self.head.len() + self.tail.len()).saturating_sub(LIVE);
        let content: Vec<u8> = all.skip(skipped).copied().collect();
        String::from_utf8_lossy(&content).into_owned()
    }
}

enum Cut {
    Time,
    User,
}

impl<F: Front> Action<'_, F> {
    pub async fn run_command(&mut self) -> Result<Done, Trouble> {
        let command = self.text("command")?.to_owned();
        self.show(&command, "execute", None, None);
        if command.trim().is_empty() {
            return failed("`command` is empty.");
        }
        self.permit_command(&command).await?;
        let seconds = self
            .number("timeout_seconds")
            .unwrap_or(300)
            .clamp(1, 3_600);
        let limit = Duration::from_secs(seconds as u64);
        self.change(json!({"status": "in_progress"}));

        let (status, output, cut) = self.execute(&command, limit).await?;
        let mut text = output.text();
        if !text.is_empty() && !text.ends_with('\n') {
            text.push('\n');
        }
        let end = match (cut, status.code()) {
            (Some(Cut::User), _) => {
                self.change(json!({"content": text_content(&text)}));
                return Err(Trouble::Stopped);
            }
            (Some(Cut::Time), _) => format!("[Stopped after {seconds} seconds]"),
            (None, Some(code)) => format!("[Exit code {code}]"),
            (None, None) => format!("[{status}]"),
        };
        text += &end;
        if !status.success() {
            return failed(text);
        }
        Ok(Done {
            shown: Some(text.clone()),
            output: text,
            image: None,
        })
    }

    pub(super) async fn permit_command(&mut self, command: &str) -> Result<(), Trouble> {
        if self.memory.commands.contains(command) {
            return Ok(());
        }
        if is_risky(command) {
            let always = "Always allow exactly this command in this conversation";
            if self.permit(Some(always)).await? {
                self.memory.commands.insert(command.to_owned());
            }
        } else if !self.memory.may_run && self.front.mode() != Mode::Auto {
            let always = "Always allow commands in this conversation, except risky ones";
            self.memory.may_run = self.permit(Some(always)).await?;
        }
        Ok(())
    }

    async fn execute(
        &self,
        command: &str,
        limit: Duration,
    ) -> Result<(ExitStatus, Output, Option<Cut>), Trouble> {
        let (reader, writer) = std::io::pipe()?;
        let mut reader = pipe::Receiver::from_owned_fd(reader.into())?;
        // The statement drops the command, and with it our ends of the pipe.
        let mut child = Command::new("bash")
            .arg("-c")
            .arg(command)
            .current_dir(&self.project.root)
            .env("TERM", "dumb")
            .env("PAGER", "cat")
            .env("GIT_PAGER", "cat")
            .env("GIT_TERMINAL_PROMPT", "0")
            .stdin(Stdio::null())
            .stdout(writer.try_clone()?)
            .stderr(writer)
            .process_group(0)
            .spawn()?;
        let group = Group::of(&child);

        let start = Instant::now();
        let mut output = Output::default();
        let mut buffer = vec![0; 16 * 1024];
        let mut status = None;
        let mut cut = None;
        let mut last_step = start + limit;
        let mut next_look = start + Duration::from_millis(500);
        let mut told = 0;
        loop {
            tokio::select! {
                read = reader.read(&mut buffer) => match read {
                    Ok(size) if size > 0 => output.push(&buffer[..size]),
                    // Closed by everyone, also by those who still run.
                    _ => break,
                },
                ended = child.wait(), if status.is_none() => {
                    status = Some(ended?);
                    // Ends what the command left behind, so that the pipe closes.
                    group.signal(Signal::KILL);
                    group.forget();
                    last_step = Instant::now() + PATIENCE;
                }
                () = self.stopped.cancelled(), if cut.is_none() && status.is_none() => {
                    cut = Some(Cut::User);
                    group.signal(Signal::TERM);
                    last_step = Instant::now() + PATIENCE;
                }
                () = sleep_until(last_step) => {
                    if status.is_some() {
                        break;
                    }
                    if cut.is_some() {
                        group.signal(Signal::KILL);
                        last_step = Instant::now() + NEVER;
                    } else {
                        cut = Some(Cut::Time);
                        group.signal(Signal::TERM);
                        last_step = Instant::now() + PATIENCE;
                    }
                }
                () = sleep_until(next_look), if status.is_none() => {
                    if output.total > told {
                        told = output.total;
                        self.change(json!({"content": text_content(&output.latest())}));
                    }
                    // Every look is stored, so long commands are looked at less often.
                    let pause = (start.elapsed() / 20).max(Duration::from_millis(500));
                    next_look = Instant::now() + pause;
                }
            }
        }
        let status = match status {
            Some(status) => status,
            None => {
                self.outlast(&mut child, &group, start + limit, &mut cut)
                    .await?
            }
        };
        Ok((status, output, cut))
    }

    /// Waits for a command that closed its output.
    async fn outlast(
        &self,
        child: &mut tokio::process::Child,
        group: &Group,
        limit: Instant,
        cut: &mut Option<Cut>,
    ) -> Result<ExitStatus, Trouble> {
        if cut.is_none() {
            let ended = tokio::select! {
                ended = child.wait() => Some(ended?),
                () = self.stopped.cancelled() => { *cut = Some(Cut::User); None }
                () = sleep_until(limit) => { *cut = Some(Cut::Time); None }
            };
            if let Some(status) = ended {
                group.signal(Signal::KILL);
                group.forget();
                return Ok(status);
            }
        }
        group.signal(Signal::TERM);
        let status = match tokio::time::timeout(PATIENCE, child.wait()).await {
            Ok(ended) => ended?,
            Err(_) => {
                group.signal(Signal::KILL);
                child.wait().await?
            }
        };
        group.signal(Signal::KILL);
        group.forget();
        Ok(status)
    }
}
