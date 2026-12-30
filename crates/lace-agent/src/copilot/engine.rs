//! GitHub's own program for Copilot, as a process that speaks JSON-RPC.

use std::collections::HashMap;
use std::ffi::OsString;
use std::fs::DirBuilder;
use std::io;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use rustix::process::{Pid, Signal, test_kill_process};
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::Command;
use tokio::sync::mpsc;
use tokio::time::timeout;

use super::proxy::Proxy;
use crate::group::Group;
use crate::http::ApiError;
use crate::rpc::{AgentError, GONE, Incoming, METHOD_NOT_FOUND, Peer};

/// The files are built for a Linux without Android's C library, so they need the loader of that
/// other library.
pub const LOADER: &str = "lib/ld-musl-aarch64.so.1";
pub const PROGRAM: &str = "copilot-runtime";
pub const CERTIFICATES: &str = "etc/ssl/certs/ca-certificates.crt";

const PATIENCE: Duration = Duration::from_secs(60);
/// What the program says when something is wrong with it.
const MAX_WORDS: usize = 1000;

/// Where the events of each conversation go. `None` once the engine has ended.
type Talks = Arc<Mutex<Option<HashMap<String, mpsc::UnboundedSender<Value>>>>>;

pub struct Engine {
    peer: Peer,
    talks: Talks,
    /// Dropped in this order: the program ends before its folder goes.
    _program: Option<Program>,
    _state: Option<State>,
    _proxy: Option<Proxy>,
    /// Options of a conversation that only a test gives.
    #[cfg(test)]
    pub more: Value,
}

struct Program(Arc<Group>);

