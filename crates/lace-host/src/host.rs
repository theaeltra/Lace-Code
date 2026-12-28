use std::future::Future;
use std::io;
use std::net::Ipv4Addr;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use lace_link::{Handler, Link, handshake};
use lace_proto::auth::Secret;
use lace_proto::control::{Command, Status};
use lace_proto::{
    Empty, ErrorCode, FsList, HostInfo, HostInfoResult, HostPing, HostReplace, HostShutdown,
    Method, PROTOCOL_VERSION, RpcError,
};
use serde_json::Value;
use tokio::net::{TcpStream, UnixListener, UnixStream};
use tokio::signal::unix::{SignalKind, signal};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use crate::paths::{Lock, Paths};
use crate::start::{RETRY, SETTLE};
use crate::{VERSION, control, files};

const IDLE: Duration = Duration::from_secs(10 * 60);

/// State shared by all connections. Normally there is one host per user. A
/// second one exists only while the app asks the user about ending an older
/// host, and does nothing else until then.
#[derive(Clone)]
pub struct Host(Arc<Shared>);

struct Shared {
    paths: Paths,
    lock: Mutex<Option<Lock>>,
    outdated: Mutex<Option<Status>>,
    links: watch::Sender<Vec<Link>>,
    stop: CancellationToken,
}

impl Host {
    pub fn new(paths: Paths, outdated: Option<Status>) -> Self {
        Self(Arc::new(Shared {
            paths,
            lock: Mutex::new(None),
            outdated: Mutex::new(outdated),
            links: watch::Sender::new(Vec::new()),
            stop: CancellationToken::new(),
        }))
    }

    /// Opens the control socket. The lock proves that no other host uses it.
    pub fn take_over(&self, lock: Lock) -> io::Result<()> {
        let paths = &self.0.paths;
        match std::fs::remove_file(&paths.socket) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => {}
        }
        let listener = UnixListener::bind(&paths.socket)?;
        *guard(&self.0.lock) = Some(lock);
        *guard(&self.0.outdated) = None;
        tokio::spawn(self.clone().serve_control(listener));
        Ok(())
    }

    /// Connects to the app that started this process, then serves until there
    /// is nothing left to do.
    pub async fn run(self, port: u16, secret: Secret) -> io::Result<()> {
        let mut terminate = signal(SignalKind::terminate())?;
        let mut interrupt = signal(SignalKind::interrupt())?;
        let result = match self.attach(port, &secret).await {
            Ok(()) => {
                tokio::task::spawn_blocking({
                    let host = self.clone();
                    move || host.clean_up()
                });
                tokio::select! {
                    () = self.0.stop.cancelled() => {}
                    () = self.idle() => {}
                    _ = terminate.recv() => {}
                    _ = interrupt.recv() => {}
                }
                Ok(())
            }
            Err(error) => Err(io::Error::other(format!(
                "cannot connect to the app: {error}"
            ))),
        };
        self.0.stop.cancel();
        let links = self.0.links.borrow().clone();
        for link in &links {
            link.close();
        }
        for link in &links {
            link.closed().await;
        }
        if guard(&self.0.lock).is_some() {
            let _ = std::fs::remove_file(&self.0.paths.socket);
        }
        result
    }

    fn clean_up(&self) {
        // The older host may still need its files.
        if guard(&self.0.lock).is_some() {
            let _ = self.0.paths.remove_other_versions();
        }
    }

    async fn attach(&self, port: u16, secret: &Secret) -> io::Result<()> {
        let stream = handshake::limited(async {
            let mut stream = TcpStream::connect((Ipv4Addr::LOCALHOST, port)).await?;
            stream.set_nodelay(true)?;
            handshake::as_host(&mut stream, secret).await?;
            Ok(stream)
        })
        .await?;
        let link = Link::start(stream, Methods(self.clone()));
        self.0.links.send_modify(|links| links.push(link.clone()));
        let host = self.clone();
        tokio::spawn(async move {
            link.closed().await;
            host.0
                .links
                .send_modify(|links| links.retain(Link::is_open));
        });
        Ok(())
    }

    /// Ends when nothing was connected for a while.
    async fn idle(&self) {
        let mut links = self.0.links.subscribe();
        loop {
            // The sender lives in `self`.
            let _ = links.wait_for(Vec::is_empty).await;
            let limit = if guard(&self.0.lock).is_some() {
                idle_limit()
            } else {
                Duration::ZERO
            };
            tokio::select! {
                _ = links.wait_for(|links| !links.is_empty()) => {}
                () = tokio::time::sleep(limit) => return,
            }
        }
    }

    async fn serve_control(self, listener: UnixListener) {
        loop {
            let accepted = tokio::select! {
                accepted = listener.accept() => accepted,
                () = self.0.stop.cancelled() => return,
            };
            match accepted {
                Ok((stream, _)) => drop(tokio::spawn(self.clone().answer_control(stream))),
                // Out of file descriptors. Do not spin.
                Err(_) => tokio::time::sleep(RETRY).await,
            }
        }
    }

    async fn answer_control(self, mut stream: UnixStream) -> io::Result<()> {
        match control::read_command(&mut stream).await? {
            Command::Status => control::write_line(&mut stream, &self.status()).await,
            Command::Attach { port, secret } => {
                let secret = Secret::from_hex(&secret).ok_or(io::ErrorKind::InvalidData)?;
                // Without an answer the caller knows that it failed.
                self.attach(port, &secret).await?;
                control::write_line(&mut stream, &self.status()).await
            }
            Command::Shutdown => {
                control::write_line(&mut stream, &self.status()).await?;
                self.0.stop.cancel();
                // Keeps the socket open until this process ends.
                std::future::pending().await
            }
        }
    }

    fn status(&self) -> Status {
        Status {
            protocol: PROTOCOL_VERSION,
            version: VERSION.into(),
            pid: std::process::id(),
            terminals: 0,
            agents: 0,
        }
    }

    async fn replace(&self) -> Result<Empty, RpcError> {
        if guard(&self.0.outdated).is_none() {
            return Ok(Empty {});
        }
        // It may have ended by itself, so only the lock decides.
        let _ = control::ask(&self.0.paths.socket, &Command::Shutdown).await;
        let deadline = Instant::now() + SETTLE;
        loop {
            if let Some(lock) = self.0.paths.try_lock()? {
                self.take_over(lock)?;
                self.clean_up();
                return Ok(Empty {});
            }
            if Instant::now() > deadline {
                return Err(RpcError::new(
                    ErrorCode::HostOutdated,
                    "the older host did not end",
                ));
            }
            tokio::time::sleep(RETRY).await;
        }
    }
}

