package io.github.theaeltra.lacecode.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnWatchTest {
    private val watch = TurnWatch()

    private fun status(
        isSending: Boolean = false,
        isRunning: Boolean = false,
        isWaiting: Boolean = false,
        turn: Long = 0,
        outcome: Outcome = Outcome.Done,
        hasFailed: Boolean = false,
    ) = AgentStatus("a", "Title", isSending, isRunning, isWaiting, turn, outcome, hasFailed, changedFiles = 2)

    private fun kinds(status: AgentStatus) = watch.update(listOf(status)).map { it.kind }

    @Test
    fun aFinishedTurnIsToldOnce() {
        assertEquals(emptyList<NewsKind>(), kinds(status(turn = 3)))
        assertEquals(emptyList<NewsKind>(), kinds(status(isSending = true, turn = 3)))
        assertEquals(emptyList<NewsKind>(), kinds(status(isRunning = true)))
        assertEquals(listOf(AgentNews("a", "Title", NewsKind.Done, 2)), watch.update(listOf(status(turn = 9))))
        assertEquals(emptyList<NewsKind>(), kinds(status(turn = 9)))
    }

    @Test
    fun aTurnThatWasTooShortToBeSeenIsTold() {
        kinds(status(isSending = true, turn = 3))
        assertEquals(listOf(NewsKind.Done), kinds(status(turn = 9)))
    }

    @Test
    fun eachRequestIsToldOnce() {
        kinds(status(isRunning = true))
        assertEquals(listOf(NewsKind.Waiting), kinds(status(isRunning = true, isWaiting = true)))
        assertEquals(emptyList<NewsKind>(), kinds(status(isRunning = true, isWaiting = true)))
        assertEquals(emptyList<NewsKind>(), kinds(status(isRunning = true)))
        assertEquals(listOf(NewsKind.Waiting), kinds(status(isRunning = true, isWaiting = true)))
    }

    @Test
    fun whatTheUserStoppedIsNoNews() {
        kinds(status(isRunning = true))
        assertEquals(emptyList<NewsKind>(), kinds(status(turn = 9, outcome = Outcome.Cancelled)))
        kinds(status(isSending = true, turn = 9))
        assertEquals(emptyList<NewsKind>(), kinds(status(turn = 9)))
    }

    @Test
    fun problemsAreTold() {
        kinds(status(isRunning = true))
        assertEquals(listOf(NewsKind.Problem), kinds(status(turn = 9, outcome = Outcome.Problem)))
        kinds(status(isSending = true, turn = 9))
        assertEquals(listOf(NewsKind.Problem), kinds(status(turn = 9, hasFailed = true)))
    }

    @Test
    fun aSessionThatIsGoneIsForgotten() {
        kinds(status(isRunning = true))
        assertEquals(emptyList<AgentNews>(), watch.update(emptyList()))
        assertEquals(emptyList<NewsKind>(), kinds(status(turn = 9)))
    }

    @Test
    fun theLastTurnIsReadFromTheConversation() {
        val first = listOf(UserMessage(3, "a", emptyList()), TurnEnd(5, "cancelled", null))
        assertEquals(Outcome.Cancelled, lastTurn(first).outcome)
        val second = first + UserMessage(6, "b", emptyList())
        assertEquals(Outcome.Done, lastTurn(second).outcome)
        assertEquals(6L, lastTurn(second).number)
        val third = second + TurnEnd(8, "agent_failed", "no") + Changes(9, 6, emptyList(), 4, isIncomplete = false, isLate = false)
        assertEquals(Outcome.Problem, lastTurn(third).outcome)
        assertEquals(4, lastTurn(third).changedFiles)
        assertEquals(0L, lastTurn(emptyList()).number)
    }
}
