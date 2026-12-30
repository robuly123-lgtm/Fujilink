package studio.fujilink.usb

import studio.fujilink.R
import studio.fujilink.core.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val FUJI_VID = 0x04cb
internal const val XT5_TETHER_PID = 0x02fc
internal const val FUJI_STILLS = 0x10000001
internal const val FUJI_LIVE = 0x10000002
internal const val FUJI_LIVE_HANDLE = -2147483647 // 0x80000001
internal const val MAX_THUMB = 2 * 1024 * 1024
internal const val MAX_DATASET = 4 * 1024 * 1024

// Check the JPEG envelope and segment bounds before releasing a Live object. The
// monitor still decodes separately. Original files never pass through this parser.
internal fun validPreview(bytes: ByteArray): Boolean {
    fun u(i: Int) = bytes[i].toInt() and 255
    fun word(i: Int) = (u(i) shl 8) or u(i + 1)
    if (bytes.size !in 4..MAX_THUMB || word(0) != 0xffd8 || word(bytes.size - 2) != 0xffd9) return false
    var pos = 2
    var dimensions = false
    while (pos < bytes.size - 4) {
        if (u(pos++) != 0xff) return false
        while (pos < bytes.size && u(pos) == 0xff) pos++
        if (pos > bytes.size - 3) return false
        val marker = u(pos++)
        val length = word(pos)
        if (length < 2 || length > bytes.size - 2 - pos) return false
        when (marker) {
            in 0xc0..0xc2 -> {
                if (length < 11 || dimensions || length != 8 + 3 * u(pos + 7)) return false
                val height = word(pos + 3)
                val width = word(pos + 5)
                if (height !in 1..4096 || width !in 1..4096 || height * width > 4_194_304) return false
                dimensions = true
            }
            0xda -> return dimensions && length >= 8 && length == 6 + 2 * u(pos + 2) &&
                pos + length < bytes.size - 2
            0, in 0xd0..0xd9 -> return false
        }
        pos += length
    }
    return false
}

internal object Op {
    const val DEVICE = 0x1001
    const val OPEN = 0x1002
    const val CLOSE = 0x1003
    const val STORES = 0x1004
    const val STORE_INFO = 0x1005
    const val HANDLES = 0x1007
    const val INFO = 0x1008
    const val OBJECT = 0x1009
    const val THUMB = 0x100a
    const val PROP_DESC = 0x1014
    const val PROP = 0x1015
    const val SET_PROP = 0x1016
    const val PARTIAL = 0x101b
    /** Separate, scoped X-T5 permissions for Live frames and verified Still RAM captures. */
    const val DELETE = 0x100b
    val readable = setOf(DEVICE, STORES, STORE_INFO, HANDLES, INFO, OBJECT, THUMB, PROP_DESC, PROP)
}

internal object Fuji {
    // Published observations and limits: docs/PROTOCOL.md. These are *property* IDs.
    const val MODE = 0xd16e
    const val PRIORITY = 0xd207
    const val MEDIA = 0xd20c
    const val FREE = 0xd20e
    const val CHANGES = 0xd212
    const val OBJECT_ADDED = 0xc004
    const val BATTERY = 0xd36b
    const val STANDARD_BATTERY = 0x5001
    val readable = setOf(MODE, PRIORITY, MEDIA, FREE, CHANGES, BATTERY, STANDARD_BATTERY)
}

internal data class DeviceDataset(
    val vendor: Long,
    val operations: Set<Int>,
    val events: Set<Int>,
    val properties: Set<Int>,
    val manufacturer: String,
    val model: String,
    val version: String,
    val serial: String,
) {
    fun likelyTether() = Fuji.MEDIA in properties || Fuji.PRIORITY in properties || 0x100e in operations
}

internal data class CameraEvent(val code: Int, val handle: Int?)
internal data class PtpObjectInfo(val photo: RemotePhoto, val protection: Int, val associationType: Int)

internal fun little(data: ByteArray): ByteBuffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

/** Decodes only bounded, little-endian PTP datasets; never used to hold an original. */
internal class PtpData(data: ByteArray) {
    private val b = little(data)
    private fun need(n: Int) {
        if (n < 0 || b.remaining() < n) throw LinkError(tr(R.string.ptp_dataset_length_invalid))
    }
    fun u8(): Int { need(1); return b.get().toInt() and 255 }
    fun u16(): Int { need(2); return b.short.toInt() and 65535 }
    fun i32(): Int { need(4); return b.int }
    fun u32(): Long = i32().toLong() and 0xffffffffL
    fun capacity(): Long? { need(8); return b.long.takeIf { it >= 0 } }
    fun string(): String {
        val count = u8()
        if (count == 0) return ""
        need(2 * count)
        val bytes = ByteArray(2 * count)
        b.get(bytes)
        return bytes.toString(Charsets.UTF_16LE).substringBefore('\u0000')
    }
    private fun count(stride: Int): Int {
        val n = i32()
        if (n !in 0..(b.remaining() / stride) || n > 1_000_000) throw LinkError(tr(R.string.ptp_array_length_invalid))
        return n
    }
    fun ids() = IntArray(count(4)) { i32() }
    fun captureHandles(allowLive: Boolean): IntArray {
        val ids = ids()
        if (b.hasRemaining() || ids.any { it <= 0 && !(allowLive && it == FUJI_LIVE_HANDLE) } ||
            ids.toSet().size != ids.size)
            throw LinkError(tr(R.string.still_list_invalid))
        return ids
    }
    fun stillHandles(allowLiveInScan: Boolean = false): IntArray {
        val ids = captureHandles(allowLiveInScan)
        return if (allowLiveInScan && FUJI_LIVE_HANDLE in ids) ids.filter { it != FUJI_LIVE_HANDLE }.toIntArray() else ids
    }
    private fun codes() = buildSet { repeat(count(2)) { add(u16()) } }

