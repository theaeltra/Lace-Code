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

const RUN: &str = r#"exec "$bin" connect <<<"$port $secret""#;

/// The login shell gives the host and its terminals the user's `PATH`, which
/// ssh does not set up for a command. It must not read the rest of stdin.
const RUN_ON_SERVER: &str =
    r#"exec bash -lc 'exec "$0" start <&3 3<&-' "$bin" </dev/null 3<<<"$port $secret""#;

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
    secret: Secret,
    offers: Vec<Offer>,
    on_server: bool,
}

/// A program that whoever knows the token can fetch once.
struct Offer {
    host: Arc<HostBinary>,
    token: Secret,
    used: AtomicBool,
}

impl Offer {
    fn new(host: Arc<HostBinary>) -> Self {
        Self {
            host,
            token: Secret::generate(),
            used: AtomicBool::new(false),
        }
    }

    fn variables(&self) -> String {
        format!("token={} sha256={}", self.token.to_hex(), self.host.sha256)
    }
}

/// The host for the systems a server can have. Both have the same version.
pub struct ServerBinaries {
    pub x86_64: Arc<HostBinary>,
    pub aarch64: Arc<HostBinary>,
}

enum Outcome {
    Installed,
    Connected { stream: TcpStream, version: u32 },
}

impl Launch {
    /// A start in Termux.
    pub async fn bind(host: Arc<HostBinary>) -> io::Result<Self> {
        Self::offer(vec![Offer::new(host)], false).await
    }

    /// A start on a server that reaches [`Launch::port`] through a tunnel. The
    /// script expects the server's end of the tunnel in `LACE_PORT`.
    pub async fn bind_for_server(hosts: ServerBinaries) -> io::Result<Self> {
        let offers = vec![Offer::new(hosts.x86_64), Offer::new(hosts.aarch64)];
        Self::offer(offers, true).await
    }

    async fn offer(offers: Vec<Offer>, on_server: bool) -> io::Result<Self> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let port = listener.local_addr()?.port();
        let shared = Arc::new(Shared {
            secret: Secret::generate(),
            offers,
            on_server,
        });
        Ok(Self {
            listener,
            port,
            shared,
        })
    }

    /// Where the app waits for the host, on the loopback address.
    pub fn port(&self) -> u16 {
        self.port
    }

    /// The Bash script that starts the host, to be passed on stdin. It
    /// contains the secret, so never log it.
    pub fn script(&self) -> String {
        let offers = &self.shared.offers;
        let (port, program, run) = if self.shared.on_server {
            let program = format!(
                r#"case "$(uname -s) $(uname -m)" in
    "Linux x86_64") {} ;;
    "Linux aarch64" | "Linux arm64") {} ;;
    *)
      echo "lace: Lace Code does not run on $(uname -s) $(uname -m)" >&2
      exit 23
      ;;
  esac"#,
                offers[0].variables(),
                offers[1].variables(),
            );
            ("$LACE_PORT".into(), program, RUN_ON_SERVER)
        } else {
            (self.port.to_string(), offers[0].variables(), RUN)
        };
        SCRIPT
            .replace("@PORT@", &port)
            .replace("@SECRET@", &self.shared.secret.to_hex())
            .replace("@VERSION@", &offers[0].host.version)
            .replace("@PROGRAM@", &program)
            .replace("@RUN@", run)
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
    let (version, offer) = handshake::limited(async {
        match handshake::read_hello(&mut stream).await? {
            Hello::Host { version, nonce } => {
                handshake::as_app(&mut stream, &shared.secret, version, nonce).await?;
                Ok((version, None))
            }
            Hello::Boot { token } => {
                let offer = shared.offers.iter().find(|offer| {
                    token.matches(&offer.token) && !offer.used.swap(true, Ordering::Relaxed)
                });
                offer
                    .map(|offer| (0, Some(offer)))
                    .ok_or_else(|| io::ErrorKind::PermissionDenied.into())
            }
        }
    })
    .await?;
    match offer {
        None => Ok(Outcome::Connected { stream, version }),
        Some(offer) => {
            // No short limit here. The caller's deadline covers it.
            stream.write_all(&offer.host.bytes).await?;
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
    async fn a_server_gets_the_program_for_its_system() {
        let host = |bytes: &[u8]| Arc::new(HostBinary::new("test", bytes.to_vec()).unwrap());
        let launch = Launch::bind_for_server(ServerBinaries {
            x86_64: host(b"intel"),
            aarch64: host(b"arm"),
        })
        .await
        .unwrap();
        let script = launch.script();
        assert!(!script.contains('@'), "a placeholder is left");
        assert!(!script.contains(&launch.port.to_string()));

        let port = launch.port;
        let [intel, arm] = [0, 1].map(|index: usize| launch.shared.offers[index].token.clone());
        let waiting = tokio::spawn(launch.accept(Duration::from_secs(1)));
        assert_eq!(boot(port, &arm).await, b"arm");
        assert_eq!(boot(port, &arm).await, b"");
        assert_eq!(boot(port, &intel).await, b"intel");
        assert!(waiting.await.unwrap().is_err());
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
        let (port, token) = (launch.port, launch.shared.offers[0].token.clone());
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
