use serde_json::{Value, json};

use super::*;
use crate::{
    chat::{Image, Message, Part, Stop, Tool, ToolCall, ToolResult, Usage},
    fake::{Answer, Fake, KEY, answer, events},
    http::Reason,
};

struct Turn {
    fake: Fake,
    service: Service,
    model: Model,
    history: Vec<Message>,
    shown: String,
}

impl Turn {
    async fn new(id: &str, wire: Wire, answers: impl IntoIterator<Item = Answer>) -> Self {
        let fake = Fake::new(answers).await;
        Self {
            service: fake.service(id, wire),
            fake,
            model: Model {
                id: "m".into(),
                adaptive: true,
                ..Model::default()
            },
            history: vec![Message::User(vec![Part::Text("hi".into())])],
            shown: String::new(),
        }
    }

    async fn ask(&mut self) -> Result<Reply, ApiError> {
        let tools = [Tool {
            name: "read",
            description: "Reads",
            input: json!({"type": "object"}),
        }];
        let ask = Ask {
            model: &self.model,
            system: "rules",
            tools: &tools,
            history: &self.history,
            effort: Some("high"),
        };
        let shown = &mut self.shown;
        self.service
            .ask(&Http::new(), &ask, &mut |delta| match delta {
                Delta::Text(text) => shown.push_str(text),
                Delta::Thought(text) => {
                    shown.push_str(&format!("({text})"));
                }
            })
            .await
    }

    /// Answers the calls of `reply`.
    fn go_on(&mut self, reply: Reply) {
        let results = reply
            .calls
            .iter()
            .map(|call| ToolResult {
                id: call.id.clone(),
                output: "found".into(),
                failed: false,
                image: None,
            })
            .collect();
        self.history.push(Message::Agent(reply));
        self.history.push(Message::Results(results));
    }
}

fn claude_answer() -> Answer {
    events(&[
        json!({"type": "message_start", "message": {"usage": {"input_tokens": 5, "cache_read_input_tokens": 90, "output_tokens": 1}}}),
        json!({"type": "content_block_start", "index": 0, "content_block": {"type": "thinking", "thinking": "", "signature": ""}}),
        json!({"type": "content_block_delta", "index": 0, "delta": {"type": "thinking_delta", "thinking": "hm"}}),
        json!({"type": "content_block_delta", "index": 0, "delta": {"type": "signature_delta", "signature": "S1"}}),
        json!({"type": "content_block_stop", "index": 0}),
        json!({"type": "ping"}),
        json!({"type": "content_block_start", "index": 1, "content_block": {"type": "text", "text": ""}}),
        json!({"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": "I "}}),
        json!({"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": "look"}}),
        json!({"type": "content_block_stop", "index": 1}),
        json!({"type": "content_block_start", "index": 2, "content_block": {"type": "tool_use", "id": "t1", "name": "read", "input": {}}}),
        json!({"type": "content_block_delta", "index": 2, "delta": {"type": "input_json_delta", "partial_json": "{\"path\""}}),
        json!({"type": "content_block_delta", "index": 2, "delta": {"type": "input_json_delta", "partial_json": ":\"a\"}"}}),
        json!({"type": "content_block_stop", "index": 2}),
        json!({"type": "message_delta", "delta": {"stop_reason": "tool_use"}, "usage": {"output_tokens": 7}}),
        json!({"type": "message_stop"}),
    ])
}

