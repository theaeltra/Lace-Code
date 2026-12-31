//! Opens the website that is being built, in a view of the app that the user
//! sees too. Only sites on this phone, because everything on such a page can
//! be read and pressed.

use std::time::Duration;

use hyper::Uri;
use serde_json::{Value, json};
use tokio::time::timeout;

use super::{Action, Done, Front, Trouble, failed, web::site};
use crate::{chat::Image, cut};

const LIMIT: Duration = Duration::from_secs(60);
const MAX_ADDRESS: usize = 2000;
const MAX_TEXT: usize = 12 * 1024;
const MAX_LINE: usize = 500;
const MAX_LINES: usize = 50;
const MAX_ELEMENTS: usize = 100;
/// In Base64.
const MAX_IMAGE: usize = 4 * 1024 * 1024;
const NO_PAGE: &str = "Open a page first.";

/// The page as the model saw it last.
#[derive(Default)]
pub(super) struct Shown {
    url: String,
    elements: Vec<String>,
}

impl<F: Front> Action<'_, F> {
    pub(super) async fn browser(&mut self) -> Result<Done, Trouble> {
        let (title, step) = match self.step() {
            Ok(step) => step,
            Err(trouble) => {
                self.show("browser", "fetch", None, None);
                return Err(trouble);
            }
        };
        self.show(&title, "fetch", None, None);
        let url = match step["url"].as_str() {
            Some(url) => url,
            None => &self.memory.page.url,
        };
        let uri = local(url).or_else(failed)?;
        self.permit_site(&uri).await?;
        let answer = tokio::select! {
            biased;
            () = self.stopped.cancelled() => return Err(Trouble::Stopped),
            answer = timeout(LIMIT, self.front.browse(step)) => answer,
        };
        let Ok(Some(page)) = answer else {
            return failed("The app did not answer. Pages can be opened only while it is running.");
        };
        if let Some(error) = page["error"].as_str() {
            return failed(cut(error, MAX_LINE));
        }
        let url = page["url"].as_str().unwrap_or_default().to_owned();
        let now = local(&url).or_else(failed)?;
        // The page or the user can go on to another site.
        if site(&now) != site(&uri) {
            self.permit_site(&now).await?;
        }
        self.memory.page = Shown {
            url,
            elements: lines(&page["elements"], MAX_ELEMENTS),
        };
        let mut done = Done::new(told(&page, &self.memory.page));
        done.image = image(&page["image"]);
        Ok(done)
    }

    /// What to do, first for the user and then for the app.
    fn step(&self) -> Result<(String, Value), Trouble> {
        let action = self.text("action")?;
        if action == "open" {
            let url = address(self.text("url")?);
            local(&url).or_else(failed)?;
            return Ok((format!("Open {url}"), json!({"action": "open", "url": url})));
        }
        if self.memory.page.url.is_empty() {
            return failed(NO_PAGE);
        }
        Ok(match action {
            "read" => ("Read the page".into(), json!({"action": "read"})),
            "screenshot" => ("Look at the page".into(), json!({"action": "screenshot"})),
            "click" => {
                let (number, name) = self.element()?;
                (
                    format!("Press {name}"),
                    json!({"action": "click", "element": number}),
                )
            }
            "type" => {
                let (number, name) = self.element()?;
                (
                    format!("Type into {name}"),
                    json!({"action": "type", "element": number, "text": self.text("text")?}),
                )
            }
            "scroll" => {
                let direction = match self.input["direction"].as_str() {
                    Some("up") => "up",
                    _ => "down",
                };
                (
                    format!("Scroll {direction}"),
                    json!({"action": "scroll", "direction": direction}),
                )
            }
            _ => return failed(format!("There is no action {}.", cut(action, 50))),
        })
    }

    fn element(&self) -> Result<(usize, &str), Trouble> {
        let Some(number) = self.number("element") else {
            return failed("`element` is missing, or is no number.");
        };
        let elements = &self.memory.page.elements;
        match number.checked_sub(1).and_then(|index| elements.get(index)) {
            Some(name) => Ok((number, cut(name, 80))),
            None => failed(format!(
                "There is no element {number}. Read the page again."
            )),
        }
    }
}

/// An address as people write it. Servers often name 0.0.0.0, which is no
/// place to go to.
fn address(url: &str) -> String {
    let url = url.trim();
    let url = if url.contains("://") {
        url.to_owned()
    } else {
        format!("http://{url}")
    };
    url.replacen("://0.0.0.0", "://localhost", 1)
}

