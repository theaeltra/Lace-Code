//! A question of the model that only the user can answer.

use serde_json::{Value, json};

use super::{Action, Done, Front, Trouble, failed};

const MAX_OPTIONS: usize = 12;

impl<F: Front> Action<'_, F> {
    /// The question itself is what the app shows, so there is no card.
    pub(super) async fn ask_user(&mut self) -> Result<Done, Trouble> {
        let question = self.text("question")?.trim().to_owned();
        if question.is_empty() {
            return failed("`question` is empty.");
        }
        let schema = schema(self.input);
        let answer = tokio::select! {
            biased;
            () = self.stopped.cancelled() => None,
            answer = self.front.question(question, schema) => answer,
        };
        if self.stopped.is_cancelled() {
            return Err(Trouble::Stopped);
        }
        let output = match answer {
            Some(answer) if answer["action"] == "accept" => told(&answer["content"]),
            _ => "The user did not want to answer. Go on without it if you can.".into(),
        };
        Ok(Done {
            output,
            shown: None,
            image: None,
        })
    }
}

/// The form for a question: choices with room for an own answer, or only text.
fn schema(input: &Value) -> Value {
    let mut labels = Vec::new();
    let mut choices = Vec::new();
    for option in input["options"].as_array().into_iter().flatten() {
        // Some models send plain texts.
        let label = option["label"].as_str().or_else(|| option.as_str());
        let Some(label) = label.map(str::trim).filter(|label| !label.is_empty()) else {
            continue;
        };
        if labels.contains(&label) || labels.len() == MAX_OPTIONS {
            continue;
        }
        labels.push(label);
        let title = match option["description"].as_str().map(str::trim) {
            Some(about) if !about.is_empty() => format!("{label}: {about}"),
            _ => label.to_owned(),
        };
        choices.push(json!({"const": label, "title": title}));
    }
    if choices.is_empty() {
        return json!({
            "type": "object",
            "properties": {"answer": {"type": "string", "title": "Answer"}},
            "required": ["answer"],
        });
    }
    let answer = if input["multiple"] == true {
        json!({"type": "array", "title": "Answer", "items": {"anyOf": choices}})
    } else {
        json!({"type": "string", "title": "Answer", "oneOf": choices})
    };
    json!({
        "type": "object",
        "properties": {
            "answer": answer,
            "other": {"type": "string", "title": "Something else"},
        },
        "required": [],
    })
}

fn told(content: &Value) -> String {
    let mut answers: Vec<&str> = match &content["answer"] {
        Value::Array(answers) => answers.iter().filter_map(Value::as_str).collect(),
        answer => answer.as_str().into_iter().collect(),
    };
    answers.extend(content["other"].as_str());
    answers.retain(|answer| !answer.trim().is_empty());
    if answers.is_empty() {
        return "The user sent an empty answer.".into();
    }
    format!("The user answered: {}", answers.join("; "))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn choices_leave_room_for_an_own_answer() {
        let form = schema(&json!({"options": [
            {"label": "Rust", "description": "fast"}, "Go", {"label": " "}, {"label": "Go"}
        ]}));
        assert_eq!(
            form["properties"]["answer"]["oneOf"],
            json!([
                {"const": "Rust", "title": "Rust: fast"},
                {"const": "Go", "title": "Go"},
            ])
        );
        assert!(form["properties"]["other"].is_object());
        assert_eq!(form["required"], json!([]));

        let form = schema(&json!({"options": ["a", "b"], "multiple": true}));
        assert_eq!(
            form["properties"]["answer"]["items"]["anyOf"][1]["const"],
            "b"
        );

        let form = schema(&json!({}));
        assert_eq!(form["required"], json!(["answer"]));
    }

    #[test]
    fn answers_become_one_text() {
        assert_eq!(
            told(&json!({"answer": ["a", "b"], "other": "c"})),
            "The user answered: a; b; c"
        );
        assert_eq!(
            told(&json!({"other": " "})),
            "The user sent an empty answer."
        );
    }
}
