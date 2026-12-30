//! The part of Lace Code that runs inside Termux, or on a server. The app starts it through
//! the bootstrap script. See `docs/PROTOCOL.md`.

mod agents;
mod control;
mod copilot;
mod files;
mod find;
mod git;
mod host;
mod lsp;
mod paths;
mod plugins;
mod ssh;
mod start;
mod terminals;
mod watch;

use std::process::ExitCode;

use lace_proto::control::Command;

use crate::paths::Paths;

/// Set by CI to the app's version.
pub const VERSION: &str = match option_env!("LACE_VERSION") {
    Some(version) => version,
    None => "dev",
};

const USAGE: &str = "\
Usage: lace-host <command>

  status     Show the running host
  shutdown   End the running host with its terminals and agents
  agent      The built-in agent. Used by the host
  connect    Used by the app. Reads a port and a secret from stdin
  start      The same on a server. Continues in the background
  --version  Show the version";

#[tokio::main]
async fn main() -> ExitCode {
    if let Some(socket) = std::env::var_os(ssh::QUESTIONS) {
        return ssh::ask(socket.as_ref()).await;
    }
    let mut args = std::env::args().skip(1);
    let result = match (args.next().as_deref(), args.next()) {
        (Some("connect"), None) => start::connect().await,
        (Some("start"), None) => start::start().await,
        (Some("serve"), None) => start::serve().await,
        (Some("agent"), None) => agent().await,
        (Some("status"), None) => ask(Command::Status).await,
        (Some("shutdown"), None) => ask(Command::Shutdown).await,
        (Some("--version"), None) => {
            println!("lace-host {VERSION}");
            Ok(())
        }
        _ => {
            eprintln!("{USAGE}");
            return ExitCode::from(2);
        }
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("lace-host: {error}");
            ExitCode::FAILURE
        }
    }
}

async fn agent() -> std::io::Result<()> {
    let paths = Paths::find()?;
    lace_agent::run(
        VERSION,
        paths.conversations(),
        paths.home.clone(),
        paths.copilot(),
    )
    .await?;
    // Ends at once, although a thread may still wait for input.
    std::process::exit(0)
}

async fn ask(command: Command) -> std::io::Result<()> {
    let status = control::ask(&Paths::find()?.socket, &command)
        .await
        .map_err(|error| match error.kind() {
            std::io::ErrorKind::NotFound | std::io::ErrorKind::ConnectionRefused => {
                std::io::Error::other("no host is running")
            }
            _ => error,
        })?;
    println!(
        "lace-host {} (pid {}), protocol {}, terminals: {}, agents: {}",
        status.version, status.pid, status.protocol, status.terminals, status.agents
    );
    Ok(())
}
