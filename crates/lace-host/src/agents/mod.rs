//! Agents that speak the Agent Client Protocol. The host is their client, so
//! that a turn goes on while the app is closed.

mod baseline;
mod process;
mod session;
mod terminal;

use std::collections::HashMap;
use std::fs::DirBuilder;
use std::io;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use lace_link::Sender;
use lace_proto::{
    AgentAnswerParams, AgentAttachParams, AgentAttachResult, AgentAuthenticateParams, AgentEntry,
    AgentListResult, AgentOriginalParams, AgentPromptParams, AgentRevertParams, AgentRevertResult,
    AgentRewindParams, AgentSetOptionParams, ErrorCode, RpcError,
};
use serde_json::{Value, json};
use tokio::sync::{oneshot, watch};
use tokio_util::sync::CancellationToken;

use lace_agent::rpc::{AgentError, GONE};
use process::{Agent, is_built_in};
use session::Session;

use crate::files::Trash;
use crate::terminals::Terminals;

/// How long an agent may take to end a turn after it was asked to.
const PATIENCE: Duration = Duration::from_secs(10);
/// How long an agent without a session stays, because starting it again can
/// take minutes.
const WARM: Duration = Duration::from_secs(5 * 60);
const AUTH_REQUIRED: i64 = -32000;

#[derive(Clone)]
pub struct Agents(Arc<Shared>);

struct Shared {
    root: PathBuf,
    /// Where the built-in agent keeps its own side of each session.
    conversations: PathBuf,
    home: PathBuf,
    /// Those that were used since the host started.
    sessions: Mutex<HashMap<String, Arc<Session>>>,
    agents: Mutex<Vec<Arc<Agent>>>,
    running: Arc<watch::Sender<u32>>,
    terminals: Arc<Terminals>,
}

/// Why an agent cannot be used. The code is for the app, the message comes
/// from the agent or the system.
#[derive(Debug)]
pub struct Failure {
    code: &'static str,
    message: String,
    /// How the user can sign in.
    methods: Option<Value>,
}

impl Failure {
    fn new(code: &'static str, message: &str) -> Self {
        Self {
            code,
            message: message.into(),
            methods: None,
        }
    }
}

impl From<AgentError> for Failure {
    fn from(error: AgentError) -> Self {
        let code = match error.code {
            GONE => "ended",
            AUTH_REQUIRED => "auth_required",
            _ => "agent_failed",
        };
        Self::new(code, &error.message)
    }
}

/// The agent's own words, for the user.
fn refused(error: AgentError) -> RpcError {
    RpcError::new(ErrorCode::AgentFailed, error.message)
}

impl Agents {
    pub fn new(
        root: PathBuf,
        conversations: PathBuf,
        home: PathBuf,
        terminals: Arc<Terminals>,
    ) -> Self {
        Self(Arc::new(Shared {
            root,
            conversations,
            home,
            sessions: Mutex::default(),
            agents: Mutex::default(),
            running: Arc::new(watch::Sender::new(0)),
            terminals,
        }))
    }

    /// The number of turns in progress.
    pub fn running(&self) -> watch::Receiver<u32> {
        self.0.running.subscribe()
    }

    /// Returns at once. The events tell when the agent can be used.
    pub fn open(&self, folder: PathBuf, command: Vec<String>) -> Result<String, RpcError> {
        if command.iter().all(|word| word.trim().is_empty()) {
            return Err(RpcError::new(ErrorCode::ToolMissing, "no command"));
        }
        if !std::fs::metadata(&folder)?.is_dir() {
            return Err(io::Error::from(io::ErrorKind::NotADirectory).into());
        }
        DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(&self.0.root)?;
        let running = self.0.running.clone();
        let session = Session::create(&self.0.root, folder, command, running)?;
        let session = Arc::new(session);
        guard(&self.0.sessions).insert(session.id.clone(), session.clone());
        self.start(&session, None)?;
        Ok(session.id.clone())
    }

    /// Starts the agent again for a session that has stopped or failed.
    pub fn resume(&self, id: &str) -> Result<(), RpcError> {
        self.start(&self.find(id)?, None)
    }

