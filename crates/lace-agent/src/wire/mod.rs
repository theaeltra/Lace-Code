//! The formats that providers speak.

mod claude;
mod completions;
mod responses;

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::{
    chat::{Ask, Delta, Model, Reply},
    http::{ApiError, Call, Http},
};

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Wire {
    Claude,
    Responses,
    Completions,
    /// The key is a token of GitHub, and the address is not used.
    Copilot,
}

/// Turns the events of a stream into an answer.
trait Reader: Send {
    fn take(&mut self, event: &Value, show: &mut dyn FnMut(Delta)) -> Result<(), ApiError>;
    /// The service said that the answer is complete.
    fn is_over(&self) -> bool;
    fn waits_for_end(&self) -> bool {
        false
    }
    fn finish(self: Box<Self>) -> Reply;
}

/// A provider with the user's key.
#[derive(Clone)]
pub struct Service {
    pub id: String,
    pub wire: Wire,
    /// Without a slash at the end.
    pub url: String,
    pub key: String,
}

impl Service {
    fn call(&self, path: &str, body: Option<Value>) -> Call {
        let headers = match self.wire {
            Wire::Claude => vec![
                ("x-api-key", self.key.clone()),
                ("anthropic-version", "2023-06-01".into()),
            ],
            // A model on this phone needs no key.
            _ if self.key.is_empty() => Vec::new(),
            _ => vec![("authorization", format!("Bearer {}", self.key))],
        };
        Call {
            url: format!("{}/{path}", self.url),
            headers,
            body,
        }
    }

    /// Nothing that is shown or stored may contain the key.
    fn hide(&self, mut error: ApiError) -> ApiError {
        if !self.key.is_empty() {
            error.message = error.message.replace(&self.key, "…");
        }
        error
    }

    pub async fn models(&self, http: &Http) -> Result<Vec<Model>, ApiError> {
        if self.wire == Wire::Copilot {
            let found = http.copilot.models(&self.key).await;
            return found.map_err(|error| self.hide(error));
        }
        let path = match self.wire {
            Wire::Claude => "models?limit=1000",
            _ => "models",
        };
        let answer = http
            .json(self.call(path, None))
            .await
            .map_err(|error| self.hide(error))?;
        Ok(match self.wire {
            Wire::Claude => claude::models(&answer),
            _ => self.other_models(&answer),
        })
    }

    fn other_models(&self, answer: &Value) -> Vec<Model> {
        let mut models: Vec<_> = data_of(answer)
            .filter_map(|model| {
                let id = model["id"].as_str()?;
                let id = id.strip_prefix("models/").unwrap_or(id);
                let number = |names: &[&str]| names.iter().find_map(|name| model[*name].as_u64());
                let name = ["name", "display_name"]
                    .iter()
                    .find_map(|name| model[*name].as_str())
                    .unwrap_or(id);
                self.can_chat(id).then(|| {
                    (
                        model["created"].as_u64().unwrap_or(0),
                        Model {
                            id: id.into(),
                            name: name.into(),
                            context: number(&["context_length", "context_window", "max_model_len"]),
                            max_output: number(&["max_completion_tokens"]),
                            efforts: ["low", "medium", "high"].map(Into::into).into(),
                            images: None,
                            adaptive: false,
                        },
                    )
                })
            })
            .collect();
        models.sort_by_key(|(created, _)| std::cmp::Reverse(*created));
        models.into_iter().map(|(_, model)| model).collect()
    }

    /// The lists of OpenAI and Google also name models for pictures and sound.
    fn can_chat(&self, id: &str) -> bool {
        const OTHERS: [&str; 12] = [
            "audio",
            "realtime",
            "image",
            "tts",
            "transcribe",
            "embedding",
            "instruct",
            "live",
            "search",
            "robotics",
            "computer-use",
            "moderation",
        ];
        let is_other = || OTHERS.iter().any(|word| id.contains(word));
        match self.id.as_str() {
            "openai" => {
                let is_o = id.starts_with('o') && id[1..].starts_with(|c: char| c.is_ascii_digit());
                (id.starts_with("gpt-") || is_o) && !is_other()
            }
            "gemini" => id.starts_with("gem") && !is_other(),
            _ => !id.contains("embed") && !id.contains("whisper"),
        }
    }

    pub fn author(&self, model: &Model) -> String {
        format!("{}/{}", self.id, model.id)
    }

    fn body(&self, ask: &Ask) -> Value {
        let author = self.author(ask.model);
        match self.wire {
            Wire::Claude => claude::request(ask, &author),
            Wire::Responses => responses::request(ask, &author),
            Wire::Completions => completions::request(ask, &author),
            Wire::Copilot => unreachable!("Copilot's engine makes the requests"),
        }
    }

    /// Asks once. Dropping the future ends the request.
    pub async fn ask(
        &self,
        http: &Http,
        ask: &Ask<'_>,
        show: &mut (dyn FnMut(Delta) + Send),
    ) -> Result<Reply, ApiError> {
        let author = self.author(ask.model);
        let (path, mut reader): (_, Box<dyn Reader>) = match self.wire {
            Wire::Claude => ("messages", Box::<claude::Claude>::default()),
            Wire::Responses => ("responses", Box::<responses::Responses>::default()),
            Wire::Completions => (
                "chat/completions",
                Box::<completions::Completions>::default(),
            ),
            Wire::Copilot => {
                let asked = http.copilot.ask(&self.key, author, ask, show).await;
                return asked.map_err(|error| self.hide(error));
            }
        };
        let read = async {
            let mut events = http.events(self.call(path, Some(self.body(ask)))).await?;
            while !reader.is_over() || reader.waits_for_end() {
                match events.next().await {
                    Ok(Some(event)) => reader.take(&event, show)?,
                    // Nothing that is still missing matters.
                    Ok(None) | Err(_) if reader.is_over() => break,
                    Ok(None) => return Err(ApiError::network("the answer was cut off")),
                    Err(error) => return Err(error),
                }
            }
            Ok(())
        };
        read.await.map_err(|error| self.hide(error))?;
        let mut reply = reader.finish();
        reply.author = author;
        Ok(reply)
    }
}

fn data_of(answer: &Value) -> impl Iterator<Item = &Value> {
    let list = answer["data"].as_array().or_else(|| answer.as_array());
    list.into_iter().flatten()
}

fn data_url(mime: &str, data: &str) -> String {
    format!("data:{mime};base64,{data}")
}

fn add_text(to: &mut Value, text: &str) {
    match to {
        Value::String(known) => known.push_str(text),
        other => *other = text.into(),
    }
}

#[cfg(test)]
mod tests;
