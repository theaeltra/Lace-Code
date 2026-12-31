//! Claude's Messages API.

use serde_json::{Value, json};

use super::{Reader, add_text, data_of};
use crate::{
    chat::{Ask, Delta, Image, Message, Model, Part, Reply, Stop, ToolCall, ToolResult},
    http::ApiError,
};

const MAX_OUTPUT: u64 = 32_000;

pub fn request(ask: &Ask, author: &str) -> Value {
    let mut messages = Vec::new();
    for message in ask.history {
        let (role, content) = match message {
            Message::User(parts) => ("user", parts.iter().filter_map(part).collect()),
            Message::Agent(reply) => (
                "assistant",
                match reply.raw_for(author) {
                    Some(raw) => raw.to_vec(),
                    None => rebuilt(reply),
                },
            ),
            Message::Results(results) => (
                "user",
                results
                    .iter()
                    .map(|result| {
                        json!({
                            "type": "tool_result",
                            "tool_use_id": clean(&result.id),
                            "content": output(result),
                            "is_error": result.failed,
                        })
                    })
                    .collect::<Vec<_>>(),
            ),
        };
        if !content.is_empty() {
            messages.push(json!({"role": role, "content": content}));
        }
    }
    let mut body = json!({
        "model": ask.model.id,
        "max_tokens": ask.model.max_output.unwrap_or(8_192).min(MAX_OUTPUT),
        "stream": true,
        "system": ask.system,
        "messages": messages,
        "cache_control": {"type": "ephemeral"},
    });
    if !ask.tools.is_empty() {
        body["tools"] = ask
            .tools
            .iter()
            .map(|tool| {
                json!({
                    "name": tool.name,
                    "description": tool.description,
                    "input_schema": tool.input,
                })
            })
            .collect();
    }
    if ask.model.adaptive {
        body["thinking"] = json!({"type": "adaptive", "display": "summarized"});
    }
    if let Some(effort) = ask.effort {
        body["output_config"] = json!({"effort": effort});
    }
    body
}

fn part(part: &Part) -> Option<Value> {
    match part {
        Part::Text(text) => Some(json!({"type": "text", "text": text})),
        Part::Image { mime, data } => Some(json!({
            "type": "image",
            "source": {"type": "base64", "media_type": mime, "data": data},
        })),
        Part::Turn(_) => None,
    }
}

fn output(result: &ToolResult) -> Value {
    let Some(Image { mime, data }) = &result.image else {
        return result.output.as_str().into();
    };
    json!([
        {"type": "text", "text": result.output},
        {
            "type": "image",
            "source": {"type": "base64", "media_type": mime, "data": data},
        },
    ])
}

/// An answer of another model, or one that was cut off.
fn rebuilt(reply: &Reply) -> Vec<Value> {
    let mut content = Vec::new();
    // Text of only blanks is refused.
    if !reply.text.trim().is_empty() {
        content.push(json!({"type": "text", "text": reply.text.trim_end()}));
    }
    content.extend(reply.calls.iter().map(|call| {
        json!({
            "type": "tool_use",
            "id": clean(&call.id),
            "name": call.name,
            "input": call.input,
        })
    }));
    content
}

/// Other services use characters that Claude does not take.
fn clean(id: &str) -> String {
    id.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' {
                c
            } else {
                '_'
            }
        })
        .collect()
}

pub fn models(answer: &Value) -> Vec<Model> {
    data_of(answer)
        .filter_map(|model| {
            let can = &model["capabilities"];
            let is = |value: &Value| value["supported"].as_bool() == Some(true);
            Some(Model {
                id: model["id"].as_str()?.into(),
                name: model["display_name"]
                    .as_str()
                    .unwrap_or(model["id"].as_str()?)
                    .into(),
                context: model["max_input_tokens"].as_u64(),
                max_output: model["max_tokens"].as_u64(),
                efforts: ["low", "medium", "high", "xhigh", "max"]
                    .into_iter()
                    .filter(|effort| is(&can["effort"]) && is(&can["effort"][*effort]))
                    .map(Into::into)
                    .collect(),
                images: can["image_input"]["supported"].as_bool(),
                adaptive: is(&can["thinking"]["types"]["adaptive"]),
            })
        })
        .collect()
}

#[derive(Default)]
pub struct Claude {
    reply: Reply,
    /// JSON of the tool call that is being written.
    input: String,
    is_over: bool,
}

impl Claude {
    fn block(&mut self, event: &Value) -> Option<&mut Value> {
        self.reply.raw.get_mut(event["index"].as_u64()? as usize)
    }

    fn delta(&mut self, event: &Value, show: &mut dyn FnMut(Delta)) -> Option<()> {
        let delta = &event["delta"];
        match delta["type"].as_str()? {
            "text_delta" => {
                let text = delta["text"].as_str()?;
                add_text(&mut self.block(event)?["text"], text);
                self.reply.text.push_str(text);
                show(Delta::Text(text));
            }
            "thinking_delta" => {
                let text = delta["thinking"].as_str()?;
                add_text(&mut self.block(event)?["thinking"], text);
                show(Delta::Thought(text));
            }
            "signature_delta" => {
                add_text(
                    &mut self.block(event)?["signature"],
                    delta["signature"].as_str()?,
                );
            }
            "input_json_delta" => self.input.push_str(delta["partial_json"].as_str()?),
            _ => {}
        }
        Some(())
    }
}

impl Reader for Claude {
    fn take(&mut self, event: &Value, show: &mut dyn FnMut(Delta)) -> Result<(), ApiError> {
        match event["type"].as_str().unwrap_or_default() {
            "message_start" => {
                let usage = &event["message"]["usage"];
                self.reply.usage.input = [
                    "input_tokens",
                    "cache_read_input_tokens",
                    "cache_creation_input_tokens",
                ]
                .iter()
                .filter_map(|name| usage[*name].as_u64())
                .sum();
            }
            "content_block_start" => {
                self.input.clear();
                self.reply.raw.push(event["content_block"].clone());
            }
            "content_block_delta" => {
                self.delta(event, show);
            }
            "content_block_stop" => {
                let input = std::mem::take(&mut self.input);
                if let Some(block) = self.block(event)
                    && block["type"] == "tool_use"
                {
                    let text = |name: &str| block[name].as_str().unwrap_or_default().to_owned();
                    let call = ToolCall::new(text("id"), text("name"), &input);
                    block["input"] = call.input.clone();
                    self.reply.calls.push(call);
                }
            }
            "message_delta" => {
                if let Some(output) = event["usage"]["output_tokens"].as_u64() {
                    self.reply.usage.output = output;
                }
                match event["delta"]["stop_reason"].as_str() {
                    Some("max_tokens" | "model_context_window_exceeded") => {
                        self.reply.stop = Stop::Length;
                    }
                    Some("refusal") => self.reply.stop = Stop::Refused,
                    _ => {}
                }
            }
            "message_stop" => self.is_over = true,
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
        // An empty text block is refused when it comes back.
        reply.raw.retain(|block| {
            block["type"] != "text"
                || block["text"]
                    .as_str()
                    .is_some_and(|text| !text.trim().is_empty())
        });
        reply
    }
}
