package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.extension.LanguageRules
import io.github.theaeltra.lacecode.extension.isWord
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

/** Where a snippet is inserted. [before] and [after] are the text around the cursor. */
internal class SnippetPlace(
    val root: HostPath,
    val file: HostPath,
    /** From 1. */
    val line: Int,
    val selected: String,
    val before: String,
    val after: String,
    val language: String,
    val rules: LanguageRules,
)

/** The variables of VS Code, except the clipboard: Android tells the user whenever an app reads that. */
internal fun snippetVariables(place: SnippetPlace, now: ZonedDateTime): Map<String, String> {
    fun time(pattern: String) = now.format(DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH))
    val name = HostText.display(place.file.name)
    val start = place.before.substringAfterLast('\n')
    val end = place.after.substringBefore('\n')
    val block = place.rules.block ?: blockComment(place.language)
    return mapOf(
        "TM_SELECTED_TEXT" to place.selected,
        "TM_CURRENT_LINE" to start + place.selected + end,
        "TM_CURRENT_WORD" to start.takeLastWhile(::isWord) + end.takeWhile(::isWord),
        "TM_LINE_INDEX" to (place.line - 1).toString(),
        "TM_LINE_NUMBER" to place.line.toString(),
        "TM_FILENAME" to name,
        "TM_FILENAME_BASE" to (name.substringBeforeLast('.').ifEmpty { name }),
        "TM_DIRECTORY" to HostText.display(place.file.parent?.text.orEmpty()),
        "TM_FILEPATH" to HostText.display(place.file.text),
        "RELATIVE_FILEPATH" to HostText.display(place.file.relativeTo(place.root)),
        "WORKSPACE_NAME" to HostText.display(place.root.name),
        "WORKSPACE_FOLDER" to HostText.display(place.root.text),
        "CURSOR_INDEX" to "0",
        "CURSOR_NUMBER" to "1",
        "CURRENT_YEAR" to time("yyyy"),
        "CURRENT_YEAR_SHORT" to time("yy"),
        "CURRENT_MONTH" to time("MM"),
        "CURRENT_MONTH_NAME" to time("MMMM"),
        "CURRENT_MONTH_NAME_SHORT" to time("MMM"),
        "CURRENT_DATE" to time("dd"),
        "CURRENT_DAY_NAME" to time("EEEE"),
        "CURRENT_DAY_NAME_SHORT" to time("EEE"),
        "CURRENT_HOUR" to time("HH"),
        "CURRENT_MINUTE" to time("mm"),
        "CURRENT_SECOND" to time("ss"),
        "CURRENT_SECONDS_UNIX" to now.toEpochSecond().toString(),
        "CURRENT_TIMEZONE_OFFSET" to time("xxx"),
        "RANDOM" to Random.nextInt(1_000_000).toString().padStart(6, '0'),
        "RANDOM_HEX" to Random.nextInt(0x1000000).toString(16).padStart(6, '0'),
        "UUID" to UUID.randomUUID().toString(),
        "LINE_COMMENT" to (place.rules.line ?: lineComment(place.language)),
        "BLOCK_COMMENT_START" to block.first,
        "BLOCK_COMMENT_END" to block.second,
    )
}

private fun lineComment(language: String) = when (language) {
    "python", "toml", "shellscript", "yaml", "ruby", "perl", "r", "makefile", "dockerfile", "ini", "properties",
    "plaintext" -> "#"
    "lua", "sql", "haskell" -> "--"
    "html", "xml", "markdown", "css" -> ""
    else -> "//"
}

private fun blockComment(language: String) = when (language) {
    "html", "xml", "markdown" -> "<!--" to "-->"
    "python" -> "\"\"\"" to "\"\"\""
    else -> "/*" to "*/"
}
