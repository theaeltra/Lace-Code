//! An app that talks to the server over a pair of pipes.

use std::fs;

use serde_json::{Value, json};
use tempfile::TempDir;
use tokio::{io::duplex, sync::mpsc, time::timeout};

use super::*;
use crate::{
    fake::{Answer, Fake, KEY, answer, events},
    tests::{calls, says},
};

const TIMEOUT: Duration = Duration::from_secs(20);

struct App {
    peer: Peer,
    incoming: mpsc::UnboundedReceiver<Incoming>,
}

/// A home folder with a project, and the place for conversations.
fn home() -> TempDir {
    let home = TempDir::new().unwrap();
    fs::create_dir(home.path().join("p")).unwrap();
    fs::write(home.path().join("p/a.txt"), "one\n").unwrap();
    home
}

fn models(ids: &[&str]) -> Answer {
    let models: Vec<Value> = ids.iter().map(|id| json!({"id": id})).collect();
    answer(200, "", json!({"data": models}))
}

fn service(fake: &Fake) -> Value {
    json!({"id": "other", "name": "Other", "wire": "completions", "url": fake.url, "key": KEY})
}

impl App {
    fn start(home: &TempDir) -> Self {
        let (output, server_input) = duplex(1 << 20);
        let (server_output, input) = duplex(1 << 20);
        let store = Store::new(home.path().join("conversations")).unwrap();
        let own = Peer::new(server_output);
        let server = Server::new(own.clone(), Http::new(), "1", store, home.path().into());
        tokio::spawn(async move {
            own.read(server_input, |incoming| server.receive(incoming))
                .await;
        });
        let peer = Peer::new(output);
        let (sender, incoming) = mpsc::unbounded_channel();
        let reader = peer.clone();
        tokio::spawn(async move {
            reader
                .read(input, |incoming| {
                    let _ = sender.send(incoming);
                })
                .await;
        });
        Self { peer, incoming }
    }

    async fn call(&self, method: &str, params: Value) -> Result<Value, AgentError> {
        timeout(TIMEOUT, self.peer.call(method, params))
            .await
            .expect("no answer")
    }

    async fn sign_in(&self, services: Value) -> Result<Value, AgentError> {
        let params = json!({"methodId": "key", "_meta": {"services": services}});
        self.call("authenticate", params).await
    }

    async fn open(&self, home: &TempDir) -> (String, Value) {
        let params = json!({"cwd": home.path().join("p"), "mcpServers": []});
        let answer = self.call("session/new", params).await.unwrap();
        (
            answer["sessionId"].as_str().unwrap().into(),
            answer["configOptions"].clone(),
        )
    }

    /// Sends a message without waiting for the end of the turn.
    fn prompt(&self, id: &str, text: &str) -> tokio::task::JoinHandle<Result<Value, AgentError>> {
        let peer = self.peer.clone();
        let params = json!({"sessionId": id, "prompt": [{"type": "text", "text": text}]});
        tokio::spawn(async move { peer.call("session/prompt", params).await })
    }

    /// Sends a message with the number of its turn, and waits for the end.
    async fn turn(&self, id: &str, number: u64, text: &str) {
        let params = json!({
            "sessionId": id,
            "prompt": [{"type": "text", "text": text}],
            "_meta": {"lace": {"turn": number}},
        });
        self.call("session/prompt", params).await.unwrap();
    }

    async fn rewind(&self, id: &str, turn: u64) -> Result<Value, AgentError> {
        let params = json!({"sessionId": id, "turn": turn});
        self.call("_lace/rewind", params).await
    }

    /// The next message that contains this text.
    async fn until(&mut self, text: &str) -> Incoming {
        loop {
            let incoming = timeout(TIMEOUT, self.incoming.recv())
                .await
                .expect("nothing came")
                .expect("the server has ended");
            let is_wanted = match &incoming {
                Incoming::Request { method, params, .. }
                | Incoming::Notification { method, params } => {
                    method.contains(text) || params.to_string().contains(text)
                }
                Incoming::Noise(line) => panic!("noise: {line}"),
            };
            if is_wanted {
                return incoming;
            }
        }
    }
}

