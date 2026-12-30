use std::fs::File;
use std::io;
use std::process::Stdio;
use std::time::{Duration, Instant};

use lace_proto::PROTOCOL_VERSION;
use lace_proto::auth::Secret;
use lace_proto::control::Command;
use rustix::process::setsid;
use rustix::stdio::{dup2_stderr, dup2_stdout};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

use crate::host::Host;
use crate::paths::Paths;
use crate::{VERSION, control};

/// How long a host may take between locking and answering, or ending.
pub const SETTLE: Duration = Duration::from_secs(5);
pub const RETRY: Duration = Duration::from_millis(50);

const CONNECTED: &str = "connected";

/// Like [`connect`], in a process that outlives the SSH session it comes from.
/// Ends as soon as that process has reached the app.
pub async fn start() -> io::Result<()> {
    let mut target = String::new();
    io::stdin().read_line(&mut target)?;
    let mut command = tokio::process::Command::new(std::env::current_exe()?);
    command
        .arg("serve")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    // SAFETY: only a system call that is allowed between fork and exec.
    unsafe {
        command.pre_exec(|| {
            setsid()?;
            Ok(())
        });
    }
    let mut child = command.spawn()?;
    let (Some(mut stdin), Some(stdout), Some(mut stderr)) =
        (child.stdin.take(), child.stdout.take(), child.stderr.take())
    else {
        return Err(io::Error::other("no pipes"));
    };
    stdin.write_all(target.as_bytes()).await?;
    drop(stdin);
    let mut line = String::new();
    BufReader::new(stdout).read_line(&mut line).await?;
    // Without the line it has passed the port on, or failed.
    if line.trim_end() == CONNECTED || child.wait().await?.success() {
        return Ok(());
    }
    let mut problem = String::new();
    stderr.read_to_string(&mut problem).await?;
    let problem = problem.trim().trim_start_matches("lace-host: ");
    Err(io::Error::other(problem.to_string()))
}

/// The process of [`start`].
pub async fn serve() -> io::Result<()> {
    connect_then(|| {
        println!("{CONNECTED}");
        // Nobody reads the pipes from here on.
        let nowhere = File::options().write(true).open("/dev/null")?;
        dup2_stdout(&nowhere)?;
        dup2_stderr(&nowhere)?;
        Ok(())
    })
    .await
}

/// Becomes the host, or passes the app's port to the one that runs.
pub async fn connect() -> io::Result<()> {
    connect_then(|| Ok(())).await
}

async fn connect_then(connected: impl FnOnce() -> io::Result<()>) -> io::Result<()> {
    let (port, secret) = read_target()?;
    let paths = Paths::find()?;
    paths.create()?;
    let deadline = Instant::now() + SETTLE;
    loop {
        if let Some(lock) = paths.try_lock()? {
            let host = Host::new(paths, None);
            host.take_over(lock)?;
            return host.run(port, secret, connected).await;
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
                let host = Host::new(paths, Some(status));
                return host.run(port, secret, connected).await;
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
