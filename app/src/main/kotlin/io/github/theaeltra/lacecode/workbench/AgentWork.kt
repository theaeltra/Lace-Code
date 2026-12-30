package io.github.theaeltra.lacecode.workbench

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.app.NotificationCompat
import io.github.theaeltra.lacecode.MainActivity
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentNews
import io.github.theaeltra.lacecode.agent.AgentState
import io.github.theaeltra.lacecode.agent.AgentStatus
import io.github.theaeltra.lacecode.agent.NewsKind
import io.github.theaeltra.lacecode.agent.Outcome
import io.github.theaeltra.lacecode.agent.TurnWatch
import io.github.theaeltra.lacecode.agent.lastTurn
import io.github.theaeltra.lacecode.agent.visibleProse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the app and its connection alive while an agent works, and tells the user when the agent
 * is done or needs an answer. Only for the main thread.
 */
internal class AgentWork(
    private val context: Context,
    private val scope: CoroutineScope,
    private val workbench: Workbench,
) {
    private data class Seen(val sessions: List<AgentStatus>, val isVisible: Boolean, val isGivenUp: Boolean)

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val watch = TurnWatch()
    private var service: AgentService? = null

    /** What the service has to show. Null when no agent works. */
    private var shown: Notification? = null

    /** Android refused to start the service in the background. */
    private var isRefused = false

    /** The connection did not come back, so there is nothing to keep alive. */
    private var isGivenUp by mutableStateOf(false)

    /** Whether the activity is on the screen. */
    var isVisible by mutableStateOf(false)
        private set

    fun start() {
        createChannels()
        scope.launch {
            snapshotFlow { Seen(sessions(), isVisible, isGivenUp) }.collectLatest { seen ->
                // The start of a turn, its end, and a replay arrive in pieces.
                if (shown != null && seen.sessions.none { it.isWorking }) delay(SETTLE_MS)
                apply(seen)
            }
        }
        scope.launch {
            snapshotFlow { workbench.isConnected || isVisible }.collectLatest { isFine ->
                if (!isFine) {
                    delay(GIVE_UP_MS)
                    if (shown != null) {
                        post(LOST, LOST_ID, context.getString(R.string.agent_lost), context.getString(R.string.agent_lost_help), null)
                    }
                }
                isGivenUp = !isFine
            }
        }
    }

    fun onVisible(isVisible: Boolean) {
        this.isVisible = isVisible
        if (isVisible) isRefused = false
    }

    /** Shows again what Android kept back before the user allowed notifications. */
    fun onAllowed() {
        shown?.let { manager.notify(WORK_ID, it) }
    }

    fun stopAll() {
        val agents = workbench.project?.agents ?: return
        for (session in agents.sessions.filter { it.isSending || it.isRunning }) agents.cancel(session)
    }

    /** Takes the notification away, because another workbench takes over. */
    fun end() {
        shown = null
        service?.finish()
        workbench.host.working = false
    }

    /** Called when the service was started. Null when there is nothing left to do. */
    fun onServiceStarted(service: AgentService): Notification? {
        this.service = service
        return shown
    }

    fun onServiceEnded(service: AgentService) {
        if (this.service === service) this.service = null
    }

    /** Android wants a notification from a service even if it ends right away. */
    fun placeholder(): Notification = working(emptyList())

    private fun sessions(): List<AgentStatus> = workbench.project?.agents?.sessions.orEmpty().map { session ->
        val transcript = session.transcript
        val turn = if (session.isRunning) null else lastTurn(transcript.items)
        AgentStatus(
            id = session.id,
            title = session.title,
            isSending = session.isSending,
            isRunning = session.isRunning,
            isWaiting = session.isWaiting,
            turn = turn?.number ?: 0,
            outcome = turn?.outcome ?: Outcome.Done,
            hasFailed = session.isLoaded && transcript.state == AgentState.Failed,
            changedFiles = turn?.changedFiles ?: 0,
        )
    }

    private fun apply(seen: Seen) {
        val news = watch.update(seen.sessions)
        if (seen.isVisible) {
            // Everything is on the screen or one tap away.
            manager.activeNotifications.filter { it.tag != null }.forEach { manager.cancel(it.tag, it.id) }
        } else {
            news.forEach(::tell)
        }
        val busy = if (seen.isGivenUp) emptyList() else seen.sessions.filter { it.isWorking }
        workbench.host.working = busy.isNotEmpty()
        if (busy.isEmpty()) {
            shown = null
            service?.finish()
            return
        }
        val notification = working(busy)
        shown = notification
        if (seen.isVisible) workbench.askToNotify()
        when {
            service != null -> manager.notify(WORK_ID, notification)
            !isRefused -> try {
                context.startForegroundService(Intent(context, AgentService::class.java))
            } catch (_: IllegalStateException) {
                // Not allowed from the background. The next look at the app tries again.
                isRefused = true
            }
        }
    }

    private fun working(sessions: List<AgentStatus>): Notification {
        val waiting = sessions.firstOrNull { it.isWaiting }
        val told = waiting ?: sessions.firstOrNull()
        val title = when {
            waiting != null -> context.getString(R.string.agent_needs_answer)
            sessions.size > 1 -> context.getString(R.string.agents_work, sessions.size)
            else -> context.getString(R.string.agent_is_working)
        }
        val stop = PendingIntent.getService(
            context,
            0,
            Intent(context, AgentService::class.java).setAction(AgentService.STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, WORK)
            .setSmallIcon(R.drawable.ic_agent)
            .setContentTitle(title)
            .setContentText(told?.title?.let(::visibleProse))
            .setContentIntent(opening(told?.id))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(if (sessions.size > 1) R.string.stop_all else R.string.stop), stop)
            .build()
    }

    private fun tell(news: AgentNews) {
        val title = when (news.kind) {
            NewsKind.Waiting -> R.string.agent_needs_answer
            NewsKind.Done -> R.string.agent_is_done
            NewsKind.Problem -> R.string.agent_has_problem
        }
        val text = listOfNotNull(
            news.title?.let(::visibleProse),
            news.changedFiles.takeIf { it > 0 }?.let { context.getString(R.string.files_changed_short, it) },
        ).joinToString(" · ")
        post(news.session, NEWS_ID, context.getString(title), text, news.session)
    }

    private fun post(tag: String, id: Int, title: String, text: String, session: String?) {
        val notification = NotificationCompat.Builder(context, NEWS)
            .setSmallIcon(R.drawable.ic_agent)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(opening(session))
            .setAutoCancel(true)
            .build()
        manager.notify(tag, id, notification)
    }

    /** A request is only answered in the app, where all of it can be read. */
    private fun opening(session: String?): PendingIntent = PendingIntent.getActivity(
        context,
        session.hashCode(),
        Intent(context, MainActivity::class.java)
            .setAction(MainActivity.SHOW_AGENT)
            .putExtra(MainActivity.EXTRA_SESSION, session)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun createChannels() {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    WORK,
                    context.getString(R.string.channel_agent_work),
                    NotificationManager.IMPORTANCE_LOW,
                ),
                NotificationChannel(
                    NEWS,
                    context.getString(R.string.channel_agent_news),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            ),
        )
    }

    companion object {
        const val WORK_ID = 1
        private const val NEWS_ID = 2
        private const val LOST_ID = 3
        private const val WORK = "agent_work"
        private const val NEWS = "agent_news"
        private const val LOST = "lost"
        private const val SETTLE_MS = 1_000L
        private const val GIVE_UP_MS = 180_000L

        fun mayNotify(context: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
}
