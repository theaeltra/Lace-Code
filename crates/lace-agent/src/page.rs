//! Turns a page of HTML into text that a model can read.
//!
//! This is no parser for browsers. It never fails, and it takes time in proportion to the size of
//! the page, whatever the page contains.

/// Elements whose content nobody reads.
const SKIPPED: [&str; 5] = ["script", "style", "noscript", "template", "svg"];

const ENTITIES: [(&str, &str); 24] = [
    ("amp", "&"),
    ("lt", "<"),
    ("gt", ">"),
    ("quot", "\""),
    ("apos", "'"),
    ("nbsp", " "),
    ("copy", "©"),
    ("reg", "®"),
    ("trade", "™"),
    ("hellip", "…"),
    ("mdash", "—"),
    ("ndash", "–"),
    ("lsquo", "‘"),
    ("rsquo", "’"),
    ("ldquo", "“"),
    ("rdquo", "”"),
    ("laquo", "«"),
    ("raquo", "»"),
    ("bull", "•"),
    ("middot", "·"),
    ("times", "×"),
    ("rarr", "→"),
    ("larr", "←"),
    ("para", "¶"),
];

/// The readable text of a page. Links keep their whole address.
pub fn text(html: &str, url: &str) -> String {
    let lower = html.to_ascii_lowercase();
    let mut out = Writer::default();
    let mut has_broken_quotes = false;
    let mut at = 0;
    while let Some(open) = html[at..].find('<').map(|found| at + found) {
        out.text(&html[at..open]);
        let inside = &html[open + 1..];
        if inside.starts_with("!--") {
            at = after(html, open + 4, "-->");
            continue;
        }
        if inside.starts_with(['!', '?']) {
            at = after(html, open, ">");
            continue;
        }
        let is_end = inside.starts_with('/');
        let name_start = open + 1 + usize::from(is_end);
        if !html[name_start..].starts_with(|first: char| first.is_ascii_alphabetic()) {
            out.text("<");
            at = open + 1;
            continue;
        }
        let end = match tag_end(html, name_start).filter(|_| !has_broken_quotes) {
            Some(end) => end,
            None => {
                has_broken_quotes = true;
                match html[name_start..].find('>') {
                    Some(end) => name_start + end,
                    None => return out.finish(),
                }
            }
        };
        let name_end = lower[name_start..end]
            .find(|character: char| character.is_whitespace() || character == '/')
            .map_or(end, |length| name_start + length);
        let name = &lower[name_start..name_end];
        at = end + 1;
        if !is_end && SKIPPED.contains(&name) && !html[..end].ends_with('/') {
            let close = after(&lower, at, &format!("</{name}"));
            at = after(html, close, ">");
        } else if is_end {
            out.close(name);
        } else {
            let link = (name == "a")
                .then(|| attribute(&html[name_end..end], "href"))
                .flatten()
                .and_then(|link| join(url, link.trim()));
            out.open(name, link);
        }
    }
    out.text(&html[at..]);
    out.finish()
}

/// The position after a text, or the end when it does not occur.
fn after(text: &str, from: usize, wanted: &str) -> usize {
    let from = from.min(text.len());
    text[from..]
        .find(wanted)
        .map_or(text.len(), |found| from + found + wanted.len())
}

/// The `>` of a tag. One inside quotes does not count.
fn tag_end(html: &str, from: usize) -> Option<usize> {
    let mut quote = None;
    let mut before = b' ';
    for (index, byte) in html.as_bytes()[from..].iter().enumerate() {
        match (quote, byte) {
            (Some(open), byte) if open == *byte => quote = None,
            (Some(_), _) => {}
            (None, b'>') => return Some(from + index),
            (None, b'"' | b'\'') if before == b'=' => quote = Some(*byte),
            _ => {}
        }
        if !byte.is_ascii_whitespace() {
            before = *byte;
        }
    }
    None
}

/// The value of an attribute, from what follows the name of the tag.
fn attribute(tag: &str, wanted: &str) -> Option<String> {
    let mut rest = tag;
    loop {
        rest = rest.trim_start_matches(|it: char| it.is_whitespace() || it == '/' || it == '=');
        if rest.is_empty() {
            return None;
        }
        let end = rest
            .find(|it: char| it.is_whitespace() || it == '=' || it == '/')
            .unwrap_or(rest.len());
        let name;
        (name, rest) = rest.split_at(end);
        let Some(value) = rest.trim_start().strip_prefix('=') else {
            continue;
        };
        let value = value.trim_start();
        let found;
        if let Some(quote) = value.chars().next().filter(|it| ['"', '\''].contains(it)) {
            (found, rest) = value[1..].split_once(quote).unwrap_or((&value[1..], ""));
        } else {
            let end = value.find(char::is_whitespace).unwrap_or(value.len());
            (found, rest) = value.split_at(end);
        }
        if name.eq_ignore_ascii_case(wanted) {
            return Some(decoded(found));
        }
    }
}

