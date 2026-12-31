use std::collections::BTreeMap;
use std::fs::{DirBuilder, File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{DirBuilderExt, FileExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, SystemTime};

use lace_link::Sender;
use lace_proto::{
    AgentAttachResult, AgentEntry, AgentRevertResult, AgentState, ErrorCode, RpcError, WirePath,
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use super::baseline;
use super::process::Agent;
use super::{Failure, guard};
use crate::files;
use lace_agent::rpc::{AgentError, INVALID, REQUEST_CANCELLED};

const EVENTS: &str = "events.jsonl";
const INFO: &str = "info.json";
/// How much is read for an app at once. One event can be larger.
const PART: u64 = 256 << 10;
const PIECE: usize = 32 << 10;
/// An app that takes nothing for this long is asleep.
const STUCK: Duration = Duration::from_secs(5);
const MAX_TITLE: usize = 80;

/// A conversation with an agent. Every event is stored before the app sees it,
/// so that nothing is lost when Android closes the app.
pub struct Session {
    pub id: String,
    pub folder: PathBuf,
    pub command: Vec<String>,
    directory: PathBuf,
    /// Turns in progress of all sessions.
    running: Arc<watch::Sender<u32>>,
    /// Changes with every event.
    changed: watch::Sender<()>,
    /// Held while a turn runs, until its files are compared.
    turns: Arc<tokio::sync::Mutex<()>>,
    inner: Mutex<Inner>,
}

/// Keeps the host running.
struct Counted(Arc<watch::Sender<u32>>);

impl Counted {
    fn new(running: Arc<watch::Sender<u32>>) -> Self {
        running.send_modify(|running| *running += 1);
        Self(running)
    }
}

impl Drop for Counted {
    fn drop(&mut self) {
        self.0.send_modify(|running| *running -= 1);
    }
}

#[derive(Serialize, Deserialize)]
struct Info {
    folder: WirePath,
    command: Vec<String>,
    /// The agent's own id.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    session: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    title: Option<String>,
    created: i64,
    updated: i64,
}

struct Inner {
    info: Info,
    file: Arc<File>,
    /// Where each event begins.
    starts: Vec<u64>,
    end: u64,
    /// Why events cannot be stored anymore.
    broken: Option<RpcError>,
    state: AgentState,
    /// The agent and its id of this session, while it can be used.
    agent: Option<(Arc<Agent>, String)>,
    /// Raised to ignore a start that is still under way.
    start: u64,
    /// The event that began the current turn.
    turn: Option<u64>,
    /// Questions without an answer, by the number of their event.
    requests: BTreeMap<u64, Open>,
    /// The agent repeats what is stored here already.
    is_repeating: bool,
    has_only_modes: bool,
    is_deleted: bool,
    /// Gives up a turn that the agent does not know of yet.
    unsent: Option<CancellationToken>,
}

struct Open {
    id: Value,
    method: String,
    params: Value,
}

impl Session {
    pub fn create(
        root: &Path,
        folder: PathBuf,
        command: Vec<String>,
        running: Arc<watch::Sender<u32>>,
    ) -> io::Result<Self> {
        let id = files::random_name();
        let directory = root.join(&id);
        DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(&directory)?;
        let file = open(&directory)?;
        let info = Info {
            folder: folder.clone().into(),
            command: command.clone(),
            session: None,
            title: None,
            created: now(),
            updated: now(),
        };
        save(&directory, &info)?;
        Ok(Self {
            id,
            folder,
            command,
            directory,
            running,
            changed: watch::Sender::new(()),
            turns: Arc::default(),
            inner: Mutex::new(Inner::new(info, file, Vec::new(), 0)),
        })
    }

    /// Reads a session that an earlier host has left.
    pub fn load(root: &Path, id: &str, running: Arc<watch::Sender<u32>>) -> io::Result<Self> {
        let directory = root.join(id);
        let info: Info = read_info(&directory)?;
        let file = open(&directory)?;
        let stored = std::fs::read(directory.join(EVENTS))?;
        let mut starts = Vec::new();
        let mut end = 0;
        let mut is_in_turn = false;
        let mut open_requests = Vec::new();
        for line in stored.split_inclusive(|byte| *byte == b'\n') {
            // The host can be killed in the middle of a line.
            let Ok(event) = serde_json::from_slice::<Value>(line) else {
                break;
            };
            if line.last() != Some(&b'\n') {
                break;
            }
            starts.push(end as u64);
            end += line.len();
            match event["kind"].as_str() {
                Some("prompt") => is_in_turn = true,
                Some("turn_end") => is_in_turn = false,
                Some("request") => open_requests.push(event["n"].clone()),
                Some("answered") => open_requests.retain(|open| *open != event["request"]),
                _ => {}
            }
        }
        file.set_len(end as u64)?;
        let session = Self {
            id: id.into(),
            folder: info.folder.as_path().into(),
            command: info.command.clone(),
            directory,
            running,
            changed: watch::Sender::new(()),
            turns: Arc::default(),
            inner: Mutex::new(Inner::new(info, file, starts, end as u64)),
        };
        {
            let mut inner = session.lock();
            for request in open_requests {
                let answered = json!({"request": request, "withdrawn": true});
                let _ = session.append(&mut inner, "answered", answered);
            }
            if is_in_turn {
                let error = json!({"code": "interrupted", "message": ""});
                let _ = session.append(&mut inner, "turn_end", json!({"error": error}));
            }
        }
        Ok(session)
    }

    pub fn describe(&self) -> AgentEntry {
        let inner = self.lock();
        // The app answers requests to the browser without the user.
        let questions = inner.requests.values().filter(|it| it.method != BROWSER);
        AgentEntry {
            state: inner.state,
            running: inner.turn.is_some(),
            waiting: questions.count() as u32,
            ..entry(&self.id, &inner.info)
        }
    }

    /// Reads only what the list needs.
    pub fn describe_stored(root: &Path, id: &str) -> io::Result<AgentEntry> {
        Ok(entry(id, &read_info(&root.join(id))?))
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        guard(&self.inner)
    }

    fn append(&self, inner: &mut Inner, kind: &str, fields: Value) -> Result<u64, RpcError> {
        if let Some(error) = &inner.broken {
            return Err(error.clone());
        }
        let number = inner.starts.len() as u64 + 1;
        let mut event = json!({"n": number, "at": now(), "kind": kind});
        if let (Some(event), Value::Object(fields)) = (event.as_object_mut(), fields) {
            event.extend(fields);
        }
        let mut line = event.to_string().into_bytes();
        line.push(b'\n');
        let written = inner.file.write_all_at(&line, inner.end);
        if let Err(error) = written {
            let _ = inner.file.set_len(inner.end);
            inner.broken = Some(error.into());
            // Without a record the user could not see what the agent does.
            inner.stop_turn();
            self.changed.send_replace(());
            return Err(inner.broken.clone().unwrap_or_else(not_running));
        }
        inner.starts.push(inner.end);
        inner.end += line.len() as u64;
        self.changed.send_replace(());
        Ok(number)
    }

    fn set_state(&self, inner: &mut Inner, state: AgentState, mut fields: Value) {
        inner.state = state;
        fields["state"] = json!(state);
        let _ = self.append(inner, "state", fields);
    }

    /// Begins a start of the agent. The number tells it apart from others.
    pub fn starting(&self) -> Result<u64, RpcError> {
        let mut inner = self.lock();
        if matches!(inner.state, AgentState::Starting | AgentState::Ready) {
            return Err(RpcError::new(ErrorCode::Conflict, "the agent runs already"));
        }
        inner.broken = None;
        inner.start += 1;
        inner.state = AgentState::Starting;
        self.append(&mut inner, "state", json!({"state": AgentState::Starting}))?;
        Ok(inner.start)
    }

    /// Opens or continues the agent's own session. `then` hears a failure or
    /// that it can be used now.
    pub fn connect(
        self: &Arc<Self>,
        start: u64,
        agent: &Arc<Agent>,
        about: Arc<Value>,
        then: impl FnOnce(Result<(), AgentError>) + Send + 'static,
    ) -> Result<(), Failure> {
        let mut inner = self.lock();
        if inner.start != start {
            return Err(Failure::new("stopped", ""));
        }
        let mut params = json!({"cwd": self.folder, "mcpServers": []});
        let capabilities = &about["agentCapabilities"];
        let known = inner.info.session.clone();
        let method = match &known {
            None => "session/new",
            Some(_) if capabilities["sessionCapabilities"]["resume"].is_object() => {
                "session/resume"
            }
            Some(_) if capabilities["loadSession"] == true => "session/load",
            Some(_) => return Err(Failure::new("cannot_resume", "")),
        };
        if let Some(known) = &known {
            params["sessionId"] = json!(known);
            inner.is_repeating = method == "session/load";
            agent.add(known, self.clone());
        }
        let session = self.clone();
        let user = agent.clone();
        agent.peer.send(method, params, move |answer| {
            then(match answer {
                Ok(answer) => session.on_connected(start, &user, known, &about, answer),
                Err(error) => Err(error),
            });
        });
        Ok(())
    }

    fn on_connected(
        self: &Arc<Self>,
        start: u64,
        agent: &Arc<Agent>,
        known: Option<String>,
        about: &Value,
        mut answer: Value,
    ) -> Result<(), AgentError> {
        let id = known.or_else(|| answer["sessionId"].as_str().map(str::to_owned));
        let id = id.ok_or_else(|| AgentError {
            code: INVALID,
            message: "the agent gave its session no id".into(),
        })?;
        let mut inner = self.lock();
        inner.is_repeating = false;
        if inner.start != start {
            agent.remove(&id);
            close(agent, &id, about);
            return Ok(());
        }
        agent.add(&id, self.clone());
        inner.info.session = Some(id.clone());
        let _ = save(&self.directory, &inner.info);
        inner.agent = Some((agent.clone(), id));
        let about = json!({
            "info": about["agentInfo"],
            "capabilities": about["agentCapabilities"],
        });
        let _ = self.append(&mut inner, "agent", about);
        let options = answer["configOptions"].take();
        let modes = answer["modes"].take();
        inner.has_only_modes = !options.is_array() && modes.is_object();
        let options = json!({"config_options": options, "modes": modes});
        let _ = self.append(&mut inner, "options", options);
        self.set_state(&mut inner, AgentState::Ready, json!({}));
        Ok(())
    }

    /// Waits until this start is not wanted anymore.
    pub async fn abandoned(&self, start: u64) {
        let mut changed = self.changed.subscribe();
        // Not `wait_for`: it holds the channel while it looks, and `append`
        // needs the channel while it holds the lock.
        while self.lock().start == start {
            if changed.changed().await.is_err() {
                return;
            }
        }
    }

    pub fn needs_agent(&self) -> bool {
        let state = self.lock().state;
        matches!(state, AgentState::Starting | AgentState::Ready)
    }

    /// Whether this start was still wanted.
    pub fn on_failed(&self, start: u64, failure: Failure) -> bool {
        let mut inner = self.lock();
        if inner.start != start {
            return false;
        }
        inner.is_repeating = false;
        let mut fields = json!({"code": failure.code, "message": failure.message});
        if let Some(methods) = failure.methods {
            fields["auth_methods"] = methods;
        }
        self.set_state(&mut inner, AgentState::Failed, fields);
        true
    }

    pub fn known(&self) -> Option<String> {
        self.lock().info.session.clone()
    }

    pub fn on_update(&self, mut params: Value) {
        let mut inner = self.lock();
        let update = params["update"].take();
        let kind = update["sessionUpdate"].as_str().unwrap_or_default();
        if kind == "session_info_update" {
            if let Some(title) = update["title"].as_str() {
                inner.info.title = Some(shorten(title)).filter(|title| !title.is_empty());
                let _ = save(&self.directory, &inner.info);
            }
        } else if inner.is_repeating
            && !matches!(
                kind,
                "available_commands_update"
                    | "config_option_update"
                    | "current_mode_update"
                    | "usage_update"
            )
        {
            return;
        }
        let _ = self.append(&mut inner, "update", json!({"update": update}));
    }

    pub fn on_request(&self, agent: &Agent, id: Value, method: &str, params: Value) {
        let mut inner = self.lock();
        let fields = json!({"method": method, "params": params});
        match self.append(&mut inner, "request", fields) {
            Ok(number) => {
                let method = method.into();
                inner.requests.insert(number, Open { id, method, params });
            }
            Err(_) => agent.peer.answer(&id, &refusal(method).unwrap_or_default()),
        }
    }

    /// The agent does not need the answer anymore.
    pub fn on_withdrawn(&self, id: &Value) {
        let mut inner = self.lock();
        let number = inner
            .requests
            .iter()
            .find(|(_, open)| open.id == *id)
            .map(|(number, _)| *number);
        let Some(open) = number.and_then(|number| inner.requests.remove(&number)) else {
            return;
        };
        if let Some((agent, _)) = &inner.agent {
            agent.peer.refuse(&open.id, REQUEST_CANCELLED, "cancelled");
        }
        let _ = self.append(
            &mut inner,
            "answered",
            json!({"request": number, "withdrawn": true}),
        );
    }

    /// The app shows the terminal, or takes it away.
    pub fn on_terminal(&self, id: &str, is_closed: bool) {
        let mut fields = json!({"terminal": id});
        if is_closed {
            fields["closed"] = true.into();
        }
        let _ = self.append(&mut self.lock(), "terminal", fields);
    }

    pub fn on_fault(&self, text: &str) {
        let _ = self.append(&mut self.lock(), "fault", json!({"message": text}));
    }

    pub fn on_agent_ended(&self, agent: &Arc<Agent>, reason: &str) {
        let mut inner = self.lock();
        if inner
            .agent
            .as_ref()
            .is_some_and(|(current, _)| Arc::ptr_eq(current, agent))
        {
            self.halt(&mut inner, "ended", reason);
        }
    }

    pub fn prompt(self: &Arc<Self>, prompt: &[Value]) -> Result<(), RpcError> {
        if prompt.is_empty() {
            return Err(RpcError::new(ErrorCode::Internal, "empty prompt"));
        }
        let mut inner = self.lock();
        let (agent, id) = inner.agent.clone().ok_or_else(not_running)?;
        if inner.turn.is_some() {
            return Err(RpcError::new(ErrorCode::Conflict, "a turn is in progress"));
        }
        let turn = self.append(&mut inner, "prompt", json!({"prompt": prompt}))?;
        if inner.info.title.is_none() {
            let text = prompt.iter().find_map(|block| block["text"].as_str());
            inner.info.title = text.map(shorten).filter(|title| !title.is_empty());
        }
        inner.info.updated = now();
        let _ = save(&self.directory, &inner.info);
        inner.turn = Some(turn);
        let unsent = CancellationToken::new();
        inner.unsent = Some(unsent.clone());
        let counted = Counted::new(self.running.clone());
        // The number lets an agent take the message back later.
        let params = json!({
            "sessionId": id,
            "prompt": prompt,
            "_meta": {"lace": {"turn": turn}},
        });
        tokio::spawn(self.clone().run_turn(turn, agent, params, unsent, counted));
        Ok(())
    }

    /// Notes what the files are, lets the agent work, and compares the files.
    async fn run_turn(
        self: Arc<Self>,
        turn: u64,
        agent: Arc<Agent>,
        params: Value,
        unsent: CancellationToken,
        _counted: Counted,
    ) {
        // Waits until the files of the turn before are compared.
        let _turns = self.turns.clone().lock_owned().await;
        let session = self.clone();
        let taken = tokio::task::spawn_blocking(move || {
            baseline::take(&session.directory, turn, &session.folder, &unsent)
        })
        .await;
        {
            let mut inner = self.lock();
            if inner.turn != Some(turn) {
                baseline::forget(&self.directory, turn);
                return;
            }
            inner.unsent = None;
            if let Ok(Err(error)) = taken {
                self.note_problem(&mut inner, turn, &error);
            }
            let session = self.clone();
            agent.peer.send("session/prompt", params, move |answer| {
                let mut inner = session.lock();
                if inner.turn == Some(turn) {
                    session.end_turn(
                        &mut inner,
                        match answer {
                            Ok(answer) => json!({"stop_reason": answer["stopReason"]}),
                            Err(error) => json!({"error": {
                                "code": "agent_failed",
                                "message": error.message,
                            }}),
                        },
                    );
                }
            });
        }
        let mut changed = self.changed.subscribe();
        while self.is_in_turn(Some(turn)) {
            if changed.changed().await.is_err() {
                return;
            }
        }
        self.compare(turn, false).await;
    }

    async fn compare(self: &Arc<Self>, turn: u64, is_late: bool) {
        let session = self.clone();
        let compared = tokio::task::spawn_blocking(move || {
            baseline::finish(&session.directory, turn, &session.folder)
        })
        .await;
        let mut inner = self.lock();
        match compared {
            Ok(Ok(Some(mut changes))) => {
                changes["late"] = is_late.into();
                let _ = self.append(&mut inner, "changes", changes);
            }
            Ok(Err(error)) => {
                self.note_problem(&mut inner, turn, &error);
                drop(inner);
                baseline::forget(&self.directory, turn);
            }
            _ => {}
        }
    }

    /// The turn goes on, but its changes cannot be shown or reverted.
    fn note_problem(&self, inner: &mut Inner, turn: u64, error: &RpcError) {
        let fields = json!({"turn": turn, "error": error});
        let _ = self.append(inner, "baseline", fields);
    }

    /// Compares the files of turns that the end of a host cut off.
    pub fn finish_turns(self: &Arc<Self>) {
        let turns = baseline::unfinished(&self.directory);
        if turns.is_empty() {
            return;
        }
        let Ok(guard) = self.turns.clone().try_lock_owned() else {
            return;
        };
        let session = self.clone();
        tokio::spawn(async move {
            let _guard = guard;
            for turn in turns {
                session.compare(turn, true).await;
            }
        });
    }

    pub fn original(&self, turn: u64, path: &Path) -> Result<Vec<u8>, RpcError> {
        baseline::original(&self.directory, turn, path)
    }

    pub fn revert(
        &self,
        trash: &files::Trash,
        turn: u64,
        paths: &[WirePath],
        cancel: &CancellationToken,
    ) -> Result<AgentRevertResult, RpcError> {
        baseline::revert(&self.directory, turn, &self.folder, trash, paths, cancel)
    }

    fn end_turn(&self, inner: &mut Inner, fields: Value) {
        self.withdraw(inner);
        if let Some(unsent) = inner.unsent.take() {
            unsent.cancel();
        }
        if inner.turn.take().is_some() {
            let _ = self.append(inner, "turn_end", fields);
            inner.info.updated = now();
            let _ = save(&self.directory, &inner.info);
        }
    }

    /// Answers every open question with a refusal.
    fn withdraw(&self, inner: &mut Inner) {
        for (number, open) in std::mem::take(&mut inner.requests) {
            if let Some((agent, _)) = &inner.agent {
                let refusal = refusal(&open.method).unwrap_or_default();
                agent.peer.answer(&open.id, &refusal);
            }
            let answered = json!({"request": number, "withdrawn": true});
            let _ = self.append(inner, "answered", answered);
        }
    }

    /// Asks the agent to stop. Returns its turn, to see later whether it did.
    pub fn cancel(&self) -> Option<u64> {
        let mut inner = self.lock();
        let turn = inner.turn?;
        if inner.unsent.is_some() {
            self.end_turn(&mut inner, json!({"stop_reason": "cancelled"}));
            return Some(turn);
        }
        inner.stop_turn();
        self.withdraw(&mut inner);
        Some(turn)
    }

    pub fn is_in_turn(&self, turn: Option<u64>) -> bool {
        let current = self.lock().turn;
        current.is_some() && (turn.is_none() || current == turn)
    }

    pub fn answer(&self, request: u64, result: &Value) -> Result<(), RpcError> {
        let mut inner = self.lock();
        let (agent, _) = inner.agent.clone().ok_or_else(not_running)?;
        let missing = || RpcError::new(ErrorCode::NotFound, "answered already");
        let open = inner.requests.get(&request).ok_or_else(missing)?;
        if open.method == "session/request_permission" && !is_offered(&open.params, result) {
            return Err(RpcError::new(ErrorCode::Internal, "not an offered answer"));
        }
        let mut fields = json!({"request": request});
        // A page with its picture is large, and nobody reads it again.
        if open.method != BROWSER {
            fields["result"] = result.clone();
        }
        self.append(&mut inner, "answered", fields)?;
        if let Some(open) = inner.requests.remove(&request) {
            agent.peer.answer(&open.id, result);
        }
        Ok(())
    }

    pub async fn set_option(&self, option: &str, value: &Value) -> Result<(), RpcError> {
        let (agent, id, has_only_modes) = {
            let inner = self.lock();
            let (agent, id) = inner.agent.clone().ok_or_else(not_running)?;
            (agent, id, inner.has_only_modes)
        };
        if has_only_modes {
            let params = json!({"sessionId": id, "modeId": value});
            agent
                .peer
                .call("session/set_mode", params)
                .await
                .map_err(super::refused)?;
            let update = json!({"sessionUpdate": "current_mode_update", "currentModeId": value});
            self.on_update(json!({"update": update}));
            return Ok(());
        }
        let mut params = json!({"sessionId": id, "configId": option, "value": value});
        if value.is_boolean() {
            params["type"] = json!("boolean");
        }
        let mut answer = agent
            .peer
            .call("session/set_config_option", params)
            .await
            .map_err(super::refused)?;
        let options = json!({"config_options": answer["configOptions"].take()});
        self.append(&mut self.lock(), "options", options)?;
        Ok(())
    }

    /// Lets the agent forget a message and everything after it. Files stay as
    /// they are, and the events stay stored.
    pub async fn rewind(&self, turn: u64) -> Result<(), RpcError> {
        let (agent, id) = {
            let inner = self.lock();
            if inner.turn.is_some() {
                return Err(RpcError::new(ErrorCode::Conflict, "a turn is in progress"));
            }
            inner.agent.clone().ok_or_else(not_running)?
        };
        let params = json!({"sessionId": id, "turn": turn});
        agent
            .peer
            .call("_lace/rewind", params)
            .await
            .map_err(super::refused)?;
        self.append(&mut self.lock(), "rewound", json!({"turn": turn}))?;
        Ok(())
    }

    /// Takes the session away from its agent. Returns the agent, and whether
    /// it was at work.
    pub async fn stop(&self, code: &str) -> Option<(Arc<Agent>, bool)> {
        let (agent, id, was_running) = {
            let mut inner = self.lock();
            if inner.state == AgentState::Starting {
                inner.start += 1;
                self.set_state(&mut inner, AgentState::Stopped, json!({"code": code}));
                return None;
            }
            let (agent, id) = inner.agent.clone()?;
            let was_running = inner.turn.is_some();
            inner.stop_turn();
            self.halt(&mut inner, code, "");
            (agent, id, was_running)
        };
        agent.remove(&id);
        if let Ok(about) = agent.about().await {
            close(&agent, &id, &about);
        }
        Some((agent, was_running))
    }

    /// Records that the agent works for this session no longer.
    fn halt(&self, inner: &mut Inner, code: &str, message: &str) {
        let error = json!({"code": code, "message": message});
        self.end_turn(inner, json!({"error": error}));
        inner.agent = None;
        self.set_state(inner, AgentState::Stopped, error);
    }

    pub fn delete(&self) -> io::Result<()> {
        let mut inner = self.lock();
        inner.is_deleted = true;
        self.changed.send_replace(());
        std::fs::remove_dir_all(&self.directory)
    }

    pub async fn attach(
        &self,
        mut after: u64,
        cancel: &CancellationToken,
        output: &Sender,
    ) -> Result<AgentAttachResult, RpcError> {
        let mut changed = self.changed.subscribe();
        loop {
            changed.mark_unchanged();
            match self.read(after)? {
                Read::Events(events, last) => {
                    for piece in events.chunks(PIECE) {
                        match tokio::time::timeout(STUCK, output.send(piece)).await {
                            Ok(sent) => sent?,
                            Err(_) => return Ok(AgentAttachResult::Behind),
                        }
                    }
                    after = last;
                }
                Read::Closed => return Ok(AgentAttachResult::Closed),
                Read::Nothing => tokio::select! {
                    () = cancel.cancelled() => return Err(files::cancelled()),
                    _ = changed.changed() => {}
                },
            }
        }
    }

    fn read(&self, after: u64) -> Result<Read, RpcError> {
        let (file, start, end, last) = {
            let inner = self.lock();
            if inner.is_deleted {
                return Ok(Read::Closed);
            }
            let after = usize::try_from(after).unwrap_or(usize::MAX);
            let Some(&start) = inner.starts.get(after) else {
                return match &inner.broken {
                    Some(error) => Err(error.clone()),
                    None => Ok(Read::Nothing),
                };
            };
            let ends = inner.starts[after + 1..].iter().chain([&inner.end]);
            let count = ends
                .clone()
                .take_while(|end| **end - start <= PART)
                .count()
                .max(1);
            let end = *ends.clone().nth(count - 1).unwrap_or(&inner.end);
            (inner.file.clone(), start, end, (after + count) as u64)
        };
        let mut events = vec![0; (end - start) as usize];
        tokio::task::block_in_place(|| file.read_exact_at(&mut events, start))?;
        Ok(Read::Events(events, last))
    }
}

enum Read {
    Events(Vec<u8>, u64),
    Nothing,
    Closed,
}

impl Inner {
    fn new(info: Info, file: File, starts: Vec<u64>, end: u64) -> Self {
        Self {
            info,
            file: Arc::new(file),
            starts,
            end,
            broken: None,
            state: AgentState::Stopped,
            agent: None,
            start: 0,
            turn: None,
            requests: BTreeMap::new(),
            is_repeating: false,
            has_only_modes: false,
            is_deleted: false,
            unsent: None,
        }
    }

    fn stop_turn(&self) {
        if let (Some(_), Some((agent, id))) = (self.turn, &self.agent) {
            agent
                .peer
                .notify("session/cancel", json!({"sessionId": id}));
        }
    }
}

/// Does something in the website that the app shows.
const BROWSER: &str = "_lace/browser";

/// The answer that grants nothing. `None` for requests that Lace does not know.
pub fn refusal(method: &str) -> Option<Value> {
    match method {
        "session/request_permission" => Some(json!({"outcome": {"outcome": "cancelled"}})),
        "elicitation/create" => Some(json!({"action": "cancel"})),
        BROWSER => Some(json!({"error": "The app does not show the page anymore."})),
        _ => None,
    }
}

fn is_offered(params: &Value, result: &Value) -> bool {
    let outcome = &result["outcome"];
    match outcome["outcome"].as_str() {
        Some("cancelled") => true,
        Some("selected") => params["options"].as_array().is_some_and(|options| {
            let is_chosen = |option: &Value| option["optionId"] == outcome["optionId"];
            options.iter().any(is_chosen)
        }),
        _ => false,
    }
}

fn close(agent: &Agent, id: &str, about: &Value) {
    if about["agentCapabilities"]["sessionCapabilities"]["close"].is_object() {
        let params = json!({"sessionId": id});
        agent.peer.send("session/close", params, |_| {});
    }
}

fn not_running() -> RpcError {
    RpcError::new(ErrorCode::Conflict, "the agent is not running")
}

fn entry(id: &str, info: &Info) -> AgentEntry {
    AgentEntry {
        id: id.into(),
        folder: info.folder.clone(),
        command: info.command.clone(),
        title: info.title.clone(),
        state: AgentState::Stopped,
        running: false,
        waiting: 0,
        created: info.created,
        updated: info.updated,
    }
}

fn read_info(directory: &Path) -> io::Result<Info> {
    let info = std::fs::read(directory.join(INFO))?;
    serde_json::from_slice(&info).map_err(io::Error::from)
}

fn save(directory: &Path, info: &Info) -> io::Result<()> {
    let new = directory.join("info.new");
    let mut file = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .mode(0o600)
        .open(&new)?;
    file.write_all(&serde_json::to_vec(info)?)?;
    std::fs::rename(new, directory.join(INFO))
}

fn open(directory: &Path) -> io::Result<File> {
    OpenOptions::new()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .mode(0o600)
        .open(directory.join(EVENTS))
}

fn shorten(text: &str) -> String {
    let line = text.trim().lines().next().unwrap_or_default();
    if line.chars().count() <= MAX_TITLE {
        return line.into();
    }
    let start: String = line.chars().take(MAX_TITLE - 1).collect();
    format!("{}…", start.trim_end())
}

fn now() -> i64 {
    let since = SystemTime::now().duration_since(SystemTime::UNIX_EPOCH);
    since.map_or(0, |since| since.as_millis() as i64)
}
