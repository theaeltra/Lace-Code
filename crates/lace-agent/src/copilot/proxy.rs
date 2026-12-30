//! A way to the network for the engine.
//!
//! The engine is built for Linux and looks for the name servers in a file that Android does not
//! have. It accepts a proxy instead, so this one looks up the names. What passes through it is
//! encrypted between the engine and GitHub.

use std::io;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt, copy_bidirectional};
use tokio::net::{TcpListener, TcpStream};
use tokio::task::AbortHandle;
use tokio::time::timeout;

const MAX_HEAD: usize = 8 << 10;
const ASKING: Duration = Duration::from_secs(10);
const CONNECT: Duration = Duration::from_secs(20);

pub struct Proxy {
    pub port: u16,
    task: AbortHandle,
}

impl Proxy {
    pub async fn open() -> io::Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let port = listener.local_addr()?.port();
        let task = tokio::spawn(async move {
            loop {
                match listener.accept().await {
                    Ok((client, _)) => drop(tokio::spawn(serve(client))),
                    Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
                }
            }
        });
        Ok(Self {
            port,
            task: task.abort_handle(),
        })
    }
}

impl Drop for Proxy {
    fn drop(&mut self) {
        self.task.abort();
    }
}

async fn serve(mut client: TcpStream) -> io::Result<()> {
    let head = timeout(ASKING, head(&mut client)).await??;
    let Some((host, port)) = target(&head) else {
        return refuse(&mut client, "403 Forbidden").await;
    };
    match timeout(CONNECT, TcpStream::connect((&*host, port))).await {
        Ok(Ok(mut server)) => {
            client.write_all(b"HTTP/1.1 200 OK\r\n\r\n").await?;
            copy_bidirectional(&mut client, &mut server).await?;
            Ok(())
        }
        _ => refuse(&mut client, "502 Bad Gateway").await,
    }
}

async fn head(client: &mut TcpStream) -> io::Result<Vec<u8>> {
    let mut head = Vec::new();
    while !head.ends_with(b"\r\n\r\n") {
        if head.len() == MAX_HEAD {
            return Err(io::ErrorKind::InvalidData.into());
        }
        head.push(client.read_u8().await?);
    }
    Ok(head)
}

async fn refuse(client: &mut TcpStream, status: &str) -> io::Result<()> {
    let answer = format!("HTTP/1.1 {status}\r\ncontent-length: 0\r\nconnection: close\r\n\r\n");
    client.write_all(answer.as_bytes()).await
}

/// Every app on the phone can reach this port, so it leads only to where Copilot is.
fn target(head: &[u8]) -> Option<(String, u16)> {
    let line = std::str::from_utf8(head).ok()?.lines().next()?;
    let (host, port) = line
        .strip_prefix("CONNECT ")?
        .split(' ')
        .next()?
        .rsplit_once(':')?;
    let host = host.to_ascii_lowercase();
    let is_known = host == "github.com"
        || [".github.com", ".githubcopilot.com", ".ghe.com"]
            .iter()
            .any(|end| host.ends_with(end));
    (is_known && port == "443").then_some((host, 443))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn it_leads_only_to_github() {
        let open = |line: &str| target(format!("{line}\r\nhost: x\r\n\r\n").as_bytes());
        for host in [
            "api.github.com",
            "api.enterprise.githubcopilot.com",
            "github.com",
            "Mine.GHE.com",
        ] {
            let line = format!("CONNECT {host}:443 HTTP/1.1");
            assert_eq!(open(&line), Some((host.to_lowercase(), 443)));
        }
        for line in [
            "CONNECT example.com:443 HTTP/1.1",
            "CONNECT evilgithub.com:443 HTTP/1.1",
            "CONNECT api.github.com:22 HTTP/1.1",
            "CONNECT 127.0.0.1:443 HTTP/1.1",
            "CONNECT api.github.com HTTP/1.1",
            "GET http://api.github.com/ HTTP/1.1",
            "",
        ] {
            assert_eq!(open(line), None, "{line}");
        }
    }

    #[tokio::test]
    async fn others_are_turned_away() {
        let proxy = Proxy::open().await.unwrap();
        let mut client = TcpStream::connect(("127.0.0.1", proxy.port)).await.unwrap();
        client
            .write_all(b"CONNECT example.com:443 HTTP/1.1\r\n\r\n")
            .await
            .unwrap();
        let mut answer = String::new();
        client.read_to_string(&mut answer).await.unwrap();
        assert!(answer.starts_with("HTTP/1.1 403"), "{answer}");
    }
}
