package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.extension.Category
import io.github.theaeltra.lacecode.extension.ExtensionProblem
import io.github.theaeltra.lacecode.extension.ExtensionStore
import io.github.theaeltra.lacecode.extension.Flaw
import io.github.theaeltra.lacecode.extension.Installed
import io.github.theaeltra.lacecode.extension.Manifest
import io.github.theaeltra.lacecode.extension.Offer
import io.github.theaeltra.lacecode.extension.OfferDetails
import io.github.theaeltra.lacecode.extension.Registry
import io.github.theaeltra.lacecode.extension.isNewer
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.icons.IconTheme
import io.github.theaeltra.lacecode.theme.ThemeKind
import io.github.theaeltra.lacecode.theme.ThemeProblem
import io.github.theaeltra.lacecode.theme.colorTheme
import io.github.theaeltra.lacecode.theme.readTheme
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import javax.net.ssl.SSLException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The installation that is running. */
internal class Installing(val id: String?, val title: String) {
    var bytes by mutableLongStateOf(0)
    var size by mutableStateOf<Long?>(null)

    /** False once files are being replaced, which takes a moment and must not stop halfway. */
    var canCancel by mutableStateOf(true)
    internal var job: Job? = null
}

/** One extension that the user looks at. */
internal class ExtensionPage(val id: String, val offer: Offer?) {
    var details by mutableStateOf<OfferDetails?>(null)
    var problem by mutableStateOf<Message?>(null)
}

