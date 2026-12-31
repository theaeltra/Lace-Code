//! Sessions with an agent through a real connection to the real host. The
//! agent is `examples/fake-agent.rs`.

mod phone;

use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::time::Duration;

use lace_client::Connection;
use lace_link::{Exchange, Output};
use lace_proto::{
    AgentAnswer, AgentAnswerParams, AgentAttach, AgentAttachParams, AgentAuthenticate,
    AgentAuthenticateParams, AgentCancel, AgentDelete, AgentEntry, AgentId, AgentList,
    AgentListParams, AgentOpen, AgentOpenParams, AgentOriginal, AgentOriginalParams, AgentPrompt,
    AgentPromptParams, AgentResume, AgentRevert, AgentRevertParams, AgentRevertResult, AgentRewind,
    AgentRewindParams, AgentSecret, AgentSetOption, AgentSetOptionParams, AgentState, AgentStop,
    Empty, ErrorCode, HostShutdown, Method, PtyAttach, PtyAttachParams, PtyEntry, PtyList, PtyOpen,
    PtyOpenParams,
};
use phone::{Phone, TIMEOUT};
use serde_json::{Value, json, to_value};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::process::Child;
use tokio::time::timeout;

struct Setup {
    phone: Phone,
    connection: Connection,
    host: Child,
}

/// Follows the events of one session.
struct Events {
    output: Output,
    buffer: Vec<u8>,
    last: u64,
    _exchange: (lace_link::Sender, lace_link::Pending),
}

impl Events {
    async fn next(&mut self) -> Option<Value> {
        self.next_within(TIMEOUT).await
    }

    async fn next_within(&mut self, limit: Duration) -> Option<Value> {
        loop {
            if let Some(end) = self.buffer.iter().position(|byte| *byte == b'\n') {
                let line: Vec<u8> = self.buffer.drain(..=end).collect();
                let event: Value = serde_json::from_slice(&line).unwrap();
                self.last += 1;
                assert_eq!(event["n"], self.last);
                return Some(event);
            }
            let part = timeout(limit, self.output.next()).await.expect("no event");
            self.buffer.extend(part?);
        }
    }

    /// All events up to the first one of this kind.
    async fn until(&mut self, kind: &str) -> Vec<Value> {
        let mut events = Vec::new();
        loop {
            let event = self.next().await.expect("the events ended");
            let is_last = event["kind"] == kind;
            events.push(event);
            if is_last {
                return events;
            }
        }
    }

    async fn state(&mut self, state: &str) -> Value {
        loop {
            let event = self.until("state").await.pop().unwrap();
            if event["state"] == state {
                return event;
            }
        }
    }
}

fn said(events: &[Value]) -> String {
    let texts = events.iter().filter_map(|event| {
        let update = &event["update"];
        let text = update["content"]["text"].as_str()?;
        (update["sessionUpdate"] == "agent_message_chunk").then_some(text)
    });
    texts.collect::<Vec<_>>().join(" ")
}

impl Setup {
    async fn new() -> Self {
        let phone = Phone::new();
        let (connection, host) = phone.start().await;
        fs::create_dir(phone.at("p")).unwrap();
        Self {
            phone,
            connection,
            host,
        }
    }

    async fn call<M: Method>(&self, params: M::Params) -> Result<M::Output, ErrorCode> {
        let answer = timeout(TIMEOUT, self.connection.link.call::<M>(&params)).await;
        answer.expect("no answer").map_err(|error| error.code)
    }

    async fn open(&self, arguments: &[&str]) -> String {
        let agent =
            Path::new(env!("CARGO_BIN_EXE_lace-host")).with_file_name("examples/fake-agent");
        assert!(agent.exists(), "run `cargo build -p lace-host --examples`");
        let mut command = vec![agent.to_str().unwrap().to_owned()];
        command.extend(arguments.iter().map(ToString::to_string));
        self.open_command(command).await.unwrap()
    }

    async fn open_command(&self, command: Vec<String>) -> Result<String, ErrorCode> {
        let folder = self.phone.at("p").into();
        let params = AgentOpenParams { folder, command };
        Ok(self.call::<AgentOpen>(params).await?.id)
    }

