package io.github.theaeltra.lacecode.workbench

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import io.github.theaeltra.lacecode.agent.ImageContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Models scale larger images down themselves. */
private const val LONGEST_SIDE = 1568
private const val QUALITY = 90

/** Reads a picture from another app and makes it small enough to send. Blocks. */
@Throws(IOException::class)
internal fun readImage(resolver: ContentResolver, uri: Uri): ImageContext {
    val name = sharedFile(resolver, uri).name
    val bitmap = asking { decode(resolver, uri) }
    val isOpaque = !bitmap.hasAlpha()
    val format = if (isOpaque) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
    val bytes = ByteArrayOutputStream()
    val isWritten = bitmap.compress(format, QUALITY, bytes)
    bitmap.recycle()
    if (!isWritten) throw IOException("the picture cannot be converted")
    val data = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    return ImageContext(name, if (isOpaque) "image/jpeg" else "image/png", data)
}

private fun decode(resolver: ContentResolver, uri: Uri): Bitmap {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > LONGEST_SIDE) {
                decoder.setTargetSize(
                    (info.size.width * LONGEST_SIDE / longest).coerceAtLeast(1),
                    (info.size.height * LONGEST_SIDE / longest).coerceAtLeast(1),
                )
            }
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open(resolver, uri).use { BitmapFactory.decodeStream(it, null, options) }
    var sample = 1
    while (maxOf(options.outWidth, options.outHeight) / sample > LONGEST_SIDE) sample *= 2
    options.inJustDecodeBounds = false
    options.inSampleSize = sample
    return open(resolver, uri).use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw IOException("this is not a picture")
}

private fun open(resolver: ContentResolver, uri: Uri) =
    resolver.openInputStream(uri) ?: throw IOException("the picture cannot be opened")