fn decoded(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(start) = rest.find('&') {
        out.push_str(&rest[..start]);
        rest = &rest[start..];
        let entity = rest
            .bytes()
            .take(12)
            .position(|byte| byte == b';')
            .and_then(|end| Some((entity(&rest[1..end])?, end)));
        match entity {
            Some((character, end)) => {
                out.push_str(&character);
                rest = &rest[end + 1..];
            }
            None => {
                out.push('&');
                rest = &rest[1..];
            }
        }
    }
    out + rest
}

fn entity(name: &str) -> Option<String> {
    if let Some(number) = name.strip_prefix('#') {
        let number = match number.strip_prefix(['x', 'X']) {
            Some(digits) => u32::from_str_radix(digits, 16),
            None => number.parse(),
        };
        return char::from_u32(number.ok()?).map(String::from);
    }
    let found = ENTITIES.iter().find(|(known, _)| *known == name)?;
    Some(found.1.into())
}

#[derive(Default)]
struct Writer {
    out: String,
    is_code: bool,
    /// Where the open link starts, and where it leads.
    link: Option<(usize, String)>,
}

impl Writer {
    fn text(&mut self, text: &str) {
        let text = decoded(text);
        if self.is_code {
            self.out += &text;
            return;
        }
        for character in text.chars() {
            if !character.is_whitespace() {
                self.out.push(character);
            } else if !self.is_fresh() {
                self.out.push(' ');
            }
        }
    }

    /// Whether a space would be the first thing on a line or in a link.
    fn is_fresh(&self) -> bool {
        self.out.is_empty() || self.out.ends_with(char::is_whitespace) || self.is_link_empty()
    }

    fn is_link_empty(&self) -> bool {
        matches!(&self.link, Some((start, _)) if self.out.len() == start + 1)
    }

    /// Ends the line, and leaves `lines - 1` empty ones.
    fn lines(&mut self, lines: usize) {
        if self.is_link_empty() {
            return;
        }
        let end = self.out.trim_end_matches([' ', '\t']).len();
        self.out.truncate(end);
        if end == 0 {
            return;
        }
        let present = end - self.out.trim_end_matches('\n').len();
        for _ in present..lines {
            self.out.push('\n');
        }
    }

    fn open(&mut self, name: &str, link: Option<String>) {
        match name {
            "br" => self.lines(1),
            "li" => {
                self.lines(1);
                self.out += "- ";
            }
            "pre" => {
                self.lines(2);
                self.out += "```\n";
                self.is_code = true;
            }
            "code" if !self.is_code => self.out.push('`'),
            "a" => {
                self.end_link();
                if let Some(link) = link {
                    self.link = Some((self.out.len(), link));
                    self.out.push('[');
                }
            }
            _ => {
                if let Some(level) = heading(name) {
                    self.lines(2);
                    self.out += &"#".repeat(level);
                    self.out.push(' ');
                } else {
                    self.block(name);
                }
            }
        }
    }

    fn close(&mut self, name: &str) {
        match name {
            "pre" if self.is_code => {
                self.is_code = false;
                self.lines(1);
                self.out += "```";
                self.lines(2);
            }
            "code" if !self.is_code => self.out.push('`'),
            "a" => self.end_link(),
            "td" | "th" => self.out += " | ",
            "title" => self.lines(2),
            _ if heading(name).is_some() => self.lines(2),
            _ => self.block(name),
        }
    }

    fn block(&mut self, name: &str) {
        match name {
            "p" | "table" | "ul" | "ol" | "dl" | "blockquote" | "section" | "article"
            | "header" | "footer" | "main" | "nav" | "aside" | "figure" | "form" | "hr" => {
                self.lines(2);
            }
            "div" | "tr" | "li" | "dt" | "dd" | "option" | "figcaption" | "summary" | "body" => {
                self.lines(1);
            }
            _ => {}
        }
    }

    fn end_link(&mut self) {
        let Some((start, link)) = self.link.take() else {
            return;
        };
        let words = self.out[start + 1..].trim_end().len();
        if words == 0 {
            self.out.truncate(start);
        } else {
            self.out.truncate(start + 1 + words);
            self.out += &format!("]({link})");
        }
    }

    fn finish(mut self) -> String {
        self.end_link();
        self.out.truncate(self.out.trim_end().len());
        self.out
    }
}

fn heading(name: &str) -> Option<usize> {
    let level = name.strip_prefix('h')?.parse().ok()?;
    (1..=6).contains(&level).then_some(level)
}

