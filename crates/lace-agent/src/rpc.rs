use std::collections::HashMap;
use std::io;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, PoisonError};

use serde_json::{Value, json};
use tokio::io::{
    AsyncBufRead, AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader,
};
use tokio::sync::{mpsc, oneshot};

/// An agent that sends more in one line is broken.
const MAX_LINE: usize = 32 << 20;

pub const METHOD_NOT_FOUND: i64 = -32601;
pub const INVALID: i64 = -32603;
pub const REQUEST_CANCELLED: i64 = -32800;
/// Not from the agent: it ended before it answered.
pub const GONE: i64 = 0;

#[derive(Clone, PartialEq, Debug)]
pub struct AgentError {
    pub code: i64,
    pub message: String,
}

#[derive(PartialEq, Debug)]
pub enum Incoming {
    Request {
        id: Value,
        method: String,
        params: Value,
    },
    Notification {
        method: String,
        params: Value,
    },
    /// A line that is no message of the protocol.
    Noise(String),
}

type Then = Box<dyn FnOnce(Result<Value, AgentError>) + Send>;

/// How one message is told from the next.
#[derive(Clone, Copy)]
enum Framing {
    Lines,
    /// Each message follows its length, as in the Language Server Protocol.
    Lengths,
}

/// The other end of an agent's input and output: JSON-RPC, usually one message
/// per line. Messages are passed on as they are, because the protocol grows faster
/// than Lace does.
#[derive(Clone)]
pub struct Peer(Arc<Shared>);

struct Shared {
    framing: Framing,
    queue: mpsc::UnboundedSender<Vec<u8>>,
    /// `None` once the agent has ended.
    pending: Mutex<Option<HashMap<i64, Then>>>,
    next: AtomicI64,
}

impl Peer {
    pub fn new(stdin: impl AsyncWrite + Send + Unpin + 'static) -> Self {
        Self::with(stdin, Framing::Lines)
    }

    pub fn with_lengths(stdin: impl AsyncWrite + Send + Unpin + 'static) -> Self {
        Self::with(stdin, Framing::Lengths)
    }

    fn with(mut stdin: impl AsyncWrite + Send + Unpin + 'static, framing: Framing) -> Self {
        let (queue, mut lines) = mpsc::unbounded_channel::<Vec<u8>>();
        tokio::spawn(async move {
            while let Some(line) = lines.recv().await {
                if stdin.write_all(&line).await.is_err() || stdin.flush().await.is_err() {
                    break;
                }
            }
        });
        Self(Arc::new(Shared {
            framing,
            queue,
            pending: Mutex::new(Some(HashMap::new())),
            next: AtomicI64::new(1),
        }))
    }