/** Installed extensions, and those that a registry offers. Only for the main thread. */
internal class Extensions(
    private val scope: CoroutineScope,
    private val worker: CoroutineContext,
    private val store: ExtensionStore,
    private val registry: Registry,
    /** For downloads. */
    private val cache: File,
    private val notices: Notices,
    private val themes: Themes,
    private val iconThemes: IconThemes,
    private val languages: Languages,
    private val programs: Programs,
) {
    var installed by mutableStateOf(emptyList<Installed>())
        private set

    /** Later versions of installed extensions, by id. Known only after [checkUpdates]. */
    var updates by mutableStateOf(emptyMap<String, Offer>())
        private set
    var isChecking by mutableStateOf(false)
        private set

    var query by mutableStateOf(TextFieldValue())
        private set
    var category by mutableStateOf(Category.Themes)
        private set
    var offers by mutableStateOf(emptyList<Offer>())
        private set
    var hasMore by mutableStateOf(false)
        private set
    var isSearching by mutableStateOf(false)
        private set
    var problem by mutableStateOf<Message?>(null)
        private set

    var page by mutableStateOf<ExtensionPage?>(null)
        private set
    var installing by mutableStateOf<Installing?>(null)
        private set

    private val turns = Mutex()
    private var searching: Job? = null
    private var hasSearched = false
    private var opening: Job? = null

    /** Reads what is installed. Before the themes start, because the chosen one can be among them. */
    suspend fun start() {
        installed = turns.withLock { withContext(worker) { store.read() } }
        themes.offer(entries())
        iconThemes.offer(iconEntries())
        languages.offer(installed)
    }

    fun find(id: String) = installed.firstOrNull { it.id == id }

    /** Fills the list the first time that the view is shown. */
    fun onShown() {
        if (!hasSearched) search()
    }

    fun onQuery(value: TextFieldValue) {
        val isSame = value.text.trim() == query.text.trim()
        query = value
        if (!isSame) search(pause = 400)
    }

    fun search(pause: Long = 0) = load(isMore = false, pause)

    fun choose(category: Category) {
        if (category == this.category) return
        this.category = category
        offers = emptyList()
        hasMore = false
        search()
    }

    fun loadMore() {
        if (hasMore && !isSearching) load(isMore = true, pause = 0)
    }

    private fun load(isMore: Boolean, pause: Long) {
        searching?.cancel()
        hasSearched = true
        isSearching = true
        problem = null
        val wanted = query.text.trim()
        val before = if (isMore) offers else emptyList()
        searching = scope.launch {
            delay(pause)
            attempt(onFailure = { fail(isMore, it) }) {
                val found = withContext(worker) { registry.search(wanted, category, before.size) }
                val known = before.mapTo(HashSet()) { it.id }
                offers = before + found.list.filter { known.add(it.id) }
                hasMore = found.list.isNotEmpty() && before.size + found.list.size < found.total
            }
            isSearching = false
        }
    }

    private fun fail(isMore: Boolean, message: Message) {
        // Results of another search would be taken for those of this one.
        if (!isMore) {
            offers = emptyList()
            hasMore = false
        }
        problem = message
    }

    fun open(offer: Offer) {
        val page = ExtensionPage(offer.id, offer)
        this.page = page
        loadDetails(page, offer)
    }

    /** Shows an installed extension from its own files, so that nobody learns about it. */
    fun open(extension: Installed) {
        val offer = updates[extension.id] ?: offers.firstOrNull { it.id == extension.id }
        page = ExtensionPage(extension.id, offer)
    }

    /** Shows an extension that is only in Termux, such as one of the user's own. */
    fun open(program: Program) {
        page = ExtensionPage(program.id, null)
    }

    fun retry(page: ExtensionPage) {
        page.offer?.let { loadDetails(page, it) }
    }

    fun closePage() {
        opening?.cancel()
        page = null
    }

    private fun loadDetails(page: ExtensionPage, offer: Offer) {
        opening?.cancel()
        page.problem = null
        opening = scope.launch {
            attempt(onFailure = { page.problem = it }) {
                page.details = withContext(worker) { registry.details(offer.publisher, offer.name) }
            }
        }
    }

    fun install(offer: Offer) = begin(offer.id, offer.title) { progress, file ->
        val details = page?.takeIf { it.id == offer.id }?.details
            ?: withContext(worker) { registry.details(offer.publisher, offer.name) }
        progress.size = details.size
        withContext(worker) {
            val context = currentCoroutineContext()
            registry.download(details, file) { bytes ->
                progress.bytes = bytes
                context.isActive
            }
        }
        offer.id
    }

    /** Installs a `.vsix` that the user picked. */
    fun install(item: ImportItem) = begin(null, importName(item.name)) { progress, file ->
        withContext(worker) {
            val context = currentCoroutineContext()
            item.open().use { source ->
                file.outputStream().use { target ->
                    val part = ByteArray(64 * 1024)
                    var size = 0L
                    while (context.isActive) {
                        val count = source.read(part)
                        if (count < 0) break
                        size += count
                        if (size > MAX_FILE) throw ExtensionProblem(Flaw.TooLarge)
                        target.write(part, 0, count)
                        progress.bytes = size
                    }
                }
            }
        }
        null
    }

    /** [fetch] writes the package to the file, and returns the id that it must have, if that is known. */
    private fun begin(id: String?, title: String, fetch: suspend (Installing, File) -> String?) {
        if (installing != null) {
            notices.show(Message(R.string.install_is_running))
            return
        }
        val progress = Installing(id, title)
        installing = progress
        val job = scope.launch {
            val file = File(cache, "extension-${UUID.randomUUID()}.vsix")
            try {
                attempt(onFailure = { notices.show(Message(R.string.could_not_install, title, it)) }) {
                    val expected = fetch(progress, file)
                    progress.canCancel = false
                    withContext(NonCancellable) { place(file, expected) }
                }
            } finally {
                withContext(NonCancellable + worker) { file.delete() }
            }
        }
        progress.job = job
        // Also when it is given up before it starts.
        job.invokeOnCompletion { scope.launch { if (installing === progress) installing = null } }
    }

    fun cancel() {
        val progress = installing?.takeIf { it.canCancel } ?: return
        progress.job?.cancel()
        // A download notices it only with its next bytes.
        installing = null
    }

    private suspend fun place(file: File, expected: String?) {
        val before = installed
        val new = turns.withLock {
            withContext(worker) { store.install(file, expected) }.also { read() }
        }
        val isUpdate = before.any { it.id == new.id }
        updates = updates - new.id
        themes.offer(entries(), changed = new.id)
        iconThemes.offer(iconEntries(), changed = new.id)
        languages.offer(installed)
        notices.show(Message(R.string.installed_extension, new.manifest.title))
        if (!isUpdate) {
            when {
                new.manifest.themes.isNotEmpty() -> themes.isOpen = true
                new.manifest.iconThemes.isNotEmpty() -> iconThemes.isOpen = true
            }
        }
        if (new.manifest.hasCode) placeProgram(file, new)
    }

    /** The program goes to Termux. Without a connection the other parts of the extension work all the same. */
    private suspend fun placeProgram(file: File, new: Installed) {
        val manifest = new.manifest
        try {
            val program = programs.install(file)
            val isShowingThemes = themes.isOpen || iconThemes.isOpen
            if (program != null && program.id !in programs.wanted && !isShowingThemes) programs.asking = program
        } catch (error: HostException) {
            notices.show(Message(R.string.could_not_install_program, manifest.title, Programs.explain(error)))
        }
    }

    fun remove(id: String) {
        val title = find(id)?.manifest?.title ?: programs.find(id)?.manifest?.title ?: return
        scope.launch {
            if (!programs.remove(id)) return@launch
            if (find(id) == null) {
                notices.show(Message(R.string.removed_extension, title))
                return@launch
            }
            attempt(onFailure = { notices.show(Message(R.string.could_not_remove, title, it)) }) {
                turns.withLock {
                    withContext(worker) { store.remove(id) }
                    read()
                }
                updates = updates - id
                themes.offer(entries(), changed = id)
                iconThemes.offer(iconEntries(), changed = id)
                languages.offer(installed)
                notices.show(Message(R.string.removed_extension, title))
            }
        }
    }

    private suspend fun read() {
        installed = withContext(worker) { store.read() }
    }

    /** Asks the registry about each installed extension. Only when the user wants it, because it learns their names. */
    fun checkUpdates() {
        if (isChecking) return
        isChecking = true
        scope.launch {
            val found = HashMap<String, Offer>()
            var failure: Message? = null
            for (extension in installed) {
                val manifest = extension.manifest
                try {
                    val details = withContext(worker) { registry.details(manifest.publisher, manifest.name) }
                    if (isNewer(details.offer.version, manifest.version)) found[extension.id] = details.offer
                } catch (_: ExtensionProblem) {
                    // Not in this registry, or not there in a form that can be installed.
                } catch (error: IOException) {
                    failure = explain(error)
                    break
                }
            }
            updates = found.filterKeys { find(it) != null }
            isChecking = false
            val message = failure ?: if (found.isEmpty()) Message(R.string.no_updates) else null
            message?.let { notices.show(it) }
        }
    }

    /** A blocking call that fails after it was given up says nothing about the one that took its place. */
    private suspend fun attempt(onFailure: (Message) -> Unit, work: suspend () -> Unit) {
        try {
            work()
        } catch (error: ExtensionProblem) {
            currentCoroutineContext().ensureActive()
            onFailure(explain(error))
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            onFailure(explain(error))
        }
    }

    private fun entries() = installed.flatMap { extension ->
        extension.manifest.themes.map { part ->
            val id = "${extension.id}/${part.id}"
            val kind = ThemeKind.of(part.uiTheme) ?: ThemeKind.Dark
            ThemeEntry(id, part.label, kind) {
                try {
                    colorTheme(id, part.label, kind, readTheme(part.path, extension::text))
                } catch (error: ExtensionProblem) {
                    throw ThemeProblem(error.message ?: "cannot be read")
                }
            }
        }
    }.distinctBy { it.id }

    private fun iconEntries() = installed.flatMap { extension ->
        extension.manifest.iconThemes.map { part ->
            IconThemeEntry("${extension.id}/${part.id}", part.label) {
                try {
                    IconSet(IconTheme.read(part.path, extension.text(part.path)), cache, extension::file)
                } catch (error: ExtensionProblem) {
                    throw ThemeProblem(error.message ?: "cannot be read")
                }
            }
        }
    }.distinctBy { it.id }

    companion object {
        private const val MAX_FILE = 100L * 1024 * 1024

        fun explain(error: Exception): Message = Message(
            when (error) {
                is ExtensionProblem -> when (error.flaw) {
                    Flaw.Broken -> R.string.extension_is_broken
                    Flaw.Unsafe -> R.string.extension_is_unsafe
                    Flaw.TooLarge -> R.string.extension_is_too_large
                    Flaw.WrongChecksum -> R.string.extension_has_wrong_checksum
                    Flaw.NothingUsable -> R.string.extension_has_nothing_usable
                    Flaw.Unreachable -> R.string.registry_is_unreachable
                }
                is UnknownHostException, is SocketException, is SocketTimeoutException,
                is SSLException, is ProtocolException, is EOFException,
                -> R.string.registry_is_unreachable
                else -> R.string.reason_android
            },
        )

        /** The best description of [page]: what is installed, or what the registry says. */
        fun manifestOf(page: ExtensionPage, installed: Installed?): Manifest? =
            page.details?.manifest ?: installed?.manifest
    }
}
