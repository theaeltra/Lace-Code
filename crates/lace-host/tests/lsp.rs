//! Language servers through a real connection to the real host. The server is
//! `examples/fake-server.rs`.

mod phone;

use std::fs;
use std::path::Path;
use std::time::Duration;

use lace_client::Connection;
use lace_link::Exchange;
use lace_proto::{
    ErrorCode, LspFind, LspFindParams, LspRest, LspRestParams, LspRun, LspRunParams, LspRunResult,
    Method,
};
use phone::{Phone, TIMEOUT};
use rustix::process::{Pid, test_kill_process};
use serde_json::{Value, from_value, json, to_value};
use tokio::process::Child;
use tokio::time::timeout;

struct Setup {
    phone: Phone,
    connection: Connection,
    _host: Child,
}

impl Setup {
    async fn new() -> Self {
        let phone = Phone::new();
        fs::create_dir(phone.at("p")).unwrap();
        let (connection, host) = phone.start().await;
        Self {
            phone,
            connection,
            _host: host,
        }
    }

    fn run(&self, command: &[&str]) -> Server {
        let params = LspRunParams {
            folder: self.phone.at("p").into(),
            command: command.iter().map(|word| (*word).into()).collect(),
        };
        let params = to_value(params).unwrap();
        Server {
            exchange: self.connection.link.open(LspRun::NAME, params).unwrap(),
            read: Vec::new(),
        }
    }

    fn fake(&self) -> Server {
        let path =
            Path::new(env!("CARGO_BIN_EXE_lace-host")).with_file_name("examples/fake-server");
        assert!(path.exists(), "run cargo build -p lace-host --examples");
        self.run(&[path.to_str().unwrap()])
    }

    async fn rest(&self, seconds: Option<u64>) {
        let params = LspRestParams { seconds };
        self.connection.link.call::<LspRest>(&params).await.unwrap();
    }
}

struct Server {
    exchange: Exchange,
    read: Vec<u8>,
}

impl Server {
    async fn send(&self, message: Value) {
        let line = format!("{message}\n");
        self.exchange.input.send(line.as_bytes()).await.unwrap();
    }

    async fn ask(&mut self, method: &str, params: Value) -> Value {
        self.send(json!({"id": 1, "method": method, "params": params}))
            .await;
        self.next().await
    }

    async fn next(&mut self) -> Value {
        loop {
            if let Some(end) = self.read.iter().position(|byte| *byte == b'\n') {
                let line: Vec<u8> = self.read.drain(..=end).collect();
                return serde_json::from_slice(&line).unwrap();
            }
            let part = timeout(TIMEOUT, self.exchange.output.next()).await.unwrap();
            self.read.extend(part.expect("the server ended"));
        }
    }

    async fn end(mut self) -> Result<LspRunResult, ErrorCode> {
        timeout(TIMEOUT, async {
            while self.exchange.output.next().await.is_some() {}
            let answer = self.exchange.answer.wait().await;
            answer
                .map(|answer| from_value(answer).unwrap())
                .map_err(|error| error.code)
        })
        .await
        .unwrap()
    }
}

