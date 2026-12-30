//! The built-in agent: it talks to a model with the user's own key, and works
//! on a project with a few tools. It runs as a process of its own and speaks the
//! Agent Client Protocol over its standard input and output.

use std::io;
use std::path::PathBuf;
use std::time::Duration;

use rustix::process::{DumpableBehavior, set_dumpable_behavior};
use tokio::signal::unix::{SignalKind, signal};

pub mod chat;
mod commands;
pub mod copilot;
#[cfg(test)]
mod fake;
pub mod group;
pub mod http;
mod page;
pub mod place;
mod prompt;
mod risk;
pub mod rpc;
mod server;
pub mod skills;
mod store;
#[cfg(test)]
mod tests;
pub mod tools;
pub mod turn;
pub mod wire;

pub use store::forget;

/// Commands get two seconds to end by themselves.
const PATIENCE: Duration = Duration::from_secs(3);

/// Serves one app until the input ends or the process is asked to stop.
pub async fn run(
    version: &str,
    conversations: PathBuf,
    home: PathBuf,
    copilot: PathBuf,
) -> io::Result<()> {
    // Keys are in memory, and other programs of the same user could read it.
    let _ = set_dumpable_behavior(DumpableBehavior::NotDumpable);
    let mut ended = signal(SignalKind::terminate())?;
    let peer = rpc::Peer::new(tokio::io::stdout());
    let store = store::Store::new(conversations)?;
    let files = copilot::Install::new(copilot.clone()).files();
    let mut http = http::Http::new();
    http.copilot = copilot::Copilot::new(files, copilot, version);
    let copilot = http.copilot.clone();
    let server = server::Server::new(peer.clone(), http, version, store, home);
    tokio::select! {
        () = peer.read(tokio::io::stdin(), |incoming| server.receive(incoming)) => {}
        _ = ended.recv() => {}
    }
    let _ = tokio::time::timeout(PATIENCE, server.stop()).await;
    copilot.stop().await;
    Ok(())
}

/// The start of a text, at most this many bytes.
fn cut(text: &str, most: usize) -> &str {
    let mut end = most.min(text.len());
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}
