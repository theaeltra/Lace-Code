use std::io;
use std::time::{Duration, Instant};

use lace_proto::PROTOCOL_VERSION;
use lace_proto::auth::Secret;
use lace_proto::control::Command;

use crate::host::Host;
use crate::paths::Paths;
use crate::{VERSION, control};

/// How long a host may take between locking and answering, or ending.
pub const SETTLE: Duration = Duration::from_secs(5);
pub const RETRY: Duration = Duration::from_millis(50);

/// Becomes the host, or passes the app's port to the one that runs.
pub async fn connect() -> io::Result<()> {
    let (port, secret) = read_target()?;
    let paths = Paths::find()?;
    paths.create()?;
    let deadline = Instant::now() + SETTLE;
    loop {
        if let Some(lock) = paths.try_lock()? {
            let host = Host::new(paths, None);
            host.take_over(lock)?;
            return host.run(port, secret).await;
        }
        match control::ask(&paths.socket, &Command::Status).await {
            Ok(status)
                if status.protocol == PROTOCOL_VERSION
                    && (status.version == VERSION || status.is_busy()) =>
            {
                let attach = Command::Attach {
                    port,
                    secret: secret.to_hex(),
                };
                return control::ask(&paths.socket, &attach).await.map(drop);
            }
            Ok(status) if status.is_busy() => {
                return Host::new(paths, Some(status)).run(port, secret).await;
            }
            // Nothing is lost by ending it.
            Ok(_) => drop(control::ask(&paths.socket, &Command::Shutdown).await),
            Err(error) if Instant::now() > deadline => return Err(error),
            // It is starting or ending right now.
            Err(_) => tokio::time::sleep(RETRY).await,
        }
    }
}

fn read_target() -> io::Result<(u16, Secret)> {
    let mut line = String::new();
    io::stdin().read_line(&mut line)?;
    line.trim_end()
        .split_once(' ')
        .and_then(|(port, secret)| Some((port.parse().ok()?, Secret::from_hex(secret)?)))
        .ok_or_else(|| io::Error::other("expected a port and a secret on stdin"))
}