#[tokio::test]
async fn claude_gets_its_reasoning_back_unchanged() {
    let mut turn = Turn::new("claude", Wire::Claude, [claude_answer(), claude_answer()]).await;
    let reply = turn.ask().await.unwrap();
    assert_eq!(turn.shown, "(hm)I look");
    assert_eq!(reply.text, "I look");
    assert_eq!(reply.calls[0].input, json!({"path": "a"}));
    assert_eq!(
        reply.usage,
        Usage {
            input: 95,
            output: 7
        }
    );

    let first = turn.fake.body(0);
    assert_eq!(first["thinking"]["type"], "adaptive");
    assert_eq!(first["output_config"]["effort"], "high");
    assert_eq!(first["tools"][0]["name"], "read");
    turn.go_on(reply);
    turn.ask().await.unwrap();
    let messages = turn.fake.body(1)["messages"].clone();
    assert_eq!(
        messages[1]["content"],
        json!([
            {"type": "thinking", "thinking": "hm", "signature": "S1"},
            {"type": "text", "text": "I look"},
            {"type": "tool_use", "id": "t1", "name": "read", "input": {"path": "a"}},
        ])
    );
    assert_eq!(messages[2]["content"][0]["tool_use_id"], "t1");
    {
        let asked = turn.fake.asked.lock().unwrap();
        assert_eq!(asked[0].path, "/v1/messages");
        assert!(asked[0].headers.contains(&format!("x-api-key: {KEY}")));
    }

    // Another model must not see the signed reasoning.
    turn.model.id = "other".into();
    turn.ask().await.unwrap_err();
    let content = turn.fake.body(2)["messages"][1]["content"].clone();
    assert_eq!(content[0]["type"], "text");
    assert_eq!(content[1]["type"], "tool_use");
}

#[tokio::test]
async fn openai_gets_all_items_back() {
    let reasoning =
        json!({"type": "reasoning", "id": "r1", "encrypted_content": "E", "summary": []});
    let call = json!({"type": "function_call", "id": "f1", "call_id": "c1", "name": "read", "arguments": "{\"path\":\"a\"}"});
    let script = [
        json!({"type": "response.created", "response": {}}),
        json!({"type": "response.reasoning_summary_text.delta", "delta": "hm"}),
        json!({"type": "response.output_item.done", "output_index": 0, "item": reasoning}),
        json!({"type": "response.output_text.delta", "delta": "ok"}),
        json!({"type": "response.output_item.done", "output_index": 1, "item": call}),
        json!({"type": "response.completed", "response": {"usage": {"input_tokens": 9, "output_tokens": 2}}}),
    ];
    let mut turn = Turn::new(
        "openai",
        Wire::Responses,
        [events(&script), events(&script)],
    )
    .await;
    let reply = turn.ask().await.unwrap();
    assert_eq!(turn.shown, "(hm)ok");
    assert_eq!(reply.calls[0].id, "c1");
    assert_eq!(
        reply.usage,
        Usage {
            input: 9,
            output: 2
        }
    );
    turn.go_on(reply);
    turn.ask().await.unwrap();
    let body = turn.fake.body(1);
    assert_eq!(body["store"], false);
    assert_eq!(body["reasoning"]["effort"], "high");
    assert_eq!(body["input"][1], reasoning);
    assert_eq!(body["input"][2], call);
    assert_eq!(
        body["input"][3],
        json!({"type": "function_call_output", "call_id": "c1", "output": "found"})
    );
}

#[tokio::test]
async fn gemini_gets_the_signature_of_its_calls_back() {
    let signature = json!({"google": {"thought_signature": "G"}});
    let script = [
        json!({"choices": [{"delta": {"role": "assistant", "content": "Let me"}}]}),
        json!({"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "c1", "type": "function", "function": {"name": "read", "arguments": "{\"path\":\"a\"}"}, "extra_content": signature}]}}]}),
        // A second call with the same index.
        json!({"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "c2", "type": "function", "function": {"name": "read", "arguments": "{}"}}]}, "finish_reason": "tool_calls"}]}),
        json!({"choices": [], "usage": {"prompt_tokens": 4, "completion_tokens": 3}}),
    ];
    let mut turn = Turn::new(
        "gemini",
        Wire::Completions,
        [events(&script), events(&script)],
    )
    .await;
    let reply = turn.ask().await.unwrap();
    assert_eq!(turn.shown, "Let me");
    assert_eq!(reply.calls.len(), 2);
    assert_eq!(
        reply.usage,
        Usage {
            input: 4,
            output: 3
        }
    );
    turn.go_on(reply);
    turn.ask().await.unwrap();
    let messages = turn.fake.body(1)["messages"].clone();
    assert_eq!(messages[0], json!({"role": "system", "content": "rules"}));
    assert_eq!(messages[2]["tool_calls"][0]["extra_content"], signature);
    assert_eq!(messages[2]["tool_calls"][1]["id"], "c2");
    assert_eq!(
        messages[4],
        json!({"role": "tool", "tool_call_id": "c2", "content": "found"})
    );
}