    /// Sends a request. `then` runs in the order of the agent's messages, so
    /// everything that came before the answer was handled when it is called.
    /// It must not wait.
    pub fn send(
        &self,
        method: &str,
        params: Value,
        then: impl FnOnce(Result<Value, AgentError>) + Send + 'static,
    ) {
        let id = self.0.next.fetch_add(1, Ordering::Relaxed);
        {
            let mut pending = self
                .0
                .pending
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            let Some(pending) = pending.as_mut() else {
                // The caller may hold a lock that `then` needs.
                tokio::spawn(async move { then(Err(gone("the agent has ended"))) });
                return;
            };
            pending.insert(id, Box::new(then));
        }
        self.write(&json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}));
    }

    pub async fn call(&self, method: &str, params: Value) -> Result<Value, AgentError> {
        let (sender, answer) = oneshot::channel();
        self.send(method, params, |result| {
            let _ = sender.send(result);
        });
        answer
            .await
            .unwrap_or_else(|_| Err(gone("the agent has ended")))
    }

    pub fn notify(&self, method: &str, params: Value) {
        self.write(&json!({"jsonrpc": "2.0", "method": method, "params": params}));
    }

    pub fn answer(&self, id: &Value, result: &Value) {
        self.write(&json!({"jsonrpc": "2.0", "id": id, "result": result}));
    }

    pub fn refuse(&self, id: &Value, code: i64, message: &str) {
        let error = json!({"code": code, "message": message});
        self.write(&json!({"jsonrpc": "2.0", "id": id, "error": error}));
    }

    fn write(&self, message: &Value) {
        let text = message.to_string();
        let message = match self.0.framing {
            Framing::Lines => text + "\n",
            Framing::Lengths => format!("Content-Length: {}\r\n\r\n{text}", text.len()),
        };
        let _ = self.0.queue.send(message.into_bytes());
    }

    /// Handles the agent's messages one after the other until its output ends.
    pub async fn read(&self, stdout: impl AsyncRead + Unpin, receive: impl Fn(Incoming)) {
        let mut stdout = BufReader::new(stdout);
        let mut line = Vec::new();
        loop {
            line.clear();
            let next = match self.0.framing {
                Framing::Lines => next_line(&mut stdout, &mut line).await,
                Framing::Lengths => next_block(&mut stdout, &mut line).await,
            };
            match next {
                Ok(true) => {}
                Ok(false) => return,
                Err(error) => {
                    receive(Incoming::Noise(error.to_string()));
                    return;
                }
            }
            if line.iter().all(u8::is_ascii_whitespace) {
                continue;
            }
            match parse(&line) {
                Line::Incoming(incoming) => receive(incoming),
                Line::Answer(id, result) => {
                    let then = {
                        let mut pending = self
                            .0
                            .pending
                            .lock()
                            .unwrap_or_else(PoisonError::into_inner);
                        pending.as_mut().and_then(|pending| pending.remove(&id))
                    };
                    if let Some(then) = then {
                        then(result);
                    }
                }
            }
        }
    }

    /// Lets every open request fail.
    pub fn close(&self, reason: &str) {
        let pending = self
            .0
            .pending
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take();
        for (_, then) in pending.into_iter().flatten() {
            then(Err(gone(reason)));
        }
    }
}

fn gone(reason: &str) -> AgentError {
    AgentError {
        code: GONE,
        message: reason.into(),
    }
}

async fn next_line(from: &mut (impl AsyncBufRead + Unpin), line: &mut Vec<u8>) -> io::Result<bool> {
    loop {
        let part = from.fill_buf().await?;
        if part.is_empty() {
            return Ok(!line.is_empty());
        }
        let end = part.iter().position(|byte| *byte == b'\n');
        line.extend_from_slice(&part[..end.unwrap_or(part.len())]);
        let used = end.map_or(part.len(), |end| end + 1);
        from.consume(used);
        if end.is_some() {
            return Ok(true);
        }
        if line.len() > MAX_LINE {
            return Err(io::Error::other("a message of the agent is too large"));
        }
    }
}

async fn next_block(
    from: &mut (impl AsyncBufRead + Unpin),
    block: &mut Vec<u8>,
) -> io::Result<bool> {
    let mut length = None;
    loop {
        block.clear();
        if !next_line(from, block).await? {
            return Ok(false);
        }
        let line = String::from_utf8_lossy(block);
        let line = line.trim();
        if let Some((name, value)) = line.split_once(':')
            && name.eq_ignore_ascii_case("content-length")
        {
            length = value.trim().parse().ok();
        }
        if line.is_empty() && length.is_some() {
            break;
        }
    }
    let length = length.filter(|length| *length <= MAX_LINE);
    let length = length.ok_or_else(|| io::Error::other("a message is too large"))?;
    block.resize(length, 0);
    from.read_exact(block).await?;
    Ok(true)
}

enum Line {
    Incoming(Incoming),
    Answer(i64, Result<Value, AgentError>),
}

