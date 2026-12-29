package io.github.theaeltra.lacecode.language

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RpcTest {
    private val sent = mutableListOf<JSONObject>()
    private val requests = mutableListOf<RpcRequest>()
    private val notifications = mutableListOf<String>()
    private val rpc = Rpc({ sent += it }, { method, _ -> notifications += method }, { requests += it })

    private fun receive(json: String) = rpc.receive(JSONObject(json))

    @Test
    fun answersFindTheirRequests() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { rpc.request("a", null) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { rpc.request("b", JSONObject()) }
        receive("""{"id": ${sent[1].getLong("id")}, "result": {"x": 1}}""")
        receive("""{"id": ${sent[0].getLong("id")}, "result": null}""")
        receive("""{"id": 99, "result": null}""")
        assertNull(first.await())
        assertEquals(1, (second.await() as JSONObject).getInt("x"))
    }

    @Test
    fun errorsAndTheEndReachTheCaller() = runBlocking {
        val refused = async(start = CoroutineStart.UNDISPATCHED) { failure { rpc.request("a", null) } }
        receive("""{"id": ${sent[0].getLong("id")}, "error": {"code": -5, "message": "no"}}""")
        assertEquals(-5, refused.await()?.code)
        assertEquals("no", refused.await()?.message)
        val left = async(start = CoroutineStart.UNDISPATCHED) { failure { rpc.request("a", null) } }
        rpc.close()
        assertEquals(RpcFailure.GONE, left.await()?.code)
        assertEquals(RpcFailure.GONE, failure { rpc.request("a", null) }?.code)
    }

    private suspend fun failure(work: suspend () -> Unit): RpcFailure? = try {
        work()
        null
    } catch (failure: RpcFailure) {
        failure
    }

    @Test
    fun aRequestThatIsGivenUpIsCancelledAtTheServer() = runBlocking {
        val job = launch(start = CoroutineStart.UNDISPATCHED) { rpc.request("a", null) }
        job.cancelAndJoin()
        assertEquals("$/cancelRequest", sent.last().getString("method"))
        assertEquals(sent[0].getLong("id"), sent.last().getJSONObject("params").getLong("id"))
    }

    @Test
    fun theServerMayAskToo() {
        receive("""{"id": "s", "method": "ask", "params": {}}""")
        receive("""{"method": "tell"}""")
        requests.single().answer(null)
        assertEquals("s", sent.single().getString("id"))
        assertEquals(JSONObject.NULL, sent.single().get("result"))
        assertEquals(listOf("tell"), notifications)
    }
}