#[tokio::test]
async fn calls_can_come_in_pieces_and_broken() {
    let piece = |delta: Value| json!({"choices": [{"delta": {"tool_calls": [delta]}}]});
    let mut turn = Turn::new(
        "own",
        Wire::Completions,
        [events(&[
            json!({"choices": [{"delta": {"reasoning_content": "hm"}}]}),
            piece(json!({"index": 0, "id": "a", "function": {"name": "read", "arguments": ""}})),
            piece(
                json!({"index": 1, "id": "b", "function": {"name": "read", "arguments": "{\"pa"}}),
            ),
            piece(json!({"index": 0, "function": {"arguments": "{\"path\":"}})),
            piece(json!({"index": 0, "id": "", "function": {"name": null, "arguments": "\"x\"}"}})),
            json!({"choices": [{"delta": {}, "finish_reason": "length"}]}),
        ])],
    )
    .await;
    let reply = turn.ask().await.unwrap();
    assert_eq!(reply.stop, Stop::Length);
    assert_eq!(reply.calls[0].input, json!({"path": "x"}));
    assert_eq!(reply.calls[1].broken.as_deref(), Some("{\"pa"));
    assert_eq!(reply.raw[0]["tool_calls"][1]["function"]["arguments"], "{}");
    assert_eq!(reply.raw[0]["reasoning_content"], "hm");
}