/// The address, if it is on this phone. The app checks it again.
fn local(url: &str) -> Result<Uri, String> {
    if url.len() > MAX_ADDRESS {
        return Err("The address is too long.".into());
    }
    let uri: Uri = url
        .parse()
        .map_err(|_| format!("{} is not an address.", cut(url, 200)))?;
    let is_web = matches!(uri.scheme_str(), Some("http" | "https"));
    let has_user = uri.authority().is_some_and(|it| it.as_str().contains('@'));
    let host = uri.host().unwrap_or_default().to_lowercase();
    if is_web && !has_user && matches!(&*host, "localhost" | "127.0.0.1") {
        return Ok(uri);
    }
    Err("Only sites on this phone can be opened, such as http://localhost:3000.".into())
}

fn lines(list: &Value, limit: usize) -> Vec<String> {
    let lines = list.as_array().into_iter().flatten();
    lines
        .filter_map(|line| Some(cut(line.as_str()?, MAX_LINE).replace('\n', " ")))
        .take(limit)
        .collect()
}

fn told(page: &Value, shown: &Shown) -> String {
    let title = page["title"].as_str().unwrap_or_default();
    let mut output = format!("{}\nTitle: {}\n", shown.url, cut(title, MAX_LINE));
    let console = lines(&page["console"], MAX_LINES);
    if !console.is_empty() {
        output += &format!("\nConsole and errors:\n{}\n", console.join("\n"));
    }
    if !shown.elements.is_empty() {
        output += "\nElements:\n";
        for (index, element) in shown.elements.iter().enumerate() {
            output += &format!("[{}] {element}\n", index + 1);
        }
    }
    let text = page["text"].as_str().unwrap_or_default().trim();
    let part = cut(text, MAX_TEXT);
    output += if part.is_empty() {
        "\n(The page shows no text.)"
    } else {
        "\nText:\n"
    };
    output += part;
    if part.len() < text.len() || page["isCut"] == true {
        output += "\n[Cut here.]";
    }
    output
}

fn image(image: &Value) -> Option<Image> {
    let data = image["data"].as_str()?;
    let is_usable = image["mime"] == "image/jpeg" && !data.is_empty() && data.len() <= MAX_IMAGE;
    is_usable.then(|| Image {
        mime: "image/jpeg".into(),
        data: data.into(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_this_phone_is_opened() {
        for (written, opened) in [
            ("localhost:3000", "http://localhost:3000"),
            (
                " http://127.0.0.1:8080/a?b=c#/d ",
                "http://127.0.0.1:8080/a?b=c#/d",
            ),
            ("http://0.0.0.0:5173/", "http://localhost:5173/"),
            ("https://LOCALHOST/", "https://LOCALHOST/"),
        ] {
            let url = address(written);
            assert_eq!(url, opened);
            assert!(local(&url).is_ok(), "{url}");
        }
        for url in [
            "https://example.com",
            "localhost.example.com",
            "http://localhost@example.com",
            "http://user@localhost:3000",
            "http://localhost\\@example.com",
            "http://192.168.1.1",
            "http://[::1]:3000",
            "file:///etc/hosts",
            "javascript://localhost/%0aalert(1)",
            "http://",
            "",
        ] {
            assert!(local(&address(url)).is_err(), "{url}");
        }
    }

    #[test]
    fn a_page_becomes_text() {
        let page = json!({
            "title": "Shop",
            "text": "é".repeat(MAX_TEXT),
            "console": ["error: x is\nnot defined"],
        });
        let shown = Shown {
            url: "http://localhost/".into(),
            elements: vec!["button \"Buy\"".into()],
        };
        let output = told(&page, &shown);
        assert!(output.starts_with("http://localhost/\nTitle: Shop\n"));
        assert!(output.contains("error: x is not defined\n"));
        assert!(output.contains("[1] button \"Buy\"\n"));
        assert!(output.ends_with("[Cut here.]") && output.len() < MAX_TEXT + 300);
        assert!(told(&json!({}), &Shown::default()).contains("no text"));
    }

    #[test]
    fn only_small_jpegs_are_taken() {
        let of = |mime: &str, data: &str| image(&json!({"mime": mime, "data": data}));
        assert!(of("image/jpeg", "AAAA").is_some());
        assert!(of("image/svg+xml", "AAAA").is_none());
        assert!(of("image/jpeg", "").is_none());
        assert!(of("image/jpeg", &"A".repeat(MAX_IMAGE + 1)).is_none());
    }
}
