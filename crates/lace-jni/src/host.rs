//! `NativeHost.kt`: the connection to `lace-host`.

use std::collections::HashMap;
use std::io;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use jni::errors::{Error, Result};
use jni::objects::{JByteArray, JObject, JString};
use jni::sys::{jint, jlong};
use jni::{Env, NativeMethod, native_method};
use lace_client::{HostBinary, ServerBinaries, Session};
use tokio::runtime::Runtime;

use crate::{failed, next_handle};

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

fn sessions() -> MutexGuard<'static, HashMap<jlong, Arc<Session>>> {
    SESSIONS.lock().unwrap_or_else(PoisonError::into_inner)
}

fn session(handle: jlong) -> Option<Arc<Session>> {
    sessions().get(&handle).cloned()
}

fn runtime() -> Result<&'static Runtime> {
    RUNTIME.as_ref().map_err(failed)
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
    let host = program(env, &version, &binary)?;
    keep(runtime()?.block_on(Session::start(host, duration(timeout_ms))))
}

fn program(env: &mut Env<'_>, version: &str, bytes: &JByteArray<'_>) -> Result<Arc<HostBinary>> {
    let bytes = env.convert_byte_array(bytes)?;
    HostBinary::new(version, bytes)
        .map(Arc::new)
        .map_err(|_| failed(format!("invalid host version: {version}")))
}

fn duration(ms: jlong) -> Duration {
    Duration::from_millis(ms.max(0).unsigned_abs())
}

fn keep(session: io::Result<Session>) -> Result<jlong> {
    let session = session.map_err(failed)?;
    let handle = next_handle();
    sessions().insert(handle, Arc::new(session));
    Ok(handle)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn serve(
        version: JString,
        x86_64: jbyte[],
        aarch64: jbyte[],
        timeout_ms: jlong,
    ) -> jlong,
};

/// Like `start`, for a host on a server.
fn serve<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    version: JString<'local>,
    x86_64: JByteArray<'local>,
    aarch64: JByteArray<'local>,
    timeout_ms: jlong,
) -> Result<jlong> {
    let version = version.try_to_string(env)?;
    let hosts = ServerBinaries {
        x86_64: program(env, &version, &x86_64)?,
        aarch64: program(env, &version, &aarch64)?,
    };
    keep(runtime()?.block_on(Session::start_for_server(hosts, duration(timeout_ms))))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn port(handle: jlong) -> jint,
};

fn port<'local>(_env: &mut Env<'local>, _this: JObject<'local>, handle: jlong) -> Result<jint> {
    let session = session(handle).ok_or(Error::NullPtr("session"))?;
    Ok(session.port().into())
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

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn open(handle: jlong, id: jlong, method: JString, params: JString),
};

fn open<'local>(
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
        session.open(id, &method, params);
    }
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn push(handle: jlong, id: jlong, bytes: jbyte[]) -> jboolean,
};

/// Blocks while the host is behind. False once the request is over.
fn push<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    id: jlong,
    bytes: JByteArray<'local>,
) -> Result<bool> {
    let bytes = env.convert_byte_array(&bytes)?;
    let Some(session) = session(handle) else {
        return Ok(false);
    };
    Ok(runtime()?.block_on(session.push(id, &bytes)))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn finish(handle: jlong, id: jlong),
};

fn finish<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    id: jlong,
) -> Result<()> {
    if let Some(session) = session(handle) {
        session.finish(id);
    }
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.host.NativeHost",
    extern fn pull(handle: jlong, id: jlong) -> jbyte[],
};

/// Blocks. Returns null at the end of the content.
fn pull<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    id: jlong,
) -> Result<JByteArray<'local>> {
    let Some(session) = session(handle) else {
        return Ok(JByteArray::null());
    };
    match runtime()?.block_on(session.pull(id)) {
        Some(bytes) => env.byte_array_from_slice(&bytes),
        None => Ok(JByteArray::null()),
    }
}