fn parse(line: &[u8]) -> Line {
    let noise = || {
        let text = String::from_utf8_lossy(line);
        Line::Incoming(Incoming::Noise(text.trim().chars().take(500).collect()))
    };
    let Ok(Value::Object(mut message)) = serde_json::from_slice(line) else {
        return noise();
    };
    let id = message.remove("id").filter(|id| !id.is_null());
    if let Some(Value::String(method)) = message.remove("method") {
        let params = message.remove("params").unwrap_or(Value::Null);
        return Line::Incoming(match id {
            Some(id) => Incoming::Request { id, method, params },
            None => Incoming::Notification { method, params },
        });
    }
    let Some(id) = id.as_ref().and_then(Value::as_i64) else {
        return noise();
    };
    if let Some(error) = message.remove("error") {
        let text = error["message"].as_str().unwrap_or("unknown error");
        // Agents often put the real cause here.
        let detail = match &error["data"] {
            Value::Null => String::new(),
            Value::String(text) => format!("\n{text}"),
            data => match data["message"].as_str().or(data["details"].as_str()) {
                Some(text) => format!("\n{text}"),
                None => format!("\n{data}"),
            },
        };
        let message: String = format!("{text}{detail}").chars().take(4_000).collect();
        let code = error["code"].as_i64().unwrap_or(INVALID);
        return Line::Answer(id, Err(AgentError { code, message }));
    }
    match message.remove("result") {
        Some(result) => Line::Answer(id, Ok(result)),
        None => noise(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn an_answer_is_handled_after_what_came_before_it() {
        let (mut agent, app) = tokio::io::duplex(1 << 16);
        let (stdout, stdin) = tokio::io::split(app);
        let peer = Peer::new(stdin);
        let seen = Arc::new(Mutex::new(Vec::new()));
        let answered = seen.clone();
        peer.send("session/new", json!({}), move |result| {
            answered.lock().unwrap().push(format!("{result:?}"));
        });
        let lines = "{\"jsonrpc\":\"2.0\",\"method\":\"a\"}\nplain text\n\n\
             {\"id\":7,\"method\":\"b\",\"params\":1}\n{\"id\":1,\"result\":5}\n\
             {\"method\":\"c\"}\n";
        agent.write_all(lines.as_bytes()).await.unwrap();
        drop(agent);
        peer.read(stdout, |incoming| {
            seen.lock().unwrap().push(match incoming {
                Incoming::Request { id, method, params } => format!("{id} {method} {params}"),
                Incoming::Notification { method, .. } => method,
                Incoming::Noise(text) => format!("noise {text}"),
            });
        })
        .await;
        let seen = seen.lock().unwrap().clone();
        assert_eq!(
            seen,
            ["a", "noise plain text", "7 b 1", "Ok(Number(5))", "c"]
        );
    }

    #[tokio::test]
    async fn messages_can_come_with_their_length() {
        let (theirs, ours) = tokio::io::duplex(1 << 16);
        let (stdout, stdin) = tokio::io::split(ours);
        let peer = Peer::with_lengths(stdin);
        let (from, to) = tokio::io::split(theirs);
        let other = Peer::with_lengths(to);
        let answering = other.clone();
        tokio::spawn(async move {
            other
                .read(from, |incoming| {
                    if let Incoming::Request { id, params, .. } = incoming {
                        answering.answer(&id, &params);
                    }
                })
                .await;
        });
        let reading = peer.clone();
        tokio::spawn(async move { reading.read(stdout, |_| {}).await });
        for text in ["two\nlines", "ä\r\n\r\n€"] {
            assert_eq!(peer.call("echo", json!([text])).await, Ok(json!([text])));
        }
    }

    #[tokio::test]
    async fn open_requests_fail_when_the_agent_ends() {
        let peer = Peer::new(tokio::io::sink());
        let call = tokio::spawn({
            let peer = peer.clone();
            async move { peer.call("x", Value::Null).await }
        });
        while peer.0.pending.lock().unwrap().as_ref().unwrap().is_empty() {
            tokio::task::yield_now().await;
        }
        peer.close("exit code 3");
        assert_eq!(call.await.unwrap(), Err(gone("exit code 3")));
        assert_eq!(peer.call("y", Value::Null).await.unwrap_err().code, GONE);
    }

    #[test]
    fn errors_keep_their_details() {
        let line = br#"{"id":3,"error":{"code":-32000,"message":"No","data":{"message":"why"}}}"#;
        let Line::Answer(3, Err(error)) = parse(line) else {
            panic!("no error");
        };
        assert_eq!((error.code, error.message.as_str()), (-32000, "No\nwhy"));
    }
}
