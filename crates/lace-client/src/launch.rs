use std::fmt;
use std::io;
use std::net::Ipv4Addr;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use lace_link::{Call, Handler, Link, handshake};
use lace_proto::auth::{Hello, Secret};
use lace_proto::{ErrorCode, Event, PROTOCOL_VERSION, RpcError};
use serde_json::Value;
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio::task::JoinSet;

use crate::HostBinary;

/// Any app on the phone can connect, so only a few may wait at a time.
const MAX_ATTEMPTS: usize = 8;

const SCRIPT: &str = include_str!("bootstrap.sh");

/// How far a start got.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Stage {
    /// Nothing from Termux arrived.
    Waiting,
    /// Termux asked for the host binary, but the host did not connect.
    Installing,
}

#[derive(Debug)]
pub enum LaunchError {
    Timeout(Stage),
    /// The host is genuine but speaks another protocol version.
    Protocol(u32),
    Io(io::Error),
}

impl fmt::Display for LaunchError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Timeout(Stage::Waiting) => f.write_str("nothing arrived from Termux"),
            Self::Timeout(Stage::Installing) => {
                f.write_str("Termux received the host, but it did not connect")
            }
            Self::Protocol(version) => write!(f, "the host uses protocol {version}"),
            Self::Io(error) => error.fmt(f),
        }
    }
}

impl std::error::Error for LaunchError {}

/// Time since [`Launch::accept`] began.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Timings {
    /// When the binary was sent. `None` if Termux already had it.
    pub installed: Option<Duration>,
    pub connected: Duration,
}

/// An authenticated connection. It closes when this is dropped.
pub struct Connection {
    pub link: Link,
    /// What the host reports by itself.
    pub events: UnboundedReceiver<Event>,
    pub timings: Timings,
}

/// The host only sends events. It has nothing to request from the app.
struct Events(UnboundedSender<Event>);

impl Handler for Events {
    async fn handle(&self, method: String, _: Value, _: Call) -> Result<Value, RpcError> {
        Err(RpcError::new(ErrorCode::Unsupported, method))
    }

    fn event(&self, event: Event) {
        let _ = self.0.send(event);
    }
}

impl Drop for Connection {
    fn drop(&mut self) {
        self.link.close();
    }
}

/// One attempt to start the host. The port, secret, and token are used once.
pub struct Launch {
    listener: TcpListener,
    port: u16,
    shared: Arc<Shared>,
}

struct Shared {
    host: Arc<HostBinary>,
    secret: Secret,
    token: Secret,
    token_used: AtomicBool,
}

enum Outcome {
    Installed,
    Connected { stream: TcpStream, version: u32 },
}

impl Launch {
    pub async fn bind(host: Arc<HostBinary>) -> io::Result<Self> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let port = listener.local_addr()?.port();
        let shared = Arc::new(Shared {
            host,
            secret: Secret::generate(),
            token: Secret::generate(),
            token_used: AtomicBool::new(false),
        });
        Ok(Self {
            listener,
            port,
            shared,
        })
    }

    /// The Bash script for Termux, to be passed on stdin. It contains the
    /// secret, so never log it.
    pub fn script(&self) -> String {
        SCRIPT
            .replace("@PORT@", &self.port.to_string())
            .replace("@SECRET@", &self.shared.secret.to_hex())
            .replace("@TOKEN@", &self.shared.token.to_hex())
            .replace("@VERSION@", &self.shared.host.version)
            .replace("@SHA256@", &self.shared.host.sha256)
    }

    /// Waits for the host. Connections that fail to authenticate are dropped
    /// and do not end the wait.
    pub async fn accept(self, timeout: Duration) -> Result<Connection, LaunchError> {
        let start = Instant::now();
        let deadline = tokio::time::sleep(timeout);
        tokio::pin!(deadline);
        let mut attempts = JoinSet::new();
        let mut installed = None;
        loop {
            tokio::select! {
                () = &mut deadline => {
                    let stage = match installed {
                        Some(_) => Stage::Installing,
                        None => Stage::Waiting,
                    };
                    return Err(LaunchError::Timeout(stage));
                }
                accepted = self.listener.accept(), if attempts.len() < MAX_ATTEMPTS => {
                    let (stream, _) = accepted.map_err(LaunchError::Io)?;
                    attempts.spawn(attempt(stream, self.shared.clone()));
                }
                Some(result) = attempts.join_next() => match result {
                    Ok(Ok(Outcome::Installed)) => installed = Some(start.elapsed()),
                    Ok(Ok(Outcome::Connected { version, .. })) if version != PROTOCOL_VERSION => {
                        return Err(LaunchError::Protocol(version));
                    }
                    Ok(Ok(Outcome::Connected { stream, .. })) => {
                        let timings = Timings { installed, connected: start.elapsed() };
                        let (sender, events) = unbounded_channel();
                        let link = Link::start(stream, Events(sender));
                        return Ok(Connection { link, events, timings });
                    }
                    Ok(Err(_)) | Err(_) => {}
                }
            }
        }
    }
}

