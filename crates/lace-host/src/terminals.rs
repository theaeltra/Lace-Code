//! Terminals. They belong to the host and not to a connection, so programs in
//! them go on when Android ends the app. The bytes are not interpreted here.

use std::collections::VecDeque;
use std::fs;
use std::future::pending;
use std::io;
use std::os::fd::{BorrowedFd, OwnedFd};
use std::os::unix::process::ExitStatusExt;
use std::path::{Path, PathBuf};
use std::process::ExitStatus;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use lace_link::{Input, Sender};
use lace_proto::{
    ErrorCode, PtyAttachParams, PtyAttachResult, PtyEntry, PtyExit, PtyHeader, PtyListResult,
    PtyOpenParams, PtyOpenResult, PtyResizeParams, RpcError,
};
use rustix::fs::{Mode, OFlags, fcntl_getfl, fcntl_setfl};
use rustix::process::{
    Pid, Signal, ioctl_tiocsctty, kill_process_group, setsid, test_kill_process_group,
};
use rustix::pty::{OpenptFlags, grantpt, openpt, ptsname, unlockpt};
use rustix::termios::{
    InputModes, OptionalActions, Winsize, tcgetattr, tcgetpgrp, tcsetattr, tcsetwinsize,
};
use tokio::io::Interest;
use tokio::io::unix::AsyncFd;
use tokio::process::{Child, Command};
use tokio::sync::watch;
use tokio::time::{Instant, sleep, timeout};
use tokio_util::sync::CancellationToken;

use crate::{VERSION, files, paths::search_path};

/// Output kept for an app that comes back.
const KEPT: usize = 1024 * 1024;
/// A program may be this far ahead of an attached app before it has to wait.
const AHEAD: u64 = 128 * 1024;
const PIECE: usize = 32 * 1024;
/// Until an app shows the terminal of an agent.
const ROWS: u16 = 24;
const COLUMNS: u16 = 80;
/// An app that takes nothing for this long was frozen by Android.
const STUCK: Duration = Duration::from_secs(5);
/// After the shell ended, its last output has arrived once it is quiet for this
/// long. Programs left in the background may keep writing, hence the limit.
const QUIET: Duration = Duration::from_millis(100);
const LAST_OUTPUT: usize = 256 * 1024;
/// Programs get this long to end by themselves.
const PATIENCE: Duration = Duration::from_secs(1);
const ENDED_KEPT: usize = 16;
/// As many commands may run for one agent session.
const MAX_OWNED: usize = 5;
/// At most this much of the newest output is read at once.
const READ: u64 = 256 * 1024;

/// A command that an agent runs in a terminal.
pub struct Ran {
    pub id: String,
    /// It was still running, and nothing was started.
    pub already: bool,
    /// The ended terminal of the same command, which is gone now.
    pub replaced: Option<String>,
}

/// A part of the output, from `start` to `end`.
pub struct Part {
    pub output: Vec<u8>,
    pub start: u64,
    pub end: u64,
    pub exit: Option<PtyExit>,
}

pub struct Terminals {
    list: Mutex<Vec<Arc<Terminal>>>,
    running: watch::Sender<u32>,
}

impl Terminals {
    pub fn new() -> Self {
        Self {
            list: Mutex::default(),
            running: watch::Sender::new(0),
        }
    }

    /// How many still have their shell.
    pub fn running(&self) -> watch::Receiver<u32> {
        self.running.subscribe()
    }

    pub fn open(&self, home: &Path, params: &PtyOpenParams) -> Result<PtyOpenResult, RpcError> {
        let folder = files::expand(home, params.folder.as_path())?;
        if !fs::metadata(&folder)?.is_dir() {
            return Err(RpcError::new(ErrorCode::NotADirectory, "not a folder"));
        }
        let id = self.add(folder, shell(), size(params.rows, params.columns), None)?;
        Ok(PtyOpenResult { id })
    }

