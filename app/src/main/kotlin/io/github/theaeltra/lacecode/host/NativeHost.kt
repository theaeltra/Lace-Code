package io.github.theaeltra.lacecode.host

/** Implemented in `crates/lace-jni`. Calls with a closed handle do nothing. */
internal object NativeHost {
    init {
        System.loadLibrary("lace_jni")
    }

    /** Hashes [binary], so call it on a worker thread. */
    external fun start(version: String, binary: ByteArray, timeoutMs: Long): Long

    /** Like [start], for a server that may be one of two kinds. */
    external fun serve(version: String, x86_64: ByteArray, aarch64: ByteArray, timeoutMs: Long): Long

    /** Where the app waits for the host. */
    external fun port(handle: Long): Int

    /** The script that starts the host. It contains the secret, so never log it. */
    external fun script(handle: Long): String

    /** Blocks until the next event as JSON. Null once the session is closed. */
    external fun next(handle: Long): String?

    external fun request(handle: Long, id: Long, method: String, params: String)

    /** Like [request], for methods that send or receive content next to the JSON. */
    external fun open(handle: Long, id: Long, method: String, params: String)

    /** Blocks until there is room. False when the request is over. */
    external fun push(handle: Long, id: Long, bytes: ByteArray): Boolean

    /** All content was pushed. */
    external fun finish(handle: Long, id: Long)

    /** Blocks until content arrives. Null at the end, but only the answer tells whether it is complete. */
    external fun pull(handle: Long, id: Long): ByteArray?

    /** Wakes up [push] and [pull]. Every request from [open] needs this at the end. */
    external fun cancel(handle: Long, id: Long)

    external fun close(handle: Long)
}
