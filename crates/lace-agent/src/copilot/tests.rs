use std::collections::VecDeque;
use std::path::Path;

use tokio::io::{duplex, split};
use tokio::sync::Notify;

use super::*;
use crate::chat::ToolResult;
use crate::fake::{Answer, Fake, answer, events as stream};
use crate::rpc::{Incoming, Peer};

/// A picture of one pixel.
const PIXEL: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

/// An engine that answers from a script: one list of events for each time that it is asked.
#[derive(Clone, Default)]
struct Played(Arc<Play>);

#[derive(Default)]
struct Play {
    calls: Mutex<Vec<(String, Value)>>,
    script: Mutex<VecDeque<Vec<Value>>>,
    /// Results of tools that have to come before it goes on.
    missing: Mutex<usize>,
    ended: Notify,
}

impl Played {
    fn new(script: impl IntoIterator<Item = Vec<Value>>) -> Self {
        let played = Self::default();
        lock(&played.0.script).extend(script);
        played
    }

    fn copilot(&self) -> Copilot {
        let own = self.clone();
        Copilot::starting(Box::new(move || {
            let (near, far) = duplex(1 << 16);
            tokio::spawn(own.clone().play(far));
            Box::pin(Engine::over(near))
        }))
    }

    async fn play(self, stream: tokio::io::DuplexStream) {
        let (input, output) = split(stream);
        let peer = Peer::with_lengths(output);
        let own = peer.clone();
        let reading = peer.read(input, |incoming| {
            let Incoming::Request { id, method, params } = incoming else {
                return;
            };
            lock(&self.0.calls).push((method.clone(), params.clone()));
            if method == "session.history.importConversation" {
                for event in params["events"].as_array().into_iter().flatten() {
                    let params = json!({"sessionId": params["sessionId"], "event": event});
                    own.notify("session.event", params);
                }
            }
            own.answer(&id, &self.result(&method));
            let goes_on = match &*method {
                "session.send" => true,
                "session.tools.handlePendingToolCall" => {
                    let mut missing = lock(&self.0.missing);
                    *missing -= 1;
                    *missing == 0
                }
                _ => false,
            };
            if goes_on {
                self.go_on(&own, &params["sessionId"]);
            }
        });
        tokio::select! {
            () = reading => {}
            () = self.0.ended.notified() => {}
        }
    }

    fn result(&self, method: &str) -> Value {
        match method {
            "models.list" => json!({"models": [
                {
                    "id": "small", "name": "Small",
                    "policy": {"state": "enabled"},
                    "capabilities": {
                        "limits": {"max_prompt_tokens": 90, "max_context_window_tokens": 100},
                        "supports": {"vision": true},
                    },
                    "supportedReasoningEfforts": ["low", "high"],
                },
                {"id": "auto"},
                {"id": "forbidden", "policy": {"state": "disabled"}},
            ]}),
            _ => Value::Null,
        }
    }

    fn go_on(&self, peer: &Peer, id: &Value) {
        let events = lock(&self.0.script).pop_front().unwrap_or_default();
        let calls = events
            .iter()
            .filter(|event| event["type"] == "external_tool.requested");
        *lock(&self.0.missing) = calls.count();
        for event in events {
            if event == "end" {
                self.0.ended.notify_one();
                return;
            }
            peer.notify("session.event", json!({"sessionId": id, "event": event}));
        }
    }

    fn calls(&self, method: &str) -> Vec<Value> {
        let calls = lock(&self.0.calls);
        let calls = calls.iter().filter(|call| call.0 == method);
        calls.map(|call| call.1.clone()).collect()
    }

