//! GitHub Copilot, through the engine that GitHub offers to other applications.
//!
//! The engine is an agent of its own. All of its tools, files, and instructions are switched off,
//! so that it only carries the conversation: tools, permissions, and the system text are Lace's.

mod engine;
mod install;
mod proxy;
#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::hash::{BuildHasher, RandomState};
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::sync::{Mutex as AsyncMutex, mpsc};
use tokio::time::{Instant, sleep, timeout};

use crate::chat::{Ask, Delta, Image, Message, Model, Part, Reply, Tool, ToolCall, Usage};
use crate::http::{ApiError, Reason};
use engine::Engine;
pub use install::{Install, Trouble};

/// The engine needs about 50 MB of memory while nobody uses it.
const REST: Duration = Duration::from_secs(600);
/// The engine tries again by itself for a while before it says anything.
const SILENCE: Duration = Duration::from_secs(300);
const MAX_TALKS: usize = 4;

type Start =
    Box<dyn Fn() -> Pin<Box<dyn Future<Output = Result<Engine, ApiError>> + Send>> + Send + Sync>;

/// Starts the engine when it is needed.
#[derive(Clone, Default)]
pub struct Copilot(Arc<Shared>);

#[derive(Default)]
struct Shared {
    start: Option<Start>,
    running: AsyncMutex<Option<Arc<Running>>>,
}

struct Running {
    token: String,
    engine: Arc<Engine>,
    /// Conversations that can go on without sending everything again.
    talks: Mutex<Vec<Talk>>,
    used: Mutex<Instant>,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Copilot {
    /// `files` is where the engine is installed, `own` where it may write.
    pub fn new(files: PathBuf, own: PathBuf, version: &str) -> Self {
        let version = version.to_owned();
        Self::starting(Box::new(move || {
            let (files, own, version) = (files.clone(), own.clone(), version.clone());
            Box::pin(async move {
                if !files.join(engine::PROGRAM).is_file() {
                    return Err(ApiError::new("Copilot's engine is not installed."));
                }
                Engine::start(&files, &own, &version).await
            })
        }))
    }

    fn starting(start: Start) -> Self {
        Self(Arc::new(Shared {
            start: Some(start),
            running: AsyncMutex::default(),
        }))
    }

    /// Ends the engine. The next request starts it again.
    pub async fn stop(&self) {
        *self.0.running.lock().await = None;
    }

    async fn running(&self, token: &str) -> Result<Arc<Running>, ApiError> {
        let mut slot = self.0.running.lock().await;
        if let Some(running) = &*slot
            && running.token == token
            && running.engine.is_alive()
        {
            *lock(&running.used) = Instant::now();
            return Ok(running.clone());
        }
        *slot = None;
        let start = self.0.start.as_ref();
        let start = start.ok_or_else(|| ApiError::new("Copilot is not available here."))?;
        let running = Arc::new(Running {
            token: token.into(),
            engine: Arc::new(start().await?),
            talks: Mutex::default(),
            used: Mutex::new(Instant::now()),
        });
        *slot = Some(running.clone());
        self.watch(&running);
        Ok(running)
    }

    /// Ends the engine after a time without use.
    fn watch(&self, running: &Arc<Running>) {
        let shared = Arc::downgrade(&self.0);
        let running = Arc::downgrade(running);
        tokio::spawn(async move {
            loop {
                sleep(REST / 10).await;
                let Some(shared) = shared.upgrade() else {
                    return;
                };
                let mut slot = shared.running.lock().await;
                let Some(running) = running.upgrade() else {
                    return;
                };
                // Besides this one, only the slot has it: no request is open.
                let is_idle = Arc::strong_count(&running) == 2;
                if is_idle && lock(&running.used).elapsed() >= REST {
                    *slot = None;
                    return;
                }
            }
        });
    }

    pub async fn models(&self, token: &str) -> Result<Vec<Model>, ApiError> {
        let running = self.running(token).await?;
        let params = json!({"gitHubToken": token});
        let answer = running.engine.call("models.list", params).await?;
        Ok(models(&answer))
    }

    /// Asks once. Dropping the future ends the request.
    pub async fn ask(
        &self,
        token: &str,
        author: String,
        ask: &Ask<'_>,
        show: &mut (dyn FnMut(Delta) + Send),
    ) -> Result<Reply, ApiError> {
        let running = self.running(token).await?;
        let known = {
            let mut talks = lock(&running.talks);
            let place = talks.iter().position(|talk| talk.can_take(ask));
            place.map(|place| talks.remove(place))
        };
        let continued = match (known, ask.history.last()) {
            (Some(mut talk), Some(message)) => talk.send(message).await.ok().map(|()| talk),
            _ => None,
        };
        let mut talk = match continued {
            Some(talk) => talk,
            None => Talk::open(&running, ask).await?,
        };
        let reply = Reply {
            author,
            ..talk.answer(show).await?
        };
        talk.seen = ask.history.to_vec();
        talk.seen.push(Message::Agent(reply.clone()));
        let mut talks = lock(&running.talks);
        if talks.len() == MAX_TALKS {
            talks.remove(0);
        }
        talks.push(talk);
        *lock(&running.used) = Instant::now();
        Ok(reply)
    }
}

/// A conversation that the engine has in memory. It ends there when this is dropped.
struct Talk {
    engine: Arc<Engine>,
    id: String,
    events: mpsc::UnboundedReceiver<Value>,
    model: String,
    system: String,
    tools: Vec<Tool>,
    effort: Option<String>,
    seen: Vec<Message>,
    /// Calls of tools that the engine waits for, and the names of its requests.
    waiting: HashMap<String, String>,
}

impl Drop for Talk {
    fn drop(&mut self) {
        self.engine.end(&self.id);
    }
}

impl Talk {
    /// Begins with everything that was said so far.
    async fn open(running: &Running, ask: &Ask<'_>) -> Result<Self, ApiError> {
        let engine = running.engine.clone();
        let id = new_id();
        let mut talk = Self {
            events: engine.listen(&id),
            engine,
            id,
            model: ask.model.id.clone(),
            system: ask.system.into(),
            tools: ask.tools.to_vec(),
            effort: ask.effort.map(Into::into),
            seen: Vec::new(),
            waiting: HashMap::new(),
        };
        let engine = talk.engine.clone();
        engine
            .call("session.create", talk.options(&running.token))
            .await?;
        engine
            .call("session.options.update", talk.more_options())
            .await?;
        let (old, last) = match ask.history.split_last() {
            Some((last @ Message::User(_), old)) => (old, last),
            _ => (
                ask.history,
                &Message::User(vec![Part::Text("Continue.".into())]),
            ),
        };
        if !old.is_empty() {
            let params = json!({"sessionId": talk.id, "events": events(old)});
            engine
                .call("session.history.importConversation", params)
                .await?;
            // The engine reports the old messages as if they were new.
            while talk.events.try_recv().is_ok() {}
        }
        talk.send(last).await?;
        Ok(talk)
    }

