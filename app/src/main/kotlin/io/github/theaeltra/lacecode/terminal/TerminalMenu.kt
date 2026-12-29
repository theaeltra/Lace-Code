package io.github.theaeltra.lacecode.terminal

import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import io.github.theaeltra.lacecode.R

/** The floating menu next to the selection. */
internal class TerminalMenu(private val view: TerminalView) : ActionMode.Callback2() {
    private var mode: ActionMode? = null

    fun show() {
        val current = mode
        if (current == null) {
            mode = view.startActionMode(this, ActionMode.TYPE_FLOATING)
        } else {
            current.invalidate()
            current.invalidateContentRect()
        }
    }

    fun hide() {
        val current = mode ?: return
        mode = null
        current.finish()
    }

    fun hideWhileScrolling() {
        val current = mode ?: return
        current.invalidateContentRect()
        current.hide(ActionMode.DEFAULT_HIDE_DURATION.toLong())
    }

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        val items = listOf(
            android.R.id.copy to android.R.string.copy,
            android.R.id.paste to android.R.string.paste,
            android.R.id.selectAll to android.R.string.selectAll,
            R.id.open_link to R.string.open_link,
            R.id.ask_agent to R.string.ask_agent_about,
        )
        items.forEachIndexed { order, (id, title) -> menu.add(Menu.NONE, id, order, title) }
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        menu.findItem(android.R.id.copy)?.isVisible = view.screen?.hasSelection == true
        menu.findItem(android.R.id.paste)?.isVisible = view.canPaste
        menu.findItem(R.id.open_link)?.isVisible = view.touchedLink != null
        menu.findItem(R.id.ask_agent)?.isVisible = view.screen?.hasSelection == true && view.onAskAgent != null
        return true
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        if (!view.runMenuItem(item.itemId)) return false
        if (item.itemId == android.R.id.selectAll) show() else hide()
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) {
        if (this.mode === mode) this.mode = null
    }

    override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) =
        this.view.selectionBounds(outRect)
}
