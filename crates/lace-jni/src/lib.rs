//! JNI bridge for the Kotlin app. Errors and panics become Java exceptions.

use std::sync::atomic::{AtomicI64, Ordering};

use jni::errors::Error;

mod editor;
mod host;
mod terminal;

fn next_handle() -> i64 {
    static NEXT: AtomicI64 = AtomicI64::new(1);
    NEXT.fetch_add(1, Ordering::Relaxed)
}

fn failed(error: impl ToString) -> Error {
    Error::ParseFailed(error.to_string())
}
