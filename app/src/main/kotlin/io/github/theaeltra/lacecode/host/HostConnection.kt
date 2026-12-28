package io.github.theaeltra.lacecode.host

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One start of the host and the connection that follows. */
class HostConnection private constructor(private val handle: Long) {
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()

    @Volatile
    private var ended = false

    /** The script for Termux. It contains the secret, so never log it. */
    fun script(): String = NativeHost.script(handle)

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
        suspend fun start(version: String, timeoutMs: Long, readBinary: () -> ByteArray): HostConnection =
            withContext(Dispatchers.IO) {
                HostConnection(NativeHost.start(version, readBinary(), timeoutMs))
            }
    }
}
