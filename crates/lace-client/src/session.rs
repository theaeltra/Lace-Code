use std::collections::HashMap;
use std::io;
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::time::Duration;

use lace_link::Link;
use lace_proto::{ErrorCode, RpcError};
use serde::Serialize;
use serde_json::Value;
use tokio::runtime::Handle;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio_util::sync::CancellationToken;

use crate::{HostBinary, Launch, LaunchError, Stage};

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
    runtime: Handle,
    link: Arc<OnceLock<Link>>,
    pending: Arc<Mutex<HashMap<i64, CancellationToken>>>,
    sender: UnboundedSender<Event>,
    events: tokio::sync::Mutex<UnboundedReceiver<Event>>,
    stop: CancellationToken,
}

impl Session {
    pub async fn start(host: Arc<HostBinary>, timeout: Duration) -> io::Result<Self> {
        let launch = Launch::bind(host).await?;
        let script = launch.script();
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
        Ok(Self {
            script,
            runtime: Handle::current(),
            link,
            pending: Arc::default(),
            sender,
            events: tokio::sync::Mutex::new(events),
            stop,
        })
    }

    /// See [`Launch::script`]. It contains the secret, so never log it.
    pub fn script(&self) -> &str {
        &self.script
    }

    /// The answer arrives as an event with the same `id`, which must be unique
    /// within the session.
    pub fn request(&self, id: i64, method: String, params: Value) {
        let cancel = self.stop.child_token();
        lock(&self.pending).insert(id, cancel.clone());
        let link = self.link.get().cloned();
        let pending = self.pending.clone();
        let sender = self.sender.clone();
        self.runtime.spawn(async move {
            let result = match link {
                Some(link) => tokio::select! {
                    result = link.request(&method, params) => result,
                    () = cancel.cancelled() => {
                        Err(RpcError::new(ErrorCode::Cancelled, "cancelled"))
                    }
                },
                None => Err(RpcError::new(ErrorCode::Disconnected, "not connected yet")),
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
    let connection = match accepted {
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
    tokio::select! {
        () = connection.link.closed() => {
            let _ = sender.send(Event::Closed);
        }
        () = stop.cancelled() => {}
    }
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
