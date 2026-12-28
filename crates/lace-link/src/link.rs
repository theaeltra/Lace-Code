use std::collections::HashMap;
use std::future::Future;
use std::io;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use lace_proto::frame::{HEADER_LEN, Header, Kind, MAX_MESSAGE, MAX_PAYLOAD};
use lace_proto::{ErrorCode, Method, Request, Response, RpcError};
use serde_json::Value;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::sync::{mpsc, oneshot};
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;

/// Time to send what is still queued after [`Link::close`].
const DRAIN: Duration = Duration::from_secs(1);

/// Answers requests from the other side.
pub trait Handler: Send + Sync + 'static {
    /// Always runs to its end, so a half-finished change is never dropped. Long
    /// work must watch `cancel` and return [`ErrorCode::Cancelled`].
    fn handle(
        &self,
        method: String,
        params: Value,
        cancel: CancellationToken,
    ) -> impl Future<Output = Result<Value, RpcError>> + Send;
}

/// For a side that only sends requests.
pub struct NoMethods;

impl Handler for NoMethods {
    async fn handle(
        &self,
        method: String,
        _: Value,
        _: CancellationToken,
    ) -> Result<Value, RpcError> {
        Err(RpcError::new(ErrorCode::Unsupported, method))
    }
}

type Answer = Result<Value, RpcError>;

struct Message {
    kind: Kind,
    stream: u32,
    payload: Vec<u8>,
}

struct Shared {
    queue: mpsc::UnboundedSender<Message>,
    /// Requests waiting for an answer. `None` once the link is closing.
    pending: Mutex<Option<HashMap<u32, oneshot::Sender<Answer>>>>,
    next_id: AtomicU32,
    closing: CancellationToken,
    closed: CancellationToken,
}

impl Shared {
    fn pending(&self) -> MutexGuard<'_, Option<HashMap<u32, oneshot::Sender<Answer>>>> {
        self.pending.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn send(&self, kind: Kind, stream: u32, payload: Vec<u8>) {
        // The queue is gone only when the link is closed.
        let _ = self.queue.send(Message {
            kind,
            stream,
            payload,
        });
    }
}

/// A handle to a running connection. Clones share the same connection, which
/// ends with [`Link::close`] or when the other side leaves.
#[derive(Clone)]
pub struct Link(Arc<Shared>);

impl Link {
    /// Starts on an authenticated stream.
    pub fn start<S, H>(stream: S, handler: H) -> Self
    where
        S: AsyncRead + AsyncWrite + Send + 'static,
        H: Handler,
    {
        let (queue, messages) = mpsc::unbounded_channel();
        let shared = Arc::new(Shared {
            queue,
            pending: Mutex::new(Some(HashMap::new())),
            next_id: AtomicU32::new(1),
            closing: CancellationToken::new(),
            closed: CancellationToken::new(),
        });
        let (reader, writer) = tokio::io::split(stream);
        let requests = TaskTracker::new();
        tokio::spawn(read(
            reader,
            shared.clone(),
            Arc::new(handler),
            requests.clone(),
        ));
        tokio::spawn(write(writer, shared.clone(), messages, requests));
        Self(shared)
    }

    pub async fn call<M: Method>(&self, params: &M::Params) -> Result<M::Output, RpcError> {
        let params = serde_json::to_value(params).map_err(internal)?;
        serde_json::from_value(self.request(M::NAME, params).await?).map_err(internal)
    }

    /// Dropping the future cancels the work on the other side.
    pub async fn request(&self, method: &str, params: Value) -> Answer {
        let request = Request {
            method: method.into(),
            params,
        };
        let payload = serde_json::to_vec(&request).map_err(internal)?;
        if payload.len() > MAX_MESSAGE {
            return Err(RpcError::new(ErrorCode::TooLarge, "request"));
        }
        let id = self.0.next_id.fetch_add(1, Ordering::Relaxed);
        let (sender, answer) = oneshot::channel();
        match self.0.pending().as_mut() {
            Some(pending) => pending.insert(id, sender),
            None => return Err(disconnected()),
        };
        let _cancel = CancelOnDrop {
            shared: &self.0,
            id,
        };
        self.0.send(Kind::Request, id, payload);
        answer.await.unwrap_or_else(|_| Err(disconnected()))
    }