async fn is_gone(pid: &Value) {
    let pid = Pid::from_raw(pid.as_i64().unwrap() as i32).unwrap();
    timeout(TIMEOUT, async {
        while test_kill_process(pid).is_ok() {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();
}

#[tokio::test(flavor = "multi_thread")]
async fn messages_go_both_ways_in_any_shape() {
    let setup = Setup::new().await;
    let mut server = setup.fake();
    let text = json!({"text": "a\nb é \u{1f600}"});
    assert_eq!(server.ask("echo", text.clone()).await["result"], text);
    assert_eq!(server.ask("split", Value::Null).await["result"], "a\nb");
    assert_eq!(server.next().await["result"], "é");
    let large = server.ask("large", Value::Null).await;
    assert_eq!(large["result"].as_str().unwrap().len(), 1_000_000);

    server.send(json!({"method": "exit"})).await;
    let end = server.end().await.unwrap();
    assert_eq!((end.code, end.signal, end.rested), (Some(0), None, false));
}

#[tokio::test(flavor = "multi_thread")]
async fn the_reason_of_an_end_is_told() {
    let setup = Setup::new().await;
    let server = setup.fake();
    server.send(json!({"method": "crash"})).await;
    let end = server.end().await.unwrap();
    assert_eq!((end.code, end.words.as_str()), (Some(3), "out of memory"));

    let server = setup.fake();
    server.send(json!({"method": "noise"})).await;
    let end = server.end().await.unwrap();
    assert_eq!(
        end.problem.as_deref(),
        Some("not a message: Debugger listening")
    );

    let missing = setup.run(&["no-such-server", "--stdio"]).end().await;
    assert_eq!(missing, Err(ErrorCode::ToolMissing));
}

#[tokio::test(flavor = "multi_thread")]
async fn servers_and_their_helpers_end_with_the_request() {
    let setup = Setup::new().await;
    let mut server = setup.fake();
    let pids = server.ask("deaf", Value::Null).await["result"].clone();
    drop(server);
    is_gone(&pids[0]).await;
    is_gone(&pids[1]).await;

    let mut server = setup.fake();
    let pids = server.ask("deaf", Value::Null).await["result"].clone();
    server.exchange.input.finish();
    assert_eq!(server.end().await.unwrap().signal, Some(9));
    is_gone(&pids[1]).await;

    let mut server = setup.fake();
    let pids = server.ask("deaf", Value::Null).await["result"].clone();
    setup.connection.link.close();
    is_gone(&pids[0]).await;
    is_gone(&pids[1]).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn servers_rest_while_the_app_is_away() {
    let setup = Setup::new().await;
    let mut server = setup.fake();
    server.ask("echo", json!(1)).await;
    setup.rest(Some(600)).await;
    setup.rest(None).await;
    server.ask("echo", json!(2)).await;
    setup.rest(Some(0)).await;
    assert!(server.end().await.unwrap().rested);

    setup.rest(None).await;
    let mut server = setup.fake();
    assert_eq!(server.ask("echo", json!(3)).await["result"], 3);
}

#[tokio::test(flavor = "multi_thread")]
async fn installed_programs_are_found() {
    let setup = Setup::new().await;
    let bin = setup.phone.at(".cargo/bin");
    fs::create_dir_all(&bin).unwrap();
    fs::copy("/proc/self/exe", bin.join("my-server")).unwrap();
    fs::write(bin.join("no-program"), "").unwrap();
    let params = LspFindParams {
        programs: ["my-server", "no-program", "no-such-server", "sh"]
            .map(String::from)
            .into(),
    };
    let found = setup.connection.link.call::<LspFind>(&params).await;
    assert_eq!(found.unwrap().found, ["my-server", "sh"]);
}

/// Needs the servers, so it is run by hand:
/// `cargo test -p lace-host --test lsp -- --ignored --nocapture`
/// `LACE_TSSERVER` names the `tsserver.js` to use when the installed TypeScript has none.
#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs installed language servers"]
async fn real_servers_report_mistakes() {
    let setup = Setup::new().await;
    let servers: [(&[&str], &str, &str, &str); 3] = [
        (
            &["typescript-language-server", "--stdio"],
            "a.ts",
            "typescript",
            "const a: number = 'x'\n",
        ),
        (&["clangd"], "a.c", "c", "int main() { return x; }\n"),
        (
            &["pyright-langserver", "--stdio"],
            "a.py",
            "python",
            "print(x)\n",
        ),
    ];
    for (command, name, language, text) in servers {
        let started = std::time::Instant::now();
        let path = setup.phone.at("p").join(name);
        fs::write(&path, text).unwrap();
        let folder = format!("file://{}", setup.phone.at("p").display());
        let uri = format!("file://{}", path.display());
        let mut server = setup.run(command);
        let params = json!({
            "processId": std::process::id(),
            "rootUri": folder,
            "workspaceFolders": [{"uri": folder, "name": "p"}],
            "initializationOptions": {"tsserver": {"path": std::env::var("LACE_TSSERVER").ok()}},
            "capabilities": {"textDocument": {"publishDiagnostics": {}}},
        });
        server
            .send(json!({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": params}))
            .await;
        let answer = loop {
            let message = server.next().await;
            if message["id"] == 1 {
                break message;
            }
        };
        assert!(answer["error"].is_null(), "{answer}");
        println!("{} is ready after {:?}", command[0], started.elapsed());
        server
            .send(json!({"jsonrpc": "2.0", "method": "initialized", "params": {}}))
            .await;
        let document = json!({"uri": uri, "languageId": language, "version": 1, "text": text});
        let params = json!({"textDocument": document});
        server
            .send(json!({"jsonrpc": "2.0", "method": "textDocument/didOpen", "params": params}))
            .await;
        loop {
            let message = server.next().await;
            let found = &message["params"]["diagnostics"];
            if let Some(first) = found.get(0) {
                println!("  {:?}: {}", started.elapsed(), first["message"]);
                break;
            }
        }
        server
            .send(json!({"jsonrpc": "2.0", "id": 2, "method": "shutdown"}))
            .await;
        while server.next().await["id"] != 2 {}
        server
            .send(json!({"jsonrpc": "2.0", "method": "exit"}))
            .await;
        println!("  {:?}", server.end().await.unwrap());
    }
}
