//! The host's Unix socket. New processes use it to reach the running host.

use std::io;
use std::path::Path;
use std::time::Duration;

use lace_proto::control::{Command, Status};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::UnixStream;

const MAX_LINE: u64 = 4096;

/// Longer than a handshake, because `attach` answers after it.
const TIMEOUT: Duration = Duration::from_secs(8);

/// Sends one command. For [`Command::Shutdown`] this returns when the host has
/// ended.
pub async fn ask(socket: &Path, command: &Command) -> io::Result<Status> {
    let work = async {
        let mut stream = UnixStream::connect(socket).await?;
        write_line(&mut stream, command).await?;
        let mut stream = BufReader::new(stream);
        let mut line = String::new();
        (&mut stream).take(MAX_LINE).read_line(&mut line).await?;
        if line.is_empty() {
            return Err(io::Error::other("the running host refused"));
        }
        let status = serde_json::from_str(&line)?;
        if matches!(command, Command::Shutdown) {
            // Ends with an error when the host is killed, which is fine too.
            let _ = stream.read_to_end(&mut Vec::new()).await;
        }
        Ok(status)
    };
    tokio::time::timeout(TIMEOUT, work)
        .await
        .unwrap_or_else(|_| Err(io::Error::other("the running host does not answer")))
}

pub async fn read_command(stream: &mut UnixStream) -> io::Result<Command> {
    let mut line = String::new();
    let mut stream = BufReader::new(stream).take(MAX_LINE);
    tokio::time::timeout(TIMEOUT, stream.read_line(&mut line)).await??;
    Ok(serde_json::from_str(&line)?)
}

pub async fn write_line(
    stream: &mut UnixStream,
    message: &impl serde::Serialize,
) -> io::Result<()> {
    let mut line = serde_json::to_vec(message)?;
    line.push(b'\n');
    stream.write_all(&line).await
}
