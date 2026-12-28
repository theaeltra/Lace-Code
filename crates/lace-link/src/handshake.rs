//! The authentication steps from `docs/PROTOCOL.md`.
//!
//! Errors: `TimedOut` when the other side is slow, `PermissionDenied` when it
//! does not know the secret, `InvalidData` when it speaks something else.

use std::future::Future;
use std::io;
use std::time::Duration;

use lace_proto::PROTOCOL_VERSION;
use lace_proto::auth::{
    AppProof, Challenge, Hello, HostProof, MAX_LINE, Nonce, Secret, Side, random,
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

/// Limit for the whole handshake.
pub const TIMEOUT: Duration = Duration::from_secs(5);

pub async fn limited<T>(work: impl Future<Output = io::Result<T>>) -> io::Result<T> {
    tokio::time::timeout(TIMEOUT, work)
        .await
        .unwrap_or_else(|_| Err(io::ErrorKind::TimedOut.into()))
}

/// Proves both sides from the host's end. Run it inside [`limited`].
pub async fn as_host(
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    secret: &Secret,
) -> io::Result<()> {
    let host_nonce = random();
    let hello = Hello::Host {
        version: PROTOCOL_VERSION,
        nonce: host_nonce,
    };
    stream.write_all(hello.to_line().as_bytes()).await?;
    let app = AppProof::parse(&read_line(stream).await?).ok_or_else(malformed)?;
    let challenge = Challenge {
        version: PROTOCOL_VERSION,
        host_nonce,
        app_nonce: app.nonce,
    };
    if !challenge.verify(secret, Side::App, &app.proof) {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    let proof = HostProof(challenge.sign(secret, Side::Host));
    stream.write_all(proof.to_line().as_bytes()).await
}

/// Reads the first line on a connection to the app.
pub async fn read_hello(stream: &mut (impl AsyncRead + Unpin)) -> io::Result<Hello> {
    Hello::parse(&read_line(stream).await?).ok_or_else(malformed)
}

/// Continues after [`Hello::Host`]. The version is only trustworthy once this
/// succeeds, so compare it afterwards.
pub async fn as_app(
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    secret: &Secret,
    version: u32,
    host_nonce: Nonce,
) -> io::Result<()> {
    let challenge = Challenge {
        version,
        host_nonce,
        app_nonce: random(),
    };
    let proof = AppProof {
        nonce: challenge.app_nonce,
        proof: challenge.sign(secret, Side::App),
    };
    stream.write_all(proof.to_line().as_bytes()).await?;
    let host = HostProof::parse(&read_line(stream).await?).ok_or_else(malformed)?;
    if !challenge.verify(secret, Side::Host, &host.0) {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    Ok(())
}

fn malformed() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

/// Reads byte by byte, because frames follow the last line and must stay in the
/// stream.
async fn read_line(stream: &mut (impl AsyncRead + Unpin)) -> io::Result<String> {
    let mut line = Vec::new();
    loop {
        match stream.read_u8().await? {
            b'\n' => return String::from_utf8(line).map_err(|_| malformed()),
            _ if line.len() + 1 >= MAX_LINE => return Err(malformed()),
            byte => line.push(byte),
        }
    }
}

#[cfg(test)]
mod tests {
    use tokio::io::duplex;

    use super::*;

    async fn app(
        stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
        secret: &Secret,
    ) -> io::Result<()> {
        match read_hello(stream).await? {
            Hello::Host { version, nonce } => as_app(stream, secret, version, nonce).await,
            Hello::Boot { .. } => Err(malformed()),
        }
    }

    #[tokio::test]
    async fn both_sides_accept_the_same_secret() {
        let secret = Secret::generate();
        let (mut a, mut b) = duplex(1024);
        let (host, app) = tokio::join!(as_host(&mut a, &secret), app(&mut b, &secret));
        host.unwrap();
        app.unwrap();
        a.write_all(b"x").await.unwrap();
        assert_eq!(b.read_u8().await.unwrap(), b'x', "nothing was read ahead");
    }

    #[tokio::test]
    async fn host_refuses_an_app_with_another_secret() {
        let (mut a, mut b) = duplex(1024);
        let (ours, theirs) = (Secret::generate(), Secret::generate());
        let host = async {
            let result = as_host(&mut a, &ours).await;
            drop(a);
            result
        };
        let (host, app) = tokio::join!(host, app(&mut b, &theirs));
        assert_eq!(host.unwrap_err().kind(), io::ErrorKind::PermissionDenied);
        assert_eq!(app.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
    }

    #[tokio::test]
    async fn app_refuses_a_host_that_guesses_or_reflects() {
        let secret = Secret::generate();
        let (mut a, mut b) = duplex(1024);
        let fake = async {
            let hello = Hello::Host {
                version: PROTOCOL_VERSION,
                nonce: random(),
            };
            a.write_all(hello.to_line().as_bytes()).await.unwrap();
            let app = AppProof::parse(&read_line(&mut a).await.unwrap()).unwrap();
            a.write_all(HostProof(app.proof).to_line().as_bytes())
                .await
                .unwrap();
        };
        let ((), app) = tokio::join!(fake, app(&mut b, &secret));
        assert_eq!(app.unwrap_err().kind(), io::ErrorKind::PermissionDenied);
    }

    #[tokio::test]
    async fn long_and_foreign_lines_are_rejected() {
        for text in ["GET / HTTP/1.1\r\n".to_string(), "x".repeat(MAX_LINE)] {
            let (mut a, mut b) = duplex(1024);
            a.write_all(text.as_bytes()).await.unwrap();
            assert_eq!(
                read_hello(&mut b).await.unwrap_err().kind(),
                io::ErrorKind::InvalidData
            );
        }
    }

    #[tokio::test(start_paused = true)]
    async fn silence_times_out() {
        let (_a, mut b) = duplex(1024);
        let error = limited(read_hello(&mut b)).await.unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    }
}
