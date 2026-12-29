package io.github.theaeltra.lacecode.icons

import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.DataFormatException
import java.util.zip.Inflater

private const val WOFF = 0x774F4646
private const val WOFF2 = 0x774F4632
private const val MAX_SIZE = 20 * 1024 * 1024

private class FontTable(val tag: Int, val checksum: Int, val content: ByteArray)

/** Unpacks a WOFF file, because Android reads only plain fonts. Other files are returned as they are. */
internal fun plainFont(file: ByteArray): ByteArray {
    if (file.size < 12) throw IOException("not a font")
    val input = ByteBuffer.wrap(file)
    when (input.getInt(0)) {
        WOFF -> Unit
        WOFF2 -> throw IOException("WOFF2 is not supported")
        else -> return file
    }
    if (file.size < 44) throw IOException("the font is cut off")
    val flavor = input.getInt(4)
    val count = input.getShort(12).toInt() and 0xFFFF
    if (count == 0 || 44 + count * 20 > file.size) throw IOException("the font is cut off")
    var size = 12L + count * 16
    val tables = List(count) { index ->
        val entry = 44 + index * 20
        val offset = input.getInt(entry + 4)
        val packed = input.getInt(entry + 8)
        val length = input.getInt(entry + 12)
        if (offset < 0 || packed < 0 || length < packed || offset.toLong() + packed > file.size) {
            throw IOException("the font is broken")
        }
        size += (length + 3L) / 4 * 4
        if (size > MAX_SIZE) throw IOException("the font is too large")
        val content =
            if (packed == length) file.copyOfRange(offset, offset + length)
            else inflate(file, offset, packed, length)
        FontTable(input.getInt(entry), input.getInt(entry + 16), content)
    }.sortedBy { it.tag.toUInt() }

    val output = ByteBuffer.allocate(size.toInt())
    val power = 31 - Integer.numberOfLeadingZeros(count)
    output.putInt(flavor)
    output.putShort(count.toShort())
    output.putShort((16 shl power).toShort())
    output.putShort(power.toShort())
    output.putShort((count * 16 - (16 shl power)).toShort())
    var place = 12 + count * 16
    for (table in tables) {
        output.putInt(table.tag).putInt(table.checksum).putInt(place).putInt(table.content.size)
        place += (table.content.size + 3) / 4 * 4
    }
    for (table in tables) {
        output.put(table.content)
        while (output.position() % 4 != 0) output.put(0)
    }
    return output.array()
}

private fun inflate(file: ByteArray, offset: Int, packed: Int, length: Int): ByteArray {
    val inflater = Inflater()
    try {
        inflater.setInput(file, offset, packed)
        val content = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val count = inflater.inflate(content, filled, length - filled)
            if (count == 0) throw IOException("the font is broken")
            filled += count
        }
        return content
    } catch (error: DataFormatException) {
        throw IOException("the font is broken", error)
    } finally {
        inflater.end()
    }
}
