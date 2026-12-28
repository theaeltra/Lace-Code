//! Types shared by the app and `lace-host`. The rules behind them are in
//! `docs/PROTOCOL.md`. This crate does no I/O.

pub mod auth;
pub mod control;
pub mod frame;
mod hex;
mod message;
mod methods;
mod path;

pub use message::{ErrorCode, Event, Request, Response, RpcError};
pub use methods::*;
pub use path::WirePath;

/// Raise on any incompatible change to frames, authentication, or methods.
pub const PROTOCOL_VERSION: u32 = 1;
