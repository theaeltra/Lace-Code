//! The agent that comes with Lace Code. It talks to a provider with the
//! user's own key, and to the host like any other agent.

pub mod chat;
pub mod http;
pub mod wire;

#[cfg(test)]
mod fake;
