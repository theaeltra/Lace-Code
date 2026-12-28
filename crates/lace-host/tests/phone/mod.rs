//! A temporary home folder in which the real script starts the real host.
#![allow(dead_code, reason = "each test program uses a part")]

use std::path::PathBuf;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use lace_client::{Connection, HostBinary, Launch};
use tempfile::TempDir;
use tokio::io::AsyncWriteExt;
use tokio::process::{Child, Command};

pub const HOST: &str = env!("CARGO_BIN_EXE_lace-host");
pub const TIMEOUT: Duration = Duration::from_secs(20);

pub struct Phone {
    pub home: TempDir,
    pub host: Arc<HostBinary>,
}

impl Phone {
    pub fn new() -> Self {
        let bytes = std::fs::read(HOST).unwrap();
        Self {
            home: tempfile::tempdir().unwrap(),
            host: Arc::new(HostBinary::new("dev", bytes).unwrap()),
        }
    }

    pub fn at(&self, path: &str) -> PathBuf {
        self.home.path().join(path)
    }

    pub fn installed(&self) -> PathBuf {
        self.at(".local/share/lace-code/bin/dev/lace-host")
    }

    pub fn state(&self, name: &str) -> PathBuf {
        self.at(".local/state/lace-code").join(name)
    }

    pub fn command(&self, program: &str) -> Command {
        let mut command = Command::new(program);
        command
            .env("HOME", self.home.path())
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        command
    }

    /// What Termux does with the intent.
    pub async fn run_script(&self, script: &str) -> Child {
        self.run_script_with(script, "600000").await
    }

    pub async fn run_script_with(&self, script: &str, idle_ms: &str) -> Child {
        let mut bash = self.command("bash");
        let mut child = bash
            .arg("-s")
            .env("LACE_HOST_IDLE_MS", idle_ms)
            .spawn()
            .unwrap();
        child
            .stdin
            .take()
            .unwrap()
            .write_all(script.as_bytes())
            .await
            .unwrap();
        child
    }

    pub async fn start(&self) -> (Connection, Child) {
        let launch = Launch::bind(self.host.clone()).await.unwrap();
        let child = self.run_script(&launch.script()).await;
        (launch.accept(TIMEOUT).await.unwrap(), child)
    }
}