    pub fn authenticate(&self, params: AgentAuthenticateParams) -> Result<(), RpcError> {
        let session = self.find(&params.id)?;
        let mut request = json!({"methodId": params.method});
        if let Some(secret) = params.secret {
            // Keys are for the agent that belongs to the app, never for another program.
            if !is_built_in(&session.command) {
                return Err(RpcError::new(
                    ErrorCode::Untrusted,
                    "this agent signs in by itself",
                ));
            }
            request["_meta"] = secret.0;
        }
        self.start(&session, Some(request))
    }

    fn start(&self, session: &Arc<Session>, sign_in: Option<Value>) -> Result<(), RpcError> {
        let start = session.starting()?;
        let agents = self.clone();
        let session = session.clone();
        tokio::spawn(async move {
            let agent = match agents.agent(&session) {
                Ok(agent) => agent,
                Err(failure) => {
                    session.on_failed(start, failure);
                    return;
                }
            };
            tokio::select! {
                result = connect(&session, start, &agent, sign_in) => {
                    let Err(failure) = result else {
                        return;
                    };
                    if session.on_failed(start, failure)
                        && let Some(known) = session.known()
                    {
                        agent.remove(&known);
                    }
                }
                () = session.abandoned(start) => {}
            }
            agents.release(&agent, &session, Duration::ZERO);
        });
        Ok(())
    }

    /// The running agent for this folder and command, or a new one.
    fn agent(&self, session: &Session) -> Result<Arc<Agent>, Failure> {
        let mut agents = guard(&self.0.agents);
        agents.retain(|agent| !agent.has_ended());
        let known = agents
            .iter()
            .find(|agent| agent.folder == session.folder && agent.command == session.command);
        let agent = match known {
            Some(agent) => agent.clone(),
            None => {
                let log = self.0.root.join("agent.log");
                let agent = Agent::start(
                    &session.folder,
                    &session.command,
                    &self.0.home,
                    log,
                    self.0.terminals.clone(),
                )?;
                agents.push(agent.clone());
                agent
            }
        };
        guard(&agent.users).insert(session.id.clone());
        Ok(agent)
    }

    fn release(&self, agent: &Arc<Agent>, session: &Session, after: Duration) {
        // It may have been started again meanwhile.
        if !session.needs_agent() {
            guard(&agent.users).remove(&session.id);
        }
        let agents = self.clone();
        let agent = agent.clone();
        tokio::spawn(async move {
            tokio::time::sleep(after).await;
            {
                let mut agents = guard(&agents.0.agents);
                if !guard(&agent.users).is_empty() {
                    return;
                }
                agents.retain(|other| !Arc::ptr_eq(other, &agent));
            }
            agent.end().await;
        });
    }

    pub fn prompt(&self, params: &AgentPromptParams) -> Result<(), RpcError> {
        self.find(&params.id)?.prompt(&params.prompt)
    }

    pub fn answer(&self, params: &AgentAnswerParams) -> Result<(), RpcError> {
        self.find(&params.id)?
            .answer(params.request, &params.result)
    }

    pub async fn set_option(&self, params: &AgentSetOptionParams) -> Result<(), RpcError> {
        let session = self.find(&params.id)?;
        session.set_option(&params.option, &params.value).await
    }

    pub async fn rewind(&self, params: &AgentRewindParams) -> Result<(), RpcError> {
        self.find(&params.id)?.rewind(params.turn).await
    }

    pub fn cancel(&self, id: &str) -> Result<(), RpcError> {
        let session = self.find(id)?;
        let Some(turn) = session.cancel() else {
            return Ok(());
        };
        let agents = self.clone();
        tokio::spawn(async move {
            tokio::time::sleep(PATIENCE).await;
            if session.is_in_turn(Some(turn)) {
                agents.halt(&session, "not_reacting").await;
            }
        });
        Ok(())
    }

    pub async fn stop(&self, id: &str) -> Result<(), RpcError> {
        let session = self.find(id)?;
        self.halt(&session, "stopped").await;
        Ok(())
    }

    async fn halt(&self, session: &Session, code: &str) {
        if let Some((agent, was_running)) = session.stop(code).await {
            // One that is at work may not listen. It ends unless another
            // session needs it.
            let after = if was_running { Duration::ZERO } else { WARM };
            self.release(&agent, session, after);
        }
    }

