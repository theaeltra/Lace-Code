package io.github.theaeltra.lacecode.workbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.createBitmap
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.extension.ExtensionProblem
import io.github.theaeltra.lacecode.icons.Icon
import io.github.theaeltra.lacecode.icons.IconTheme
import io.github.theaeltra.lacecode.icons.drawSvg
import io.github.theaeltra.lacecode.icons.plainFont
import io.github.theaeltra.lacecode.icons.readSvg
import io.github.theaeltra.lacecode.theme.ThemeProblem
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The icons of one theme. [file] finds a file of its extension, and throws when the path leads outside. */
internal class IconSet(val theme: IconTheme, private val cache: File, private val file: (String) -> File) {
    private val fonts = HashMap<String, Typeface>()

    /** Draws an icon. Slow, so only for a worker. */
    fun draw(icon: Icon, size: Int, tint: Int): Bitmap = when (icon) {
        is Icon.Picture -> drawPicture(icon.path, size, tint)
        is Icon.Letter -> drawLetter(icon, size, icon.color?.toArgb() ?: tint)
    }

    private fun drawPicture(path: String, size: Int, tint: Int): Bitmap {
        val source = file(path)
        if (source.length() > MAX_PICTURE) throw IOException("too large")
        if (path.endsWith(".svg", ignoreCase = true)) return drawSvg(readSvg(source.readText()), size, tint)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, options)
        val larger = maxOf(options.outWidth, options.outHeight)
        if (larger <= 0) throw IOException("not a picture")
        options.inJustDecodeBounds = false
        options.inSampleSize = Integer.highestOneBit(maxOf(1, larger / size))
        val picture = BitmapFactory.decodeFile(source.path, options) ?: throw IOException("not a picture")
        val scale = size.toFloat() / maxOf(picture.width, picture.height)
        val width = (picture.width * scale).toInt()
        val height = (picture.height * scale).toInt()
        val result = createBitmap(size, size)
        val left = (size - width) / 2
        val top = (size - height) / 2
        val target = Rect(left, top, left + width, top + height)
        Canvas(result).drawBitmap(picture, null, target, Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }

    private fun drawLetter(icon: Icon.Letter, size: Int, color: Int): Bitmap {
        val result = createBitmap(size, size)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = fontAt(icon.font)
        // VS Code draws letters of 13 pixels into a box of 16.
        paint.textSize = size * 13f / 16 * icon.scale
        paint.color = color
        paint.textAlign = Paint.Align.CENTER
        val metrics = paint.fontMetrics
        Canvas(result).drawText(icon.text, size / 2f, (size - metrics.ascent - metrics.descent) / 2, paint)
        return result
    }

    @Synchronized
    private fun fontAt(path: String): Typeface = fonts.getOrPut(path) {
        val source = file(path)
        if (source.length() > MAX_FONT) throw IOException("too large")
        val plain = File.createTempFile("icons", ".ttf", cache)
        try {
            plain.writeBytes(plainFont(source.readBytes()))
            Typeface.createFromFile(plain)
        } finally {
            plain.delete()
        }
    }

    private companion object {
        const val MAX_PICTURE = 5L * 1024 * 1024
        const val MAX_FONT = 10L * 1024 * 1024
    }
}

/** A theme that can be chosen. [load] reads files. */
internal class IconThemeEntry(val id: String, val label: String, val load: () -> IconSet)

/** An icon that was drawn. Without an [image] it could not be, and Lace's own takes its place. */
internal class Drawn(val image: ImageBitmap?)

/** The icons of files and folders. Null stands for Lace's own. Only for the main thread. */
internal class IconThemes(
    private val scope: CoroutineScope,
    private val worker: CoroutineContext,
    private val notices: Notices,
    private val onChosen: (String?) -> Unit,
) {
    var current by mutableStateOf<IconSet?>(null)
        private set
    var entries by mutableStateOf(emptyList<IconThemeEntry>())
        private set
    private var wanted by mutableStateOf<String?>(null)

    /** Settings may also name a theme as VS Code does, without its extension. */
    val chosen
        get() = wanted?.let { id ->
            val entry = entries.firstOrNull { it.id == id }
                ?: entries.firstOrNull { it.id.substringAfter('/') == id || it.label == id }
            entry?.id ?: id
        }
    var isOpen by mutableStateOf(false)

    private var shown: String? = null
    private var isStale = false
    private var loading: Job? = null

    private data class Key(val icon: Icon, val size: Int, val tint: Int)

    private val drawn = object : LinkedHashMap<Key, Drawn>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Drawn>?) = size > MAX_DRAWN
    }

    /** Follows the settings. */
    fun take(id: String?) {
        if (id == wanted) return
        wanted = id
        apply()
    }

    /** Takes over what is installed. [changed] is the extension that was just updated or removed. */
    fun offer(installed: List<IconThemeEntry>, changed: String? = null) {
        entries = installed
        val id = chosen ?: return
        if (changed == null || !id.startsWith("$changed/")) return
        isStale = true
        if (installed.none { it.id == id }) choose(null) else apply()
    }

    fun choose(id: String?) {
        wanted = id
        onChosen(id)
        apply()
    }

    fun known(icon: Icon, size: Int, tint: Int): Drawn? = drawn[Key(icon, size, tint)]

    suspend fun draw(set: IconSet, icon: Icon, size: Int, tint: Int): Drawn {
        known(icon, size, tint)?.let { return it }
        val image = withContext(worker) {
            try {
                set.draw(icon, size, tint).asImageBitmap()
            } catch (_: IOException) {
                null
            } catch (_: ExtensionProblem) {
                null
            } catch (_: RuntimeException) {
                // Android's font and picture readers answer broken files like this.
                null
            }
        }
        val result = Drawn(image)
        if (set === current) drawn[Key(icon, size, tint)] = result
        return result
    }

    private fun apply() {
        loading?.cancel()
        loading = scope.launch { load() }
    }

    private suspend fun load() {
        val id = chosen
        if (id == shown && !isStale) return
        val entry = entries.firstOrNull { it.id == id }
        val set = try {
            withContext(worker) { entry?.load() }
        } catch (_: IOException) {
            null
        } catch (_: ThemeProblem) {
            null
        }
        if (id != null && set == null) notices.show(Message(R.string.icon_theme_failed, entry?.label ?: id))
        shown = id
        isStale = false
        drawn.clear()
        current = set
    }

    private companion object {
        const val MAX_DRAWN = 600
    }
}