    fn follow(&self, id: &str, after: u64) -> Events {
        let params = AgentAttachParams {
            id: id.into(),
            after,
        };
        let params = to_value(params).unwrap();
        let Exchange {
            input,
            output,
            answer,
        } = self
            .connection
            .link
            .open(AgentAttach::NAME, params)
            .unwrap();
        Events {
            output,
            buffer: Vec::new(),
            last: after,
            _exchange: (input, answer),
        }
    }

    async fn prompt(&self, id: &str, text: &str) -> Result<Empty, ErrorCode> {
        let prompt = vec![json!({"type": "text", "text": text})];
        self.call::<AgentPrompt>(AgentPromptParams {
            id: id.into(),
            prompt,
        })
        .await
    }

    async fn answer(&self, id: &str, request: &Value, option: &str) -> Result<Empty, ErrorCode> {
        self.call::<AgentAnswer>(AgentAnswerParams {
            id: id.into(),
            request: request["n"].as_u64().unwrap(),
            result: json!({"outcome": {"outcome": "selected", "optionId": option}}),
        })
        .await
    }

    /// The files that the prompt `edit` works on.
    fn put_files(&self) {
        let put = |name: &str, content: &[u8], mode: u32| {
            let path = self.phone.at("p").join(name);
            fs::write(&path, content).unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(mode)).unwrap();
        };
        put("changed.txt", b"one\ntwo\nthree\n", 0o640);
        put("gone.sh", b"echo\n", 0o755);
        put("same.txt", b"same", 0o600);
        put("large.bin", &vec![0; 6 << 20], 0o600);
        put(".gitignore", b"*.log\n", 0o600);
    }

    async fn original(&self, id: &str, turn: u64, path: &str) -> Result<Vec<u8>, ErrorCode> {
        let params = to_value(AgentOriginalParams {
            id: id.into(),
            turn,
            path: Path::new(path).into(),
        });
        let link = &self.connection.link;
        let mut exchange = link.open(AgentOriginal::NAME, params.unwrap()).unwrap();
        let mut content = Vec::new();
        while let Some(part) = exchange.output.next().await {
            content.extend(part);
        }
        let answer = exchange.answer.wait().await;
        answer.map(|_| content).map_err(|error| error.code)
    }

    async fn revert(&self, id: &str, turn: u64, paths: &[&str]) -> AgentRevertResult {
        self.call::<AgentRevert>(AgentRevertParams {
            id: id.into(),
            turn,
            paths: paths.iter().map(|path| Path::new(path).into()).collect(),
        })
        .await
        .unwrap()
    }

    async fn list(&self) -> Vec<AgentEntry> {
        let params = AgentListParams {
            folder: Some(self.phone.at("p").into()),
        };
        self.call::<AgentList>(params).await.unwrap().sessions
    }
}

fn id(id: &str) -> AgentId {
    AgentId { id: id.into() }
}

