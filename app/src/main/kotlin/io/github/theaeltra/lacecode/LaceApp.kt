package io.github.theaeltra.lacecode

import android.app.Application
import io.github.theaeltra.lacecode.host.HostClient
import io.github.theaeltra.lacecode.workbench.Workbench

class LaceApp : Application() {
    /** Shared by all screens, and kept while the activity is recreated. */
    val host: HostClient by lazy { HostClient(this) }

    /** Open projects and tabs. They outlive the activity, so rotating the phone keeps undo. */
    internal val workbench by lazy { Workbench(this, host) }
}
