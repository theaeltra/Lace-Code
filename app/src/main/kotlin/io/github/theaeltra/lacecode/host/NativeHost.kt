package io.github.theaeltra.lacecode.host

/** Implemented in `crates/lace-jni`. Calls with a closed handle do nothing. */
internal object NativeHost {
    init {
        System.loadLibrary("lace_jni")
    }

    /** Hashes [binary], so call it on a worker thread. */
    external fun start(version: String, binary: ByteArray, timeoutMs: Long): Long

    /** The script for Termux. It contains the secret, so never log it. */
    external fun script(handle: Long): String

    /** Blocks until the next event as JSON. Null once the session is closed. */
    external fun next(handle: Long): String?

    external fun request(handle: Long, id: Long, method: String, params: String)

    external fun cancel(handle: Long, id: Long)

    external fun close(handle: Long)
}
