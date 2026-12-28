//! JNI bridge for `NativeHost.kt`. Errors and panics become Java exceptions.

use std::collections::HashMap;
use std::io;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use jni::errors::{Error, Result};
use jni::objects::{JByteArray, JObject, JString};
use jni::sys::jlong;
use jni::{Env, NativeMethod, native_method};
use lace_client::{HostBinary, Session};
use tokio::runtime::Runtime;

static RUNTIME: LazyLock<io::Result<Runtime>> = LazyLock::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("lace-link")
        .enable_all()
        .build()
});

/// Handles are looked up here, so a late call with a closed handle is harmless
/// even while another thread still waits in `next`.
static SESSIONS: LazyLock<Mutex<HashMap<jlong, Arc<Session>>>> = LazyLock::new(Mutex::default);
static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn sessions() -> MutexGuard<'static, HashMap<jlong, Arc<Session>>> {
    SESSIONS.lock().unwrap_or_else(PoisonError::into_inner)
}

fn session(handle: jlong) -> Option<Arc<Session>> {
    sessions().get(&handle).cloned()
}

fn runtime() -> Result<&'static Runtime> {
    RUNTIME.as_ref().map_err(failed)
}

fn failed(error: impl ToString) -> Error {
    Error::ParseFailed(error.to_string())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn start(version: JString, binary: jbyte[], timeout_ms: jlong) -> jlong,
};

fn start<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    version: JString<'local>,
    binary: JByteArray<'local>,
    timeout_ms: jlong,
) -> Result<jlong> {
    let version = version.try_to_string(env)?;
    let bytes = env.convert_byte_array(&binary)?;
    let host = HostBinary::new(&version, bytes)
        .map_err(|_| failed(format!("invalid host version: {version}")))?;
    let timeout = Duration::from_millis(timeout_ms.max(0).unsigned_abs());
    let session = runtime()?
        .block_on(Session::start(Arc::new(host), timeout))
        .map_err(failed)?;
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    sessions().insert(handle, Arc::new(session));
    Ok(handle)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn script(handle: jlong) -> JString,
};

fn script<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JString<'local>> {
    let session = session(handle).ok_or(Error::NullPtr("session"))?;
    env.new_string(session.script())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn next(handle: jlong) -> JString,
};

/// Blocks. Returns null once the session is closed.
fn next<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JString<'local>> {
    let Some(session) = session(handle) else {
        return Ok(JString::null());
    };
    match runtime()?.block_on(session.next()) {
        Some(event) => env.new_string(serde_json::to_string(&event).map_err(failed)?),
        None => Ok(JString::null()),
    }
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn request(handle: jlong, id: jlong, method: JString, params: JString),
};

fn request<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    id: jlong,
    method: JString<'local>,
    params: JString<'local>,
) -> Result<()> {
    let method = method.try_to_string(env)?;
    let params = params.try_to_string(env)?;
    let params = serde_json::from_str(&params).map_err(failed)?;
    if let Some(session) = session(handle) {
        session.request(id, method, params);
    }
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn cancel(handle: jlong, id: jlong),
};

fn cancel<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    id: jlong,
) -> Result<()> {
    if let Some(session) = session(handle) {
        session.cancel(id);
    }
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn close(handle: jlong),
};

fn close<'local>(_env: &mut Env<'local>, _this: JObject<'local>, handle: jlong) -> Result<()> {
    let session = sessions().remove(&handle);
    if let Some(session) = session {
        session.close();
    }
    Ok(())
}
