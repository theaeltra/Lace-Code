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
    AgentListParams, AgentOpen, AgentOpenParams, AgentPrompt, AgentPromptParams, AgentResume,
    AgentSetOption, AgentSetOptionParams, AgentState, AgentStop, Empty, ErrorCode, HostShutdown,
    Method,
};
use phone::{Phone, TIMEOUT};
use serde_json::{Value, json, to_value};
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

    setup.prompt(&session, "deaf").await.unwrap();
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
    };
    setup.call::<AgentAuthenticate>(params).await.unwrap();
    events.state("ready").await;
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