    fn options(&self, token: &str) -> Value {
        let tools: Vec<_> = self
            .tools
            .iter()
            .map(|tool| {
                json!({
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": tool.input,
                })
            })
            .collect();
        let mut options = json!({
            "sessionId": self.id,
            "gitHubToken": token,
            "model": self.model,
            "clientName": "lace-code",
            "streaming": true,
            "envValueMode": "direct",
            "tools": tools,
            "availableTools": ["custom:*"],
            "systemMessage": {"mode": "replace", "content": self.system},
            "requestPermission": true,
            "requestElicitation": false,
            "requestExitPlanMode": false,
            "requestAutoModeSwitch": false,
            "enableSessionTelemetry": false,
            "skipEmbeddingRetrieval": true,
            "embeddingCacheStorage": "in-memory",
            "mcpOAuthTokenStorage": "in-memory",
            "memory": {"enabled": false},
            "enableOnDemandInstructionDiscovery": false,
            "enableFileHooks": false,
            "enableHostGitOperations": false,
            "enableSessionStore": false,
            "enableSkills": false,
            "customAgentsLocalOnly": true,
            "isExperimentalMode": false,
            "includeSubAgentStreamingEvents": false,
            "disabledMcpServers": ["github-mcp-server"],
            "infiniteSessions": {"enabled": false},
            "largeOutput": {"enabled": false},
            "toolSearch": {"enabled": false},
        });
        if let Some(effort) = &self.effort {
            options["reasoningEffort"] = effort.as_str().into();
        }
        options
    }

    fn more_options(&self) -> Value {
        json!({
            "sessionId": self.id,
            "instructions": {"skipCustomInstructions": true},
            "agents": {"localDiscoveryOnly": true},
            "git": {"coauthorEnabled": false},
            "tools": {"manageScheduleEnabled": false},
            "plugins": {"installed": []},
            "skills": {"includedBuiltinSkills": []},
        })
    }

