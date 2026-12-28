use std::sync::{Mutex, PoisonError};

use rustix::process::{Pid, Signal, kill_process_group};
use tokio::process::Child;

/// The programs that a child leads. They are killed when this is dropped,
/// unless the child was seen to end.
pub struct Group(Mutex<Option<Pid>>);

impl Group {
    /// The child must have been started as the leader of its own group.
    pub fn of(child: &Child) -> Self {
        let pid = child.id().and_then(|id| Pid::from_raw(id.cast_signed()));
        Self(Mutex::new(pid))
    }

    pub fn signal(&self, signal: Signal) {
        let pid = *self.0.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(pid) = pid {
            let _ = kill_process_group(pid, signal);
        }
    }

    /// After the child was waited for, its number can belong to someone else.
    pub fn forget(&self) {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner) = None;
    }
}

impl Drop for Group {
    fn drop(&mut self) {
        self.signal(Signal::KILL);
    }
}