    /// Runs a command of an agent. The same command is not started twice.
    pub fn run(
        &self,
        home: &Path,
        folder: &Path,
        line: &str,
        owner: &str,
    ) -> Result<Ran, RpcError> {
        if line.trim().is_empty() {
            return Err(RpcError::new(ErrorCode::Internal, "The command is empty."));
        }
        let mut replaced = None;
        {
            let mut list = guard(&self.list);
            let same = list.iter().position(|terminal| {
                terminal
                    .job_of(owner)
                    .is_some_and(|job| job.command == line)
            });
            if let Some(index) = same {
                if !list[index].has_ended() {
                    return Ok(Ran {
                        id: list[index].id.clone(),
                        already: true,
                        replaced,
                    });
                }
                replaced = Some(list.remove(index).id.clone());
            }
            let is_running = |terminal: &&Arc<Terminal>| {
                terminal.job_of(owner).is_some() && !terminal.has_ended()
            };
            if list.iter().filter(is_running).count() >= MAX_OWNED {
                let text = "Too many commands run in terminals. Stop one of them first.";
                return Err(RpcError::new(ErrorCode::Conflict, text));
            }
        }
        // Without a shell that stays, the end and its code are those of the command.
        let mut command = Command::new("bash");
        command.arg("-c").arg(line).env("PATH", search_path(home));
        let job = Job {
            command: line.into(),
            owner: owner.into(),
        };
        let id = self.add(folder.into(), command, size(ROWS, COLUMNS), Some(job))?;
        Ok(Ran {
            id,
            already: false,
            replaced,
        })
    }

    /// The output of a command that `owner` has started.
    pub fn read(&self, id: &str, owner: &str, offset: u64) -> Result<Part, RpcError> {
        let terminal = self.owned(id, owner)?;
        let state = terminal.state.borrow();
        let newest = state.total.saturating_sub(READ).max(state.oldest());
        let start = offset.clamp(newest, state.total);
        let skipped = (start - state.oldest()) as usize;
        Ok(Part {
            output: state.kept.range(skipped..).copied().collect(),
            start,
            end: state.total,
            exit: state.exit,
        })
    }

    pub async fn stop(&self, id: &str, owner: &str) -> Result<(), RpcError> {
        self.owned(id, owner)?;
        self.close(id).await
    }

    fn owned(&self, id: &str, owner: &str) -> Result<Arc<Terminal>, RpcError> {
        let terminal = self.find(id).ok();
        terminal
            .filter(|terminal| terminal.job_of(owner).is_some())
            .ok_or_else(|| {
                RpcError::new(
                    ErrorCode::NotFound,
                    "This terminal is closed, or is not yours.",
                )
            })
    }

    fn add(
        &self,
        folder: PathBuf,
        command: Command,
        size: Winsize,
        job: Option<Job>,
    ) -> io::Result<String> {
        let (master, child) = start(&folder, command, size)?;
        let master = Arc::new(master);
        let terminal = Arc::new(Terminal {
            id: files::random_name(),
            folder,
            pid: child.id().and_then(|pid| Pid::from_raw(pid.cast_signed())),
            master: Mutex::new(Some(master.clone())),
            state: watch::Sender::new(State::default()),
            job,
        });
        let id = terminal.id.clone();
        let mut list = guard(&self.list);
        let mut spare = list.iter().filter(|terminal| terminal.has_ended()).count();
        list.retain(|terminal| {
            let is_old = spare >= ENDED_KEPT && terminal.has_ended();
            spare -= usize::from(is_old);
            !is_old
        });
        list.push(terminal.clone());
        self.running.send_modify(|running| *running += 1);
        tokio::spawn(terminal.pump(master, child, self.running.clone()));
        Ok(id)
    }

    pub async fn attach(
        &self,
        params: &PtyAttachParams,
        cancel: &CancellationToken,
        input: &mut Input,
        output: &Sender,
    ) -> Result<PtyAttachResult, RpcError> {
        let terminal = self.find(&params.id)?;
        let (attached, header) = Attached::new(&terminal, params.offset);
        tokio::select! {
            result = attached.send(header, output) => result,
            error = terminal.type_from(input) => Err(error),
            () = cancel.cancelled() => Err(RpcError::new(ErrorCode::Cancelled, "cancelled")),
        }
    }

    pub fn resize(&self, params: &PtyResizeParams) -> Result<(), RpcError> {
        if let Some(master) = self.find(&params.id)?.master() {
            tcsetwinsize(&*master, size(params.rows, params.columns)).map_err(io::Error::from)?;
        }
        Ok(())
    }

    pub async fn close(&self, id: &str) -> Result<(), RpcError> {
        let terminal = {
            let mut list = guard(&self.list);
            let index = list.iter().position(|terminal| terminal.id == id);
            list.remove(index.ok_or_else(unknown)?)
        };
        // Goes on when the app does not wait for the answer.
        let _ = tokio::spawn(terminal.end()).await;
        Ok(())
    }

    pub async fn close_all(&self) {
        let list = std::mem::take(&mut *guard(&self.list));
        let ends: Vec<_> = list
            .into_iter()
            .map(|terminal| tokio::spawn(terminal.end()))
            .collect();
        for end in ends {
            let _ = end.await;
        }
    }