    /// Stops accepting requests, lets running ones finish, sends what is
    /// queued, and closes. Does not wait. See [`Link::closed`].
    pub fn close(&self) {
        self.0.closing.cancel();
    }

    pub async fn closed(&self) {
        self.0.closed.cancelled().await;
    }

    pub fn is_open(&self) -> bool {
        !self.0.closing.is_cancelled()
    }
}

struct CancelOnDrop<'a> {
    shared: &'a Shared,
    id: u32,
}

impl Drop for CancelOnDrop<'_> {
    fn drop(&mut self) {
        let waiting = self
            .shared
            .pending()
            .as_mut()
            .and_then(|pending| pending.remove(&self.id));
        if waiting.is_some() {
            self.shared.send(Kind::Cancel, self.id, Vec::new());
        }
    }
}

fn internal(error: serde_json::Error) -> RpcError {
    RpcError::new(ErrorCode::Internal, error.to_string())
}

fn disconnected() -> RpcError {
    RpcError::new(ErrorCode::Disconnected, "the connection closed")
}

async fn read<H: Handler>(
    stream: impl AsyncRead + Unpin,
    shared: Arc<Shared>,
    handler: Arc<H>,
    requests: TaskTracker,
) {
    // Errors need no report. The other side sees the connection end.
    let _ = shared
        .closing
        .run_until_cancelled(read_frames(
            BufReader::new(stream),
            &shared,
            handler,
            &requests,
        ))
        .await;
    shared.closing.cancel();
    // Dropping the senders ends every waiting request.
    shared.pending().take();
    requests.close();
}

