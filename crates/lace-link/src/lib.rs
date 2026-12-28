//! One authenticated connection between the app and `lace-host`. Both sides use
//! this crate, so the handshake and the framing exist only once.

pub mod handshake;
mod link;

pub use link::{Call, Exchange, Handler, Input, Link, NoMethods, Output, Pending, Sender};
