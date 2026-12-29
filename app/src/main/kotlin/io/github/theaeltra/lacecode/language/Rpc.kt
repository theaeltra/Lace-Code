package io.github.theaeltra.lacecode.language

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject

/** The server refused a request, or it is gone. */
internal class RpcFailure(val code: Int, message: String) : Exception(message) {
    companion object {
        const val GONE = 0
        const val UNKNOWN_METHOD = -32601
    }
}

/** A request from the server. It needs exactly one answer. */
internal class RpcRequest(val method: String, val params: Any?, private val id: Any, private val send: (JSONObject) -> Unit) {
    fun answer(result: Any?) = send(message().put("result", result ?: JSONObject.NULL))

    fun refuse(code: Int, message: String) =
        send(message().put("error", JSONObject().put("code", code).put("message", message)))

    private fun message() = JSONObject().put("jsonrpc", "2.0").put("id", id)
}

/** One conversation in JSON-RPC. Only for the main thread. */
internal class Rpc(
    private val send: (JSONObject) -> Unit,
    private val onNotification: (method: String, params: Any?) -> Unit,
    private val onRequest: (RpcRequest) -> Unit,
) {
    private val waiting = HashMap<Long, CompletableDeferred<Any?>>()
    private var nextId = 1L
    private var isClosed = false

    /** The result, null for none. Cancelling tells the server. Throws [RpcFailure]. */
    suspend fun request(method: String, params: Any?): Any? {
        if (isClosed) throw RpcFailure(RpcFailure.GONE, "closed")
        val id = nextId++
        val answer = CompletableDeferred<Any?>()
        waiting[id] = answer
        send(message(method, params).put("id", id))
        try {
            return answer.await()
        } catch (cancelled: CancellationException) {
            if (waiting.remove(id) != null) notify("\$/cancelRequest", JSONObject().put("id", id))
            throw cancelled
        } finally {
            waiting.remove(id)
        }
    }

    fun notify(method: String, params: Any?) {
        if (!isClosed) send(message(method, params))
    }

    fun receive(message: JSONObject) {
        if (isClosed) return
        val method = message.opt("method") as? String
        val id = message.opt("id")?.takeIf { it != JSONObject.NULL }
        val params = message.opt("params")?.takeIf { it != JSONObject.NULL }
        when {
            method != null && id != null -> onRequest(RpcRequest(method, params, id) { if (!isClosed) send(it) })
            method != null -> onNotification(method, params)
            id is Number -> {
                val answer = waiting.remove(id.toLong()) ?: return
                val error = message.optJSONObject("error")
                if (error != null) {
                    answer.completeExceptionally(RpcFailure(error.optInt("code"), error.optString("message")))
                } else {
                    answer.complete(message.opt("result")?.takeIf { it != JSONObject.NULL })
                }
            }
        }
    }

    fun close() {
        isClosed = true
        val left = waiting.values.toList()
        waiting.clear()
        left.forEach { it.completeExceptionally(RpcFailure(RpcFailure.GONE, "closed")) }
    }

    private fun message(method: String, params: Any?) =
        JSONObject().put("jsonrpc", "2.0").put("method", method).putOpt("params", params)
}
