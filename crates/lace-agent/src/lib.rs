//! The built-in agent: it talks to a model with the user's own key, and works
//! on a project with a few tools.

pub mod chat;
#[cfg(test)]
mod fake;
pub mod group;
pub mod http;
pub mod place;
mod prompt;
#[cfg(test)]
mod tests;
pub mod tools;
pub mod turn;
pub mod wire;

/// The start of a text, at most this many bytes.
fn cut(text: &str, most: usize) -> &str {
    let mut end = most.min(text.len());
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}
