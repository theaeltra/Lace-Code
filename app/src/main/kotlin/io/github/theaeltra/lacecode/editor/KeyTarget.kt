package io.github.theaeltra.lacecode.editor

import android.view.KeyEvent

/** A view that takes what the key row types. */
internal interface KeyTarget {
    /** Sends the event the way of a hardware keyboard, through the activity. */
    fun pressKey(event: KeyEvent)

    fun typeText(text: String)

    /** Ends the word that the keyboard is composing. */
    fun restartInput()
}