async fn attempt(mut stream: TcpStream, shared: Arc<Shared>) -> io::Result<Outcome> {
    stream.set_nodelay(true)?;
    let version = handshake::limited(async {
        match handshake::read_hello(&mut stream).await? {
            Hello::Host { version, nonce } => {
                handshake::as_app(&mut stream, &shared.secret, version, nonce).await?;
                Ok(Some(version))
            }
            Hello::Boot { token } => {
                let valid = token.matches(&shared.token)
                    && !shared.token_used.swap(true, Ordering::Relaxed);
                valid
                    .then_some(None)
                    .ok_or_else(|| io::ErrorKind::PermissionDenied.into())
            }
        }
    })
    .await?;
    match version {
        Some(version) => Ok(Outcome::Connected { stream, version }),
        None => {
            // No short limit here. The caller's deadline covers it.
            stream.write_all(&shared.host.bytes).await?;
            stream.shutdown().await?;
            Ok(Outcome::Installed)
        }
    }
}

#[cfg(test)]
mod tests {
    use tokio::io::AsyncReadExt;

    use super::*;

    const LONG: Duration = Duration::from_secs(30);

    async fn launch() -> Launch {
        let host = HostBinary::new("test", b"program".to_vec()).unwrap();
        Launch::bind(Arc::new(host)).await.unwrap()
    }

    async fn connect(port: u16) -> TcpStream {
        TcpStream::connect((Ipv4Addr::LOCALHOST, port))
            .await
            .unwrap()
    }

    async fn boot(port: u16, token: &Secret) -> Vec<u8> {
        let mut stream = connect(port).await;
        let line = Hello::Boot {
            token: token.clone(),
        }
        .to_line();
        stream.write_all(line.as_bytes()).await.unwrap();
        let mut reply = Vec::new();
        let _ = stream.read_to_end(&mut reply).await;
        reply
    }

    #[tokio::test]
    async fn the_script_is_complete() {
        let launch = launch().await;
        let script = launch.script();
        assert!(!script.contains('@'), "a placeholder is left");
        assert!(script.contains(&launch.shared.secret.to_hex()));
    }

    #[tokio::test]
    async fn strangers_do_not_block_the_host() {
        let launch = launch().await;
        let (port, secret) = (launch.port, launch.shared.secret.clone());
        let waiting = tokio::spawn(launch.accept(LONG));

        // Fewer than the limit, and all silent.
        let mut silent = Vec::new();
        for _ in 0..MAX_ATTEMPTS - 1 {
            silent.push(connect(port).await);
        }
        let mut wrong = connect(port).await;
        assert!(
            handshake::as_host(&mut wrong, &Secret::generate())
                .await
                .is_err()
        );
        drop(wrong);

        let mut stream = connect(port).await;
        handshake::as_host(&mut stream, &secret).await.unwrap();
        let connection = waiting.await.unwrap().unwrap();
        assert!(connection.link.is_open());
        assert_eq!(connection.timings.installed, None);
        assert!(
            TcpStream::connect((Ipv4Addr::LOCALHOST, port))
                .await
                .is_err(),
            "still listening"
        );
    }

    #[tokio::test]
    async fn slow_strangers_are_dropped() {
        let launch = launch().await;
        let (port, secret) = (launch.port, launch.shared.secret.clone());
        let waiting = tokio::spawn(launch.accept(LONG));
        let mut silent = Vec::new();
        for _ in 0..MAX_ATTEMPTS {
            silent.push(connect(port).await);
        }
        let mut stream = connect(port).await;
        handshake::as_host(&mut stream, &secret).await.unwrap();
        let connection = waiting.await.unwrap().unwrap();
        assert!(connection.timings.connected >= handshake::TIMEOUT);
    }

    #[tokio::test]
    async fn the_binary_is_sent_once_and_only_for_the_token() {
        let launch = launch().await;
        let (port, token) = (launch.port, launch.shared.token.clone());
        let waiting = tokio::spawn(launch.accept(Duration::from_secs(1)));
        assert_eq!(boot(port, &Secret::generate()).await, b"");
        assert_eq!(boot(port, &token).await, b"program");
        assert_eq!(boot(port, &token).await, b"");
        assert!(matches!(
            waiting.await.unwrap(),
            Err(LaunchError::Timeout(Stage::Installing))
        ));
    }

    #[tokio::test]
    async fn silence_ends_with_a_timeout() {
        let launch = launch().await;
        let result = launch.accept(Duration::from_millis(50)).await;
        assert!(matches!(result, Err(LaunchError::Timeout(Stage::Waiting))));
    }
}