    pub fn list(&self) -> PtyListResult {
        let list = guard(&self.list).clone();
        PtyListResult {
            terminals: list.iter().map(|terminal| terminal.describe()).collect(),
        }
    }

    fn find(&self, id: &str) -> Result<Arc<Terminal>, RpcError> {
        let list = guard(&self.list);
        let terminal = list.iter().find(|terminal| terminal.id == id);
        terminal.cloned().ok_or_else(unknown)
    }
}

type Master = AsyncFd<OwnedFd>;

struct Terminal {
    id: String,
    folder: PathBuf,
    /// The shell or command, which leads its session and its own process group.
    pid: Option<Pid>,
    /// Closed when the shell has ended, so that nothing left behind can use it.
    master: Mutex<Option<Arc<Master>>>,
    state: watch::Sender<State>,
    job: Option<Job>,
}

/// Why there is a command instead of the user's shell.
struct Job {
    command: String,
    /// The agent session that started it.
    owner: String,
}

#[derive(Default)]
struct State {
    /// The newest output.
    kept: VecDeque<u8>,
    /// How much there was in total.
    total: u64,
    /// How much of it reached any app.
    seen: u64,
    /// Counts the attachments. Only the newest one gets output.
    attachment: u64,
    /// How much the newest one was sent, while there is one.
    sent: Option<u64>,
    exit: Option<PtyExit>,
}

impl State {
    fn oldest(&self) -> u64 {
        self.total - self.kept.len() as u64
    }

    fn push(&mut self, bytes: &[u8]) {
        self.kept.extend(bytes);
        self.total += bytes.len() as u64;
        let excess = self.kept.len().saturating_sub(KEPT);
        // What an attached app still has to get stays.
        let sent = self.sent.map_or(usize::MAX, |sent| {
            usize::try_from(sent.saturating_sub(self.oldest())).unwrap_or(usize::MAX)
        });
        self.kept.drain(..excess.min(sent));
    }

    /// Without an app the program is free to go on.
    fn has_room(&self) -> bool {
        self.sent.is_none_or(|sent| self.total - sent < AHEAD)
    }

    fn piece(&self, start: u64) -> Vec<u8> {
        let skipped = start.saturating_sub(self.oldest()) as usize;
        let end = self.kept.len().min(skipped + PIECE);
        self.kept.range(skipped.min(end)..end).copied().collect()
    }
}

impl Terminal {
    fn job_of(&self, owner: &str) -> Option<&Job> {
        self.job.as_ref().filter(|job| job.owner == owner)
    }

    fn has_ended(&self) -> bool {
        self.state.borrow().exit.is_some()
    }

    fn master(&self) -> Option<Arc<Master>> {
        guard(&self.master).clone()
    }

    /// Takes the output until the shell has ended.
    async fn pump(
        self: Arc<Self>,
        master: Arc<Master>,
        mut child: Child,
        running: watch::Sender<u32>,
    ) {
        let mut state = self.state.subscribe();
        let mut buffer = vec![0; PIECE];
        let mut status = None;
        let mut last_output = 0;
        while last_output < LAST_OUTPUT {
            tokio::select! {
                ended = child.wait(), if status.is_none() => status = Some(ended),
                _ = state.wait_for(State::has_room) => {}
            }
            tokio::select! {
                ended = child.wait(), if status.is_none() => status = Some(ended),
                read = read(&master, &mut buffer) => match read {
                    Ok(size) if size > 0 => {
                        self.state.send_modify(|state| state.push(&buffer[..size]));
                        if status.is_some() {
                            last_output += size;
                        }
                    }
                    // Every program has closed the terminal.
                    _ => break,
                },
                () = sleep(QUIET), if status.is_some() => break,
            }
        }
        let status = match status {
            Some(status) => status,
            None => child.wait().await,
        };
        drop(master);
        *guard(&self.master) = None;
        self.state.send_modify(|state| {
            state.exit = Some(status.map_or_else(|_| PtyExit::default(), exit))
        });
        running.send_modify(|running| *running -= 1);
    }

    /// Returns only when the input breaks off. A program that reads nothing
    /// holds up its input and not its output.
    async fn type_from(&self, input: &mut Input) -> RpcError {
        loop {
            match input.next().await {
                Ok(Some(bytes)) => {
                    if let Some(master) = self.master() {
                        // After the end there is nobody to read it.
                        let _ = write(&master, &bytes).await;
                    }
                }
                Ok(None) => return pending().await,
                Err(error) => return error,
            }
        }
    }

    /// The process group that the keyboard belongs to.
    fn foreground(&self) -> Option<Pid> {
        tcgetpgrp(&*self.master()?).ok()
    }