#[tokio::test]
async fn failures_are_told_without_the_key() {
    let mut turn = Turn::new("claude", Wire::Claude, [
        answer(401, "", json!({"error": {"type": "authentication_error", "message": format!("bad key {KEY}")}})),
        answer(429, "retry-after: 7\r\n", json!({"error": {"type": "rate_limit_error", "message": "slow"}})),
        events(&[
            json!({"type": "message_start", "message": {"usage": {}}}),
            json!({"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}),
        ]),
        events(&[json!({"type": "message_start", "message": {"usage": {}}})]),
    ])
    .await;
    let key = turn.ask().await.unwrap_err();
    assert_eq!(
        (key.reason, key.message.as_str()),
        (Reason::Key, "bad key …")
    );
    let busy = turn.ask().await.unwrap_err();
    assert_eq!(busy.retry_after.unwrap().as_secs(), 7);
    let overloaded = turn.ask().await.unwrap_err();
    assert!(overloaded.can_retry && overloaded.message == "Overloaded");
    assert!(turn.ask().await.unwrap_err().can_retry);
}

#[tokio::test]
async fn lists_hold_only_models_that_can_chat() {
    let supported = json!({"supported": true});
    let claude = json!({"data": [{
        "id": "claude-x", "display_name": "Claude X", "max_input_tokens": 1000, "max_tokens": 64,
        "capabilities": {
            "effort": {"supported": true, "low": supported, "high": supported, "max": {"supported": false}},
            "image_input": supported,
            "thinking": {"supported": true, "types": {"adaptive": supported}},
        },
    }]});
    let fake = Fake::new([
        answer(200, "", claude),
        answer(200, "", json!({"data": [
            {"id": "gpt-6", "created": 1}, {"id": "gpt-6.1", "created": 2}, {"id": "gpt-image-2", "created": 3},
            {"id": "text-embedding-4", "created": 4}, {"id": "o5", "created": 0}, {"id": "omni-moderation", "created": 5},
        ]})),
        answer(200, "", json!({"data": [{"id": "models/gemini-4-pro"}, {"id": "models/gemini-4-tts"}, {"id": "models/veo-4"}]})),
        answer(200, "", json!({"data": [{"id": "a/b", "name": "B", "context_length": 5}]})),
    ])
    .await;
    let http = Http::new();
    let models = fake
        .service("claude", Wire::Claude)
        .models(&http)
        .await
        .unwrap();
    assert_eq!(models[0].efforts, ["low", "high"]);
    assert!(models[0].adaptive && models[0].images == Some(true));
    let ids = |models: Vec<Model>| models.into_iter().map(|model| model.id).collect::<Vec<_>>();
    let openai = fake
        .service("openai", Wire::Responses)
        .models(&http)
        .await
        .unwrap();
    assert_eq!(ids(openai), ["gpt-6.1", "gpt-6", "o5"]);
    let gemini = fake
        .service("gemini", Wire::Completions)
        .models(&http)
        .await
        .unwrap();
    assert_eq!(ids(gemini), ["gemini-4-pro"]);
    let own = fake
        .service("own", Wire::Completions)
        .models(&http)
        .await
        .unwrap();
    assert_eq!((own[0].name.as_str(), own[0].context), ("B", Some(5)));
}

#[tokio::test]
async fn text_shows_while_the_service_still_writes() {
    let start = json!({"type": "response.output_text.delta", "delta": "wait"});
    let mut turn = Turn::new("openai", Wire::Responses, [events(&[start]).hanging()]).await;
    let asked = tokio::time::timeout(std::time::Duration::from_millis(500), turn.ask()).await;
    assert!(asked.is_err());
    assert_eq!(turn.shown, "wait");
}

#[tokio::test]
async fn pictures_of_tools_are_sent() {
    let result = |id: &str, image: Option<Image>| ToolResult {
        id: id.into(),
        output: "found".into(),
        failed: false,
        image,
    };
    for (id, wire) in [
        ("claude", Wire::Claude),
        ("openai", Wire::Responses),
        ("other", Wire::Completions),
    ] {
        let mut turn = Turn::new(id, wire, [events(&[])]).await;
        let calls = ["a", "b"].map(|id| ToolCall::new(id, "read", "{}"));
        turn.history.push(Message::Agent(Reply {
            calls: calls.into(),
            ..Reply::default()
        }));
        let image = Image {
            mime: "image/jpeg".into(),
            data: "AAAA".into(),
        };
        turn.history.push(Message::Results(vec![
            result("a", Some(image)),
            result("b", None),
        ]));
        let _ = turn.ask().await;
        let body = turn.fake.body(0);
        let url = "data:image/jpeg;base64,AAAA";
        match wire {
            Wire::Claude => {
                let results = &body["messages"].as_array().unwrap().last().unwrap()["content"];
                assert_eq!(results[0]["content"][1]["source"]["data"], "AAAA");
                assert_eq!(results[1]["content"], "found");
            }
            Wire::Responses => {
                let input = body["input"].as_array().unwrap();
                let results = &input[input.len() - 2..];
                assert_eq!(results[0]["output"][1]["image_url"], url);
                assert_eq!(results[1]["output"], "found");
            }
            _ => {
                let messages = body["messages"].as_array().unwrap();
                let end = &messages[messages.len() - 3..];
                assert_eq!(
                    (&end[0]["role"], &end[1]["role"]),
                    (&json!("tool"), &json!("tool"))
                );
                assert_eq!(end[2]["role"], "user");
                assert_eq!(end[2]["content"][1]["image_url"]["url"], url);
            }
        }
    }
}

/// Costs nothing, because no service accepts the key.
#[tokio::test]
#[ignore = "needs the internet"]
async fn real_services_refuse_a_wrong_key() {
    for (id, wire, url) in [
        ("claude", Wire::Claude, "https://api.anthropic.com/v1"),
        ("openai", Wire::Responses, "https://api.openai.com/v1"),
        (
            "gemini",
            Wire::Completions,
            "https://generativelanguage.googleapis.com/v1beta/openai",
        ),
    ] {
        let service = Service {
            id: id.into(),
            wire,
            url: url.into(),
            key: KEY.into(),
        };
        let error = service.models(&Http::new()).await.unwrap_err();
        println!("{id}: {error:?}");
        assert_eq!(error.reason, Reason::Key, "{id}");
    }
}