    pub async fn delete(&self, id: &str) -> Result<(), RpcError> {
        let session = self.find(id)?;
        self.halt(&session, "stopped").await;
        guard(&self.0.sessions).remove(id);
        if is_built_in(&session.command)
            && let Some(known) = session.known()
        {
            lace_agent::forget(&self.0.conversations, &known)?;
        }
        Ok(session.delete()?)
    }

    pub async fn attach(
        &self,
        params: &AgentAttachParams,
        cancel: &CancellationToken,
        output: &Sender,
    ) -> Result<AgentAttachResult, RpcError> {
        let session = self.find(&params.id)?;
        session.attach(params.after, cancel, output).await
    }

    /// The newest first.
    pub fn list(&self, folder: Option<&Path>) -> Result<AgentListResult, RpcError> {
        let known = guard(&self.0.sessions).clone();
        let mut sessions: Vec<AgentEntry> = Vec::new();
        let stored = match std::fs::read_dir(&self.0.root) {
            Ok(stored) => Some(stored),
            Err(error) if error.kind() == io::ErrorKind::NotFound => None,
            Err(error) => return Err(error.into()),
        };
        for item in stored.into_iter().flatten().flatten() {
            let name = item.file_name();
            let Some(id) = name.to_str().filter(|id| is_id(id)) else {
                continue;
            };
            match known.get(id) {
                Some(session) => sessions.push(session.describe()),
                // One without readable information is not worth an error.
                None => sessions.extend(Session::describe_stored(&self.0.root, id)),
            }
        }
        sessions.retain(|session| folder.is_none_or(|folder| session.folder.as_path() == folder));
        sessions.sort_by_key(|session| std::cmp::Reverse(session.updated));
        Ok(AgentListResult { sessions })
    }

    pub async fn close_all(&self) {
        let sessions: Vec<_> = guard(&self.0.sessions).drain().collect();
        for (_, session) in sessions {
            session.stop("host_stopped").await;
        }
        let agents = std::mem::take(&mut *guard(&self.0.agents));
        let ends: Vec<_> = agents
            .into_iter()
            .map(|agent| tokio::spawn(async move { agent.end().await }))
            .collect();
        for end in ends {
            let _ = end.await;
        }
    }

    fn find(&self, id: &str) -> Result<Arc<Session>, RpcError> {
        let unknown = || RpcError::new(ErrorCode::NotFound, "no such session");
        if !is_id(id) {
            return Err(unknown());
        }
        let mut sessions = guard(&self.0.sessions);
        if let Some(session) = sessions.get(id) {
            return Ok(session.clone());
        }
        let running = self.0.running.clone();
        let session = tokio::task::block_in_place(|| Session::load(&self.0.root, id, running))?;
        let session = Arc::new(session);
        session.finish_turns();
        sessions.insert(id.into(), session.clone());
        Ok(session)
    }

    pub fn original(&self, params: &AgentOriginalParams) -> Result<Vec<u8>, RpcError> {
        let session = self.find(&params.id)?;
        tokio::task::block_in_place(|| session.original(params.turn, params.path.as_path()))
    }

    pub fn revert(
        &self,
        trash: &Trash,
        params: &AgentRevertParams,
        cancel: &CancellationToken,
    ) -> Result<AgentRevertResult, RpcError> {
        let session = self.find(&params.id)?;
        tokio::task::block_in_place(|| session.revert(trash, params.turn, &params.paths, cancel))
    }
}

async fn connect(
    session: &Arc<Session>,
    start: u64,
    agent: &Arc<Agent>,
    sign_in: Option<Value>,
) -> Result<(), Failure> {
    let about = agent.about().await?;
    if let Some(sign_in) = sign_in {
        agent.peer.call("authenticate", sign_in).await?;
    }
    let methods = about["authMethods"].clone();
    let (sender, connected) = oneshot::channel();
    session.connect(start, agent, about, |result| {
        let _ = sender.send(result);
    })?;
    match connected.await {
        Ok(Ok(())) => Ok(()),
        Ok(Err(error)) => {
            let mut failure = Failure::from(error);
            if failure.code == "auth_required" {
                failure.methods = Some(methods);
            }
            Err(failure)
        }
        Err(_) => Err(Failure::new("ended", "")),
    }
}

/// Ids become names of folders.
fn is_id(id: &str) -> bool {
    !id.is_empty() && id.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn guard<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}