fn guard<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn idle_limit() -> Duration {
    std::env::var("LACE_HOST_IDLE_MS")
        .ok()
        .and_then(|text| text.parse().ok())
        .map_or(IDLE, Duration::from_millis)
}

struct Methods(Host);

impl Handler for Methods {
    async fn handle(
        &self,
        method: String,
        params: Value,
        cancel: CancellationToken,
    ) -> Result<Value, RpcError> {
        let host = &self.0;
        match method.as_str() {
            HostInfo::NAME => {
                answer::<HostInfo, _>(params, |_| async {
                    Ok(HostInfoResult {
                        version: VERSION.into(),
                        pid: std::process::id(),
                        home: host.0.paths.home.clone().into(),
                        outdated: guard(&host.0.outdated).clone(),
                    })
                })
                .await
            }
            HostPing::NAME => answer::<HostPing, _>(params, |_| async { Ok(Empty {}) }).await,
            HostReplace::NAME => answer::<HostReplace, _>(params, |_| host.replace()).await,
            _ if guard(&host.0.outdated).is_some() => {
                Err(RpcError::new(ErrorCode::HostOutdated, method))
            }
            HostShutdown::NAME => {
                answer::<HostShutdown, _>(params, |_| async {
                    // The link still sends this answer before it closes.
                    host.0.stop.cancel();
                    Ok(Empty {})
                })
                .await
            }
            FsList::NAME => {
                answer::<FsList, _>(params, |params| {
                    let home = host.0.paths.home.clone();
                    blocking(move || files::list(&home, params.path.as_path(), &cancel))
                })
                .await
            }
            _ => Err(RpcError::new(ErrorCode::Unsupported, method)),
        }
    }
}

async fn answer<M: Method, F: Future<Output = Result<M::Output, RpcError>> + Send>(
    params: Value,
    work: impl FnOnce(M::Params) -> F + Send,
) -> Result<Value, RpcError> {
    let internal = |error: serde_json::Error| RpcError::new(ErrorCode::Internal, error.to_string());
    let output = work(serde_json::from_value(params).map_err(internal)?).await?;
    serde_json::to_value(output).map_err(internal)
}

async fn blocking<T: Send + 'static>(
    work: impl FnOnce() -> Result<T, RpcError> + Send + 'static,
) -> Result<T, RpcError> {
    tokio::task::spawn_blocking(work)
        .await
        .unwrap_or_else(|error| Err(RpcError::new(ErrorCode::Internal, error.to_string())))
}
