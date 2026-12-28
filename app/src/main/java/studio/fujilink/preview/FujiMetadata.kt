package studio.fujilink.preview

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.DataInputStream
import java.io.InputStream

/** Offset and size of the camera-rendered JPEG inside a RAF. No raw pixels are decoded. */
internal data class RafPreview(val start: Long, val length: Long, val cfaHeader: Long)

internal fun rafPreview(header: ByteArray, fileSize: Long): RafPreview? {
    if (header.size < 96 || String(header, 0, 15, Charsets.US_ASCII) != "FUJIFILMCCD-RAW") return null
    val fields = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
    val offset = fields.getInt(84).toLong() and 0xffffffffL
    val length = fields.getInt(88).toLong() and 0xffffffffL
    val cfa = fields.getInt(92).toLong() and 0xffffffffL
    if (offset < 96L || length < 4 || offset + length > fileSize) return null
    return RafPreview(offset, length, cfa)
}

internal data class FujiNotes(val film: String? = null, val balance: String? = null)

/** RAF metadata directory: prefer the cropped dimensions (0x111) over border pixels (0x100). */
internal fun rafDimensions(source: InputStream): Pair<Int, Int>? {
    val input = DataInputStream(Segment(source, 256 * 1024L))
    val count = input.readInt()
    if (count !in 1..2048) return null
    var full: Pair<Int, Int>? = null
    repeat(count) {
        val tag = input.readUnsignedShort()
        val length = input.readUnsignedShort()
        if ((tag == 0x111 || tag == 0x100) && length == 4) {
            val height = input.readUnsignedShort()
            val width = input.readUnsignedShort()
            if (width > 0 && height > 0) {
                if (tag == 0x111) return width to height
                full = width to height
            }
        } else if (input.skipBytes(length) < length) return full
    }
    return full
}

// FUJIFILM MakerNote has its own little-endian TIFF IFD, even in a big-endian EXIF file.
// Only inline SHORT[1] values with known meanings are interpreted.
internal fun readFujiNotes(bytes: ByteArray?): FujiNotes {
    if (bytes == null || bytes.size < 14 || String(bytes, 0, 8, Charsets.US_ASCII) != "FUJIFILM")
        return FujiNotes()
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val start = data.getInt(8)
    if (start !in 12..bytes.size - 2) return FujiNotes()
    fun word(offset: Int) = data.getShort(offset).toInt() and 65535
    val count = word(start)
    if (count > (bytes.size - start - 2) / 12) return FujiNotes()
    var simulation: String? = null
    var monochrome: String? = null
    var wb: String? = null
    repeat(count) {
        val offset = start + 2 + 12 * it
        if (word(offset + 2) != 3 || data.getInt(offset + 4) != 1) return@repeat
        val value = word(offset + 8)
        when (word(offset)) {
            0x1401 -> simulation = when (value) {
                0 -> "PROVIA / 标准"
                0x120 -> "ASTIA / 柔和"
                0x200, 0x400 -> "Velvia / 鲜艳"
                0x500 -> "PRO Neg. Std"
                0x501 -> "PRO Neg. Hi"
                0x600 -> "CLASSIC CHROME"
                0x700 -> "ETERNA / 电影"
                0x800 -> "CLASSIC Neg."
                0x900 -> "ETERNA 漂白效果"
                0xa00 -> "NOSTALGIC Neg."
                0xb00 -> "REALA ACE"
                else -> null
            }
            0x1003 -> monochrome = when (value) {
                in 0x300..0x303, in 0x500..0x503 -> (if (value >= 0x500) "ACROS" else "黑白") +
                    listOf("", " + R", " + Ye", " + G")[value and 3]
                0x310 -> "棕褐色"
                else -> null
            }
            0x1002 -> wb = when (value) {
                0 -> "自动"
                1 -> "自动 · 白色优先"
                2 -> "自动 · 氛围优先"
                0x100 -> "晴天"
                0x200 -> "阴天"
                in 0x300..0x304 -> "荧光灯"
                0x400 -> "白炽灯"
                0x500 -> "闪光灯"
                0x600 -> "水下"
                in 0xf00..0xf04 -> "自定义"
                0xff0 -> "色温"
                else -> null
            }
        }
    }
    return FujiNotes(monochrome ?: simulation, wb)
}