impl Drop for Program {
    fn drop(&mut self) {
        self.0.signal(Signal::KILL);
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Engine {
    /// Starts the program from the folder it was installed to. `own` is where it may write.
    pub async fn start(files: &Path, own: &Path, version: &str) -> Result<Self, ApiError> {
        let failed = |error: io::Error| {
            ApiError::new(format!("Copilot's engine could not be started: {error}"))
        };
        let state = State::new(own).map_err(failed)?;
        let proxy = Proxy::open().await.map_err(failed)?;
        let mut libraries = OsString::from(files.join("lib"));
        libraries.push(":");
        libraries.push(files.join("usr/lib"));
        let mut child = Command::new(files.join(LOADER))
            .arg("--library-path")
            .arg(libraries)
            .arg(files.join(PROGRAM))
            .args(["--server", "--stdio", "--headless"])
            .args(["--no-auto-update", "--no-auto-login"])
            // It gets nothing of the user's environment, above all no tokens of other programs.
            .env_clear()
            .env("HOME", own.join("home"))
            .env("COPILOT_HOME", state.0.join("copilot"))
            .env("TMPDIR", &state.0)
            .env("PATH", "/nowhere")
            .env("COPILOT_DISABLE_KEYTAR", "1")
            .env("SSL_CERT_FILE", files.join(CERTIFICATES))
            .current_dir(state.work())
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .process_group(0)
            .spawn()
            .map_err(failed)?;
        let group = Arc::new(Group::of(&child));
        let program = Program(group.clone());
        let (Some(stdin), Some(stdout), Some(stderr)) =
            (child.stdin.take(), child.stdout.take(), child.stderr.take())
        else {
            unreachable!("all three are pipes");
        };
        let peer = Peer::with_lengths(stdin);
        let talks = Talks::new(Mutex::new(Some(HashMap::new())));
        let reading = read(peer.clone(), stdout, talks.clone(), proxy.port);
        let reader = peer.clone();
        let listeners = talks.clone();
        tokio::spawn(async move {
            let (_, words) = tokio::join!(reading, last_words(stderr));
            let end = child.wait().await;
            group.forget();
            let end = end.map_or_else(|error| error.to_string(), |status| status.to_string());
            reader.close(format!("Copilot's engine ended ({end}). {words}").trim());
            *lock(&listeners) = None;
        });
        let engine = Self {
            peer,
            talks,
            _program: Some(program),
            _state: Some(state),
            _proxy: Some(proxy),
            #[cfg(test)]
            more: Value::Null,
        };
        engine.introduce(version).await?;
        Ok(engine)
    }

    /// An engine that a test plays.
    #[cfg(test)]
    pub async fn over(stream: tokio::io::DuplexStream) -> Result<Self, ApiError> {
        let (stdout, stdin) = tokio::io::split(stream);
        let peer = Peer::with_lengths(stdin);
        let talks = Talks::new(Mutex::new(Some(HashMap::new())));
        let reading = read(peer.clone(), stdout, talks.clone(), 9);
        let (reader, listeners) = (peer.clone(), talks.clone());
        tokio::spawn(async move {
            reading.await;
            reader.close("Copilot's engine ended.");
            *lock(&listeners) = None;
        });
        let engine = Self {
            peer,
            talks,
            _program: None,
            _state: None,
            _proxy: None,
            more: Value::Null,
        };
        engine.introduce("1.2.3").await?;
        Ok(engine)
    }

    async fn introduce(&self, version: &str) -> Result<(), ApiError> {
        let connect = json!({
            "supportedTaskKinds": ["agent", "client", "shell"],
            "clientInfo": {"editorName": "lace-code", "editorVersion": version},
        });
        self.call("connect", connect).await?;
        let network = json!({"scope": "runtime", "resolveProxy": {}});
        self.call("network.setProvider", network).await?;
        Ok(())
    }

    pub fn is_alive(&self) -> bool {
        lock(&self.talks).is_some()
    }

    pub async fn call(&self, method: &str, params: Value) -> Result<Value, ApiError> {
        #[cfg(test)]
        let params = self.with_more(method, params);
        timeout(PATIENCE, self.peer.call(method, params))
            .await
            .map_err(|_| ApiError::network("Copilot's engine did not answer."))?
            .map_err(|AgentError { code, message }| match code {
                GONE => ApiError::network(message),
                _ => super::problem("", &message),
            })
    }

    #[cfg(test)]
    fn with_more(&self, method: &str, mut params: Value) -> Value {
        if let ("session.create", Some(more)) = (method, self.more.as_object()) {
            for (name, value) in more {
                params[name] = value.clone();
            }
            // A service of a test never sees the token, and neither does GitHub.
            if let Some(params) = params.as_object_mut() {
                params.remove("gitHubToken");
            }
        }
        params
    }

    /// Sends a request whose answer does not matter.
    pub fn tell(&self, method: &str, params: Value) {
        self.peer.send(method, params, |_| {});
    }

    /// The events of a conversation, from now on.
    pub fn listen(&self, id: &str) -> mpsc::UnboundedReceiver<Value> {
        let (sender, events) = mpsc::unbounded_channel();
        if let Some(talks) = &mut *lock(&self.talks) {
            talks.insert(id.into(), sender);
        }
        events
    }

    pub fn end(&self, id: &str) {
        if let Some(talks) = &mut *lock(&self.talks) {
            talks.remove(id);
        }
        self.tell("session.abort", json!({"sessionId": id}));
        self.tell("session.destroy", json!({"sessionId": id}));
    }
}

async fn read(peer: Peer, stdout: impl AsyncRead + Unpin, talks: Talks, port: u16) {
    let own = peer.clone();
    peer.read(stdout, move |incoming| match incoming {
        Incoming::Request { id, method, .. } if method == "network.resolveProxy" => {
            own.answer(&id, &json!({"proxy": format!("PROXY 127.0.0.1:{port}")}));
        }
        Incoming::Request { id, method, .. } => {
            own.refuse(&id, METHOD_NOT_FOUND, &format!("Lace has no {method}"));
        }
        Incoming::Notification { method, mut params } if method == "session.event" => {
            let id = params["sessionId"].as_str().unwrap_or_default();
            let talk = lock(&talks)
                .as_ref()
                .and_then(|talks| talks.get(id).cloned());
            if let Some(talk) = talk {
                let _ = talk.send(params["event"].take());
            }
        }
        Incoming::Notification { .. } | Incoming::Noise(_) => {}
    })
    .await;
}

async fn last_words(mut stderr: impl AsyncRead + Unpin) -> String {
    let mut words = Vec::new();
    let mut part = [0; 1024];
    while let Ok(length @ 1..) = stderr.read(&mut part).await {
        words.extend_from_slice(&part[..length]);
        let extra = words.len().saturating_sub(MAX_WORDS);
        words.drain(..extra);
    }
    String::from_utf8_lossy(&words).trim().into()
}

/// The engine writes every conversation to disk. Lace stores them itself, so this copy lasts only
/// as long as the process.
struct State(PathBuf);

impl State {
    fn new(own: &Path) -> io::Result<Self> {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let all = own.join("run");
        remove_old(&all);
        let number = NEXT.fetch_add(1, Ordering::Relaxed);
        let state = Self(all.join(format!("{}-{number}", std::process::id())));
        for folder in [own.join("home"), state.work()] {
            DirBuilder::new()
                .recursive(true)
                .mode(0o700)
                .create(folder)?;
        }
        Ok(state)
    }

    fn work(&self) -> PathBuf {
        self.0.join("work")
    }
}

impl Drop for State {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Removes what processes left that were killed.
fn remove_old(all: &Path) {
    for entry in std::fs::read_dir(all).into_iter().flatten().flatten() {
        let name = entry.file_name();
        let owner = name
            .to_str()
            .and_then(|name| name.split('-').next()?.parse().ok())
            .and_then(Pid::from_raw);
        if owner.is_none_or(|owner| test_kill_process(owner).is_err()) {
            let _ = std::fs::remove_dir_all(entry.path());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn conversations_do_not_stay_on_disk() {
        let own = tempfile::tempdir().unwrap();
        let left = own.path().join("run/999999999-0/copilot");
        std::fs::create_dir_all(&left).unwrap();
        let first = State::new(own.path()).unwrap();
        let second = State::new(own.path()).unwrap();
        assert!(!left.exists());
        assert!(first.work().is_dir() && second.work().is_dir());
        let folder = first.0.clone();
        drop(first);
        assert!(!folder.exists() && second.work().is_dir());
    }
}
