package io.github.theaeltra.lacecode.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTest {
    private val transcript = Transcript()
    private var number = 0L

    /** Applies events written without their number, and returns the number of the last one. */
    private fun apply(vararg events: String): Long {
        transcript.apply(events.map { JSONObject(it).put("n", ++number).put("at", 0) })
        return number
    }

    private fun update(kind: String, fields: String) =
        """{"kind":"update","update":{"sessionUpdate":"$kind",$fields}}"""

    private fun text(id: String?, text: String, kind: String = "agent_message_chunk"): String {
        val message = if (id == null) "" else "\"messageId\":\"$id\","
        return update(kind, """$message"content":{"type":"text","text":"$text"}""")
    }

    private fun prompt(text: String) = """{"kind":"prompt","prompt":[{"type":"text","text":"$text"}]}"""

    @Test
    fun aTurnBecomesMessagesAndTools() {
        apply(
            """{"kind":"state","state":"starting"}""",
            """{"kind":"agent","info":{"name":"OpenCode","version":"2.5.1"},
                "capabilities":{"promptCapabilities":{"embeddedContext":true,"image":true}}}""",
            """{"kind":"state","state":"ready"}""",
        )
        assertEquals("OpenCode", transcript.agentName)
        assertTrue(transcript.takesImages)
        assertTrue(transcript.takesFiles)
        assertEquals(AgentState.Ready, transcript.state)

        apply(
            prompt("Change it"),
            text("m1:reasoning:0", "Look ", "agent_thought_chunk"),
            text("m1:reasoning:0", "first", "agent_thought_chunk"),
            update("tool_call", """"toolCallId":"t","title":"edit","kind":"edit","status":"pending","locations":[]"""),
            update("tool_call_update", """"toolCallId":"t","status":"in_progress","locations":[{"path":"/p/a"}]"""),
            update(
                "tool_call_update",
                """"toolCallId":"t","status":"completed",
                    "content":[{"type":"diff","path":"/p/a","oldText":"1","newText":"2"}]""",
            ),
            text("m1", "Do"),
            text("m1", "ne"),
        )
        assertTrue(transcript.isRunning)
        apply("""{"kind":"turn_end","stop_reason":"end_turn"}""")
        assertFalse(transcript.isRunning)

        val (message, thought, tool, answer) = transcript.items
        assertEquals("Change it", (message as UserMessage).text)
        assertEquals("Look first", (thought as AgentText).text)
        assertTrue(thought.isThought)
        tool as ToolCall
        assertEquals(ToolKind.Edit, tool.kind)
        assertEquals(ToolStatus.Done, tool.status)
        assertEquals(listOf("/p/a"), tool.places.map { it.path })
        assertEquals(listOf(ToolContent.Diff("/p/a", "1", "2")), tool.content)
        assertEquals("Done", (answer as AgentText).text)
        assertEquals(4, transcript.items.size)
    }

    @Test
    fun aTurnKnowsWhenItBegan() {
        val event = JSONObject(prompt("Go")).put("n", 1).put("at", 1_700_000_000_000)
        transcript.apply(listOf(event))
        assertEquals(1_700_000_000_000, transcript.began)
    }

    @Test
    fun aForgottenMessageDisappears() {
        val own = """{"kind":"agent","capabilities":{"_meta":{"lace":{"rewind":true}}}}"""
        val end = """{"kind":"turn_end","stop_reason":"end_turn"}"""
        assertFalse(transcript.canRewind)
        apply(own, prompt("one"), text("m1", "First"), end)
        assertTrue(transcript.canRewind)
        val turn = apply(
            """{"kind":"prompt","prompt":[{"type":"text","text":"two"},
                {"type":"resource_link","uri":"file:///p/a","name":"a"}]}""",
        )
        val stored = (transcript.items.last() as UserMessage).stored.single()
        assertEquals("a", stored.name)
        assertEquals("file:///p/a", stored.block.getString("uri"))
        apply(text("m2", "Second"), end, """{"kind":"rewound","turn":$turn}""")
        assertEquals(2, transcript.items.size)
        apply(prompt("three"), text("m3", "Third"))
        assertEquals("three", (transcript.items[2] as UserMessage).text)
        assertEquals("Third", (transcript.items[3] as AgentText).text)
        assertEquals("First", (transcript.items[1] as AgentText).text)
    }

    @Test
    fun tokensAreAddedUp() {
        apply(
            update("usage_update", """"used":50,"size":100,"_meta":{"lace":{"input":40,"output":10}}"""),
            update("usage_update", """"used":60,"size":0,"_meta":{"lace":{"input":55,"output":5}}"""),
        )
        assertEquals(95L, transcript.tokensIn)
        assertEquals(15L, transcript.tokensOut)
        assertNull(transcript.contextUsed)
        assertEquals("999", shortNumber(999))
        assertEquals("34.5k", shortNumber(34_500))
        assertEquals("250k", shortNumber(250_000))
        assertEquals("1.2M", shortNumber(1_200_000))
    }

    @Test
    fun eventsAreAppliedOnce() {
        val event = JSONObject(text("m", "a")).put("n", 1)
        transcript.apply(listOf(event))
        transcript.apply(listOf(event))
        assertEquals("a", (transcript.items.single() as AgentText).text)
        assertEquals(1L, transcript.last)
    }

    @Test
    fun aNewMessageStartsANewItem() {
        apply(text("a", "one"), text("b", "two"), text(null, "!"))
        assertEquals(listOf("one", "two!"), transcript.items.map { (it as AgentText).text })
    }

    @Test
    fun aPermissionWaitsForItsAnswer() {
        val request = apply(
            prompt("x"),
            update("tool_call", """"toolCallId":"t","title":"bash","kind":"execute","rawInput":{"command":"rm a"}"""),
            """{"kind":"request","method":"session/request_permission","params":{
                "options":[{"kind":"allow_once","name":"Allow once","optionId":"once"},
                    {"kind":"reject_always","name":"Never","optionId":"never"},
                    {"kind":"other","name":"Hm","optionId":"hm"}],
                "toolCall":{"toolCallId":"t"}}}""",
        )
        val permission = transcript.waiting.single() as Permission
        assertEquals(request, permission.key)
        assertEquals("rm a", permission.tool.command)
        assertEquals(listOf(true, false, null), permission.options.map { it.isAllowing })
        assertEquals(listOf(false, true, null), permission.options.map { it.isLasting })

        apply("""{"kind":"answered","request":$request,"result":{"outcome":{"outcome":"selected","optionId":"once"}}}""")
        assertTrue(transcript.waiting.isEmpty())
        assertEquals("Allow once", (transcript.items.last() as Permission).answer?.choice)
    }

    @Test
    fun aWithdrawnRequestIsNotWaiting() {
        val request = apply(
            """{"kind":"request","method":"session/request_permission","params":{"options":[],"toolCall":{"toolCallId":"t"}}}""",
        )
        apply("""{"kind":"answered","request":$request,"withdrawn":true}""")
        assertTrue(transcript.waiting.isEmpty())
        assertEquals(Answer(null), (transcript.items.single() as Permission).answer)
    }

    @Test
    fun aQuestionHasFields() {
        val request = apply(
            """{"kind":"request","method":"elicitation/create","params":{"mode":"form","message":"Which?",
                "requestedSchema":{"type":"object","required":["color"],"properties":{
                    "color":{"type":"string","title":"Color","enum":["red","blue"],"default":"blue"},
                    "sizes":{"type":"array","items":{"enum":["s","m"]}},
                    "sure":{"type":"boolean"},
                    "count":{"type":"integer"}}}}}""",
        )
        val question = transcript.waiting.single() as Question
        assertEquals("Which?", question.message)
        val fields = question.fields.associateBy { it.name }
        assertEquals(FieldType.Choice, fields.getValue("color").type)
        assertEquals("blue", fields.getValue("color").initial)
        assertTrue(fields.getValue("color").isRequired)
        assertEquals(FieldType.Choices, fields.getValue("sizes").type)
        assertEquals(FieldType.Switch, fields.getValue("sure").type)
        assertEquals(FieldType.Integer, fields.getValue("count").type)

        apply("""{"kind":"answered","request":$request,"result":{"action":"decline"}}""")
        assertEquals("decline", (transcript.items.single() as Question).answer?.choice)
    }

    @Test
    fun optionsComeFromTheAgentAndChange() {
        val model = { current: String ->
            """[{"id":"model","name":"Model","category":"model","type":"select","currentValue":"$current",
                "options":[{"group":"g","name":"Group","options":[{"value":"a","name":"A"},{"value":"b","name":"B"}]}]},
                {"id":"new","name":"New","type":"slider","currentValue":3}]"""
        }
        apply("""{"kind":"options","config_options":${model("a")},"modes":null}""")
        assertEquals("A", transcript.options.single().currentName)
        apply(update("config_option_update", """"configOptions":${model("b")}"""))
        assertEquals("B", transcript.options.single().currentName)
    }

    @Test
    fun modesAreAnOptionToo() {
        apply(
            """{"kind":"options","config_options":null,"modes":{"currentModeId":"ask",
                "availableModes":[{"id":"ask","name":"Ask"},{"id":"code","name":"Code"}]}}""",
            update("current_mode_update", """"currentModeId":"code""""),
        )
        assertEquals("Code", transcript.options.single().currentName)
    }

    @Test
    fun theEndOfATurnStopsWhatWasOpen() {
        apply(
            prompt("x"),
            update("tool_call", """"toolCallId":"t","title":"bash","kind":"execute","status":"in_progress""""),
            """{"kind":"turn_end","error":{"code":"ended","message":"exit status: 9"}}""",
        )
        assertEquals(ToolStatus.Stopped, (transcript.items[1] as ToolCall).status)
        val end = transcript.items.last() as TurnEnd
        assertEquals("ended", end.reason)
        assertEquals("exit status: 9", end.message)
    }

    @Test
    fun aPlanIsReplacedWithinATurn() {
        val plan = { status: String -> update("plan", """"entries":[{"content":"Read","status":"$status"}]""") }
        apply(prompt("x"), plan("pending"), text("m", "a"), plan("completed"))
        assertEquals(PlanStatus.Done, transcript.items.filterIsInstance<Plan>().single().entries.single().status)
        apply(prompt("y"), plan("pending"))
        assertEquals(2, transcript.items.filterIsInstance<Plan>().size)
    }

    @Test
    fun unknownAndEmptyValuesAreHarmless() {
        apply(
            """{"kind":"later","x":1}""",
            update("later_update", """"x":1"""),
            update("tool_call", """"toolCallId":"t","title":null,"kind":"dance","status":"odd""""),
            update("session_info_update", """"title":null"""),
            update("usage_update", """"used":50,"size":200"""),
            """{"kind":"fault","message":"noise"}""",
        )
        assertEquals(ToolKind.Other, (transcript.items[0] as ToolCall).kind)
        assertNull(transcript.title)
        assertEquals(0.25f, transcript.contextUsed)
        val note = transcript.items.last() as Note
        assertEquals("noise", note.text)
        assertNull(note.title)
    }

    @Test
    fun aStepInTheBrowserWaitsForTheApp() {
        val step = """{"kind":"request","method":"_lace/browser","params":{"action":"read"}}"""
        apply(prompt("Look"))
        val first = apply(step)
        assertEquals(listOf(first), transcript.steps.map { it.key })
        assertEquals("read", transcript.steps[0].params.getString("action"))
        // The user has nothing to answer.
        assertTrue(transcript.waiting.isEmpty())
        assertEquals(1, transcript.items.size)

        val second = apply("""{"kind":"answered","request":$first}""", step)
        assertEquals(listOf(second), transcript.steps.map { it.key })
        apply("""{"kind":"turn_end","stop_reason":"cancelled"}""")
        assertTrue(transcript.steps.isEmpty())
    }

    @Test
    fun aMissingSignInIsShown() {
        apply(
            """{"kind":"state","state":"failed","code":"auth_required","message":"log in","auth_methods":[
                {"id":"a","name":"Browser"},{"id":"t","name":"Terminal","type":"terminal","args":["login"]}]}""",
        )
        assertEquals(AgentState.Failed, transcript.state)
        assertEquals("auth_required", transcript.code)
        assertEquals(listOf(null, listOf("login")), transcript.signIns.map { it.args })
    }

    @Test
    fun changesOfATurnAreListed() {
        val transcript = Transcript()
        transcript.apply(
            listOf(
                JSONObject(
                    """{"n": 5, "kind": "changes", "turn": 2, "count": 3, "late": true, "files": [
                    {"path": "a/b.rs", "change": "changed", "added": 2, "removed": 1, "can_revert": true},
                    {"path": {"raw": "61ff"}, "change": "created", "can_revert": false}]}""",
                ),
                JSONObject("""{"n": 6, "kind": "baseline", "turn": 7, "error": {"code": "no_space", "message": "full"}}"""),
            ),
        )
        val changes = transcript.items[0] as Changes
        assertEquals(2L, changes.turn)
        assertEquals(3, changes.count)
        assertEquals(true, changes.isLate)
        assertEquals(false, changes.isIncomplete)
        assertEquals(ChangedFile("a/b.rs", ChangeKind.Changed, 2, 1, true), changes.files[0])
        assertEquals(ChangedFile("a\uDCFF", ChangeKind.Created, null, null, false), changes.files[1])
        assertEquals(Unrecorded(6, "full"), transcript.items[1])
    }
}
