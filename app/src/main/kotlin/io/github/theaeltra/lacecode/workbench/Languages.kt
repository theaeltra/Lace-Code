package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.extension.ExtensionProblem
import io.github.theaeltra.lacecode.extension.Installed
import io.github.theaeltra.lacecode.extension.LanguageRules
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.extension.readLanguageRules
import io.github.theaeltra.lacecode.extension.readSnippets
import io.github.theaeltra.lacecode.icons.languageId
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

internal const val PLAIN_TEXT = "plaintext"

/** What Lace and the installed extensions know about one language. */
internal class LanguageParts(val rules: LanguageRules = LanguageRules(), val snippets: List<Snippet> = emptyList())

/** Languages, snippets, comments, and pairs of the installed extensions. Only for the main thread. */
internal class Languages(
    private val worker: CoroutineContext,
    /** The snippets that come with Lace. */
    private val builtIn: (language: String) -> List<Snippet> = { emptyList() },
    private val onChanged: () -> Unit,
) {
    /** Changes with the extensions, so that names can be looked up again. */
    var names by mutableStateOf(FileNames(emptyList()))
        private set

    private var extensions = emptyList<Installed>()
    private val known = HashMap<String, LanguageParts>()

    fun offer(installed: List<Installed>) {
        extensions = installed
        known.clear()
        names = FileNames(installed)
        onChanged()
    }

    fun languageOf(fileName: String) = names.languageOf(fileName)

    suspend fun parts(language: String): LanguageParts {
        known[language]?.let { return it }
        val asked = extensions
        val parts = withContext(worker) { read(asked, language) }
        if (asked === extensions) known[language] = parts
        return parts
    }

    private fun read(extensions: List<Installed>, language: String): LanguageParts {
        val rules = extensions.firstNotNullOfOrNull { extension ->
            extension.manifest.languages.firstOrNull { it.id == language && it.configuration != null }
                ?.let { part -> attempt { readLanguageRules(extension.text(part.configuration.orEmpty())) } }
        }
        val snippets = extensions.flatMap { extension ->
            extension.manifest.snippets
                .filter { it.language == null || it.language == language }
                .distinctBy { it.path }
                .flatMap { attempt { readSnippets(extension.text(it.path)) }.orEmpty() }
        }
        // Those of extensions come first, and hide the same ones of Lace.
        val all = snippets.filter { it.languages.isEmpty() || language in it.languages } +
            attempt { builtIn(language) }.orEmpty()
        return LanguageParts(rules = rules ?: LanguageRules(), snippets = all.distinctBy { it.prefixes to it.body })
    }

    /** One broken file does not take the others along. */
    private fun <T> attempt(read: () -> T): T? = try {
        read()
    } catch (_: ExtensionProblem) {
        null
    } catch (_: IOException) {
        null
    }
}

/** Finds the VS Code language id of a file. Lace's own table comes first. */
internal class FileNames(extensions: List<Installed>) {
    private val byName = HashMap<String, String>()
    private val byEnd = HashMap<String, String>()

    init {
        for (language in extensions.flatMap { it.manifest.languages }) {
            for (name in language.names) byName.putIfAbsent(name.lowercase(), language.id)
            for (end in language.extensions) byEnd.putIfAbsent(end.lowercase(), language.id)
        }
    }

    fun languageOf(fileName: String): String? {
        languageId(fileName)?.let { return it }
        val name = fileName.lowercase()
        byName[name]?.let { return it }
        return name.indices.asSequence()
            .filter { name[it] == '.' }
            .firstNotNullOfOrNull { byEnd[name.substring(it)] }
    }
}