    async fn end(self: Arc<Self>) {
        if self.has_ended() {
            return;
        }
        let groups = [self.pid, self.foreground()];
        let signal = |signal| {
            for group in groups.into_iter().flatten() {
                let _ = kill_process_group(group, signal);
            }
        };
        signal(Signal::HUP);
        // A stopped program notices the signal only when it goes on.
        signal(Signal::CONT);
        let deadline = Instant::now() + PATIENCE;
        let is_there = |group: Pid| test_kill_process_group(group).is_ok();
        while !self.has_ended() || groups.into_iter().flatten().any(is_there) {
            if Instant::now() > deadline {
                signal(Signal::KILL);
                let mut state = self.state.subscribe();
                let _ = timeout(PATIENCE, state.wait_for(|state| state.exit.is_some())).await;
                return;
            }
            sleep(Duration::from_millis(20)).await;
        }
    }

    fn describe(&self) -> PtyEntry {
        let foreground = self.foreground();
        let process = foreground.map(|pid| format!("/proc/{}", pid.as_raw_nonzero()));
        PtyEntry {
            id: self.id.clone(),
            folder: self.folder.clone().into(),
            process: process
                .as_ref()
                .and_then(|process| fs::read(format!("{process}/comm")).ok())
                .map(|name| String::from_utf8_lossy(&name).trim_end().to_owned()),
            directory: process
                .and_then(|process| fs::read_link(format!("{process}/cwd")).ok())
                .map(Into::into),
            busy: foreground.is_some() && (self.job.is_some() || foreground != self.pid),
            command: self.job.as_ref().map(|job| job.command.clone()),
            exit: self.state.borrow().exit,
        }
    }
}

/// The one app that gets the output. Dropping it lets the program run freely.
struct Attached<'a> {
    terminal: &'a Terminal,
    number: u64,
}

enum Step {
    Send(Vec<u8>),
    Wait,
    End(PtyAttachResult),
}

impl<'a> Attached<'a> {
    fn new(terminal: &'a Terminal, offset: Option<u64>) -> (Self, PtyHeader) {
        let mut number = 0;
        let mut header = PtyHeader { start: 0, seen: 0 };
        terminal.state.send_modify(|state| {
            state.attachment += 1;
            number = state.attachment;
            header.start = offset.unwrap_or(0).clamp(state.oldest(), state.total);
            header.seen = state.seen;
            state.sent = Some(header.start);
        });
        (Self { terminal, number }, header)
    }

    async fn send(&self, header: PtyHeader, output: &Sender) -> Result<PtyAttachResult, RpcError> {
        output.send(&header.encode()).await?;
        let mut sent = header.start;
        let mut states = self.terminal.state.subscribe();
        loop {
            let step = self.step(&states.borrow_and_update(), sent);
            match step {
                Step::Send(piece) => {
                    // A piece is sent as a whole or not at all, so the app can
                    // count on what it has.
                    match timeout(STUCK, output.send(&piece)).await {
                        Ok(result) => result?,
                        Err(_) => return Ok(PtyAttachResult::Behind),
                    }
                    sent += piece.len() as u64;
                    self.change(|state| {
                        state.sent = Some(sent);
                        state.seen = state.seen.max(sent);
                    });
                }
                Step::Wait => {
                    // The sender lives in the terminal.
                    let _ = states.changed().await;
                }
                Step::End(result) => return Ok(result),
            }
        }
    }

    fn step(&self, state: &State, sent: u64) -> Step {
        if state.attachment != self.number {
            Step::End(PtyAttachResult::Replaced)
        } else if sent < state.total {
            Step::Send(state.piece(sent))
        } else if let Some(exit) = state.exit {
            Step::End(PtyAttachResult::Exited(exit))
        } else {
            Step::Wait
        }
    }

    fn change(&self, change: impl FnOnce(&mut State)) {
        self.terminal.state.send_if_modified(|state| {
            let is_newest = state.attachment == self.number;
            if is_newest {
                change(state);
            }
            is_newest
        });
    }
}

impl Drop for Attached<'_> {
    fn drop(&mut self) {
        self.change(|state| state.sent = None);
    }
}