    fun device(): DeviceDataset {
        u16()
        val vendor = u32()
        u16(); string(); u16()
        val ops = codes()
        val events = codes()
        val properties = codes()
        codes(); codes() // capture and playback formats
        return DeviceDataset(vendor, ops, events, properties, string(), string(), string(), string())
    }

    fun store(id: Int, fuji: Boolean): Store {
        val type = u16()
        u16()
        val access = u16()
        val max = capacity()
        val free = capacity()
        i32()
        val name = if (b.hasRemaining()) string() else ""
        return Store(
            id, name, free, max,
            volatile = fuji && id == FUJI_STILLS && (type == 3 || name.equals("Still", true)),
            live = fuji && id == FUJI_LIVE && (type == 3 || name.equals("Live", true)),
            confirmedStillRam = fuji && id == FUJI_STILLS && type == 3 && (access == 0 || access == 2) &&
                name.equals("Still", true),
        )
    }

    fun photo(camera: String, handle: Int) = objectInfo(camera, handle).photo

    fun objectInfo(camera: String, handle: Int): PtpObjectInfo {
        val storage = i32()
        val format = u16()
        val protection = u16()
        val size = u32()
        u16()
        val thumb = u32()
        i32(); i32()
        val width = i32()
        val height = i32()
        i32()
        val parent = i32()
        val association = u16()
        i32(); i32()
        val name = string()
        val created = if (b.hasRemaining()) ptpDate(string()) else 0L
        val modified = if (b.hasRemaining()) ptpDate(string()) else 0L
        return PtpObjectInfo(RemotePhoto(camera, storage, handle, parent, name, size, created, modified,
            format, width, height, thumb), protection, association)
    }

    fun scalar(): Int? = when (b.remaining()) {
        1 -> u8()
        2 -> u16()
        4 -> i32()
        else -> null
    }

    fun uint16Value(): Int? = if (b.remaining() == 2) u16() else null

    // Fuji CurrentState: count (u16) followed by count × (property u16, value u32).
    // Never use a value from this list as an object handle or as proof of card recording.
    fun fujiBufferChanged(): Boolean? {
        if (b.remaining() < 2) return null
        val count = u16()
        if (b.remaining() != count * 6) return null
        var changed = false
        repeat(count) {
            if (u16() == Fuji.FREE) changed = true
            i32()
        }
        return changed
    }

    /** Only permit known UINT16, writable, enumerated profile values on X-T5. */
    fun writableEnum(code: Int, current: Int, allowed: Set<Int>): Boolean {
        if (current !in allowed || b.remaining() < 12) return false
        if (u16() != code || u16() != 4 || u8() != 1) return false
        u16()
        if (u16() != current || u8() != 2) return false
        val n = u16()
        if (n != allowed.size || b.remaining() != 2 * n) return false
        return List(n) { u16() }.toSet() == allowed
    }
}

private val ptpTime = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
    .withResolverStyle(java.time.format.ResolverStyle.STRICT)

internal fun ptpDate(raw: String, zone: ZoneId = ZoneId.systemDefault()): Long = runCatching {
    val time = LocalDateTime.parse(raw.take(15), ptpTime)
    val suffix = raw.drop(15)
    val tz = when {
        suffix.endsWith('Z') -> ZoneOffset.UTC
        suffix.takeLast(5).matches(Regex("[+-][0-9]{4}")) -> ZoneOffset.of(suffix.takeLast(5))
        else -> zone
    }
    val fraction = if (suffix.startsWith('.')) suffix.drop(1).takeWhile(Char::isDigit)
        .padEnd(3, '0').take(3).toLong() else 0L
    time.atZone(tz).toInstant().toEpochMilli() + fraction
}.getOrDefault(0L).coerceAtLeast(0L)

internal fun parseEvent(bytes: ByteArray, received: Int): CameraEvent? {
    if (received !in 12..bytes.size) return null
    val data = PtpData(bytes)
    val length = data.i32()
    if (length !in 12..received || data.u16() != 4) return null
    val code = data.u16()
    data.i32()
    return CameraEvent(code, if (length >= 16) data.i32() else null)
}

internal fun isLive(fuji: Boolean, id: Int, handle: Int) =
    fuji && (id == FUJI_LIVE || handle == FUJI_LIVE_HANDLE)

internal class PtpRefused(val operation: Int, val response: Int) :
    LinkError("PTP ${operation.hex()} → ${response.hex()} · " + tr(when (response) {
        0x2002 -> R.string.ptp_refused_generic
        0x2003 -> R.string.ptp_refused_no_session
        0x2005 -> R.string.ptp_refused_operation
        0x2008 -> R.string.ptp_refused_object
        0x2009 -> R.string.ptp_refused_not_found
        0x200a -> R.string.ptp_refused_property
        0x200f -> R.string.ptp_refused_access
        0x2019 -> R.string.ptp_refused_busy
        0x201e -> R.string.ptp_refused_occupied
        0xa001 -> R.string.ptp_refused_menu
        0xa002 -> R.string.ptp_refused_switch
        else -> R.string.ptp_refused_unaccepted
    }))