#[tokio::test(flavor = "multi_thread")]
async fn a_turn_asks_changes_a_file_and_ends() {
    let setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    setup
        .prompt(&session, "hello ask ask write title")
        .await
        .unwrap();
    assert_eq!(setup.prompt(&session, "x").await, Err(ErrorCode::Conflict));

    let before = events.until("request").await;
    assert_eq!(said(&before), "hello");
    let first = before.last().unwrap().clone();
    assert_eq!(first["params"]["toolCall"]["title"], "rm -rf target");
    let [entry] = &setup.list().await[..] else {
        panic!("not one session");
    };
    assert!(entry.running && entry.waiting == 1);
    assert_eq!(entry.title.as_deref(), Some("hello ask ask write title"));

    let wrong = setup.answer(&session, &first, "always").await;
    assert_eq!(wrong, Err(ErrorCode::Internal));
    setup.answer(&session, &first, "once").await.unwrap();
    let again = setup.answer(&session, &first, "once").await;
    assert_eq!(again, Err(ErrorCode::NotFound));
    let second = events.until("request").await.pop().unwrap();
    assert!(!setup.phone.at("p/made.txt").exists());
    setup.answer(&session, &second, "no").await.unwrap();
    let rest = events.until("turn_end").await;
    assert_eq!(said(&rest), "no");
    assert_eq!(rest.last().unwrap()["stop_reason"], "end_turn");
    assert!(setup.phone.at("p/made.txt").exists());
    let entry = setup.list().await.remove(0);
    assert_eq!((entry.running, entry.waiting), (false, 0));
    assert_eq!(entry.title.as_deref(), Some("A name"));

    let stored = setup
        .phone
        .at(".local/share/lace-code/agents")
        .join(&session);
    let mode = |path: &Path| fs::metadata(path).unwrap().permissions().mode() & 0o777;
    assert_eq!(mode(&stored), 0o700);
    assert_eq!(mode(&stored.join("events.jsonl")), 0o600);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_page_goes_to_the_agent_but_is_not_stored() {
    let setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    setup.prompt(&session, "browse").await.unwrap();
    let request = events.until("request").await.pop().unwrap();
    assert_eq!(request["method"], "_lace/browser");
    // Nobody has to answer it, so the app must not say so.
    assert_eq!(setup.list().await[0].waiting, 0);
    let answer = AgentAnswerParams {
        id: session.clone(),
        request: request["n"].as_u64().unwrap(),
        result: json!({"text": "Welcome", "image": {"data": "AAAA"}}),
    };
    setup.call::<AgentAnswer>(answer).await.unwrap();
    let rest = events.until("turn_end").await;
    assert_eq!(said(&rest), "Welcome");
    let answered = rest.iter().find(|event| event["kind"] == "answered");
    assert_eq!(answered.unwrap()["request"], request["n"]);
    assert!(answered.unwrap().get("result").is_none());
}

#[tokio::test(flavor = "multi_thread")]
async fn an_agent_runs_a_command_in_a_terminal() {
    let setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    setup.prompt(&session, "serve").await.unwrap();
    let started = events.until("terminal").await.pop().unwrap();
    let terminal = started["terminal"].as_str().unwrap().to_owned();
    let list = || async { setup.call::<PtyList>(Empty {}).await.unwrap().terminals };
    let [entry]: [PtyEntry; 1] = list().await.try_into().unwrap();
    assert_eq!(entry.id, terminal);
    assert!(entry.busy && entry.command.unwrap().contains("read line"));

    // The user sees it, and types into it.
    let params = PtyAttachParams {
        id: terminal.clone(),
        offset: None,
    };
    let link = &setup.connection.link;
    let exchange = link.open(PtyAttach::NAME, to_value(params).unwrap());
    let exchange = exchange.unwrap();
    exchange.input.send(b"hi\r").await.unwrap();

    let rest = events.until("turn_end").await;
    let said = said(&rest);
    assert!(said.contains("at p") && said.contains("got hi"), "{said}");
    assert!(said.ends_with(" 3"), "{said}");
    let shown: Vec<_> = rest.iter().filter(|it| it["kind"] == "terminal").collect();
    // The ended one makes room for the second, which is stopped.
    assert_eq!(shown.len(), 3);
    assert_eq!(
        (&shown[0]["terminal"], &shown[0]["closed"]),
        (&json!(terminal), &json!(true))
    );
    assert!(shown[1].get("closed").is_none());
    assert_eq!(shown[2]["terminal"], shown[1]["terminal"]);
    assert_eq!(shown[2]["closed"], true);
    assert_eq!(list().await, []);

    // Terminals of the user are not for agents.
    let params = PtyOpenParams {
        folder: setup.phone.at("p").into(),
        rows: 24,
        columns: 80,
    };
    let own = setup.call::<PtyOpen>(params).await.unwrap().id;
    setup
        .prompt(&session, &format!("peek {own}"))
        .await
        .unwrap();
    let end = events.until("turn_end").await.pop().unwrap();
    assert_eq!(end["stop_reason"], "refusal");
}

#[tokio::test(flavor = "multi_thread")]
async fn a_turn_goes_on_without_the_app_and_is_replayed() {
    let mut setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    let seen = events.last;
    setup.prompt(&session, "long ask done").await.unwrap();
    setup.connection.link.close();
    setup.connection.link.closed().await;

    let (connection, _) = setup.phone.start().await;
    setup.connection = connection;
    let mut events = setup.follow(&session, seen);
    let before = events.until("request").await;
    assert_eq!(said(&before).len(), 200 * 10_000 + 199);
    setup
        .answer(&session, before.last().unwrap(), "once")
        .await
        .unwrap();
    assert_eq!(said(&events.until("turn_end").await), "once done");
    // Everything is still there for an app that has nothing.
    let mut events = setup.follow(&session, 0);
    assert_eq!(events.next().await.unwrap()["state"], "starting");
}

#[tokio::test(flavor = "multi_thread")]
async fn a_cancelled_turn_ends_and_open_questions_close() {
    let setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    for prompt in ["wait", "ask"] {
        setup.prompt(&session, prompt).await.unwrap();
        events
            .until(if prompt == "ask" { "request" } else { "prompt" })
            .await;
        setup.call::<AgentCancel>(id(&session)).await.unwrap();
        let end = events.until("turn_end").await;
        assert_eq!(end.last().unwrap()["stop_reason"], "cancelled");
        assert_eq!(
            end.iter().any(|event| event["withdrawn"] == true),
            prompt == "ask"
        );
    }
    // Nothing to cancel is no error.
    setup.call::<AgentCancel>(id(&session)).await.unwrap();

    setup.prompt(&session, "hello deaf").await.unwrap();
    events.until("update").await;
    setup.call::<AgentCancel>(id(&session)).await.unwrap();
    let end = events.until("turn_end").await.pop().unwrap();
    assert_eq!(end["error"]["code"], "not_reacting");
    events.state("stopped").await;
}

#[tokio::test(flavor = "multi_thread")]
async fn a_crash_is_reported_and_the_session_goes_on() {
    let setup = Setup::new().await;
    for arguments in [&[][..], &["load"]] {
        let session = setup.open(arguments).await;
        let mut events = setup.follow(&session, 0);
        events.state("ready").await;
        setup.prompt(&session, "noise one crash").await.unwrap();
        let turn = events.until("turn_end").await;
        assert!(
            turn.iter()
                .any(|event| event["kind"] == "fault" && event["message"] == "npm WARN deprecated")
        );
        let error = turn.last().unwrap()["error"]["message"].as_str().unwrap();
        assert!(error.contains("out of memory"), "{error}");
        events.state("stopped").await;
        let stopped = setup.prompt(&session, "two").await;
        assert_eq!(stopped, Err(ErrorCode::Conflict));

        setup.call::<AgentResume>(id(&session)).await.unwrap();
        loop {
            let event = events.next().await.unwrap();
            assert_eq!(said(std::slice::from_ref(&event)), "", "repeated");
            if event["state"] == "ready" {
                break;
            }
        }
        setup.prompt(&session, "two").await.unwrap();
        assert_eq!(said(&events.until("turn_end").await), "two");
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn agents_that_do_not_start_say_why() {
    let setup = Setup::new().await;
    let missing = setup
        .open_command(vec!["no-such-agent".into()])
        .await
        .unwrap();
    let failed = setup.follow(&missing, 0).state("failed").await;
    assert_eq!(failed["code"], "tool_missing");

    let broken = setup.open(&["broken"]).await;
    let failed = setup.follow(&broken, 0).state("failed").await;
    assert_eq!(failed["code"], "ended");
    let message = failed["message"].as_str().unwrap();
    assert!(message.contains("a module is missing"), "{message}");

    // One that never answers can be stopped.
    let silent = setup.open(&["silent"]).await;
    let mut events = setup.follow(&silent, 0);
    events.state("starting").await;
    setup.call::<AgentStop>(id(&silent)).await.unwrap();
    events.state("stopped").await;

    let empty = setup.open_command(vec![]).await;
    assert_eq!(empty, Err(ErrorCode::ToolMissing));
}

#[tokio::test(flavor = "multi_thread")]
async fn signing_in_starts_the_session() {
    let setup = Setup::new().await;
    let session = setup.open(&["login"]).await;
    let mut events = setup.follow(&session, 0);
    let failed = events.state("failed").await;
    assert_eq!(failed["code"], "auth_required");
    assert_eq!(failed["auth_methods"][0]["id"], "key");
    let params = AgentAuthenticateParams {
        id: session.clone(),
        method: "key".into(),
        secret: None,
    };
    setup.call::<AgentAuthenticate>(params).await.unwrap();
    events.state("ready").await;
}

/// A provider that gives these answers, one per request.
async fn provider(answers: Vec<String>) -> String {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/v1", listener.local_addr().unwrap());
    tokio::spawn(async move {
        for answer in answers {
            let (stream, _) = listener.accept().await.unwrap();
            let mut stream = BufReader::new(stream);
            let mut head = String::new();
            while !head.ends_with("\r\n\r\n") {
                assert_ne!(stream.read_line(&mut head).await.unwrap(), 0);
            }
            let head = head.to_lowercase();
            assert!(head.contains("authorization: bearer sk-secret"));
            let length = head
                .lines()
                .find_map(|line| line.strip_prefix("content-length:")?.trim().parse().ok());
            let mut body = vec![0; length.unwrap_or(0)];
            stream.read_exact(&mut body).await.unwrap();
            let answer = format!("HTTP/1.1 200 OK\r\nconnection: close\r\n\r\n{answer}");
            stream.write_all(answer.as_bytes()).await.unwrap();
            stream.shutdown().await.unwrap();
        }
    });
    url
}

/// One streamed answer of a model.
fn streamed(delta: &Value, reason: &str) -> String {
    let events = [
        json!({"choices": [{"index": 0, "delta": delta}]}),
        json!({"choices": [{"index": 0, "delta": {}, "finish_reason": reason}]}),
    ];
    let events = events.iter().map(|event| format!("data: {event}\n\n"));
    events.collect::<String>() + "data: [DONE]\n\n"
}

/// Whether a file below this folder contains the text. The installed host is left out: its debug
/// build is so large that searching it takes a minute.
fn holds(folder: &Path, text: &str) -> bool {
    fs::read_dir(folder).unwrap().any(|entry| {
        let path = entry.unwrap().path();
        if path.is_dir() {
            return !path.ends_with("lace-code/bin") && holds(&path, text);
        }
        fs::read(&path).is_ok_and(|content| String::from_utf8_lossy(&content).contains(text))
    })
}

#[tokio::test(flavor = "multi_thread")]
async fn the_built_in_agent_works_with_a_key() {
    let setup = Setup::new().await;
    let call = json!({"tool_calls": [{"index": 0, "id": "c1", "type": "function", "function": {
        "name": "run_command",
        "arguments": json!({"command": "echo made > made.txt; env"}).to_string(),
    }}]});
    let url = provider(vec![
        json!({"data": [{"id": "m"}]}).to_string(),
        streamed(&call, "tool_calls"),
        streamed(&json!({"content": "Done."}), "stop"),
        streamed(&json!({"content": "Again."}), "stop"),
    ])
    .await;
    let session = setup.open_command(vec!["lace".into()]).await.unwrap();
    let mut events = setup.follow(&session, 0);
    let failed = events.state("failed").await;
    assert_eq!(failed["code"], "auth_required");

    let services = json!([{
        "id": "own", "name": "Own", "wire": "completions", "url": url, "key": "sk-secret",
    }]);
    let params = AgentAuthenticateParams {
        id: session.clone(),
        method: "key".into(),
        secret: Some(AgentSecret(json!({"services": services}))),
    };
    setup.call::<AgentAuthenticate>(params).await.unwrap();
    events.state("ready").await;

    setup.prompt(&session, "Make a file.").await.unwrap();
    let request = events.until("request").await.pop().unwrap();
    let shown = request["params"].to_string();
    assert!(shown.contains("echo made > made.txt"), "{shown}");
    assert!(!setup.phone.at("p/made.txt").exists());
    let during = AgentRewindParams {
        id: session.clone(),
        turn: 0,
    };
    let refused = setup.call::<AgentRewind>(during).await;
    assert_eq!(refused, Err(ErrorCode::Conflict));
    setup.answer(&session, &request, "once").await.unwrap();
    let turn = events.until("turn_end").await;
    assert_eq!(turn.last().unwrap()["stop_reason"], "end_turn");
    assert_eq!(said(&turn), "Done.");
    let changes = events.until("changes").await.pop().unwrap();
    assert_eq!(changes["files"][0]["path"], "made.txt");

    // The key is neither stored nor given to commands, whose output is stored.
    let data = setup.phone.at(".local");
    assert!(holds(&data, "Make a file."));
    assert!(!holds(&data, "sk-secret"));

    let conversations = data.join("share/lace-code/conversations");
    assert!(holds(&conversations, "Make a file."));

    let first = AgentRewindParams {
        id: session.clone(),
        turn: changes["turn"].as_u64().unwrap(),
    };
    setup.call::<AgentRewind>(first).await.unwrap();
    let rewound = events.until("rewound").await.pop().unwrap();
    assert_eq!(rewound["turn"], changes["turn"]);
    assert!(!holds(&conversations, "Make a file."));
    setup.prompt(&session, "Something else.").await.unwrap();
    assert_eq!(said(&events.until("turn_end").await), "Again.");
    assert!(holds(&conversations, "Something else."));
    setup.call::<AgentDelete>(id(&session)).await.unwrap();
    assert!(!holds(&conversations, "Something else."));
}

#[tokio::test(flavor = "multi_thread")]
async fn the_built_in_agent_keeps_a_server_running() {
    let setup = Setup::new().await;
    let call = json!({"tool_calls": [{"index": 0, "id": "c1", "type": "function", "function": {
        "name": "terminal",
        "arguments": json!({
            "action": "start",
            "command": "echo open http://localhost:1/; sleep 60",
        }).to_string(),
    }}]});
    let url = provider(vec![
        json!({"data": [{"id": "m"}]}).to_string(),
        streamed(&call, "tool_calls"),
        streamed(&json!({"content": "It runs."}), "stop"),
    ])
    .await;
    let session = setup.open_command(vec!["lace".into()]).await.unwrap();
    let mut events = setup.follow(&session, 0);
    events.state("failed").await;
    let services = json!([{
        "id": "own", "name": "Own", "wire": "completions", "url": url, "key": "sk-secret",
    }]);
    let params = AgentAuthenticateParams {
        id: session.clone(),
        method: "key".into(),
        secret: Some(AgentSecret(json!({"services": services}))),
    };
    setup.call::<AgentAuthenticate>(params).await.unwrap();
    events.state("ready").await;
    setup.prompt(&session, "Start it.").await.unwrap();
    let request = events.until("request").await.pop().unwrap();
    assert!(
        setup
            .call::<PtyList>(Empty {})
            .await
            .unwrap()
            .terminals
            .is_empty()
    );
    setup.answer(&session, &request, "once").await.unwrap();
    let turn = events.until("turn_end").await;
    assert!(turn.iter().any(|event| event["kind"] == "terminal"));
    let shown = json!(turn).to_string();
    assert!(
        shown.contains(": running") && shown.contains("open http://localhost:1/"),
        "{shown}"
    );
    assert_eq!(said(&turn), "It runs.");
    // The end of the agent does not end the server.
    setup.call::<AgentStop>(id(&session)).await.unwrap();
    let list = setup.call::<PtyList>(Empty {}).await.unwrap().terminals;
    assert!(list.len() == 1 && list[0].busy);
}

#[tokio::test(flavor = "multi_thread")]
async fn options_are_changed_and_sessions_deleted() {
    let setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    let options = events.until("options").await.pop().unwrap();
    assert_eq!(options["config_options"][0]["currentValue"], "small");
    events.state("ready").await;
    let params = AgentSetOptionParams {
        id: session.clone(),
        option: "model".into(),
        value: json!("big"),
    };
    setup.call::<AgentSetOption>(params).await.unwrap();
    let options = events.until("options").await.pop().unwrap();
    assert_eq!(options["config_options"][0]["currentValue"], "big");

    setup.call::<AgentDelete>(id(&session)).await.unwrap();
    while events.next().await.is_some() {}
    assert_eq!(setup.list().await, []);
    let gone = setup.prompt(&session, "x").await;
    assert_eq!(gone, Err(ErrorCode::NotFound));
    let outside = setup.call::<AgentDelete>(id("../trash")).await;
    assert_eq!(outside.map(drop), Err(ErrorCode::NotFound));
    let closed = setup.phone.at("p/closed");
    timeout(TIMEOUT, async {
        while !closed.exists() {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .expect("the agent was not told");
}

#[tokio::test(flavor = "multi_thread")]
async fn a_turn_cut_off_by_the_end_of_the_host_is_closed() {
    let mut setup = Setup::new().await;
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    setup.prompt(&session, "ask").await.unwrap();
    events.until("request").await;
    // Without a chance to write anything.
    setup.host.start_kill().unwrap();
    setup.host.wait().await.unwrap();
    let events_file = setup.phone.at(".local/share/lace-code/agents");
    let events_file = events_file.join(&session).join("events.jsonl");
    let mut stored = fs::read_to_string(&events_file).unwrap();
    stored.push_str("{\"n\":99,\"ki");
    fs::write(&events_file, stored).unwrap();

    let (connection, host) = setup.phone.start().await;
    (setup.connection, setup.host) = (connection, host);
    let entry = setup.list().await.remove(0);
    assert_eq!((entry.state, entry.running), (AgentState::Stopped, false));
    let mut events = setup.follow(&session, 0);
    let end = events.until("turn_end").await;
    assert_eq!(end.last().unwrap()["error"]["code"], "interrupted");
    assert_eq!(end[end.len() - 2]["withdrawn"], true);
    setup.call::<AgentResume>(id(&session)).await.unwrap();
    events.state("ready").await;

    // An orderly end closes the turn itself.
    setup.prompt(&session, "wait").await.unwrap();
    events.until("prompt").await;
    let _ = setup.call::<HostShutdown>(Empty {}).await;
    timeout(TIMEOUT, setup.host.wait()).await.unwrap().unwrap();
    let stored = fs::read_to_string(&events_file).unwrap();
    assert!(stored.contains("host_stopped"));
}

#[tokio::test(flavor = "multi_thread")]
async fn changes_of_a_turn_are_listed_and_reverted() {
    let setup = Setup::new().await;
    setup.put_files();
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    setup.prompt(&session, "edit").await.unwrap();
    let turn = events.until("prompt").await.pop().unwrap()["n"]
        .as_u64()
        .unwrap();
    let changes = events.until("changes").await.pop().unwrap();
    assert_eq!(
        (&changes["turn"], &changes["count"]),
        (&json!(turn), &json!(4))
    );
    assert_eq!(changes["incomplete"], false);
    let file = |path: &str| {
        let files = changes["files"].as_array().unwrap();
        files.iter().find(|file| file["path"] == path).unwrap()
    };
    let changed = file("changed.txt");
    assert_eq!(changed["change"], "changed");
    assert_eq!(
        (&changed["added"], &changed["removed"]),
        (&json!(2), &json!(1))
    );
    assert_eq!(file("new/made.txt")["change"], "created");
    assert_eq!(file("new/made.txt")["added"], 2);
    assert_eq!(file("gone.sh")["change"], "deleted");
    assert_eq!(file("gone.sh")["can_revert"], true);
    assert_eq!(file("large.bin")["can_revert"], false);

    let old = setup.original(&session, turn, "changed.txt").await;
    assert_eq!(old.unwrap(), b"one\ntwo\nthree\n");
    for path in ["new/made.txt", "large.bin", "same.txt", "../p/same.txt"] {
        let missing = setup.original(&session, turn, path).await;
        assert_eq!(missing, Err(ErrorCode::NotFound), "{path}");
    }

    let project = setup.phone.at("p");
    fs::write(project.join("new/made.txt"), "mine").unwrap();
    let paths = [
        "changed.txt",
        "gone.sh",
        "new/made.txt",
        "large.bin",
        "same.txt",
    ];
    let done = setup.revert(&session, turn, &paths).await;
    let reverted: Vec<_> = done.reverted.iter().map(|file| file.id.is_some()).collect();
    assert_eq!(reverted, [true, false]);
    assert_eq!(done.failed.len(), 3);
    assert_eq!(done.failed[0].error.code, ErrorCode::Conflict);
    let read = |name: &str| fs::read_to_string(project.join(name)).unwrap();
    let mode = |name: &str| {
        fs::metadata(project.join(name))
            .unwrap()
            .permissions()
            .mode()
    };
    assert_eq!(read("changed.txt"), "one\ntwo\nthree\n");
    assert_eq!(mode("changed.txt") & 0o777, 0o640);
    assert_eq!(read("gone.sh"), "echo\n");
    assert_eq!(mode("gone.sh") & 0o777, 0o755);
    assert_eq!(read("new/made.txt"), "mine");
    assert_eq!(read("large.bin"), "small now");

    fs::write(project.join("new/made.txt"), "a\nb\n").unwrap();
    let done = setup
        .revert(&session, turn, &["new/made.txt", "gone.sh"])
        .await;
    assert!(done.reverted[0].id.is_some() && !project.join("new/made.txt").exists());
    assert_eq!(done.failed.len(), 1, "reverted twice");
    assert_eq!(read("gone.sh"), "echo\n");
}

#[tokio::test(flavor = "multi_thread")]
async fn changes_are_listed_after_the_host_was_killed() {
    let mut setup = Setup::new().await;
    setup.put_files();
    let session = setup.open(&[]).await;
    let mut events = setup.follow(&session, 0);
    events.state("ready").await;
    setup.prompt(&session, "edit ask").await.unwrap();
    let turn = events.until("request").await;
    let turn = turn.iter().find(|event| event["kind"] == "prompt").unwrap()["n"].clone();
    setup.host.start_kill().unwrap();
    setup.host.wait().await.unwrap();

    let (connection, host) = setup.phone.start().await;
    (setup.connection, setup.host) = (connection, host);
    let mut events = setup.follow(&session, 0);
    let changes = events.until("changes").await.pop().unwrap();
    assert_eq!((&changes["turn"], &changes["late"]), (&turn, &json!(true)));
    assert_eq!(changes["count"], 4);
    let turn = turn.as_u64().unwrap();
    let done = setup.revert(&session, turn, &["changed.txt"]).await;
    assert_eq!((done.reverted.len(), done.failed.len()), (1, 0));
}

/// One turn with the real OpenCode. It sends a prompt to a free model, so it
/// only runs by hand: `cargo test -p lace-host --test agents -- --ignored --nocapture`.
#[tokio::test(flavor = "multi_thread")]
#[ignore = "sends a prompt to a model"]
async fn opencode_finishes_a_turn() {
    const LONG: Duration = Duration::from_secs(300);
    let model = std::env::var("LACE_TEST_MODEL")
        .unwrap_or_else(|_| "opencode/deepseek-v4.1-flash-free".into());
    let setup = Setup::new().await;
    let config = json!({
        "$schema": "https://opencode.ai/config.json",
        "permissions": [
            {"action": "edit", "resource": "*", "effect": "ask"},
            {"action": "shell", "resource": "*", "effect": "ask"},
        ],
    });
    fs::write(setup.phone.at("p/opencode.json"), config.to_string()).unwrap();
    fs::write(setup.phone.at("p/note.txt"), "color = red\n").unwrap();
    let command = vec!["opencode".into(), "acp".into()];
    let session = setup.open_command(command).await.unwrap();
    let mut events = setup.follow(&session, 0);
    let ready = timeout(LONG, async {
        while let Some(event) = events.next_within(LONG).await {
            println!(
                "{}",
                event.to_string().chars().take(400).collect::<String>()
            );
            if event["state"] == "ready" || event["state"] == "failed" {
                return event;
            }
        }
        panic!("the events ended");
    });
    assert_eq!(ready.await.unwrap()["state"], "ready");
    let option = AgentSetOptionParams {
        id: session.clone(),
        option: "model".into(),
        value: json!(model),
    };
    setup.call::<AgentSetOption>(option).await.unwrap();
    let text = "Change red to blue in note.txt with your edit tool. Change nothing else.";
    setup.prompt(&session, text).await.unwrap();

    let mut requests = 0;
    loop {
        let event = events.next_within(LONG).await.expect("the events ended");
        println!(
            "{}",
            event.to_string().chars().take(1500).collect::<String>()
        );
        if event["kind"] == "request" {
            requests += 1;
            let options = event["params"]["options"].as_array().unwrap();
            let once = options.iter().find(|option| option["kind"] == "allow_once");
            let once = once.unwrap()["optionId"].as_str().unwrap();
            assert_eq!(
                fs::read_to_string(setup.phone.at("p/note.txt")).unwrap(),
                "color = red\n"
            );
            setup.answer(&session, &event, once).await.unwrap();
        }
        if event["kind"] == "turn_end" {
            assert_eq!(event["stop_reason"], "end_turn");
            break;
        }
    }
    assert!(requests > 0, "nothing was asked");
    assert_eq!(
        fs::read_to_string(setup.phone.at("p/note.txt")).unwrap(),
        "color = blue\n"
    );
}
