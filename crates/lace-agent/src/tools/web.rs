//! Reads pages of the web, one site at a time and never inside the own network.

use std::time::Duration;

use hyper::Uri;
use serde_json::json;
use tokio::time::timeout;

use super::{Action, Done, Front, Mode, Trouble, blocking, failed};
use crate::{cut, http::Page, page};

const MAX_OUTPUT: usize = 50 * 1024;
const MAX_ADDRESS: usize = 2000;
const MAX_REDIRECTS: usize = 5;
const LIMIT: Duration = Duration::from_secs(60);

impl<F: Front> Action<'_, F> {
    pub(super) async fn fetch_page(&mut self) -> Result<Done, Trouble> {
        let mut url = match self.text("url") {
            Ok(url) => url.trim().to_owned(),
            Err(trouble) => {
                self.show("fetch_page", "fetch", None, None);
                return Err(trouble);
            }
        };
        let start = self.number("start").unwrap_or(0);
        self.show(&url, "fetch", None, None);
        for step in 0..=MAX_REDIRECTS {
            if url.len() > MAX_ADDRESS {
                return failed("The address is too long.");
            }
            let uri = self.http.page_address(&url).or_else(failed)?;
            if step > 0 {
                self.card["title"] = url.as_str().into();
                self.change(json!({"title": url}));
            }
            self.permit_site(&uri).await?;
            let page = tokio::select! {
                biased;
                () = self.stopped.cancelled() => return Err(Trouble::Stopped),
                page = timeout(LIMIT, self.http.page(uri)) => page,
            };
            let page = match page {
                Ok(page) => page.or_else(failed)?,
                Err(_) => return failed("The page took too long."),
            };
            if let (300..=399, Some(location)) = (page.status, &page.location) {
                match page::join(&url, location) {
                    Some(next) => url = next,
                    None => return failed(format!("The page moved to {location}.")),
                }
                continue;
            }
            return blocking(move || read(&url, &page, start)).await;
        }
        failed("The page keeps moving.")
    }

    pub(super) async fn permit_site(&mut self, uri: &Uri) -> Result<(), Trouble> {
        let site = site(uri);
        if self.front.mode() == Mode::Auto || self.memory.sites.contains(&site) {
            return Ok(());
        }
        let always = format!("Always allow {site} in this conversation");
        if self.permit(Some(&always)).await? {
            self.memory.sites.insert(site);
        }
        Ok(())
    }
}

/// The host, and a port that is not the usual one.
pub(super) fn site(uri: &Uri) -> String {
    let host = uri.host().unwrap_or_default().to_lowercase();
    let host = host.trim_end_matches('.');
    let host = host.strip_prefix("www.").unwrap_or(host);
    match uri.port_u16() {
        Some(port) if port != 443 => format!("{host}:{port}"),
        _ => host.to_owned(),
    }
}

fn read(url: &str, page: &Page, start: usize) -> Result<Done, Trouble> {
    if !(200..=299).contains(&page.status) {
        return failed(format!("The server answered with {}.", page.status));
    }
    let kind = page.kind.to_lowercase();
    let (kind, charset) = kind.split_once(';').unwrap_or((&kind, ""));
    let kind = kind.trim();
    let is_html = kind.contains("html");
    let is_text = is_html
        || kind.is_empty()
        || kind.starts_with("text/")
        || ["json", "xml", "javascript", "yaml", "toml"]
            .iter()
            .any(|word| kind.contains(word));
    if !is_text || (kind.is_empty() && page.body.contains(&0)) {
        return failed(format!("This is no text, but {kind}."));
    }
    let is_latin = ["iso-8859-1", "windows-1252", "latin1"]
        .iter()
        .any(|name| charset.contains(name));
    let text: String = if is_latin {
        page.body.iter().map(|byte| char::from(*byte)).collect()
    } else {
        String::from_utf8_lossy(&page.body).into_owned()
    };
    let text = if is_html {
        page::text(&text, url)
    } else {
        text
    };
    if start > 0 && start >= text.len() {
        return failed(format!("The page has only {} bytes.", text.len()));
    }
    let start = text.floor_char_boundary(start);
    let part = cut(&text[start..], MAX_OUTPUT);
    let mut output = format!("From {url}:\n\n{part}");
    if part.trim().is_empty() {
        output += "(No text. The page may need JavaScript.)";
    }
    let end = start + part.len();
    if end < text.len() {
        output += &format!(
            "\n\n[Cut here. Read on with start={end} of {}.]",
            text.len()
        );
    } else if page.is_cut {
        output += "\n\n[The page is longer than what is read of a page.]";
    }
    Ok(Done::new(output))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn page(kind: &str, body: &str) -> Page {
        Page {
            status: 200,
            location: None,
            kind: kind.into(),
            body: body.into(),
            is_cut: false,
        }
    }

    #[test]
    fn a_site_is_the_host() {
        let of = |url: &str| site(&url.parse().unwrap());
        assert_eq!(of("https://WWW.Example.com/a"), "example.com");
        assert_eq!(of("https://example.com:8443/"), "example.com:8443");
        assert_ne!(of("https://docs.example.com/"), of("https://example.com/"));
    }

    #[test]
    fn long_pages_are_read_in_parts() {
        let text = "é".repeat(MAX_OUTPUT);
        let first = read("u", &page("text/plain", &text), 0)
            .ok()
            .unwrap()
            .output;
        assert!(first.contains(&format!("start={MAX_OUTPUT} of {}", text.len())));
        let last = read("u", &page("text/plain", &text), MAX_OUTPUT + 1);
        assert!(!last.ok().unwrap().output.contains("Cut here"));
        assert!(read("u", &page("text/plain", "ab"), 2).is_err());
    }

    #[test]
    fn only_text_is_read() {
        assert!(read("u", &page("image/png", "x"), 0).is_err());
        assert!(read("u", &page("application/json", "{}"), 0).is_ok());
        let mut latin = page("text/plain; charset=ISO-8859-1", "");
        latin.body = vec![0xe9];
        let done = read("u", &latin, 0).ok().unwrap();
        assert!(done.output.ends_with('é'));
    }
}
