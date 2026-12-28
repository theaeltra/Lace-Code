package io.github.theaeltra.lacecode.host

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Everything Lace asks of the Termux app. */
class Termux(private val context: Context) {
    /** Null if Termux is not installed. */
    fun version(): String? = try {
        context.packageManager.getPackageInfo(PACKAGE, 0).versionName.orEmpty()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    fun mayRunCommands(): Boolean =
        ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun launchIntent(): Intent? = context.packageManager.getLaunchIntentForPackage(PACKAGE)

    /**
     * Runs [script] in Bash inside Termux. How it ended arrives in
     * [TermuxResults] with the same [launchId].
     *
     * Throws SecurityException without the permission, and
     * IllegalStateException if Android refuses to start Termux.
     */
    fun runScript(script: String, launchId: Int) {
        val result = Intent(context, TermuxResultReceiver::class.java)
            .putExtra(TermuxResultReceiver.EXTRA_LAUNCH_ID, launchId)
        // Termux adds the result to this intent, so it has to be mutable.
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingResult = PendingIntent.getBroadcast(
            context,
            launchId,
            result,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
        val intent = Intent("$PACKAGE.RUN_COMMAND")
            .setClassName(PACKAGE, "$PACKAGE.app.RunCommandService")
            .putExtra("$PACKAGE.RUN_COMMAND_PATH", "\$PREFIX/bin/bash")
            .putExtra("$PACKAGE.RUN_COMMAND_ARGUMENTS", arrayOf("-s"))
            .putExtra("$PACKAGE.RUN_COMMAND_STDIN", script)
            .putExtra("$PACKAGE.RUN_COMMAND_WORKDIR", "~/")
            .putExtra("$PACKAGE.RUN_COMMAND_BACKGROUND", true)
            .putExtra("$PACKAGE.RUN_COMMAND_COMMAND_LABEL", "Lace Code host")
            .putExtra("$PACKAGE.RUN_COMMAND_PENDING_INTENT", pendingResult)
        checkNotNull(context.startForegroundService(intent)) {
            "RunCommandService was not found"
        }
    }

    companion object {
        const val PACKAGE = "com.termux"
        const val PERMISSION = "com.termux.permission.RUN_COMMAND"

        /** The user pastes this into Termux once. See `docs/PROTOCOL.md`. */
        const val SETUP_COMMAND =
            "mkdir -p ~/.termux && f=~/.termux/termux.properties && touch \"\$f\" && " +
                "sed -i '/^[# ]*allow-external-apps/d' \"\$f\" && " +
                "printf '\\nallow-external-apps = true\\n' >> \"\$f\" && termux-reload-settings"

        /**
         * Passing a script on stdin needs Termux 0.109. Versions in another
         * format, such as the one from Google Play, get the benefit of the doubt.
         */
        fun isTooOld(version: String): Boolean {
            val parts = Regex("""^(\d+)\.(\d+)""").find(version)?.groupValues ?: return false
            return parts[1].toInt() == 0 && parts[2].toInt() < 109
        }
    }
}
