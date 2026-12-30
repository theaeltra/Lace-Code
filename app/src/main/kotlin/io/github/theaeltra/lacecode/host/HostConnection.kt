package io.github.theaeltra.lacecode.host

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One start of the host and the connection that follows. */
class HostConnection private constructor(private val handle: Long) {
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()

    @Volatile
    private var ended = false

    /** The script that starts the host. It contains the secret, so never log it. */
    fun script(): String = NativeHost.script(handle)

    /** Where this connection waits for the host. */
    val port: Int get() = NativeHost.port(handle)

    /**
     * Reads events until the connection ends. [onEvent] gets everything except
     * answers to requests, on a worker thread.
     */
    fun readEvents(scope: CoroutineScope, onEvent: (HostEvent) -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val event = HostMessages.event(NativeHost.next(handle) ?: break)
                    when (event) {
                        is HostEvent.Result -> pending.remove(event.id)?.complete(event.value)
                        is HostEvent.Error ->
                            pending.remove(event.id)
                                ?.completeExceptionally(HostException(event.code, event.message))
                        else -> onEvent(event)
                    }
                    if (event is HostEvent.Failed || event is HostEvent.Closed) break
                }
            } finally {
                close()
            }
        }
    }

    /** Throws [HostException] if the host answers with an error or is gone. */
    suspend fun request(method: String, params: JSONObject = JSONObject()): JSONObject {
        val id = nextId.getAndIncrement()
        val answer = CompletableDeferred<JSONObject>()
        pending[id] = answer
        NativeHost.request(handle, id, method, params.toString())
        // Checked after adding the request, so close() cannot miss it.
        if (ended) failPending()
        try {
            return answer.await()
        } finally {
            if (pending.remove(id) != null) NativeHost.cancel(handle, id)
        }
    }

    /** A request whose content goes to [sink], on a worker thread. */
    suspend fun read(method: String, params: JSONObject, sink: (ByteArray) -> Unit): JSONObject =
        stream(method, params) { id ->
            while (true) sink(NativeHost.pull(handle, id) ?: break)
        }

    /** A request that sends [content]. */
    suspend fun write(method: String, params: JSONObject, content: ByteArray): JSONObject =
        write(method, params, { ByteArrayInputStream(content) })

    /**
     * A request that sends everything from [open], which runs on a worker thread. When reading fails, the host gets
     * a cut off request and drops what it has. [onSent] gets the size of each part.
     */
    suspend fun write(
        method: String,
        params: JSONObject,
        open: () -> InputStream,
        onSent: (Int) -> Unit = {},
    ): JSONObject = stream(method, params) { id ->
        open().use { source ->
            val part = ByteArray(CHUNK)
            while (true) {
                val size = source.read(part)
                if (size < 0) break
                if (!NativeHost.push(handle, id, part.copyOf(size))) return@stream
                onSent(size)
            }
        }
        NativeHost.finish(handle, id)
    }

    /**
     * A request that sends [input] while its output goes to [sink]. It ends when the host answers. Parts of [input]
     * that were not sent yet stay in the channel.
     */
    suspend fun exchange(
        method: String,
        params: JSONObject,
        input: ReceiveChannel<ByteArray>,
        sink: (ByteArray) -> Unit,
    ): JSONObject = coroutineScope {
        var writer: Job? = null
        try {
            stream(method, params, onOpen = { id ->
                writer = launch(Dispatchers.IO) {
                    for (part in input) if (!NativeHost.push(handle, id, part)) break
                }
            }) { id ->
                while (true) sink(NativeHost.pull(handle, id) ?: break)
            }
        } finally {
            // The request is over here, so a blocked push has returned.
            writer?.cancel()
        }
    }

    private suspend fun stream(
        method: String,
        params: JSONObject,
        onOpen: (Long) -> Unit = {},
        transfer: (Long) -> Unit,
    ): JSONObject {
        val id = nextId.getAndIncrement()
        val answer = CompletableDeferred<JSONObject>()
        pending[id] = answer
        try {
            NativeHost.open(handle, id, method, params.toString())
            if (ended) failPending()
            onOpen(id)
            suspendCancellableCoroutine<Unit> { waiting ->
                // The transfer blocks its thread, so only this can stop it.
                waiting.invokeOnCancellation { NativeHost.cancel(handle, id) }
                Dispatchers.IO.asExecutor().execute { waiting.resumeWith(runCatching { transfer(id) }) }
            }
            return answer.await()
        } finally {
            pending.remove(id)
            NativeHost.cancel(handle, id)
        }
    }

    /** The host keeps running. */
    fun close() {
        ended = true
        NativeHost.close(handle)
        failPending()
    }

    private fun failPending() {
        for (id in pending.keys) {
            pending.remove(id)
                ?.completeExceptionally(HostException("disconnected", "the connection ended"))
        }
    }

    companion object {
        private const val CHUNK = 64 * 1024

        suspend fun start(version: String, timeoutMs: Long, readBinary: () -> ByteArray): HostConnection =
            withContext(Dispatchers.IO) {
                HostConnection(NativeHost.start(version, readBinary(), timeoutMs))
            }

        /** For a host on a server. [readBinary] gets the kind of its processor. */
        suspend fun startForServer(version: String, timeoutMs: Long, readBinary: (String) -> ByteArray): HostConnection =
            withContext(Dispatchers.IO) {
                HostConnection(NativeHost.serve(version, readBinary("x86_64"), readBinary("aarch64"), timeoutMs))
            }
    }
}
