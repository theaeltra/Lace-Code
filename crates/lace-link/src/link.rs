use std::collections::HashMap;
use std::future::Future;
use std::io;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use lace_proto::frame::{HEADER_LEN, Header, Kind, MAX_MESSAGE, MAX_PAYLOAD, WINDOW};
use lace_proto::{ErrorCode, Event, Method, Request, Response, RpcError};
use serde_json::Value;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::sync::{Semaphore, mpsc, oneshot};
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;

/// Time to send what is still queued after [`Link::close`].
const DRAIN: Duration = Duration::from_secs(1);

/// Answers requests from the other side.
pub trait Handler: Send + Sync + 'static {
    /// Always runs to its end, so a half-finished change is never dropped. Long
    /// work must watch `call.cancel` and return [`ErrorCode::Cancelled`].
    fn handle(
        &self,
        method: String,
        params: Value,
        call: Call,
    ) -> impl Future<Output = Result<Value, RpcError>> + Send;

    /// Must return quickly, because it holds up the connection.
    fn event(&self, _event: Event) {}
}

/// What belongs to one request on the answering side.
pub struct Call {
    pub cancel: CancellationToken,
    pub input: Input,
    pub output: Sender,
}

/// For a side that only sends requests.
pub struct NoMethods;

impl Handler for NoMethods {
    async fn handle(&self, method: String, _: Value, _: Call) -> Result<Value, RpcError> {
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
    /// Sent before anything in `data`.
    control: mpsc::UnboundedSender<Message>,
    /// Limited by the credit of each stream.
    data: mpsc::UnboundedSender<Message>,
    /// Requests waiting for an answer. `None` once the link is closing.
    pending: Mutex<Option<HashMap<u32, Waiting>>>,
    next_id: AtomicU32,
    closing: CancellationToken,
    closed: CancellationToken,
}

struct Waiting {
    answer: oneshot::Sender<Answer>,
    /// `None` when the caller does not want the output.
    output: Option<Incoming>,
    credit: Arc<Semaphore>,
    ended: CancellationToken,
}

impl Drop for Waiting {
    fn drop(&mut self) {
        self.ended.cancel();
    }
}

impl Shared {
    fn pending(&self) -> MutexGuard<'_, Option<HashMap<u32, Waiting>>> {
        lock(&self.pending)
    }

    fn send(&self, kind: Kind, stream: u32, payload: Vec<u8>) {
        // The queue is gone only when the link is closed.
        let _ = self.control.send(Message {
            kind,
            stream,
            payload,
        });
    }

    /// Stays behind the data that was sent before it.
    fn send_data(&self, kind: Kind, stream: u32, payload: Vec<u8>) {
        let _ = self.data.send(Message {
            kind,
            stream,
            payload,
        });
    }

    fn grant(&self, kind: Kind, stream: u32, len: usize) {
        self.send(kind, stream, (len as u32).to_le_bytes().into());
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
        Self::start_with(stream, |_| handler)
    }

    /// For a handler that sends events through its own link.
    pub fn start_with<S, H>(stream: S, handler: impl FnOnce(&Self) -> H) -> Self
    where
        S: AsyncRead + AsyncWrite + Send + 'static,
        H: Handler,
    {
        let (control, messages) = mpsc::unbounded_channel();
        let (data, chunks) = mpsc::unbounded_channel();
        let shared = Arc::new(Shared {
            control,
            data,
            pending: Mutex::new(Some(HashMap::new())),
            next_id: AtomicU32::new(1),
            closing: CancellationToken::new(),
            closed: CancellationToken::new(),
        });
        let link = Self(shared.clone());
        let handler = Arc::new(handler(&link));
        let (reader, writer) = tokio::io::split(stream);
        let requests = TaskTracker::new();
        tokio::spawn(read(reader, shared.clone(), handler, requests.clone()));
        tokio::spawn(write(writer, shared, messages, chunks, requests));
        link
    }

    pub async fn call<M: Method>(&self, params: &M::Params) -> Result<M::Output, RpcError> {
        let params = serde_json::to_value(params).map_err(internal)?;
        serde_json::from_value(self.request(M::NAME, params).await?).map_err(internal)
    }

    /// Dropping the future cancels the work on the other side. Output is
    /// thrown away. See [`Link::open`].
    pub async fn request(&self, method: &str, params: Value) -> Answer {
        self.begin(method, params, false)?.answer.wait().await
    }

    /// Sends a request that carries raw bytes in either direction. The caller
    /// must [`Sender::finish`] the input and read the output, or drop the parts.
    pub fn open(&self, method: &str, params: Value) -> Result<Exchange, RpcError> {
        self.begin(method, params, true)
    }