fn start(folder: &Path, mut command: Command, size: Winsize) -> io::Result<(Master, Child)> {
    let flags = OpenptFlags::RDWR | OpenptFlags::NOCTTY | OpenptFlags::CLOEXEC;
    let master = openpt(flags)?;
    grantpt(&master)?;
    unlockpt(&master)?;
    let name = ptsname(&master, Vec::new())?;
    let flags = OFlags::RDWR | OFlags::NOCTTY | OFlags::CLOEXEC;
    let terminal = rustix::fs::open(name.as_c_str(), flags, Mode::empty())?;

    let mut modes = tcgetattr(&terminal)?;
    modes.input_modes |= InputModes::IUTF8;
    // Ctrl+S and Ctrl+Q go to the program, as in Termux.
    modes.input_modes -= InputModes::IXON | InputModes::IXOFF;
    tcsetattr(&terminal, OptionalActions::Now, &modes)?;
    tcsetwinsize(&terminal, size)?;
    fcntl_setfl(&master, fcntl_getfl(&master)? | OFlags::NONBLOCK)?;

    command
        .current_dir(folder)
        .env("TERM", "xterm-256color")
        .env("COLORTERM", "truecolor")
        .env("TERM_PROGRAM", "lace-code")
        .env("TERM_PROGRAM_VERSION", VERSION)
        .env_remove("SHLVL")
        .env_remove("LACE_HOST_IDLE_MS")
        .stdin(terminal.try_clone()?)
        .stdout(terminal.try_clone()?)
        .stderr(terminal);
    // SAFETY: only system calls that are allowed between fork and exec. The
    // standard input is open at that point.
    unsafe {
        command.pre_exec(|| {
            setsid()?;
            ioctl_tiocsctty(BorrowedFd::borrow_raw(0))?;
            Ok(())
        });
    }
    // `command` holds the program's end of the terminal, and closes it here.
    let child = command.spawn()?;
    // SAFETY: the descriptor is owned, so it stays open and the same.
    let master = unsafe { AsyncFd::register(master) }?;
    Ok((master, child))
}

/// Termux's own login script knows the shell the user chose. It replaces itself
/// with that shell, so the process stays the same.
fn shell() -> Command {
    let programs = std::env::var_os("PREFIX").map(|prefix| Path::new(&prefix).join("bin"));
    let login = programs.map(|programs| programs.join("login"));
    if let Some(login) = login.filter(|login| login.is_file()) {
        let mut command = Command::new(login);
        command.env("TERMUX_HUSHLOGIN", "1");
        return command;
    }
    let mut command = Command::new(std::env::var_os("SHELL").unwrap_or_else(|| "sh".into()));
    command.arg("-l");
    command
}

async fn read(master: &Master, buffer: &mut [u8]) -> io::Result<usize> {
    let read = |fd: &OwnedFd| Ok(rustix::io::read(fd, &mut *buffer)?);
    master.async_io(Interest::READABLE, read).await
}

async fn write(master: &Master, mut bytes: &[u8]) -> io::Result<()> {
    while !bytes.is_empty() {
        let write = |fd: &OwnedFd| Ok(rustix::io::write(fd, bytes)?);
        let size = master.async_io(Interest::WRITABLE, write).await?;
        bytes = &bytes[size..];
    }
    Ok(())
}

fn size(rows: u16, columns: u16) -> Winsize {
    Winsize {
        ws_row: rows.max(1),
        ws_col: columns.max(1),
        ws_xpixel: 0,
        ws_ypixel: 0,
    }
}

fn exit(status: ExitStatus) -> PtyExit {
    PtyExit {
        code: status.code(),
        signal: status.signal(),
    }
}

fn unknown() -> RpcError {
    RpcError::new(ErrorCode::NotFound, "no such terminal")
}

fn guard<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_newest_output_is_kept() {
        let mut state = State::default();
        state.push(&[1; 10]);
        state.push(&vec![2; KEPT]);
        assert_eq!(state.oldest(), 10);
        assert_eq!(state.total, 10 + KEPT as u64);
        state.push(&[3]);
        assert_eq!(state.oldest(), 11);
        assert_eq!(state.piece(state.total - 2), [2, 3]);
        assert!(state.piece(state.total).is_empty());
        assert_eq!(state.piece(11).len(), PIECE);
    }

    #[test]
    fn output_that_was_not_sent_yet_stays() {
        let mut state = State::default();
        state.push(&vec![1; KEPT]);
        state.sent = Some(5);
        state.push(&[2; 10]);
        assert_eq!(state.oldest(), 5);
        state.sent = None;
        state.push(&[3]);
        assert_eq!(state.oldest(), 11);
    }

    #[test]
    fn a_program_waits_only_for_an_attached_app() {
        let mut state = State::default();
        state.push(&vec![0; AHEAD as usize]);
        assert!(state.has_room());
        state.sent = Some(0);
        assert!(!state.has_room());
        state.sent = Some(1);
        assert!(state.has_room());
    }
}