async fn ended(turn: tokio::task::JoinHandle<Result<Value, AgentError>>) -> Value {
    let answer = timeout(TIMEOUT, turn).await.expect("the turn goes on");
    answer.unwrap().unwrap()["stopReason"].clone()
}

fn option<'a>(options: &'a Value, id: &str) -> &'a Value {
    let mut options = options.as_array().unwrap().iter();
    options.find(|option| option["id"] == id).unwrap()
}

/// Every stored byte below a folder.
fn stored(folder: &Path) -> String {
    let mut text = String::new();
    for entry in fs::read_dir(folder).unwrap() {
        let bytes = fs::read(entry.unwrap().path()).unwrap();
        text += &String::from_utf8_lossy(&bytes);
    }
    text
}

#[tokio::test]
async fn a_conversation_goes_on_after_a_restart() {
    let home = home();
    let fake = Fake::new([
        models(&["m"]),
        calls(&[("write_file", json!({"path": "new.txt", "content": "x"}))]),
        says("Written."),
        models(&["m"]),
        says("I know."),
    ])
    .await;
    let mut app = App::start(&home);
    let about = app.call("initialize", json!({})).await.unwrap();
    assert_eq!(about["authMethods"][0]["id"], METHOD);
    let params = json!({"cwd": home.path().join("p"), "mcpServers": []});
    let refused = app.call("session/new", params).await.unwrap_err();
    assert_eq!(refused.code, AUTH_REQUIRED);

    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, options) = app.open(&home).await;
    assert_eq!(option(&options, "model")["currentValue"], "other/m");
    assert_eq!(option(&options, "mode")["currentValue"], "ask");

    let turn = app.prompt(&id, "Write a file.");
    let Incoming::Request {
        id: question,
        params,
        ..
    } = app.until("request_permission").await
    else {
        panic!("no question")
    };
    assert_eq!(params["toolCall"]["content"][0]["type"], "diff");
    assert!(!home.path().join("p/new.txt").exists());
    let answer = json!({"outcome": {"outcome": "selected", "optionId": "auto"}});
    app.peer.answer(&question, &answer);
    let Incoming::Notification { params, .. } = app.until("config_option_update").await else {
        panic!("no update")
    };
    let options = &params["update"]["configOptions"];
    assert_eq!(option(options, "mode")["currentValue"], "auto");
    app.until("Written.").await;
    assert_eq!(ended(turn).await, "end_turn");
    let written = fs::read_to_string(home.path().join("p/new.txt")).unwrap();
    assert_eq!(written, "x");
    drop(app);

    let app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let params = json!({"sessionId": id, "cwd": home.path().join("p"), "mcpServers": []});
    let resumed = app.call("session/resume", params).await.unwrap();
    let mode = option(&resumed["configOptions"], "mode");
    assert_eq!(mode["currentValue"], "auto");
    assert_eq!(ended(app.prompt(&id, "What did I ask?")).await, "end_turn");
    assert!(
        fake.body(4)["messages"]
            .to_string()
            .contains("Write a file.")
    );

    let stored = stored(&home.path().join("conversations"));
    assert!(stored.contains("Write a file.") && !stored.contains(KEY));
}

