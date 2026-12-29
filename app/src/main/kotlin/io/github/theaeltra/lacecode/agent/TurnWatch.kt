package io.github.theaeltra.lacecode.agent

/** How a turn ended. */
internal enum class Outcome { Done, Cancelled, Problem }

/** One session as the notifications see it. */
internal data class AgentStatus(
    val id: String,
    val title: String?,
    /** A message is on its way, which includes starting the agent. */
    val isSending: Boolean,
    val isRunning: Boolean,
    val isWaiting: Boolean,
    /** The number of the latest turn, 0 before the first. */
    val turn: Long,
    val outcome: Outcome,
    val hasFailed: Boolean,
    val changedFiles: Int,
) {
    val isWorking get() = isSending || isRunning
}

internal enum class NewsKind { Waiting, Done, Problem }

internal data class AgentNews(val session: String, val title: String?, val kind: NewsKind, val changedFiles: Int = 0)

/** Finds out what is worth telling a user who is looking at something else. */
internal class TurnWatch {
    private class Period(val turn: Long) {
        var hasRun = false
        var isWaiting = false
    }

    private val periods = HashMap<String, Period>()

    fun update(sessions: List<AgentStatus>): List<AgentNews> {
        periods.keys.retainAll(sessions.mapTo(HashSet()) { it.id })
        return sessions.mapNotNull(::update)
    }

    private fun update(now: AgentStatus): AgentNews? {
        if (now.isWorking) {
            val period = periods.getOrPut(now.id) { Period(now.turn) }
            period.hasRun = period.hasRun || now.isRunning
            val isNew = now.isWaiting && !period.isWaiting
            period.isWaiting = now.isWaiting
            return if (isNew) AgentNews(now.id, now.title, NewsKind.Waiting) else null
        }
        val period = periods.remove(now.id) ?: return null
        val kind = when {
            // Nothing was sent: the user gave up, or the agent did not come up.
            !period.hasRun && now.turn == period.turn -> if (now.hasFailed) NewsKind.Problem else return null
            now.outcome == Outcome.Cancelled -> return null
            now.outcome == Outcome.Problem -> NewsKind.Problem
            else -> NewsKind.Done
        }
        return AgentNews(now.id, now.title, kind, now.changedFiles)
    }
}

/** What the notifications need to know about the latest turn. */
internal class LastTurn(val number: Long, val outcome: Outcome, val changedFiles: Int)

internal fun lastTurn(items: List<AgentItem>): LastTurn {
    var outcome = Outcome.Done
    var changed = 0
    for (index in items.indices.reversed()) {
        when (val item = items[index]) {
            is UserMessage -> return LastTurn(item.key, outcome, changed)
            is TurnEnd -> outcome = if (item.reason in CANCELLED) Outcome.Cancelled else Outcome.Problem
            is Changes -> changed = item.count
            else -> Unit
        }
    }
    return LastTurn(0, outcome, changed)
}

/** "stopped" is the code of a session that the user ended during its turn. */
private val CANCELLED = setOf("cancelled", "stopped")