    fn begin(&self, method: &str, params: Value, streams: bool) -> Result<Exchange, RpcError> {
        let request = Request {
            method: method.into(),
            params,
            input: streams,
        };
        let payload = serde_json::to_vec(&request).map_err(internal)?;
        if payload.len() > MAX_MESSAGE {
            return Err(RpcError::new(ErrorCode::TooLarge, "request"));
        }
        let id = self.0.next_id.fetch_add(1, Ordering::Relaxed);
        let (sender, answer) = oneshot::channel();
        let (incoming, output) = channel(&self.0, Kind::OutputCredit, id);
        let credit = Arc::new(Semaphore::new(WINDOW));
        let ended = CancellationToken::new();
        let waiting = Waiting {
            answer: sender,
            output: streams.then_some(incoming),
            credit: credit.clone(),
            ended: ended.clone(),
        };
        match self.0.pending().as_mut() {
            Some(pending) => pending.insert(id, waiting),
            None => return Err(disconnected()),
        };
        self.0.send(Kind::Request, id, payload);
        Ok(Exchange {
            input: Sender {
                shared: self.0.clone(),
                kind: Kind::Input,
                stream: id,
                credit,
                stop: ended,
                used: Arc::default(),
            },
            output: Output(output),
            answer: Pending {
                shared: self.0.clone(),
                id,
                answer,
            },
        })
    }

