package io.github.theaeltra.lacecode

import android.app.Application
import io.github.theaeltra.lacecode.host.HostClient

class LaceApp : Application() {
    /** Shared by all screens, and kept while the activity is recreated. */
    val host: HostClient by lazy { HostClient(this) }
}
