use std::collections::{HashMap, HashSet, VecDeque};
use std::ffi::OsString;
use std::fs::OpenOptions;
use std::io::{self, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::process::{ExitStatus, Stdio};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use rustix::process::Signal;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::{Child, Command};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use super::session::{Session, refusal};
use super::terminal::{self, TERMINAL};
use super::{Failure, guard};
use crate::VERSION;
use crate::paths::search_path;
use crate::terminals::Terminals;
use lace_agent::group::Group;
use lace_agent::rpc::{AgentError, GONE, Incoming, METHOD_NOT_FOUND, Peer};

const MAX_LOG: u64 = 1 << 20;
const MAX_DETAIL: usize = 2_000;
/// Broken lines are reported, but not without end.
const MAX_FAULTS: u32 = 5;
const PATIENCE: Duration = Duration::from_secs(4);

/// Stands for the agent that is part of this program.
const BUILT_IN: &str = "lace";

pub fn is_built_in(command: &[String]) -> bool {
    command == [BUILT_IN]
}

/// A running agent. All sessions with the same folder and command share it,
/// because some agents take minutes to start.
pub struct Agent {
    pub folder: PathBuf,
    pub command: Vec<String>,
    pub peer: Peer,
    /// Lace's ids of the sessions that need it.
    pub users: Mutex<HashSet<String>>,
    /// By the agent's own ids.
    sessions: Mutex<HashMap<String, Arc<Session>>>,
    /// The answer to `initialize`.
    about: watch::Sender<Option<Result<Arc<Value>, AgentError>>>,
    group: Group,
    faults: AtomicU32,
    /// The end of what it wrote to its error output.
    words: Mutex<VecDeque<u8>>,
    ended: CancellationToken,
    home: PathBuf,
    terminals: Arc<Terminals>,
}

impl Agent {
    pub fn start(
        folder: &Path,
        command: &[String],
        home: &Path,
        log: PathBuf,
        terminals: Arc<Terminals>,
    ) -> Result<Arc<Self>, Failure> {
        let line: Vec<OsString> = if is_built_in(command) {
            let itself = std::env::current_exe()
                .map_err(|error| Failure::new("not_started", &error.to_string()))?;
            vec![itself.into(), "agent".into()]
        } else {
            command.iter().map(OsString::from).collect()
        };
        let (program, arguments) = line
            .split_first()
            .ok_or_else(|| Failure::new("tool_missing", "no command"))?;
        let mut child = Command::new(program)
            .args(arguments)
            .current_dir(folder)
            .process_group(0)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .env("PATH", search_path(home))
            .env_remove("LACE_HOST_IDLE_MS")
            .spawn()
            .map_err(|error| match error.kind() {
                io::ErrorKind::NotFound => Failure::new("tool_missing", &program.to_string_lossy()),
                _ => Failure::new("not_started", &error.to_string()),
            })?;
        let group = Group::of(&child);
        let (Some(stdin), Some(stdout), Some(stderr)) =
            (child.stdin.take(), child.stdout.take(), child.stderr.take())
        else {
            return Err(Failure::new("not_started", "no pipes"));
        };
        let agent = Arc::new(Self {
            folder: folder.into(),
            command: command.into(),
            peer: Peer::new(stdin),
            users: Mutex::default(),
            sessions: Mutex::default(),
            about: watch::Sender::new(None),
            group,
            faults: AtomicU32::new(0),
            words: Mutex::default(),
            ended: CancellationToken::new(),
            home: home.into(),
            terminals,
        });
        let introduced = agent.clone();
        agent.peer.send("initialize", introduction(), move |about| {
            introduced.about.send_replace(Some(about.map(Arc::new)));
        });
        let errors = tokio::spawn(agent.clone().keep_errors(stderr, log));
        tokio::spawn(agent.clone().follow(child, stdout, errors));
        Ok(agent)
    }

    async fn follow(
        self: Arc<Self>,
        mut child: Child,
        stdout: impl AsyncRead + Unpin,
        errors: tokio::task::JoinHandle<()>,
    ) {
        let status = {
            let reading = self.peer.read(stdout, |incoming| self.receive(incoming));
            tokio::pin!(reading);
            tokio::select! {
                status = child.wait() => {
                    // What it wrote last may still be on its way.
                    let _ = tokio::time::timeout(PATIENCE, &mut reading).await;
                    status
                }
                () = &mut reading => {
                    match tokio::time::timeout(PATIENCE, child.wait()).await {
                        Ok(status) => status,
                        Err(_) => {
                            self.group.signal(Signal::KILL);
                            child.wait().await
                        }
                    }
                }
            }
        };
        self.group.signal(Signal::KILL);
        self.group.forget();
        let _ = tokio::time::timeout(Duration::from_millis(500), errors).await;
        let reason = self.last_words(status.ok());
        self.ended.cancel();
        // Sessions that still start hear it from their open request.
        self.peer.close(&reason);
        let sessions: Vec<_> = guard(&self.sessions).drain().collect();
        for (_, session) in sessions {
            session.on_agent_ended(&self, &reason);
        }
    }

    fn receive(self: &Arc<Self>, incoming: Incoming) {
        match incoming {
            Incoming::Notification { method, params } => {
                if method == "$/cancel_request" {
                    let sessions: Vec<_> = guard(&self.sessions).values().cloned().collect();
                    for session in sessions {
                        session.on_withdrawn(&params["requestId"]);
                    }
                } else if let ("session/update", Some(session)) =
                    (method.as_str(), self.of(&params))
                {
                    session.on_update(params);
                }
            }
            Incoming::Request { id, method, params } if method == TERMINAL => {
                let agent = self.clone();
                tokio::spawn(async move {
                    let answer = match agent.of(&params) {
                        Some(session) => {
                            terminal::answer(&agent.terminals, &agent.home, &session, &params).await
                        }
                        None => json!({"error": "There is no such session."}),
                    };
                    agent.peer.answer(&id, &answer);
                });
            }
            Incoming::Request { id, method, params } => match refusal(&method) {
                None => {
                    let text = format!("{method} is not supported");
                    self.peer.refuse(&id, METHOD_NOT_FOUND, &text);
                }
                Some(refusal) => match self.of(&params) {
                    Some(session) => session.on_request(self, id, &method, params),
                    None => self.peer.answer(&id, &refusal),
                },
            },
            Incoming::Noise(text) => {
                if self.faults.fetch_add(1, Ordering::Relaxed) < MAX_FAULTS {
                    let sessions: Vec<_> = guard(&self.sessions).values().cloned().collect();
                    for session in sessions {
                        session.on_fault(&text);
                    }
                }
            }
        }
    }

    fn of(&self, params: &Value) -> Option<Arc<Session>> {
        guard(&self.sessions)
            .get(params["sessionId"].as_str()?)
            .cloned()
    }

    pub fn add(&self, id: &str, session: Arc<Session>) {
        guard(&self.sessions).insert(id.into(), session);
    }

    pub fn remove(&self, id: &str) {
        guard(&self.sessions).remove(id);
    }

    /// What the agent told about itself. This can take minutes.
    pub async fn about(&self) -> Result<Arc<Value>, AgentError> {
        let mut about = self.about.subscribe();
        let about = about.wait_for(Option::is_some).await;
        match about.as_deref() {
            Ok(Some(about)) => about.clone(),
            _ => Err(AgentError {
                code: GONE,
                message: String::new(),
            }),
        }
    }

    pub fn has_ended(&self) -> bool {
        self.ended.is_cancelled()
    }

    /// Ends the agent and everything it has started.
    pub async fn end(&self) {
        self.group.signal(Signal::TERM);
        if tokio::time::timeout(PATIENCE, self.ended.cancelled())
            .await
            .is_err()
        {
            self.group.signal(Signal::KILL);
            self.ended.cancelled().await;
        }
    }

    /// Errors go to a log of their own, never into the conversation.
    async fn keep_errors(self: Arc<Self>, mut from: impl AsyncRead + Unpin, log: PathBuf) {
        let mut log = OpenOptions::new()
            .create(true)
            .append(true)
            .mode(0o600)
            .open(log)
            .ok();
        let mut part = vec![0; 8 << 10];
        while let Ok(size @ 1..) = from.read(&mut part).await {
            {
                let mut words = guard(&self.words);
                words.extend(&part[..size]);
                let excess = words.len().saturating_sub(MAX_DETAIL);
                words.drain(..excess);
            }
            if let Some(log) = &mut log {
                if log.metadata().is_ok_and(|log| log.len() > MAX_LOG) {
                    let _ = log.set_len(0);
                }
                let _ = log.write_all(&part[..size]);
            }
        }
    }

    fn last_words(&self, status: Option<ExitStatus>) -> String {
        let status = status.map_or_else(|| "ended".into(), |status| status.to_string());
        let words: Vec<u8> = guard(&self.words).iter().copied().collect();
        let words = String::from_utf8_lossy(&words);
        format!("{status}\n{}", words.trim()).trim_end().into()
    }
}

fn introduction() -> Value {
    // On a server, localhost would be another machine than for the app.
    let has_browser = std::env::var_os("PREFIX").is_some();
    json!({
        "protocolVersion": 1,
        "clientCapabilities": {
            "auth": {"terminal": true},
            "elicitation": {"form": {}},
            "session": {"notices": {}, "compaction": {}, "configOptions": {"boolean": {}}},
            "_meta": {"lace": {"browser": has_browser}},
        },
        "clientInfo": {"name": "lace-code", "title": "Lace Code", "version": VERSION},
    })
}
