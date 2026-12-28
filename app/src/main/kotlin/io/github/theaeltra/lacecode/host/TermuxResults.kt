package io.github.theaeltra.lacecode.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * How a script ended. [error] is Termux's own complaint, in which case nothing
 * ran. A host that works reports only when it exits.
 */
data class TermuxResult(val launchId: Int, val exitCode: Int?, val error: String, val stderr: String)

object TermuxResults {
    private val results = MutableSharedFlow<TermuxResult>(extraBufferCapacity = 16)

    val flow: SharedFlow<TermuxResult> = results.asSharedFlow()

    internal fun publish(result: TermuxResult) {
        results.tryEmit(result)
    }
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = intent.getBundleExtra("result") ?: return
        TermuxResults.publish(
            TermuxResult(
                launchId = intent.getIntExtra(EXTRA_LAUNCH_ID, 0),
                exitCode = if (result.containsKey("exitCode")) result.getInt("exitCode") else null,
                error = result.getString("errmsg").orEmpty(),
                stderr = result.getString("stderr").orEmpty(),
            ),
        )
    }

    companion object {
        const val EXTRA_LAUNCH_ID = "io.github.theaeltra.lacecode.LAUNCH_ID"
    }
}