    /// Whether only the last message is new to the engine.
    fn can_take(&self, ask: &Ask) -> bool {
        let Some((last, old)) = ask.history.split_last() else {
            return false;
        };
        let fits = match last {
            Message::User(_) => self.waiting.is_empty(),
            Message::Results(results) => {
                results.len() == self.waiting.len()
                    && results.iter().all(|it| self.waiting.contains_key(&it.id))
            }
            Message::Agent(_) => false,
        };
        fits && self.model == ask.model.id
            && self.effort.as_deref() == ask.effort
            && self.system == ask.system
            && self.tools == ask.tools
            && self.seen == old
    }

    async fn send(&mut self, message: &Message) -> Result<(), ApiError> {
        match message {
            Message::User(parts) => {
                let (prompt, images) = content(parts);
                let mut params = json!({"sessionId": self.id, "prompt": prompt});
                if !images.is_empty() {
                    params["attachments"] = images.into();
                }
                self.engine.call("session.send", params).await?;
            }
            Message::Results(results) => {
                for result in results {
                    let request = self.waiting.remove(&result.id);
                    let kind = if result.failed { "failure" } else { "success" };
                    let mut given = json!({
                        "textResultForLlm": result.output,
                        "resultType": kind,
                    });
                    if let Some(Image { mime, data }) = &result.image {
                        given["binaryResultsForLlm"] =
                            json!([{"type": "image", "data": data, "mimeType": mime}]);
                    }
                    let params = json!({
                        "sessionId": self.id,
                        "requestId": request,
                        "result": given,
                    });
                    self.engine
                        .call("session.tools.handlePendingToolCall", params)
                        .await?;
                }
            }
            Message::Agent(_) => {}
        }
        Ok(())
    }

