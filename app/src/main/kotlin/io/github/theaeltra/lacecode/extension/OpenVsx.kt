package io.github.theaeltra.lacecode.extension

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import org.json.JSONException
import org.json.JSONObject

/** An extension in a registry. */
internal data class Offer(
    val publisher: String,
    val name: String,
    val version: String,
    val title: String,
    val description: String,
    val downloads: Long,
    val isVerified: Boolean,
    val isDeprecated: Boolean,
) {
    val id get() = "$publisher.$name".lowercase()
}

internal class Offers(val total: Int, val list: List<Offer>)

/** All that is shown before an installation, and what the installation needs. */
internal class OfferDetails(
    val offer: Offer,
    val license: String?,
    val page: String?,
    val size: Long?,
    val manifest: Manifest,
    val download: String,
    val checksum: String,
)

/** Finds and downloads extensions. Blocking. Calls throw [ExtensionProblem] or [IOException]. */
/** What to search for. [id] is the category at Open VSX. */
internal enum class Category(val id: String?) { Themes("Themes"), Snippets("Snippets"), All(null) }

internal interface Registry {
    /** Extensions of [category] that match [query], or the most downloaded ones when it is empty. */
    fun search(query: String, category: Category, offset: Int): Offers

    fun details(publisher: String, name: String): OfferDetails

    /** Writes the checked package to [file]. [onProgress] gets the bytes so far, and stops the download with false. */
    fun download(details: OfferDetails, file: File, onProgress: (Long) -> Boolean)
}

/** open-vsx.org. It learns the search text and which extension is opened, and nothing else. */
internal class OpenVsx : Registry {
    override fun search(query: String, category: Category, offset: Int): Offers {
        val kind = category.id?.let { "&category=$it" }.orEmpty()
        val order = if (query.isBlank()) "&sortBy=downloadCount&sortOrder=desc" else ""
        val text = URLEncoder.encode(query.trim(), "UTF-8")
        return offers(text("$API/-/search?query=$text$kind&size=$PAGE&offset=$offset$order"))
    }

    override fun details(publisher: String, name: String): OfferDetails {
        if (!isExtensionName(publisher) || !isExtensionName(name)) throw ExtensionProblem(Flaw.Broken)
        return offerDetails(text("$API/$publisher/$name"), ::text)
    }

    override fun download(details: OfferDetails, file: File, onProgress: (Long) -> Boolean) {
        val digest = MessageDigest.getInstance("SHA-256")
        open(details.download) { source ->
            file.outputStream().use { target ->
                val part = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    val count = source.read(part)
                    if (count < 0) break
                    size += count
                    if (size > MAX_DOWNLOAD) throw ExtensionProblem(Flaw.TooLarge)
                    digest.update(part, 0, count)
                    target.write(part, 0, count)
                    if (!onProgress(size)) throw IOException("stopped")
                }
            }
        }
        val checksum = digest.digest().joinToString("") { "%02x".format(it) }
        if (checksum != details.checksum) throw ExtensionProblem(Flaw.WrongChecksum)
    }

    private fun text(address: String): String = open(address) { source ->
        val content = source.readAtMost(MAX_ANSWER)
        content.toString(Charsets.UTF_8)
    }

    private fun <T> open(address: String, read: (InputStream) -> T): T {
        val url = URL(address)
        if (url.protocol != "https") throw ExtensionProblem(Flaw.Unsafe, address)
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("User-Agent", "Lace-Code")
            val status = connection.responseCode
            // The files are on another server, which must be as safe as the first.
            if (connection.url.protocol != "https") throw ExtensionProblem(Flaw.Unsafe, address)
            if (status != HttpURLConnection.HTTP_OK) throw ExtensionProblem(Flaw.Unreachable, "status $status")
            return connection.inputStream.use(read)
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val API = "https://open-vsx.org/api"
        const val PAGE = 30
        const val MAX_ANSWER = 5 * 1024 * 1024
        const val MAX_DOWNLOAD = 100L * 1024 * 1024
    }
}

private fun InputStream.readAtMost(most: Int): ByteArray {
    val content = ByteArrayOutputStream()
    val part = ByteArray(64 * 1024)
    while (true) {
        val count = read(part)
        if (count < 0) return content.toByteArray()
        if (content.size() + count > most) throw ExtensionProblem(Flaw.TooLarge)
        content.write(part, 0, count)
    }
}

internal fun offers(answer: String): Offers = parsed {
    val json = JSONObject(answer)
    val list = json.optJSONArray("extensions")
    Offers(
        total = json.optInt("totalSize"),
        list = List(list?.length() ?: 0) { list?.optJSONObject(it) }.mapNotNull { it?.let(::offer) },
    )
}

/** [read] fetches the files that the answer names. */
internal fun offerDetails(answer: String, read: (String) -> String): OfferDetails = parsed {
    val json = JSONObject(answer)
    val offer = offer(json) ?: throw ExtensionProblem(Flaw.Broken)
    val files = json.optJSONObject("files") ?: throw ExtensionProblem(Flaw.Broken)
    val download = files.string("download") ?: throw ExtensionProblem(Flaw.Broken)
    val checksum = files.string("sha256")?.let(read)?.trim()?.lowercase().orEmpty()
    // Nothing is installed that cannot be checked.
    if (!CHECKSUM.matches(checksum)) throw ExtensionProblem(Flaw.WrongChecksum)
    OfferDetails(
        offer = offer,
        license = json.string("license"),
        page = json.string("repository") ?: json.string("homepage"),
        size = json.optJSONObject("downloadSizes")?.optLong("universal")?.takeIf { it > 0 },
        manifest = readManifest(read(files.string("manifest") ?: throw ExtensionProblem(Flaw.Broken)), null),
        download = download,
        checksum = checksum,
    )
}

private val CHECKSUM = Regex("[0-9a-f]{64}")

private fun offer(json: JSONObject): Offer? {
    val publisher = json.string("namespace") ?: return null
    val name = json.string("name") ?: return null
    if (!isExtensionName(publisher) || !isExtensionName(name)) return null
    return Offer(
        publisher = publisher,
        name = name,
        version = json.string("version").orEmpty(),
        title = json.string("displayName") ?: name,
        description = json.string("description").orEmpty(),
        downloads = json.optLong("downloadCount"),
        isVerified = json.optBoolean("verified"),
        isDeprecated = json.optBoolean("deprecated"),
    )
}

private fun <T> parsed(read: () -> T): T = try {
    read()
} catch (_: JSONException) {
    throw ExtensionProblem(Flaw.Unreachable, "unexpected answer")
} catch (_: StackOverflowError) {
    throw ExtensionProblem(Flaw.Unreachable, "unexpected answer")
}

/** Whether version [a] comes after [b]. Numbers count first, and a release comes after its previews. */
internal fun isNewer(a: String, b: String): Boolean {
    val (left, right) = listOf(a, b).map { it.substringBefore('+') }
    val numbers = listOf(left, right).map { version ->
        version.substringBefore('-').split('.').map { it.toLongOrNull() ?: 0 }
    }
    for (index in 0 until maxOf(numbers[0].size, numbers[1].size)) {
        val order = (numbers[0].getOrElse(index) { 0 }).compareTo(numbers[1].getOrElse(index) { 0 })
        if (order != 0) return order > 0
    }
    val previews = listOf(left, right).map { it.substringAfter('-', "") }
    return when {
        previews[0] == previews[1] -> false
        previews[0].isEmpty() -> true
        previews[1].isEmpty() -> false
        else -> previews[0] > previews[1]
    }
}
