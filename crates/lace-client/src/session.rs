use std::collections::HashMap;
use std::io;
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::time::Duration;

use lace_link::{Exchange, Link, Output, Sender};
use lace_proto::{ErrorCode, RpcError};
use serde::Serialize;
use serde_json::Value;
use tokio::runtime::Handle;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio_util::sync::CancellationToken;

use crate::{HostBinary, Launch, LaunchError, ServerBinaries, Stage};

/// What the app reads, in order, from [`Session::next`].
#[derive(Serialize, PartialEq, Debug)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Event {
    Connected {
        /// Milliseconds since the session started. Missing if Termux already
        /// had the host.
        #[serde(skip_serializing_if = "Option::is_none")]
        installed_ms: Option<u64>,
        connected_ms: u64,
    },
    /// The host never connected. Nothing follows.
    Failed {
        reason: Reason,
        message: String,
    },
    Result {
        id: i64,
        value: Value,
    },
    Error {
        id: i64,
        error: RpcError,
    },
    /// Something the host reports by itself, such as changed files.
    Host {
        event: String,
        data: Value,
    },
    /// The connection ended. Requests without an answer will not get one.
    Closed,
}

#[derive(Serialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Reason {
    NothingArrived,
    HostDidNotConnect,
    Protocol,
    Io,
}

impl From<&LaunchError> for Reason {
    fn from(error: &LaunchError) -> Self {
        match error {
            LaunchError::Timeout(Stage::Waiting) => Self::NothingArrived,
            LaunchError::Timeout(Stage::Installing) => Self::HostDidNotConnect,
            LaunchError::Protocol(_) => Self::Protocol,
            LaunchError::Io(_) => Self::Io,
        }
    }
}

/// One start of the host and the connection that follows, for callers outside
/// async Rust: requests return at once and answers arrive as events.
pub struct Session {
    script: String,
    port: u16,
    runtime: Handle,
    link: Arc<OnceLock<Link>>,
    pending: Arc<Mutex<HashMap<i64, CancellationToken>>>,
    streams: Mutex<HashMap<i64, Arc<Streams>>>,
    sender: UnboundedSender<Event>,
    events: tokio::sync::Mutex<UnboundedReceiver<Event>>,
    stop: CancellationToken,
}

/// The bytes that belong to one request.
struct Streams {
    input: Sender,
    output: tokio::sync::Mutex<Output>,
}

impl Session {
    pub async fn start(host: Arc<HostBinary>, timeout: Duration) -> io::Result<Self> {
        Ok(Self::wait(Launch::bind(host).await?, timeout))
    }

    /// See [`Launch::bind_for_server`].
    pub async fn start_for_server(hosts: ServerBinaries, timeout: Duration) -> io::Result<Self> {
        Ok(Self::wait(Launch::bind_for_server(hosts).await?, timeout))
    }

    fn wait(launch: Launch, timeout: Duration) -> Self {
        let (script, port) = (launch.script(), launch.port());
        let (sender, events) = unbounded_channel();
        let link = Arc::new(OnceLock::new());
        let stop = CancellationToken::new();
        tokio::spawn(run(
            launch,
            timeout,
            link.clone(),
            sender.clone(),
            stop.clone(),
        ));
        Self {
            script,
            port,
            runtime: Handle::current(),
            link,
            pending: Arc::default(),
            streams: Mutex::default(),
            sender,
            events: tokio::sync::Mutex::new(events),
            stop,
        }
    }

    /// See [`Launch::script`]. It contains the secret, so never log it.
    pub fn script(&self) -> &str {
        &self.script
    }

    /// See [`Launch::port`].
    pub fn port(&self) -> u16 {
        self.port
    }

    /// The answer arrives as an event with the same `id`, which must be unique
    /// within the session.
    pub fn request(&self, id: i64, method: String, params: Value) {
        let link = self.link.get().cloned();
        self.answer(id, async move {
            link.ok_or_else(not_connected)?
                .request(&method, params)
                .await
        });
    }

    /// Like [`Session::request`], for a method that takes or gives raw bytes.
    /// Always [`Session::cancel`] it in the end, also after the answer, to let
    /// go of the streams.
    pub fn open(&self, id: i64, method: &str, params: Value) {
        let link = self.link.get().ok_or_else(not_connected);
        let answer = link
            .and_then(|link| link.open(method, params))
            .map(|exchange| {
                let Exchange {
                    input,
                    output,
                    answer,
                } = exchange;
                let output = tokio::sync::Mutex::new(output);
                lock(&self.streams).insert(id, Arc::new(Streams { input, output }));
                answer
            });
        self.answer(id, async move { answer?.wait().await });
    }