    /// Follows the engine until the model has finished or wants tools of Lace.
    async fn answer(&mut self, show: &mut (dyn FnMut(Delta) + Send)) -> Result<Reply, ApiError> {
        let mut reply = Reply::default();
        let mut has_shown = false;
        loop {
            let event = timeout(SILENCE, self.events.recv())
                .await
                .map_err(|_| ApiError::network("Copilot stopped answering."))?
                .ok_or_else(|| ApiError::network("Copilot's engine ended."))?;
            let data = &event["data"];
            let text = |name: &str| data[name].as_str().unwrap_or_default();
            match event["type"].as_str().unwrap_or_default() {
                "assistant.message_delta" => {
                    has_shown = true;
                    show(Delta::Text(text("deltaContent")));
                }
                "assistant.reasoning_delta" => show(Delta::Thought(text("deltaContent"))),
                "assistant.usage" => {
                    let count = |name: &str| data[name].as_u64().unwrap_or(0);
                    reply.usage = Usage {
                        input: count("inputTokens"),
                        output: reply.usage.output + count("outputTokens"),
                    };
                }
                "assistant.message" => {
                    let content = text("content");
                    if !has_shown && !content.is_empty() {
                        show(Delta::Text(content));
                    }
                    has_shown = false;
                    if !reply.text.is_empty() && !content.is_empty() {
                        reply.text += "\n\n";
                    }
                    reply.text += content;
                    let calls = data["toolRequests"].as_array().into_iter().flatten();
                    reply.calls.extend(calls.map(call_of));
                }
                // Lace asks the user itself, before a tool does anything.
                "permission.requested" => self.engine.tell(
                    "session.permissions.handlePendingPermissionRequest",
                    json!({
                        "sessionId": self.id,
                        "requestId": text("requestId"),
                        "result": {"kind": "approve-once"},
                    }),
                ),
                "external_tool.requested" => {
                    self.waiting
                        .insert(text("toolCallId").into(), text("requestId").into());
                }
                // The engine has answered the call itself, for example because there is no such
                // tool.
                "tool.execution_complete" => {
                    let id = text("toolCallId");
                    reply.calls.retain(|call| call.id != id);
                }
                "session.error" => return Err(problem(text("errorType"), text("message"))),
                "session.idle" => {
                    reply.calls.clear();
                    self.waiting.clear();
                    return Ok(reply);
                }
                _ => {}
            }
            let is_waiting = |call: &ToolCall| self.waiting.contains_key(&call.id);
            if !reply.calls.is_empty() && reply.calls.iter().all(is_waiting) {
                return Ok(reply);
            }
        }
    }
}

fn call_of(request: &Value) -> ToolCall {
    let text = |name: &str| request[name].as_str().unwrap_or_default();
    let input = match &request["arguments"] {
        Value::Null => String::new(),
        Value::String(input) => input.clone(),
        input => input.to_string(),
    };
    ToolCall::new(text("toolCallId"), text("name"), &input)
}

/// Text and pictures of a message, in the engine's form.
fn content(parts: &[Part]) -> (String, Vec<Value>) {
    let mut texts = Vec::new();
    let mut images = Vec::new();
    for part in parts {
        match part {
            Part::Text(text) => texts.push(text.as_str()),
            Part::Image { mime, data } => images.push(json!({
                "type": "blob",
                "data": data,
                "displayName": "image",
                "mimeType": mime,
            })),
            Part::Turn(_) => {}
        }
    }
    (texts.join("\n\n"), images)
}

/// A conversation as the engine would have written it down.
fn events(history: &[Message]) -> Vec<Value> {
    let mut events = Vec::new();
    let mut names = HashMap::new();
    for (number, message) in history.iter().enumerate() {
        match message {
            Message::User(parts) => {
                let (text, images) = content(parts);
                let mut data = json!({"content": text});
                if !images.is_empty() {
                    data["attachments"] = images.into();
                }
                events.push(json!({"type": "user.message", "data": data}));
            }
            Message::Agent(reply) => {
                let mut data = json!({
                    "content": reply.text,
                    "messageId": format!("message-{number}"),
                });
                if !reply.calls.is_empty() {
                    let calls = reply.calls.iter().map(|call| {
                        json!({
                            "name": call.name,
                            "toolCallId": call.id,
                            "arguments": call.input,
                        })
                    });
                    data["toolRequests"] = calls.collect();
                }
                events.push(json!({"type": "assistant.message", "data": data}));
                names.extend(reply.calls.iter().map(|call| (&call.id, call)));
            }
            Message::Results(results) => {
                for result in results {
                    let Some(call) = names.get(&result.id) else {
                        continue;
                    };
                    let begin = json!({
                        "toolCallId": call.id,
                        "toolName": call.name,
                        "arguments": call.input,
                    });
                    events.push(json!({"type": "tool.execution_start", "data": begin}));
                    let mut end = json!({"toolCallId": call.id, "success": !result.failed});
                    if result.failed {
                        end["error"] = json!({"message": result.output});
                    } else {
                        end["result"] = json!({"content": result.output});
                    }
                    events.push(json!({"type": "tool.execution_complete", "data": end}));
                }
            }
        }
    }
    events
}

/// The engine has already tried again where that helps.
fn problem(kind: &str, message: &str) -> ApiError {
    let read = ApiError::read(&json!({"message": message}));
    let is_refused = kind == "authentication"
        || message.contains("Not authenticated")
        || message.contains("401 Unauthorized");
    ApiError {
        reason: if is_refused { Reason::Key } else { read.reason },
        can_retry: false,
        ..read
    }
}

fn models(answer: &Value) -> Vec<Model> {
    let list = answer["models"].as_array().into_iter().flatten();
    list.filter(|model| model["policy"]["state"] != "disabled")
        .filter_map(|model| {
            let id = model["id"].as_str()?;
            let limits = &model["capabilities"]["limits"];
            let efforts = model["supportedReasoningEfforts"].as_array();
            let efforts = efforts.into_iter().flatten().filter_map(Value::as_str);
            Some(Model {
                id: id.into(),
                name: model["name"].as_str().unwrap_or(id).into(),
                context: limits["max_prompt_tokens"]
                    .as_u64()
                    .or_else(|| limits["max_context_window_tokens"].as_u64())
                    .filter(|limit| *limit > 0),
                max_output: limits["max_output_tokens"].as_u64(),
                efforts: efforts.map(Into::into).collect(),
                images: model["capabilities"]["supports"]["vision"].as_bool(),
                adaptive: false,
            })
        })
        .collect()
}

/// A random UUID.
fn new_id() -> String {
    let random = || RandomState::new().hash_one(std::process::id());
    let (a, b) = (random(), random());
    format!(
        "{:08x}-{:04x}-4{:03x}-{:04x}-{:012x}",
        a >> 32,
        (a >> 16) & 0xffff,
        a & 0xfff,
        0x8000 | (b >> 48) & 0x3fff,
        b & 0xffff_ffff_ffff,
    )
}
