package io.github.theaeltra.lacecode

import android.app.Application
import io.github.theaeltra.lacecode.host.TermuxClient
import io.github.theaeltra.lacecode.workbench.Servers

class LaceApp : Application() {
    /** Shared by all screens, and kept while the activity is recreated. */
    val host by lazy { TermuxClient(this) }

    /** Open projects and tabs. They outlive the activity, so rotating the phone keeps undo. */
    internal val workbench get() = servers.workbench

    internal val servers by lazy { Servers(this, host) }
}