#[tokio::test]
async fn a_wrong_key_is_named_and_other_services_still_work() {
    let home = home();
    let refusal = || answer(401, "", json!({"error": {"message": format!("bad {KEY}")}}));
    let bad = Fake::new([refusal(), refusal()]).await;
    let good = Fake::new([models(&["m"])]).await;
    let mut app = App::start(&home);
    let mut wrong = service(&bad);
    wrong["id"] = json!("wrong");
    wrong["name"] = json!("Wrong");

    let error = app.sign_in(json!([wrong])).await.unwrap_err();
    assert_eq!(error.code, AUTH_REQUIRED);
    assert!(error.message.starts_with("Wrong: ") && !error.message.contains(KEY));

    app.sign_in(json!([wrong, service(&good)])).await.unwrap();
    let (_, options) = app.open(&home).await;
    assert_eq!(
        option(&options, "model")["options"]
            .as_array()
            .unwrap()
            .len(),
        1
    );
    app.until("Wrong: ").await;

    // Without services, nothing can be used any more.
    app.sign_in(json!([])).await.unwrap();
    let params = json!({"cwd": home.path().join("p")});
    let error = app.call("session/new", params).await.unwrap_err();
    assert_eq!(error.code, AUTH_REQUIRED);
}

#[tokio::test]
async fn a_model_can_be_named_when_there_is_no_list() {
    let home = home();
    let fake = Fake::new([answer(404, "", json!({}))]).await;
    let app = App::start(&home);
    let mut own = service(&fake);
    own["model"] = json!("mine");
    app.sign_in(json!([own])).await.unwrap();
    let (_, options) = app.open(&home).await;
    assert_eq!(option(&options, "model")["currentValue"], "other/mine");
}

#[tokio::test]
async fn choices_are_checked_and_remembered_except_for_rights() {
    let home = home();
    let fake = Fake::new([models(&["a", "b"])]).await;
    let app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    let choose = |option: &str, value: &str| {
        let params = json!({"sessionId": id, "configId": option, "value": value});
        app.call("session/set_config_option", params)
    };
    choose("model", "other/none").await.unwrap_err();
    choose("model", "other/a").await.unwrap();
    let options = choose("model", "other/b").await.unwrap()["configOptions"].clone();
    assert_eq!(option(&options, "model")["currentValue"], "other/b");
    for mode in ["auto", "full"] {
        let options = choose("mode", mode).await.unwrap()["configOptions"].clone();
        assert_eq!(option(&options, "mode")["currentValue"], mode);
    }
    assert!(choose("mode", "wild").await.is_err());
    let options = choose("mode", "edit").await.unwrap()["configOptions"].clone();
    assert_eq!(option(&options, "mode")["currentValue"], "edit");

    let (_, options) = app.open(&home).await;
    assert_eq!(option(&options, "model")["currentValue"], "other/b");
    assert_eq!(option(&options, "mode")["currentValue"], "ask");
}

#[tokio::test]
async fn a_cancelled_turn_ends_and_the_next_one_starts() {
    let home = home();
    let start = json!({"choices": [{"index": 0, "delta": {"content": "Well"}}]});
    let fake = Fake::new([
        models(&["m"]),
        events(&[start]).hanging(),
        says("Here again."),
    ])
    .await;
    let mut app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    let turn = app.prompt(&id, "Go.");
    app.until("Well").await;
    let params = json!({"sessionId": id, "prompt": [{"type": "text", "text": "More."}]});
    app.call("session/prompt", params).await.unwrap_err();
    app.peer.notify("session/cancel", json!({"sessionId": id}));
    assert_eq!(ended(turn).await, "cancelled");
    assert_eq!(ended(app.prompt(&id, "Again.")).await, "end_turn");
}

