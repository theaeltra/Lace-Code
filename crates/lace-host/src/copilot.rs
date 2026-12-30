//! The engine of GitHub Copilot, which the user installs when he wants it.

use std::time::Duration;

use lace_agent::copilot::{Install, Trouble};
use lace_agent::http::Http;
use lace_link::Sender;
use lace_proto::{CopilotProgress, CopilotStateResult, ErrorCode, RpcError};
use tokio::sync::watch;
use tokio::time::sleep;
use tokio_util::sync::CancellationToken;

use crate::paths::Paths;

const PAUSE: Duration = Duration::from_millis(200);

pub fn state(paths: &Paths) -> CopilotStateResult {
    CopilotStateResult {
        supported: Install::is_supported(),
        installed: Install::new(paths.copilot()).is_installed(),
        download: Install::download_size(),
    }
}

pub async fn install(
    paths: &Paths,
    output: &Sender,
    cancel: &CancellationToken,
) -> Result<CopilotStateResult, RpcError> {
    if !Install::is_supported() {
        let detail = "Copilot's engine does not exist for this system.";
        return Err(RpcError::new(ErrorCode::Unsupported, detail));
    }
    let install = Install::new(paths.copilot());
    let (http, done) = (Http::new(), watch::Sender::new(0));
    tokio::select! {
        result = install.install(&http, &done) => result.map_err(refused)?,
        result = report(done.subscribe(), output) => return Err(result),
        () = cancel.cancelled() => {
            return Err(RpcError::new(ErrorCode::Cancelled, "The download was stopped."));
        }
    }
    Ok(state(paths))
}

pub fn remove(paths: &Paths) -> Result<CopilotStateResult, RpcError> {
    Install::new(paths.copilot()).remove().map_err(refused)?;
    Ok(state(paths))
}

/// Tells how far it is until the app stops listening.
async fn report(mut done: watch::Receiver<u64>, output: &Sender) -> RpcError {
    loop {
        let progress = CopilotProgress {
            done: *done.borrow_and_update(),
            total: Install::download_size(),
        };
        let line = serde_json::to_string(&progress).expect("two numbers") + "\n";
        if let Err(error) = output.send(line.as_bytes()).await {
            return error;
        }
        sleep(PAUSE).await;
        if done.changed().await.is_err() {
            // The work has ended, and its result comes at once.
            std::future::pending::<()>().await;
        }
    }
}

fn refused(trouble: Trouble) -> RpcError {
    match trouble {
        Trouble::Disk(error) => error.into(),
        Trouble::Download(message) => RpcError::new(ErrorCode::AgentFailed, message),
        Trouble::Damaged => RpcError::new(
            ErrorCode::AgentFailed,
            "The download is damaged. Nothing was installed.",
        ),
        Trouble::Busy => RpcError::new(ErrorCode::Conflict, "It is being changed at this moment."),
    }
}
