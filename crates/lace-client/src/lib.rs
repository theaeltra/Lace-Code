//! The app's side of the connection: start `lace-host` through a script, hand
//! over the binary when Termux lacks it, and accept the host that proves it
//! knows the secret.

mod binary;
mod launch;
mod session;

pub use binary::{HostBinary, InvalidVersion};
pub use lace_link::Link;
pub use launch::{Connection, Launch, LaunchError, ServerBinaries, Stage, Timings};
pub use session::{Event, Reason, Session};
