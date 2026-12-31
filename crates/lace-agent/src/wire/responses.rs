//! OpenAI's Responses API. Nothing is stored there: the whole conversation
//! goes along with each request.

use std::collections::BTreeMap;

use serde_json::{Value, json};

use super::{Reader, data_url};
use crate::{
    chat::{Ask, Delta, Image, Message, Part, Reply, Stop, ToolCall, ToolResult},
    http::ApiError,
};

pub fn request(ask: &Ask, author: &str) -> Value {
    let mut input = Vec::new();
    for message in ask.history {
        match message {
            Message::User(parts) => input.push(json!({
                "role": "user",
                "content": parts.iter().filter_map(part).collect::<Vec<_>>(),
            })),
            Message::Agent(reply) => match reply.raw_for(author) {
                Some(raw) => input.extend_from_slice(raw),
                None => {
                    if !reply.text.is_empty() {
                        input.push(json!({"role": "assistant", "content": reply.text}));
                    }
                    input.extend(reply.calls.iter().map(|call| {
                        json!({
                            "type": "function_call",
                            "call_id": call.id,
                            "name": call.name,
                            "arguments": call.input.to_string(),
                        })
                    }));
                }
            },
            Message::Results(results) => input.extend(results.iter().map(|result| {
                json!({
                    "type": "function_call_output",
                    "call_id": result.id,
                    "output": output(result),
                })
            })),
        }
    }
    let mut body = json!({
        "model": ask.model.id,
        "stream": true,
        "store": false,
        "include": ["reasoning.encrypted_content"],
        "instructions": ask.system,
        "input": input,
    });
    if !ask.tools.is_empty() {
        body["tools"] = ask
            .tools
            .iter()
            .map(|tool| {
                json!({
                    "type": "function",
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": tool.input,
                    "strict": false,
                })
            })
            .collect();
    }
    if let Some(effort) = ask.effort {
        body["reasoning"] = json!({"effort": effort, "summary": "auto"});
    }
    body
}

fn output(result: &ToolResult) -> Value {
    let Some(Image { mime, data }) = &result.image else {
        return result.output.as_str().into();
    };
    json!([
        {"type": "input_text", "text": result.output},
        {"type": "input_image", "image_url": data_url(mime, data)},
    ])
}

fn part(part: &Part) -> Option<Value> {
    match part {
        Part::Text(text) => Some(json!({"type": "input_text", "text": text})),
        Part::Image { mime, data } => {
            Some(json!({"type": "input_image", "image_url": data_url(mime, data)}))
        }
        Part::Turn(_) => None,
    }
}

#[derive(Default)]
pub struct Responses {
    reply: Reply,
    items: BTreeMap<u64, Value>,
    is_over: bool,
}

impl Responses {
    fn end(&mut self, response: &Value) {
        let usage = &response["usage"];
        self.reply.usage.input = usage["input_tokens"].as_u64().unwrap_or(0);
        self.reply.usage.output = usage["output_tokens"].as_u64().unwrap_or(0);
        if self.items.is_empty()
            && let Some(output) = response["output"].as_array()
        {
            self.items = (0..).zip(output.iter().cloned()).collect();
        }
        self.is_over = true;
    }
}

impl Reader for Responses {
    fn take(&mut self, event: &Value, show: &mut dyn FnMut(Delta)) -> Result<(), ApiError> {
        let delta = event["delta"].as_str().unwrap_or_default();
        match event["type"].as_str().unwrap_or_default() {
            "response.output_text.delta" | "response.refusal.delta" => {
                self.reply.text.push_str(delta);
                show(Delta::Text(delta));
            }
            "response.reasoning_summary_text.delta" => show(Delta::Thought(delta)),
            // Several parts of a summary are separate paragraphs.
            "response.reasoning_summary_part.added"
                if event["summary_index"].as_u64().unwrap_or(0) > 0 =>
            {
                show(Delta::Thought("\n\n"));
            }
            "response.output_item.done" => {
                let index = event["output_index"]
                    .as_u64()
                    .unwrap_or(self.items.len() as u64);
                self.items.insert(index, event["item"].clone());
            }
            "response.completed" => self.end(&event["response"]),
            "response.incomplete" => {
                self.reply.stop = match event["response"]["incomplete_details"]["reason"].as_str() {
                    Some("content_filter") => Stop::Refused,
                    _ => Stop::Length,
                };
                self.end(&event["response"]);
            }
            "response.failed" => return Err(ApiError::read(&event["response"])),
            "error" => return Err(ApiError::read(event)),
            _ => {}
        }
        Ok(())
    }

    fn is_over(&self) -> bool {
        self.is_over
    }

    fn finish(self: Box<Self>) -> Reply {
        let mut reply = self.reply;
        for (_, mut item) in self.items {
            if item["type"] == "function_call" {
                let text = |name: &str| item[name].as_str().unwrap_or_default().to_owned();
                let call = ToolCall::new(text("call_id"), text("name"), &text("arguments"));
                if call.broken.is_some() {
                    item["arguments"] = "{}".into();
                }
                reply.calls.push(call);
            }
            reply.raw.push(item);
        }
        reply
    }
}