/// The whole address of a link on a page. Nothing for links inside the page
/// and for what is no page, such as `mailto:`.
pub fn join(base: &str, link: &str) -> Option<String> {
    let link = link.split('#').next()?;
    if link.is_empty() {
        return None;
    }
    let (scheme, rest) = base.split_once("://")?;
    let is_named = |character: char| character.is_ascii_alphanumeric() || "+-.".contains(character);
    if let Some((name, _)) = link.split_once(':')
        && name.chars().all(is_named)
    {
        let is_page = ["http", "https"]
            .iter()
            .any(|it| name.eq_ignore_ascii_case(it));
        return is_page.then(|| link.to_owned());
    }
    if link.starts_with("//") {
        return Some(format!("{scheme}:{link}"));
    }
    let rest = rest.split('#').next()?;
    let address = rest.split('?').next()?;
    let (host, path) = match address.find('/') {
        Some(end) => address.split_at(end),
        None => (address, "/"),
    };
    if link.starts_with('?') {
        return Some(format!("{scheme}://{host}{path}{link}"));
    }
    let (way, query) = match link.find('?') {
        Some(start) => link.split_at(start),
        None => (link, ""),
    };
    let folder = &path[..=path.rfind('/')?];
    let whole = if way.starts_with('/') {
        way.to_owned()
    } else {
        format!("{folder}{way}")
    };
    let mut parts: Vec<&str> = Vec::new();
    for part in whole.split('/').skip(1) {
        match part {
            "." => {}
            ".." => {
                parts.pop();
            }
            part => parts.push(part),
        }
    }
    let mut path = parts.join("/");
    if !path.is_empty() && (whole.ends_with("/.") || whole.ends_with("/..")) {
        path.push('/');
    }
    Some(format!("{scheme}://{host}/{path}{query}"))
}

#[cfg(test)]
mod tests {
    use std::time::{Duration, Instant};

    use super::*;

    #[test]
    fn a_page_becomes_readable() {
        let html = r#"<!DOCTYPE html><html><head><title>The &amp; Title</title>
            <style>p > a { color: red }</style><script>if (a < b) { "</p>" }</script></head>
            <body><!-- <p>hidden</p> --><h1>Big   <em>news</em></h1>
            <p>One &lt;two&gt;
            three <a title="a > b" href='../b.html?x=1&amp;y=2#z'> four </a>.</p>
            <a href="/icon"><svg><path d=""/></svg></a>
            <ul><li>first</li><li><a href="mailto:a@b.c">mail</a></li></ul>
            <pre><code>fn a() {
    b &lt; c
}</code></pre><p>Use <code>x</code>.</p></body></html>"#;
        assert_eq!(
            text(html, "https://h.org/a/c/d.html"),
            "The & Title\n\n# Big news\n\nOne <two> three \
             [four](https://h.org/a/b.html?x=1&y=2).\n\n- first\n- mail\n\n\
             ```\nfn a() {\n    b < c\n}\n```\n\nUse `x`."
        );
    }

    #[test]
    fn broken_pages_are_read_as_far_as_possible() {
        let read = |html: &str| text(html, "https://h.org/");
        assert_eq!(
            read("1 < 2 & 3 &bogus; &#x41;&#66;"),
            "1 < 2 & 3 &bogus; AB"
        );
        assert_eq!(read("a<b"), "a");
        assert_eq!(read("a<!-- b"), "a");
        assert_eq!(read("a<script>b"), "a");
        assert_eq!(read("a<i class=\"x>b</i>c"), "abc");
        assert_eq!(read("<a href=x>a"), "[a](https://h.org/x)");
        assert_eq!(read("é<P>ü"), "é\n\nü");
        assert_eq!(read("&é;&"), "&é;&");
        assert_eq!(read(""), "");
    }

    #[test]
    fn hostile_pages_do_not_take_long() {
        let started = Instant::now();
        for part in [
            "<a href=\">",
            "<",
            "<script>",
            "&",
            "<!--",
            "<a ",
            "<a href=x>",
            "[",
            "</",
        ] {
            text(&part.repeat((1 << 20) / part.len()), "https://h.org/");
        }
        assert!(started.elapsed() < Duration::from_secs(20));
    }

    #[test]
    fn links_lead_from_the_page() {
        let from = |link: &str| join("https://h.org/a/b?q#f", link);
        let is = |link: &str, whole: &str| assert_eq!(from(link).as_deref(), Some(whole));
        is("c", "https://h.org/a/c");
        is("./c/", "https://h.org/a/c/");
        is("../../..", "https://h.org/");
        is("/x?y=/../z", "https://h.org/x?y=/../z");
        is("?z", "https://h.org/a/b?z");
        is("//o.org/x", "https://o.org/x");
        is("http://o.org", "http://o.org");
        assert_eq!(from("#top"), None);
        assert_eq!(from("javascript:alert(1)"), None);
        assert_eq!(
            join("https://h.org", "x").as_deref(),
            Some("https://h.org/x")
        );
    }
}