    pub fn emit(&self, event: &str, data: Value) {
        let event = Event {
            event: event.into(),
            data,
        };
        let payload = serde_json::to_vec(&event).expect("JSON values always serialize");
        if payload.len() <= MAX_MESSAGE {
            self.0.send(Kind::Event, 0, payload);
        }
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

/// A request with its streams. The parts can be used at the same time.
pub struct Exchange {
    pub input: Sender,
    pub output: Output,
    pub answer: Pending,
}

/// A request without an answer yet. Dropping it cancels the work.
pub struct Pending {
    shared: Arc<Shared>,
    id: u32,
    answer: oneshot::Receiver<Answer>,
}

impl Pending {
    pub async fn wait(mut self) -> Answer {
        (&mut self.answer)
            .await
            .unwrap_or_else(|_| Err(disconnected()))
    }
}

impl Drop for Pending {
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

/// The sending end of a stream. It waits while the other side is behind.
#[derive(Clone)]
pub struct Sender {
    shared: Arc<Shared>,
    kind: Kind,
    stream: u32,
    credit: Arc<Semaphore>,
    stop: CancellationToken,
    used: Arc<AtomicBool>,
}

impl Sender {
    /// Fails once the request was cancelled or answered.
    pub async fn send(&self, bytes: &[u8]) -> Result<(), RpcError> {
        for part in bytes.chunks(MAX_PAYLOAD) {
            let credit = tokio::select! {
                biased;
                () = self.stop.cancelled() => return Err(cancelled()),
                credit = self.credit.acquire_many(part.len() as u32) => credit,
            };
            credit.map_err(|_| cancelled())?.forget();
            self.used.store(true, Ordering::Relaxed);
            self.shared.send_data(self.kind, self.stream, part.into());
        }
        Ok(())
    }

    /// The input is complete. Output ends with the answer instead.
    pub fn finish(&self) {
        if self.kind == Kind::Input {
            self.shared
                .send_data(Kind::InputEnd, self.stream, Vec::new());
        }
    }
}

/// Where the reader puts the bytes of a stream.
struct Incoming {
    chunks: mpsc::UnboundedSender<Chunk>,
    window: Arc<AtomicUsize>,
}

enum Chunk {
    Bytes(Vec<u8>),
    End,
}

impl Incoming {
    /// Only the reader task calls this, so nothing else takes from the window.
    fn push(&self, bytes: Vec<u8>) -> Result<(), Rejected> {
        if bytes.len() > self.window.load(Ordering::Relaxed) {
            return Err(Rejected::OverLimit);
        }
        self.window.fetch_sub(bytes.len(), Ordering::Relaxed);
        self.chunks
            .send(Chunk::Bytes(bytes))
            .map_err(|_| Rejected::NotWanted)
    }
}

enum Rejected {
    OverLimit,
    NotWanted,
}

struct Chunks {
    chunks: mpsc::UnboundedReceiver<Chunk>,
    window: Arc<AtomicUsize>,
    /// Taken but not granted again yet.
    taken: usize,
    shared: Arc<Shared>,
    credit: Kind,
    stream: u32,
}

impl Chunks {
    async fn next(&mut self) -> Option<Chunk> {
        let chunk = self.chunks.recv().await?;
        if let Chunk::Bytes(bytes) = &chunk {
            self.taken += bytes.len();
            if self.taken >= WINDOW / 2 {
                let taken = std::mem::take(&mut self.taken);
                self.window.fetch_add(taken, Ordering::Relaxed);
                self.shared.grant(self.credit, self.stream, taken);
            }
        }
        Some(chunk)
    }
}

fn channel(shared: &Arc<Shared>, credit: Kind, stream: u32) -> (Incoming, Chunks) {
    let (sender, chunks) = mpsc::unbounded_channel();
    let window = Arc::new(AtomicUsize::new(WINDOW));
    let incoming = Incoming {
        chunks: sender,
        window: window.clone(),
    };
    let chunks = Chunks {
        chunks,
        window,
        taken: 0,
        shared: shared.clone(),
        credit,
        stream,
    };
    (incoming, chunks)
}

/// Bytes that came with a request.
pub struct Input {
    /// `None` for a request without input, and after the end.
    chunks: Option<Chunks>,
    cancel: CancellationToken,
}

impl Input {
    /// `None` only when the input is complete. A stream that was cut off is an
    /// error, so half a file never looks like a whole one.
    pub async fn next(&mut self) -> Result<Option<Vec<u8>>, RpcError> {
        let Some(chunks) = &mut self.chunks else {
            return Ok(None);
        };
        let chunk = tokio::select! {
            biased;
            () = self.cancel.cancelled() => return Err(cancelled()),
            chunk = chunks.next() => chunk,
        };
        match chunk {
            Some(Chunk::Bytes(bytes)) => Ok(Some(bytes)),
            Some(Chunk::End) => {
                self.chunks = None;
                Ok(None)
            }
            None => Err(cancelled()),
        }
    }
}

/// Bytes that come before an answer.
pub struct Output(Chunks);

impl Output {
    /// `None` once the answer is there. Only the answer tells whether the
    /// output is complete.
    pub async fn next(&mut self) -> Option<Vec<u8>> {
        match self.0.next().await? {
            Chunk::Bytes(bytes) => Some(bytes),
            Chunk::End => None,
        }
    }
}

fn internal(error: serde_json::Error) -> RpcError {
    RpcError::new(ErrorCode::Internal, error.to_string())
}

fn disconnected() -> RpcError {
    RpcError::new(ErrorCode::Disconnected, "the connection closed")
}

fn cancelled() -> RpcError {
    RpcError::new(ErrorCode::Cancelled, "the request ended")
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

/// A request from the other side that has no answer yet.
struct Running {
    cancel: CancellationToken,
    input: Option<Incoming>,
    credit: Arc<Semaphore>,
}

async fn read_frames<H: Handler>(
    mut stream: impl AsyncRead + Unpin,
    shared: &Arc<Shared>,
    handler: Arc<H>,
    requests: &TaskTracker,
) -> io::Result<()> {
    let running: Arc<Mutex<HashMap<u32, Running>>> = Arc::default();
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
            match header.kind {
                Kind::Request | Kind::Response | Kind::Event => continue,
                _ => return Err(malformed()),
            }
        }
        let payload = partial.remove(&key).unwrap_or_default();
        partial_size -= payload.len();
        let id = header.stream;

        match header.kind {
            Kind::Request => {
                let request: Request = serde_json::from_slice(&payload).map_err(|_| malformed())?;
                serve(request, id, shared, &running, handler.clone(), requests)?;
            }
            Kind::Response => {
                let answer = match serde_json::from_slice(&payload).map_err(|_| malformed())? {
                    Response::Ok(value) => Ok(value),
                    Response::Error(error) => Err(error),
                };
                let waiting = shared
                    .pending()
                    .as_mut()
                    .and_then(|pending| pending.remove(&id));
                // Absent when the request was cancelled.
                if let Some(mut waiting) = waiting {
                    let (unused, _) = oneshot::channel();
                    let sender = std::mem::replace(&mut waiting.answer, unused);
                    let _ = sender.send(answer);
                }
            }
            Kind::Cancel => {
                if let Some(running) = lock(&running).get(&id) {
                    running.cancel.cancel();
                }
            }
            Kind::Event => {
                handler.event(serde_json::from_slice(&payload).map_err(|_| malformed())?);
            }
            // A finished request may still get frames that were on their way.
            Kind::Input => {
                if let Some(running) = lock(&running).get(&id) {
                    let input = running.input.as_ref().ok_or_else(malformed)?;
                    if let Err(Rejected::OverLimit) = input.push(payload) {
                        return Err(malformed());
                    }
                }
            }
            Kind::InputEnd => {
                if let Some(running) = lock(&running).get_mut(&id) {
                    let input = running.input.take().ok_or_else(malformed)?;
                    let _ = input.chunks.send(Chunk::End);
                }
            }
            Kind::Output => {
                let len = payload.len();
                let pushed = match shared.pending().as_ref().and_then(|all| all.get(&id)) {
                    Some(waiting) => match &waiting.output {
                        Some(output) => output.push(payload),
                        None => Err(Rejected::NotWanted),
                    },
                    None => Ok(()),
                };
                match pushed {
                    Ok(()) => {}
                    Err(Rejected::NotWanted) => shared.grant(Kind::OutputCredit, id, len),
                    Err(Rejected::OverLimit) => return Err(malformed()),
                }
            }
            Kind::InputCredit => {
                if let Some(waiting) = shared.pending().as_ref().and_then(|all| all.get(&id)) {
                    add_credit(&waiting.credit, &payload)?;
                }
            }
            Kind::OutputCredit => {
                if let Some(running) = lock(&running).get(&id) {
                    add_credit(&running.credit, &payload)?;
                }
            }
        }
    }
}

fn serve<H: Handler>(
    request: Request,
    id: u32,
    shared: &Arc<Shared>,
    running: &Arc<Mutex<HashMap<u32, Running>>>,
    handler: Arc<H>,
    requests: &TaskTracker,
) -> io::Result<()> {
    let cancel = shared.closing.child_token();
    let credit = Arc::new(Semaphore::new(WINDOW));
    let (incoming, input) = channel(shared, Kind::InputCredit, id);
    let entry = Running {
        cancel: cancel.clone(),
        input: request.input.then_some(incoming),
        credit: credit.clone(),
    };
    if lock(running).insert(id, entry).is_some() {
        return Err(malformed());
    }
    let output = Sender {
        shared: shared.clone(),
        kind: Kind::Output,
        stream: id,
        credit,
        stop: cancel.clone(),
        used: Arc::default(),
    };
    let has_output = output.used.clone();
    let call = Call {
        input: Input {
            chunks: request.input.then_some(input),
            cancel: cancel.clone(),
        },
        output,
        cancel,
    };
    let (shared, running) = (shared.clone(), running.clone());
    requests.spawn(async move {
        // Its own task, so a panic still produces an answer.
        let work =
            tokio::spawn(async move { handler.handle(request.method, request.params, call).await });
        let answer = work
            .await
            .unwrap_or_else(|_| Err(RpcError::new(ErrorCode::Internal, "the request crashed")));
        lock(&running).remove(&id);
        let payload = encode(answer);
        if has_output.load(Ordering::Relaxed) {
            shared.send_data(Kind::Response, id, payload);
        } else {
            shared.send(Kind::Response, id, payload);
        }
    });
    Ok(())
}

fn add_credit(credit: &Semaphore, payload: &[u8]) -> io::Result<()> {
    let bytes = payload.try_into().map_err(|_| malformed())?;
    let more = u32::from_le_bytes(bytes) as usize;
    if more > WINDOW || credit.available_permits() + more > WINDOW {
        return Err(malformed());
    }
    credit.add_permits(more);
    Ok(())
}

fn malformed() -> io::Error {
    io::ErrorKind::InvalidData.into()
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
    mut control: mpsc::UnboundedReceiver<Message>,
    mut data: mpsc::UnboundedReceiver<Message>,
    requests: TaskTracker,
) {
    let work = async {
        loop {
            tokio::select! {
                biased;
                Some(message) = control.recv() => write_message(&mut stream, message).await?,
                Some(message) = data.recv() => write_message(&mut stream, message).await?,
                // Reached only when the queues are empty and nothing can add to them.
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

    struct Methods {
        events: mpsc::UnboundedSender<Event>,
        cancelled: Arc<Notify>,
        finish: Arc<Notify>,
    }

    impl Default for Methods {
        fn default() -> Self {
            Self {
                events: mpsc::unbounded_channel().0,
                cancelled: Arc::default(),
                finish: Arc::default(),
            }
        }
    }

    impl Handler for Methods {
        async fn handle(&self, method: String, params: Value, mut call: Call) -> Answer {
            match method.as_str() {
                "echo" => Ok(params),
                "large" => Ok("x".repeat(MAX_MESSAGE).into()),
                "crash" => panic!("expected in this test"),
                "finish" => {
                    self.finish.notified().await;
                    Ok(json!("done"))
                }
                "forever" => {
                    call.cancel.cancelled().await;
                    self.cancelled.notify_one();
                    Err(RpcError::new(ErrorCode::Cancelled, method))
                }
                "upper" => {
                    let mut total = 0;
                    while let Some(mut bytes) = call.input.next().await? {
                        total += bytes.len();
                        bytes.make_ascii_uppercase();
                        call.output.send(&bytes).await?;
                    }
                    Ok(total.into())
                }
                "flood" => {
                    let result = call.output.send(&vec![0; WINDOW * 4]).await;
                    self.cancelled.notify_one();
                    result.map(|()| Value::Null)
                }
                _ => Err(RpcError::new(ErrorCode::Unsupported, method)),
            }
        }

        fn event(&self, event: Event) {
            let _ = self.events.send(event);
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

    #[tokio::test]
    async fn bytes_flow_both_ways_at_once() {
        let (app, _host) = pair(Methods::default());
        let sent: Vec<u8> = (0..WINDOW * 5 + 7).map(|i| b'a' + (i % 23) as u8).collect();
        let Exchange {
            input,
            mut output,
            answer,
        } = app.open("upper", Value::Null).unwrap();
        let sending = async {
            for part in sent.chunks(100_000) {
                input.send(part).await.unwrap();
            }
            input.finish();
        };
        let receiving = async {
            let mut received = Vec::new();
            while let Some(bytes) = output.next().await {
                received.extend(bytes);
            }
            received
        };
        let ((), received) = tokio::join!(sending, receiving);
        assert_eq!(answer.wait().await.unwrap(), json!(sent.len()));
        assert_eq!(received, sent.to_ascii_uppercase());
    }

    #[tokio::test]
    async fn unread_output_does_not_hold_up_other_requests() {
        let methods = Methods::default();
        let ended = methods.cancelled.clone();
        let (app, _host) = pair(methods);
        let exchange = app.open("flood", Value::Null).unwrap();
        for _ in 0..3 {
            assert!(app.request("echo", Value::Null).await.is_ok());
        }
        // Still waiting for credit, so only cancelling ends it.
        assert!(
            tokio::time::timeout(Duration::from_millis(20), ended.notified())
                .await
                .is_err()
        );
        drop(exchange);
        ended.notified().await;
        // Without a reader the output is thrown away.
        assert!(app.request("flood", Value::Null).await.is_ok());
    }

    #[tokio::test]
    async fn input_that_was_cut_off_is_an_error() {
        let (mut stream, host) = raw();
        let request = br#"{"method":"upper","input":true}"#;
        send(&mut stream, Kind::Request, false, 1, request).await;
        send(&mut stream, Kind::Input, false, 1, b"half").await;
        send(&mut stream, Kind::Cancel, false, 1, b"").await;
        let mut seen = Vec::new();
        let mut header = [0; HEADER_LEN];
        loop {
            stream.read_exact(&mut header).await.unwrap();
            let header = Header::decode(header).unwrap();
            let mut payload = vec![0; header.len];
            stream.read_exact(&mut payload).await.unwrap();
            if header.kind == Kind::Response {
                seen.extend(payload);
                break;
            }
        }
        assert!(String::from_utf8(seen).unwrap().contains("cancelled"));
        assert!(host.is_open());
    }

    #[tokio::test]
    async fn ignoring_the_credit_ends_the_link() {
        let (mut stream, host) = raw();
        // This method never reads its input.
        let request = br#"{"method":"forever","input":true}"#;
        send(&mut stream, Kind::Request, false, 1, request).await;
        for _ in 0..=WINDOW / MAX_PAYLOAD {
            send(&mut stream, Kind::Input, false, 1, &vec![0; MAX_PAYLOAD]).await;
        }
        host.closed().await;

        let (mut stream, host) = raw();
        send(&mut stream, Kind::Request, false, 1, request).await;
        send(&mut stream, Kind::OutputCredit, false, 1, &[1, 0, 0, 0]).await;
        host.closed().await;
    }

    #[tokio::test]
    async fn events_arrive_in_order() {
        let (events, mut seen) = mpsc::unbounded_channel();
        let (app, _host) = pair(Methods {
            events,
            ..Methods::default()
        });
        for i in 0..3 {
            app.emit("changed", json!(i));
        }
        for i in 0..3 {
            let event = seen.recv().await.unwrap();
            assert_eq!((event.event.as_str(), event.data), ("changed", json!(i)));
        }
    }
}