async fn read_frames<H: Handler>(
    mut stream: impl AsyncRead + Unpin,
    shared: &Arc<Shared>,
    handler: Arc<H>,
    requests: &TaskTracker,
) -> io::Result<()> {
    let malformed = || io::Error::from(io::ErrorKind::InvalidData);
    let running: Arc<Mutex<HashMap<u32, CancellationToken>>> = Arc::default();
    let mut partial: HashMap<(Kind, u32), Vec<u8>> = HashMap::new();
    let mut partial_size = 0;
    loop {
        let mut header = [0; HEADER_LEN];
        stream.read_exact(&mut header).await?;
        let header = Header::decode(header).map_err(|_| malformed())?;
        partial_size += header.len;
        // The limit covers all unfinished messages together.
        if partial_size > MAX_MESSAGE || (header.more && header.len == 0) {
            return Err(malformed());
        }
        let key = (header.kind, header.stream);
        let message = partial.entry(key).or_default();
        let start = message.len();
        message.resize(start + header.len, 0);
        stream.read_exact(&mut message[start..]).await?;
        if header.more {
            continue;
        }
        let payload = partial.remove(&key).unwrap_or_default();
        partial_size -= payload.len();

        match header.kind {
            Kind::Request => {
                let request: Request = serde_json::from_slice(&payload).map_err(|_| malformed())?;
                let cancel = shared.closing.child_token();
                if lock(&running)
                    .insert(header.stream, cancel.clone())
                    .is_some()
                {
                    return Err(malformed());
                }
                let (shared, handler) = (shared.clone(), handler.clone());
                let running = running.clone();
                requests.spawn(async move {
                    // Its own task, so a panic still produces an answer.
                    let work = tokio::spawn(async move {
                        handler.handle(request.method, request.params, cancel).await
                    });
                    let answer = work.await.unwrap_or_else(|_| {
                        Err(RpcError::new(ErrorCode::Internal, "the request crashed"))
                    });
                    lock(&running).remove(&header.stream);
                    shared.send(Kind::Response, header.stream, encode(answer));
                });
            }
            Kind::Response => {
                let answer = match serde_json::from_slice(&payload).map_err(|_| malformed())? {
                    Response::Ok(value) => Ok(value),
                    Response::Error(error) => Err(error),
                };
                let waiting = shared
                    .pending()
                    .as_mut()
                    .and_then(|pending| pending.remove(&header.stream));
                // Absent when the request was cancelled.
                if let Some(waiting) = waiting {
                    let _ = waiting.send(answer);
                }
            }
            Kind::Cancel => {
                if let Some(cancel) = lock(&running).get(&header.stream) {
                    cancel.cancel();
                }
            }
            Kind::Event => {}
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn encode(answer: Answer) -> Vec<u8> {
    let bytes = |answer: Answer| {
        serde_json::to_vec(&match answer {
            Ok(value) => Response::Ok(value),
            Err(error) => Response::Error(error),
        })
        .expect("JSON values always serialize")
    };
    let payload = bytes(answer);
    if payload.len() <= MAX_MESSAGE {
        return payload;
    }
    bytes(Err(RpcError::new(ErrorCode::TooLarge, "response")))
}

async fn write(
    mut stream: impl AsyncWrite + Unpin,
    shared: Arc<Shared>,
    mut messages: mpsc::UnboundedReceiver<Message>,
    requests: TaskTracker,
) {
    let work = async {
        loop {
            tokio::select! {
                biased;
                Some(message) = messages.recv() => write_message(&mut stream, message).await?,
                // Reached only when the queue is empty and nothing can add to it.
                () = async { shared.closing.cancelled().await; requests.wait().await } => break,
            }
        }
        stream.shutdown().await
    };
    let give_up = async {
        shared.closing.cancelled().await;
        tokio::time::sleep(DRAIN).await;
    };
    tokio::select! {
        _ = work => {}
        () = give_up => {}
    }
    shared.closing.cancel();
    shared.closed.cancel();
}

async fn write_message(stream: &mut (impl AsyncWrite + Unpin), message: Message) -> io::Result<()> {
    let mut rest = &message.payload[..];
    let mut frame = Vec::with_capacity(HEADER_LEN + rest.len().min(MAX_PAYLOAD));
    loop {
        let (part, after) = rest.split_at(rest.len().min(MAX_PAYLOAD));
        rest = after;
        let header = Header {
            len: part.len(),
            kind: message.kind,
            more: !rest.is_empty(),
            stream: message.stream,
        };
        frame.clear();
        frame.extend_from_slice(&header.encode());
        frame.extend_from_slice(part);
        stream.write_all(&frame).await?;
        if rest.is_empty() {
            return stream.flush().await;
        }
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;
    use tokio::io::{DuplexStream, duplex};
    use tokio::sync::Notify;

    use super::*;

    #[derive(Default)]
    struct Methods {
        cancelled: Arc<Notify>,
        finish: Arc<Notify>,
    }

    impl Handler for Methods {
        async fn handle(&self, method: String, params: Value, cancel: CancellationToken) -> Answer {
            match method.as_str() {
                "echo" => Ok(params),
                "large" => Ok("x".repeat(MAX_MESSAGE).into()),
                "crash" => panic!("expected in this test"),
                "finish" => {
                    self.finish.notified().await;
                    Ok(json!("done"))
                }
                "forever" => {
                    cancel.cancelled().await;
                    self.cancelled.notify_one();
                    Err(RpcError::new(ErrorCode::Cancelled, method))
                }
                _ => Err(RpcError::new(ErrorCode::Unsupported, method)),
            }
        }
    }

    fn pair(methods: Methods) -> (Link, Link) {
        let (a, b) = duplex(4096);
        (Link::start(a, NoMethods), Link::start(b, methods))
    }

    fn raw() -> (DuplexStream, Link) {
        let (a, b) = duplex(1024 * 1024);
        (a, Link::start(b, Methods::default()))
    }

    async fn send(stream: &mut DuplexStream, kind: Kind, more: bool, id: u32, payload: &[u8]) {
        let header = Header {
            len: payload.len(),
            kind,
            more,
            stream: id,
        };
        stream.write_all(&header.encode()).await.unwrap();
        stream.write_all(payload).await.unwrap();
    }

    fn code(answer: Answer) -> ErrorCode {
        answer.unwrap_err().code
    }

    #[tokio::test]
    async fn answers_match_their_requests() {
        let (app, _host) = pair(Methods::default());
        let waiting = app.request("forever", Value::Null);
        tokio::select! {
            _ = waiting => panic!("must not end"),
            answers = async {
                tokio::join!(app.request("echo", json!(1)), app.request("echo", json!({"a": 2})))
            } => {
                assert_eq!(answers.0.unwrap(), json!(1));
                assert_eq!(answers.1.unwrap(), json!({"a": 2}));
            }
        }
        assert_eq!(
            code(app.request("nope", Value::Null).await),
            ErrorCode::Unsupported
        );
    }

    #[tokio::test]
    async fn large_messages_are_split_and_joined() {
        let (app, _host) = pair(Methods::default());
        let text = Value::from("é".repeat(200_000));
        assert_eq!(app.request("echo", text.clone()).await.unwrap(), text);
    }

    #[tokio::test]
    async fn messages_over_the_limit_fail_without_ending_the_link() {
        let (app, _host) = pair(Methods::default());
        let text = Value::from("x".repeat(MAX_MESSAGE));
        assert_eq!(code(app.request("echo", text).await), ErrorCode::TooLarge);
        assert_eq!(
            code(app.request("large", Value::Null).await),
            ErrorCode::TooLarge
        );
        assert!(app.request("echo", Value::Null).await.is_ok());
    }

    #[tokio::test]
    async fn dropping_a_request_cancels_the_work() {
        let methods = Methods::default();
        let cancelled = methods.cancelled.clone();
        let (app, _host) = pair(methods);
        let short = Duration::from_millis(20);
        assert!(
            tokio::time::timeout(short, app.request("forever", Value::Null))
                .await
                .is_err()
        );
        cancelled.notified().await;
        assert!(app.request("echo", Value::Null).await.is_ok());
    }

    #[tokio::test]
    async fn a_crash_is_an_answer() {
        let (app, _host) = pair(Methods::default());
        assert_eq!(
            code(app.request("crash", Value::Null).await),
            ErrorCode::Internal
        );
        assert!(app.request("echo", Value::Null).await.is_ok());
    }

    #[tokio::test]
    async fn losing_the_connection_ends_requests_and_work() {
        let methods = Methods::default();
        let cancelled = methods.cancelled.clone();
        let (app, host) = pair(methods);
        let request = tokio::spawn({
            let app = app.clone();
            async move { app.request("forever", Value::Null).await }
        });
        assert!(app.request("echo", Value::Null).await.is_ok());
        app.close();
        assert_eq!(code(request.await.unwrap()), ErrorCode::Disconnected);
        cancelled.notified().await;
        host.closed().await;
        assert_eq!(
            code(app.request("echo", Value::Null).await),
            ErrorCode::Disconnected
        );
    }

    #[tokio::test]
    async fn closing_sends_the_answers_of_running_requests() {
        let methods = Methods::default();
        let finish = methods.finish.clone();
        let (app, host) = pair(methods);
        let request = tokio::spawn({
            let app = app.clone();
            async move { app.request("finish", Value::Null).await }
        });
        assert!(app.request("echo", Value::Null).await.is_ok());
        host.close();
        finish.notify_one();
        assert_eq!(request.await.unwrap().unwrap(), json!("done"));
        host.closed().await;
        app.closed().await;
    }

    #[tokio::test(start_paused = true)]
    async fn closing_does_not_wait_forever() {
        let (_stream, host) = raw();
        host.close();
        host.closed().await;
        let (mut stream, host) = raw();
        send(
            &mut stream,
            Kind::Request,
            false,
            1,
            br#"{"method":"finish"}"#,
        )
        .await;
        tokio::time::sleep(Duration::from_millis(1)).await;
        host.close();
        host.closed().await;
    }

    #[tokio::test]
    async fn malformed_input_ends_the_link() {
        let oversized = {
            let mut header = Header {
                len: 0,
                kind: Kind::Request,
                more: false,
                stream: 1,
            }
            .encode();
            header[..4].copy_from_slice(&u32::MAX.to_le_bytes());
            header
        };
        let (mut stream, host) = raw();
        stream.write_all(&oversized).await.unwrap();
        host.closed().await;

        let (mut stream, host) = raw();
        send(&mut stream, Kind::Request, false, 1, b"not json").await;
        host.closed().await;

        let (mut stream, host) = raw();
        for _ in 0..2 {
            send(
                &mut stream,
                Kind::Request,
                false,
                1,
                br#"{"method":"forever"}"#,
            )
            .await;
        }
        host.closed().await;
    }

    #[tokio::test]
    async fn unfinished_messages_cannot_fill_the_memory() {
        let (mut stream, host) = raw();
        let part = vec![b' '; MAX_PAYLOAD];
        // Spread over streams, so no single message reaches the limit.
        for id in 0..=(MAX_MESSAGE / MAX_PAYLOAD) as u32 {
            let header = Header {
                len: part.len(),
                kind: Kind::Request,
                more: true,
                stream: id,
            };
            if stream.write_all(&header.encode()).await.is_err()
                || stream.write_all(&part).await.is_err()
            {
                break;
            }
        }
        host.closed().await;
    }
}
