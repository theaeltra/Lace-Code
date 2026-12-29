package io.github.theaeltra.lacecode.workbench

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import io.github.theaeltra.lacecode.LaceApp

/** Runs only while an agent works. All decisions are made by [AgentWork]. */
internal class AgentService : Service() {
    private val work by lazy { (application as LaceApp).workbench.agentWork }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = work.onServiceStarted(this)
        try {
            ServiceCompat.startForeground(
                this,
                AgentWork.WORK_ID,
                notification ?: work.placeholder(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } catch (_: IllegalStateException) {
            // The app went to the background in between, and Android does not allow it from there.
            finish()
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) work.stopAll()
        if (notification == null) finish()
        return START_NOT_STICKY
    }

    fun finish() {
        work.onServiceEnded(this)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        work.onServiceEnded(this)
        super.onDestroy()
    }

    companion object {
        const val STOP = "io.github.theaeltra.lacecode.STOP_AGENTS"
    }
}