#[tokio::test]
async fn a_message_can_be_taken_back() {
    let home = home();
    let fake = Fake::new([
        models(&["m"]),
        says("First answer."),
        says("Second answer."),
        says("Third answer."),
        models(&["m"]),
        says("Fourth answer."),
        says("A summary."),
        says("Fifth answer."),
    ])
    .await;
    let app = App::start(&home);
    let about = app.call("initialize", json!({})).await.unwrap();
    assert_eq!(about["agentCapabilities"]["_meta"]["lace"]["rewind"], true);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    app.turn(&id, 1, "Red.").await;
    app.turn(&id, 5, "Green.").await;
    app.rewind(&id, 5).await.unwrap();
    app.turn(&id, 9, "Blue.").await;
    let sent = fake.body(3)["messages"].to_string();
    assert!(sent.contains("Red.") && sent.contains("First answer.") && sent.contains("Blue."));
    assert!(!sent.contains("Green.") && !sent.contains("Second answer."));
    // A message that never arrived takes nothing with it.
    app.rewind(&id, 12).await.unwrap();
    drop(app);

    let app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let params = json!({"sessionId": id, "cwd": home.path().join("p"), "mcpServers": []});
    app.call("session/resume", params).await.unwrap();
    app.rewind(&id, 9).await.unwrap();
    app.turn(&id, 13, "Black.").await;
    let sent = fake.body(5)["messages"].to_string();
    assert!(sent.contains("Red.") && !sent.contains("Blue."));

    // What is in a summary cannot be taken back.
    app.turn(&id, 17, "/compact").await;
    app.rewind(&id, 13).await.unwrap_err();
    app.turn(&id, 20, "White.").await;
    let sent = fake.body(7)["messages"].to_string();
    assert!(sent.contains("A summary.") && !sent.contains("Black."));
    assert!(!sent.contains("/compact"));
    app.rewind(&id, 13).await.unwrap_err();
    app.rewind(&id, 20).await.unwrap();
}

#[tokio::test]
async fn nothing_is_taken_back_during_a_turn() {
    let home = home();
    let start = json!({"choices": [{"index": 0, "delta": {"content": "Well"}}]});
    let fake = Fake::new([models(&["m"]), events(&[start]).hanging()]).await;
    let mut app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    let turn = app.prompt(&id, "Go.");
    app.until("Well").await;
    app.rewind(&id, 0).await.unwrap_err();
    app.peer.notify("session/cancel", json!({"sessionId": id}));
    assert_eq!(ended(turn).await, "cancelled");
}

#[tokio::test]
async fn commands_are_announced_and_expanded() {
    let home = home();
    fs::create_dir_all(home.path().join("p/.lace/commands")).unwrap();
    fs::write(
        home.path().join("p/.lace/commands/greet.md"),
        "Say hello to $ARGUMENTS.",
    )
    .unwrap();
    let fake = Fake::new([models(&["m"]), says("Hello.")]).await;
    let mut app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    let Incoming::Notification { params, .. } = app.until("available_commands_update").await else {
        panic!("no announcement")
    };
    assert_eq!(params["sessionId"], id.as_str());
    assert_eq!(params["update"]["availableCommands"][1]["name"], "greet");
    app.turn(&id, 1, "/greet Rust").await;
    let sent = fake.body(1)["messages"].to_string();
    assert!(sent.contains("Say hello to Rust.") && !sent.contains("/greet"));
}

#[tokio::test]
async fn skills_are_announced_started_and_read() {
    let home = home();
    let read = || calls(&[("read_skill", json!({"name": "principle-prove-it-works"}))]);
    let fake = Fake::new([models(&["m"]), read(), says("Because.")]).await;
    let mut app = App::start(&home);
    let given = json!({
        "methodId": "key",
        "_meta": {"services": [service(&fake)], "skills": {"off": ["how"]}},
    });
    app.call("authenticate", given).await.unwrap();
    let (id, _) = app.open(&home).await;
    let Incoming::Notification { params, .. } = app.until("available_commands_update").await else {
        panic!("no announcement")
    };
    let names: Vec<_> = params["update"]["availableCommands"]
        .as_array()
        .unwrap()
        .iter()
        .map(|command| command["name"].as_str().unwrap())
        .collect();
    assert!(
        names.contains(&"why") && !names.contains(&"how"),
        "{names:?}"
    );

    app.turn(&id, 1, "/why this file").await;
    let asked = fake.body(1);
    assert!(asked["tools"].to_string().contains("read_skill"));
    assert!(asked["messages"].to_string().contains("this file"));
    let guide = GUIDE.lines().next().unwrap();
    let sent = fake.body(2)["messages"].to_string();
    assert!(sent.contains("principle-prove-it-works"));
    assert_eq!(sent.matches(guide).count(), 1, "the guide is sent once");
}

