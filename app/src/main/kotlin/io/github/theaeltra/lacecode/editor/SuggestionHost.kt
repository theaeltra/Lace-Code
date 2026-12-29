package io.github.theaeltra.lacecode.editor

import io.github.theaeltra.lacecode.language.Point
import org.json.JSONArray
import org.json.JSONObject

/** The text as the suggestion list needs it. */
internal interface TypedText : EditedText {
    val hasSelection: Boolean
    val cursorCount: Int
    val caretRow: Int
    val caretColumn: Int

    /** Whether the text right before the cursor is in a string or a comment. */
    val isInQuotes: Boolean

    fun textBefore(length: Int): String
    fun pointOf(position: Int): Point
    fun atPoint(point: Point): Int
    fun complete(start: Int, end: Int, text: String, isSnippet: Boolean, edits: JSONArray?, variables: JSONObject)
}

/** The view as the suggestion list needs it. */
internal interface SuggestionHost {
    val typedText: TypedText?
    val rowHeight: Int
    val shownHeight: Int

    fun xOf(column: Int): Float
    fun topOf(row: Int): Float
    fun edit(follow: Boolean, action: () -> Unit)
}