    async fn until(&self, method: &str) {
        timeout(Duration::from_secs(5), async {
            while self.calls(method).is_empty() {
                sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("no {method}"));
    }
}

fn event(kind: &str, data: Value) -> Value {
    json!({"type": kind, "data": data})
}

fn says(text: &str) -> Vec<Value> {
    vec![
        event("assistant.message_delta", json!({"deltaContent": text})),
        event(
            "assistant.usage",
            json!({"inputTokens": 11, "outputTokens": 7}),
        ),
        event("assistant.message", json!({"content": text})),
        event("session.idle", json!({})),
    ]
}

/// Asks for tools with these names. Their ids are their names.
fn wants(names: &[&str]) -> Vec<Value> {
    let requests: Vec<_> = names
        .iter()
        .map(|name| json!({"toolCallId": name, "name": name, "arguments": {"path": "a"}}))
        .collect();
    let mut events = vec![event(
        "assistant.message",
        json!({"content": "", "toolRequests": requests}),
    )];
    for name in names {
        let request = format!("ask-{name}");
        events.push(event(
            "permission.requested",
            json!({"requestId": format!("may-{name}")}),
        ));
        events.push(event(
            "external_tool.requested",
            json!({"requestId": request, "toolCallId": name}),
        ));
    }
    events
}

fn user(text: &str) -> Message {
    Message::User(vec![Part::Turn(1), Part::Text(text.into())])
}

fn results(outputs: &[(&str, &str, bool)]) -> Message {
    let result = |(id, output, failed): &(&str, &str, bool)| ToolResult {
        id: (*id).into(),
        output: (*output).into(),
        failed: *failed,
        image: None,
    };
    Message::Results(outputs.iter().map(result).collect())
}

fn tools() -> Vec<Tool> {
    let tool = |name| Tool {
        name,
        description: "A tool.",
        input: json!({
            "type": "object",
            "properties": {"path": {"type": "string"}},
            "required": ["path"],
        }),
    };
    vec![tool("read"), tool("list")]
}

struct Chat {
    copilot: Copilot,
    model: Model,
    token: &'static str,
    history: Vec<Message>,
    shown: String,
}

impl Chat {
    fn new(copilot: Copilot) -> Self {
        Self {
            copilot,
            model: Model {
                id: "small".into(),
                ..Model::default()
            },
            token: "ghu_1",
            history: Vec::new(),
            shown: String::new(),
        }
    }

    /// Says something, and keeps what came back.
    async fn say(&mut self, message: Message) -> Result<Reply, ApiError> {
        self.history.push(message);
        let tools = tools();
        let ask = Ask {
            model: &self.model,
            system: "You are Lace.",
            tools: &tools,
            history: &self.history,
            effort: None,
        };
        let shown = &mut self.shown;
        let mut show = |delta: Delta| match delta {
            Delta::Text(text) => *shown += text,
            Delta::Thought(text) => *shown += &format!("({text})"),
        };
        let author = "copilot/small".to_owned();
        let asked = self.copilot.ask(self.token, author, &ask, &mut show);
        let reply = timeout(Duration::from_secs(60), asked).await.unwrap()?;
        self.history.push(Message::Agent(reply.clone()));
        Ok(reply)
    }
}

#[tokio::test]
async fn a_conversation_is_sent_only_once() {
    let mut first = says("Hello.");
    first.insert(
        0,
        event("assistant.reasoning_delta", json!({"deltaContent": "hm"})),
    );
    let played = Played::new([first, says("Yes.")]);
    let mut chat = Chat::new(played.copilot());
    let reply = chat.say(user("Hi")).await.unwrap();
    assert_eq!((&*reply.text, &*reply.author), ("Hello.", "copilot/small"));
    assert_eq!((reply.usage.input, reply.usage.output), (11, 7));
    assert_eq!(chat.shown, "(hm)Hello.");

    chat.say(user("Really?")).await.unwrap();
    let options = &played.calls("session.create")[..];
    assert_eq!(options.len(), 1);
    assert_eq!(options[0]["availableTools"], json!(["custom:*"]));
    assert_eq!(options[0]["systemMessage"]["content"], "You are Lace.");
    assert_eq!(options[0]["gitHubToken"], "ghu_1");
    assert_eq!(options[0]["tools"][1]["name"], "list");
    assert!(options[0].get("reasoningEffort").is_none());
    assert!(
        played
            .calls("session.history.importConversation")
            .is_empty()
    );
    let prompts = played.calls("session.send");
    let prompts: Vec<_> = prompts.iter().map(|it| &it["prompt"]).collect();
    assert_eq!(prompts, ["Hi", "Really?"]);
    let who = &played.calls("connect")[0]["clientInfo"];
    assert_eq!(who["editorName"], "lace-code");
}

#[tokio::test]
async fn tools_run_in_lace() {
    let played = Played::new([wants(&["read", "list"]), says("Done.")]);
    let mut chat = Chat::new(played.copilot());
    let reply = chat.say(user("Look")).await.unwrap();
    let calls: Vec<_> = reply.calls.iter().map(|it| (&*it.id, &*it.name)).collect();
    assert_eq!(calls, [("read", "read"), ("list", "list")]);
    assert_eq!(reply.calls[0].input, json!({"path": "a"}));

    let outputs = results(&[("read", "text", false), ("list", "no such folder", true)]);
    let reply = chat.say(outputs).await.unwrap();
    assert_eq!(reply.text, "Done.");
    assert_eq!(played.calls("session.create").len(), 1);
    let given = played.calls("session.tools.handlePendingToolCall");
    assert_eq!(given[0]["requestId"], "ask-read");
    assert_eq!(given[0]["result"]["resultType"], "success");
    assert_eq!(given[1]["requestId"], "ask-list");
    assert_eq!(given[1]["result"]["textResultForLlm"], "no such folder");
    assert_eq!(given[1]["result"]["resultType"], "failure");
    let allowed = played.calls("session.permissions.handlePendingPermissionRequest");
    assert_eq!(allowed.len(), 2);
}

#[tokio::test]
async fn a_call_that_the_engine_answers_itself_is_left_to_it() {
    let mut first = wants(&["read"]);
    first[0]["data"]["toolRequests"]
        .as_array_mut()
        .unwrap()
        .push(json!({"toolCallId": "odd", "name": "odd", "arguments": {}}));
    first.push(event(
        "tool.execution_complete",
        json!({"toolCallId": "odd"}),
    ));
    let mut chat = Chat::new(Played::new([first]).copilot());
    let reply = chat.say(user("Look")).await.unwrap();
    assert_eq!(reply.calls.len(), 1);
    assert_eq!(reply.calls[0].name, "read");
}

#[tokio::test]
async fn an_older_conversation_is_told_to_the_engine() {
    let played = Played::new([says("One."), says("Two."), wants(&["read"]), says("Three.")]);
    let mut chat = Chat::new(played.copilot());
    chat.say(user("1")).await.unwrap();
    // Back to the first message, as after an edit.
    chat.history.clear();
    chat.say(user("2")).await.unwrap();
    assert_eq!(played.calls("session.create").len(), 2);
    assert!(
        played
            .calls("session.history.importConversation")
            .is_empty()
    );
    chat.say(user("3")).await.unwrap();

    // The process was started again while a tool ran.
    chat.copilot.stop().await;
    chat.say(results(&[("read", "gone", true)])).await.unwrap();
    let told = played.calls("session.history.importConversation");
    let events = told[0]["events"].as_array().unwrap();
    let kinds: Vec<_> = events
        .iter()
        .map(|it| it["type"].as_str().unwrap())
        .collect();
    assert_eq!(
        kinds,
        [
            "user.message",
            "assistant.message",
            "user.message",
            "assistant.message",
            "tool.execution_start",
            "tool.execution_complete",
        ]
    );
    assert_eq!(events[0]["data"]["content"], "2");
    assert_eq!(events[5]["data"]["error"]["message"], "gone");
    let last = played.calls("session.send").pop().unwrap();
    assert_eq!(last["prompt"], "Continue.");
}

#[tokio::test]
async fn stopping_ends_the_request() {
    let played = Played::new([vec![], says("Again.")]);
    let mut chat = Chat::new(played.copilot());
    tokio::select! {
        _ = chat.say(user("Hi")) => panic!("nothing was said"),
        () = played.until("session.send") => {}
    }
    played.until("session.abort").await;
    played.until("session.destroy").await;
    chat.history.clear();
    assert_eq!(chat.say(user("Hi")).await.unwrap().text, "Again.");
}

#[tokio::test]
async fn problems_are_told_apart() {
    let error = |kind: &str| {
        let data = json!({"errorType": kind, "message": "Not today."});
        vec![
            event("session.error", data),
            event("session.idle", json!({})),
        ]
    };
    let ended = vec![json!("end")];
    let played = Played::new([
        error("authentication"),
        error("rate_limit"),
        ended,
        says("Back."),
    ]);
    let mut chat = Chat::new(played.copilot());
    let refused = chat.say(user("Hi")).await.unwrap_err();
    assert_eq!((refused.reason, refused.can_retry), (Reason::Key, false));
    assert!(refused.message.contains("Not today."));
    let limited = chat.say(user("Hi")).await.unwrap_err();
    assert_eq!((limited.reason, limited.can_retry), (Reason::Other, false));
    let ended = chat.say(user("Hi")).await.unwrap_err();
    assert!(ended.can_retry, "{}", ended.message);
    assert_eq!(chat.say(user("Hi")).await.unwrap().text, "Back.");
    assert_eq!(played.calls("connect").len(), 2);
}

#[tokio::test]
async fn another_token_gets_another_engine() {
    let played = Played::new([says("One."), says("Two.")]);
    let mut chat = Chat::new(played.copilot());
    chat.say(user("Hi")).await.unwrap();
    chat.token = "ghu_2";
    chat.say(user("Hi")).await.unwrap();
    assert_eq!(played.calls("connect").len(), 2);
    let tokens = played.calls("session.create");
    assert_eq!(tokens[1]["gitHubToken"], "ghu_2");
}

#[tokio::test]
async fn models_come_from_the_account() {
    let found = Played::default().copilot().models("ghu_1").await.unwrap();
    let names: Vec<_> = found.iter().map(|it| &*it.name).collect();
    assert_eq!(names, ["Small", "auto"]);
    assert_eq!((found[0].context, found[0].images), (Some(90), Some(true)));
    assert_eq!(found[0].efforts, ["low", "high"]);
    let nowhere = Copilot::default().models("ghu_1").await.unwrap_err();
    assert_eq!(nowhere.message, "Copilot is not available here.");
}

fn chunk(delta: Value, reason: Option<&str>) -> Value {
    json!({
        "id": "c", "object": "chat.completion.chunk", "created": 1, "model": "m",
        "choices": [{"index": 0, "delta": delta, "finish_reason": reason}],
        "usage": {"prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18},
    })
}

fn wants_tool(id: &str, name: &str) -> Answer {
    let call = json!({
        "index": 0, "id": id, "type": "function",
        "function": {"name": name, "arguments": "{\"path\": \"a\"}"},
    });
    stream(&[
        chunk(json!({"role": "assistant", "tool_calls": [call]}), None),
        chunk(json!({}), Some("tool_calls")),
    ])
}

fn says_text(text: &str) -> Answer {
    stream(&[
        chunk(json!({"role": "assistant", "content": text}), None),
        chunk(json!({}), Some("stop")),
    ])
}

/// The program itself, with a made-up service and without an account.
/// `LACE_COPILOT_ENGINE` is the folder it is installed to.
#[tokio::test]
#[ignore = "needs the installed engine"]
async fn the_real_engine_keeps_to_this() {
    let files = std::env::var_os("LACE_COPILOT_ENGINE").expect("LACE_COPILOT_ENGINE");
    let own = tempfile::tempdir().unwrap();
    let fake = Fake::new([
        wants_tool("call_1", "read"),
        wants_tool("call_2", "unknown"),
        says_text("Done."),
        says_text("Again.").hanging(),
        says_text("After a stop."),
        answer(400, "", json!({"error": {"message": "Not today."}})),
    ])
    .await;
    let more = json!({
        "capi": {"enabled": false},
        "defaultProvider": "byok",
        "providers": [{
            "name": "byok", "type": "openai", "baseUrl": fake.url,
            "wireApi": "completions", "apiKey": "k",
        }],
        "models": [{
            "id": "m", "provider": "byok", "maxContextWindowTokens": 100_000,
            "capabilities": {"supports": {"vision": true}},
        }],
    });
    let folder = own.path().to_owned();
    let copilot = Copilot::starting(Box::new(move || {
        let (files, own, more) = (files.clone(), folder.clone(), more.clone());
        Box::pin(async move {
            let mut engine = Engine::start(Path::new(&files), &own, "1.2.3").await?;
            engine.more = more;
            Ok(engine)
        })
    }));
    let mut chat = Chat::new(copilot);
    chat.model.id = "byok/m".into();

    let reply = chat.say(user("/compact is only text here")).await.unwrap();
    assert_eq!(reply.calls[0].name, "read");
    let first = fake.body(0);
    let said = first["messages"].as_array().unwrap();
    assert_eq!(said[0]["content"], "You are Lace.");
    assert!(said[1].to_string().contains("/compact is only text here"));
    assert_eq!(first["tools"].as_array().unwrap().len(), 2);

    // The failed result goes to the model, the unknown tool is answered by the engine.
    let mut failed = results(&[("call_1", "no such file", true)]);
    if let Message::Results(results) = &mut failed {
        results[0].image = Some(Image {
            mime: "image/png".into(),
            data: PIXEL.into(),
        });
    }
    let reply = chat.say(failed).await.unwrap();
    assert!(fake.body(1).to_string().contains(PIXEL), "{}", fake.body(1));
    assert_eq!((&*reply.text, reply.calls.len()), ("Done.", 0));
    assert!(
        fake.body(1)["messages"]
            .to_string()
            .contains("no such file")
    );
    assert!(fake.body(2)["messages"].to_string().contains("unknown"));

    let stopped = timeout(Duration::from_secs(3), chat.say(user("Wait"))).await;
    assert!(stopped.is_err());
    chat.history.pop();
    let reply = chat.say(user("Go on")).await.unwrap();
    assert_eq!(reply.text, "After a stop.");
    let error = chat.say(user("More")).await.unwrap_err();
    assert!(error.message.contains("Not today."), "{}", error.message);
    assert!(!error.can_retry);

    chat.copilot.stop().await;
    sleep(Duration::from_millis(200)).await;
    let left = std::fs::read_dir(own.path().join("run")).unwrap().count();
    assert_eq!(left, 0);
}