#[tokio::test]
async fn skills_stay_away_when_they_are_off() {
    let home = home();
    let fake = Fake::new([models(&["m"]), says("Hello.")]).await;
    let app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    app.turn(&id, 1, "/why this file").await;
    let sent = fake.body(1);
    assert!(!sent["tools"].to_string().contains("read_skill"));
    let guide = GUIDE.lines().next().unwrap();
    assert!(!sent["messages"].to_string().contains(guide));
}

#[tokio::test]
async fn questions_need_an_app_that_shows_forms() {
    let home = home();
    let ask = || calls(&[("ask_user", json!({"question": "Which color?"}))]);
    let fake = Fake::new([models(&["m"]), says("Fine."), ask(), says("Red it is.")]).await;
    let mut app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    app.turn(&id, 1, "Hello.").await;
    assert!(!fake.body(1)["tools"].to_string().contains("ask_user"));

    let params = json!({"clientCapabilities": {"elicitation": {"form": {}}}});
    app.call("initialize", params).await.unwrap();
    let turn = app.prompt(&id, "Paint.");
    let Incoming::Request {
        id: question,
        params,
        ..
    } = app.until("elicitation/create").await
    else {
        panic!("no question")
    };
    assert_eq!(params["message"], "Which color?");
    let answer = json!({"action": "accept", "content": {"answer": "red"}});
    app.peer.answer(&question, &answer);
    assert_eq!(ended(turn).await, "end_turn");
    let sent = fake.body(3)["messages"].to_string();
    assert!(sent.contains("The user answered: red"));
}

#[tokio::test]
async fn the_browser_needs_an_app_that_has_one() {
    let home = home();
    let open = || {
        calls(&[(
            "browser",
            json!({"action": "open", "url": "localhost:3000"}),
        )])
    };
    let fake = Fake::new([models(&["m"]), says("Fine."), open(), says("Works.")]).await;
    let mut app = App::start(&home);
    app.sign_in(json!([service(&fake)])).await.unwrap();
    let (id, _) = app.open(&home).await;
    app.turn(&id, 1, "Hello.").await;
    assert!(!fake.body(1)["tools"].to_string().contains("browser"));

    let params = json!({"clientCapabilities": {"_meta": {"lace": {"browser": true}}}});
    app.call("initialize", params).await.unwrap();
    let mode = json!({"sessionId": id, "configId": "mode", "value": "full"});
    app.call("session/set_config_option", mode).await.unwrap();
    let turn = app.prompt(&id, "Test it.");
    let Incoming::Request {
        id: request,
        params,
        ..
    } = app.until("_lace/browser").await
    else {
        panic!("no request")
    };
    assert_eq!(params["sessionId"], id);
    assert_eq!(params["url"], "http://localhost:3000");
    let page = json!({"url": "http://localhost:3000/", "text": "Welcome"});
    app.peer.answer(&request, &page);
    assert_eq!(ended(turn).await, "end_turn");
    assert!(fake.body(3)["messages"].to_string().contains("Welcome"));
}

#[test]
fn attachments_become_text() {
    let parts = parts(&json!([
        {"type": "text", "text": "Look."},
        {"type": "resource_link", "uri": "file:///h/a%20b.rs", "name": "a b.rs"},
        {"type": "resource", "resource": {"uri": "file:///h/c.md", "text": "```\nx\n```"}},
        {"type": "audio", "data": ""},
    ]));
    let Part::Text(link) = &parts[1] else {
        panic!("no text")
    };
    assert_eq!(link, "Attached file: /h/a b.rs");
    let Part::Text(content) = &parts[2] else {
        panic!("no text")
    };
    assert_eq!(content, "From /h/c.md:\n````\n```\nx\n```\n````");
    assert_eq!(parts.len(), 3);
}