    /// Sends input and waits while the host is behind. `false` once the
    /// request ended. The answer tells why.
    pub async fn push(&self, id: i64, bytes: &[u8]) -> bool {
        match self.streams(id) {
            Some(streams) => streams.input.send(bytes).await.is_ok(),
            None => false,
        }
    }

    /// The input is complete. Without this the host never accepts it.
    pub fn finish(&self, id: i64) {
        if let Some(streams) = self.streams(id) {
            streams.input.finish();
        }
    }

    /// Waits for output. `None` at the end, when only the answer tells whether
    /// the output is complete.
    pub async fn pull(&self, id: i64) -> Option<Vec<u8>> {
        let streams = self.streams(id)?;
        let mut output = streams.output.lock().await;
        output.next().await
    }

    fn streams(&self, id: i64) -> Option<Arc<Streams>> {
        lock(&self.streams).get(&id).cloned()
    }

    fn answer(
        &self,
        id: i64,
        work: impl Future<Output = Result<Value, RpcError>> + Send + 'static,
    ) {
        let cancel = self.stop.child_token();
        lock(&self.pending).insert(id, cancel.clone());
        let pending = self.pending.clone();
        let sender = self.sender.clone();
        self.runtime.spawn(async move {
            let result = tokio::select! {
                result = work => result,
                () = cancel.cancelled() => Err(RpcError::new(ErrorCode::Cancelled, "cancelled")),
            };
            lock(&pending).remove(&id);
            let _ = sender.send(match result {
                Ok(value) => Event::Result { id, value },
                Err(error) => Event::Error { id, error },
            });
        });
    }

    pub fn cancel(&self, id: i64) {
        if let Some(cancel) = lock(&self.pending).get(&id) {
            cancel.cancel();
        }
        lock(&self.streams).remove(&id);
    }

    /// Waits for the next event. `None` once the session was closed.
    pub async fn next(&self) -> Option<Event> {
        let mut events = self.events.lock().await;
        tokio::select! {
            biased;
            () = self.stop.cancelled() => None,
            event = events.recv() => event,
        }
    }

    /// Ends the wait or the connection. The host keeps running.
    pub fn close(&self) {
        self.stop.cancel();
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.close();
    }
}

async fn run(
    launch: Launch,
    timeout: Duration,
    link: Arc<OnceLock<Link>>,
    sender: UnboundedSender<Event>,
    stop: CancellationToken,
) {
    let accepted = tokio::select! {
        accepted = launch.accept(timeout) => accepted,
        () = stop.cancelled() => return,
    };
    let mut connection = match accepted {
        Ok(connection) => connection,
        Err(error) => {
            let _ = sender.send(Event::Failed {
                reason: Reason::from(&error),
                message: error.to_string(),
            });
            return;
        }
    };
    let _ = link.set(connection.link.clone());
    let _ = sender.send(Event::Connected {
        installed_ms: connection.timings.installed.map(millis),
        connected_ms: millis(connection.timings.connected),
    });
    loop {
        tokio::select! {
            () = stop.cancelled() => return,
            event = connection.events.recv() => {
                let last = event.is_none();
                let _ = sender.send(match event {
                    Some(event) => Event::Host { event: event.event, data: event.data },
                    None => Event::Closed,
                });
                if last {
                    return;
                }
            }
        }
    }
}

fn not_connected() -> RpcError {
    RpcError::new(ErrorCode::Disconnected, "not connected yet")
}

fn millis(duration: Duration) -> u64 {
    duration.as_millis().try_into().unwrap_or(u64::MAX)
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    async fn session(timeout: Duration) -> Session {
        let host = HostBinary::new("test", b"program".to_vec()).unwrap();
        Session::start(Arc::new(host), timeout).await.unwrap()
    }

    #[tokio::test]
    async fn a_failed_start_is_reported_with_its_reason() {
        let session = session(Duration::from_millis(50)).await;
        let event = session.next().await.unwrap();
        let json = serde_json::to_value(event).unwrap();
        assert_eq!(json["type"], "failed");
        assert_eq!(json["reason"], "nothing_arrived");
    }

    #[tokio::test]
    async fn requests_before_the_connection_fail_at_once() {
        let session = session(Duration::from_secs(30)).await;
        session.request(7, "host.ping".into(), json!({}));
        let json = serde_json::to_value(session.next().await.unwrap()).unwrap();
        assert_eq!(json["type"], "error");
        assert_eq!(json["id"], 7);
        assert_eq!(json["error"]["code"], "disconnected");
    }

    #[tokio::test]
    async fn closing_wakes_the_reader() {
        let session = Arc::new(session(Duration::from_secs(30)).await);
        let reader = tokio::spawn({
            let session = session.clone();
            async move { session.next().await }
        });
        tokio::task::yield_now().await;
        session.close();
        assert_eq!(reader.await.unwrap(), None);
    }
}
