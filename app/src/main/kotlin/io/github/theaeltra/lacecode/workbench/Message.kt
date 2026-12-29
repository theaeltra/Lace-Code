package io.github.theaeltra.lacecode.workbench

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostException

/** Text for the user, translated when it is shown. An argument can be a [Message] as well. */
internal data class Message(@StringRes val id: Int, val args: List<Any>) {
    constructor(@StringRes id: Int, vararg args: Any) : this(id, args.toList())

    fun resolve(context: Context): String =
        context.getString(id, *args.map { if (it is Message) it.resolve(context) else it }.toTypedArray())

    @Composable
    fun text() = resolve(LocalContext.current)

    companion object {
        /** Why the host refused, as a sentence. */
        fun reason(error: HostException) = Message(
            when (error.code) {
                "not_found" -> R.string.reason_not_found
                "exists" -> R.string.reason_exists
                "conflict" -> R.string.reason_conflict
                "permission_denied" -> R.string.reason_permission
                "no_space" -> R.string.reason_no_space
                "not_a_directory" -> R.string.reason_not_a_folder
                "not_a_file" -> R.string.reason_not_a_file
                "too_large" -> R.string.reason_too_large
                "folder_read_only" -> R.string.reason_folder_read_only
                "inside_itself" -> R.string.reason_inside_itself
                "disconnected", "host_outdated" -> R.string.reason_disconnected
                "unsupported" -> R.string.reason_host_is_older
                else -> R.string.reason_unknown
            },
        )
    }
}

internal class NoticeAction(@StringRes val label: Int, val run: () -> Unit)

internal class Notice(val message: Message, val action: NoticeAction? = null)

/** The message at the bottom of the screen. The screen takes it away after some seconds. */
internal class Notices {
    var current by mutableStateOf<Notice?>(null)
        private set

    fun show(message: Message, action: NoticeAction? = null) {
        current = Notice(message, action)
    }

    fun dismiss(notice: Notice) {
        if (current === notice) current = null
    }
}
